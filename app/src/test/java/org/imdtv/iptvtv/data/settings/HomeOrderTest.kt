package org.imdtv.iptvtv.data.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeOrderTest {
    @Test fun defaultPutsSportThenFavouritesFirst() =
        assertEquals(listOf("sport", "favourites", "soon", "tonight", "recent", "movies", "series"), homeRowOrder(emptyList()))

    @Test fun savedOrderKeepsUnknownOutAndNewRowsAtTheEnd() =
        assertEquals(listOf("recent", "movies", "sport", "favourites", "soon", "tonight", "series"), homeRowOrder(listOf("recent", "gone", "movies")))

    @Test fun moveSwapsWithTheRowAtThatPosition() {
        assertEquals(listOf("recent", "favourites", "soon", "tonight", "sport", "movies", "series"), moveHomeRow(emptyList(), "recent", 0))
        assertEquals(homeRowOrder(emptyList()), moveHomeRow(emptyList(), "sport", 9))
    }
}
