package io.github.bluntvoice.androidgamepad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeHealthTest {
    @Test fun memoryCheckIsBoundedEvenWithFrequentWindowEvents() {
        val memory = OverlayMemory()
        assertTrue(memory.shouldCheck(100))
        for (now in 101L..15099L) assertFalse(memory.shouldCheck(now))
        assertTrue(memory.shouldCheck(15100))
    }

    @Test fun systemPressureReleasesHintsAndRecoveryNeedsTwoHealthySamples() {
        val memory = OverlayMemory()
        memory.update(true, 200, 100)
        assertTrue(memory.constrained)
        memory.update(false, 150, 100)
        memory.update(false, 120, 100)
        memory.update(false, 160, 100)
        assertTrue(memory.constrained)
        memory.update(false, 160, 100)
        assertFalse(memory.constrained)
        memory.update(false, 100, 100)
        assertTrue(memory.constrained)
    }

    @Test fun aLateFrameIsNotAcceptedEvenWhenNoOtherInputArrived() {
        val delivery = FrameDelivery()
        assertFalse(delivery.expired(5000))
        delivery.start(5000)
        assertTrue(delivery.pending)
        assertFalse(delivery.expired(5000 + TOUCH_TIMEOUT_MS - 1))
        assertTrue(delivery.expired(5000 + TOUCH_TIMEOUT_MS))
        assertFalse(delivery.complete(5000 + TOUCH_TIMEOUT_MS))
        assertFalse(delivery.pending)
        assertFalse(delivery.complete(5000 + TOUCH_TIMEOUT_MS + 1))
    }

    @Test fun eachAcknowledgedFrameHasItsOwnDeadline() {
        val delivery = FrameDelivery()
        delivery.start(10)
        assertTrue(delivery.complete(10 + TOUCH_TIMEOUT_MS - 1))
        delivery.start(10 + TOUCH_TIMEOUT_MS)
        assertFalse(delivery.expired(10 + TOUCH_TIMEOUT_MS + 1))
        assertTrue(delivery.complete(10 + TOUCH_TIMEOUT_MS + 90))
    }

    @Test fun movementCanMergeButDownUpAndPointerOrderCannot() {
        val left = Contact("left", Point(12f, 15f))
        val right = Contact("right", Point(14f, 16f))
        assertTrue(samePointers(listOf(left), listOf(left.copy(point = right.point))))
        assertFalse(samePointers(listOf(left), emptyList()))
        assertFalse(samePointers(emptyList(), listOf(left)))
        assertFalse(samePointers(listOf(left), listOf(right)))
        assertFalse(samePointers(listOf(left, right), listOf(right, left)))
    }

    @Test fun mostRecentAimWinsAndReleasingItReturnsToHeldAim() {
        val a = Mapping("a", Action.AIM, Point(.4f, .4f), Button.A)
        val b = Mapping("b", Action.AIM, Point(.6f, .6f), Button.B)
        val engine = MappingEngine(Profile("test", 1, "Test", "game", Parameters(), listOf(a, b)),
            Viewport(0, 0, 2400, 1200))
        fun aimAt(time: Long, vararg keys: Button) = engine.frame(
            ControllerState(right = Point(1f, 0f), buttons = keys.toSet()), time,
        ).single { it.point != it.anchor }.id
        assertEquals("b", aimAt(0, Button.B))
        assertEquals("a", aimAt(16, Button.B, Button.A))
        assertEquals("a", aimAt(32, Button.A, Button.B))
        assertEquals("b", aimAt(48, Button.B))
    }

    @Test fun continuousControlsWinWhenButtonsFillThePointerLimit() {
        val buttons = Button.entries.take(PointerStream.LIMIT)
        val bindings = buttons.map { Mapping(it.name, Action.HOLD, Point(.4f, .2f), it) } +
            Mapping("camera", Action.CAMERA, Point(.45f, .5f))
        val engine = MappingEngine(Profile("test", 1, "Test", "game", Parameters(), bindings),
            Viewport(0, 0, 2400, 1200))
        val contacts = engine.frame(ControllerState(right = Point(1f, 0f), buttons = buttons.toSet()), 0)
        assertEquals(PointerStream.LIMIT, contacts.size)
        assertEquals("camera", contacts.first().id)
        assertEquals(buttons.dropLast(1).map { it.name }, contacts.drop(1).map { it.id })
    }
}
