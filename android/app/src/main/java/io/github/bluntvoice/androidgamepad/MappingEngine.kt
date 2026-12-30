package io.github.bluntvoice.androidgamepad

import kotlin.math.hypot

data class ControllerState(
    val left: Point = Point.Zero,
    val right: Point = Point.Zero,
    val buttons: Set<Button> = emptySet(),
    val lt: Float = 0f,
    val rt: Float = 0f,
    val hasMotion: Boolean = true,
)

data class Contact(val id: String, val point: Point, val anchor: Point = point)

class MappingEngine(
    private val profile: Profile,
    private val viewport: Viewport,
    private val calibration: Calibration = Calibration(),
) {
    private data class Pulse(var end: Long = 0, var queued: Int = 0, var gap: Boolean = false)

    private val blocked = mutableSetOf<Button>()
    private var previous = emptySet<Button>()
    private val started = mutableMapOf<Button, Long>()
    private val pulses = mutableMapOf<Button, Pulse>()
    // Keep continuous controls first at the pointer limit. Geometry is fixed for this session.
    private val bindings = profile.mappings.sortedBy { it.button != null }
        .map { it to viewport.pixel(it.point) }
    private val joystickBinding = bindings.firstOrNull { it.first.action == Action.JOYSTICK }
    val joystickId: String? = joystickBinding?.first?.id
    val joystickAnchor: Point? = joystickBinding?.second
    val joystickHitRadius: Float? = joystickBinding?.first?.extent?.let { extent ->
        maxOf(extent.left, extent.right, extent.up, extent.down, 90f) * viewport.scale * 1.5f
    }
    private val aimMappings = profile.mappings.filter { it.action == Action.AIM }
    private val aimOrder = compareBy<Mapping>({ started.getValue(requireNotNull(it.button)) }, { it.button })
    private var cameraPoint: Point? = null
    private var lastMs: Long? = null

    fun resume(held: Set<Button>) {
        blocked.clear()
        blocked.addAll(held)
        previous = emptySet()
        started.clear()
        pulses.clear()
        cameraPoint = null
        lastMs = null
    }

    fun isLeftNeutral(input: ControllerState): Boolean {
        if (!input.hasMotion) return true
        return recenter(input.left, calibration.leftCenter).radial(profile.parameters.leftDeadzone) == Point.Zero
    }

    fun frame(input: ControllerState, now: Long): List<Contact> {
        val dt = lastMs?.let { (now - it).coerceIn(0, 30) / 1000f } ?: 0f
        lastMs = now
        val parameters = profile.parameters
        if (blocked.isNotEmpty()) blocked.retainAll(input.buttons)
        val buttons = if (blocked.isEmpty()) input.buttons else input.buttons - blocked
        val changed = buttons != previous
        val down = if (changed) buttons - previous else emptySet()
        if (changed) {
            down.forEach { started[it] = now }
            for (button in previous) if (button !in buttons) started.remove(button)
            previous = buttons.toSet()
        }
        val left = if (input.hasMotion) {
            val leftAxis = recenter(input.left, calibration.leftCenter).radial(parameters.leftDeadzone)
            val gain = minOf(parameters.leftSensitivity, 1f / hypot(leftAxis.x, leftAxis.y))
            Point(leftAxis.x * gain, leftAxis.y * gain)
        } else Point.Zero
        val right = if (input.hasMotion) {
            val rawRight = recenter(input.right, calibration.rightCenter)
            Point(
                rawRight.x * if (calibration.invertRightX) -1 else 1,
                rawRight.y * if (calibration.invertRightY) -1 else 1,
            ).radial(parameters.rightDeadzone, parameters.rightCurve)
        } else Point.Zero
        var aim: Mapping? = null
        for (candidate in aimMappings) {
            if (candidate.button in buttons && (aim == null || aimOrder.compare(candidate, aim) > 0)) aim = candidate
        }
        val contacts = mutableListOf<Contact>()
        for ((mapping, anchor) in bindings) {
            val button = mapping.button
            val point = when (mapping.action) {
                Action.JOYSTICK -> if (left == Point.Zero) null else {
                    val extent = requireNotNull(mapping.extent)
                    val dx = left.x * if (left.x < 0) extent.left else extent.right
                    val dy = left.y * if (left.y < 0) extent.up else extent.down
                    offset(anchor, dx * viewport.scale, dy * viewport.scale)
                }
                Action.CAMERA -> camera(anchor, right, aim != null, dt, mapping.speedScale)
                Action.TAP -> if (tap(requireNotNull(button), button in down, now, parameters.tapMs)) anchor else null
                Action.HOLD -> if (button in buttons) anchor else null
                Action.REPEAT -> if (button in buttons) {
                    val period = 1000f / mapping.repeatHz
                    val age = now - started.getValue(requireNotNull(button))
                    if (age % period < minOf(parameters.tapMs.toFloat(), period / 2)) anchor else null
                } else null
                Action.AIM -> if (mapping == aim) {
                    offset(anchor, right.x * mapping.radius * viewport.scale, right.y * mapping.radius * viewport.scale)
                } else if (button in buttons) anchor else null
            }
            if (point != null && contacts.size < PointerStream.LIMIT) contacts.add(Contact(mapping.id, point, anchor))
        }
        return contacts
    }

    private fun tap(button: Button, pressed: Boolean, now: Long, duration: Long): Boolean {
        val pulse = pulses.getOrPut(button) { Pulse() }
        if (pressed) pulse.queued = (pulse.queued + 1).coerceAtMost(8)
        if (pulse.end > now) return true
        if (pulse.end != 0L) {
            pulse.end = 0
            pulse.gap = true
            return false
        }
        if (pulse.gap) pulse.gap = false
        if (pulse.queued == 0) return false
        pulse.queued--
        pulse.end = now + duration
        return true
    }

    private fun camera(anchor: Point, right: Point, aiming: Boolean, dt: Float, scale: Float): Point? {
        if (aiming || right == Point.Zero) {
            cameraPoint = null
            return null
        }
        val previous = cameraPoint
        if (previous == null) {
            cameraPoint = anchor
            return anchor
        }
        val speed = profile.parameters.cameraSpeed * scale * viewport.scale
        val next = Point(previous.x + right.x * speed * dt, previous.y + right.y * speed * dt)
        val xMargin = minOf(.08f * viewport.width, anchor.x - viewport.left,
            viewport.left + viewport.width - 1 - anchor.x)
        val yMargin = minOf(.10f * viewport.height, anchor.y - viewport.top,
            viewport.top + viewport.height - 1 - anchor.y)
        cameraPoint = next.takeIf {
            it.x in (viewport.left + xMargin)..(viewport.left + viewport.width - 1 - xMargin) &&
                it.y in (viewport.top + yMargin)..(viewport.top + viewport.height - 1 - yMargin)
        }
        return cameraPoint
    }

    private fun offset(point: Point, dx: Float, dy: Float) =
        viewport.clamp(Point(point.x + dx, point.y + dy))

    private fun recenter(stick: Point, center: Point): Point {
        fun axis(value: Float, mid: Float) =
            ((value - mid) / (1f - if (value >= mid) mid else -mid)).coerceIn(-1f, 1f)
        return Point(axis(stick.x, center.x), axis(stick.y, center.y))
    }
}
