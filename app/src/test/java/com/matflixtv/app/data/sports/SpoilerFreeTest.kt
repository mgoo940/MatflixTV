package com.matflixtv.app.data.sports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpoilerFreeTest {
    private val side = Side("1", "A", "A", "A", null, "2", form = "WWL")
    private fun g(state: GameState, detail: String) =
        Game("g", League(Sport.FOOTBALL, "eng.1", "Premier League"), "Premier League", null, 0, state, detail, side, side, emptyList())

    @Test fun scoresAndFormGo() = g(GameState.IN, "63'").spoilerFree().let {
        assertNull(it.home.score); assertNull(it.away.form); assertEquals("63'", it.detail)
    }

    @Test fun finishedSaysOnlyFt() = assertEquals("FT", g(GameState.POST, "India won by 5 wickets").spoilerFree().detail)

    @Test fun liveSentenceDropped() = assertEquals("", g(GameState.IN, "India need 45 runs").spoilerFree().detail)
}
