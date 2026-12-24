package com.matflixtv.app.home

import com.matflixtv.app.data.model.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchNextTest {
    @Test fun vodTargetParsesCardKeys() {
        assertEquals(Kind.MOVIE to 12L, WatchNext.vodTarget("MOVIE:12"))
        assertEquals(Kind.SERIES to 3L, WatchNext.vodTarget("SERIES:3"))
        assertNull(WatchNext.vodTarget(WatchNext.LIVE))
        assertNull(WatchNext.vodTarget("BOGUS:1"))
        assertNull(WatchNext.vodTarget("MOVIE:x"))
        assertNull(WatchNext.vodTarget(null))
    }
}
