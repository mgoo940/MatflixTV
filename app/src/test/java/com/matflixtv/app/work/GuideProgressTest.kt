package com.matflixtv.app.work

import androidx.work.workDataOf
import com.matflixtv.app.ui.settings.stopwatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuideProgressTest {
    @Test fun progressIsReadBack() {
        val d = workDataOf("stage" to "SAVING", "source" to "UK1", "i" to 2, "n" to 6, "started" to 1000L)
        assertEquals(GuideProgress(GuideStage.SAVING, "UK1", 2, 6, 1000L), EpgRefreshWorker.progressOf(d))
        assertNull(EpgRefreshWorker.progressOf(workDataOf()))
    }

    @Test fun stopwatchFormats() {
        assertEquals("0:42", stopwatch(42_000)); assertEquals("12:05", stopwatch(725_000)); assertEquals("1:02:00", stopwatch(3_720_000)); assertEquals("0:00", stopwatch(-5))
    }
}
