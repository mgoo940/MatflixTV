package com.matflixtv.app.ui.live

import com.matflixtv.app.data.repo.GuideProgramme
import org.junit.Assert.assertEquals
import org.junit.Test

class NowNextTest {
    private fun p(t: String, a: Long, b: Long, name: Boolean = false) = GuideProgramme(t, null, null, a, b, fromName = name)
    private val a = p("A", 10, 20); private val b = p("B", 20, 30); private val c = p("C", 30, 40)

    @Test fun nowAndNext() = assertEquals(a to b, nowNext(listOf(a, b, c), 15))
    @Test fun allOver() = assertEquals(null to null, nowNext(listOf(a, b, c), 45))
    @Test fun gapBeforeNext() = assertEquals(null to b, nowNext(listOf(b, c), 15))
    @Test fun nameAsGuideIsNotNow() = assertEquals(null to null, nowNext(listOf(p("N", 0, 100, name = true)), 15))
}
