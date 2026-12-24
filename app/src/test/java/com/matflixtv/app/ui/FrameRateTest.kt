package com.matflixtv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameRateTest {
    private val tv = listOf(23.976f, 24f, 25f, 29.97f, 50f, 59.94f, 60f)

    @Test fun pal25On60GoesTo50() = assertEquals(50f, bestRate(tv, 60f, 25f))
    @Test fun film23976PicksExact() = assertEquals(23.976f, bestRate(tv, 60f, 23.976f))
    @Test fun ntscOn50GoesTo5994() = assertEquals(59.94f, bestRate(tv, 50f, 29.97f))
    @Test fun alreadyMatching() = assertNull(bestRate(tv, 50f, 25f))
    @Test fun noMatchStays() = assertNull(bestRate(listOf(60f), 60f, 25f))
    @Test fun unknownRateStays() = assertNull(bestRate(tv, 60f, 0f))
}
