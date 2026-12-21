package io.github.bluntvoice.androidgamepad

import android.view.InputDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputBindingTest {
    private val hybrid = CaptureConfig(joystick = true, screen = true)

    @Test fun repeatedConnectionAndFeedbackInterruptKeepConfirmedCapture() {
        val writes = mutableListOf<CaptureConfig>()
        val binding = InputBinding { writes.add(it) }
        assertTrue(binding.apply(hybrid))
        repeat(3) { assertTrue(binding.verify(matches = true)) }
        assertEquals(hybrid, binding.current)
        assertEquals(listOf(hybrid), writes)
    }

    @Test fun missingScreenOrKeyFilterCannotConfirmHybridMode() {
        val joystick = InputDevice.SOURCE_JOYSTICK
        val both = joystick or InputDevice.SOURCE_TOUCHSCREEN
        assertTrue(hybrid.matches(both, true))
        assertFalse(hybrid.matches(joystick, true))
        assertFalse(hybrid.matches(both, false))
        assertFalse(CaptureConfig().matches(both, false))
    }

    @Test fun failedStartNeverEnablesLocalCapture() {
        val binding = InputBinding { it == CaptureConfig() }
        assertTrue(binding.verify(matches = true))
        assertFalse(binding.apply(hybrid))
        assertFalse(binding.ready)
        assertEquals(CaptureConfig(), binding.current)
    }

    @Test fun lostActiveBindingRecoversToIdleOnly() {
        val writes = mutableListOf<CaptureConfig>()
        val binding = InputBinding { writes.add(it) }
        assertTrue(binding.apply(hybrid))
        assertFalse(binding.verify(matches = false))
        assertFalse(binding.ready)
        assertFalse(binding.current.screen)
        assertTrue(binding.verify(matches = false))
        assertEquals(listOf(hybrid, CaptureConfig()), writes)
        assertTrue(binding.ready)
        assertFalse(binding.current.joystick)
    }

    @Test fun failedReleaseRetriesNeutralConfiguration() {
        var reachable = true
        val binding = InputBinding { reachable }
        assertTrue(binding.apply(hybrid))
        reachable = false
        assertFalse(binding.apply(CaptureConfig()))
        assertFalse(binding.verify(matches = false))
        reachable = true
        assertTrue(binding.verify(matches = false))
        assertEquals(CaptureConfig(), binding.current)
    }

    @Test fun pauseCanKeepOnlyKeyUpFiltering() {
        val releaseKeys = CaptureConfig(filterKeys = true)
        assertTrue(releaseKeys.matches(0, true))
        assertFalse(releaseKeys.matches(0, false))
        assertFalse(releaseKeys.joystick)
        assertFalse(releaseKeys.screen)
    }

    @Test fun idleThrottlingPreservesReleaseAndWatchdogHeartbeats() {
        val gate = IdleFrameGate()
        assertTrue(gate.shouldSend(true, 0))
        assertFalse(gate.shouldSend(true, 299))
        assertTrue(gate.shouldSend(true, 300))
        assertTrue(gate.shouldSend(false, 301))
        assertTrue(gate.shouldSend(false, 302))
        assertTrue(gate.shouldSend(true, 303))
        assertFalse(gate.shouldSend(true, 304))
        assertTrue(gate.shouldSend(true, 603))
    }
}
