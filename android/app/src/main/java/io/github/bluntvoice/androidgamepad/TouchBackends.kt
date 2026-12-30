package io.github.bluntvoice.androidgamepad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Path
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.math.roundToInt

interface TouchBackend {
    fun frame(contacts: List<Contact>)
    fun stop(recenterIds: Set<String> = emptySet(), done: (String?) -> Unit)
}

class AccessibilityTouchBackend(
    private val service: AccessibilityService,
    private val onFailure: (String) -> Unit,
    private val onAccepted: () -> Unit = {},
) : TouchBackend {
    private data class Stroke(val path: GestureDescription.StrokeDescription, val end: Point)

    private val handler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<List<Contact>>()
    private var active = linkedMapOf<String, Stroke>()
    private var busy = false
    private var stopping: ((String?) -> Unit)? = null
    private var closed = false
    private var failure: String? = null

    override fun frame(contacts: List<Contact>) {
        if (closed || stopping != null) return
        val tail = queue.lastOrNull()
        if (tail != null && samePointers(tail, contacts)) queue.removeLast()
        queue.addLast(contacts)
        if (queue.size > 32) {
            onFailure("无障碍触点队列超限")
            return
        }
        dispatchNext()
    }

    override fun stop(recenterIds: Set<String>, done: (String?) -> Unit) {
        if (closed) {
            done(failure)
            return
        }
        queue.clear()
        queue.addLast(emptyList())
        stopping = done
        dispatchNext()
    }

    private fun dispatchNext() {
        if (busy || closed || queue.isEmpty()) return
        val contacts = queue.removeFirst().map { it.copy(point = pixel(it.point), anchor = pixel(it.anchor)) }
        if (contacts.isEmpty() && active.isEmpty()) {
            finishStop(null)
            return
        }
        if (contacts.size == active.size && contacts.all { active[it.id]?.end == it.point }) {
            dispatchNext()
            return
        }
        val desired = contacts.associateBy(Contact::id)
        val builder = GestureDescription.Builder()
        val next = linkedMapOf<String, Stroke>()
        val remaining = PointerStream.LIMIT - active.size
        // New and old strokes both count toward the platform limit for this segment.
        val additions = contacts.filter { it.id !in active }
        if (additions.size > remaining) queue.addFirst(contacts)
        for ((id, stroke) in active) {
            val contact = desired[id]
            val end = contact?.point ?: stroke.end
            val continuation = stroke.path.continueStroke(line(stroke.end, end), 0,
                SEGMENT_MS, contact != null)
            builder.addStroke(continuation)
            if (contact != null) next[id] = Stroke(continuation, end)
        }
        for (contact in additions.take(remaining)) {
            val stroke = GestureDescription.StrokeDescription(line(contact.anchor, contact.point),
                0, SEGMENT_MS, true)
            builder.addStroke(stroke)
            next[contact.id] = Stroke(stroke, contact.point)
        }
        val timeout = Runnable { complete(null, "无障碍手势回执超时") }
        busy = true
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                handler.removeCallbacks(timeout)
                complete(next, null)
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                handler.removeCallbacks(timeout)
                complete(null, "系统取消了无障碍手势")
            }
        }
        val dispatched = runCatching { service.dispatchGesture(builder.build(), callback, handler) }.getOrDefault(false)
        if (dispatched) handler.postDelayed(timeout, 600)
        else complete(null, "系统拒绝无障碍手势")
    }

    private fun complete(next: LinkedHashMap<String, Stroke>?, error: String?) {
        if (closed || !busy) return
        busy = false
        if (error != null) {
            closed = true
            failure = "$error，未确认全部触点释放"
            active.clear()
            queue.clear()
            if (stopping != null) finishStop(failure) else onFailure(requireNotNull(failure))
            return
        }
        active = requireNotNull(next)
        if (active.isNotEmpty()) onAccepted()
        if (active.isEmpty() && stopping != null) finishStop(null) else dispatchNext()
    }

    private fun finishStop(error: String?) {
        val callback = stopping ?: return
        closed = true
        stopping = null
        callback(error)
    }

    private fun pixel(point: Point) = Point(point.x.roundToInt().toFloat(), point.y.roundToInt().toFloat())

    private fun line(from: Point, to: Point) = Path().apply {
        moveTo(from.x, from.y)
        if (from != to) lineTo(to.x, to.y)
    }

    companion object { private const val SEGMENT_MS = 24L }
}

object ShellConnection {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val owner = Binder()
    private var activeConnection: TouchConnection? = null
    private var target: ShizukuTouchBackend? = null
    private var boundService: ITouchService? = null
    var status = "等待 Shizuku"
        private set

    fun authorized() = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun available() = runCatching {
        Shizuku.pingBinder() && authorized()
    }.getOrDefault(false)

    fun backend(
        context: Context,
        targetUid: Int = context.applicationInfo.uid,
        ready: (TouchBackend) -> Unit,
        fail: (String) -> Unit,
        accepted: () -> Unit = {},
        foregroundPackage: String = "",
    ) {
        if (!available()) {
            fail("Shizuku 未启动或未授权")
            return
        }
        if (target != null) {
            fail("另一个触控会话正在使用 Shizuku")
            return
        }
        val candidate = ShizukuTouchBackend(worker, handler, owner, fail, accepted)
        target = candidate

        fun open(service: ITouchService) {
            candidate.open(service, targetUid, foregroundPackage) { error ->
                if (target !== candidate) return@open
                if (error == null) {
                    status = "Shizuku shell 注入会话已建立"
                    ready(candidate)
                } else {
                    status = error
                    fail(error)
                }
            }
        }

        handler.postDelayed({
            if (target === candidate && !candidate.isReady) fail("Shizuku UserService 准备超时")
        }, 6000)
        boundService?.let {
            open(it)
            return
        }

        val serviceArgs = Shizuku.UserServiceArgs(ComponentName(context, ShellTouchService::class.java))
            .daemon(false).processNameSuffix("gamepad_touch").version(7)
        fun bind(retry: Boolean) {
            if (target !== candidate) return
            status = if (retry) "正在重新连接 Shizuku UserService" else "正在连接 Shizuku UserService"
            val connection = TouchConnection(serviceArgs, ::open) { message ->
                if (retry || !available()) {
                    fail(message)
                } else {
                    // No open() was issued on this connection. Never replay a live session.
                    val old = activeConnection
                    activeConnection = null
                    old?.unbind()
                    handler.postDelayed({ bind(true) }, 250)
                }
            }
            activeConnection = connection
            connection.bind()
        }
        bind(false)
    }

    private class TouchConnection(
        private val args: Shizuku.UserServiceArgs,
        private val open: (ITouchService) -> Unit,
        private val failedToBind: (String) -> Unit,
    ) : ServiceConnection, IBinder.DeathRecipient {
        private var remote: IBinder? = null
        private val timeout = Runnable { disconnected("Shizuku 触控服务绑定超时") }

        fun bind() {
            handler.postDelayed(timeout, 2500)
            runCatching { Shizuku.bindUserService(args, this) }.onFailure {
                disconnected("无法绑定 Shizuku 触控服务：${it.message}")
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (activeConnection !== this || remote != null) return
            handler.removeCallbacks(timeout)
            try {
                binder.linkToDeath(this, 0)
            } catch (_: android.os.RemoteException) {
                disconnected("Shizuku 触控进程启动时已退出")
                return
            }
            remote = binder
            val service = ITouchService.Stub.asInterface(binder)
            boundService = service
            open(service)
        }

        override fun binderDied() {
            handler.post { disconnected("Shizuku 触控进程已退出") }
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnected("Shizuku 触控服务已断开")
        override fun onBindingDied(name: ComponentName) = disconnected("Shizuku 触控绑定失效")
        override fun onNullBinding(name: ComponentName) = disconnected("Shizuku 未返回触控服务")

        private fun disconnected(message: String) {
            if (activeConnection !== this) return
            if (remote == null) failedToBind(message) else lost(message)
        }

        fun unbind() {
            handler.removeCallbacks(timeout)
            remote?.let { runCatching { it.unlinkToDeath(this, 0) } }
            runCatching { Shizuku.unbindUserService(args, this, true) }
        }
    }

    fun lost(message: String) {
        status = message
        boundService = null
        target?.connectionLost(message)
    }

    fun releaseForSwitch(recenterIds: Set<String> = emptySet(), done: (String?) -> Unit) {
        val old = target
        if (old == null || boundService == null) {
            close(recenterIds) { error -> done(error ?: "Shizuku UserService 已断开") }
            return
        }
        old.stop(recenterIds) { error ->
            target = null
            if (error != null || boundService == null) {
                close { done(error ?: "Shizuku UserService 已断开") }
            } else {
                status = "Shizuku 旧触控会话已释放"
                // A successful continuation opens the next session before returning.
                // If the game lost focus or the switch was cancelled, unbind normally.
                try {
                    done(null)
                } finally {
                    if (target == null) close {}
                }
            }
        }
    }

    fun close(recenterIds: Set<String> = emptySet(), done: (String?) -> Unit) {
        val old = target
        val oldConnection = activeConnection
        target = null
        activeConnection = null
        boundService = null
        fun finish(error: String?) {
            oldConnection?.unbind()
            status = error ?: "Shizuku 会话已关闭"
            done(error)
        }
        if (old == null) finish(null) else old.stop(recenterIds, ::finish)
    }
}

// Keep the shell's 1200 ms watchdog alive without sending 60+ empty binder calls per second.
internal class IdleFrameGate {
    private var lastEmpty: Long? = null

    fun shouldSend(empty: Boolean, now: Long): Boolean {
        val previous = lastEmpty
        if (empty && previous != null && now - previous < 300L) return false
        lastEmpty = if (empty) now else null
        return true
    }
}

private class ShizukuTouchBackend(
    private val worker: java.util.concurrent.Executor,
    private val handler: Handler,
    private val owner: IBinder,
    private val onFailure: (String) -> Unit,
    private val onAccepted: () -> Unit = {},
) : TouchBackend {
    private val queue = ArrayDeque<List<Contact>>()
    private var service: ITouchService? = null
    private val idle = IdleFrameGate()
    private val delivery = FrameDelivery()
    private var closing = false
    private var failed = false
    var isReady = false
        private set

    fun open(remote: ITouchService, targetUid: Int, foregroundPackage: String, done: (String?) -> Unit) {
        service = remote
        worker.execute {
            val error = call { remote.open(owner, targetUid, foregroundPackage) }
            handler.post {
                isReady = error == null && !closing
                done(error)
            }
        }
    }

    override fun frame(contacts: List<Contact>) {
        if (closing || failed) return
        val now = SystemClock.uptimeMillis()
        if (delivery.expired(now)) {
            connectionLost("Shizuku 触控回执超时，已暂停")
            return
        }
        if (!idle.shouldSend(contacts.isEmpty(), now)) return
        val last = queue.lastOrNull()
        if (last != null && samePointers(last, contacts)) queue.removeLast()
        queue.addLast(contacts)
        if (queue.size > 32) {
            connectionLost("Shizuku 触点队列超限")
            return
        }
        drain()
    }

    fun connectionLost(message: String) {
        if (closing || failed) return
        failed = true
        queue.clear()
        onFailure(message)
    }

    private fun drain() {
        val remote = service ?: return
        if (delivery.pending || closing || failed || queue.isEmpty()) return
        delivery.start(SystemClock.uptimeMillis())
        val contacts = queue.removeFirst()
        val ids = Array(contacts.size) { contacts[it].id }
        val coordinates = FloatArray(contacts.size * 4)
        for (i in contacts.indices) {
            val contact = contacts[i]
            coordinates[i * 4] = contact.point.x
            coordinates[i * 4 + 1] = contact.point.y
            coordinates[i * 4 + 2] = contact.anchor.x
            coordinates[i * 4 + 3] = contact.anchor.y
        }
        worker.execute {
            val error = call { remote.frame(ids, coordinates) }
            val completedAt = SystemClock.uptimeMillis()
            handler.post {
                val timely = delivery.complete(completedAt)
                if (closing || failed) return@post
                if (error != null || !timely) {
                    connectionLost(error ?: "Shizuku 触控回执超时，已暂停")
                } else {
                    if (contacts.isNotEmpty()) onAccepted()
                    drain()
                }
            }
        }
    }

    override fun stop(recenterIds: Set<String>, done: (String?) -> Unit) {
        closing = true
        isReady = false
        queue.clear()
        val remote = service
        val ids = recenterIds.toTypedArray()
        worker.execute {
            val error = call {
                if (ids.isEmpty()) remote?.close() else remote?.closeWithRecenter(ids)
            }
            handler.post { done(error) }
        }
    }

    private inline fun call(action: () -> String?): String? = try {
        action()
    } catch (exception: Exception) {
        "Shizuku 触控调用失败：${exception.message}"
    }
}
