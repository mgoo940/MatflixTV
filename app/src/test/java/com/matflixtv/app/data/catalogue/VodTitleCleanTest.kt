package com.matflixtv.app.data.catalogue

import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VodTitleCleanTest {
    @Test fun offByDefaultAndReturnsRawTitleUnchanged() {
        assertFalse(AppSettings().removeVodTitlePrefixes)
        assertEquals("EN - Inception (2010)", cleanVodDisplayTitle("EN - Inception (2010)", removePrefixes = false))
        assertEquals("UK | SKY - Peaky Blinders", cleanVodDisplayTitle("UK | SKY - Peaky Blinders", removePrefixes = false))
    }

    @Test fun stripsRecognisedProviderCountryAndLanguagePrefixes() {
        assertEquals("Inception (2010)", cleanVodDisplayTitle("EN - Inception (2010)", true))
        assertEquals("The Batman", cleanVodDisplayTitle("UK | The Batman", true))
        assertEquals("Dune: Part Two", cleanVodDisplayTitle("TOP - Dune: Part Two", true))
        assertEquals("Stranger Things", cleanVodDisplayTitle("NF - Stranger Things", true))
        assertEquals("Slow Horses", cleanVodDisplayTitle("APPLE TV+ | Slow Horses", true))
        assertEquals("Andor", cleanVodDisplayTitle("[UK] [DISNEY+] Andor", true))
        assertEquals("Breaking Bad", cleanVodDisplayTitle("|EN| - Breaking Bad", true))
        assertEquals("The Boys", cleanVodDisplayTitle("UK - AMZ - The Boys", true))
        assertEquals("Squid Game", cleanVodDisplayTitle("Netflix - Squid Game", true))
    }

    @Test fun preservesResolutionFormatEditionTagsAndNormalTitles() {
        assertEquals("4K - Avatar: The Way of Water", cleanVodDisplayTitle("4K - Avatar: The Way of Water", true))
        assertEquals("UHD | Oppenheimer", cleanVodDisplayTitle("UHD | Oppenheimer", true))
        assertEquals("FHD - Gladiator", cleanVodDisplayTitle("FHD - Gladiator", true))
        assertEquals("HDR10+ - Interstellar", cleanVodDisplayTitle("HDR10+ - Interstellar", true))
        assertEquals("IMAX - Dune", cleanVodDisplayTitle("IMAX - Dune", true))
        assertEquals("Director's Cut - Blade Runner", cleanVodDisplayTitle("Director's Cut - Blade Runner", true))
        assertEquals("Extended Edition - The Lord of the Rings", cleanVodDisplayTitle("Extended Edition - The Lord of the Rings", true))
        assertEquals("4K UHD | Blade Runner 2049", cleanVodDisplayTitle("UK | 4K UHD | Blade Runner 2049", true))
        assertEquals("Inception [4K HDR]", cleanVodDisplayTitle("EN - Inception [4K HDR]", true))
        assertEquals("It: Chapter Two", cleanVodDisplayTitle("It: Chapter Two", true))
        assertEquals("Top Gun: Maverick", cleanVodDisplayTitle("Top Gun: Maverick", true))
        assertEquals("Spider-Man: No Way Home", cleanVodDisplayTitle("Spider-Man: No Way Home", true))
        assertEquals("(2024) Nosferatu", cleanVodDisplayTitle("(2024) Nosferatu", true))
    }

    @Test fun displayCleaningNeverMutatesStoredEntities() {
        val movie = MovieEntity(
            id = 1L, providerId = 1L, categoryId = 1L, remoteId = "m1",
            name = "UK | EN - Dune: Part Two 4K", poster = "http://img/m1.jpg",
            year = 2024, rating = 8.5, streamUrl = "http://stream/m1.mp4", addedAt = 1L,
        )
        val series = SeriesEntity(
            id = 2L, providerId = 1L, categoryId = 2L, remoteId = "s1",
            name = "NF - Dark", poster = "http://img/s1.jpg",
            year = 2017, rating = 8.7, addedAt = 2L,
        )
        assertEquals("Dune: Part Two 4K", cleanVodDisplayTitle(movie.name, true))
        assertEquals("Dark", cleanVodDisplayTitle(series.name, true))
        // Underlying entities remain intact for DB, BetterPosters, TMDB, search and URLs
        assertEquals("UK | EN - Dune: Part Two 4K", movie.name)
        assertEquals("http://stream/m1.mp4", movie.streamUrl)
        assertEquals("NF - Dark", series.name)
    }
}
