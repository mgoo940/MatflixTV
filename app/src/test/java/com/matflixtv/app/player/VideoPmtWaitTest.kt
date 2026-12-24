package com.matflixtv.app.player

import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VideoPmtWaitTest {
    /** Takes whatever the wait passes on. */
    private class Sink : Extractor {
        val got = ByteArrayOutputStream()
        override fun sniff(input: ExtractorInput) = true
        override fun init(output: ExtractorOutput) {}
        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
            val b = ByteArray(188)
            if (!input.readFully(b, 0, 188, true)) return Extractor.RESULT_END_OF_INPUT
            got.write(b); return Extractor.RESULT_CONTINUE
        }
        override fun seek(position: Long, timeUs: Long) {}
        override fun release() {}
    }

    private fun packet(pid: Int, section: ByteArray? = null, fill: Int = 0): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47; p[1] = ((if (section != null) 0x40 else 0) or (pid shr 8)).toByte(); p[2] = pid.toByte(); p[3] = 0x10
        if (section != null) { p[4] = 0; section.copyInto(p, 5) } else p[4] = fill.toByte()
        return p
    }
    private fun section(tableId: Int, body: ByteArray): ByteArray {
        val len = 5 + body.size + 4 // header after length + body + CRC
        val sec = byteArrayOf(tableId.toByte(), (0xB0 or (len shr 8)).toByte(), len.toByte(), 0, 1, 0xC1.toByte(), 0, 0) + body
        val crc = androidx.media3.common.util.Util.crc32(sec, 0, sec.size, -1) // Media3 drops a table with a bad CRC
        return sec + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
    }
    private val pat = packet(0, section(0, byteArrayOf(0, 1, (0xE0 or 0x01).toByte(), 0x00))) // programme 1 → PMT PID 0x100
    private fun pmt(vararg types: Int): ByteArray {
        var es = byteArrayOf()
        types.forEachIndexed { i, t -> es += byteArrayOf(t.toByte(), 0xE1.toByte(), (0x01 + i).toByte(), 0xF0.toByte(), 0) }
        return packet(0x100, section(2, byteArrayOf(0xE1.toByte(), 0x01, 0xF0.toByte(), 0) + es))
    }
    private val audio = 0x11; private val h264 = 0x1B

    private fun run(stream: List<ByteArray>, clock: () -> Long = { 0L }): List<ByteArray> {
        val bytes = stream.reduce { a, b -> a + b }
        val src = ByteArrayDataSource(bytes); src.open(DataSpec(android.net.Uri.EMPTY))
        val input = DefaultExtractorInput(src, 0, C.LENGTH_UNSET.toLong())
        val sink = Sink(); val wait = VideoPmtWait(sink, clock)
        while (wait.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
        return sink.got.toByteArray().toList().chunked(188).map { it.toByteArray() }
    }

    @Test fun videoInTheFirstTableLosesNothing() {
        val s = listOf(pat, pmt(h264, audio), packet(0x101, fill = 1), packet(0x102, fill = 2))
        assertEquals(s.map { it.toList() }, run(s).map { it.toList() })
    }

    @Test fun audioOnlyTableIsSkippedUntilOneWithVideo() {
        val s = listOf(pat, pmt(audio), packet(0x102, fill = 1), pat, pmt(h264, audio), pat, pmt(h264, audio), packet(0x101, fill = 2))
        assertEquals(s.drop(5).map { it.toList() }, run(s).map { it.toList() })
    }

    @Test fun radioPlaysAfterTheWait() {
        var now = 0L
        val s = listOf(pat, pmt(audio), packet(0x102, fill = 1), packet(0x102, fill = 2), pat, pmt(audio), packet(0x102, fill = 3))
        // Each packet read moves the clock on 2 s: the wait (5 s) ends during the third packet after the table.
        val got = run(s) { now.also { now += 2_000 } }
        assertEquals(listOf(pat, pmt(audio), packet(0x102, fill = 3)).map { it.toList() }, got.map { it.toList() })
    }

    @Test fun notTsPassesThrough() {
        val s = listOf(ByteArray(188) { 7 }, ByteArray(188) { 8 })
        assertEquals(s.map { it.toList() }, run(s).map { it.toList() })
    }

    @Test fun theLiveExtractorGetsTheVideoTrack() {
        val s = listOf(pat, pmt(audio), packet(0x102, fill = 1), pat, pmt(h264, audio), pat, pmt(h264, audio), packet(0x101, fill = 2))
        val src = ByteArrayDataSource(s.reduce { a, b -> a + b }); src.open(DataSpec(android.net.Uri.EMPTY))
        val input = DefaultExtractorInput(src, 0, C.LENGTH_UNSET.toLong())
        val ts = GuardedExtractors(emptyList()).createExtractors().single { it is VideoPmtWait }
        val types = ArrayList<Int>()
        ts.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): androidx.media3.extractor.TrackOutput { types += type; return androidx.media3.extractor.DiscardingTrackOutput() }
            override fun endTracks() {}
            override fun seekMap(seekMap: androidx.media3.extractor.SeekMap) {}
        })
        while (ts.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
        assertEquals(listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO), types.filter { it != C.TRACK_TYPE_TEXT })
    }
}
