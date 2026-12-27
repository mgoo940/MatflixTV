package com.matflixtv.app

import org.junit.Assert.assertEquals
import org.junit.Test

class SmokeTest {
    @Test
    fun applicationIdAndVersionAreCorrect() {
        assertEquals("com.matflixtv.app", BuildConfig.APPLICATION_ID)
        assertEquals("1.3.2", BuildConfig.VERSION_NAME)
        assertEquals(29, BuildConfig.VERSION_CODE)
    }
}
