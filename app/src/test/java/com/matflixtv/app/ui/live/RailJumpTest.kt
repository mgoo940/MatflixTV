package com.matflixtv.app.ui.live

import org.junit.Assert.assertEquals
import org.junit.Test

class RailJumpTest {
    // Sections start at 0 (this playlist), 5 and 9 (other playlists); 12 rows.
    private val starts = listOf(0, 5, 9)
    @Test fun upGoesToSectionTopThenPreviousSection() {
        assertEquals(5, railJump(starts, 12, 7, up = true))
        assertEquals(0, railJump(starts, 12, 5, up = true))
        assertEquals(0, railJump(starts, 12, 0, up = true))
    }
    @Test fun downGoesToNextSectionThenBottom() {
        assertEquals(5, railJump(starts, 12, 2, up = false))
        assertEquals(9, railJump(starts, 12, 5, up = false))
        assertEquals(11, railJump(starts, 12, 10, up = false))
    }

    @Test fun continuousScrollAcceleratesAndClampsWithoutWrapping() {
        assertEquals(true, railScrollDelayMs(0L) > railScrollDelayMs(600L))
        assertEquals(true, railScrollDelayMs(600L) > railScrollDelayMs(2_000L))
        assertEquals(1, railScrollStep(0L))
        assertEquals(true, railScrollStep(3_000L) > 1)
        assertEquals(3, railScrollNext(size = 10, from = 2, dir = 1, step = 1))
        assertEquals(9, railScrollNext(size = 10, from = 8, dir = 1, step = 3))
        assertEquals(9, railScrollNext(size = 10, from = 9, dir = 1, step = 1))
        assertEquals(0, railScrollNext(size = 10, from = 1, dir = -1, step = 3))
        assertEquals(0, railScrollNext(size = 10, from = 0, dir = -1, step = 1))
        assertEquals(0, railScrollNext(size = 0, from = 0, dir = 1, step = 1))
    }
}
