package com.matflixtv.app.ui.settings

import com.matflixtv.app.data.repo.inPlaylistOrder
import com.matflixtv.app.R
import android.util.Log
import androidx.room.withTransaction
import android.app.Application
import android.net.Uri
import com.matflixtv.app.data.files.SharedFile
import com.matflixtv.app.data.files.listSharedFiles
import com.matflixtv.app.data.logos.PackException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.backup.BPlaylist
import com.matflixtv.app.data.backup.Backup
import com.matflixtv.app.data.backup.BackupException
import com.matflixtv.app.data.backup.decodeBackup
import com.matflixtv.app.data.backup.encodeBackup
import com.matflixtv.app.data.backup.listBackups
import com.matflixtv.app.data.backup.needsLogin
import com.matflixtv.app.data.backup.readBackup
import com.matflixtv.app.data.backup.writeBackup
import com.matflixtv.app.data.catalogue.countryLabel
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.catalogue.languageOf
import com.matflixtv.app.data.catalogue.parseStripList
import com.matflixtv.app.data.catalogue.cleaned
import com.matflixtv.app.data.catalogue.tvLanguage
import com.matflixtv.app.data.db.CategoryCount
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.CustomGroupEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.epg.clearGuide
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.CategoryRepository
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.LogoKind
import com.matflixtv.app.data.settings.GuideKind
import com.matflixtv.app.work.EpgRefreshWorker

data class CategoryRow(val category: CategoryEntity, val count: Int)
data class CountryRow(val country: String?, val label: String, val shown: Boolean)
data class LanguageRow(val language: String, val countries: List<CountryRow>)

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    /** Trending / Automatic library switched on: start filling the TMDB cache now (nothing without a key). */
    fun startAutoLibrary(s: com.matflixtv.app.data.settings.AppSettings) = c.autoLibrary.start(c.background, s.tmdbKey, s.vodAutoLibrary, s.vodTrending)
    val plex = PlexAddFlow(c, viewModelScope)
    val jellyfin = JellyfinAddFlow(c, viewModelScope)
    val emby = JellyfinAddFlow(c, viewModelScope, emby = true)
    val smb = SmbAddFlow(c, viewModelScope)
    val stremio = StremioAddFlow(c, viewModelScope)
    val deletingPlaylists = c.providerRepository.removing
    /** The guide addresses that came with [p] (its own, or typed when it was added): EPG sources' "From your provider". */
    fun ownGuideUrls(p: com.matflixtv.app.data.db.ProviderEntity): Set<String> = p.epgOverrideUrls.toSet() + runCatching { c.providerRepository.ownEpgUrls(p) }.getOrDefault(emptyList())
    val sync get() = c.sync
    private val categoryRepo = CategoryRepository(c.db)

    val settings: StateFlow<AppSettings> = c.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val corruptRecoveryJournal: StateFlow<Boolean> get() = c.duplicatePlaylistRecovery.corruptJournalDetected
    val betterPostersState: StateFlow<com.matflixtv.app.data.addons.BetterPostersState> get() = c.betterPosters.state
    fun refreshBetterPosters(force: Boolean = false) { viewModelScope.launch { c.betterPosters.refresh(force = force) } }

    fun update(change: (AppSettings) -> AppSettings) { viewModelScope.launch { c.settings.update(change) } }

    // --- Recording (Settings › Playback › Recording) ---
    fun recordingOff() { viewModelScope.launch { c.settings.update { it.copy(recordingOn = false) }; c.recordings.turnOff() } }
    suspend fun recordingFreeBytes(s: AppSettings): Long? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { c.recordingStore(s)?.freeBytes() }
    /** Browse (Recording › Network share): the server's folder shares, or a share's folders in [folder]. */
    suspend fun smbShares(s: AppSettings): List<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.matflixtv.app.recording.listShares(c.smbSettings(s)) }
    suspend fun smbFolders(s: AppSettings, share: String, folder: String): List<String> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.matflixtv.app.recording.listFolders(c.smbSettings(s), share, folder) }
    suspend fun testShare(s: AppSettings): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.matflixtv.app.recording.testShare(c.smbSettings(s)) }
    private fun str(@androidx.annotation.StringRes id: Int, vararg a: Any): String = getApplication<Application>().getString(id, *a)
    fun notice(text: String) { c.recordings.prompt.value = com.matflixtv.app.recording.Prompt.Notice(text) }

    val guideUpdating: StateFlow<Boolean> = EpgRefreshWorker.updating(app).stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** #162: the running guide update's stage, for "Update now" and the guide's status line. */

    val guideProgress: StateFlow<com.matflixtv.app.work.GuideProgress?> = com.matflixtv.app.work.EpgRefreshWorker.progress(app).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val guideWaiting: StateFlow<Long?> = EpgRefreshWorker.waiting(app).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    /** A second press while one runs used to REPLACE (cancel and restart) it. */
    fun refreshGuide() { if (!guideUpdating.value) EpgRefreshWorker.runNow(getApplication()) }
    /** Re-links only; nothing is downloaded. */
    fun setBorrowSiblingGuide(on: Boolean) = launchFor { p ->
        c.settings.update { it.copy(borrowSiblingGuide = on) }
        val m = c.epgMatcher.rematch(p, borrow = on)
        android.util.Log.i("MatflixEpg", "Provider $p: ${m.matched} matched (${m.borrowed} borrowed), ${m.unmatched} unmatched")
    }
    /** A short message at the foot of Settings, e.g. after Reset appearance. */
    val notice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val parental get() = c.parental

    /** EPG sources › an open-source file On/Off; the refresh re-matches without (or with) it. */
    fun setGuideOn(url: String, on: Boolean) {
        viewModelScope.launch { c.settings.update { it.copy(guidesOff = if (on) it.guidesOff - url else it.guidesOff + url) }; EpgRefreshWorker.runNow(getApplication()) }
    }
    fun setGuideOrder(order: List<GuideKind>) {
        viewModelScope.launch { c.settings.update { it.copy(guideOrder = order) }; EpgRefreshWorker.runNow(getApplication()) }
    }

    // --- Playlists and TV guide ---

    val providers: StateFlow<List<ProviderEntity>> = kotlinx.coroutines.flow.combine(c.db.providerDao().observeAll(), c.settings.settings.map { it.playlistOrder }) { l, o -> l.inPlaylistOrder(o) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun sources(providerId: Long): Flow<List<EpgSourceEntity>> = c.db.epgDao().observeSources(providerId)

    /** The active playlist's EPG sources (TV guide page). */
    val activeSources: StateFlow<List<EpgSourceEntity>> by lazy { perProvider(emptyList()) { sources(it) } } // providerId is declared below

    fun renameSource(id: Long, name: String) { viewModelScope.launch { c.db.epgDao().renameSource(id, name.trim().ifEmpty { null }) } }
    fun setOffset(id: Long, minutes: Int) { viewModelScope.launch { c.db.epgDao().setOffset(id, minutes) } }
    fun setCatchUpOffset(providerId: Long, minutes: Int) { viewModelScope.launch { c.db.providerDao().setCatchUpOffset(providerId, minutes) } }
    fun setOffsetAll(providerId: Long, minutes: Int) { viewModelScope.launch { c.db.epgDao().setOffsetAll(providerId, minutes) } }
    fun addSource(providerId: Long, url: String) {
        viewModelScope.launch { c.providerRepository.addEpgSource(providerId, url.trim(), null); EpgRefreshWorker.runNow(getApplication()) }
    }
    fun removeSource(providerId: Long, id: Long) {
        viewModelScope.launch { c.providerRepository.removeEpgSource(id); c.epgMatcher.rematch(providerId) }
    }

    fun clearGuideData() { viewModelScope.launch { clearGuide(c.db); c.epgMatcher.invalidateAll() } }

    /** #126: Recently watched channels and Continue watching (resume points, watched ticks), every playlist. */
    fun clearWatchHistory() {
        viewModelScope.launch {
            c.db.recentDao().deleteAll()
            c.db.progressDao().deleteAll()
            c.db.catchUpProgressDao().deleteAll()
            c.continueWatchingDismissals.clearAll()
        }
    }

    /** The playlist page Edit was opened from; Settings reopens it when it comes back. */
    var playlistToReopen: Long? = null
    /** Set when the user clicks Reconnect account on an expired Stremio session dialog. */
    var stremioReconnectProviderId: Long? = null

    /** Progress, then the result line, of "Update playlist now", per playlist. */
    val playlistUpdate = MutableStateFlow<Map<Long, String>>(emptyMap())
    private val updating = mutableSetOf<Long>()
    /** Asked for again while updating (e.g. Movies then Series switched on): the running update read the old switches. */
    private val again = mutableSetOf<Long>()

    /** Turns loading [kind] from [p] on (then updates the playlist so it's fetched now) or off (removed at once). */
    fun setLoads(p: com.matflixtv.app.data.db.ProviderEntity, kind: Kind, on: Boolean) {
        viewModelScope.launch {
            // The row passed in can be stale after a quick second toggle: start from what's saved.
            val saved = c.db.providerDao().get(p.id)?.contentOff ?: p.contentOff
            val off = saved.split(',').filter { it.isNotEmpty() && it != kind.name } + listOfNotNull(kind.name.takeIf { !on })
            if (on) { c.db.providerDao().setContentOff(p.id, off.joinToString(",")); updatePlaylist(p.id, forceAfterCurrent = true) }
            else try { c.providerRepository.stopLoading(p.id, kind, off.joinToString(",")) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w("SettingsViewModel", "Removing $kind failed", e) // the next update removes it; never crash the app
            }
        }
    }

    /** #74: what the provider says about [p]'s login; null when it doesn't answer. */
    suspend fun account(p: com.matflixtv.app.data.db.ProviderEntity): com.matflixtv.app.data.source.XUserInfo? =
        (c.sourceFor(p) as? com.matflixtv.app.data.source.XtreamSource)?.account()

    // --- Settings › Subscription (Xtream Codes accounts) ---

    val subscriptionAccounts: StateFlow<Map<Long, com.matflixtv.app.data.subscription.CachedSubscription>> =
        c.subscriptions.accounts.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val subscriptionChecking: StateFlow<Set<Long>> get() = c.subscriptions.checkingIds

    val subscriptionErrors: StateFlow<Map<Long, String>> get() = c.subscriptions.recheckErrors

    val settingsRenewalPrompt = MutableStateFlow<com.matflixtv.app.data.subscription.PendingRenewalNotification?>(null)

    init {
        viewModelScope.launch {
            combine(c.subscriptions.pendingRenewals, c.subscriptions.accounts) { pending, accounts ->
                val shown = settingsRenewalPrompt.value ?: return@combine
                val latest = pending[shown.providerId]
                val cached = accounts[shown.providerId]
                val valid = latest != null && c.subscriptions.isPendingRenewalValid(latest, cached, System.currentTimeMillis())
                settingsRenewalPrompt.value = if (valid) latest else null
            }.collect { }
        }
    }

    fun recheckSubscription(providerId: Long) {
        viewModelScope.launch {
            val provider = c.db.providerDao().get(providerId) ?: return@launch
            when (val res = c.subscriptions.recheck(provider)) {
                is com.matflixtv.app.data.subscription.RecheckResult.Success -> {
                    if (res.renewal != null) {
                        settingsRenewalPrompt.value = res.renewal
                    }
                }
                is com.matflixtv.app.data.subscription.RecheckResult.Failure -> Unit
            }
        }
    }

    fun dismissSettingsRenewal(notification: com.matflixtv.app.data.subscription.PendingRenewalNotification) {
        if (settingsRenewalPrompt.value == notification) settingsRenewalPrompt.value = null
        viewModelScope.launch {
            c.subscriptions.acknowledgePrompt(com.matflixtv.app.data.subscription.SubscriptionPrompt.Renewed(notification))
        }
    }

    // --- Settings › Media Servers › Stremio (connection info & manual diagnostics) ---

    val stremioMeta: StateFlow<Map<Long, com.matflixtv.app.data.source.StremioAccountMeta>>
        get() = c.stremioSession.metaByProvider
    val stremioReconnecting: StateFlow<Set<Long>>
        get() = c.stremioSession.reconnectingProviders
    val stremioTesting = MutableStateFlow<Set<Long>>(emptySet())
    val stremioTestMessage = MutableStateFlow<Map<Long, String>>(emptyMap())
    val stremioAddonTesting = MutableStateFlow<Set<String>>(emptySet())

    fun ensureStremioSessionLoaded() {
        viewModelScope.launch { c.stremioSession.ensureLoaded() }
    }

    fun setStremioAutoReconnect(providerId: Long, enabled: Boolean) {
        viewModelScope.launch { c.stremioSession.setAutoReconnectEnabled(providerId, enabled) }
    }

    fun stremioConnectionStatus(
        provider: ProviderEntity,
        fallbackEnabled: Boolean,
    ): com.matflixtv.app.data.source.StremioConnectionStatus =
        c.stremioSession.connectionStatus(provider, fallbackEnabled)

    fun testStremioConnection(providerId: Long) {
        if (providerId in stremioTesting.value) return
        viewModelScope.launch {
            stremioTesting.value = stremioTesting.value + providerId
            stremioTestMessage.value = stremioTestMessage.value - providerId
            try {
                c.stremioSession.ensureLoaded()
                val provider = c.db.providerDao().get(providerId) ?: return@launch
                val authKey = provider.password.orEmpty()
                val directUrls = com.matflixtv.app.data.source.addonUrls(authKey)
                if (directUrls != null) {
                    val session = c.stremioSession.captureSession(providerId, authKey)
                    val loaded = directUrls.mapNotNull { url ->
                        runCatching { c.stremioAuth.addon(url) }.getOrNull()
                    }
                    if (c.stremioSession.isStaleSession(providerId, authKey, session.generation)) {
                        return@launch
                    }
                    if (loaded.isNotEmpty()) {
                        val accepted = c.stremioSession.recordDirectAddons(
                            providerId = providerId,
                            addons = loaded,
                            expectedGeneration = session.generation,
                        )
                        if (accepted) {
                            stremioTestMessage.value = stremioTestMessage.value + (providerId to str(R.string.stremio_test_connected))
                        }
                    } else {
                        c.stremioSession.recordTransientError(
                            providerId = providerId,
                            operation = "test_connection",
                            isAddon = true,
                            expectedGeneration = session.generation,
                        )
                        if (!c.stremioSession.isStaleSession(providerId, authKey, session.generation)) {
                            stremioTestMessage.value = stremioTestMessage.value + (providerId to str(R.string.stremio_test_unavailable))
                        }
                    }
                    return@launch
                }
                val fallbackOn = settings.value.allowStremioAddonFallback
                val session = c.stremioSession.captureSession(providerId, authKey)
                try {
                    val identity = c.stremioAuth.userIdentity(authKey)
                    val addons = c.stremioAuth.addons(authKey)
                    val accepted = c.stremioSession.recordAuthSuccess(
                        providerId = providerId,
                        authKey = authKey,
                        addons = addons,
                        email = identity,
                        expectedGeneration = session.generation,
                    )
                    if (accepted) {
                        stremioTestMessage.value = stremioTestMessage.value + (providerId to str(R.string.stremio_test_connected))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val outcome = c.stremioSession.confirmAndReportError(
                        providerId = providerId,
                        providerName = provider.name,
                        authKey = authKey,
                        error = e,
                        userInitiated = false,
                        operation = "test_connection",
                        fallbackAllowed = fallbackOn,
                        expectedGeneration = session.generation,
                        confirmAuth = { key -> c.stremioAuth.userIdentity(key) },
                    )
                    if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                        stremioTestMessage.value = stremioTestMessage.value + (providerId to str(R.string.stremio_test_connected))
                        return@launch
                    }
                    if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN ||
                        c.stremioSession.isStaleSession(providerId, authKey, session.generation)
                    ) {
                        return@launch
                    }
                    val msg = when (outcome) {
                        com.matflixtv.app.data.source.StremioAuthConfirmOutcome.RECOVERED_VALID ->
                            str(R.string.stremio_test_connected)
                        com.matflixtv.app.data.source.StremioAuthConfirmOutcome.CONFIRMED_EXPIRED -> {
                            val hasCached = c.stremioSession.getCachedAddonUrls(providerId).isNotEmpty()
                            if (fallbackOn && hasCached) {
                                c.stremioSession.setFallbackActive(providerId, true, expectedGeneration = session.generation)
                                str(R.string.stremio_test_expired_fallback)
                            } else {
                                str(R.string.stremio_test_expired)
                            }
                        }
                        else -> str(R.string.stremio_test_unavailable)
                    }
                    if (!c.stremioSession.isStaleSession(providerId, authKey, session.generation)) {
                        stremioTestMessage.value = stremioTestMessage.value + (providerId to msg)
                    }
                }
            } finally {
                stremioTesting.value = stremioTesting.value - providerId
            }
        }
    }

    fun testStremioAddon(providerId: Long, urlDigest: String) {
        val key = "$providerId:$urlDigest"
        if (key in stremioAddonTesting.value) return
        viewModelScope.launch {
            stremioAddonTesting.value = stremioAddonTesting.value + key
            try {
                c.stremioSession.ensureLoaded()
                val provider = c.db.providerDao().get(providerId) ?: return@launch
                val session = c.stremioSession.captureSession(providerId, provider.password.orEmpty())
                val url = c.stremioSession.resolveAddonUrlByDigest(providerId, urlDigest, provider.password)
                val health = if (url.isNullOrBlank()) {
                    com.matflixtv.app.data.source.StremioAddonHealth.UNAVAILABLE
                } else {
                    c.stremioAuth.testAddon(url)
                }
                c.stremioSession.recordAddonTestResult(providerId, urlDigest, health, expectedGeneration = session.generation)
            } finally {
                stremioAddonTesting.value = stremioAddonTesting.value - key
            }
        }
    }

    /** A media server's name, address or (SMB) login edited in place; a new address or login loads it again. */
    fun editServer(id: Long, resync: Boolean, change: (com.matflixtv.app.data.db.ProviderEntity) -> com.matflixtv.app.data.db.ProviderEntity) {
        viewModelScope.launch {
            val p = c.db.providerDao().get(id) ?: return@launch
            val updated = change(p)
            c.providerRepository.update(updated)
            if (updated.type == com.matflixtv.app.data.db.ProviderType.STREMIO && updated.password != p.password) {
                c.stremioSession.onReconnected(id, newAuthKey = updated.password)
            }
            if (resync) updatePlaylist(id, forceAfterCurrent = true)
        }
    }

    /** #176: [id] one place up ([by] -1) or down among the playlists (media servers are listed apart, so left out). */
    fun movePlaylist(id: Long, by: Int) {
        val ids = providers.value.filter { !it.type.mediaServer }.map { it.id }.toMutableList()
        val i = ids.indexOf(id); val j = i + by
        if (i < 0 || j !in ids.indices) return
        java.util.Collections.swap(ids, i, j)
        update { it.copy(playlistOrder = ids.joinToString(",")) }
    }
    fun setEnabled(id: Long, on: Boolean, onActiveSwitched: (Long) -> Unit = {}) {
        viewModelScope.launch {
            val res = c.providerRepository.setEnabled(id, on)
            if (res.switchedActive && res.activeProviderId != null) {
                onActiveSwitched(res.activeProviderId)
            }
        }
    }

    fun updatePlaylist(id: Long, forceAfterCurrent: Boolean = false) {
        if (!updating.add(id)) {
            if (forceAfterCurrent) again += id
            return
        } // runs once more only when config changed mid-sync, not on duplicate clicks
        fun show(text: String) { playlistUpdate.value = playlistUpdate.value + (id to text) }
        show(str(R.string.set_b_updating))
        viewModelScope.launch {
            try {
                val r = c.providerRepository.syncNow(id) { show(it) }
                c.epgMatcher.rematch(id, force = true)
                if (settings.value.epgUpdateOnPlaylistChange) EpgRefreshWorker.runNow(getApplication())
                show(r.summary())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                show(str(R.string.set_b_update_failed, e.message ?: e::class.simpleName ?: ""))
            } finally {
                updating.remove(id)
                if (again.remove(id)) updatePlaylist(id)
            }
        }
    }

    // --- Channels & categories ---

    val providerId: StateFlow<Long?> = c.providerRepository.activeProviderId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private fun <T> perProvider(empty: T, f: (Long) -> Flow<T>): StateFlow<T> =
        providerId.flatMapLatest { it?.let(f) ?: flowOf(empty) }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), empty)
    private fun launchFor(block: suspend (Long) -> Unit) {
        viewModelScope.launch { block(providerId.filterNotNull().first()) }
    }

    val categoryKind = MutableStateFlow(Kind.LIVE)

    /** The playlist in use's categories; movies and series also every other playlist that has them, as the Movies and Series tabs show (user, 22 Dec). */
    val categoryRows: StateFlow<List<CategoryRow>> = perProvider(emptyList()) { p ->
        categoryKind.flatMapLatest { k ->
            val ids = if (k == Kind.LIVE) flowOf(listOf(p))
                else providers.map { l -> listOf(p) + l.filter { it.id != p && it.enabled && it.loads(k) }.map { it.id } }.distinctUntilChanged()
            ids.flatMapLatest { l -> combine(l.map { categoryRowsOf(it, k) }) { it.toList().flatten() } }
        }
    }

    private fun categoryRowsOf(p: Long, k: Kind): Flow<List<CategoryRow>> {
        val providerType = c.db.providerDao().observe(p).map { it?.type }.distinctUntilChanged()
        val counts: Flow<List<CategoryCount>> = when (k) {
            Kind.LIVE -> c.db.channelDao().observeCounts(p)
            Kind.MOVIE -> providerType.flatMapLatest { type ->
                if (type == ProviderType.STREMIO) c.db.movieDao().observeMembershipCounts(p) else c.db.movieDao().observeCounts(p)
            }
            Kind.SERIES -> providerType.flatMapLatest { type ->
                if (type == ProviderType.STREMIO) c.db.seriesDao().observeMembershipCounts(p) else c.db.seriesDao().observeCounts(p)
            }
        }
        val strip = c.db.providerDao().observe(p).map { parseStripList(it?.categoryStrip.orEmpty()) }
        return combine(c.db.categoryDao().observeAll(p, k), counts, strip) { cats, n, s ->
            val byId = n.associate { it.categoryId to it.n }
            cats.map { CategoryRow(it.cleaned(s), byId[it.id] ?: 0) }
        }
    }

    fun setHidden(cat: CategoryEntity, hidden: Boolean) { viewModelScope.launch { c.db.categoryDao().setHidden(cat.id, hidden) } }
    fun channelsIn(categoryId: Long) = c.db.channelDao().observeAllByCategory(categoryId)
    fun mergeCounts(categoryId: Long) = c.db.channelDao().observeMergeCounts(categoryId).map { l -> l.associate { it.id to it.n } }
    suspend fun mergedMembers(head: com.matflixtv.app.data.db.ChannelEntity) = com.matflixtv.app.data.repo.ChannelMerge.members(c.db.channelDao(), head)
    suspend fun setMerged(member: com.matflixtv.app.data.db.ChannelEntity, head: com.matflixtv.app.data.db.ChannelEntity, on: Boolean) =
        if (on) com.matflixtv.app.data.repo.ChannelMerge.merge(c.db, member, head) else com.matflixtv.app.data.repo.ChannelMerge.unmergeOne(c.db, member)
    fun setChannelsHidden(ids: List<Long>, hidden: Boolean) { viewModelScope.launch { c.db.channelDao().setHiddenForIds(ids, hidden) } }
    fun setAllHidden(hidden: Boolean) = launchFor { p ->
        val k = categoryKind.value
        (categoryRows.value.filter { it.category.kind == k }.map { it.category.providerId } + p).distinct().forEach { c.db.categoryDao().setHiddenForKind(it, k, hidden) }
    }
    // One move at a time: quick presses each read the order the last one wrote.
    private val moveLock = kotlinx.coroutines.sync.Mutex()
    fun move(cat: CategoryEntity, delta: Int) = launchFor { _ -> moveLock.withLock { categoryRepo.move(cat.providerId, cat.kind, cat.id, delta) } }
    // --- Sort by (issue #9), as the guide's long-press menu ---
    private fun strip() = com.matflixtv.app.data.catalogue.channelStrip(nameStrip.value, settings.value.removeNameSymbols, settings.value.capitaliseNames)
    fun sortOf(e: com.matflixtv.app.data.repo.RailEntry): Flow<com.matflixtv.app.data.db.SortBy> =
        providerId.filterNotNull().flatMapLatest { com.matflixtv.app.data.repo.ChannelSort.observe(c.db, c.settings, it, e) }
    /** [list] in [e]'s Sort by order, as the guide shows it. */
    fun sorted(list: List<com.matflixtv.app.data.db.ChannelEntity>, by: com.matflixtv.app.data.db.SortBy) = com.matflixtv.app.data.repo.ChannelSort.sorted(list, by, strip())
    fun setSort(e: com.matflixtv.app.data.repo.RailEntry, by: com.matflixtv.app.data.db.SortBy) =
        launchFor { p -> moveLock.withLock { com.matflixtv.app.data.repo.ChannelSort.set(c.db, c.settings, p, e, by, strip()) } }
    fun sortOnce(e: com.matflixtv.app.data.repo.RailEntry) =
        launchFor { p -> moveLock.withLock { com.matflixtv.app.data.repo.ChannelSort.sortOnce(c.db, c.settings, p, e, strip()) } }

    fun moveChannel(ch: com.matflixtv.app.data.db.ChannelEntity, delta: Int) {
        val cat = ch.categoryId ?: return
        viewModelScope.launch { moveLock.withLock { categoryRepo.moveChannel(cat, ch.id, delta) } }
    }

    /** Languages A–Z ("Other" last), each with its countries; a country is shown when any of its categories is. */
    val languages: StateFlow<List<LanguageRow>> = perProvider(emptyList()) { p ->
        c.db.categoryDao().observeAllKinds(p).map { cats ->
            cats.groupBy { it.country }
                .map { (code, list) -> CountryRow(code, countryLabel(code), list.any { !it.hidden }) }
                .groupBy { languageOf(it.country) }
                .map { (lang, list) -> LanguageRow(lang, list.sortedBy { it.label }) }
                .sortedWith(compareBy({ it.language == "Other" }, { it.language }))
        }
    }

    val tvLanguage: String = tvLanguage()

    /** On: show only the TV's language (and categories with none detected); new categories at sync follow it. Off: show all. */
    fun setMatchTvLanguage(on: Boolean) = launchFor { p ->
        c.settings.update { it.copy(matchTvLanguage = on) }
        categoryRepo.matchLanguage(p, if (on) tvLanguage else null)
    }

    fun setCountriesShown(countries: List<String?>, shown: Boolean) = launchFor { p ->
        val dao = c.db.categoryDao()
        countries.filterNotNull().takeIf { it.isNotEmpty() }?.let { dao.setHiddenForCountries(p, it, !shown) }
        if (null in countries) dao.setHiddenForNoCountry(p, !shown)
    }

    val nameStrip: StateFlow<String> = perProvider("") { p -> c.db.providerDao().observe(p).map { it?.nameStrip.orEmpty() } }

    private var logoMatch: kotlinx.coroutines.Job? = null
    /** True while open-source logos are being matched (spinner on the Channel logos rows). */
    val logoMatching = MutableStateFlow(false)
    fun setLogoOrder(order: List<LogoKind>) {
        val had = LogoKind.OPEN_SOURCE in settings.value.logoOrder
        update { it.copy(logoOrder = order) }
        // builtinLogo doesn't depend on the order: match only when open-source logos are newly in use.
        if (LogoKind.OPEN_SOURCE in order && !had && logoMatch?.isActive != true) matchLogos()
    }

    fun setOpenLogos(on: Boolean) = settings.value.logoOrder.let { o ->
        setLogoOrder(if (on) (o + LogoKind.OPEN_SOURCE).distinct() else (o - LogoKind.OPEN_SOURCE).ifEmpty { listOf(LogoKind.PLAYLIST) })
    }

    /** Null = Automatic; switching Automatic off starts from what it covered. */
    fun setLogoCountries(change: (Set<String>) -> Set<String>?) {
        viewModelScope.launch {
            val now = c.logos.folders()
            c.settings.update { it.copy(logoCountries = change(it.logoCountries ?: now)) }
            matchLogos(wait = 1_500) // several in a row are one download and one match
        }
    }

    private fun matchLogos(wait: Long = 0) {
        logoMatch?.cancel()
        logoMatch = viewModelScope.launch {
            logoMatching.value = true
            try {
                kotlinx.coroutines.delay(wait)
                val active = providerId.filterNotNull().first()
                c.db.providerDao().ids().sortedBy { it != active }.forEach { c.logos.refreshBuiltin(it) }
            } finally { if (logoMatch == kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]) logoMatching.value = false }
        }
    }

    /** The folders in use and how many logos each list downloaded so far has. */
    data class OpenLogos(val folders: Set<String>, val counts: Map<String, Int>)
    val openLogos: StateFlow<OpenLogos?> by lazy {
        combine(c.settings.settings.map { it.logoCountries }.distinctUntilChanged(), logoMatching) { _, _ -> OpenLogos(c.logos.folders(), c.logos.counts()) }
            .stateIn(viewModelScope, SharingStarted.Lazily, null)
    }

    // Logo pack (Task 21)
    val packCount: StateFlow<Int> by lazy { perProvider(0) { c.logoPack.observeCount(it) } }
    val packStatus = MutableStateFlow<String?>(null)
    val zipFiles = MutableStateFlow<List<SharedFile>>(emptyList())
    fun refreshZips() { viewModelScope.launch { zipFiles.value = listSharedFiles(getApplication(), setOf("zip")) } }
    fun importPack(uri: Uri, name: String?) = launchFor { p ->
        if (packStatus.value == str(R.string.set_b_importing)) return@launchFor  // a second OK while one runs
        if (name?.endsWith(".zip", ignoreCase = true) != true) { packStatus.value = str(R.string.set_b_not_zip); return@launchFor }
        packStatus.value = str(R.string.set_b_importing)
        packStatus.value = try {
            val r = c.logoPack.import(p) { getApplication<Application>().contentResolver.openInputStream(uri) ?: throw PackException(str(R.string.set_b_zip_unreadable)) }
            str(R.string.set_b_logo_matched, r.matched, r.images)
        } catch (e: PackException) {
            if (e.res != 0) str(e.res) else e.message
        } catch (e: java.io.IOException) {
            str(R.string.set_b_zip_unreadable)
        }
    }
    fun removePack() = launchFor { c.logoPack.remove(it); packStatus.value = null }

    fun setNameStrip(s: String) = launchFor { c.db.providerDao().setNameStrip(it, s); remerge(listOf(it)) } // clean-up rules decide merges too

    /** Settings › Channels › Merge channels and its Merge options. Changing what decides a merge re-runs every playlist's. */
    val merging: StateFlow<Boolean> = com.matflixtv.app.data.repo.ChannelMerge.running.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    fun setMergeChannels(on: Boolean) = remergeAfter { it.copy(mergeChannels = on) }
    fun setMergeAcross(on: Boolean) = remergeAfter { it.copy(mergeAcross = on) }
    fun setMergeBy(by: com.matflixtv.app.data.settings.MergeBy) = remergeAfter { it.copy(mergeBy = by) } // decides which row is kept
    fun setAutoLinkCatchUp(on: Boolean) = viewModelScope.launch {
        c.settings.update { it.copy(autoLinkCatchUp = on) }
        if (on) {
            c.background.launch {
                c.db.providerDao().liveIds().forEach { id ->
                    runCatching { c.catchUpLinker.relink(id) }
                }
            }
        }
    }
    /** Merge options › Playlists: one playlist's own switch. */
    fun setPlaylistMerge(id: Long, on: Boolean) = viewModelScope.launch {
        c.db.providerDao().setMergeOn(id, on)
        remerge(listOf(id))
    }
    private fun remergeAfter(f: (AppSettings) -> AppSettings) = viewModelScope.launch {
        c.settings.update(f)
        remerge(c.db.providerDao().ids())
    }
    private suspend fun remerge(ids: List<Long>) {
        val s = c.settings.settings.first()
        ids.forEach { com.matflixtv.app.data.repo.ChannelMerge.applyAuto(c.db, it, com.matflixtv.app.data.repo.MergeOptions(s.mergeChannels, s.mergeAcross, s.mergeBy == com.matflixtv.app.data.settings.MergeBy.RESOLUTION)) }
    }

    /** The clean-up text being typed (null when not editing), so the preview follows it before Save. */
    val stripDraft = MutableStateFlow<String?>(null)

    /** First 8 channels whose shown name the clean-up list changes, as before → after. */
    val stripPreview: StateFlow<List<Pair<String, String>>> = perProvider(emptyList()) { p ->
        val names = flow { emit(c.db.channelDao().byProvider(p).filter { it.customName == null }.map { it.name }) }
        combine(names, nameStrip, stripDraft) { all, saved, draft ->
            val s = draft ?: saved
            val strip = parseStripList(s)
            if (strip.isEmpty()) emptyList()
            else all.asSequence().map { it to displayName(it, null, strip) }.filter { it.first != it.second }.take(8).toList()
        }.flowOn(Dispatchers.Default)
    }

    // --- Category name clean-up (same rules and page as the channel one) ---

    val categoryStrip: StateFlow<String> = perProvider("") { p -> c.db.providerDao().observe(p).map { it?.categoryStrip.orEmpty() } }
    fun setCategoryStrip(s: String) = launchFor { c.db.providerDao().setCategoryStrip(it, s) }
    val categoryStripDraft = MutableStateFlow<String?>(null)

    /** First 8 category names (every kind) the clean-up list changes, as before → after. */
    val categoryStripPreview: StateFlow<List<Pair<String, String>>> = perProvider(emptyList()) { p ->
        val names = flow { emit(c.db.categoryDao().allKinds(p).map { it.name }.distinct()) }
        combine(names, categoryStrip, categoryStripDraft) { all, saved, draft ->
            val strip = parseStripList(draft ?: saved)
            if (strip.isEmpty()) emptyList()
            else all.asSequence().map { it to displayName(it, null, strip) }.filter { it.first != it.second }.take(8).toList()
        }.flowOn(Dispatchers.Default)
    }

    val groups: StateFlow<List<CustomGroupEntity>> = perProvider(emptyList()) { c.db.customGroupDao().observe(it) }

    fun createGroup(name: String) = launchFor { c.db.customGroupDao().create(it, name.trim()) }
    fun renameGroup(g: CustomGroupEntity, name: String) { viewModelScope.launch { c.db.customGroupDao().rename(g.id, name.trim()) } }
    fun deleteGroup(g: CustomGroupEntity) { viewModelScope.launch { c.db.customGroupDao().delete(g.id) } }
    /** Saves your categories' order as shown (their sortOrder becomes the position). */
    fun saveGroupOrder(order: List<CustomGroupEntity>) {
        viewModelScope.launch { c.db.withTransaction { order.forEachIndexed { n, it -> c.db.customGroupDao().setSortOrder(it.id, n) } } }
    }

    /** Favourites (null) or one of your categories: its channels as shown, hidden ones left out. */
    private val favouriteChannels = perProvider(emptyList()) { c.db.channelDao().observeFavourites(it) }
    fun orderedChannels(groupId: Long?): kotlinx.coroutines.flow.Flow<List<com.matflixtv.app.data.db.ChannelEntity>> =
        if (groupId == null) favouriteChannels else c.db.customGroupDao().observeChannels(groupId)

    /** Saves the channel order as shown (sortOrder becomes the position). */
    fun saveChannelOrder(groupId: Long?, order: List<com.matflixtv.app.data.db.ChannelEntity>) {
        viewModelScope.launch { c.db.withTransaction { order.forEachIndexed { n, ch ->
            if (groupId == null) c.db.favouriteDao().setSortOrder(ch.providerId, Kind.LIVE, ch.id, n) else c.db.customGroupDao().setMemberOrder(groupId, ch.id, n)
        } } }
    }

    fun setGroupPlacement(g: CustomGroupEntity, p: com.matflixtv.app.data.db.GroupPlacement) {
        viewModelScope.launch { c.db.customGroupDao().setPlacement(g.id, p) }
    }

    // --- Backup & restore (spec §7–8) ---

    val backupStatus = MutableStateFlow<String?>(null)
    val backupFiles = MutableStateFlow<List<SharedFile>>(emptyList())
    /** The chosen backup, decoded, while logins are asked for; null otherwise. */
    val pendingRestore = MutableStateFlow<Backup?>(null)
    val restoreRunning = MutableStateFlow(false)

    fun backUpNow(includeCredentials: Boolean = false) {
        if (restoreRunning.value) return
        backupStatus.value = str(R.string.set_b_saving)
        viewModelScope.launch {
            backupStatus.value = try { writeBackup(getApplication(), kotlinx.coroutines.withContext(Dispatchers.Default) { encodeBackup(c.backup.create(includeCredentials = includeCredentials)) }, settings.value.backupFolder) }
            catch (e: Exception) { str(R.string.set_b_backup_save_failed, e.message ?: e::class.simpleName ?: "") }
        }
    }

    fun refreshBackups() { viewModelScope.launch { backupFiles.value = listBackups(getApplication(), settings.value.backupFolder) } }
    fun setBackupFolder(path: String?) = update { it.copy(backupFolder = path) }

    /** An unreadable or newer file only shows its message; nothing changes. */
    fun openBackup(f: SharedFile) {
        viewModelScope.launch {
            try {
                val text = readBackup(getApplication(), f.uri)
                val backup = kotlinx.coroutines.withContext(Dispatchers.Default) { decodeBackup(text) }
                restoreLogins.clear()
                pendingRestore.value = backup
                backupStatus.value = null
            } catch (e: BackupException) {
                backupStatus.value = e.localized(getApplication())
            } catch (e: java.io.IOException) {
                backupStatus.value = str(R.string.set_b_backup_unreadable)
            }
        }
    }

    /** Already on this box with a login: restore keeps that login instead of asking again. */
    fun hasSavedLogin(p: BPlaylist): Boolean {
        val normalizedTarget = if (p.type == com.matflixtv.app.data.db.ProviderType.XTREAM.name) {
            com.matflixtv.app.data.repo.normalizeXtreamServerUrl(p.url)
        } else null
        val targetUser = p.username?.trim()?.takeIf { it.isNotEmpty() }
        return providers.value.any {
            it.type.name == p.type && when (it.type) {
                com.matflixtv.app.data.db.ProviderType.XTREAM -> {
                    val sameUrl = if (normalizedTarget != null) {
                        com.matflixtv.app.data.repo.normalizeXtreamServerUrl(it.url) == normalizedTarget
                    } else {
                        it.url == p.url
                    }
                    val savedUser = it.username?.trim().orEmpty()
                    sameUrl && savedUser.isNotEmpty() && (targetUser == null || savedUser == targetUser)
                }
                com.matflixtv.app.data.db.ProviderType.STALKER -> it.url == p.url && !it.username.isNullOrBlank()
                com.matflixtv.app.data.db.ProviderType.M3U -> com.matflixtv.app.data.security.m3uBackupUrl(it.url) == p.url // same playlist, login in its address
                com.matflixtv.app.data.db.ProviderType.DISPATCHARR -> it.url == p.url // the key is optional
                com.matflixtv.app.data.db.ProviderType.PLEX, com.matflixtv.app.data.db.ProviderType.JELLYFIN, com.matflixtv.app.data.db.ProviderType.STREMIO, com.matflixtv.app.data.db.ProviderType.EMBY, com.matflixtv.app.data.db.ProviderType.SMB -> it.url == p.url && !it.password.isNullOrBlank()
            }
        }
    }

    fun restoreMessage(e: Exception) = (e as? BackupException)?.localized(getApplication()) ?: e.message ?: e::class.simpleName.orEmpty()

    /** Typed so far, by playlist index: kept when a restore fails or is cancelled, so it isn't typed again. Memory only. */
    val restoreLogins = androidx.compose.runtime.mutableStateMapOf<Int, Pair<String, String>>()

    fun cancelRestore() { if (!restoreRunning.value) { pendingRestore.value = null; restoreLogins.clear() } }

    /** [logins] by playlist index; a playlist that needs a login and has none here was skipped by the user. */
    fun restore(b: Backup, logins: Map<Int, Pair<String, String>>) {
        if (restoreRunning.value) return
        restoreRunning.value = true
        viewModelScope.launch {
          try {
            val r = c.backup.restore(b, logins, ::hasSavedLogin, ::restoreMessage, onPlaylist = { backupStatus.value = str(R.string.set_b_restoring, it.name) },
                onProgress = { pl, step -> backupStatus.value = str(R.string.set_b_playlist_progress, pl.name, step) }, after = { c.epgMatcher.rematch(it) })
            EpgRefreshWorker.runNow(getApplication())
            backupStatus.value = if (r.failed.isEmpty()) str(R.string.set_b_restored, r.applied, r.skipped)
                else str(R.string.set_b_restored_failed, r.applied, r.skipped, r.failed.joinToString())
            pendingRestore.value = null
          } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            backupStatus.value = str(R.string.set_b_restore_failed, e.message ?: e::class.simpleName ?: "")
          } finally {
            restoreRunning.value = false // else Restore stays blocked until the app restarts
          }
        }
    }
}
