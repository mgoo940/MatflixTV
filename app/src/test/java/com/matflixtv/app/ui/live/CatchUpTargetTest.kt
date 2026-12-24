package com.matflixtv.app.ui.live

import com.matflixtv.app.data.repo.GuideProgramme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatchUpTargetTest {
    private val h = 3_600_000L
    private val progs = listOf(GuideProgramme("A", null, null, 21 * h, 22 * h), GuideProgramme("B", null, null, 22 * h, 23 * h))

    @Test fun programmeAndOffsetAtTime() {
        val (p, off) = catchUpTarget(progs, 22 * h + 30 * 60_000L)!!
        assertEquals("B", p.title)
        assertEquals(30 * 60_000L, off)
    }

    @Test fun nothingCoversTime() = assertNull(catchUpTarget(progs, 23 * h + 1))
}
