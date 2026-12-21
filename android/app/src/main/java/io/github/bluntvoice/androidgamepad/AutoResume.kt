package io.github.bluntvoice.androidgamepad

/** A connection change never overrides a user's pause or starts an edit-only session. */
internal class AutoResume {
    var requested = false
        private set
    private var window: Viewport? = null
    private var since = 0L

    fun request() {
        requested = true
        resetWindow()
    }

    fun cancel() {
        requested = false
        resetWindow()
    }

    fun resetWindow() {
        window = null
    }

    fun shouldResume(panel: PanelStatus, viewport: Viewport, busy: Boolean, now: Long): Boolean {
        if (!requested || panel != PanelStatus.PAUSED || busy) {
            resetWindow()
            return false
        }
        if (window != viewport) {
            window = viewport
            since = now
            return false
        }
        // Require one paused observer interval even when window events arrive in a burst.
        if (now - since < 450L) return false
        resetWindow()
        return true
    }
}
