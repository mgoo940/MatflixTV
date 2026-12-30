package com.matflixtv.app.recording

import kotlinx.coroutines.CoroutineScope
import com.matflixtv.app.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.logos.shownLogo
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.dayDate

/**
 * Recording actions for the UI, the alarms and the player. The service does the recording; this decides whether a
 * recording may start (connection limit, decisions 8–10) and keeps the rows.
 */
class RecordingRepository(
    private val db: AppDatabase,
    private val settings: suspend () -> AppSettings,
    private val arm: (RecordingEntity) -> Unit,
    private val disarm: (Long) -> Unit,
    /** The login's stream limit, refreshed from the provider when it can be; null = unknown. */
    private val limitOf: suspend (providerId: Long) -> Int?,
    /** The last known limit, without a network call (the player guard runs on every play). */
    private val storedLimit: (providerId: Long) -> Int?,
    private val activeProviderId: () -> Long?,
    private val startService: (Long) -> Unit,
    private val stopService: (Long) -> Unit,
    private val stopPlayer: () -> Unit,
    /** The player is showing a provider stream (not a recording). */
    private val watching: () -> Boolean,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    /** Dispatcharr channels with a key record on the server. */
    val server: ServerRecorder? = null,
    /** Identifies 4K/UHD live channels where local recording is disabled. */
    private val is4kChannel: (ChannelEntity) -> Boolean = { false },
) {
    private val dao = db.recordingDao()
    val prompt = MutableStateFlow<Prompt?>(null)
    /** Recordings the service is running now, by id (set by the service). */
    val running = MutableStateFlow<Map<Long, RecordingEntity>>(emptyMap())
    /** In-flight start guard preventing duplicate alarms or triggers from starting two writers for the same recording. */
    private val inFlightStarts = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    /** Active local recording IDs cancelled because their channel was detected as 4K at runtime. */
    private val stoppedFor4k = java.util.Collections.synchronizedSet(HashSet<Long>())
    /** "Keep recording" was picked: further plays are refused with a notice, not asked again, until recordings end. */
    private var declined = false

    fun consumeStoppedFor4k(id: Long): Boolean = stoppedFor4k.remove(id)

    private fun notify4kBlocked() {
        prompt.value = Prompt.Notice(com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON, res = R.string.live_4k_recording_unavailable)
    }

    /** Stops any active local recordings on [channelId] after runtime 4K detection without deleting completed recordings. */
    fun onChannelDetected4k(channelId: Long) {
        val active = running.value.values.filter { it.channelId == channelId && it.serverId == null }
        if (active.isEmpty()) return
        active.forEach { r ->
            stoppedFor4k.add(r.id)
            stopService(r.id)
        }
        notify4kBlocked()
    }

    fun observe(): Flow<List<RecordingEntity>> = dao.observeAll()

    /** (channelId, programmeStart) of programmes scheduled or recording: the guide's red dot and the menus' mark. */
    fun marks(): Flow<Set<Pair<Long, Long>>> = dao.observeAll().map { l ->
        l.filter { it.status == RecStatus.SCHEDULED || it.status == RecStatus.RECORDING }
            .mapNotNullTo(HashSet()) { r -> r.channelId?.let { c -> r.programmeStart?.let { c to it } } }
    }

    private fun row(ch: ChannelEntity, name: String, s: AppSettings, title: String, desc: String?, start: Long, end: Long, programmeStart: Long?) =
        RecordingEntity(providerId = ch.providerId, channelId = ch.id, channelName = name, channelLogo = shownLogo(ch, s.logoOrder),
            title = title, description = desc, scheduledStart = start, scheduledEnd = end, programmeStart = programmeStart)

    /** From now to the end of [current] (plus End late), or 4 hours without a guide. */
    suspend fun recordNow(ch: ChannelEntity, displayName: String, current: GuideProgramme?) {
        val s = settings()
        val t = now()
        val r = row(ch, displayName, s, current?.title ?: "Live recording", current?.desc, t,
            current?.let { it.stop + s.endLateMin * MIN } ?: (t + NO_GUIDE_CAP), null).copy(episodeNum = current?.episodeNum)
        if (onServer(ch, r, R.string.vod_rec_notice_recording, listOf(r.title))) return
        if (is4kChannel(ch)) { notify4kBlocked(); return }
        startNow(r, displayName)
    }

    /** A programme already shown, saved from catch-up now (#103). Uses a connection like Record now. */
    suspend fun recordCatchUp(ch: ChannelEntity, displayName: String, p: GuideProgramme) {
        if (is4kChannel(ch)) { notify4kBlocked(); return }
        val r = row(ch, displayName, settings(), p.title, p.desc, p.start, p.stop, null).copy(episodeNum = p.episodeNum)
        startNow(r, displayName)
    }

    /** Starts [r] at once, if the login has a connection for it (asks before stopping what's playing). */
    private suspend fun startNow(r: RecordingEntity, displayName: String) {
        val (inUse, w) = inUseFor(r)
        suspend fun go() { val id = if (r.id == 0L) dao.insert(r) else r.id.also { dao.update(r.copy(statusReason = null)) }; if (started(r.copy(id = id))) prompt.value = Prompt.Notice("Recording ${r.title}", res = R.string.vod_rec_notice_recording, args = listOf(r.title)) }
        when (gate(limitFor(r.providerId), inUse, w)) {
            Gate.GO -> go()
            Gate.ASK -> prompt.value = Prompt.RecordNowStopsWatching(displayName) { stopPlayer(); scope.launch { go() } }
            Gate.NO_FREE -> { val others = runningOn(r.providerId); prompt.value = Prompt.Notice("No free connection: ${others.first().title} is recording", res = R.string.vod_rec_notice_no_free, args = listOf(others.first().title)) }
        }
    }

    /** An interrupted catch-up download (#103): goes on from where it stopped, into the same file. */
    suspend fun resumeDownload(id: Long) {
        val r = dao.get(id)?.takeIf { it.fromCatchUp && it.status != RecStatus.RECORDING && it.location != null } ?: return
        val ch = r.channelId?.let { db.channelDao().get(it) }
        if (ch != null && is4kChannel(ch)) { notify4kBlocked(); return }
        startNow(r, r.channelName)
    }

    suspend fun schedule(ch: ChannelEntity, displayName: String, p: GuideProgramme) {
        if (onServer(ch, planned(ch, displayName, p, settings()), R.string.vod_rec_notice_scheduled, listOf(p.title, dayDate(p.start), clockTime(p.start)))) return
        if (is4kChannel(ch)) { notify4kBlocked(); return }
        learnLimit(ch.providerId)
        val r = add(ch, displayName, p)
        val over = r.id in overLimit(dao.withStatus(RecStatus.SCHEDULED, RecStatus.RECORDING), storedLimit)
        prompt.value = Prompt.Notice("Scheduled ${p.title}, ${dayDate(p.start)} ${clockTime(p.start)}", res = if (over) R.string.vod_rec_notice_scheduled_over else R.string.vod_rec_notice_scheduled,
            args = listOf(p.title, dayDate(p.start), clockTime(p.start)))
    }

    /** True = the Dispatcharr server took [r] (or said why it couldn't); false = record it on the box. */
    private suspend fun onServer(ch: ChannelEntity, r: RecordingEntity, res: Int, args: List<Any>): Boolean {
        val s = server?.takeIf { it.serves(ch) } ?: return false
        return try {
            (s.record(r, ch) != null).also { if (it) prompt.value = Prompt.Notice(r.title, res = res, args = args) }
        } catch (e: ServerRecordError) { prompt.value = Prompt.Notice(r.title, res = e.resId); true }
    }

    /** A server recording gone on the server and here; false (with a notice) if the server couldn't. */
    private suspend fun removeOnServer(r: RecordingEntity) = try { server?.remove(r) ?: dao.delete(r.id); true }
        catch (e: ServerRecordError) { prompt.value = Prompt.Notice(r.title, res = e.resId); false }

    /** Schedules [p] without a word; [ruleId] and [episode] when a rule does it (#219). */
    suspend fun add(ch: ChannelEntity, displayName: String, p: GuideProgramme, ruleId: Long? = null, episode: String? = null): RecordingEntity {
        val r = planned(ch, displayName, p, settings()).copy(ruleId = ruleId, episodeKey = episode)
        return r.copy(id = dao.insert(r)).also(arm)
    }

    private fun planned(ch: ChannelEntity, name: String, p: GuideProgramme, s: AppSettings) =
        row(ch, name, s, p.title, p.desc, maxOf(p.start - s.startEarlyMin * MIN, now()), p.stop + s.endLateMin * MIN, p.start).copy(episodeNum = p.episodeNum)

    /** Whether [p] on top of [waiting] needs more streams at once than the login allows. */
    suspend fun wouldBeOver(ch: ChannelEntity, p: GuideProgramme, waiting: List<RecordingEntity>) =
        -1L in overLimit(waiting + planned(ch, "", p, settings()).copy(id = -1), storedLimit)

    /** The waiting or running recordings that don't fit their login's stream limit. */
    fun over(rows: List<RecordingEntity>): Set<Long> = overLimit(rows.filter { it.serverId == null && (it.status == RecStatus.SCHEDULED || it.status == RecStatus.RECORDING) }, storedLimit)

    /** The guide moved [r]'s programme to [p]'s times. */
    suspend fun move(r: RecordingEntity, p: GuideProgramme) {
        val s = settings()
        retime(r.copy(programmeStart = p.start), p.start - s.startEarlyMin * MIN, p.stop + s.endLateMin * MIN)
    }

    /** New times for a waiting recording (a start gone by = now); an end before the start is ignored. */
    suspend fun retime(r: RecordingEntity, start: Long, end: Long) {
        val from = maxOf(start, now())
        if (dao.get(r.id)?.takeIf { it.serverId == null }?.status != RecStatus.SCHEDULED || end <= from) return
        val new = r.copy(scheduledStart = from, scheduledEnd = end)
        dao.update(new); disarm(r.id); arm(new)
    }

    /** A scheduled recording the user doesn't want: gone, and its rule (if any) leaves that episode alone. */
    suspend fun cancel(id: Long) {
        val r = dao.get(id)
        if (r?.serverId != null) { removeOnServer(r); return }
        remember(r); forget(id)
    }

    /** A scheduled recording's row and alarms. */
    suspend fun forget(id: Long) { disarm(id); dao.delete(id) }

    private suspend fun remember(r: RecordingEntity?) { if (r?.ruleId != null && r.episodeKey != null) db.recordRuleDao().markSeen(r.ruleId, r.episodeKey) }

    /** A running recording: the service stops it and keeps what was saved. */
    fun stop(id: Long) = stopService(id)

    /** A running server recording: stopped there, its part kept. */
    suspend fun stopOnServer(r: RecordingEntity) {
        try { server?.stop(r) } catch (e: ServerRecordError) { prompt.value = Prompt.Notice(r.title, res = e.resId) }
    }

    /**
     * Deletes a finished/failed/stopped recording from storage (via [deleteFile]) and then from the database.
     * On storage failure, reports a clear error and keeps the DB row intact. On success, writes a persistent
     * tombstone so rescans (SMB / Dispatcharr) never resurrect the deleted item.
     */
    suspend fun delete(id: Long, deleteFile: suspend (RecordingEntity) -> Unit): Boolean {
        val r = dao.get(id) ?: return false
        if (r.serverId != null) return removeOnServer(r) // its location is the server's, not a file here
        if (r.status == RecStatus.SCHEDULED) { cancel(id); return true }
        if (r.location != null) {
            try {
                deleteFile(r)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message?.takeIf { it.isNotBlank() } ?: "storage error"
                prompt.value = Prompt.Notice("Couldn't delete ${r.title}: $msg", res = R.string.vod_rec_delete_failed, args = listOf(r.title, msg))
                return false
            }
        }
        recordingDeletionKey(r)?.let { key ->
            db.deletedRecordingDao().upsert(
                com.matflixtv.app.data.db.DeletedRecordingEntity(
                    fileKey = key,
                    title = r.title,
                    channelId = r.channelId,
                    deletedAt = now(),
                ),
            )
        }
        remember(r)
        dao.delete(id)
        return true
    }

    suspend fun setPosition(id: Long, ms: Long) = dao.setPosition(id, ms)

    // Connection limits are per login, so only recordings and the player on the same playlist count.
    /** What [r] holds open: its channel live, or a catch-up download of its own. */
    private fun connection(r: RecordingEntity) = (r.scheduledEnd <= (r.actualStart ?: now())).let { past -> past to if (past) r.id else r.channelId }
    private fun runningOn(providerId: Long) = running.value.values.filter { it.providerId == providerId }
    private fun watchingOn(providerId: Long) = if (watching() && activeProviderId() == providerId) 1 else 0

    /** The provider's limit, or the last known one when it doesn't answer in time (an alarm must start promptly). */
    private suspend fun limitFor(providerId: Long) = withTimeoutOrNull(LIMIT_WAIT) { limitOf(providerId) } ?: storedLimit(providerId)

    /** Asks a login never asked before for its stream limit, so overlaps show from the first scheduled recording. */
    suspend fun learnLimit(providerId: Long) { if (storedLimit(providerId) == null) limitFor(providerId) }

    private fun inUseFor(r: RecordingEntity): Pair<Int, Int> {
        // Recordings of one channel share its connection (SharedCapture).
        val others = runningOn(r.providerId).filter { it.id != r.id }.map(::connection).distinct().count { it != connection(r) }
        val w = watchingOn(r.providerId)
        return others + w to w
    }

    /** One minute before a scheduled start (decision 8). */
    suspend fun onWarn(id: Long) {
        val r = dao.get(id)?.takeIf { it.status == RecStatus.SCHEDULED && it.serverId == null } ?: return
        if (!settings().recordingOn) return
        val ch = r.channelId?.let { db.channelDao().get(it) }
        if (ch != null && is4kChannel(ch)) return
        val (inUse, canFree) = inUseFor(r)
        if (gate(limitFor(r.providerId), inUse, canFree) == Gate.ASK) prompt.value = Prompt.StartsSoon(id, r.title, r.channelName, r.scheduledStart)
    }

    fun keepWatching(id: Long) {
        scope.launch { dao.get(id)?.let { dao.update(it.copy(skipAsked = true)) } }
        if ((prompt.value as? Prompt.StartsSoon)?.id == id) prompt.value = null
    }

    /** A scheduled start: record, skip or fail, by the answer at the warning and the connection limit. */
    suspend fun onStart(id: Long) {
        if (!inFlightStarts.add(id)) return // deduplicate concurrent alarm/re-arm triggers
        try {
            if (id in running.value) return // the alarm and the app's start-up re-arm can both start it
            val r = dao.get(id)?.takeIf { it.status == RecStatus.SCHEDULED && it.serverId == null } ?: return
            if ((prompt.value as? Prompt.StartsSoon)?.id == id) prompt.value = null
            if (r.skipAsked) { dao.update(r.copy(status = RecStatus.SKIPPED, statusReason = "Skipped — you were watching")); return }
            val ch = r.channelId?.let { db.channelDao().get(it) }
            if (ch == null) {
                dao.update(r.copy(status = RecStatus.FAILED, statusReason = "Channel no longer in the playlist")); return
            }
            if (is4kChannel(ch)) {
                disarm(id)
                dao.update(r.copy(status = RecStatus.FAILED, statusReason = com.matflixtv.app.player.REC_4K_UNAVAILABLE_REASON))
                notify4kBlocked()
                return
            }
            val (inUse, canFree) = inUseFor(r)
            when (gate(limitFor(r.providerId), inUse, canFree)) {
                Gate.NO_FREE -> { dao.update(r.copy(status = RecStatus.FAILED, statusReason = "No free connection")); return }
                Gate.ASK -> { stopPlayer(); prompt.value = Prompt.Notice("Recording ${r.title} — watching stopped", leavePlayer = true, res = R.string.vod_rec_notice_watching_stopped, args = listOf(r.title)) }
                Gate.GO -> Unit
            }
            started(r)
        } finally {
            inFlightStarts.remove(id)
        }
    }

    /** Counted as running at once, so a second start in the same moment sees the connection taken. False = it couldn't start. */
    private suspend fun started(r: RecordingEntity): Boolean {
        if (r.id in running.value) return false
        running.update { it + (r.id to r.copy(status = RecStatus.RECORDING, actualStart = now())) }
        return try { startService(r.id); true } catch (e: Exception) { // e.g. Android refusing a foreground service start
            running.update { it - r.id }
            dao.update(r.copy(status = RecStatus.FAILED, statusReason = "Failed — the recording couldn't start"))
            false
        }
    }

    /** The player's guard (decision 9): true = don't start this stream now. */
    fun blocksWatching(retry: () -> Unit): Boolean {
        if (running.value.isEmpty()) declined = false
        val rec = activeProviderId()?.let(::runningOn).orEmpty()
        if (rec.isEmpty()) return false
        val open = rec.map(::connection).distinct().size
        if (gate(activeProviderId()?.let(storedLimit), open, open) == Gate.GO) return false
        val newest = rec.maxBy { it.actualStart ?: it.scheduledStart }
        prompt.value = if (declined) Prompt.Notice("Recording ${newest.title} is using your only connection", res = R.string.vod_rec_notice_only_connection, args = listOf(newest.title))
            else Prompt.StopRecordingToWatch(newest.title) {
                val ids = rec.filter { connection(it) == connection(newest) }.map { it.id }
                ids.forEach(::stop)
                // Retry once the recording has let go of the connection (or after a while, if it hangs).
                scope.launch { withTimeoutOrNull(RELEASE_WAIT) { running.first { r -> ids.none { it in r } } }; retry() }
            }
        return true
    }

    fun keepRecording() { declined = true; prompt.value = null }

    /** Recording switched off: scheduled ones are forgotten, running ones stop and keep what they saved. */
    suspend fun turnOff() {
        dao.withStatus(RecStatus.SCHEDULED).forEach { forget(it.id) }
        running.value.keys.forEach(stopService)
    }

    private companion object {
        const val MIN = 60_000L
        const val NO_GUIDE_CAP = 4 * 60 * MIN
        const val LIMIT_WAIT = 3_000L
        const val RELEASE_WAIT = 5_000L
    }
}
