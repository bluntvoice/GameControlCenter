package io.github.bluntvoice.androidgamepad

import kotlin.math.hypot

/** Physical fingers for the current touch gesture on the verified foreground display. */
internal class ScreenContacts {
    private var device = -1
    private var downTime = -1L
    private var fingers = emptyMap<Int, Contact>()

    fun update(device: Int, downTime: Long, action: TouchAction, actionIndex: Int, points: List<Pointer>): Boolean {
        if (action == TouchAction.DOWN) {
            this.device = device
            this.downTime = downTime
            fingers = emptyMap()
        } else if (action == TouchAction.CANCEL && this.device == device) {
            fingers = emptyMap()
            this.device = -1
            this.downTime = -1L
            return true
        } else if (this.device != device || this.downTime != downTime) {
            return false
        }

        if (action == TouchAction.UP || action == TouchAction.CANCEL) {
            fingers = emptyMap()
            this.device = -1
            this.downTime = -1L
        } else {
            val next = linkedMapOf<Int, Contact>()
            for ((index, pointer) in points.withIndex()) {
                if (action == TouchAction.POINTER_UP && index == actionIndex) continue
                if (!pointer.point.x.isFinite() || !pointer.point.y.isFinite()) continue
                val point = Point(pointer.point.x.coerceAtLeast(0f), pointer.point.y.coerceAtLeast(0f))
                next[pointer.id] = fingers[pointer.id]?.copy(point = point)
                    ?: Contact("front-touch:$device:$downTime:${pointer.id}", point)
            }
            fingers = next
        }
        return true
    }

    fun activeContacts(): Collection<Contact> = fingers.values

    fun usesDevice(id: Int) = device == id

    fun combine(controller: List<Contact>): List<Contact> {
        if (fingers.isEmpty()) return controller
        val screen = fingers.values.take(PointerStream.LIMIT)
        return screen + controller.take(PointerStream.LIMIT - screen.size)
    }
}

/**
 * Allows a physical finger entering the left joystick region in hybrid mode to
 * immediately take over from the gamepad's virtual left stick until the finger
 * lifts and the physical stick passes through neutral.
 */
internal class ManualStickOverride {
    private var ownerContactId: String? = null
    private var waitingNeutral = false

    fun reset() {
        ownerContactId = null
        waitingNeutral = false
    }

    fun onScreenContacts(fingers: Collection<Contact>, anchor: Point?, radius: Float?) {
        if (anchor == null || radius == null || radius <= 0f) return
        val activeOwner = ownerContactId
        if (activeOwner != null) {
            if (fingers.none { it.id == activeOwner }) {
                ownerContactId = null
                waitingNeutral = true
            }
            return
        }
        val entrant = fingers.firstOrNull { hypot(it.point.x - anchor.x, it.point.y - anchor.y) <= radius }
        if (entrant != null) {
            ownerContactId = entrant.id
            waitingNeutral = false
        }
    }

    fun allowControllerStick(stickIsNeutral: Boolean): Boolean {
        if (ownerContactId != null) return false
        if (waitingNeutral) {
            if (!stickIsNeutral) return false
            waitingNeutral = false
        }
        return true
    }
}
