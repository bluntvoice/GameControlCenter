package io.github.bluntvoice.androidgamepad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusGuardTest {
    @Test fun defaultNoAutoPauseSuppressesContactsAndResumesCleanly() {
        val guard = FocusGuard(graceMs = 800L)
        assertEquals(FocusDecision.ACTIVE, guard.evaluate(hasGameWindow = true, viewportChanged = false, pauseOnAppSwitch = false, now = 0))
        // Switching out keeps session alive with suppressed contacts even well past the grace window.
        assertEquals(FocusDecision.HOLD_SUPPRESSED, guard.evaluate(hasGameWindow = false, viewportChanged = false, pauseOnAppSwitch = false, now = 100))
        assertEquals(FocusDecision.HOLD_SUPPRESSED, guard.evaluate(hasGameWindow = false, viewportChanged = false, pauseOnAppSwitch = false, now = 10_000))
        // Returning with the same viewport immediately resumes.
        assertEquals(FocusDecision.ACTIVE, guard.evaluate(hasGameWindow = true, viewportChanged = false, pauseOnAppSwitch = false, now = 10_200))
        // Returning with a changed viewport requests seamless remap instead of pausing.
        assertEquals(FocusDecision.UPDATE_VIEWPORT, guard.evaluate(hasGameWindow = true, viewportChanged = true, pauseOnAppSwitch = false, now = 10_500))
    }

    @Test fun autoPauseEnabledDebouncesTransientFocusLoss() {
        val guard = FocusGuard(graceMs = 800L)
        assertEquals(FocusDecision.HOLD_SUPPRESSED, guard.evaluate(hasGameWindow = false, viewportChanged = false, pauseOnAppSwitch = true, now = 1000))
        assertEquals(FocusDecision.HOLD_SUPPRESSED, guard.evaluate(hasGameWindow = false, viewportChanged = false, pauseOnAppSwitch = true, now = 1799))
        // Brief blip recovers before grace period expires.
        assertEquals(FocusDecision.ACTIVE, guard.evaluate(hasGameWindow = true, viewportChanged = false, pauseOnAppSwitch = true, now = 1800))
        // Sustained loss triggers pause once grace window elapses.
        assertEquals(FocusDecision.HOLD_SUPPRESSED, guard.evaluate(hasGameWindow = false, viewportChanged = false, pauseOnAppSwitch = true, now = 2000))
        assertEquals(FocusDecision.PAUSE_LEFT_GAME, guard.evaluate(hasGameWindow = false, viewportChanged = false, pauseOnAppSwitch = true, now = 2800))
    }

    @Test fun connectionVerifierToleratesSingleTransientNullRead() {
        val verifier = ConnectionVerifier(maxTransientMisses = 2)
        assertTrue(verifier.stillConnected(readSucceeded = true, matches = true))
        assertTrue(verifier.stillConnected(readSucceeded = false, matches = false))
        assertTrue(verifier.stillConnected(readSucceeded = true, matches = true))
        assertTrue(verifier.stillConnected(readSucceeded = false, matches = false))
        assertFalse(verifier.stillConnected(readSucceeded = false, matches = false))
        assertFalse(verifier.stillConnected(readSucceeded = true, matches = false))
    }

    @Test fun controllerDropGuardHoldsBriefReconnectsAndExpiresAfterGrace() {
        val guard = ControllerDropGuard(graceMs = 2500L)
        assertFalse(guard.isHolding)
        assertTrue(guard.shouldHold(now = 1000L))
        assertTrue(guard.isHolding)
        // Observed Xbox BLE reconnects ranged from 39ms to 1440ms.
        assertTrue(guard.shouldHold(now = 1039L))
        assertTrue(guard.shouldHold(now = 2440L))
        assertTrue(guard.shouldHold(now = 3499L))
        assertFalse(guard.shouldHold(now = 3500L))

        guard.reset()
        assertFalse(guard.isHolding)
        assertTrue(guard.shouldHold(now = 10_000L))
        assertEquals(0L, guard.elapsedMs(now = 10_000L))
        assertEquals(74L, guard.elapsedMs(now = 10_074L))
    }

    @Test fun controllerDropGuardKeepsValidDeviceChangesAndMatchesDescriptor() {
        val guard = ControllerDropGuard()
        assertTrue(guard.shouldIgnoreDeviceChange(stillController = true, hadJoystickAxes = true, hasJoystickAxes = true))
        assertFalse(guard.shouldIgnoreDeviceChange(stillController = true, hadJoystickAxes = true, hasJoystickAxes = false))
        assertFalse(guard.shouldIgnoreDeviceChange(stillController = false, hadJoystickAxes = true, hasJoystickAxes = true))
        assertTrue(guard.shouldIgnoreDeviceChange(stillController = true, hadJoystickAxes = false, hasJoystickAxes = false))

        assertTrue(guard.matchesReplacement("abc", "abc", candidateHasJoystickAxes = true))
        assertFalse(guard.matchesReplacement("abc", "xyz", candidateHasJoystickAxes = true))
        assertFalse(guard.matchesReplacement("abc", "abc", candidateHasJoystickAxes = false))
        assertTrue(guard.matchesReplacement("", "xyz", candidateHasJoystickAxes = true))
    }
}
