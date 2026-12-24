package com.matflixtv.app.ui.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RailOpeningTest {
    @Test fun keysRightAfterOpeningAreSwallowedLaterOnesFreeTheGuide() {
        assertTrue(railStillOpening(10_000, 10_000))
        assertTrue(railStillOpening(10_000, 10_499))
        assertFalse(railStillOpening(10_000, 10_500))
        assertFalse(railStillOpening(0, 60_000)) // flag left over long ago
    }
}

class ShiftBarTest {
    @Test fun fraction() {
        org.junit.Assert.assertEquals(1f, shiftBarFraction(0, 600_000), 0f)
        org.junit.Assert.assertEquals(.5f, shiftBarFraction(300_000, 600_000), 0f)
        org.junit.Assert.assertEquals(0f, shiftBarFraction(900_000, 600_000), 0f)
        org.junit.Assert.assertEquals(1f, shiftBarFraction(5_000, 0), 0f) // nothing kept yet
    }
}
