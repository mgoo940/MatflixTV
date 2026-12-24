package com.matflixtv.app.ui

import com.matflixtv.app.data.settings.LogoSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogoScaleTest {
    private fun sizes(room: Float) = LogoSize.entries.map { logoScale(it.scale, room) }

    @Test fun everySizeIsBiggerThanTheLastWhereTheHeaderHasRoom() {
        listOf(Float.MAX_VALUE, 1.35f).forEach { room -> sizes(room).zipWithNext().forEach { (a, b) -> assertTrue("$room", b > a) } }
        assertEquals(listOf(1f, 1.35f, 1.8f), sizes(Float.MAX_VALUE))
        assertEquals(1.35f, sizes(1.35f).last(), 1e-6f) // never past the room
        assertEquals(listOf(1f, 1f, 1f), sizes(1f))      // the small header has none
    }
}
