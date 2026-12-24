package com.matflixtv.app.data.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AliasTest {
    private fun fit(guide: String, playlist: String) = wordsFit(matchWords(guide, playlist = false)!!, matchWords(playlist, playlist = true)!!)

    @Test fun shortenedWordsMatch() {
        assertEquals(listOf("sky", "sp", "action"), matchWords("SkySp Action", playlist = false))
        assertTrue(fit("SkySp Action", "UK: SKY SPORT ACTION FHD"))
        assertTrue(fit("SkySp Golf HD", "Sky Sports Golf"))
        assertTrue(fit("Sky Cin Premiere", "Sky Cinema Premiere"))
    }

    @Test fun differentChannelsDont() {
        assertFalse(fit("BBC One", "BBC One Scotland")) // more words
        assertFalse(fit("Sky Sports 1", "Sky Sports 10")) // numbers only equal
        assertFalse(fit("SkySp Action", "Sky Sports Arena")) // "action" isn't the start of "arena"
        assertFalse(fit("Sky News", "Sky Spain")) // "news" vs "spain"
    }
}
