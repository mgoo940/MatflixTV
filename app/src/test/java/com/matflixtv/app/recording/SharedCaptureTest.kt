package com.matflixtv.app.recording

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import com.matflixtv.app.data.source.StreamRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** #219: back-to-back recordings of one channel overlap by their padding, over one connection. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
class SharedCaptureTest {
    private val server = MockWebServer()
    @Volatile private var now = 0L
    private val video = ByteArray(8 shl 20).also { java.util.Random(1).nextBytes(it) }
    private val shared = SharedCapture(StreamCapture(OkHttpClient(), clock = { now }, sleep = { delay(10) }), clock = { now })

    @Before fun setUp() {
        server.enqueue(MockResponse().setBody(Buffer().write(video)).throttleBody(32 * 1024, 20, TimeUnit.MILLISECONDS)) // ~5 s of "live"
        server.start()
    }
    @After fun tearDown() { server.shutdown() }

    private fun CoroutineScope.record(out: OutputStream, until: Long) = async(Dispatchers.IO) {
        shared.capture(1, out, until, { null }, {}) { StreamRequest(server.url("/1.ts").toString(), emptyMap()) }
    }
    private suspend fun ByteArrayOutputStream.grow() { val from = size(); withTimeout(5_000) { while (size() < from + 100_000) delay(5) } }
    private fun at(part: ByteArray): Int { val head = part.copyOf(64); return (0..video.size - 64).first { i -> head.indices.all { video[i + it] == head[it] } } }
    private fun assertVideo(from: Int, part: ByteArray) = assertArrayEquals(video.copyOfRange(from, from + part.size), part)

    @Test fun bothFilesHoldTheSharedMinutes() = runBlocking {
        val a = ByteArrayOutputStream(); val b = ByteArrayOutputStream()
        val first = record(a, 100); a.grow()
        val next = record(b, 200); b.grow()
        now = 100
        assertEquals(CaptureEnd.Finished, first.await())
        val size = a.size(); b.grow()
        assertEquals(size, a.size()) // the first ended at its own time, the next went on
        now = 200
        assertEquals(CaptureEnd.Finished, next.await())
        val start = at(b.toByteArray())
        assertTrue("no shared part", start < a.size())
        assertVideo(0, a.toByteArray()); assertVideo(start, b.toByteArray())
        assertEquals(1, server.requestCount)
    }

    @Test fun stoppingOneLeavesTheOther() = runBlocking {
        val a = ByteArrayOutputStream(); val b = ByteArrayOutputStream()
        val first = record(a, 100); a.grow()
        val next = record(b, 200); b.grow()
        first.cancelAndJoin(); b.grow()
        now = 200
        assertEquals(CaptureEnd.Finished, next.await())
        assertVideo(at(b.toByteArray()), b.toByteArray())
        assertEquals(1, server.requestCount)
    }

    @Test fun aFailedWriteEndsOnlyItsOwnRecording() = runBlocking {
        val b = ByteArrayOutputStream()
        val bad = object : OutputStream() { override fun write(x: Int) = throw IOException("ENOSPC"); override fun write(x: ByteArray, o: Int, n: Int) = throw IOException("ENOSPC") }
        val next = record(b, 200); b.grow()
        assertEquals(CaptureEnd.StorageFull, record(bad, 300).await()); b.grow()
        now = 200
        assertEquals(CaptureEnd.Finished, next.await())
        assertVideo(0, b.toByteArray())
        assertEquals(1, server.requestCount)
    }

    @Test fun oneStartedAfterTheLastEndedConnectsAgain() = runBlocking {
        val a = ByteArrayOutputStream(); val b = ByteArrayOutputStream()
        val first = record(a, 100); a.grow(); first.cancelAndJoin()
        server.enqueue(MockResponse().setBody(Buffer().write(video)).throttleBody(32 * 1024, 20, TimeUnit.MILLISECONDS))
        val next = record(b, 200); b.grow()
        now = 200
        assertEquals(CaptureEnd.Finished, next.await())
        assertEquals(2, server.requestCount)
    }
}
