package com.matflixtv.app.data.repo

import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import com.matflixtv.app.data.db.login
import com.matflixtv.app.data.security.PASS_TOKEN
import com.matflixtv.app.data.security.USER_TOKEN
import com.matflixtv.app.data.security.withoutLogin

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.NameRuleEntity
import com.matflixtv.app.data.db.NameRuleType
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.epg.BuiltinRule
import com.matflixtv.app.data.source.PlaylistSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex

/** Result of [ProviderRepository.addOrUpdate] indicating whether a new row was inserted or an existing Xtream account was reused. */
data class AddProviderResult(
    val id: Long,
    val createdNew: Boolean,
    val previous: ProviderEntity?,
)

/** Result of [ProviderRepository.setEnabled] indicating whether the state changed and whether the active playlist switched. */
data class SetEnabledResult(
    val changed: Boolean,
    val activeProviderId: Long?,
    val switchedActive: Boolean,
)

/**
 * Pure, deterministic active playlist selection:
 * - Prefers enabled IPTV playlists over enabled media servers, ordered by [playlistOrder].
 * - Preserves [storedId] whenever it is a valid enabled IPTV playlist (or enabled media server when no enabled IPTV exists).
 * - Never selects a disabled playlist while any enabled playlist exists.
 */
fun resolveActiveProviderId(
    storedId: Long?,
    providers: List<ProviderEntity>,
    playlistOrder: String = "",
): Long? {
    if (providers.isEmpty()) return null
    val ordered = providers.inPlaylistOrder(playlistOrder)
    val enabled = ordered.filter { it.enabled }
    val enabledIptv = enabled.filter { !it.type.mediaServer }
    if (enabledIptv.isNotEmpty()) {
        return storedId?.takeIf { id -> enabledIptv.any { it.id == id } } ?: enabledIptv.first().id
    }
    if (enabled.isNotEmpty()) {
        return storedId?.takeIf { id -> enabled.any { it.id == id } } ?: enabled.first().id
    }
    val allIptv = ordered.filter { !it.type.mediaServer }
    val fallbackPool = allIptv.ifEmpty { ordered }
    return storedId?.takeIf { id -> fallbackPool.any { it.id == id } } ?: fallbackPool.first().id
}

class ProviderRepository(
    private val db: AppDatabase,
    private val sync: CatalogueSync,
    private val sourceFor: (ProviderEntity) -> PlaylistSource,
    private val prefs: DataStore<Preferences>,
    private val now: () -> Long = System::currentTimeMillis,
    /** Extra work after each catalogue sync (tv-logos matching); a failure here never fails the sync. */
    private val afterSync: suspend (Long) -> Unit = {},
    /** Invoked after a catalogue sync finishes with its [SyncResult] (not called on kind clears); failures never fail the sync. */
    private val onSyncComplete: suspend (Long, SyncResult) -> Unit = { _, _ -> },
    /** Cleanup hook run after a provider is removed (e.g. wiping encrypted Stremio add-on caches). */
    private val onProviderRemoved: suspend (Long) -> Unit = {},
) {
    private val activeKey = longPreferencesKey("active_provider_id")
    private val playlistOrderKey = androidx.datastore.preferences.core.stringPreferencesKey("playlist_order")
    /** Serializes provider creation, edits, enable/disable, removal, and duplicate recovery so concurrent requests cannot race or duplicate. */
    private val providerMutationLock = Mutex()

    /** #176: the same DataStore as Settings, so its playlist order is read here directly. */
    private suspend fun playlistOrder() = prefs.data.first()[playlistOrderKey].orEmpty()

    /** Runs [block] exclusively against provider mutations (used by one-time duplicate recovery). */
    internal suspend fun <T> withProviderMutationLock(block: suspend () -> T): T =
        providerMutationLock.withLock { block() }

    /**
     * Reactive active provider ID: reacts to stored preference changes, playlist order changes, and
     * database provider changes (add/remove/enable/disable). Never selects a disabled playlist while
     * another enabled playlist exists, and prefers IPTV playlists over media servers.
     */
    val activeProviderId: Flow<Long?> = combine(
        prefs.data.map { it[activeKey] to it[playlistOrderKey].orEmpty() }.distinctUntilChanged(),
        db.providerDao().observeAll(),
    ) { (storedId, order), providers ->
        resolveActiveProviderId(storedId, providers, order)
    }.distinctUntilChanged()

    /**
     * Persists a repaired `active_provider_id` in DataStore when the stored ID is missing, deleted,
     * points to a disabled playlist while an enabled one exists, or points to a media server while
     * an enabled IPTV playlist exists. Only writes when the stored value actually differs.
     */
    suspend fun repairActiveProviderIfNeeded(): Long? = providerMutationLock.withLock {
        repairActiveProviderLocked()
    }

    private suspend fun repairActiveProviderLocked(): Long? {
        val snap = prefs.data.first()
        val storedId = snap[activeKey]
        val order = snap[playlistOrderKey].orEmpty()
        val resolved = resolveActiveProviderId(storedId, db.providerDao().all(), order)
        if (resolved != storedId) {
            prefs.edit {
                if (resolved != null) it[activeKey] = resolved else it.remove(activeKey)
            }
        }
        return resolved
    }

    /** [active], then the other playlists switched on with [k] loaded, by name: what All and Search cover. */
    suspend fun inUse(active: Long, k: Kind): List<Long> =
        listOf(active) + db.providerDao().all().inPlaylistOrder(playlistOrder()).filter { it.id != active && it.enabled && it.loads(k) }.map { it.id }

    private val resumeChecked = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /**
     * Copies what a media server says is part-watched into Continue watching, so something started in Plex or Jellyfin
     * shows here. A row of ours that's newer wins. At most every [minGapMs] per playlist; failures only log.
     */
    // shortcut: one way only, the server never hears about what's watched here; report progress back if people ask.
    suspend fun importResume(providerId: Long, minGapMs: Long = 5 * 60_000L) {
        val now = now()
        if (now - (resumeChecked[providerId] ?: 0) < minGapMs) return
        resumeChecked[providerId] = now
        val p = db.providerDao().get(providerId) ?: return
        val points = try { sourceFor(p).resumePoints() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w("ProviderRepository", "resume points failed: $e"); return
        }
        if (points.isEmpty()) return
        fun ids(rows: List<com.matflixtv.app.data.db.RemoteRow>) = rows.associate { it.remoteId to it.id }
        val movies = ids(db.movieDao().idsFor(providerId, points.filter { it.kind == Kind.MOVIE }.map { it.remoteId }.distinct()))
        val series = ids(db.seriesDao().idsFor(providerId, points.filter { it.kind == Kind.SERIES }.map { it.remoteId }.distinct()))
        val mine = db.progressDao().all(providerId).associateBy { Triple(it.kind, it.itemId, it.episode) }
        points.forEach { r ->
            val id = (if (r.kind == Kind.MOVIE) movies else series)[r.remoteId] ?: return@forEach
            if ((mine[Triple(r.kind, id, r.episode)]?.updatedAt ?: Long.MIN_VALUE) >= r.at) return@forEach
            db.progressDao().upsert(com.matflixtv.app.data.db.ProgressEntity(providerId, r.kind, id, r.positionMs, r.durationMs, r.at, false, r.episode))
        }
    }

    /** Tells a media server where [row]'s title was left (Continue watching both ways); playlists and failures only log. */
    suspend fun reportProgress(row: com.matflixtv.app.data.db.ProgressEntity) {
        val p = db.providerDao().get(row.providerId)?.takeIf { it.type.mediaServer } ?: return
        val (remoteId, title, poster) = if (row.kind == Kind.MOVIE) db.movieDao().byIds(listOf(row.itemId)).firstOrNull()?.let { Triple(it.remoteId, it.name, it.poster) } ?: return
            else db.seriesDao().byIds(listOf(row.itemId)).firstOrNull()?.let { Triple(it.remoteId, it.name, it.poster) } ?: return
        try {
            sourceFor(p).reportProgress(com.matflixtv.app.data.source.ProgressReport(row.kind, remoteId, row.episode, row.positionMs, row.durationMs, row.completed, title, poster))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("ProviderRepository", "progress report failed: $e") }
    }

    suspend fun setActive(id: Long) = providerMutationLock.withLock {
        val p = db.providerDao().get(id) ?: return@withLock
        if (!p.enabled) return@withLock
        val current = prefs.data.first()[activeKey]
        if (current != id) {
            prefs.edit { it[activeKey] = id }
        }
    }

    /**
     * Atomically enables or disables [id] while keeping the active playlist valid.
     *
     * - Refuses to disable the last enabled IPTV playlist so the user is never left with no usable Live TV playlist.
     * - Disabling a non-active playlist leaves the active playlist untouched.
     * - Disabling the active playlist switches cleanly to another enabled IPTV playlist (falling back to an enabled
     *   media server only if no other enabled IPTV playlist exists).
     */
    suspend fun setEnabled(id: Long, enabled: Boolean): SetEnabledResult = providerMutationLock.withLock {
        val allBefore = db.providerDao().all()
        val target = allBefore.firstOrNull { it.id == id }
            ?: return@withLock SetEnabledResult(changed = false, activeProviderId = repairActiveProviderLocked(), switchedActive = false)
        val snap = prefs.data.first()
        val order = snap[playlistOrderKey].orEmpty()
        val storedBefore = snap[activeKey]
        val activeBefore = resolveActiveProviderId(storedBefore, allBefore, order)
        if (target.enabled == enabled) {
            if (activeBefore != storedBefore) {
                prefs.edit { if (activeBefore != null) it[activeKey] = activeBefore else it.remove(activeKey) }
            }
            return@withLock SetEnabledResult(changed = false, activeProviderId = activeBefore, switchedActive = false)
        }
        if (!enabled && !target.type.mediaServer) {
            val otherEnabledIptv = allBefore.any { it.id != id && !it.type.mediaServer && it.enabled }
            if (!otherEnabledIptv) {
                return@withLock SetEnabledResult(changed = false, activeProviderId = activeBefore, switchedActive = false)
            }
        }
        db.providerDao().setEnabled(id, enabled)
        val allAfter = allBefore.map { if (it.id == id) it.copy(enabled = enabled) else it }
        val activeAfter = resolveActiveProviderId(activeBefore, allAfter, order)
        if (activeAfter != storedBefore) {
            prefs.edit { if (activeAfter != null) it[activeKey] = activeAfter else it.remove(activeKey) }
        }
        SetEnabledResult(
            changed = true,
            activeProviderId = activeAfter,
            switchedActive = activeAfter != activeBefore,
        )
    }

    /**
     * Deletes the provider and the rows that have no FK to it (programmes, favourites, progress);
     * the cascade takes the rest. If it was active, the first remaining enabled playlist becomes active.
     */
    /** Playlists being deleted (Settings shows a spinner; a second press does nothing). */
    val removing = kotlinx.coroutines.flow.MutableStateFlow<Set<Long>>(emptySet())

    suspend fun remove(id: Long) = withContext(Dispatchers.Default) {
        if (id in removing.value) return@withContext
        removing.value = removing.value + id
        // #196: a running sync could hold the lock for 10 min, be stopped by Android and start again: cancel it instead of waiting.
        syncJobs[id]?.cancel()
        try { lockFor(id).withLock { providerMutationLock.withLock { removeNow(id) } } } finally { removing.value = removing.value - id } // after a running sync, not into it
    }

    private suspend fun removeNow(id: Long) {
        db.withTransaction {
            db.epgDao().sources(id).forEach { db.programmeDao().deleteForSource(it.id) }
            db.favouriteDao().deleteForProvider(id)
            db.progressDao().deleteForProvider(id)
            // Items before categories: the provider's cascade deleted categories first, which set every movie's and
            // channel's category to null (a write per row) just before deleting those rows anyway. Twice the work.
            db.movieDao().deleteCategoryMembershipsForProvider(id)
            db.seriesDao().deleteCategoryMembershipsForProvider(id)
            db.channelDao().deleteForProvider(id)
            db.movieDao().deleteForProvider(id)
            db.seriesDao().deleteForProvider(id)
            db.providerDao().get(id)?.let { db.providerDao().delete(it) }
        }
        repairActiveProviderLocked()
        runCatching { onProviderRemoved(id) }.onFailure { if (it is CancellationException) throw it }
    }

    /** Returns another existing provider matching [candidate]'s Xtream account identity, or `null` if unique/non-Xtream. */
    suspend fun findXtreamDuplicate(candidate: ProviderEntity, excludingId: Long? = null): ProviderEntity? {
        val key = candidate.xtreamAccountKey() ?: return null
        return db.providerDao().all().firstOrNull { it.id != excludingId && it.xtreamAccountKey() == key }
    }

    /**
     * Saves edited URL/login/user agent; the catalogue is kept until the next sync. EPG sources the provider
     * itself supplied (Xtream's xmltv.php carries the login) move to the new URLs, keeping id, name and offset.
     */
    suspend fun update(p: ProviderEntity) = providerMutationLock.withLock {
        updateLocked(p)
    }

    private suspend fun updateLocked(p: ProviderEntity) = db.withTransaction {
        val old = db.providerDao().get(p.id) ?: return@withTransaction
        db.providerDao().update(p)
        if (p.epgOverrideUrls.isNotEmpty()) return@withTransaction
        val moved = sourceFor(old).epgUrls().zip(sourceFor(p).epgUrls()).toMap()
        db.epgDao().sources(p.id).forEach { s -> moved[s.url]?.takeIf { it != s.url }?.let { db.epgDao().setUrl(s.id, it) } }
    }

    /**
     * Once, for playlists saved before encryption: their login comes out of saved stream and guide links (placeholders,
     * filled in at play/download time) and the URL, username and password are re-saved encrypted.
     */
    suspend fun sealOldRows() = db.withTransaction {
        val dao = db.providerDao()
        dao.unsealed().forEach { p ->
            p.login()?.let { login ->
                val from = "/" + segment(login.username) + "/" + segment(login.password) + "/"
                val to = "/$USER_TOKEN/$PASS_TOKEN/"
                dao.replaceInChannelUrls(p.id, from, to); dao.replaceInMovieUrls(p.id, from, to); dao.replaceInEpisodeUrls(p.id, from, to)
                db.epgDao().sources(p.id).forEach { s -> withoutLogin(s.url, login).takeIf { it != s.url }?.let { db.epgDao().setUrl(s.id, it) } }
            }
            dao.update(p)
        }
    }

    /** [s] percent-encoded as a URL path segment, the way the saved links were built. */
    private fun segment(s: String) = "http://x/".toHttpUrl().newBuilder().addPathSegment(s).build().encodedPath.removePrefix("/")

    suspend fun addEpgSource(providerId: Long, url: String, name: String?) {
        val existing = db.epgDao().sources(providerId)
        val norm = normalizeEpgUrl(url)
        if (norm != null && existing.any { normalizeEpgUrl(it.url) == norm }) return
        val priority = (existing.maxOfOrNull { it.priority } ?: -1) + 1
        db.epgDao().insertSource(EpgSourceEntity(providerId = providerId, url = url, priority = priority, name = name))
    }

    /** XMLTV channels go by cascade; programmes and links have no FK to the source. */
    suspend fun removeEpgSource(id: Long) = db.withTransaction {
        db.programmeDao().deleteForSource(id)
        db.epgDao().deleteLinksForSource(id)
        db.epgDao().deleteSource(id)
    }

    /** The guide URLs the playlist itself supplies (Xtream's carry the login). */
    fun ownEpgUrls(p: ProviderEntity): List<String> = sourceFor(p).epgUrls()

    /** Guide URLs that count as the playlist's (Settings › TV guide priority "Playlist"): its own and any typed with it. */
    suspend fun playlistGuideUrls(providerId: Long): Set<String>? =
        db.providerDao().get(providerId)?.let { p -> (p.epgOverrideUrls + ownEpgUrls(p)).toSet() }

    fun observeAll(): Flow<List<ProviderEntity>> = db.providerDao().observeAll()

    /**
     * Inserts a new provider or, when an Xtream account with the same normalised server address and
     * username already exists, updates and reuses that existing provider record in-place without
     * creating a duplicate. Serialised via [providerMutationLock] so concurrent callers cannot race.
     */
    suspend fun addOrUpdate(p: ProviderEntity): AddProviderResult = providerMutationLock.withLock {
        val key = p.xtreamAccountKey()
        if (key != null) {
            val existing = db.providerDao().all().firstOrNull { it.xtreamAccountKey() == key }
            if (existing != null) {
                Log.i("ProviderRepository", "Reusing existing Xtream provider id=${existing.id} (${key.safeLogLabel()}) instead of creating duplicate")
                val merged = existing.copy(
                    name = p.name.ifBlank { existing.name },
                    url = p.url,
                    username = p.username ?: existing.username,
                    password = p.password ?: existing.password,
                    userAgent = p.userAgent ?: existing.userAgent,
                    streamFormat = p.streamFormat,
                    epgOverrideUrls = p.epgOverrideUrls.ifEmpty { existing.epgOverrideUrls },
                    contentOff = p.contentOff.ifEmpty { existing.contentOff },
                    enabled = true,
                )
                updateLocked(merged)
                repairActiveProviderLocked()
                return@withLock AddProviderResult(id = existing.id, createdNew = false, previous = existing)
            }
        }
        val epgUrls = p.epgOverrideUrls.ifEmpty { sourceFor(p).epgUrls() }
        val id = db.withTransaction {
            val id = db.providerDao().insert(p.copy(id = 0))
            epgUrls.distinctBy { normalizeEpgUrl(it) ?: it }.forEachIndexed { i, url ->
                db.epgDao().insertSource(EpgSourceEntity(providerId = id, url = url, priority = i, offsetMinutes = 0))
            }
            db.ruleDao().insertNameRules(BuiltinRule.entries.mapIndexed { i, r ->
                NameRuleEntity(providerId = id, order = i, enabled = true, type = NameRuleType.BUILTIN, pattern = r.name)
            })
            id
        }
        repairActiveProviderLocked()
        AddProviderResult(id = id, createdNew = true, previous = null)
    }

    /** Inserts the provider (or updates matching existing Xtream account) with its EPG sources and default name rules; becomes active if none is. */
    suspend fun add(p: ProviderEntity): Long = addOrUpdate(p).id

    suspend fun syncIfStale(providerId: Long, maxAge: Duration = 24.hours): SyncResult? = withContext(Dispatchers.Default) {
        if (inFlight.containsKey(providerId)) {
            Log.i("ProviderRepository", "Suppressing duplicate stale sync for provider=$providerId (sync already in flight)")
            return@withContext null
        }
        val p = db.providerDao().get(providerId) ?: return@withContext null
        if (!isStale(p.lastSync, maxAge)) return@withContext null
        runSync(providerId, maxAge = maxAge)
    }

    private fun isStale(lastSync: Long?, maxAge: Duration): Boolean =
        lastSync == null || now() - lastSync >= maxAge.inWholeMilliseconds

    /** Switches loading [kind] off for [providerId] and removes what it had, at once (a full sync would fetch the rest first). */
    suspend fun stopLoading(providerId: Long, kind: com.matflixtv.app.data.model.Kind, contentOff: String) = withContext(Dispatchers.Default) {
        db.providerDao().setContentOff(providerId, contentOff)
        // A running sync re-reads the switches and removes this kind itself; clearing alongside it raced its reads (crash).
        val lock = lockFor(providerId)
        if (!lock.tryLock()) return@withContext
        try { sync.clear(providerId, kind) } finally { lock.unlock() }
        runAfterSync(providerId)
    }

    /** One catalogue job (sync or removal) per playlist at a time: two at once read rows the other is deleting. */
    private val locks = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.sync.Mutex>()
    private fun lockFor(providerId: Long) = locks.getOrPut(providerId) { kotlinx.coroutines.sync.Mutex() }
    /** The running sync per playlist, so deleting it can cancel it (#196). */
    private val syncJobs = java.util.concurrent.ConcurrentHashMap<Long, kotlinx.coroutines.Job>()

    private class InFlightSync(
        val deferred: kotlinx.coroutines.CompletableDeferred<SyncResult?> = kotlinx.coroutines.CompletableDeferred(),
        val stageListeners: java.util.concurrent.CopyOnWriteArrayList<(SyncStage) -> Unit> = java.util.concurrent.CopyOnWriteArrayList(),
        val progressListeners: java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit> = java.util.concurrent.CopyOnWriteArrayList(),
    )
    private val inFlight = java.util.concurrent.ConcurrentHashMap<Long, InFlightSync>()

    /** True while a catalogue sync is actively running or queued for [providerId]. */
    fun isSyncing(providerId: Long): Boolean = inFlight.containsKey(providerId) || syncing.value.containsKey(providerId)

    /** Per playlist, the kind a running sync is on (kinds sync in [Kind] order); absent when none runs. */
    val syncing = kotlinx.coroutines.flow.MutableStateFlow<Map<Long, com.matflixtv.app.data.model.Kind>>(emptyMap())

    // Off the caller's thread: Settings calls from Main, and mapping/diffing 185k movies there froze the app (ANR).
    suspend fun syncNow(providerId: Long, onStage: (SyncStage) -> Unit = {}, onProgress: (String) -> Unit = {}): SyncResult = withContext(Dispatchers.Default) {
        while (true) {
            runSync(providerId, maxAge = null, onStage = onStage, onProgress = onProgress)?.let { return@withContext it }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    private suspend fun runSync(
        providerId: Long,
        maxAge: Duration?,
        onStage: (SyncStage) -> Unit = {},
        onProgress: (String) -> Unit = {},
    ): SyncResult? {
        val candidate = InFlightSync().apply {
            stageListeners.add(onStage)
            progressListeners.add(onProgress)
        }
        val existing = inFlight.putIfAbsent(providerId, candidate)
        if (existing != null) {
            if (maxAge != null) {
                Log.i("ProviderRepository", "Suppressing overlapping stale sync for provider=$providerId")
                return null
            }
            Log.i("ProviderRepository", "Coalescing concurrent sync request for provider=$providerId")
            existing.stageListeners.add(onStage)
            existing.progressListeners.add(onProgress)
            return try {
                existing.deferred.await()
            } finally {
                existing.stageListeners.remove(onStage)
                existing.progressListeners.remove(onProgress)
            }
        }
        val broadcastStage: (SyncStage) -> Unit = { stage -> candidate.stageListeners.forEach { it(stage) } }
        val broadcastProgress: (String) -> Unit = { msg -> candidate.progressListeners.forEach { it(msg) } }
        return try {
            val result = lockFor(providerId).withLock {
                val p = db.providerDao().get(providerId)
                    ?: if (maxAge != null) return@withLock null else throw NoSuchElementException("No provider $providerId")
                if (maxAge != null && !isStale(p.lastSync, maxAge)) {
                    Log.i("ProviderRepository", "Skipping stale sync for provider=$providerId (already fresh under lock)")
                    return@withLock null
                }
                try {
                    kotlinx.coroutines.coroutineScope {
                        // Each kind reads the switch as saved now: it may change while the sync runs.
                        // A day's overlap: the TV's and the server's clocks may differ.
                        val job = async {
                            sync.sync(
                                providerId = providerId,
                                source = sourceFor(p),
                                loads = { k -> db.providerDao().get(providerId)?.loads(k) ?: false },
                                onProgress = broadcastProgress,
                                onKind = { k -> syncing.value = syncing.value + (providerId to k) },
                                since = p.lastSync?.minus(24 * 3600_000L),
                                onStage = broadcastStage,
                            )
                        }
                        syncJobs[providerId] = job
                        job.await().also {
                            db.providerDao().setLastSync(providerId, now())
                        }
                    }
                } finally {
                    syncJobs.remove(providerId)
                    syncing.value = syncing.value - providerId
                }
            }
            if (result != null) {
                importResume(providerId, minGapMs = 0)
                runOnSyncComplete(providerId, result)
                runAfterSync(providerId)
            }
            inFlight.remove(providerId, candidate)
            candidate.deferred.complete(result)
            result
        } catch (t: Throwable) {
            inFlight.remove(providerId, candidate)
            candidate.deferred.completeExceptionally(t)
            throw t
        }
    }

    private suspend fun runOnSyncComplete(providerId: Long, result: SyncResult) {
        try {
            onSyncComplete(providerId, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ProviderRepository", "sync completion hook failed: $e")
        }
    }

    private suspend fun runAfterSync(providerId: Long) {
        try {
            afterSync(providerId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ProviderRepository", "after-sync work failed: $e")
        }
    }
}
