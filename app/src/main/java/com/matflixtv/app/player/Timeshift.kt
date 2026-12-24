package com.matflixtv.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Live pause and rewind (#79): one thread keeps reading the live stream into [files] whatever the player does, so a
 * pause neither drops the provider's connection nor opens a second one. The oldest file goes once the rest covers [maxMs], or
 * [maxBytes] is reached. Times are when the bytes arrived.
 */
@OptIn(UnstableApi::class)
class Timeshift(internal val files: ShiftFiles, private val upstream: DataSource, private val spec: DataSpec, private val maxMs: Long, private val maxBytes: Long,
                private val segmentBytes: Long = 8L shl 20, private val clock: () -> Long = System::currentTimeMillis) : LiveBuffer {
    private class Mark(val time: Long, val offset: Long)
    private val lock = Object()
    /** When the first byte arrived. */
    @Volatile var began: Long? = null
        private set
    private val marks = ArrayDeque<Mark>()
    private var start = 0L // the oldest byte kept, a multiple of segmentBytes
    private var end = 0L
    private var failure: IOException? = null
    /** Saving failed (storage full). */
    @Volatile override var broken = false
        private set
    @Volatile private var closed = false

    private fun file(offset: Long) = "${offset / segmentBytes}.ts"

    private val pump = Thread({
        var out: ShiftFiles.Writer? = null
        var failed = IOException("live stream ended")
        try {
            openUpstream()
            val buf = ByteArray(maxOf(64 * 1024, files.chunk))
            val reader = ChunkReader(upstream, files.chunk)
            while (!closed) {
                val n = reader.read(buf)
                if (n == C.RESULT_END_OF_INPUT) break
                var done = 0
                while (done < n) {
                    val at = end % segmentBytes
                    val take = minOf((n - done).toLong(), segmentBytes - at).toInt()
                    try {
                        if (out == null || at == 0L) { out?.close(); out = files.writer(file(end)) }
                        out.write(at, buf, done, take)
                    } catch (e: IOException) { broken = true; throw e }
                    done += take
                    synchronized(lock) {
                        val now = clock()
                        if (began == null) began = now
                        if (marks.isEmpty() || now - marks.last().time >= MARK_MS) marks.addLast(Mark(now, end))
                        end += take
                        evict(now)
                        lock.notifyAll()
                    }
                }
            }
        } catch (e: IOException) { failed = e } catch (e: RuntimeException) { failed = IOException(e) } catch (e: InterruptedException) {
            failed = IOException("closed") // close() interrupts the reconnect back-off sleep; uncaught it crashed the app (Craig, 5 Dec)
        } finally {
            runCatching { out?.close() }
            runCatching { upstream.close() }
            synchronized(lock) { failure = failed; lock.notifyAll() }
        }
    }, "timeshift").apply { isDaemon = true }

    fun start() = apply { pump.start() }

    /** A provider that still counts the last channel's connection refuses the new one (409, 5xx) for a moment: ask again soon. */
    private fun openUpstream() {
        for (wait in REFUSED_WAIT_MS) {
            try { upstream.open(spec); return } catch (e: HttpDataSource.InvalidResponseCodeException) {
                if (closed || e.responseCode != 409 && e.responseCode < 500) throw e
                android.util.Log.i(LiveTsDataSource.TAG, "refused (${e.responseCode}), asking again in $wait ms")
            }
            runCatching { upstream.close() }
            Thread.sleep(wait)
            if (closed) throw IOException("closed")
        }
        upstream.open(spec)
    }

    /** Drops whole files from the front while what follows them still covers the limit. */
    private fun evict(now: Long) {
        while (end - start > segmentBytes) {
            val next = start + segmentBytes
            val covered = marks.lastOrNull { it.offset <= next }?.time ?: return
            if (now - covered < maxMs && end - start <= maxBytes) return
            files.delete(file(start))
            start = next
            while (marks.size > 1 && marks[1].offset <= start) marks.removeFirst()
        }
    }

    /** When the oldest byte kept arrived; null before the first. */
    val oldest: Long? get() = synchronized(lock) { marks.firstOrNull { it.offset >= start }?.time }

    /** Where to read from for what arrived at [time]: the offset and its own arrival time. */
    fun at(time: Long): Pair<Long, Long>? = synchronized(lock) {
        val kept = marks.filter { it.offset >= start }
        (kept.lastOrNull { it.time <= time } ?: kept.firstOrNull())?.let { it.offset to it.time }
    }

    /** Waits for the first byte; a stream that never started throws its own error. */
    fun awaitStart() = synchronized(lock) {
        while (end == 0L) { failure?.let { throw it }; if (closed) throw IOException("closed"); lock.wait() }
    }

    /** Up to [length] bytes from [offset], waiting for more at the live end. */
    fun read(offset: Long, into: ByteArray, at: Int, length: Int, open: (String) -> ShiftFiles.Reader): Int {
        val n = synchronized(lock) {
            while (end <= offset) { failure?.let { throw gone(it) }; if (closed) throw gone(null); lock.wait() }
            if (offset < start) throw gone(null)
            minOf(length.toLong(), end - offset, segmentBytes - offset % segmentBytes).toInt()
        }
        open(file(offset)).read(offset % segmentBytes, into, at, n)
        return n
    }

    /** An error the player doesn't retry by itself: its retry would play the buffer again from where this source began. */
    private fun gone(cause: IOException?) = DataSourceException(cause, PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)

    override fun close(): Thread {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        pump.interrupt()
        // A read blocked in the socket isn't woken by the interrupt: the connection must go, the account may allow only one.
        Thread({
            pump.join(100)
            if (pump.isAlive) { runCatching { upstream.close() }; pump.join(5_000) }
            runCatching { files.deleteAll() }
        }, "timeshift-close").apply { isDaemon = true }.start()
        return pump
    }

    private companion object { const val MARK_MS = 500L; val REFUSED_WAIT_MS = longArrayOf(300, 600, 1_000) }
}

/**
 * Opens [upstream] once [last], which closes the last channel's connection, has ended: opened side by side, a login that allows
 * one connection refused the new channel for seconds (409; user, 19 Dec). At most [MAX_MS], in case the old one hangs.
 */
@OptIn(UnstableApi::class)
class AfterClose(private val upstream: DataSource, private val last: Thread) : DataSource by upstream {
    override fun open(dataSpec: DataSpec): Long {
        if (last.isAlive) {
            val t = System.nanoTime()
            try { last.join(MAX_MS) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw java.io.InterruptedIOException() }
            android.util.Log.i(LiveTsDataSource.TAG, "waited ${(System.nanoTime() - t) / 1_000_000} ms for the last connection to close${if (last.isAlive) ": still open" else ""}")
        }
        return upstream.open(dataSpec)
    }
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders // a Java default method: "by" leaves it out
    private companion object { const val MAX_MS = 2_000L }
}

/** Plays [shift] from byte [from]. */
@OptIn(UnstableApi::class)
class TimeshiftDataSource(private val shift: Timeshift, private val from: Long) : DataSource {
    private var uri: Uri? = null
    private var pos = 0L
    private var name: String? = null
    private var file: ShiftFiles.Reader? = null

    override fun addTransferListener(transferListener: TransferListener) = Unit

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        pos = from + dataSpec.position
        interruptible { shift.awaitStart() }
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = interruptible { shift.read(pos, buffer, offset, length) { f ->
            file?.takeIf { name == f } ?: shift.files.reader(f).also { file?.close(); file = it; name = f }
        } }
        pos += n
        return n
    }

    /** The player interrupts its loading thread to stop it. */
    private inline fun <T> interruptible(block: () -> T): T =
        try { block() } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw java.io.InterruptedIOException() }

    override fun getUri(): Uri? = uri

    override fun close() { uri = null; file?.close(); file = null; name = null }
}
