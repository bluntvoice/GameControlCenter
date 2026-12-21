package io.github.bluntvoice.androidgamepad

internal const val TOUCH_TIMEOUT_MS = 1200L

internal fun samePointers(a: List<Contact>, b: List<Contact>) =
    a.size == b.size && a.indices.all { a[it].id == b[it].id }

/** One outstanding Binder frame. New inputs must not extend its deadline. */
internal class FrameDelivery {
    private var deadline = 0L
    val pending get() = deadline != 0L

    fun start(now: Long) {
        check(!pending)
        deadline = now + TOUCH_TIMEOUT_MS
    }

    fun expired(now: Long) = pending && now >= deadline

    fun complete(now: Long): Boolean {
        val timely = pending && !expired(now)
        deadline = 0L
        return timely
    }
}
