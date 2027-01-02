package io.github.bluntvoice.androidgamepad

internal const val APP_SWITCH_GRACE_MS = 800L
internal const val CONTROLLER_RECONNECT_GRACE_MS = 2500L

internal enum class FocusDecision {
    ACTIVE,
    HOLD_SUPPRESSED,
    PAUSE_LEFT_GAME,
    UPDATE_VIEWPORT,
}

/**
 * Decides how an active control session reacts to transient focus loss or switching apps.
 * When [pauseOnAppSwitch] is false (default), leaving the game keeps the session connected
 * while suppressing touch injection into other apps.
 */
internal class FocusGuard(private val graceMs: Long = APP_SWITCH_GRACE_MS) {
    private var lostSince: Long? = null

    fun reset() {
        lostSince = null
    }

    fun evaluate(
        hasGameWindow: Boolean,
        viewportChanged: Boolean,
        pauseOnAppSwitch: Boolean,
        now: Long,
    ): FocusDecision {
        if (hasGameWindow) {
            lostSince = null
            return if (viewportChanged) FocusDecision.UPDATE_VIEWPORT else FocusDecision.ACTIVE
        }
        if (!pauseOnAppSwitch) {
            lostSince = null
            return FocusDecision.HOLD_SUPPRESSED
        }
        val since = lostSince ?: now.also { lostSince = it }
        return if (now - since >= graceMs) FocusDecision.PAUSE_LEFT_GAME else FocusDecision.HOLD_SUPPRESSED
    }
}

/**
 * Tolerates transient null reads of AccessibilityServiceInfo while immediately failing
 * on explicit configuration mismatches.
 */
internal class ConnectionVerifier(private val maxTransientMisses: Int = 2) {
    private var misses = 0

    fun reset() {
        misses = 0
    }

    fun stillConnected(readSucceeded: Boolean, matches: Boolean): Boolean {
        if (readSucceeded) {
            misses = 0
            return matches
        }
        misses++
        return misses < maxTransientMisses
    }
}

/**
 * Holds an active touch session across brief BLE supervision-timeout reconnects
 * (observed 39ms–1.4s on Xbox Wireless Controller) instead of tearing down Shizuku
 * and flashing pause UI. Virtual contacts are always recentered and lifted immediately
 * while holding so characters never keep running.
 */
internal class ControllerDropGuard(private val graceMs: Long = CONTROLLER_RECONNECT_GRACE_MS) {
    private var missingSince: Long? = null
    val isHolding get() = missingSince != null

    fun reset() {
        missingSince = null
    }

    fun elapsedMs(now: Long): Long = missingSince?.let { (now - it).coerceAtLeast(0L) } ?: 0L

    /** Returns true while still inside the reconnect grace window; false once expired. */
    fun shouldHold(now: Long): Boolean {
        val since = missingSince ?: now.also { missingSince = it }
        return now - since < graceMs
    }

    fun shouldIgnoreDeviceChange(
        stillController: Boolean,
        hadJoystickAxes: Boolean,
        hasJoystickAxes: Boolean,
    ): Boolean = stillController && (!hadJoystickAxes || hasJoystickAxes)

    fun matchesReplacement(
        boundDescriptor: String,
        candidateDescriptor: String,
        candidateHasJoystickAxes: Boolean,
    ): Boolean = (boundDescriptor.isNotBlank() && boundDescriptor == candidateDescriptor && candidateHasJoystickAxes) ||
        (boundDescriptor.isBlank() && candidateHasJoystickAxes)
}
