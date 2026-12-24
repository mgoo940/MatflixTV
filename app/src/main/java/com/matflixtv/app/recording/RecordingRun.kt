package com.matflixtv.app.recording

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.login
import com.matflixtv.app.data.source.streamRequest
import java.io.FilterOutputStream
import java.io.OutputStream

/**
 * One recording from start to its final row. [otherStreams]: another stream of this app was open at the start (a
 * refusal then means the provider allows no second one). Stopping = cancelling the caller; what was saved is kept.
 */
suspend fun runRecording(id: Long, db: AppDatabase, store: RecordingStore, capture: StreamCapture, shared: SharedCapture, otherStreams: () -> Boolean,
                         now: () -> Long = System::currentTimeMillis, resolve: suspend (String) -> String = { it },
                         catchUp: suspend (ProviderEntity, ChannelEntity, Long, Long) -> List<String> = { _, _, _, _ -> emptyList() },
                         is4kChannel: (ChannelEntity) -> Boolean = { false },
                         wasStoppedFor4k: (Long) -> Boolean = { false },
                         on4kDetected: (Long) -> Unit = {}): RecStatus {
    val dao = db.recordingDao()
    val row = dao.get(id) ?: return RecStatus.FAILED
    suspend fun finish(status: RecStatus, reason: String?, location: String?, bytes: Long): RecStatus {
        Log.i(TAG, "recording $id ended: $status ${reason.orEmpty()}, $bytes bytes")
        // The row may have been deleted meanwhile; then there's nothing to write.
        dao.get(id)?.let { dao.update(it.copy(status = status, statusReason = reason, actualEnd = now(), location = location, bytes = bytes)) }
        return status
    }
    val ch = row.channelId?.let { db.channelDao().get(it) } ?: return finish(RecStatus.FAILED, "Channel no longer in the playlist", null, 0)
    val p = db.providerDao().get(ch.providerId) ?: return finish(RecStatus.FAILED, "Channel no longer in the playlist", null, 0)
    if (is4kChannel(ch)) return finish(RecStatus.FAILED, com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON, null, 0)
    // The capture copies bytes as they come: an encrypted stream would make an unplayable file.
    ch.drmType?.let { return finish(RecStatus.FAILED, "This channel uses DRM ($it) and can't be recorded", null, 0) }
    // Already over (#103): saved from catch-up, as fast as the provider sends it, until its end.
    val past = row.scheduledEnd <= now()
    val links = if (past) catchUp(p, ch, row.scheduledStart, row.scheduledEnd).ifEmpty {
        return finish(RecStatus.FAILED, "Failed — no catch-up for this programme", null, 0)
    } else null
    // shortcut: a portal link is fetched once; if the capture has to reconnect after it expired, the recording ends as stream lost.
    val others = otherStreams()
    // Resuming an interrupted catch-up download: add to its file, from the byte it reached.
    val resume = past && row.location != null && row.bytes > 0 && row.storage == store.kind
    val from = if (resume) row.bytes else 0L
    val (location, raw) = try {
        if (resume) row.location!! to store.append(row.location!!) else store.create(recordingFileName(row.channelName, row.title, now()))
    } catch (e: Exception) {
        Log.w(TAG, "can't create the recording file: $e")
        return finish(RecStatus.FAILED, "Failed — couldn't save to ${store.kind.label()}: ${e.message}", null, 0)
    }
    val out = Counting(raw)
    dao.update(row.copy(status = RecStatus.RECORDING, actualStart = now(), storage = store.kind, location = location))
    Log.i(TAG, "recording $id started: channel ${ch.id}, ${if (past) "catch-up" else "until ${java.util.Date(row.scheduledEnd)}"}")
    // Details beside the file are extra: a recording never fails over them.
    if (!resume) runCatching { store.writeInfo(location, infoText(row)) }.onFailure { Log.w(TAG, "no info file: $it") }
    suspend fun done(status: RecStatus, reason: String?): RecStatus {
        runCatching { out.close() }
        if (from + out.count == 0L) { runCatching { store.delete(location) }; return finish(status, reason, null, 0) }
        return finish(status, reason, location, from + out.count)
    }
    // A share's own free-space figure is often wrong (old Samba, pooled NAS such as Amahi/Greyhole report ~0): there the
    // server refusing a write (STATUS_DISK_FULL) is what stops a recording.
    val free: () -> Long? = if (store.kind == RecStorage.SMB) { { null } } else store::freeBytes
    return try {
        suspend fun run(url: String) = capture.capture(streamRequest(url, p.userAgent, p.login()), out, Long.MAX_VALUE,
            free, wholeFile = true, from = from) { b -> runBlocking { dao.setBytes(id, from + b) } }
        var end = if (links != null) run(links[0]) else shared.capture(ch.id, out, row.scheduledEnd, free, { b -> runBlocking { dao.setBytes(id, b) } }) {
            streamRequest(resolve(ch.streamUrl), p.userAgent, p.login())
        }
        // Catch-up's second link form, when the panel refuses the first (as the player does).
        if (end is CaptureEnd.Refused && links != null && links.size > 1) end = run(links[1])
        when (end) {
            CaptureEnd.Finished -> done(RecStatus.DONE, null)
            CaptureEnd.StreamLost -> done(RecStatus.STOPPED, STREAM_LOST)
            is CaptureEnd.Refused -> done(RecStatus.FAILED, if (others) "Failed — provider refused a second stream"
                else "Failed — the channel didn't start" + (end.code?.let { " (HTTP $it)" } ?: ""))
            CaptureEnd.StorageFull -> done(RecStatus.STOPPED, "Stopped — storage full")
            is CaptureEnd.WriteError -> done(RecStatus.STOPPED, "Stopped — ${end.message}")
            is CaptureEnd.Unsupported -> done(RecStatus.FAILED, "This channel can't be recorded (${end.why})")
            CaptureEnd.Unsupported4k -> {
                on4kDetected(ch.id)
                runCatching { out.close() }
                if (!resume) runCatching { store.delete(location) }
                finish(RecStatus.STOPPED, com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON, if (resume) location else null, if (resume) from else 0)
            }
            is CaptureEnd.NoLink -> done(RecStatus.FAILED, "Failed — ${end.message ?: "no stream link"}")
            CaptureEnd.CantResume -> done(RecStatus.STOPPED, CANT_RESUME)
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) {
            if (wasStoppedFor4k(id)) {
                runCatching { out.close() }
                if (!resume) runCatching { store.delete(location) }
                finish(RecStatus.STOPPED, com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON, if (resume) location else null, if (resume) from else 0)
            } else {
                // Stopped at (or after) its end, e.g. handed over to the next programme on the channel: that's a finished one.
                val endedNormally = !past && (dao.get(id)?.scheduledEnd ?: Long.MAX_VALUE) <= now() + 1_000
                done(if (endedNormally) RecStatus.DONE else RecStatus.STOPPED, null)
            }
        }
        throw e
    }
}

fun RecStorage.label() = when (this) { RecStorage.INTERNAL -> "internal storage"; RecStorage.USB -> "the USB drive"; RecStorage.SMB -> "the network share" }

private class Counting(out: OutputStream) : FilterOutputStream(out) {
    var count = 0L
        private set
    override fun write(b: Int) { out.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
}

private const val TAG = "MatflixRecord"
const val CANT_RESUME = "Stopped — the provider can't resume this download"
const val STREAM_LOST = "Stopped — stream lost"
