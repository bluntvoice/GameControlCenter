package io.github.bluntvoice.androidgamepad

import android.content.ComponentName
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.system.exitProcess

internal fun Method.checkedInjector(): Method {
    check(returnType == Boolean::class.javaPrimitiveType) { "系统触控接口的返回类型不兼容，已停止控制" }
    return this
}

internal fun touchError(failure: Throwable): String {
    val cause = (failure as? InvocationTargetException)?.targetException ?: failure
    return when (cause) {
        is ReflectiveOperationException, is LinkageError ->
            "当前系统缺少兼容的触控或前台窗口接口（${cause.javaClass.simpleName}）"
        is SecurityException -> "系统拒绝访问触控或前台窗口接口，请检查 Shizuku 权限"
        is IllegalStateException -> cause.message ?: "触控状态异常"
        else -> "${cause.javaClass.simpleName}: ${cause.message}"
    }
}

/**
 * Shizuku owns this process. Only the owning app UID can supply test frames,
 * and game sessions require the verified game task on the main display.
 */
class ShellTouchService : ITouchService.Stub() {
    private val stream = PointerStream()
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var owner: IBinder? = null
    private var death: IBinder.DeathRecipient? = null
    private var deadline = 0L
    private val watchdog = object : Runnable {
        override fun run() {
            synchronized(this@ShellTouchService) {
                if (owner == null || watchdogHandler.hasCallbacks(this)) return
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0) reset() else watchdogHandler.postDelayed(this, remaining)
            }
        }
    }
    private var ownerUid = -1
    private var targetUid = -1
    private var foregroundPackage = ""
    private var downTime = 0L
    private var releaseFailed = false
    private val manager by lazy {
        Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
            ?: error("系统输入管理服务不可用")
    }
    private val injector by lazy {
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).checkedInjector()
    }

    private val generalInjector by lazy {
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .checkedInjector()
    }
    private val taskManager by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            ?: error("系统前台任务管理服务不可用")
    }
    private val focusedTask by lazy {
        Class.forName("android.app.IActivityTaskManager").getMethod("getFocusedRootTaskInfo")
    }

    @Synchronized
    override fun open(owner: IBinder, targetUid: Int, foregroundPackage: String): String? = checked {
        check(Process.myUid() == 2000) { "仅支持 Shizuku shell 模式" }
        check(this.owner == null || Binder.getCallingUid() == ownerUid) { "触控会话已由其他客户端占用" }
        val uid = Binder.getCallingUid()
        check(uid >= 10_000 && targetUid >= 10_000)
        check((foregroundPackage.isEmpty() && uid == targetUid) ||
            (foregroundPackage == ProfileRepository.GAME_PACKAGE && uid != targetUid)) { "不支持的触控目标" }
        if (foregroundPackage.isEmpty()) {
            injector
        } else {
            generalInjector
            check(isForeground(foregroundPackage)) { "Shizuku 未核实目标游戏在主显示屏前台" }
        }
        check(reset(preferCleanRelease = false)) { "上一次触控取消失败" }
        releaseFailed = false
        val recipient = object : IBinder.DeathRecipient {
            override fun binderDied() {
                synchronized(this@ShellTouchService) {
                    if (death === this) reset()
                }
            }
        }
        owner.linkToDeath(recipient, 0)
        death = recipient
        this.owner = owner
        ownerUid = uid
        this.targetUid = targetUid
        this.foregroundPackage = foregroundPackage
        deadline = SystemClock.uptimeMillis() + TOUCH_TIMEOUT_MS
        watchdogHandler.postDelayed(watchdog, TOUCH_TIMEOUT_MS)
    }

    @Synchronized
    override fun frame(ids: Array<String>, coordinates: FloatArray): String? = checked {
        check(Binder.getCallingUid() == ownerUid && owner != null) { "无有效的触控会话" }
        check(ids.size <= PointerStream.LIMIT && coordinates.size == ids.size * 4)
        check(coordinates.all { it.isFinite() && it in 0f..16384f })
        val contacts = ids.mapIndexed { index, id ->
            val i = index * 4
            Contact(id, Point(coordinates[i], coordinates[i + 1]), Point(coordinates[i + 2], coordinates[i + 3]))
        }
        try {
            check(SystemClock.uptimeMillis() < deadline) { "触控心跳超时，请重新连接" }
            if (contacts.isNotEmpty() && foregroundPackage.isNotEmpty() && !isForeground(foregroundPackage)) {
                // Transient focus blip or app switch: release active touches safely without tearing down the session.
                if (!stream.cancel(::inject)) {
                    releaseFailed = true
                    error("系统未确认触点已取消")
                }
            } else {
                check(stream.render(contacts, ::inject)) { "系统拒绝触控事件" }
            }
        } catch (failure: Exception) {
            reset(preferCleanRelease = false)
            throw failure
        } catch (failure: LinkageError) {
            reset(preferCleanRelease = false)
            throw failure
        }
        deadline = SystemClock.uptimeMillis() + TOUCH_TIMEOUT_MS
    }

    @Synchronized
    override fun close(): String? = closeSession(emptySet())

    @Synchronized
    override fun closeWithRecenter(recenterIds: Array<String>): String? = closeSession(recenterIds.toSet())

    private fun closeSession(recenterIds: Set<String>): String? = checked {
        check(targetUid < 0 || Binder.getCallingUid() == ownerUid)
        check(reset(preferCleanRelease = true, recenterIds = recenterIds)) { "系统未确认触点已取消" }
    }

    @Synchronized
    override fun destroy() {
        if (Binder.getCallingUid() != ownerUid && Binder.getCallingUid() != Process.myUid()) return
        reset(preferCleanRelease = true)
        exitProcess(0)
    }

    private fun reset(preferCleanRelease: Boolean = false, recenterIds: Set<String> = emptySet()): Boolean {
        watchdogHandler.removeCallbacks(watchdog)
        val canCleanRelease = preferCleanRelease && (
            foregroundPackage.isEmpty() || runCatching { isForeground(foregroundPackage) }.getOrDefault(false)
        )
        val released = if (stream.hasActive) {
            var ok = false
            if (canCleanRelease) {
                ok = runCatching { stream.releaseAll(recenterIds, ::inject) }.getOrDefault(false)
            }
            if (!ok && stream.hasActive) {
                ok = runCatching { stream.cancel(::inject) }.getOrDefault(false)
            }
            ok && !stream.hasActive
        } else {
            !releaseFailed
        }
        releaseFailed = !released
        death?.let { recipient -> runCatching { owner?.unlinkToDeath(recipient, 0) } }
        death = null
        deadline = 0L
        owner = null
        if (released) {
            ownerUid = -1
            targetUid = -1
            foregroundPackage = ""
            downTime = 0
        }
        return released
    }

    private fun inject(event: TouchEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (event.action == TouchAction.DOWN) downTime = now
        val base = when (event.action) {
            TouchAction.DOWN -> MotionEvent.ACTION_DOWN
            TouchAction.POINTER_DOWN -> MotionEvent.ACTION_POINTER_DOWN
            TouchAction.MOVE -> MotionEvent.ACTION_MOVE
            TouchAction.POINTER_UP -> MotionEvent.ACTION_POINTER_UP
            TouchAction.UP -> MotionEvent.ACTION_UP
            TouchAction.CANCEL -> MotionEvent.ACTION_CANCEL
        }
        val properties = event.pointers.map {
            MotionEvent.PointerProperties().apply { id = it.id; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }.toTypedArray()
        val positions = event.pointers.map {
            MotionEvent.PointerCoords().apply { x = it.point.x; y = it.point.y; pressure = 1f; size = .1f }
        }.toTypedArray()
        val motion = MotionEvent.obtain(downTime, now, base or (event.index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            properties.size, properties, positions, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        return try {
            asShell {
                // HyperOS gesture monitors receive the same pointer stream as the game.
                // The app verifies the game window and this service verifies its foreground task.
                if (foregroundPackage.isEmpty()) injector.invoke(manager, motion, 1, targetUid) as Boolean
                else generalInjector.invoke(manager, motion, 1) as Boolean
            }
        } finally {
            motion.recycle()
        }
    }

    private fun isForeground(packageName: String): Boolean = asShell {
        val task = focusedTask.invoke(taskManager) ?: return@asShell false
        val component = task.javaClass.getField("topActivity").get(task) as? ComponentName
        task.javaClass.getField("displayId").getInt(task) == 0 && component?.packageName == packageName
    }

    private inline fun <T> asShell(block: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        return try { block() } finally { Binder.restoreCallingIdentity(identity) }
    }

    private inline fun checked(block: () -> Unit): String? = try {
        block()
        null
    } catch (failure: Exception) {
        touchError(failure)
    } catch (failure: LinkageError) {
        touchError(failure)
    }
}
