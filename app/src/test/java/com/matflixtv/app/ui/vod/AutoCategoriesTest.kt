package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.addons.TmdbTitleEntity
import com.matflixtv.app.data.db.TitleRow
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoCategoriesTest {
    private fun e(key: String, genres: String, pop: Double) = key to TmdbTitleEntity(key, genres, pop, 0)

    @Test fun oncePerTitleAcrossPlaylists() {
        val rows = listOf(TitleRow(1, 1, "Alien (1979)", null, 0), TitleRow(2, 2, "Alien [1979]", null, 0))
        assertEquals(listOf(1L), genreIndex(rows, mapOf(e("MOVIE|alien|1979", "27,878", 50.0)), false)[27])
    }

    @Test fun mostPopularFirstAndNoGenreLeftOut() {
        val rows = listOf(TitleRow(1, 1, "Small", 2001, 0), TitleRow(2, 1, "Big", 2002, 0), TitleRow(3, 1, "Unknown", 2003, 0))
        val cache = mapOf(e("MOVIE|small|2001", "27", 5.0), e("MOVIE|big|2002", "27", 50.0), e("MOVIE|unknown|2003", "", 0.0))
        val idx = genreIndex(rows, cache, false)
        assertEquals(listOf(2L, 1L), idx[27])
        assertEquals(setOf(27), idx.keys)
    }

    @Test fun aTitleWithoutYearMatchesByName() {
        val rows = listOf(TitleRow(1, 1, "Alien", null, 0))
        assertEquals(listOf(1L), genreIndex(rows, mapOf(e("MOVIE|alien|1979", "27", 50.0)), false)[27])
    }

    @Test fun scopeActiveOnly() {
        val rows = listOf(TitleRow(1, 1, "Alien (1979)", null, 0))
        assertEquals(mapOf(27 to listOf(1L)), genreIndex(rows, mapOf(e("MOVIE|alien|1979", "27", 50.0)), false))
    }

    @Test fun trendingOrderAndMissingTitlesSkipped() {
        val rows = listOf(TitleRow(10, 1, "A", 2025, 0), TitleRow(11, 1, "B", null, 0))
        assertEquals(listOf(11L, 10L), trendingIds(rows, listOf("MOVIE|b|2026", "MOVIE|x|2020", "MOVIE|a|2025"), false))
    }
}
