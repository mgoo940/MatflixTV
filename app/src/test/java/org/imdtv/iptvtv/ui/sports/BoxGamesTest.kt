package org.imdtv.iptvtv.ui.sports

import org.imdtv.iptvtv.data.sports.Game
import org.imdtv.iptvtv.data.sports.GameState
import org.imdtv.iptvtv.data.sports.League
import org.imdtv.iptvtv.data.sports.Side
import org.imdtv.iptvtv.data.sports.Sport
import org.junit.Assert.assertEquals
import org.junit.Test

class BoxGamesTest {
    private val side = Side("1", "A", "A", "A", null, null)
    private fun g(id: String, state: GameState = GameState.PRE) =
        Game(id, League(Sport.FOOTBALL, "x", "X"), "X", null, 0, state, "", side, side, emptyList())
    private val favs = listOf(g("f1"), g("f2"))

    @Test fun favouritesAloneUntilAGameIsPicked() = assertEquals(favs, boxGames(favs, null))

    @Test fun aPickedGameGoesBelowTheFavourites() = assertEquals(favs + g("x"), boxGames(favs, g("x")))

    @Test fun aPickedFavouriteIsNotShownTwice() = assertEquals(favs, boxGames(favs, g("f1", GameState.IN)))
}
