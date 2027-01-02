package io.github.bluntvoice.androidgamepad

import android.app.Application
import android.app.KeyguardManager
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class GameStatus(val label: String) {
    STOPPED("已停止"), WAITING("等待游戏"), STARTING("服务准备中"), READY("可以控制"),
    ACTIVE("控制中"), PAUSED("已暂停"), EDITING("编辑中"), ERROR("控制异常"),
}

internal enum class PanelStatus(val color: Int) {
    CONTROLLING(0xFF4ADE80.toInt()), PAUSED(0xFFFACC15.toInt()), REPAIR(0xFFFF5252.toInt()),
}

internal fun GameStatus.panelStatus(connected: Boolean) = when {
    !connected -> PanelStatus.REPAIR
    this == GameStatus.READY || this == GameStatus.ACTIVE -> PanelStatus.CONTROLLING
    this == GameStatus.PAUSED -> PanelStatus.PAUSED
    else -> PanelStatus.REPAIR
}

data class GameSnapshot(val status: GameStatus = GameStatus.STOPPED, val detail: String = "",
    val backend: String = "", val viewport: Viewport? = null)

data class InputSnapshot(val state: ControllerState = ControllerState(), val source: String = "",
    val deviceId: Int? = null, val lastMs: Long = 0)

object GameSession : InputManager.InputDeviceListener {
    private const val TAG = "GamepadSession"
    private val logTimestamp = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(GameSnapshot())
    val state = mutableState.asStateFlow()
    private val mutableInput = MutableStateFlow(InputSnapshot())
    val diagnostics = mutableInput.asStateFlow()
    private val mutableLog = MutableStateFlow<List<String>>(emptyList())
    val log = mutableLog.asStateFlow()
    private val controller = ControllerInput()
    private val autoResume = AutoResume()
    private val focusGuard = FocusGuard()
    private val controllerDropGuard = ControllerDropGuard()
    private val panelContacts = PanelContactGuard()
    private val manualStick = ManualStickOverride()
    private lateinit var app: Application
    lateinit var repository: ProfileRepository
        private set
    // Android owns the bound service. The session must not keep its window context alive.
    private var boundService = WeakReference<ControllerService>(null)
    val service: ControllerService? get() = boundService.get()
    private val overlay get() = service?.overlay
    private val disconnectedDot = DisconnectedDot()
    private val recoveryScope = MainScope()
    private val recovering = MutableStateFlow(false)
    internal val recoveryInProgress = recovering.asStateFlow()
    private var profile: Profile? = null
    private var noticeTarget: Profile? = null
    private var switchingTo: Profile? = null
    private var choice = BackendChoice.AUTO
    private var editingRequested = false
    private var deviceId: Int? = null
    private var boundDescriptor = ""
    private var boundHasJoystickAxes = false
    private var lastJoystickContact: Contact? = null
    private var started = 0L
    private var waitingSince = 0L
    private var token = 0
    private data class GameRegion(val safe: Viewport, val mapping: Viewport, val toolbar: Viewport)

    private var region: GameRegion? = null
    private var engine: MappingEngine? = null
    private var backend: TouchBackend? = null
    private var shellBacked = false
    private var screenContacts: ScreenContacts? = null
    private var releasing = false
    private val slowRelease = Runnable {
        if (releasing) {
            val message = "仍在等待触点释放，请勿重复启动。若持续无响应，请检查 Shizuku"
            publish(GameStatus.PAUSED, message)
            toast(message)
        }
    }
    private var stopAfterRelease = false
    private var observing = false
    private var waitingForInput = false
    private var lastHealthCheck = 0L
    private var pausedConnection: Boolean? = null
    private var lastTargetCheck = 0L
    private var hadContacts = false
    private var focusSuppressed = false
    private var lastInputLog = 0L
    private val observer = object : Runnable {
        override fun run() {
            if (!observing) return
            val now = SystemClock.uptimeMillis()
            if (now - lastHealthCheck >= 750) {
                lastHealthCheck = now
                pausedConnection = null
                if (service?.checkConnection() == true && backend != null && shellBacked &&
                    !ShellConnection.available()) {
                    stop("Shizuku 停止或权限已撤销", GameStatus.ERROR)
                }
            }
            if (observing) observeWindow()
            if (observing && !main.hasCallbacks(this)) {
                main.postDelayed(this, if (state.value.status in ACTIVE_STATES) 120L else 450L)
            }
        }
    }

    fun initialize(application: Application) {
        if (::app.isInitialized) return
        app = application
        repository = ProfileRepository(app)
        app.getSystemService(InputManager::class.java).registerInputDeviceListener(this, main)
    }

    fun serviceConnected(value: ControllerService) {
        initialize(value.application)
        boundService = WeakReference(value)
    }

    /** Only called by a user click, never by the session observer or a service callback. */
    internal fun recoverInput() {
        if (recovering.value) return
        if (releasing || backend != null || ProbeRuntime.hasSession || state.value.status in ACTIVE_STATES) {
            toast("请先等待控制会话结束")
            return
        }
        recovering.value = true
        disconnectedDot.setRecovering(true)
        recoveryScope.launch {
            val error = try {
                AccessRecovery.recover(app)
            } catch (failure: Exception) {
                Log.w(TAG, "Recovery failed: ${failure.javaClass.simpleName}")
                "恢复失败，请检查 Shizuku 和无障碍设置"
            } finally {
                recovering.value = false
                disconnectedDot.setRecovering(false)
            }
            Log.i(TAG, "input_recovery ready=${error == null} paused=${state.value.status == GameStatus.PAUSED}")
            toast(error ?: "无障碍已连接")
            if (error != null && ShellConnection.available() && service?.ready != true) {
                AccessRecovery.openSettings(app)
            }
        }
    }

    fun serviceDisconnected(value: ControllerService) {
        if (service !== value) return
        value.capture(false)
        boundService.clear()
        inputUnavailable(value.overlay)
    }

    internal fun inputUnavailable(previous: GameOverlay? = overlay) {
        stopObserver()
        val bounds = previous?.statusDotBounds
        previous?.clear()
        noticeTarget = null
        if (profile == null) return
        waitingForInput = true
        if (state.value.status != GameStatus.ERROR || backend != null) {
            stop("无障碍连接中断，等待重新连接", GameStatus.PAUSED)
        }
        if (waitingForInput && bounds != null) disconnectedDot.show(app, bounds)
    }

    fun inputRestored() {
        if (!waitingForInput || releasing || profile == null) return
        waitingForInput = false
        disconnectedDot.hide()
        if (state.value.status == GameStatus.PAUSED) {
            publish(GameStatus.PAUSED, if (autoResume.requested) "无障碍已重连，等待自动恢复控制"
                else "无障碍已重连，点击继续恢复控制")
        }
        startObserver()
    }

    fun clearFeedback() {
        overlay?.clearNotice()
        noticeTarget = null
    }

    fun arm(selected: Profile, selectedBackend: BackendChoice, edit: Boolean = false): Boolean {
        check(::app.isInitialized)
        if (recovering.value || releasing || state.value.status == GameStatus.STARTING) return false
        if (ProbeRuntime.hasSession) {
            publish(GameStatus.ERROR, "等待上一段触控会话释放")
            return false
        }
        if (profile != null && backend != null) {
            stop("请在暂停后再选择方案", GameStatus.PAUSED)
            return false
        }
        if (service?.checkConnection() != true) {
            publish(GameStatus.ERROR, "等待无障碍手柄输入服务")
            return false
        }
        if (!edit && ControllerInput.currentController() == null) {
            publish(GameStatus.ERROR, "未连接实体手柄")
            return false
        }
        if (!edit && selectedBackend != BackendChoice.ACCESSIBILITY && !ShellConnection.available()) {
            publish(GameStatus.ERROR, "等待 Shizuku 启动并授权，也可在设置手动试用无障碍")
            return false
        }
        profile = selected
        waitingForInput = false
        disconnectedDot.hide()
        choice = selectedBackend
        editingRequested = edit
        if (!edit) autoResume.request() else autoResume.resetWindow()
        waitingSince = SystemClock.uptimeMillis()
        publish(GameStatus.WAITING, "等待《蛋仔派对》横屏窗口")
        startObserver()
        return true
    }

    fun accepts(id: Int) = backend != null && deviceId == id && !releasing && !focusSuppressed &&
        !controllerDropGuard.isHolding

    fun isSessionPress(event: KeyEvent) = event.downTime >= started

    fun key(event: KeyEvent): Boolean {
        if (!accepts(event.deviceId) || !controller.key(event, started)) return false
        if (event.repeatCount == 0) Log.i(TAG, "key device=${event.deviceId} key=${event.keyCode} action=${event.action}")
        acceptInput(event.deviceId)
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (!accepts(event.deviceId) || event.eventTime < started) return false
        for (index in 0 until event.historySize) {
            if (event.getHistoricalEventTime(index) < started) continue
            controller.motion(event, index)
            render()
            if (!accepts(event.deviceId)) return true
        }
        controller.motion(event)
        acceptInput(event.deviceId)
        return true
    }

    internal fun motionCancel(id: Int) {
        if (!accepts(id)) return
        Log.i(TAG, "motion_cancel device=$id")
        controller.resetMotion()
        mutableInput.value = InputSnapshot(controller.state, "AccessibilityService", id, SystemClock.uptimeMillis())
        overlay?.pressed(controller.state.buttons)
        render()
    }

    internal fun unexpectedControllerMotion(event: MotionEvent) {
        if (backend == null || releasing || focusSuppressed) return
        val activeId = deviceId ?: return
        if (event.deviceId == activeId) return
        val incoming = event.device ?: return
        if (!ControllerInput.isController(incoming)) return
        val bound = InputDevice.getDevice(activeId)
        val boundMissing = bound == null || !ControllerInput.isController(bound)
        if (boundMissing || (controllerDropGuard.isHolding &&
                controllerDropGuard.matchesReplacement(boundDescriptor, incoming.descriptor,
                    ControllerInput.hasJoystickAxes(incoming)))) {
            rebindController(incoming, "motion_replace")
        }
    }

    fun screenMotion(event: MotionEvent) {
        val fingers = screenContacts ?: return
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> TouchAction.DOWN
            MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
            MotionEvent.ACTION_MOVE -> TouchAction.MOVE
            MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
            MotionEvent.ACTION_UP -> TouchAction.UP
            MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
            else -> return
        }
        val points = List(event.pointerCount) { index ->
            Pointer(event.getPointerId(index), Point(event.getRawX(index), event.getRawY(index)))
        }
        if (fingers.update(event.deviceId, event.downTime, action, event.actionIndex, points)) {
            val activeEngine = engine
            manualStick.onScreenContacts(
                fingers.activeContacts(),
                activeEngine?.joystickAnchor,
                activeEngine?.joystickHitRadius,
            )
            render(checkTarget = action == TouchAction.DOWN)
        }
    }

    private fun acceptInput(id: Int) {
        val now = SystemClock.uptimeMillis()
        mutableInput.value = InputSnapshot(controller.state, "AccessibilityService", id, now)
        overlay?.pressed(controller.state.buttons)
        if (now - lastInputLog >= 500) {
            Log.i(TAG, "input device=$id ${controller.state}")
            lastInputLog = now
        }
        render()
    }

    fun windowChanged() {
        if (observing) observeWindow()
        val target = noticeTarget ?: return
        if (overlay?.hasNotice != true || gameRegion(target) == null) {
            overlay?.clearNotice()
            noticeTarget = null
        }
    }

    fun pause() {
        autoResume.cancel()
        stop("已手动暂停，点击继续恢复控制", GameStatus.PAUSED)
    }

    fun stop(reason: String = "", status: GameStatus = GameStatus.STOPPED) =
        stopSession(reason, status)

    private fun updateViewport(selected: Profile, viewport: GameRegion): Boolean {
        val attached = deviceId?.let(InputDevice::getDevice)?.takeIf(ControllerInput::isController)
            ?: ControllerInput.currentController()
        if (attached == null) {
            centerControllerInput(flush = false)
            stop("未连接实体手柄", GameStatus.PAUSED)
            return false
        }
        val prepared = runCatching {
            MappingEngine(selected, viewport.mapping, repository.calibration(attached))
        }.getOrElse {
            stop(it.message ?: "无法适配新的游戏区域", GameStatus.PAUSED)
            return false
        }
        // Release contacts mapped to the previous orientation before switching to the new coordinates.
        hadContacts = false
        lastJoystickContact = null
        backend?.frame(emptyList())
        screenContacts = if (screenContacts != null) ScreenContacts() else null
        manualStick.reset()
        deviceId = attached.id
        boundDescriptor = attached.descriptor
        boundHasJoystickAxes = ControllerInput.hasJoystickAxes(attached)
        controllerDropGuard.reset()
        region = viewport
        engine = prepared
        lastTargetCheck = SystemClock.uptimeMillis()
        val current = state.value
        publish(current.status, current.detail, current.backend, viewport.mapping)
        Log.i(TAG, "viewport_updated safe=${viewport.safe} mapping=${viewport.mapping}")
        return true
    }

    private fun enterFocusSuppressed() {
        if (focusSuppressed) return
        focusSuppressed = true
        centerControllerInput(flush = true)
        screenContacts = if (screenContacts != null) ScreenContacts() else null
        manualStick.reset()
        // Release global touchscreen/joystick/key interception immediately so the phone stays responsive outside the game.
        val captureReleased = service?.capture(false) == true
        autoResume.resetWindow()
        overlay?.clear()
        Log.i(TAG, "focus_suppressed=true capture_released=$captureReleased")
    }

    private fun exitFocusSuppressed(): Boolean {
        if (!focusSuppressed) return true
        val activeDevice = deviceId?.let(InputDevice::getDevice)?.takeIf(ControllerInput::isController)
            ?: findReplacementController()
        if (activeDevice == null) {
            handleControllerMissing("focus_return_missing")
            return false
        }
        if (activeDevice.id != deviceId || controllerDropGuard.isHolding) {
            rebindController(activeDevice, "focus_return_rebind")
        }
        controller.reset()
        manualStick.reset()
        val hybrid = screenContacts != null
        val restored = service?.capture(true, screen = hybrid) == true
        if (!restored) {
            Log.w(TAG, "focus_suppressed=true capture_restore_failed=true")
            stop("未能恢复无障碍输入，请检查连接后重试", GameStatus.PAUSED)
            return false
        }
        focusSuppressed = false
        lastTargetCheck = 0L
        Log.i(TAG, "focus_suppressed=false capture_restored=true hybrid=$hybrid")
        return true
    }

    private fun centerControllerInput(flush: Boolean) {
        controller.reset()
        mutableInput.value = InputSnapshot()
        overlay?.pressed(emptySet())
        if (flush) {
            releaseControllerContactsSafely()
        }
    }

    private fun releaseControllerContactsSafely() {
        val stick = lastJoystickContact
        lastJoystickContact = null
        hadContacts = false
        if (!focusSuppressed && stick != null) {
            val recenter = stick.copy(point = stick.anchor)
            val filtered = panelContacts.filter(listOf(recenter)) { overlay?.covers(it) == true }
            backend?.frame(screenContacts?.combine(filtered) ?: filtered)
        }
        backend?.frame(screenContacts?.combine(emptyList()) ?: emptyList())
    }

    private fun findReplacementController(): InputDevice? {
        val controllers = InputDevice.getDeviceIds().asSequence()
            .mapNotNull(InputDevice::getDevice)
            .filter(ControllerInput::isController)
            .toList()
        if (controllers.isEmpty()) return null
        val byId = deviceId?.let { id -> controllers.firstOrNull { it.id == id } }
        if (byId != null) return byId
        if (boundDescriptor.isNotBlank()) {
            controllers.firstOrNull {
                it.descriptor == boundDescriptor && ControllerInput.hasJoystickAxes(it)
            }?.let { return it }
            controllers.firstOrNull { it.descriptor == boundDescriptor }?.let { return it }
        }
        return controllers.firstOrNull {
            controllerDropGuard.matchesReplacement(boundDescriptor, it.descriptor,
                ControllerInput.hasJoystickAxes(it))
        }
    }

    private fun handleControllerMissing(source: String): Boolean {
        val now = SystemClock.uptimeMillis()
        val wasHolding = controllerDropGuard.isHolding
        if (controllerDropGuard.shouldHold(now)) {
            if (!wasHolding) {
                Log.i(TAG, "controller_hold source=$source old=$deviceId desc=$boundDescriptor")
                manualStick.reset()
                centerControllerInput(flush = true)
            } else {
                // Keep controller contacts released while waiting for the brief BLE reconnect.
                backend?.frame(screenContacts?.combine(emptyList()) ?: emptyList())
            }
            return true
        }
        Log.i(TAG, "controller_hold_expired source=$source old=$deviceId elapsedMs=${controllerDropGuard.elapsedMs(now)}")
        controllerDropGuard.reset()
        centerControllerInput(flush = false)
        stop("手柄已断开，等待重连后自动恢复", GameStatus.PAUSED)
        return false
    }

    private fun rebindController(attached: InputDevice, reason: String) {
        val oldId = deviceId
        val selected = profile ?: return
        val activeRegion = region ?: return
        val elapsed = controllerDropGuard.elapsedMs(SystemClock.uptimeMillis())
        if (!controllerDropGuard.isHolding) {
            releaseControllerContactsSafely()
        }
        if (oldId != null && oldId != attached.id) {
            service?.forgetDevice(oldId)
        }
        val prepared = runCatching {
            MappingEngine(selected, activeRegion.mapping, repository.calibration(attached))
        }.getOrElse {
            stop(it.message ?: "手柄重连后无法重建映射", GameStatus.PAUSED)
            return
        }
        controller.reset()
        manualStick.reset()
        panelContacts.reset()
        engine = prepared
        deviceId = attached.id
        boundDescriptor = attached.descriptor
        boundHasJoystickAxes = ControllerInput.hasJoystickAxes(attached)
        started = SystemClock.uptimeMillis()
        controllerDropGuard.reset()
        lastTargetCheck = 0L
        Log.i(TAG, "controller_rebound reason=$reason old=$oldId new=${attached.id} elapsedMs=$elapsed")
    }

    private fun stopSession(reason: String, status: GameStatus, afterRelease: (() -> Unit)? = null) {
        autoResume.resetWindow()
        if (status == GameStatus.STOPPED) {
            autoResume.cancel()
            waitingForInput = false
            disconnectedDot.hide()
        }
        if (afterRelease == null && switchingTo != null) {
            switchingTo = null
            if (reason.isNotBlank()) toast("切换失败 · $reason")
        }
        if (releasing) {
            if (status == GameStatus.STOPPED) {
                stopAfterRelease = true
                profile = null
                stopObserver()
            }
            return
        }
        val wasStarting = state.value.status == GameStatus.STARTING
        val current = backend
        val previousProfile = profile
        val recenterIds = if (!focusSuppressed) engine?.joystickId?.let(::setOf) ?: emptySet() else emptySet()
        val endingPausedSession = status == GameStatus.STOPPED && previousProfile != null &&
            state.value.status == GameStatus.PAUSED && !editingRequested
        ++token
        if (current != null || wasStarting) {
            val captureReleased = service?.capture(false) == true
            if (!captureReleased) Log.w(TAG, "capture_release_unconfirmed=true")
        }
        backend = null
        screenContacts = null
        engine = null
        region = null
        deviceId = null
        boundDescriptor = ""
        boundHasJoystickAxes = false
        lastJoystickContact = null
        controller.reset()
        controllerDropGuard.reset()
        panelContacts.reset()
        manualStick.reset()
        focusGuard.reset()
        focusSuppressed = false
        mutableInput.value = InputSnapshot()
        if (status == GameStatus.STOPPED) {
            profile = null
            stopObserver()
        }
        overlay?.clear()
        fun finish(error: String?) {
            main.removeCallbacks(slowRelease)
            releasing = false
            val label = when {
                error != null -> GameStatus.ERROR
                stopAfterRelease -> GameStatus.STOPPED
                waitingForInput -> GameStatus.PAUSED
                else -> status
            }
            stopAfterRelease = false
            val detail = when {
                error != null && shellBacked -> "未确认触点释放 · $error"
                error != null -> error
                waitingForInput -> "无障碍连接中断，等待重新连接"
                else -> reason
            }
            Log.i(TAG, "session_end status=$label detail=$detail")
            publish(label, detail)
            if ((current != null || endingPausedSession) &&
                (afterRelease == null || error != null || label != GameStatus.PAUSED)) {
                val action = if (label == GameStatus.PAUSED) "控制已暂停" else "控制已停止"
                toast(if (detail.isBlank()) action else "$action · $detail", previousProfile)
            }
            if (afterRelease != null && switchingTo != null) {
                if (error == null && label == GameStatus.PAUSED) {
                    afterRelease()
                } else {
                    switchingTo = null
                    if (error != null) toast("切换失败 · $error")
                }
            }
            if (waitingForInput && service?.ready == true) inputRestored()
            else if (observing) observeWindow()
        }
        if (current != null || wasStarting) {
            releasing = true
            publish(GameStatus.PAUSED, "正在释放触点")
            if (shellBacked) main.postDelayed(slowRelease, 2 * TOUCH_TIMEOUT_MS)
            if (shellBacked && afterRelease != null) ShellConnection.releaseForSwitch(recenterIds, ::finish)
            else if (shellBacked) ShellConnection.close(recenterIds, ::finish)
            else if (current != null) current.stop(recenterIds, ::finish) else finish(null)
        } else {
            finish(null)
        }
    }

    private fun resume() {
        val current = profile ?: return
        arm(current, choice)
    }

    private fun editFromOverlay() {
        val current = profile ?: return
        arm(current, choice, edit = true)
    }

    private fun showProfilePicker() {
        val current = profile ?: return
        if (releasing || switchingTo != null || state.value.status !in SWITCH_STATES) return
        val viewport = gameRegion(current) ?: return
        val profiles = repository.forGame(current.gamePackage)
        overlay?.chooseProfile(current, profiles, viewport.safe, ::switchProfile)
    }

    private fun switchProfile(id: String) {
        val current = profile ?: return
        val status = state.value.status
        if (id == current.id || releasing || switchingTo != null || status !in SWITCH_STATES) return
        val next = runCatching {
            repository.load(id).also { require(it.gamePackage == current.gamePackage) { "方案不适用于当前游戏" } }
        }.getOrElse {
            val message = it.message ?: "无法读取方案"
            stop(message, GameStatus.PAUSED)
            toast("无法切换方案 · $message")
            return
        }

        if (status == GameStatus.PAUSED || status == GameStatus.ERROR) {
            if (!saveSelectedProfile(next)) {
                publish(GameStatus.PAUSED, "无法保存所选方案")
                toast("切换失败 · 无法保存所选方案")
                return
            }
            publish(GameStatus.PAUSED, "已切换至 · ${next.name}")
            observeWindow()
            announceProfileSwitch(current, next)
            return
        }

        switchingTo = next
        stopSession("正在切换方案", GameStatus.PAUSED) {
            if (switchingTo !== next) return@stopSession
            val viewport = gameRegion(next)
            if (viewport == null) {
                stop("游戏窗口已变化，请回到横屏游戏后重试", GameStatus.PAUSED)
                return@stopSession
            }
            begin(next, viewport)
        }
    }

    private fun saveSelectedProfile(selected: Profile): Boolean {
        val previous = repository.selectedId
        return runCatching { repository.selectedId = selected.id }.fold(
            onSuccess = { profile = selected; true },
            onFailure = {
                if (repository.selectedId != previous) runCatching { repository.selectedId = previous }
                false
            },
        )
    }

    internal fun announceProfileSwitch(previous: Profile, selected: Profile) {
        if (previous.id != selected.id) toast("方案切换 · ${previous.name} → ${selected.name}")
    }

    private fun toast(message: String, target: Profile? = profile) {
        val viewport = target?.let(::gameRegion)?.safe
        if (viewport != null && overlay?.showNotice(message, viewport) == true) {
            noticeTarget = target
            return
        }
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
    }

    private fun startObserver() {
        if (!observing) {
            observing = true
            main.post(observer)
        }
    }

    private fun stopObserver() {
        observing = false
        main.removeCallbacks(observer)
    }

    // A paused session releases its backend. Check prerequisites only while its panel is visible.
    private fun canResume(): Boolean = pausedConnection ?: (
        ControllerInput.currentController() != null &&
            (choice == BackendChoice.ACCESSIBILITY || ShellConnection.available())
        ).also { pausedConnection = it }

    private fun observeWindow() {
        val selected = switchingTo ?: profile ?: return
        val status = state.value.status
        if (releasing) return
        val viewport = gameRegion(selected)
        if (status in ACTIVE_STATES) {
            val decision = focusGuard.evaluate(
                hasGameWindow = viewport != null,
                viewportChanged = viewport != null && region != null && region != viewport,
                pauseOnAppSwitch = repository.pauseOnAppSwitch,
                now = SystemClock.uptimeMillis(),
            )
            when (decision) {
                FocusDecision.HOLD_SUPPRESSED -> {
                    enterFocusSuppressed()
                    return
                }
                FocusDecision.PAUSE_LEFT_GAME -> {
                    autoResume.resetWindow()
                    overlay?.clear()
                    stop("游戏已失焦、锁屏或离开横屏", GameStatus.PAUSED)
                    return
                }
                FocusDecision.UPDATE_VIEWPORT -> {
                    val nextViewport = viewport ?: return
                    if (!updateViewport(selected, nextViewport)) return
                    if (!exitFocusSuppressed()) return
                }
                FocusDecision.ACTIVE -> {
                    if (!exitFocusSuppressed()) return
                }
            }
        }
        if (viewport == null) {
            autoResume.resetWindow()
            overlay?.clear()
            if (status == GameStatus.EDITING) {
                stop("游戏已失焦、锁屏或离开横屏", GameStatus.PAUSED)
            } else if (status == GameStatus.WAITING && SystemClock.uptimeMillis() - waitingSince > 60_000) {
                stop("未找到横屏游戏窗口，请重新开始", GameStatus.ERROR)
            }
            return
        }
        if (status == GameStatus.EDITING && region != viewport) {
            stop("游戏有效区域已变化，编辑已取消", GameStatus.PAUSED)
            return
        }
        when (status) {
            GameStatus.WAITING -> if (editingRequested) showEditor(selected, viewport) else begin(selected, viewport)
            GameStatus.READY, GameStatus.ACTIVE -> overlay?.controls(
                "暂停", status.panelStatus(backend != null), selected, viewport.toolbar,
                ::pause, ::stopFromOverlay, ::showProfilePicker,
                mappingViewport = viewport.mapping,
            )
            GameStatus.PAUSED, GameStatus.ERROR -> {
                var panel = status.panelStatus(service?.ready == true && status == GameStatus.PAUSED && canResume())
                val busy = waitingForInput || recovering.value || switchingTo != null ||
                    overlay?.choosingProfile == true || ProbeRuntime.hasSession
                if (autoResume.shouldResume(panel, viewport.mapping, busy, SystemClock.uptimeMillis())) {
                    // A cached yellow dot alone is insufficient to start a new touch session.
                    pausedConnection = null
                    if (service?.checkConnection() != true) return
                    if (canResume()) {
                        editingRequested = false
                        begin(selected, viewport)
                        return
                    }
                    panel = PanelStatus.REPAIR
                }
                overlay?.controls(
                    "继续", panel, selected, viewport.toolbar, ::resume, ::stopFromOverlay, ::showProfilePicker,
                    ::editFromOverlay, viewport.mapping,
                )
            }
            else -> Unit
        }
    }

    private fun stopFromOverlay() = stop()

    private fun showEditor(selected: Profile, viewport: GameRegion) {
        val currentOverlay = overlay ?: return
        region = viewport
        val editable = runCatching { repository.editable(selected.id) }.getOrElse {
            stop(it.message ?: "无法打开映射编辑", GameStatus.ERROR)
            return
        }
        publish(GameStatus.EDITING, selected.name, viewport = viewport.mapping)
        runCatching {
            currentOverlay.editor(
                selected, viewport.mapping,
                save = save@{ points, ranges ->
                    if (points.isEmpty() && ranges.isEmpty()) {
                        stop("映射位置未修改", GameStatus.PAUSED)
                        return@save
                    }
                    val entries = editable.getJSONArray("mappings")
                    for (index in 0 until entries.length()) {
                        val entry = entries.getJSONObject(index)
                        val id = entry.getString("id")
                        points[id]?.let { point ->
                            entry.getJSONObject("point").put("x", point.x.toDouble()).put("y", point.y.toDouble())
                        }
                        ranges[id]?.let { extent ->
                            entry.getJSONObject("rangeAt1200").put("left", extent.left.toDouble())
                                .put("right", extent.right.toDouble()).put("up", extent.up.toDouble())
                                .put("down", extent.down.toDouble())
                        }
                    }
                    val saved = repository.saveEdit(selected.id, editable)
                    profile = saved
                    stop("映射位置已保存", GameStatus.PAUSED)
                },
                cancel = { stop("编辑已取消", GameStatus.PAUSED) },
            )
        }.onFailure { stop(it.message ?: "无法打开编辑浮层", GameStatus.ERROR) }
    }

    private fun begin(selected: Profile, viewport: GameRegion) {
        val failureStatus = if (switchingTo === selected) GameStatus.PAUSED else GameStatus.ERROR
        val pendingService = boundService
        val capture = pendingService.get() ?: return
        val attached = ControllerInput.currentController()
        if (attached == null) {
            stop("未连接实体手柄", GameStatus.PAUSED)
            return
        }
        val targetUid = try {
            app.packageManager.getApplicationInfo(selected.gamePackage, 0).uid
        } catch (_: Exception) {
            stop("无法核实游戏应用身份", failureStatus)
            return
        }
        if (choice == BackendChoice.ACCESSIBILITY) shellBacked = false
        else if (ShellConnection.available()) shellBacked = true
        else {
            stop("Shizuku 不可用", failureStatus)
            return
        }
        val hybrid = repository.hybridTouch && shellBacked
        if (hybrid && !capture.canCaptureMainScreen()) {
            stop("当前系统未识别可并用的主屏触摸设备，可在设置关闭并用", failureStatus)
            return
        }
        val currentToken = ++token
        val backendName = when {
            hybrid -> "Shizuku · 手柄与触屏并用"
            shellBacked -> "Shizuku"
            else -> "无障碍 · 兼容性测试"
        }
        region = viewport
        deviceId = attached.id
        boundDescriptor = attached.descriptor
        boundHasJoystickAxes = ControllerInput.hasJoystickAxes(attached)
        controllerDropGuard.reset()
        lastJoystickContact = null
        publish(GameStatus.STARTING, "正在准备触控会话", backendName, viewport.mapping)
        fun fail(message: String) {
            if (currentToken == token) stop(message, failureStatus)
        }
        fun accepted() {
            if (currentToken == token && state.value.status == GameStatus.READY) {
                publish(GameStatus.ACTIVE, selected.name, backendName, viewport.mapping)
            }
        }
        fun ready(newBackend: TouchBackend) {
            if (currentToken != token) return
            if (gameRegion(selected) != viewport) {
                fail("启动时游戏窗口已变化")
                return
            }
            val prepared = runCatching {
                val nextEngine = MappingEngine(selected, viewport.mapping, repository.calibration(attached))
                check(pendingService.get()?.capture(true, screen = hybrid) == true) {
                    "未能确认无障碍输入，请检查连接后重试"
                }
                nextEngine
            }.getOrElse {
                fail(it.message ?: "无法初始化映射")
                return
            }
            val switched = switchingTo === selected
            val previous = profile
            if (switched && !saveSelectedProfile(selected)) {
                fail("无法保存所选方案")
                return
            }
            if (switched) switchingTo = null
            controller.reset()
            manualStick.reset()
            focusGuard.reset()
            focusSuppressed = false
            engine = prepared
            backend = newBackend
            started = SystemClock.uptimeMillis()
            hadContacts = false
            lastTargetCheck = 0L
            screenContacts = if (hybrid) ScreenContacts() else null
            Log.i(TAG, "session_ready profile=${selected.id} backend=$backendName viewport=${viewport.safe} " +
                "mappingViewport=${viewport.mapping} device=${attached.id}")
            publish(GameStatus.READY, if (hybrid) "等待手柄或触屏动作" else "等待手柄动作", backendName, viewport.mapping)
            observeWindow()
            if (currentToken == token) {
                if (switched && previous != null) announceProfileSwitch(previous, selected)
                else toast("已开始控制 · ${selected.name}")
            }
            tick(currentToken)
        }
        if (shellBacked) ShellConnection.backend(app, targetUid, ::ready, ::fail, ::accepted, selected.gamePackage)
        else ready(AccessibilityTouchBackend(capture, ::fail, ::accepted))
    }

    private fun tick(currentToken: Int) {
        if (currentToken != token || backend == null) return
        render()
        if (currentToken == token) main.postDelayed({ tick(currentToken) }, 16L)
    }

    private fun render(checkTarget: Boolean = false) {
        val activeDeviceId = deviceId
        val activeDevice = activeDeviceId?.let(InputDevice::getDevice)
        val activeValid = activeDevice != null && ControllerInput.isController(activeDevice)
        if (controllerDropGuard.isHolding) {
            val replacement = if (activeValid && (!boundHasJoystickAxes || ControllerInput.hasJoystickAxes(activeDevice))) {
                activeDevice
            } else {
                findReplacementController()
            }
            if (replacement != null) {
                rebindController(replacement, "render_rebind")
            } else {
                handleControllerMissing("render_hold")
                return
            }
        } else if (activeDeviceId != null && !activeValid) {
            val replacement = findReplacementController()
            if (replacement != null && replacement.id != activeDeviceId) {
                rebindController(replacement, "render_replace")
            } else {
                handleControllerMissing("render_missing")
                return
            }
        }
        if (focusSuppressed) {
            hadContacts = false
            lastJoystickContact = null
            backend?.frame(emptyList())
            return
        }
        val now = SystemClock.uptimeMillis()
        val activeEngine = engine ?: return
        val rawGenerated = activeEngine.frame(controller.state, now)
        val generated = if (screenContacts != null && activeEngine.joystickId != null &&
            !manualStick.allowControllerStick(activeEngine.isLeftNeutral(controller.state))) {
            rawGenerated.filterNot { it.id == activeEngine.joystickId }
        } else {
            rawGenerated
        }
        val controllerContacts = panelContacts.filter(generated) { overlay?.covers(it) == true }
        lastJoystickContact = activeEngine.joystickId?.let { id ->
            controllerContacts.firstOrNull { it.id == id }
        }
        val contacts = screenContacts?.combine(controllerContacts) ?: controllerContacts
        if (contacts.isNotEmpty() && (checkTarget || !hadContacts || now - lastTargetCheck >= 48)) {
            val selected = profile ?: return
            val currentViewport = gameRegion(selected)
            val decision = focusGuard.evaluate(
                hasGameWindow = currentViewport != null,
                viewportChanged = currentViewport != null && currentViewport != region,
                pauseOnAppSwitch = repository.pauseOnAppSwitch,
                now = now,
            )
            when (decision) {
                FocusDecision.ACTIVE -> lastTargetCheck = now
                FocusDecision.HOLD_SUPPRESSED -> {
                    enterFocusSuppressed()
                    return
                }
                FocusDecision.UPDATE_VIEWPORT -> {
                    val nextViewport = currentViewport ?: return
                    if (!updateViewport(selected, nextViewport)) return
                }
                FocusDecision.PAUSE_LEFT_GAME -> {
                    stop("触控前检查发现游戏已失焦或区域变化", GameStatus.PAUSED)
                    return
                }
            }
        }
        hadContacts = contacts.isNotEmpty()
        backend?.frame(contacts)
    }

    private fun gameRegion(selected: Profile): GameRegion? {
        val capture = service?.takeIf { it.ready } ?: return null
        return try {
            readGameRegion(capture, selected)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Game window unavailable", failure)
            null
        }
    }

    private fun readGameRegion(capture: ControllerService, selected: Profile): GameRegion? {
        if (!app.getSystemService(PowerManager::class.java).isInteractive ||
            app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        val windows = capture.windows
        if (windows.any { it.displayId == 0 && it.isFocused &&
                it.type != AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }) return null
        val window = windows.firstOrNull {
            it.displayId == 0 && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
        }?.takeIf { it.root?.packageName?.toString() == selected.gamePackage } ?: return null
        val bounds = Rect()
        window.getBoundsInScreen(bounds)
        val metrics = capture.getSystemService(WindowManager::class.java).maximumWindowMetrics
        val screen = metrics.bounds
        val cutout = metrics.windowInsets.getInsets(WindowInsets.Type.displayCutout())
        val windowRight = minOf(bounds.right, screen.right)
        val safeBounds = Rect(screen.left + cutout.left, screen.top + cutout.top,
            screen.right - cutout.right, screen.bottom - cutout.bottom)
        if (!bounds.intersect(safeBounds) || bounds.width() <= bounds.height() || bounds.height() <= 1) return null
        val safe = Viewport(bounds.left, bounds.top, bounds.width(), bounds.height())
        // The Arena HUD stays fixed when the camera cutout changes sides.
        val mapping = if (selected.id == ProfileRepository.ARENA_ID) {
            safe.withLeftCutoutReference(cutout.left, cutout.right, windowRight)
        } else safe
        val toolbar = if (bounds == safeBounds) {
            Viewport(screen.left, screen.top, screen.width(), screen.height())
        } else safe
        return GameRegion(safe, mapping, toolbar)
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        val device = InputDevice.getDevice(deviceId) ?: return
        if (!ControllerInput.isController(device)) return
        pausedConnection = null
        val activeId = this.deviceId
        if (backend != null && !releasing && activeId != null && activeId != deviceId) {
            val active = InputDevice.getDevice(activeId)
            val activeMissing = active == null || !ControllerInput.isController(active)
            val sameDescriptor = boundDescriptor.isNotBlank() && boundDescriptor == device.descriptor &&
                ControllerInput.hasJoystickAxes(device)
            if (activeMissing || controllerDropGuard.isHolding || sameDescriptor) {
                rebindController(device, "device_added")
                return
            }
        } else if (backend != null && !releasing && activeId == deviceId && controllerDropGuard.isHolding) {
            rebindController(device, "device_readded_same_id")
            return
        }
        val target = profile ?: runCatching { repository.load(repository.selectedId) }.getOrNull()
        toast("手柄已连接 · ${device.name}", target)
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        service?.forgetDevice(deviceId)
        pausedConnection = null
        autoResume.resetWindow()
        if (deviceId == this.deviceId) {
            if (backend != null && !releasing) {
                handleControllerMissing("device_removed")
            } else {
                centerControllerInput(flush = false)
                stop("手柄已断开，等待重连后自动恢复", GameStatus.PAUSED)
            }
        } else if (screenContacts?.usesDevice(deviceId) == true) {
            stop("触摸设备已断开", GameStatus.PAUSED)
        }
    }

    override fun onInputDeviceChanged(deviceId: Int) {
        pausedConnection = null
        autoResume.resetWindow()
        if (deviceId == this.deviceId) {
            val device = InputDevice.getDevice(deviceId)
            val stillController = ControllerInput.isController(device)
            val hasAxes = ControllerInput.hasJoystickAxes(device)
            if (controllerDropGuard.shouldIgnoreDeviceChange(stillController, boundHasJoystickAxes, hasAxes)) {
                Log.i(TAG, "controller_change_kept device=$deviceId hasAxes=$hasAxes")
                return
            }
            if (backend != null && !releasing) {
                handleControllerMissing("device_changed")
            } else {
                centerControllerInput(flush = false)
                stop("手柄能力已变化，正在重新识别", GameStatus.PAUSED)
            }
        }
    }

    private fun publish(status: GameStatus, detail: String, backend: String = "", viewport: Viewport? = null) {
        if (status == GameStatus.ERROR) autoResume.cancel()
        val next = GameSnapshot(status, detail, backend, viewport)
        if (mutableState.value == next) return
        pausedConnection = null
        mutableState.value = next
        val entry = listOf(status.label, detail, backend).filter(String::isNotBlank).joinToString(" · ")
        val timestamped = "${LocalDateTime.now().format(logTimestamp)}  $entry"
        mutableLog.value = (mutableLog.value + timestamped).takeLast(MAX_LOG_ENTRIES)
        Log.i(TAG, entry)
    }

    private const val MAX_LOG_ENTRIES = 500
    private val ACTIVE_STATES = setOf(GameStatus.STARTING, GameStatus.READY, GameStatus.ACTIVE)
    private val SWITCH_STATES = setOf(GameStatus.READY, GameStatus.ACTIVE, GameStatus.PAUSED, GameStatus.ERROR)
}
