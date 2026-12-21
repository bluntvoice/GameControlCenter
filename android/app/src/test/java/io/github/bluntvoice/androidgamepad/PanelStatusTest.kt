package io.github.bluntvoice.androidgamepad

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelStatusTest {
    @Test fun connectionDotsUseTheOverlayPaletteAndReadyTakesPriority() {
        assertEquals(PanelStatus.REPAIR.color, connectionDotColor(ready = false, pending = false))
        assertEquals(PanelStatus.PAUSED.color, connectionDotColor(ready = false, pending = true))
        assertEquals(PanelStatus.CONTROLLING.color, connectionDotColor(ready = true, pending = true))
        assertEquals(PanelStatus.CONTROLLING.color, connectionDotColor(ready = true, pending = false))
    }

    @Test fun controlIsGreenEvenBeforeTheFirstPress() {
        for (status in listOf(GameStatus.READY, GameStatus.ACTIVE)) {
            assertEquals(0xFF4ADE80.toInt(), status.panelStatus(connected = true).color)
        }
    }

    @Test fun pauseChangesBetweenYellowAndRedWithoutResuming() {
        val states = listOf(true, false, true).map { GameStatus.PAUSED.panelStatus(it).color }
        assertEquals(listOf(0xFFFACC15.toInt(), 0xFFFF5252.toInt(), 0xFFFACC15.toInt()), states)
    }

    @Test fun lostConnectionAndFailedSessionsAreRed() {
        for (status in listOf(GameStatus.READY, GameStatus.ACTIVE, GameStatus.PAUSED, GameStatus.ERROR)) {
            assertEquals(PanelStatus.REPAIR, status.panelStatus(connected = false))
        }
        assertEquals(PanelStatus.REPAIR, GameStatus.ERROR.panelStatus(connected = true))
    }
}
