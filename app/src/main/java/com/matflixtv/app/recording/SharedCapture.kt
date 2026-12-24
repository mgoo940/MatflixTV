package com.matflixtv.app.recording

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.matflixtv.app.data.source.StreamRequest
import java.io.IOException
import java.io.OutputStream

/**
 * One connection per channel, however many recordings are on it (#219): back-to-back programmes overlap by their padding,
 * and each file gets all of its own minutes. One recording ending, stopped or failing to write leaves the others going;
 * the connection closes with the last one.
 */
class SharedCapture(private val capture: StreamCapture, private val clock: () -> Long = System::currentTimeMillis) {
    private class Tap(val w: CaptureWriter, val deadline: Long) { val end = CompletableDeferred<CaptureEnd>() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lines = HashMap<Long, Line>()

    /** What the channel sends, to every recording on it. */
    private inner class Line(first: Tap) : OutputStream() {
        private val taps = mutableListOf(first)
        private var closed = false
        lateinit var job: Job

        @Synchronized fun add(t: Tap): Boolean { if (t in taps) return true; if (!closed) taps += t; return !closed }
        /** True = that was the last one. */
        @Synchronized fun leave(t: Tap): Boolean { taps -= t; if (taps.isEmpty()) closed = true; return closed }
        @Synchronized fun deadline(): Long = taps.maxOfOrNull { it.deadline } ?: Long.MIN_VALUE

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
            val data = if (off == 0) b else b.copyOfRange(off, off + len)
            for (t in taps.toList()) {
                if (clock() >= t.deadline) end(t, CaptureEnd.Finished)
                else try { t.w.write(data, len) } catch (e: Exception) { end(t, (e as? WriteFailed)?.end ?: CaptureEnd.WriteError(e.message ?: "write error")) }
            }
            if (taps.isEmpty()) throw WriteFailed(CaptureEnd.Finished) // not an error: one joining right now connects again
        }
        private fun end(t: Tap, e: CaptureEnd) { taps -= t; t.end.complete(e) }

        /** The connection is over. False = a recording with time left joined just as it finished: connect again. */
        @Synchronized fun close(e: CaptureEnd): Boolean {
            taps.filter { clock() >= it.deadline }.forEach { end(it, CaptureEnd.Finished) }
            if (e == CaptureEnd.Finished && taps.isNotEmpty()) return false
            closed = true
            taps.toList().forEach { end(it, e) }
            return true
        }
    }

    /** Saves channel [key] to [out] until [deadline], over the connection already open for it, or else a new one to [open]'s address. */
    suspend fun capture(key: Long, out: OutputStream, deadline: Long, freeBytes: () -> Long?, onBytes: (Long) -> Unit, open: suspend () -> StreamRequest): CaptureEnd {
        val tap = Tap(CaptureWriter(out, freeBytes, onBytes), deadline)
        var line: Line
        while (true) {
            line = synchronized(lines) { lines.getOrPut(key) { Line(tap).also { start(key, it, open) } } }
            if (line.add(tap)) break
            line.job.join() // closing: its connection goes first, the provider may allow only one
        }
        try {
            return tap.end.await()
        } finally {
            withContext(NonCancellable) { if (line.leave(tap)) line.job.cancelAndJoin() }
            runCatching { out.flush() }
        }
    }

    private fun start(key: Long, line: Line, open: suspend () -> StreamRequest) {
        line.job = scope.launch {
            try {
                do {
                    val end = try { capture.capture(open(), line, line::deadline, { null }) {} }
                        catch (e: CancellationException) { throw e } catch (e: Exception) { CaptureEnd.NoLink(e.message) }
                } while (!line.close(end))
            } finally {
                line.close(CaptureEnd.StreamLost) // cut off: nobody is left waiting
                synchronized(lines) { lines.remove(key) }
            }
        }
    }
}
