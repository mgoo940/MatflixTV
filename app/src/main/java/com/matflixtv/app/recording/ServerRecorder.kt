package com.matflixtv.app.recording

import com.matflixtv.app.R
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.source.DispatcharrAccess
import com.matflixtv.app.data.source.DispatcharrApi
import com.matflixtv.app.data.source.DispatcharrChannel
import com.matflixtv.app.data.source.DispatcharrHttp
import com.matflixtv.app.data.source.UiMessage
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** The server was asked and couldn't do it: shown as a notice, and nothing is recorded on the box instead. */
class ServerRecordError(override val resId: Int, override val args: List<Any> = emptyList()) : IOException("Dispatcharr recording failed"), UiMessage

/**
 * Recordings of a keyed Dispatcharr playlist's channels are made by the Dispatcharr server. Each one is mirrored in a
 * [RecordingEntity] with [RecordingEntity.serverId], which nothing local records, arms or counts.
 */
/** What playing [r] sends: a server recording's file needs the playlist's API key. */
fun recordingHeaders(r: RecordingEntity, key: String?): Map<String, String> =
    if (r.serverId != null && !key.isNullOrBlank()) mapOf("X-API-Key" to key) else emptyMap()

/** A Dispatcharr recording's status (custom_properties.status) here, with the reason shown; null = cancelled, treat as gone. */
fun serverStatus(s: String?, end: Long, now: Long): Pair<RecStatus, Int?>? = when (s) {
    null, "scheduled" -> (if (end > now) RecStatus.SCHEDULED else RecStatus.MISSED) to null
    "recording" -> RecStatus.RECORDING to null
    "completed" -> RecStatus.DONE to null
    "interrupted" -> RecStatus.STOPPED to R.string.dis_stopped_server
    "stopped" -> RecStatus.STOPPED to null // stopped early by the user, here or in Dispatcharr's page
    "error", "failed" -> RecStatus.FAILED to R.string.dis_failed_server
    "skipped" -> RecStatus.SKIPPED to null
    "cancelled" -> null
    else -> (if (end > now) RecStatus.SCHEDULED else RecStatus.DONE) to null
}

class ServerRecorder(private val db: AppDatabase, private val apiFor: (ProviderEntity) -> DispatcharrApi?,
                     private val text: (Int) -> String = { "" }, private val now: () -> Long = System::currentTimeMillis) {
    private val dao = db.recordingDao()
    /** A key the server refused, or a user without recording rights, by playlist: its channels record on the box. Memory only. */
    private val refused = ConcurrentHashMap<Long, DispatcharrAccess>()
    /** Channel uuid → the API's channel id, by playlist; dropped by [forgetChannels] after a playlist update. */
    private val ids = ConcurrentHashMap<Long, Map<String, DispatcharrChannel>>()

    private suspend fun keyed(providerId: Long) = db.providerDao().get(providerId)?.takeIf { it.type == ProviderType.DISPATCHARR && !it.password.isNullOrBlank() }

    suspend fun serves(ch: ChannelEntity): Boolean = keyed(ch.providerId) != null && !refused.containsKey(ch.providerId)

    /** The playlist's channels may have changed on the server: look their ids up again next time. A new key is tried again too. */
    fun forgetChannels(providerId: Long) { ids.remove(providerId); refused.remove(providerId) }

    /** Runs [f] against [p]'s server: null = the box should do it (no key, or the server refused the key). */
    private suspend fun <T> onServer(p: ProviderEntity, f: suspend (DispatcharrApi) -> T): T? {
        val api = apiFor(p) ?: return null
        return try { f(api) } catch (e: DispatcharrHttp) {
            when (e.code) {
                401 -> { refused[p.id] = DispatcharrAccess.KEY_REFUSED; null }
                403 -> { refused[p.id] = DispatcharrAccess.NO_RECORDINGS; null }
                else -> throw ServerRecordError(R.string.dis_unreachable)
            }
        } catch (e: ServerRecordError) { throw e } catch (e: IOException) { throw ServerRecordError(R.string.dis_unreachable) }
    }

    /** The API's channel for [ch] (its M3U link ends in the channel's uuid); looked up again once when it isn't known. */
    private suspend fun channel(p: ProviderEntity, api: DispatcharrApi, ch: ChannelEntity): DispatcharrChannel {
        val uuid = ch.streamUrl.trimEnd('/').substringAfterLast('/')
        ids[p.id]?.get(uuid)?.let { return it }
        return api.channelIds().also { ids[p.id] = it }[uuid] ?: throw ServerRecordError(R.string.dis_unreachable)
    }

    /** Schedules [row] on the server and keeps its mirror: null = record it on the box. */
    suspend fun record(row: RecordingEntity, ch: ChannelEntity): RecordingEntity? {
        val p = keyed(ch.providerId)?.takeIf { !refused.containsKey(it.id) } ?: return null
        return onServer(p) { api ->
            val id = api.record(channel(p, api, ch).id, row.scheduledStart, row.scheduledEnd)
            val started = row.scheduledStart <= now()
            row.copy(serverId = id, location = api.fileUrl(id), status = if (started) RecStatus.RECORDING else RecStatus.SCHEDULED,
                actualStart = if (started) row.scheduledStart else null).let { it.copy(id = dao.insert(it)) }
        }
    }

    /** Series record on [ch]: a series rule on the server (true), or false = the box keeps the rule. */
    suspend fun seriesRule(ch: ChannelEntity, title: String): Boolean {
        val p = keyed(ch.providerId)?.takeIf { !refused.containsKey(it.id) } ?: return false
        // The rule matches the server's guide id: the M3U's tvg-id may be the channel number instead.
        return onServer(p) { api -> val c = channel(p, api, ch); api.seriesRule(c.tvgId ?: ch.tvgId.orEmpty(), title, c.id); true } ?: false
    }

    suspend fun removeSeriesRule(rule: RecordRuleEntity) {
        val p = keyed(rule.providerId) ?: return
        val ch = rule.channelId?.let { db.channelDao().get(it) } ?: return
        onServer(p) { api -> api.removeSeriesRule(channel(p, api, ch).tvgId ?: ch.tvgId.orEmpty(), rule.text) }
    }

    /** Every Dispatcharr playlist's mirrors made again from its server; those of deleted playlists go. */
    suspend fun syncAll() {
        dao.dropOrphanServerRows()
        db.providerDao().all().filter { it.type == ProviderType.DISPATCHARR }.forEach { runCatching { sync(it) } }
    }

    /**
     * [p]'s mirrors made to match its server's recordings, including ones made in Dispatcharr's own page. No key: they go
     * (nothing is deleted on the server). The server out of reach: they stay as they were.
     */
    suspend fun sync(p: ProviderEntity) {
        val mine = dao.serverRows(p.id)
        val api = p.takeIf { it.type == ProviderType.DISPATCHARR && !it.password.isNullOrBlank() }?.let(apiFor)
        if (api == null) { mine.forEach { dao.delete(it.id) }; return }
        val listed = try { api.recordings() } catch (e: IOException) { return }
        val uuidOf = try { (ids[p.id] ?: api.channelIds().also { ids[p.id] = it }).entries.associate { it.value.id to it.key } } catch (e: IOException) { emptyMap() }
        val channels = db.channelDao().byProvider(p.id).associateBy { it.streamUrl.trimEnd('/').substringAfterLast('/') }
        val byId = mine.associateBy { it.serverId }
        val deletedKeys = db.deletedRecordingDao().allKeys().toHashSet()
        val t = now()
        val kept = HashSet<Int>()
        for (s in listed) {
            if (recordingServerKey(p.id, s.id) in deletedKeys) continue
            val (status, reason) = serverStatus(s.status, s.end, t) ?: continue
            kept += s.id
            val old = byId[s.id]
            val ch = uuidOf[s.channelId]?.let(channels::get)
            val row = (old ?: RecordingEntity(providerId = p.id, channelId = ch?.id, channelName = ch?.customName ?: ch?.name ?: s.channelName ?: "Dispatcharr",
                channelLogo = ch?.customLogo ?: ch?.logo, title = s.title ?: "Recording", description = s.description,
                scheduledStart = s.start, scheduledEnd = s.end, programmeStart = s.start, serverId = s.id)) // the guide's red dot (series rules record the programme's own times)
                .copy(scheduledStart = s.start, scheduledEnd = s.end, status = status, statusReason = reason?.let(text), location = api.fileUrl(s.id),
                    actualStart = if (status == RecStatus.SCHEDULED) null else old?.actualStart ?: s.start)
            if (old == null) dao.insert(row) else if (row != old) dao.update(row)
        }
        val gone = text(R.string.dis_gone)
        mine.filter { it.serverId !in kept && it.statusReason != gone }.forEach {
            dao.update(it.copy(status = RecStatus.STOPPED, statusReason = gone, location = null))
        }
    }

    /** Stop recording: the server ends it and keeps what it saved (409 = it had already ended). */
    suspend fun stop(r: RecordingEntity) {
        val sid = r.serverId ?: return
        val p = keyed(r.providerId) ?: return
        try { apiFor(p)?.stop(sid) } catch (e: DispatcharrHttp) {
            if (e.code != 409) throw ServerRecordError(if (e.code == 401) R.string.dis_key_refused else if (e.code == 403) R.string.dis_no_recordings else R.string.dis_unreachable)
        } catch (e: IOException) { throw ServerRecordError(R.string.dis_unreachable) }
        dao.update(r.copy(status = RecStatus.STOPPED, actualEnd = now()))
    }

    /** Cancel or delete: gone on the server, then here. A failed call keeps the row and says why (thrown). */
    suspend fun remove(r: RecordingEntity) {
        val sid = r.serverId ?: return
        val p = keyed(r.providerId)
        if (p != null) try { apiFor(p)?.delete(sid) } catch (e: DispatcharrHttp) {
            if (e.code != 404) throw ServerRecordError(if (e.code == 401) R.string.dis_key_refused else if (e.code == 403) R.string.dis_no_recordings else R.string.dis_unreachable)
        } catch (e: IOException) { throw ServerRecordError(R.string.dis_unreachable) }
        db.deletedRecordingDao().upsert(
            com.matflixtv.app.data.db.DeletedRecordingEntity(
                fileKey = recordingServerKey(r.providerId, sid),
                title = r.title,
                channelId = r.channelId,
                deletedAt = now(),
            ),
        )
        dao.delete(r.id)
    }
}
