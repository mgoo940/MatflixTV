package com.matflixtv.app.ui.settings

import com.matflixtv.app.data.db.EpgSourceEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class GuideStatusTest {
    private fun src(url: String, status: String?) = EpgSourceEntity(providerId = 1, url = url, priority = 0, lastStatus = status)

    @Test fun errorOfAGuideSwitchedOffIsNotShown() {
        val all = listOf(src("a", "OK · 16:48 · 103k programmes"), src("b", "Unable to resolve host"))
        assertEquals("Unable to resolve host", guideStatus(all))
        assertEquals("OK · 16:48 · 103k programmes", guideStatus(all, off = setOf("b")))
    }
}
