package com.matflixtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

class ScanTest {
    @Test fun pressesGo2x3x4xThenStay() {
        assertEquals(listOf(2, 3, 4, 4), generateSequence(nextScan(0, 1)) { nextScan(it, 1) }.take(4).toList())
        assertEquals(listOf(-2, -3, -4, -4), generateSequence(nextScan(0, -1)) { nextScan(it, -1) }.take(4).toList())
    }

    @Test fun theOtherWayStartsAt2x() {
        assertEquals(-2, nextScan(4, -1))
        assertEquals(2, nextScan(-3, 1))
    }
}
