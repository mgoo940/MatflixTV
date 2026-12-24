package com.matflixtv.app.ui.sports

import com.matflixtv.app.data.sports.Game
import com.matflixtv.app.data.sports.GameState
import com.matflixtv.app.data.sports.League
import com.matflixtv.app.data.sports.Side
import com.matflixtv.app.data.sports.Sport
import org.junit.Assert.assertEquals
import org.junit.Test

class LineupCheckTest {
    private val side = Side("1", "A", "A", "A", null, null)
    private val kickOff = 100 * 60 * 60_000L
    private fun g(sport: Sport, state: GameState = GameState.PRE) =
        Game("1", League(sport, "x", "X"), "X", null, kickOff, state, "", side, side, emptyList())
    private fun before(min: Int) = kickOff - min * 60_000L

    @Test fun footballIsAskedFrom90MinutesBefore() {
        assertEquals(30 * 60_000L, nextLineupCheck(g(Sport.FOOTBALL), before(120)))
        assertEquals(LINEUP_SETTLE, nextLineupCheck(g(Sport.FOOTBALL), before(45)))
        assertEquals(LINEUP_SETTLE, nextLineupCheck(g(Sport.FOOTBALL), kickOff + 60_000))
    }

    @Test fun neverOnceStartedOrForOtherSports() {
        assertEquals(null, nextLineupCheck(g(Sport.FOOTBALL, GameState.IN), before(0)))
        assertEquals(null, nextLineupCheck(g(Sport.BASKETBALL), before(45)))
        assertEquals(null, nextLineupCheck(g(Sport.FOOTBALL).copy(timed = false), before(45)))
    }
}
