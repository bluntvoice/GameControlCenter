package io.github.bluntvoice.androidgamepad

import android.view.InputDevice

internal data class CaptureConfig(
    val joystick: Boolean = false,
    val screen: Boolean = false,
    val filterKeys: Boolean = joystick,
) {
    val sources = (if (joystick) InputDevice.SOURCE_JOYSTICK else 0) or
        (if (screen) InputDevice.SOURCE_TOUCHSCREEN else 0)

    fun matches(sources: Int, filterKeys: Boolean) =
        this.sources == sources && this.filterKeys == filterKeys
}

// Commit input ownership only after the system has confirmed the requested sources.
internal class InputBinding(private val configure: (CaptureConfig) -> Boolean) {
    var current = CaptureConfig()
        private set
    var ready = false
        private set

    fun apply(request: CaptureConfig): Boolean {
        ready = configure(request)
        current = if (ready) request else CaptureConfig()
        return ready
    }

    fun verify(matches: Boolean): Boolean {
        if (ready && matches) return true
        if (current.joystick) {
            // Lost capture must go through pause and release before control can resume.
            current = CaptureConfig()
            ready = false
            return false
        }
        return apply(current)
    }
}
