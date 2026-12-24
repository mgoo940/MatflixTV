package com.matflixtv.app.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class HlsShiftTest {
    @get:Rule val tmp = TemporaryFolder()
    private val files = ConcurrentHashMap<String, ByteArray>()
    private val brokenLatch = CountDownLatch(1)
    private var shift: HlsShift? = null

    private val http = DataSource.Factory { object : DataSource {
        private var left = ByteArray(0)
        private var at: Uri? = null
        override fun addTransferListener(t: TransferListener) = Unit
        override fun open(s: DataSpec): Long {
            at = s.uri
            val b = files[s.uri.toString().substringAfter("http://x/")] ?: throw IOException("404 ${s.uri}")
            left = b.copyOfRange(s.position.toInt(), if (s.length == C.LENGTH_UNSET.toLong()) b.size else (s.position + s.length).toInt())
            return left.size.toLong()
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left.isEmpty()) return C.RESULT_END_OF_INPUT
            val n = minOf(len, left.size); left.copyInto(b, off, 0, n); left = left.copyOfRange(n, left.size); return n
        }
        override fun getUri(): Uri? = at
        override fun close() = Unit
    } }

    @After fun end() { shift?.close() }

    private fun begin(path: String, maxMs: Long = 60_000) = HlsShift(LocalShiftFiles(tmp.root.resolve("h")), http, Uri.parse("http://x/$path"), maxMs, 1_000_000,
        { 5_000_000L }, { brokenLatch.countDown() }).start().also { shift = it }

    private fun HlsShift.get(name: String): ByteArray = source().let { s ->
        s.open(DataSpec(Uri.parse("${HlsShift.ROOT}/$name")))
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(7)
        while (true) { val n = s.read(buf, 0, buf.size); if (n < 0) break; out.write(buf, 0, n) }
        s.close(); out.toByteArray()
    }

    private fun HlsShift.list() = HlsPlaylistParser().parse(Uri.parse("${HlsShift.ROOT}/index.m3u8"), get("index.m3u8").inputStream()) as HlsMediaPlaylist

    /** One-second segments [from]..[to]; their bytes are their number. */
    private fun publish(path: String, from: Int, to: Int, extra: (Int) -> String = { "" }) {
        for (i in from..to) files["$i.ts"] = ByteArray(20) { i.toByte() }
        files[path] = ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$from\n" +
            (from..to).joinToString("") { "${extra(it)}#EXTINF:1.0,\n$it.ts\n" }).toByteArray()
    }

    private fun until(what: () -> Boolean) { for (i in 0..100) { if (what()) return; Thread.sleep(50) }; throw AssertionError("not in time") }

    @Test fun startsNearTheEndAndKeepsWhatTheChannelDrops() {
        publish("a.m3u8", 10, 15)
        val t = begin("a.m3u8")
        assertEquals(listOf("s0.ts", "s1.ts", "s2.ts"), t.list().segments.map { it.url.substringAfterLast('/') })
        assertArrayEquals(ByteArray(20) { 13 }, t.get("s0.ts"))
        publish("a.m3u8", 14, 18)
        until { t.list().segments.size == 6 }
        publish("a.m3u8", 17, 20)
        until { t.list().segments.size == 8 }
        val l = t.list()
        assertEquals(0L, l.mediaSequence)
        assertTrue(l.segments.all { it.relativeDiscontinuitySequence == 0 })
        assertFalse(l.hasEndTag)
        assertArrayEquals(ByteArray(20) { 13 }, t.get("s0.ts"))
        assertArrayEquals(ByteArray(20) { 20 }, t.get("s7.ts"))
    }

    @Test fun theOldestGoesAndAGapIsADiscontinuityThatStaysCounted() {
        publish("a.m3u8", 1, 3)
        val t = begin("a.m3u8", maxMs = 4_000)
        until { t.list().segments.size == 3 }
        publish("a.m3u8", 8, 10) // 4–7 were missed
        until { t.list().segments.size >= 4 && t.list().segments.last().url.endsWith("s5.ts") }
        publish("a.m3u8", 9, 16)
        until { t.list().segments.last().url.endsWith("s11.ts") }
        until { t.list().mediaSequence >= 7 }
        assertEquals(1, t.list().discontinuitySequence)
        assertThrows(IOException::class.java) { t.get("s0.ts") }
        assertFalse(tmp.root.resolve("h/s0.ts").exists())
    }

    @Test fun keysAndInitSegmentsAreServedAndAnImpliedIvIsWrittenOut() {
        files["k"] = ByteArray(16) { 9 }; files["init.mp4"] = ByteArray(5) { 3 }
        publish("a.m3u8", 7, 9) { if (it == 7) "#EXT-X-MAP:URI=\"init.mp4\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n" else "" }
        val t = begin("a.m3u8")
        val s = t.list().segments
        assertEquals("7", s[0].encryptionIV!!.removePrefix("0x"))
        assertEquals("9", s[2].encryptionIV!!.removePrefix("0x"))
        assertArrayEquals(ByteArray(16) { 9 }, t.get(s[0].fullSegmentEncryptionKeyUri!!.substringAfterLast('/')))
        assertArrayEquals(ByteArray(5) { 3 }, t.get(s[0].initializationSegment!!.url.substringAfterLast('/')))
        assertNull(s[0].initializationSegment!!.fullSegmentEncryptionKeyUri)
    }

    @Test fun aLostSegmentIsAGap() {
        publish("a.m3u8", 1, 3); files.remove("2.ts")
        val t = begin("a.m3u8")
        until { t.list().segments[1].hasGapTag }
        assertArrayEquals(ByteArray(20) { 3 }, t.get("s2.ts"))
    }

    @Test fun whatCannotBeKeptIsHandedBack() {
        files["m.m3u8"] = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"en\",URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=100,AUDIO=\"a\"\nv.m3u8\n".toByteArray()
        val t = begin("m.m3u8")
        assertTrue(brokenLatch.await(5, TimeUnit.SECONDS))
        assertTrue(t.broken)
    }

    @Test fun aChannelThatIsGoneThrowsItsOwnErrorAndCloseRemovesTheFiles() {
        val t = begin("none.m3u8")
        assertTrue(assertThrows(IOException::class.java) { t.get("index.m3u8") }.message!!.startsWith("404"))
        assertFalse(t.broken)
        t.close()
        until { !tmp.root.resolve("h").exists() }
    }

    @Test fun variants() {
        fun v(rate: Int, h: Int, codecs: String) = HlsMultivariantPlaylist.Variant(Uri.EMPTY, Format.Builder().setPeakBitrate(rate).setAverageBitrate(rate).setHeight(h).setCodecs(codecs).build(), null, null, null, null)
        val all = listOf(v(1_000_000, 480, "avc1"), v(3_000_000, 1080, "avc1"), v(9_000_000, 1080, "avc1"), v(3_200_000, 1080, "hvc1"))
        assertEquals(3_000_000, pickVariant(all, 5_000_000)!!.format.bitrate)
        assertEquals(1_000_000, pickVariant(all, 100)!!.format.bitrate)
    }
}
