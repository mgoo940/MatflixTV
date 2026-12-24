package com.matflixtv.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerZoneTest {
    private val at = 1_796_685_611L // 2026-12-07 23:20:11 UTC

    @Test fun namedZoneAgreeingIsKept() = assertEquals("Europe/London", serverZone("Europe/London", "2026-12-07 23:20:11", at)?.id)
    @Test fun clockAheadOfNameWins() = assertEquals(3_600_000, serverZone("Europe/London", "2026-12-08 00:20:11", at)?.rawOffset)
    @Test fun noClockFallsBackToName() = assertEquals("Europe/Paris", serverZone("Europe/Paris", null, null)?.id)
    @Test fun noNameUsesClock() = assertEquals(-18_000_000, serverZone(null, "2026-12-07 18:20:11", at)?.rawOffset)
}
