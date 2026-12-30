package com.matflixtv.app.data.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeOrderTest {
    @Test fun defaultOrderMatchesMatflixLayout() =
        assertEquals(
            listOf("favourites", "movies", "series", "catchup", "recent", "sport", "soon", "tonight"),
            homeRowOrder(emptyList()),
        )

    @Test fun savedOrderKeepsCustomOrderDropsUnknownAndAppendsMissingRows() =
        assertEquals(
            listOf("recent", "movies", "catchup", "favourites", "series", "sport", "soon", "tonight"),
            homeRowOrder(listOf("recent", "gone", "movies")),
        )

    @Test fun moveSwapsWithTheRowAtThatPosition() {
        assertEquals(
            listOf("recent", "movies", "series", "catchup", "favourites", "sport", "soon", "tonight"),
            moveHomeRow(emptyList(), "recent", 0),
        )
        assertEquals(homeRowOrder(emptyList()), moveHomeRow(emptyList(), "sport", 9))
    }

    @Test fun userCustomRowOrderingAndVisibilityArePreserved() {
        val customOrder = listOf("sport", "recent", "favourites", "movies", "series", "catchup", "soon", "tonight")
        val hidden = setOf("soon", "tonight")
        val s = AppSettings(homeOrder = customOrder, homeHidden = hidden)
        assertEquals(customOrder, homeRowOrder(s.homeOrder))
        assertEquals(hidden, s.homeHidden)
        assertEquals(homeRowOrder(emptyList()), homeRowOrder(s.resetAppearance().homeOrder))
        assertEquals(emptySet<String>(), s.resetAppearance().homeHidden)
    }
}
