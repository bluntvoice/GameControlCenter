package io.github.bluntvoice.androidgamepad

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

class ControllerService : AccessibilityService() {
    private val consumed = mutableSetOf<Pair<Int, Int>>()
    private val binding = InputBinding(::configure)
    private val connectionVerifier = ConnectionVerifier()
    private val capturing get() = binding.current.joystick
    private val capturingScreen get() = binding.current.screen
    private val main = Handler(Looper.getMainLooper())
    private var retries = 0
    private var nextRecovery = 0L
    private val retry = Runnable {
        if (GameSession.service === this) {
            checkConnection()
            keepInputServiceInForeground()
        }
    }
    private var inForeground = false
    internal var overlay: GameOverlay? = null
        private set
    internal val protectedInForeground get() = inForeground
    internal val ready get() = GameSession.service === this && binding.ready

    override fun onServiceConnected() {
        super.onServiceConnected()
        val previous = GameSession.service
        if (previous !== this) {
            previous?.disconnect()
            ProbeRuntime.initialize(application)
            GameSession.serviceConnected(this)
            overlay = GameOverlay(this, GameSession.repository)
        }
        retries = 0
        checkConnection()
        keepInputServiceInForeground()
    }

    private fun retryLater() {
        if (GameSession.service !== this || main.hasCallbacks(retry) || retries >= RETRY_MS.size) return
        main.postDelayed(retry, RETRY_MS[retries++])
    }

    // After the short retry sequence, use actual availability events instead of an idle timer.
    internal fun recoverIfNeeded() {
        if (GameSession.service !== this || (ready && inForeground) || main.hasCallbacks(retry)) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now < nextRecovery) return
        nextRecovery = now + 15_000L
        main.post(retry)
    }

    internal fun keepInputServiceInForeground() {
        if (GameSession.service !== this || inForeground) return
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(
                INPUT_CHANNEL, getString(R.string.input_channel_name), NotificationManager.IMPORTANCE_LOW,
            ))
            val openConsole = PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = Notification.Builder(this, INPUT_CHANNEL)
                .setSmallIcon(R.drawable.ic_gamepad_notification)
                .setContentTitle(getString(R.string.service_name))
                .setContentText(getString(R.string.input_notification_text))
                .setContentIntent(openConsole)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
            startForeground(INPUT_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            inForeground = true
            if (ready) retries = 0
            Log.i(TAG, "Input service promoted to foreground")
        } catch (failure: IllegalStateException) {
            Log.w(TAG, "Foreground protection unavailable", failure)
            retryLater()
        } catch (failure: SecurityException) {
            Log.w(TAG, "Foreground protection denied", failure)
        }
    }

    private fun readInfo() = try {
        serviceInfo
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Cannot query accessibility connection", failure)
        null
    }

    private fun AccessibilityServiceInfo.matches(config: CaptureConfig) =
        config.matches(motionEventSources, flags and FILTER_KEYS != 0)

    private fun configure(config: CaptureConfig): Boolean {
        val info = readInfo() ?: return false
        if (info.matches(config)) return true
        return try {
            info.setMotionEventSources(config.sources)
            info.flags = if (config.filterKeys) info.flags or FILTER_KEYS else info.flags and FILTER_KEYS.inv()
            serviceInfo = info
            readInfo()?.matches(config) == true
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Cannot configure accessibility input", failure)
            false
        }
    }

    internal fun checkConnection(): Boolean {
        if (GameSession.service !== this) return false
        val wasReady = ready
        val info = readInfo()
        if (info == null && wasReady && connectionVerifier.stillConnected(readSucceeded = false, matches = false)) {
            retryLater()
            return true
        }
        val matches = info?.matches(binding.current) == true
        connectionVerifier.stillConnected(readSucceeded = info != null, matches = matches)
        if (!binding.verify(matches)) {
            if (wasReady) {
                GameSession.inputUnavailable()
                if (ProbeRuntime.hasSession) ProbeRuntime.stop("无障碍输入不可用")
            }
            retryLater()
            return false
        }
        GameSession.inputRestored()
        if (inForeground) retries = 0
        return true
    }

    fun capture(enabled: Boolean, screen: Boolean = false): Boolean {
        if (GameSession.service !== this) return false
        val request = CaptureConfig(enabled, enabled && screen, enabled || consumed.isNotEmpty())
        if (binding.apply(request)) return true
        Log.w(TAG, "Input configuration not confirmed: $request")
        if (!enabled) {
            main.removeCallbacks(retry)
            main.postDelayed(retry, 50L)
        } else {
            retryLater()
        }
        return false
    }

    fun forgetDevice(deviceId: Int) {
        if (consumed.removeAll { it.first == deviceId } && !capturing) capture(false)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (GameSession.service !== this) return false
        val id = event.deviceId to event.keyCode
        val wasConsumed = id in consumed
        val game = capturing && GameSession.accepts(event.deviceId)
        val probe = capturing && ProbeRuntime.accepts(event.deviceId)
        if (game) GameSession.key(event)
        else if (probe) ProbeRuntime.key(event, "AccessibilityService")
        if (event.action == KeyEvent.ACTION_UP && wasConsumed) {
            consumed.remove(id)
            if (!capturing) capture(false)
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && (game || probe) &&
            event.keyCode in ControllerInput.BUTTONS && (event.repeatCount == 0 || wasConsumed) &&
            (if (game) GameSession.isSessionPress(event) else ProbeRuntime.isSessionPress(event))) {
            consumed.add(id)
            return true
        }
        return wasConsumed
    }

    override fun onMotionEvent(event: MotionEvent) {
        if (!ready || !capturing) return
        if (capturingScreen && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            if (event.deviceId <= 0) return
            val device = event.device
            if (device != null && !device.isVirtual && usesMainDisplay(device)) {
                GameSession.screenMotion(event)
            } else {
                GameSession.stop("触摸设备已变化，已恢复系统触控", GameStatus.PAUSED)
            }
            return
        }
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (GameSession.accepts(event.deviceId)) GameSession.motionCancel(event.deviceId)
            return
        }
        if (GameSession.accepts(event.deviceId)) GameSession.motion(event)
        else if (ProbeRuntime.accepts(event.deviceId)) ProbeRuntime.motion(event, "AccessibilityService")
        else GameSession.unexpectedControllerMotion(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        recoverIfNeeded()
        if (ready) GameSession.windowChanged()
    }

    override fun onInterrupt() {
        // Android interrupts feedback independently of the service binding.
        if (GameSession.service !== this) return
        GameSession.clearFeedback()
        checkConnection()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GamepadInputService"
        private const val INPUT_CHANNEL = "gamepad-input"
        private const val INPUT_NOTIFICATION = 401
        private const val FILTER_KEYS = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        private val RETRY_MS = longArrayOf(250, 1_000, 3_000, 8_000)

        internal fun isEnabledInSettings(context: Context): Boolean {
            val component = ComponentName(context, ControllerService::class.java)
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
        }

        // Public since API 37. Keep compiling the rest of the app against API 35.
        private val associatedDisplayId by lazy {
            runCatching { InputDevice::class.java.getMethod("getAssociatedDisplayId") }.getOrNull()
        }

        private fun usesMainDisplay(device: InputDevice): Boolean =
            runCatching { associatedDisplayId?.invoke(device) == Display.DEFAULT_DISPLAY }.getOrDefault(false)
    }

    fun canCaptureMainScreen(): Boolean {
        if (Build.VERSION.SDK_INT < 37 ||
            getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) return false
        val input = getSystemService(InputManager::class.java)
        return input.inputDeviceIds.any { id ->
            val device = input.getInputDevice(id) ?: return@any false
            !device.isVirtual && device.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) && usesMainDisplay(device)
        }
    }

    private fun disconnect() {
        consumed.clear()
        try {
            if (GameSession.service === this && ProbeRuntime.hasSession) {
                ProbeRuntime.stop("无障碍服务已断开")
            }
        } finally {
            GameSession.serviceDisconnected(this)
            main.removeCallbacks(retry)
            overlay?.clear()
            overlay = null
            if (inForeground) {
                inForeground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }
}
