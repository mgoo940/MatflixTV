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

    @Test fun stripsMatflixQualityPrefixesIndependentlyOfRemoveTitlePrefixesSetting() {
        // Core examples with Remove Title Prefixes OFF (default)
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4KDV: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("FHD: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("UHD: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K HDR: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))

        // Variations in capitalisation, spaces, colons, hyphens, pipes, and surrounding brackets
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4kdv:The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K - The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("[4K] The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("(4KDV) The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("|UHD| The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("[4K] [HDR10+] The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K Dolby Vision: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("Full HD - The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K-DV: The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("4K HDR The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))

        // Non-quality provider/country prefixes stay intact when Remove Title Prefixes is OFF
        assertEquals("EN - The Race (2025)", cleanVodDisplayTitle("EN - The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("UK | The Race (2025)", cleanVodDisplayTitle("4K: UK | The Race (2025)", removePrefixes = false, removeQualityPrefixes = true))

        // Stacked provider + quality prefixes both strip cleanly when Remove Title Prefixes is ON
        assertEquals("Blade Runner 2049", cleanVodDisplayTitle("UK | 4K UHD | Blade Runner 2049", removePrefixes = true, removeQualityPrefixes = true))
        assertEquals("The Race (2025)", cleanVodDisplayTitle("[UK - 4K] The Race (2025)", removePrefixes = true, removeQualityPrefixes = true))
    }

    @Test fun qualityPrefixRemovalPreservesYearsEditionsGenuineTitlesAndNonMatflixContent() {
        // Stremio / unrelated media servers (removeQualityPrefixes = false) are never modified by quality prefix removal
        assertEquals("4KDV: The Race (2025)", cleanVodDisplayTitle("4KDV: The Race (2025)", removePrefixes = false, removeQualityPrefixes = false))
        assertEquals("4K: The Race (2025)", cleanVodDisplayTitle("4K: The Race (2025)", removePrefixes = false, removeQualityPrefixes = false))

        // Preserve release years, genuine title words, and distinct editions
        assertEquals("IMAX - Dune", cleanVodDisplayTitle("IMAX - Dune", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("3D - Avatar", cleanVodDisplayTitle("3D - Avatar", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("Director's Cut - Blade Runner", cleanVodDisplayTitle("Director's Cut - Blade Runner", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("Extended Edition - The Lord of the Rings", cleanVodDisplayTitle("Extended Edition - The Lord of the Rings", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("Dune (Director's Cut) (2021)", cleanVodDisplayTitle("4K: Dune (Director's Cut) (2021)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("(2024) Nosferatu", cleanVodDisplayTitle("(2024) Nosferatu", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("2001: A Space Odyssey", cleanVodDisplayTitle("2001: A Space Odyssey", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("SD Gundam", cleanVodDisplayTitle("SD Gundam", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("Full Metal Jacket", cleanVodDisplayTitle("Full Metal Jacket", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("HD-DVD: History", cleanVodDisplayTitle("HD-DVD: History", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("4Kids: Adventure", cleanVodDisplayTitle("4Kids: Adventure", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("It: Chapter Two", cleanVodDisplayTitle("It: Chapter Two", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("4K (2025)", cleanVodDisplayTitle("4K (2025)", removePrefixes = false, removeQualityPrefixes = true))
        assertEquals("4K", cleanVodDisplayTitle("4K", removePrefixes = false, removeQualityPrefixes = true))
    }
}
