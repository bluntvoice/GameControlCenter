package io.github.bluntvoice.androidgamepad

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoResumeTest {
    private val resume = AutoResume()
    private val game = Viewport(0, 0, 2400, 1080)
    private val yellow = GameStatus.PAUSED.panelStatus(connected = true)
    private val red = GameStatus.PAUSED.panelStatus(connected = false)

    @Test fun reconnectNeedsStableYellowAndDoesNotDoubleStart() {
        resume.request()
        assertFalse(resume.shouldResume(red, game, false, 0))
        assertFalse(resume.shouldResume(yellow, game, false, 1000))
        assertFalse(resume.shouldResume(yellow, game, false, 1449))
        assertTrue(resume.shouldResume(yellow, game, false, 1450))
        assertFalse(resume.shouldResume(yellow, game, false, 1451))
        assertFalse(resume.shouldResume(PanelStatus.CONTROLLING, game, false, 2400))
    }

    @Test fun manualPauseSurvivesReconnectAndFocusChangesUntilExplicitContinue() {
        resume.request()
        assertFalse(resume.shouldResume(yellow, game, false, 0))
        resume.cancel()
        resume.resetWindow()
        assertFalse(resume.shouldResume(red, game, false, 1000))
        assertFalse(resume.shouldResume(yellow, game, false, 2000))
        assertFalse(resume.shouldResume(yellow, game, false, 5000))
        resume.request()
        assertFalse(resume.shouldResume(yellow, game, false, 6000))
        assertTrue(resume.shouldResume(yellow, game, false, 6450))
    }

    @Test fun redBusyOrFocusLossDiscardsPendingResume() {
        resume.request()
        assertFalse(resume.shouldResume(yellow, game, false, 0))
        assertFalse(resume.shouldResume(red, game, false, 500))
        assertFalse(resume.shouldResume(yellow, game, false, 1000))
        assertFalse(resume.shouldResume(yellow, game, true, 1500))
        assertFalse(resume.shouldResume(yellow, game, false, 2000))
        resume.resetWindow()
        assertFalse(resume.shouldResume(yellow, game, false, 3000))
        val changed = game.copy(left = 40)
        assertFalse(resume.shouldResume(yellow, changed, false, 3500))
        assertTrue(resume.shouldResume(yellow, changed, false, 3950))
    }

    @Test fun editingAloneNeverRequestsControl() {
        assertFalse(resume.shouldResume(yellow, game, false, 0))
        assertFalse(resume.shouldResume(yellow, game, false, 1000))
    }
}
