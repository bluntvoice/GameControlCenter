package io.github.bluntvoice.androidgamepad

import kotlin.math.roundToInt

internal enum class PanelEdge { LEFT, RIGHT }

internal data class PanelPlacement(
    val position: Point,
    val edge: PanelEdge? = null,
    val collapsed: Boolean = false,
) {
    fun offset(xTravel: Int, yTravel: Int): Pair<Int, Int> {
        val x = when (edge) {
            PanelEdge.LEFT -> 0
            PanelEdge.RIGHT -> xTravel
            null -> (position.x * xTravel).roundToInt()
        }
        return x to (position.y * yTravel).roundToInt()
    }

    fun fold() = copy(edge = edge ?: if (position.x <= .5f) PanelEdge.LEFT else PanelEdge.RIGHT,
        collapsed = true)

    companion object {
        fun fromDrag(x: Int, y: Int, xTravel: Int, yTravel: Int, snapDistance: Int): PanelPlacement {
            val left = x.coerceIn(0, xTravel)
            val top = y.coerceIn(0, yTravel)
            val right = xTravel - left
            val edge = if (xTravel > 0 && minOf(left, right) <= snapDistance) {
                if (left <= right) PanelEdge.LEFT else PanelEdge.RIGHT
            } else null
            val position = Point(left.toFloat() / xTravel.coerceAtLeast(1), top.toFloat() / yTravel.coerceAtLeast(1))
            return PanelPlacement(position, edge, collapsed = edge != null)
        }
    }
}

internal class PanelContactGuard {
    private val blocked = mutableSetOf<String>()

    fun filter(contacts: List<Contact>, covered: (Contact) -> Boolean): List<Contact> {
        if (contacts.isEmpty()) {
            blocked.clear()
            return contacts
        }
        if (blocked.isNotEmpty()) blocked.removeAll { id -> contacts.none { it.id == id } }
        for (contact in contacts) {
            if (contact.id !in blocked && covered(contact)) blocked.add(contact.id)
        }
        return if (blocked.isEmpty()) contacts else contacts.filterNot { it.id in blocked }
    }

    fun reset() = blocked.clear()
}
