package io.github.bluntvoice.androidgamepad

/** Only the optional full-screen labels can be evicted. Never discard the control panel. */
internal class OverlayMemory {
    var constrained = false
        private set
    private var healthySamples = 0
    private var nextCheck = 0L

    fun shouldCheck(now: Long): Boolean {
        if (now < nextCheck) return false
        nextCheck = now + 15_000
        return true
    }

    fun update(lowMemory: Boolean, available: Long, threshold: Long) {
        if (lowMemory || available <= threshold) {
            constrained = true
            healthySamples = 0
        } else if (constrained) {
            // Avoid repeatedly recreating a full-screen surface near the system threshold.
            healthySamples = if (available > threshold + threshold / 4) healthySamples + 1 else 0
            if (healthySamples >= 2) constrained = false
        }
    }
}
