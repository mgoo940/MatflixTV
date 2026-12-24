package com.matflixtv.app.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CustomColoursTest {
    @Test fun hexAcceptsSixDigitsWithOrWithoutHash() {
        assertEquals(0xFFE5A00DL, CustomColours.hex("#e5a00d"))
        assertEquals(0xFF000000L, CustomColours.hex(" 000000 "))
        assertNull(CustomColours.hex("#FFF"))
        assertNull(CustomColours.hex("zzzzzz"))
    }

    @Test fun roundTripKeepsEmptySlots() {
        val c = CustomColours(0xFFE5A00D, null, 0xFFFFFFFF, null)
        assertEquals("E5A00D,,FFFFFF,", c.encode())
        assertEquals(c, CustomColours.parse(c.encode()))
        assertEquals(CustomColours(null, null, null, null), CustomColours.parse(""))
    }
}
