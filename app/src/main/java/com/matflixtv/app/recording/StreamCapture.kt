package com.matflixtv.app.recording

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import com.matflixtv.app.data.source.StreamRequest
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** How a capture ended. Stopping is coroutine cancellation (the file is flushed first). */
sealed interface CaptureEnd {
    /** The deadline was reached. */
    data object Finished : CaptureEnd
    /** No data for the retry window after data had flowed, or the HLS stream ended. */
    data object StreamLost : CaptureEnd
    /** The first request failed or closed before any data. */
    data class Refused(val code: Int?) : CaptureEnd
    data object StorageFull : CaptureEnd
    data class WriteError(val message: String) : CaptureEnd
    data class Unsupported(val why: String) : CaptureEnd
    /** 4K/UHD live streams cannot be recorded locally. */
    data object Unsupported4k : CaptureEnd
    /** Resuming a download: the server can only send it from the start. */
    data object CantResume : CaptureEnd
    /** The channel's address couldn't be had (a Stalker portal's link). */
    data class NoLink(val message: String?) : CaptureEnd
}

/** HTTP status codes that represent transient upstream/network errors worth retrying. */
fun isTransientHttpCode(code: Int?): Boolean =
    code == null || code == 408 || code == 429 || code in 500..599

/** HTTP status codes that represent permanent rejection/missing streams (do not spin retrying). */
fun isPermanentHttpCode(code: Int): Boolean =
    code == 401 || code == 403 || code == 404 || code == 410

/** True when [end] is a transient network/upstream failure eligible for bounded retry. */
fun isTransientRecordingFailure(end: CaptureEnd): Boolean = when (end) {
    CaptureEnd.StreamLost -> true
    is CaptureEnd.Refused -> isTransientHttpCode(end.code)
    is CaptureEnd.NoLink -> true
    CaptureEnd.Finished,
    CaptureEnd.StorageFull,
    is CaptureEnd.WriteError,
    is CaptureEnd.Unsupported,
    CaptureEnd.Unsupported4k,
    CaptureEnd.CantResume -> false
}

/**
 * Saves a live stream as received: MPEG-TS bodies are copied, HLS media playlists are polled and their segments appended
 * in order. No remux. Never logs the URL or headers (they can hold the login).
 */
class StreamCapture(
    private val http: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val retryForMs: Long = 60_000,
) {
    private class Ended(val end: CaptureEnd) : Exception()
    private class TransientHttpError(val code: Int) : IOException("HTTP $code")

    /** [wholeFile]: a recording of the past (catch-up): the end of the stream is the end, and a drop reconnects from the byte it
     *  reached (an HTTP range) instead of the live edge. [from]: bytes already saved by an earlier run (resuming). */
    suspend fun capture(req: StreamRequest, out: OutputStream, deadline: Long, freeBytes: () -> Long?, wholeFile: Boolean = false, from: Long = 0,
                        onBytes: (Long) -> Unit): CaptureEnd = capture(req, out, { deadline }, freeBytes, wholeFile, from, onBytes)

    /** [deadline] is asked each time: it moves when another recording joins ([SharedCapture]). */
    suspend fun capture(req: StreamRequest, out: OutputStream, deadline: () -> Long, freeBytes: () -> Long?, wholeFile: Boolean = false, from: Long = 0,
                        onBytes: (Long) -> Unit): CaptureEnd =
        withContext(Dispatchers.IO) {
            if (req.url.substringBefore('?').endsWith(".mpd", ignoreCase = true)) return@withContext CaptureEnd.Unsupported("DASH")
            val w = CaptureWriter(out, freeBytes, onBytes)
            var hls: HttpUrl? = null // the media playlist, once known
            val seq = Seq() // outlives a failed poll, so segments already written are not appended again
            var failingSince: Long? = null
            var backoff = 1_000L
            var initialAttempts = 0
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (clock() >= deadline()) return@withContext CaptureEnd.Finished
                    try {
                        val before = w.total
                        val playlist = hls
                        if (playlist == null) {
                            val at = from + w.total
                            val parsed = fetch(req, req.url.toHttpUrl(), range = if (wholeFile && at > 0) at else null) { r ->
                                if (!r.isSuccessful) {
                                    if (w.total == 0L && from == 0L) {
                                        if (isTransientHttpCode(r.code)) throw TransientHttpError(r.code)
                                        throw Ended(CaptureEnd.Refused(r.code))
                                    } else {
                                        if (isPermanentHttpCode(r.code)) throw Ended(CaptureEnd.StreamLost)
                                        throw IOException("HTTP ${r.code}")
                                    }
                                }
                                // Asked to go on from a byte but sent from the start: appending would repeat the programme.
                                if (wholeFile && at > 0 && r.code != 206) throw Ended(CaptureEnd.CantResume)
                                val body = r.body!!.source()
                                body.request(16)
                                if (body.buffer.snapshot().utf8().removePrefix("\uFEFF").startsWith("#EXTM3U")) {
                                    parseHls(body.readUtf8(), r.request.url)?.let { it to r.request.url }
                                } else {
                                    copy(body.inputStream(), w, deadline)
                                    if (wholeFile) throw Ended(if (w.total == 0L && from == 0L) CaptureEnd.Refused(null) else CaptureEnd.Finished)
                                    if (clock() < deadline()) {
                                        if (w.total == 0L) throw IOException("stream closed before data")
                                        throw IOException("stream closed")
                                    }
                                    null
                                }
                            }
                            when (val p = parsed?.first) {
                                is Hls.Master -> {
                                    val chosen = p.variants.maxBy { it.bandwidth }
                                    if (com.matflixtv.app.player.is4kVideoDimensions(chosen.width, chosen.height)) {
                                        throw Ended(CaptureEnd.Unsupported4k)
                                    }
                                    hls = chosen.url
                                }
                                is Hls.Media -> { hls = parsed.second; appendMedia(p, req, w, seq, deadline, wholeFile) }
                                null -> Unit
                            }
                        } else {
                            val media = fetch(req, playlist) { r ->
                                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                                parseHls(r.body!!.string(), r.request.url) as? Hls.Media ?: throw IOException("not a media playlist")
                            }
                            appendMedia(media, req, w, seq, deadline, wholeFile)
                            if (clock() < deadline()) sleep((media.targetSec * 500L).coerceIn(1_000, 6_000))
                        }
                        if (w.total > before) { failingSince = null; backoff = 1_000; initialAttempts = 0 }
                    } catch (e: IOException) {
                        if (w.total == 0L && from == 0L) {
                            initialAttempts++
                            val code = (e as? TransientHttpError)?.code
                            if (initialAttempts >= INITIAL_MAX_ATTEMPTS || clock() >= deadline()) {
                                return@withContext CaptureEnd.Refused(code)
                            }
                            val wait = INITIAL_BACKOFFS[(initialAttempts - 1).coerceIn(0, INITIAL_BACKOFFS.lastIndex)]
                            Log.i(TAG, "initial stream connect failed (attempt $initialAttempts/$INITIAL_MAX_ATTEMPTS), retrying in ${wait}ms: ${e.message}")
                            sleep(wait)
                            continue
                        }
                        hls = null // the media/token URL may have expired: retry from the original URL
                        val since = failingSince ?: clock().also { failingSince = it }
                        if (clock() - since >= retryForMs) return@withContext CaptureEnd.StreamLost
                        Log.i(TAG, "stream dropped, retrying: ${e.message}")
                        sleep(backoff); backoff = (backoff * 2).coerceAtMost(10_000)
                    }
                }
                @Suppress("UNREACHABLE_CODE") CaptureEnd.Finished
            } catch (e: Ended) {
                e.end
            } catch (e: WriteFailed) {
                e.end
            } finally {
                runCatching { out.flush() }
            }
        }

    private class Seq(var last: Long = -1L)

    /** Appends the segments after [seq]; updates it after each segment written. */
    private suspend fun appendMedia(m: Hls.Media, req: StreamRequest, w: CaptureWriter, seq: Seq, deadline: () -> Long, wholeFile: Boolean = false) {
        m.unsupported?.let { throw Ended(CaptureEnd.Unsupported(it)) }
        val newest = m.firstSeq + m.segments.size - 1
        // The encoder restarted (sequence went backwards): take the new numbering from its start.
        if (seq.last > newest) seq.last = m.firstSeq - 1
        m.segments.forEachIndexed { i, url ->
            val n = m.firstSeq + i
            if (n <= seq.last) return@forEachIndexed
            if (clock() >= deadline()) return
            fetch(req, url) { r ->
                if (r.isSuccessful) copy(r.body!!.byteStream(), w) { Long.MAX_VALUE }
                else Log.i(TAG, "segment skipped: HTTP ${r.code}") // gone already: skip it rather than stall
            }
            seq.last = n
        }
        if (m.ended) throw Ended(if (w.total == 0L) CaptureEnd.Refused(null) else if (wholeFile) CaptureEnd.Finished else CaptureEnd.StreamLost)
    }

    private fun copy(input: InputStream, w: CaptureWriter, deadline: () -> Long) {
        val buf = ByteArray(64 * 1024)
        while (clock() < deadline()) {
            val n = input.read(buf)
            if (n < 0) return
            w.write(buf, n)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    /** Runs [use] on the response; a stop (cancellation) cancels the call so a blocked read returns at once. */
    private suspend fun <T> fetch(req: StreamRequest, url: HttpUrl, range: Long? = null, use: (Response) -> T): T {
        val call: Call = http.newCall(Request.Builder().url(url).apply {
            req.headers.forEach { (k, v) -> header(k, v) }
            range?.let { header("Range", "bytes=$it-") }
        }.build())
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) { call.cancel() }
        try {
            return call.execute().use(use)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive() // cancelled: surface as cancellation, not a stream drop
            throw e
        } finally {
            handle?.dispose()
        }
    }

}

internal class WriteFailed(val end: CaptureEnd) : Exception()

/** One recording's file: checks the free space and tells a full disk from other write errors. */
internal class CaptureWriter(private val out: OutputStream, private val freeBytes: () -> Long?, private val onBytes: (Long) -> Unit) {
    var total = 0L
        private set
    private var checkedBlock = -1L

    fun write(buf: ByteArray, n: Int) {
        val block = total / SPACE_CHECK
        if (block != checkedBlock) {
            checkedBlock = block
            freeBytes()?.let { if (it < MIN_FREE) { Log.w(TAG, "stopping: only $it bytes free"); throw WriteFailed(CaptureEnd.StorageFull) } }
        }
        try {
            out.write(buf, 0, n)
        } catch (e: WriteFailed) {
            throw e
        } catch (e: Exception) { // smbj reports a refused write as a RuntimeException (SMBApiException), not an IOException
            val m = e.message.orEmpty()
            Log.w(TAG, "write failed: $e")
            throw WriteFailed(if (listOf("ENOSPC", "No space", "DISK_FULL", "QUOTA_EXCEEDED").any { it in m }) CaptureEnd.StorageFull
                else CaptureEnd.WriteError(m.ifEmpty { "write error" }))
        }
        val before = total
        total += n
        if (total / MIB != before / MIB) {
            try { out.flush() } catch (e: IOException) { throw WriteFailed(CaptureEnd.WriteError(e.message ?: "write error")) }
            onBytes(total)
        }
    }
}

private const val TAG = "MatflixRecord"
private const val INITIAL_MAX_ATTEMPTS = 3
private val INITIAL_BACKOFFS = longArrayOf(2_000L, 5_000L, 10_000L)
private const val MIB = 1L shl 20
private const val SPACE_CHECK = 32 * MIB
private const val MIN_FREE = 64 * MIB
