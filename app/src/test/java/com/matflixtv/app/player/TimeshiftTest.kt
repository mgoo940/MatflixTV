package com.matflixtv.app.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue

@RunWith(RobolectricTestRunner::class)
class TimeshiftTest {
    @get:Rule val tmp = TemporaryFolder()
    private var now = 1_000_000L

    /** A live stream handed over piece by piece; an empty piece ends it. */
    private class Feed : DataSource {
        val pieces = LinkedBlockingQueue<ByteArray>()
        override fun addTransferListener(t: TransferListener) = Unit
        override fun open(s: DataSpec) = C.LENGTH_UNSET.toLong()
        override fun read(b: ByteArray, off: Int, len: Int): Int = try {
            pieces.take().let { if (it.isEmpty()) C.RESULT_END_OF_INPUT else { it.copyInto(b, off); it.size } }
        } catch (e: InterruptedException) { throw IOException(e) }
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }

    private val spec = DataSpec(Uri.parse("http://x/1.ts"))
    private fun shift(feed: Feed, maxMs: Long = 60_000, maxBytes: Long = 1_000) =
        Timeshift(LocalShiftFiles(tmp.root.resolve("a")), feed, spec, maxMs, maxBytes, segmentBytes = 100, clock = { now }).start()

    private fun source(t: Timeshift, from: Long) = TimeshiftDataSource(t, from).also { it.open(spec) }
    private fun TimeshiftDataSource.take(n: Int) = ByteArray(n).also { b -> var got = 0; while (got < n) got += read(b, got, n - got) }
    private fun bytes(from: Int, n: Int) = ByteArray(n) { (from + it).toByte() }

    /** Waits until the pump has taken what was fed. */
    private fun Timeshift.until(end: Int) { source(this, end - 1L).take(1) }

    /** 19 Dec: the next channel opened while the last one's read was still blocked, and a one-connection login refused it. */
    @Test fun theNextChannelOpensAfterTheLastConnectionIsClosed() {
        val events = java.util.Collections.synchronizedList(ArrayList<String>())
        val reading = java.util.concurrent.CountDownLatch(1); val closed = java.util.concurrent.CountDownLatch(1)
        val stuck = object : DataSource by Feed() {
            override fun read(b: ByteArray, off: Int, len: Int): Int { // a socket read: only close() ends it
                reading.countDown()
                while (true) try { closed.await(); throw IOException("closed") } catch (_: InterruptedException) {}
            }
            override fun close() { if (closed.count > 0) { events += "closed"; closed.countDown() } }
        }
        val old = Timeshift(LocalShiftFiles(tmp.root.resolve("old")), stuck, spec, 60_000, 1_000, segmentBytes = 100).start()
        reading.await()
        val next = object : DataSource by Feed() { override fun open(s: DataSpec): Long { events += "opened"; return 0 } }
        AfterClose(next, old.close()).open(spec)
        assertEquals(listOf("closed", "opened"), events)
    }

    @Test fun readsAcrossFilesAndAgainFromAnEarlierTime() {
        val feed = Feed(); val t = shift(feed)
        feed.pieces += bytes(0, 150); t.until(150)
        now += 10_000
        feed.pieces += bytes(150, 150); t.until(300)
        assertArrayEquals(bytes(0, 300), source(t, 0).take(300))
        val (offset, time) = t.at(now - 1)!!
        assertEquals(0L to 1_000_000L, offset to time)
        assertEquals(150L, t.at(now)!!.first)
        assertArrayEquals(bytes(150, 100), source(t, 150).take(100))
        t.close()
    }

    @Test fun theOldestFileGoesOnceTheRestCoversTheLimit() {
        val feed = Feed(); val t = shift(feed, maxMs = 20_000)
        repeat(5) { i -> feed.pieces += bytes(i * 100, 100); t.until(i * 100 + 100); now += 10_000 }
        assertTrue(t.oldest!! > 1_000_000L)
        assertThrows(DataSourceException::class.java) { source(t, 0).take(1) }
        assertFalse(tmp.root.resolve("a/0.ts").exists())
        assertArrayEquals(bytes(400, 100), source(t, 400).take(100))
        t.close()
    }

    @Test fun theSizeLimitDropsFilesToo() {
        val feed = Feed(); val t = shift(feed, maxBytes = 250)
        repeat(6) { i -> feed.pieces += bytes(i * 100, 100); t.until(i * 100 + 100); now += 1_000 }
        assertTrue(tmp.root.resolve("a").listFiles()!!.size <= 4)
        t.close()
    }

    @Test fun anEndedStreamPlaysOutThenFailsAndCloseRemovesTheFiles() {
        val feed = Feed(); val t = shift(feed)
        feed.pieces += bytes(0, 50); feed.pieces += ByteArray(0)
        val s = source(t, 0)
        assertArrayEquals(bytes(0, 50), s.take(50))
        assertThrows(DataSourceException::class.java) { s.take(1) }
        t.close()
        for (i in 0..50) if (tmp.root.resolve("a").exists()) Thread.sleep(100)
        assertFalse(tmp.root.resolve("a").exists())
    }

    /** A network share: small reads go out in one write, and nothing is lost when the stream ends in the middle of one. */
    @Test fun smallReadsAreGatheredForANetworkShare() {
        val writes = java.util.Collections.synchronizedList(ArrayList<Int>())
        val local = LocalShiftFiles(tmp.root.resolve("share"))
        val share = object : ShiftFiles by local {
            override val chunk = 60
            override fun writer(name: String) = local.writer(name).let { w -> object : ShiftFiles.Writer by w {
                override fun write(pos: Long, b: ByteArray, off: Int, len: Int) { writes += len; w.write(pos, b, off, len) }
            } }
        }
        val feed = Feed()
        repeat(10) { feed.pieces += bytes(it * 10, 10) }; feed.pieces += ByteArray(0) // all there before the first read
        val t = Timeshift(share, feed, spec, 60_000, 10_000, segmentBytes = 1_000, clock = { now }).start()
        val s = source(t, 0)
        assertArrayEquals(bytes(0, 100), s.take(100))
        assertThrows(DataSourceException::class.java) { s.take(1) }
        assertEquals(listOf(60, 40), writes.toList())
        t.close()
    }

    @Test fun anErrorInTheMiddleOfAPieceComesAfterWhatWasRead() {
        var reads = 0
        val r = ChunkReader(object : DataSource by Feed() {
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (++reads == 3) throw IOException("lost"); return 10 }
        }, 60)
        assertEquals(20, r.read(ByteArray(100)))
        assertEquals("lost", assertThrows(IOException::class.java) { r.read(ByteArray(100)) }.message)
        assertEquals(3, reads)
    }

    @Test fun aStreamThatNeverStartsThrowsItsOwnError() {
        val feed = Feed(); val t = shift(feed)
        feed.pieces += ByteArray(0)
        assertEquals("live stream ended", assertThrows(IOException::class.java) { source(t, 0) }.message)
        t.close()
    }

    /** Answers [codes] one after the other, then plays. */
    private class Refusing(vararg codes: Int, private val feed: Feed = Feed()) : DataSource by feed {
        val left = LinkedBlockingQueue(codes.toList()); @Volatile var opens = 0
        override fun open(s: DataSpec): Long {
            opens++
            left.poll()?.let { throw androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(it, null, null, emptyMap(), s, ByteArray(0)) }
            feed.pieces += ByteArray(50)
            return 0
        }
    }
    private fun shift(d: DataSource) = Timeshift(LocalShiftFiles(tmp.root.resolve("a")), d, spec, 60_000, 1_000, segmentBytes = 100, clock = { now }).start()

    /** 19 Dec: a refused channel was asked for once, then not again for over 4 s. */
    @Test fun aRefusedChannelIsAskedForAgain() {
        val d = Refusing(409, 500); val t = shift(d)
        source(t, 0).take(50)
        assertEquals(3, d.opens)
        t.close()
    }

    @Test fun aMissingChannelIsNotAskedForAgain() {
        val d = Refusing(404); val t = shift(d)
        assertThrows(androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException::class.java) { source(t, 0) }
        assertEquals(1, d.opens)
        t.close()
    }

    @Test fun aRefusedChannelThatWasLeftIsNotAskedForAgain() {
        val d = Refusing(409, 409, 409, 409); val t = shift(d)
        while (d.opens == 0) Thread.sleep(5)
        t.close().join(2_000)
        val n = d.opens; Thread.sleep(700)
        assertEquals(n, d.opens)
    }

    @Test fun room() {
        assertEquals(321L shl 20, shiftRoom(642L shl 20))
        assertEquals(0L, shiftRoom(370L shl 20))
        assertEquals(4L shl 30, shiftRoom(8L shl 30))
    }

    @Test fun labels() {
        assertEquals("-2:35", com.matflixtv.app.ui.shiftLabel(155_000))
        assertEquals("-1:02:05", com.matflixtv.app.ui.shiftLabel(3_725_000))
    }

    @Test fun badgeHidesWhenPlayingBehindLive() {
        fun shown(p: Boolean, b: Long, s: Boolean, r: Boolean) = com.matflixtv.app.ui.shiftBadgeShown(p, b, s, r)
        assertEquals(true, shown(true, 0, false, false))       // paused
        assertEquals(true, shown(false, 0, true, false))       // scanning
        assertEquals(true, shown(false, 32_000, false, true))  // just after a key or the overlay
        assertEquals(false, shown(false, 32_000, false, false)) // playing behind live, left alone (#79)
        assertEquals(false, shown(false, 5_000, false, true))  // at live
    }
}
