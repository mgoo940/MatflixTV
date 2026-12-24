package com.matflixtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

class BadgesTest {
    @Test fun resolution() = mapOf(576 to "SD", 719 to "SD", 720 to "HD", 1080 to "FULL HD", 1088 to "FULL HD", 2160 to "4K", 800 to "FULL HD", 1440 to "FULL HD", 1600 to "4K")
        .forEach { (h, b) -> assertEquals(b, badges(StreamFormats(h, null, null)).single()) }

    @Test fun frameRateRounded() {
        assertEquals(listOf("FULL HD", "25 FPS"), badges(StreamFormats(1080, 25f, null)))
        assertEquals(listOf("30 FPS"), badges(StreamFormats(null, 29.97f, null)))
        assertEquals(listOf("HD", "25 FPS", "STEREO"), badges(StreamFormats(720, null, 2, measuredFrameRate = 25f))) // #127: measured when the stream doesn't say
        assertEquals(listOf("50 FPS"), badges(StreamFormats(null, 50f, null, measuredFrameRate = 25f))) // declared wins
    }

    @Test fun audio() = mapOf(1 to "MONO", 2 to "STEREO", 6 to "5.1", 8 to "7.1")
        .forEach { (n, b) -> assertEquals(b, badges(StreamFormats(null, null, n)).single()) }

    @Test fun unknownsOmitted() = assertEquals(emptyList<String>(), badges(StreamFormats(null, null, 3)))
    @Test fun radioIsSoundWithoutAPicture() {
        assertEquals(true, StreamFormats(null, null, 2).radio)
        assertEquals(false, StreamFormats(576, 25f, 2).radio)
        assertEquals(false, StreamFormats.UNKNOWN.radio) // between two channels
    }
    @Test fun frameRateFromTimestamps() {
        val pal = LongArray(48) { it * 40_000L }.also { it[10] = it[9] } // 25 fps, one repeated stamp
        assertEquals(25f, frameRateFrom(pal)!!, 0.01f)
        assertEquals(null, frameRateFrom(LongArray(3)))
        assertEquals(false, roughStamps(pal))
        // #100: US channels with stamps rounded to whole ms (gaps 17, 17, 16 ms) measured 58.8 fps and matched nothing.
        val ntsc = LongArray(120) { (it * 1_000_000.0 / 59.94).toLong() / 1000 * 1000 }
        assertEquals(true, roughStamps(ntsc))
        assertEquals(59.94f, frameRateFrom(ntsc)!!, 0.04f)
        val sixty = LongArray(120) { (it * 1_000_000.0 / 60).toLong() / 1000 * 1000 }
        assertEquals(60f, frameRateFrom(sixty)!!, 0.04f)
    }
}
