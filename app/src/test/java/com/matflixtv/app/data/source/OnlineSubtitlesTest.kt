package com.matflixtv.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnlineSubtitlesTest {
    @Test fun queryDropsPrefixAndYear() {
        assertEquals("The Matrix", subtitleQuery("EN - The Matrix (1999)"))
        assertEquals("Dune Part Two", subtitleQuery("|UK| Dune Part Two [2024]"))
        assertEquals("Up", subtitleQuery("Up"))
        assertEquals("Alien", subtitleQuery("4K: Alien"))
    }

    // User, 21 Dec: their provider's names (TMDB found none of these).
    @Test fun queryDropsStackedTagsAndExtras() {
        assertEquals("Udta Teer", subtitleQuery("4K-NF - Udta Teer (2026)"))
        assertEquals("Troop Zero", subtitleQuery("4K-AMZ - Troop Zero (2019)"))
        assertEquals("Movie Name", subtitleQuery("4K TOP - Movie Name"))
        assertEquals("Diary of a Wimpy Kid: The Last Straw", subtitleQuery("D+ - Diary of a Wimpy Kid: The Last Straw (2025)"))
        assertEquals("GOAT", subtitleQuery("TOP: GOAT (2026)"))
        assertEquals("Spiderhead", subtitleQuery("NF - Spiderhead  (2022) HEVC"))
        assertEquals("Crappy Birthday to You", subtitleQuery("4K-NF - Crappy Birthday to You (Felicidades) (2026)"))
        assertEquals("Recep Ivedik 8 - Part 1: On Tab", subtitleQuery("D+ - Recep Ivedik 8 - Part 1: On Tab (2026)"))
        assertEquals("WALL-E", subtitleQuery("WALL-E"))
        assertEquals("Mission: Impossible", subtitleQuery("Mission: Impossible"))
    }

    @Test fun firstSrtFromZip() {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("readme.txt")); z.write("x".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("Film.EN.SRT")); z.write("1\n00:00:01,000 --> 00:00:02,000\nHi\n".toByteArray()); z.closeEntry()
        }
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\nHi\n", String(firstSrt(out.toByteArray())!!))
        assertNull(firstSrt(java.io.ByteArrayOutputStream().also { java.util.zip.ZipOutputStream(it).close() }.toByteArray()))
    }

    @Test fun episodeTagPicksFromSeasonPack() {
        val t = episodeTag(1, 2)
        assertEquals(true, t.containsMatchIn("Breaking.Bad.S01E02.720p.srt"))
        assertEquals(true, t.containsMatchIn("Show 1x02 Title.srt"))
        assertEquals(false, t.containsMatchIn("Breaking.Bad.S01E12.srt"))
        assertEquals(false, t.containsMatchIn("Breaking.Bad.S01E20.srt"))
    }
}
