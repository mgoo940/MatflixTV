package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.CategoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenresTest {
    @Test fun wordsMatch() {
        assertTrue(Genre.SPORTS.matches("UK| SPORTS HD"))
        assertTrue(Genre.SPORTS.matches("NFL Game Pass"))
        assertTrue(Genre.KIDS.matches("Kids & Family"))
        assertTrue(Genre.ENTERTAINMENT.matches("24/7 Sitcoms"))
        assertTrue(Genre.NEWS.matches("DE: Nachrichten"))
        assertFalse(Genre.KIDS.matches("Kidderminster Local"))
        assertFalse(Genre.SPORTS.matches("UK| General"))
    }

    @Test fun genresGoAfterCatchUpAndSumCounts() {
        fun cat(id: Long, name: String) = RailItem(RailEntry.Provider(CategoryEntity(id = id, providerId = 1, kind = com.matflixtv.app.data.model.Kind.LIVE, remoteId = "$id", name = name)), 10)
        val items = listOf(RailItem(RailEntry.Favourites, 2), RailItem(RailEntry.CatchUp, 3), cat(1, "UK Sports"), cat(2, "US Sports"), cat(3, "UK News"))
        val out = withGenres(items)
        assertEquals(listOf("fav", "catchup", "genre:SPORTS", "genre:NEWS", "c1", "c2", "c3"), out.map { it.entry.key })
        assertEquals(20, out[2].count)
        assertEquals(listOf(1L, 2L), (out[2].entry as RailEntry.Genres).categoryIds)
        assertEquals(items, withGenres(items.take(2)) + items.drop(2))
    }

    @Test fun autoGuideSortsByNameThenGuideThenCategory() {
        fun r(id: Long, name: String, cat: String? = null, country: String? = "GB", guide: Genre? = null) = AutoRow(id, name, cat, country, guide?.name)
        val rows = listOf(r(1, "Sky Sports News", "UK| NEWS"), r(2, "Discovery", "UK| GENERAL", guide = Genre.DOCUMENTARIES), r(3, "Dave", "UK| GENERAL"),
            r(4, "ESPN", "US| SPORTS", "US"), r(5, "BT One", "UK| SPORTS", guide = Genre.ENTERTAINMENT), r(6, "Mystery", "UK| OTHER"), r(7, "DE: Kinderkanal", null, null))
        fun ids(l: List<RailItem>) = l.associate { (it.entry as RailEntry.Genres).genre to (it.entry as RailEntry.Genres).channelIds }
        assertEquals(mapOf(Genre.ENTERTAINMENT to listOf(3L), Genre.SPORTS to listOf(4L, 1L, 5L), Genre.DOCUMENTARIES to listOf(2L), Genre.KIDS to listOf(7L)), ids(autoGenres(rows, "", "US")))
        assertEquals(mapOf(Genre.SPORTS to listOf(4L)), ids(autoGenres(rows, "US", "GB")))
        assertEquals(mapOf(Genre.KIDS to listOf(7L)), ids(autoGenres(rows, "DE", null))) // the country from the channel's own name
    }

    @Test fun guideGenres() {
        assertEquals(listOf(Genre.SPORTS, Genre.MOVIES, Genre.ENTERTAINMENT, Genre.KIDS, null),
            listOf(listOf("Sports event"), listOf("Movie / Drama"), listOf("Series"), listOf("Children's", "Movie"), listOf("Weather")).map(::programmeGenre))
        fun counts(vararg p: Pair<Genre, Int>) = IntArray(Genre.entries.size).also { a -> p.forEach { (g, n) -> a[g.ordinal] = n } }
        assertEquals(Genre.SPORTS, mainGenre(counts(Genre.SPORTS to 8, Genre.NEWS to 2)))
        assertEquals(Genre.ENTERTAINMENT, mainGenre(counts(Genre.MOVIES to 4, Genre.NEWS to 4)))
        assertEquals(null, mainGenre(counts(Genre.MOVIES to 4)))
    }
}
