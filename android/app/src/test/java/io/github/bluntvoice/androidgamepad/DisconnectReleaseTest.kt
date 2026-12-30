package io.github.bluntvoice.androidgamepad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisconnectReleaseTest {
    private val area = Viewport(40, 30, 1304, 600)
    private val stick = Mapping("left", Action.JOYSTICK, Point(.2f, .7f), extent = Extent(90f, 90f, 90f, 90f))
    private val camera = Mapping("right", Action.CAMERA, Point(.7f, .5f))
    private val hold = Mapping("LB", Action.HOLD, Point(.8f, .6f), Button.LB)

    @Test fun releaseAllRecentersOnlyJoystickAndLiftsCleanlyWithUp() {
        val stream = PointerStream()
        val anchor = Point(200f, 450f)
        val pushed = Point(245f, 450f)
        val camAnchor = Point(900f, 350f)
        val camMoved = Point(960f, 350f)
        assertTrue(stream.render(listOf(
            Contact("left", anchor, anchor),
            Contact("right", camAnchor, camAnchor),
        )) { true })
        assertTrue(stream.render(listOf(
            Contact("left", pushed, anchor),
            Contact("right", camMoved, camAnchor),
        )) { true })

        val events = mutableListOf<TouchEvent>()
        assertTrue(stream.releaseAll(setOf("left"), events::add))
        assertFalse(stream.hasActive)
        assertEquals(listOf(TouchAction.MOVE, TouchAction.POINTER_UP, TouchAction.UP), events.map(TouchEvent::action))
        assertEquals(anchor, events[0].pointers[0].point)
        assertEquals(camMoved, events[0].pointers[1].point)
        assertEquals(anchor, events.last().pointers.single().point)
    }

    @Test fun releaseAllEmitsNothingWhenNoPointersAreActive() {
        val stream = PointerStream()
        val events = mutableListOf<TouchEvent>()
        assertTrue(stream.releaseAll(setOf("left"), events::add))
        assertTrue(events.isEmpty())
    }

    @Test fun failedCancelRetainsActivePointersForRetry() {
        val stream = PointerStream()
        val anchor = Point(200f, 450f)
        assertTrue(stream.render(listOf(Contact("left", anchor, anchor))) { true })
        assertTrue(stream.render(listOf(Contact("left", Point(240f, 450f), anchor))) { true })

        assertFalse(stream.cancel { false })
        assertTrue(stream.hasActive)

        val retried = mutableListOf<TouchEvent>()
        assertTrue(stream.cancel { retried.add(it); true })
        assertFalse(stream.hasActive)
        assertEquals(listOf(TouchAction.CANCEL), retried.map(TouchEvent::action))
        assertEquals(listOf(0), retried.single().pointers.map(Pointer::id))
    }

    @Test fun failedReleaseAllStillAllowsCancelFallback() {
        val stream = PointerStream()
        val anchor = Point(200f, 450f)
        assertTrue(stream.render(listOf(Contact("left", anchor, anchor))) { true })
        assertTrue(stream.render(listOf(Contact("left", Point(240f, 450f), anchor))) { true })

        assertFalse(stream.releaseAll(setOf("left")) { it.action != TouchAction.UP })
        assertTrue(stream.hasActive)

        val fallback = mutableListOf<TouchEvent>()
        assertTrue(stream.cancel { fallback.add(it); true })
        assertFalse(stream.hasActive)
        assertEquals(TouchAction.CANCEL, fallback.single().action)
        assertEquals(anchor, fallback.single().pointers.single().point)
    }

    @Test fun nonZeroCalibrationDoesNotProducePhantomStickBeforeRealMotion() {
        val profile = Profile("test", 1, "Test", "test.game", Parameters(leftDeadzone = .10f), listOf(stick, camera, hold))
        val engine = MappingEngine(profile, area, Calibration(leftCenter = Point(.20f, -.18f)))

        val resetState = ControllerState(hasMotion = false)
        assertTrue(engine.isLeftNeutral(resetState))
        assertTrue(engine.frame(resetState, 0).isEmpty())

        val buttonBeforeMotion = ControllerState(buttons = setOf(Button.LB), hasMotion = false)
        assertEquals(listOf("LB"), engine.frame(buttonBeforeMotion, 16).map(Contact::id))

        val centeredRealSample = ControllerState(left = Point(.20f, -.18f), hasMotion = true)
        assertTrue(engine.isLeftNeutral(centeredRealSample))
        assertTrue(engine.frame(centeredRealSample, 32).isEmpty())

        val pushedRealSample = ControllerState(left = Point(1f, -.18f), hasMotion = true)
        assertFalse(engine.isLeftNeutral(pushedRealSample))
        assertEquals(listOf("left"), engine.frame(pushedRealSample, 48).map(Contact::id))
    }

    @Test fun manualFingerInJoystickZoneOverridesUntilStickReturnsNeutral() {
        val override = ManualStickOverride()
        val anchor = Point(200f, 450f)
        val radius = 120f

        assertTrue(override.allowControllerStick(stickIsNeutral = false))

        // Touching the right side (skills/camera) does not interfere with the left joystick.
        override.onScreenContacts(listOf(Contact("f1", Point(1000f, 450f))), anchor, radius)
        assertTrue(override.allowControllerStick(stickIsNeutral = false))

        // Touching inside the left joystick zone immediately suppresses controller left stick.
        override.onScreenContacts(listOf(Contact("f1", Point(230f, 440f))), anchor, radius)
        assertFalse(override.allowControllerStick(stickIsNeutral = false))
        assertFalse(override.allowControllerStick(stickIsNeutral = true))

        // Lifting finger keeps controller left stick blocked while physical stick is still deflected.
        override.onScreenContacts(emptyList(), anchor, radius)
        assertFalse(override.allowControllerStick(stickIsNeutral = false))

        // Once physical stick passes through neutral, controller left stick control resumes.
        assertTrue(override.allowControllerStick(stickIsNeutral = true))
        assertTrue(override.allowControllerStick(stickIsNeutral = false))
    }

    @Test fun manualOverrideReleasesWhenOnlyLeftFingerLiftsWhileRightFingerRemainsHeld() {
        val override = ManualStickOverride()
        val anchor = Point(200f, 450f)
        val radius = 120f
        val leftFinger = Contact("front-touch:9:1:0", Point(220f, 450f))
        val rightFinger = Contact("front-touch:9:1:1", Point(1000f, 500f))

        override.onScreenContacts(listOf(leftFinger, rightFinger), anchor, radius)
        assertFalse(override.allowControllerStick(stickIsNeutral = true))

        // Lifting only the left finger while keeping the right finger held transitions to waitingNeutral.
        override.onScreenContacts(listOf(rightFinger), anchor, radius)
        assertFalse(override.allowControllerStick(stickIsNeutral = false))
        assertTrue(override.allowControllerStick(stickIsNeutral = true))
    }

    @Test fun screenContactsCancelClearsEvenWithDifferentDownTimeOnSameDevice() {
        val screen = ScreenContacts()
        assertTrue(screen.update(9, 100L, TouchAction.DOWN, 0, listOf(Pointer(0, Point(200f, 450f)))))
        assertEquals(1, screen.activeContacts().size)
        assertTrue(screen.update(9, 999L, TouchAction.CANCEL, 0, emptyList()))
        assertTrue(screen.activeContacts().isEmpty())
    }
}
