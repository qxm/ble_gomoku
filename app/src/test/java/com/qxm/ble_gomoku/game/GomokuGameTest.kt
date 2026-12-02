package com.qxm.ble_gomoku.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class GomokuGameTest {

    @Test
    fun horizontalFiveWinsForBlack() {
        val g = GomokuGame()
        for (i in 0 until 5) {
            g.place(7, i, Stone.BLACK)
            if (i < 4) g.place(0, i, Stone.WHITE)
        }
        assertEquals(Stone.BLACK, g.winner)
    }

    @Test
    fun wrongTurnIsRejected() {
        val g = GomokuGame()
        assertFalse(g.place(0, 0, Stone.WHITE))
        assertNull(g.winner)
    }

    @Test
    fun occupiedCellIsRejected() {
        val g = GomokuGame()
        assertEquals(true, g.place(3, 3, Stone.BLACK))
        assertFalse(g.place(3, 3, Stone.WHITE))
    }

    @Test
    fun moveCountAndLastMoveTrackHistory() {
        val g = GomokuGame()
        assertEquals(0, g.moveCount)
        assertNull(g.lastMove)
        g.place(7, 7, Stone.BLACK)
        g.place(7, 8, Stone.WHITE)
        assertEquals(2, g.moveCount)
        assertEquals(7 to 8, g.lastMove)
        g.reset()
        assertEquals(0, g.moveCount)
        assertNull(g.lastMove)
    }

    @Test
    fun rejectedMoveDoesNotChangeHistory() {
        val g = GomokuGame()
        g.place(3, 3, Stone.BLACK)
        g.place(3, 3, Stone.WHITE)
        assertEquals(1, g.moveCount)
    }
}
