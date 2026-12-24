package com.matflixtv.app.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * A live MPEG-TS stream that keeps going when the provider ends or stalls the connection. Some providers serve live TV
 * as HLS segments over one connection: about 30 s at once, a segment every ~10 s, then they close it after ~45 s. The
 * player saw that as the end of the stream (frozen until the watchdog reloaded it), and its own retries joined
 * overlapping video (a stutter or a jump back every ~40 s).
 *
 * Here a closed or stalled connection is reopened at once, and the new one's start, which repeats video already passed
 * on, is skipped by finding the last bytes passed on in it. If they aren't found, the new data is passed on as it comes.
 * [retries]: reconnects in a row that work but have nothing new. Live pause reads faster than it plays, so it catches up with the provider and waits more.
 */
@OptIn(UnstableApi::class)
/** #234: every reconnect sends the stream from its start again and nothing new: a dead source, not a slow one. */
class RepeatingStreamException : IOException("live stream repeats itself")

/** The address answered with a short text instead of video: a playlist, or a refusal. Media3 doesn't retry a ParserException by itself. */
@OptIn(UnstableApi::class)
class NotTsException(val text: String, status: Int?, type: String?, bytes: Long) :
    androidx.media3.common.ParserException("no video: HTTP $status $type, $bytes bytes: ${safeText(text)}", null, false, C.DATA_TYPE_MEDIA) {
    val isPlaylist get() = text.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U")
}

/** For the log: the start of [text] without anything that can hold a login or token (links, values). */
internal fun safeText(text: String) = text.replace(Regex("""\S*/\S*"""), "<link>").replace(Regex("""[=:]\s*[^\s<>]+"""), "=…").replace(Regex("""[\s\p{Cntrl}]+"""), " ").trim().take(200)

/** MPEG-TS has the sync byte 0x47 every 188 bytes. */
internal fun looksLikeTs(b: ByteArray, n: Int) = n > 0 && b[0] == 0x47.toByte() || (0 until minOf(188, n - 188)).any { b[it] == 0x47.toByte() && b[it + 188] == 0x47.toByte() }

/** The clock (PCR, 90 kHz) of the TS packet at [i]; null = it carries none. */
private fun pcr(b: ByteArray, i: Int): Long? =
    if (b[i + 3].toInt() and 0x20 == 0 || b[i + 4].toInt() and 0xFF < 7 || b[i + 5].toInt() and 0x10 == 0) null
    else (0..3).fold(0L) { t, k -> t shl 8 or (b[i + 6 + k].toLong() and 0xFF) } shl 1 or (b[i + 10].toLong() shr 7 and 1)

private fun pid(b: ByteArray, i: Int) = b[i + 1].toInt() and 0x1F shl 8 or (b[i + 2].toInt() and 0xFF)

/** Where the first whole TS packet in [from], [to) starts; -1 = none to be sure of. */
private fun firstPacket(b: ByteArray, from: Int, to: Int) =
    (from until minOf(from + 188, to - 376)).firstOrNull { b[it] == SYNC && b[it + 188] == SYNC && b[it + 376] == SYNC } ?: -1

private const val SYNC = 0x47.toByte()

class LiveTsDataSource(private val upstream: DataSource, private val retries: Int = 4, private val log: (String) -> Unit = { Log.i(TAG, it) }) : DataSource {
    private var spec: DataSpec? = null
    private val tail = ByteArray(TAIL)
    private var tailLen = 0
    private var clock = -1L // the last PCR passed on, and its PID
    private var clockPid = -1
    private var pending = ByteArray(0)
    private var pendingPos = 0
    private var failures = 0
    private var empty = 0 // reconnects in a row that worked but had nothing new
    private var total = 0L // bytes passed on since open
    private var first = true // still on the connection open() made
    private var wholeRepeats = 0 // #234: reconnects in a row that sent everything played so far again, and nothing more
    @Volatile private var closed = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        closed = false; clock = -1; tailLen = 0; pending = ByteArray(0); pendingPos = 0; failures = 0; empty = 0; total = 0; wholeRepeats = 0; first = true
        spec = dataSpec
        upstream.open(dataSpec)
        return C.LENGTH_UNSET.toLong() // live: a Content-Length the server sends is not the end of the stream
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (pendingPos < pending.size) {
                val n = minOf(length, pending.size - pendingPos)
                System.arraycopy(pending, pendingPos, buffer, offset, n)
                pendingPos += n
                remember(buffer, offset, n)
                return n
            }
            val error = try {
                val n = upstream.read(buffer, offset, length)
                if (n != C.RESULT_END_OF_INPUT) {
                    if (n > 0) { remember(buffer, offset, n); failures = 0; empty = 0 }
                    return n
                }
                null
            } catch (e: IOException) {
                if (closed || e.stopped()) throw e
                e
            }
            // Reconnecting to a short text went on for ever (Reddit, 19 Dec). It all fits in [tail], the last bytes passed on.
            if (error == null && first && total in 1..TAIL && !looksLikeTs(tail, tailLen)) throw NotTsException(String(tail, 0, tailLen),
                (upstream as? androidx.media3.datasource.HttpDataSource)?.responseCode, upstream.responseHeaders["Content-Type"]?.firstOrNull(), total)
            reconnect(error)
        }
    }

    /** Reopens the stream and queues what follows the bytes already passed on; throws once reconnects keep failing. */
    private fun reconnect(cause: IOException?) {
        val spec = spec ?: throw IOException("not open")
        first = false
        val needle = tail.copyOf(tailLen)
        while (true) {
            if (closed) throw IOException("closed")
            // A dead channel some providers serve: the same short file on every connection (black, silent).
            if (wholeRepeats >= 3) throw RepeatingStreamException() // ~3 s of reconnects: a live stream has moved on by then
            if (++failures > MAX_FAILURES || empty >= retries) throw cause ?: IOException("live stream ended")
            runCatching { upstream.close() }
            val attempt = failures + empty
            if (attempt > 1) Thread.sleep((500L * (attempt - 1)).coerceAtMost(3_000L))
            try {
                upstream.open(spec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET.toLong()).build())
                if (closed) { runCatching { upstream.close() }; throw IOException("closed") } // close() came before there was a connection to close
                pending = align(needle); pendingPos = 0
                log("reconnected after ${cause?.javaClass?.simpleName ?: "end of stream"} (attempt $attempt, ${pending.size} new)")
                return
            } catch (e: IOException) {
                if (closed || e.stopped()) throw e
                log("reconnect failed: $e")
            }
        }
    }

    /** The thread was interrupted: the channel was left. Reconnecting would hold the login's only connection (409 for the next one). */
    private fun IOException.stopped() = this is java.io.InterruptedIOException && this !is java.net.SocketTimeoutException ||
        cause.let { it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException }

    /**
     * Reads the new connection until [needle] (the last bytes passed on) is found and returns what follows it. Gives up
     * after [WINDOW] bytes or [WINDOW_MS] and returns everything read: better a repeat than a gap. The stream's own clock
     * ends the search sooner, as long as it runs on steadily: a connection that starts a little after what was passed on repeats nothing.
     */
    private fun align(needle: ByteArray): ByteArray {
        if (needle.size < MIN_NEEDLE) return ByteArray(0)
        val fail = IntArray(needle.size) // KMP failure table
        var k = 0
        for (i in 1 until needle.size) {
            while (k > 0 && needle[i] != needle[k]) k = fail[k - 1]
            if (needle[i] == needle[k]) k++
            fail[i] = k
        }
        var got = ByteArray(1 shl 20)
        var size = 0
        var matched = 0
        val until = System.currentTimeMillis() + WINDOW_MS
        var last = clock // -1 = the clock can't be used: some providers' jumps by minutes between segments (user, 19 Dec)
        var before = -1L // the previous clock in this connection
        var packet = -1 // the next packet whose clock is looked at
        var lost = 0 // where to look for the next packet from, when that isn't known
        var started = false // a clock was seen: this connection repeats something
        var newer = -1 // the first packet after what was passed on
        while (size < WINDOW && System.currentTimeMillis() < until) {
            if (got.size - size < CHUNK) got = got.copyOf(got.size * 2)
            if (closed) throw IOException("closed")
            val n = upstream.read(got, size, CHUNK)
            if (n == C.RESULT_END_OF_INPUT) break
            for (i in size until size + n) {
                while (matched > 0 && got[i] != needle[matched]) matched = fail[matched - 1]
                if (got[i] == needle[matched]) matched++
                if (matched == needle.size) {
                    failures = 0
                    if (i + 1 < size + n) { empty = 0; wholeRepeats = 0 } else { empty++; if (i + 1L == total) wholeRepeats++ else wholeRepeats = 0 }
                    log("joined: skipped ${i + 1} bytes already played")
                    return got.copyOfRange(i + 1, size + n)
                }
            }
            size += n
            if (last < 0) continue
            if (packet < 0) { packet = firstPacket(got, lost, size); if (packet < 0) lost = maxOf(lost, size - 564) }
            while (packet >= 0 && packet + 188 <= size) {
                val at = packet
                if (got[at] != SYNC) { lost = at; packet = -1; break } // the bytes are still compared
                packet += 188
                val t = pcr(got, at) ?: continue
                val ahead = (t - last and PCR_MASK).let { if (it > PCR_MASK / 2) it - PCR_MASK - 1 else it }
                if (pid(got, at) != clockPid || ahead !in -MAX_REPEAT..MAX_GAP || before >= 0 && (t - before and PCR_MASK) > JOIN_SLACK) { last = -1; break }
                before = t
                if (!started && ahead > 0) {
                    log("nothing repeated (clock ${ahead / 90} ms on): passing on $size bytes")
                    return got.copyOf(size)
                }
                started = true
                if (ahead > 0 && newer < 0) newer = at
                if (ahead > JOIN_SLACK) {
                    log("joined by the clock: skipped $newer bytes already played")
                    return got.copyOfRange(newer, size)
                }
            }
        }
        log("join point not found in $size bytes: passing them on")
        return got.copyOf(size)
    }

    private fun remember(b: ByteArray, off: Int, n: Int) {
        total += n
        val p = firstPacket(b, off, off + n)
        if (p >= 0) for (i in off + n - 188 - (off + n - p) % 188 downTo p step 188) if (b[i] == SYNC) { clock = pcr(b, i) ?: continue; clockPid = pid(b, i); break }
        if (n >= TAIL) { System.arraycopy(b, off + n - TAIL, tail, 0, TAIL); tailLen = TAIL; return }
        val keep = minOf(tailLen, TAIL - n)
        System.arraycopy(tail, tailLen - keep, tail, 0, keep)
        System.arraycopy(b, off, tail, keep, n)
        tailLen = keep + n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        closed = true
        upstream.close()
    }

    companion object {
        const val TAG = "MatflixPlayer"
        private const val TAIL = 188 * 16 // 16 TS packets: unique enough to find in the repeated video
        private const val MIN_NEEDLE = 188 * 4
        private const val MAX_FAILURES = 4
        private const val CHUNK = 64 * 1024
        private const val WINDOW = 48 shl 20
        private const val WINDOW_MS = 6_000L
        private const val PCR_MASK = (1L shl 33) - 1
        private const val MAX_REPEAT = 45 * 90_000L
        private const val MAX_GAP = 45 * 90_000L
        private const val JOIN_SLACK = 90_000L // the last clock seen can be a little older than the last byte
    }
}
