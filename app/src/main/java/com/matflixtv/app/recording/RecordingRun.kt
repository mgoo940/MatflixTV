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
 * Builds the ordered list of channels to try for a live recording: [primary] first, followed by
 * merged sibling sources that are visible, non-DRM, and NOT 4K. Never falls back to a 4K channel.
 */
internal fun selectRecordingFailoverCandidates(
    primary: ChannelEntity,
    siblings: List<ChannelEntity>,
    is4kChannel: (ChannelEntity) -> Boolean,
): List<ChannelEntity> {
    val out = ArrayList<ChannelEntity>(1 + siblings.size)
    val seenIds = HashSet<Long>()
    val seenUrls = HashSet<String>()
    fun consider(ch: ChannelEntity, allowHidden: Boolean) {
        if (!allowHidden && ch.hidden) return
        if (ch.drmType != null) return
        if (is4kChannel(ch)) return
        if (!seenIds.add(ch.id)) return
        if (!seenUrls.add(ch.streamUrl)) return
        out += ch
    }
    consider(primary, allowHidden = true)
    for (s in siblings) consider(s, allowHidden = false)
    return out
}

/**
 * One recording from start to its final row. [otherStreams]: another stream of this app was open at the start (a
 * refusal then means the provider allows no second one). Stopping = cancelling the caller; what was saved is kept.
 */
suspend fun runRecording(id: Long, db: AppDatabase, store: RecordingStore, capture: StreamCapture, shared: SharedCapture, otherStreams: () -> Boolean,
                         now: () -> Long = System::currentTimeMillis, resolve: suspend (String) -> String = { it },
                         catchUp: suspend (ProviderEntity, ChannelEntity, Long, Long) -> List<String> = { _, _, _, _ -> emptyList() },
                         is4kChannel: (ChannelEntity) -> Boolean = { false },
                         wasStoppedFor4k: (Long) -> Boolean = { false },
                         on4kDetected: (Long) -> Unit = {},
                         sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }): RecStatus {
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
        suspend fun runCatchUpUrl(url: String): CaptureEnd {
            val offset = from + out.count
            return capture.capture(streamRequest(url, p.userAgent, p.login()), out, Long.MAX_VALUE,
                free, wholeFile = true, from = offset) { _ -> runBlocking { dao.setBytes(id, from + out.count) } }
        }

        val end: CaptureEnd = if (links != null) {
            var attempt = 0
            var result: CaptureEnd = CaptureEnd.Refused(null)
            while (true) {
                result = runCatchUpUrl(links[0])
                // Catch-up's second link form, when the panel refuses the first (as the player does).
                if (result is CaptureEnd.Refused && links.size > 1) {
                    result = runCatchUpUrl(links[1])
                }
                if (result == CaptureEnd.Finished || !isTransientRecordingFailure(result)) break
                attempt++
                if (attempt >= MAX_RECORDING_RETRIES) break
                val wait = RETRY_BACKOFFS[(attempt - 1).coerceIn(0, RETRY_BACKOFFS.lastIndex)]
                Log.i(TAG, "catch-up recording $id transient failure ($result), retry $attempt/$MAX_RECORDING_RETRIES in ${wait}ms")
                sleep(wait)
            }
            result
        } else {
            val mergeHead = ch.mergedInto?.let { db.channelDao().get(it) } ?: ch
            val siblings = if (mergeHead.mergeHead) {
                com.matflixtv.app.data.repo.ChannelMerge.sources(db.channelDao(), mergeHead)
            } else {
                emptyList()
            }
            val candidates = selectRecordingFailoverCandidates(ch, siblings, is4kChannel)
            var attempt = 0
            var result: CaptureEnd = CaptureEnd.Refused(null)
            var stopAll = false
            while (!stopAll) {
                for ((idx, cand) in candidates.withIndex()) {
                    if (now() >= row.scheduledEnd) {
                        result = CaptureEnd.Finished
                        stopAll = true
                        break
                    }
                    // Re-check 4K policy before attempting any failover sibling.
                    if (is4kChannel(cand)) continue
                    val candProv = if (cand.providerId == p.id) p else db.providerDao().get(cand.providerId) ?: continue
                    if (idx > 0) {
                        Log.i(TAG, "recording $id failing over to merged source channel ${cand.id} (${cand.name})")
                    }
                    result = shared.capture(
                        cand.id,
                        out,
                        row.scheduledEnd,
                        free,
                        { _ -> runBlocking { dao.setBytes(id, out.count) } },
                    ) {
                        streamRequest(resolve(cand.streamUrl), candProv.userAgent, candProv.login())
                    }
                    when (result) {
                        CaptureEnd.Finished -> { stopAll = true; break }
                        CaptureEnd.StorageFull,
                        is CaptureEnd.WriteError,
                        CaptureEnd.CantResume -> { stopAll = true; break }
                        CaptureEnd.Unsupported4k -> {
                            on4kDetected(cand.id)
                            // Primary channel detected 4K: strictly enforce 4K recording ban.
                            if (cand.id == ch.id) { stopAll = true; break }
                            // Failover sibling turned out to be 4K: skip and try next non-4K sibling.
                        }
                        else -> {
                            // Try next merged sibling if time remains before scheduled end.
                            if (now() >= row.scheduledEnd - FAILOVER_MIN_REMAINING_MS) {
                                stopAll = true
                                break
                            }
                        }
                    }
                }
                if (stopAll) break
                if (!isTransientRecordingFailure(result) || now() >= row.scheduledEnd - FAILOVER_MIN_REMAINING_MS) break
                attempt++
                if (attempt >= MAX_RECORDING_RETRIES) break
                val wait = RETRY_BACKOFFS[(attempt - 1).coerceIn(0, RETRY_BACKOFFS.lastIndex)]
                Log.i(TAG, "live recording $id transient failure ($result), retry $attempt/$MAX_RECORDING_RETRIES in ${wait}ms")
                sleep(wait)
            }
            result
        }

        when (end) {
            CaptureEnd.Finished -> done(RecStatus.DONE, null)
            CaptureEnd.StreamLost -> done(RecStatus.STOPPED, STREAM_LOST)
            is CaptureEnd.Refused -> if (from + out.count > 0L) {
                done(RecStatus.STOPPED, STREAM_LOST)
            } else {
                done(RecStatus.FAILED, if (others) "Failed — provider refused a second stream"
                    else "Failed — the channel didn't start" + (end.code?.let { " (HTTP $it)" } ?: ""))
            }
            CaptureEnd.StorageFull -> done(RecStatus.STOPPED, "Stopped — storage full")
            is CaptureEnd.WriteError -> done(RecStatus.STOPPED, "Stopped — ${end.message}")
            is CaptureEnd.Unsupported -> if (from + out.count > 0L) {
                done(RecStatus.STOPPED, STREAM_LOST)
            } else {
                done(RecStatus.FAILED, "This channel can't be recorded (${end.why})")
            }
            CaptureEnd.Unsupported4k -> {
                on4kDetected(ch.id)
                runCatching { out.close() }
                if (!resume) runCatching { store.delete(location) }
                finish(RecStatus.STOPPED, com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON, if (resume) location else null, if (resume) from else 0)
            }
            is CaptureEnd.NoLink -> if (from + out.count > 0L) {
                done(RecStatus.STOPPED, STREAM_LOST)
            } else {
                done(RecStatus.FAILED, "Failed — ${end.message ?: "no stream link"}")
            }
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
private const val MAX_RECORDING_RETRIES = 3
private val RETRY_BACKOFFS = longArrayOf(2_000L, 5_000L, 10_000L)
private const val FAILOVER_MIN_REMAINING_MS = 5_000L
const val CANT_RESUME = "Stopped — the provider can't resume this download"
const val STREAM_LOST = "Stopped — stream lost"
