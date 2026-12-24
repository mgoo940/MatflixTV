package com.matflixtv.app.player

import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ts.TsPayloadReader
import org.junit.Assert.assertEquals
import org.junit.Test

class TimestampGuardTest {
    private val got = mutableListOf<Pair<Int, List<Int>>>()
    private val guard = TimestampGuard(object : TsPayloadReader {
        override fun init(a: TimestampAdjuster, o: ExtractorOutput, i: TsPayloadReader.TrackIdGenerator) = Unit
        override fun seek() = Unit
        override fun consume(data: ParsableByteArray, flags: Int) { got += flags to data.data.slice(data.position until data.limit()).map { it.toInt() } }
    })
    /** A PES header with or without a timestamp, then [body]. */
    private fun pes(pts: Boolean, vararg body: Int) =
        (listOf(0, 0, 1, 0xE0, 0, 0, 0x80) + (if (pts) listOf(0x80, 5, 1, 1, 1, 1, 1) else listOf(0, 0)) + body.toList()).map { it.toByte() }.toByteArray()

    @Test fun untimedPacketsWaitForATimestampThenContinueTheOneBefore() {
        guard.consume(ParsableByteArray(pes(false, 7)), 1); guard.consume(ParsableByteArray(byteArrayOf(8)), 0)
        assertEquals(0, got.size)
        val timed = pes(true, 9)
        guard.consume(ParsableByteArray(timed), 1); guard.consume(ParsableByteArray(byteArrayOf(10)), 0); guard.consume(ParsableByteArray(pes(false, 11, 12)), 1 or 4)
        assertEquals(listOf(1 to timed.map { it.toInt() }, 0 to listOf(10), 4 to listOf(11, 12)), got)
        guard.seek(); guard.consume(ParsableByteArray(pes(false, 13)), 1)
        assertEquals(3, got.size)
    }
}
