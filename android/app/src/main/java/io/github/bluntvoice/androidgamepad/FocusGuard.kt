package io.github.bluntvoice.androidgamepad

internal const val APP_SWITCH_GRACE_MS = 800L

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
