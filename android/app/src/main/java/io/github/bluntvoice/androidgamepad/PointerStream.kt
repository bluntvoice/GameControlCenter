package io.github.bluntvoice.androidgamepad

enum class TouchAction { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }
data class Pointer(val id: Int, val point: Point)
data class TouchEvent(val action: TouchAction, val index: Int, val pointers: List<Pointer>)

class PointerStream {
    companion object { const val LIMIT = 10 }
    private data class ActivePointer(val pointer: Pointer, val anchor: Point)

    private val active = linkedMapOf<String, ActivePointer>()
    val hasActive: Boolean get() = active.isNotEmpty()

    /**
     * Commit each event only after the consuming backend accepts it. If an
     * event fails, the original stream is retained for the cancellation path.
     */
    fun render(contacts: List<Contact>, emit: (TouchEvent) -> Boolean): Boolean {
        require(contacts.size <= LIMIT)
        val wanted = contacts.associateBy(Contact::id)
        require(wanted.size == contacts.size)
        for (id in active.keys.toList().asReversed()) {
            if (id in wanted) continue
            val event = TouchEvent(
                if (active.size == 1) TouchAction.UP else TouchAction.POINTER_UP,
                active.keys.indexOf(id), active.values.map(ActivePointer::pointer),
            )
            if (!emit(event)) return false
            active.remove(id)
        }

        var changed = false
        val moved = LinkedHashMap(active)
        for (contact in contacts) {
            val existing = active[contact.id]
            if (existing == null) {
                val taken = active.values.map { it.pointer.id }
                val pointer = Pointer((0 until LIMIT).first { it !in taken }, contact.anchor)
                val event = TouchEvent(
                    if (active.isEmpty()) TouchAction.DOWN else TouchAction.POINTER_DOWN,
                    active.size, active.values.map(ActivePointer::pointer) + pointer,
                )
                if (!emit(event)) return false
                val entry = ActivePointer(pointer, contact.anchor)
                active[contact.id] = entry
                moved[contact.id] = entry
            } else if (existing.pointer.point != contact.point) {
                moved[contact.id] = ActivePointer(existing.pointer.copy(point = contact.point), contact.anchor)
                changed = true
            } else if (existing.anchor != contact.anchor) {
                moved[contact.id] = existing.copy(anchor = contact.anchor)
            }
        }
        if (changed) {
            if (!emit(TouchEvent(TouchAction.MOVE, 0, moved.values.map(ActivePointer::pointer)))) return false
            active.putAll(moved)
        } else if (moved != active) {
            active.putAll(moved)
        }
        return true
    }

    /**
     * Cleanly recenter selected active contacts (such as a virtual joystick) back to their
     * anchors and lift every active pointer with POINTER_UP/UP instead of ACTION_CANCEL.
     */
    fun releaseAll(recenterIds: Set<String> = emptySet(), emit: (TouchEvent) -> Boolean): Boolean {
        if (active.isEmpty()) return true
        if (recenterIds.isNotEmpty()) {
            var needsMove = false
            val recentered = LinkedHashMap(active)
            for ((id, entry) in active) {
                if (id in recenterIds && entry.pointer.point != entry.anchor) {
                    recentered[id] = entry.copy(pointer = entry.pointer.copy(point = entry.anchor))
                    needsMove = true
                }
            }
            if (needsMove) {
                if (!emit(TouchEvent(TouchAction.MOVE, 0, recentered.values.map(ActivePointer::pointer)))) {
                    return false
                }
                active.putAll(recentered)
            }
        }
        return render(emptyList(), emit)
    }

    fun cancel(emit: (TouchEvent) -> Boolean): Boolean {
        if (active.isEmpty()) return true
        val result = emit(TouchEvent(TouchAction.CANCEL, 0, active.values.map(ActivePointer::pointer)))
        if (result) active.clear()
        return result
    }

    fun reset() = active.clear()
}
