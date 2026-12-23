package org.imdtv.iptvtv.ui.sports

import org.imdtv.iptvtv.data.sports.Game
import org.imdtv.iptvtv.data.sports.GameState
import org.imdtv.iptvtv.data.sports.League
import org.imdtv.iptvtv.data.sports.Side
import org.imdtv.iptvtv.data.sports.Sport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemindableTest {
    private fun g(state: GameState, timed: Boolean = true) = Game("g", League(Sport.FOOTBALL, "eng.1", "Premier League"), "Premier League", null, 0, state, "",
        Side("362", "Aston Villa", "Villa", "AVL", null, null), Side("1", "B", "B", "B", null, null), emptyList(), timed = timed)
    private val villa = setOf("soccer:362")

    @Test fun followedTeamBeforeKickOff() = assertTrue(remindable(g(GameState.PRE), villa))
    @Test fun notFollowed() = assertFalse(remindable(g(GameState.PRE), setOf("soccer:9")))
    @Test fun alreadyOn() = assertFalse(remindable(g(GameState.IN), villa))
    @Test fun timeUnknown() = assertFalse(remindable(g(GameState.PRE, timed = false), villa))
}
