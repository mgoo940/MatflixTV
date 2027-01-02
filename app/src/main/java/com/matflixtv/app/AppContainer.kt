package com.matflixtv.app

import android.content.Context
import kotlinx.coroutines.launch
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.epg.EpgImporter
import com.matflixtv.app.data.epg.EpgMatcher
import com.matflixtv.app.data.epg.EpgShareSources
import com.matflixtv.app.data.epg.XmltvParser
import com.matflixtv.app.data.repo.CatalogueSync
import com.matflixtv.app.data.catalogue.tvLanguage
import com.matflixtv.app.data.catalogue.countriesOfLanguage
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import com.matflixtv.app.data.repo.ProviderRepository
import com.matflixtv.app.data.logos.LogoRepository
import com.matflixtv.app.data.logos.LogoPackRepository
import com.matflixtv.app.data.settings.LogoKind
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.source.M3uSource
import com.matflixtv.app.data.source.PlaylistSource
import com.matflixtv.app.data.source.XtreamSource
import com.matflixtv.app.data.source.xtreamJson
import com.matflixtv.app.player.PlayerManager
import java.util.concurrent.TimeUnit

/** Manual dependency wiring. */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    /** Process-scoped random seed keeping IPTV playlist movie/series catalogue order consistent within a session. */
    val vodRandomSeed: com.matflixtv.app.data.db.SessionVodRandomSeed =
        com.matflixtv.app.data.db.SessionVodRandomSeed.generate()
    init { com.matflixtv.app.data.repo.ChannelMerge.store = appContext.getSharedPreferences("merge_probe", Context.MODE_PRIVATE) }
    val db: AppDatabase by lazy { AppDatabase.create(appContext) }
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    val json: Json = xtreamJson()
    val onlineSubtitles by lazy { com.matflixtv.app.data.source.OnlineSubtitles(http, appContext.cacheDir) }
    val introDb by lazy { com.matflixtv.app.data.addons.IntroDbClient(http) }
    val tmdbClient by lazy { com.matflixtv.app.data.addons.TmdbClient(http) }
    val tmdb by lazy { com.matflixtv.app.data.addons.TmdbRatings(tmdbClient, db.tmdbDao(), titles = db.tmdbTitleDao()) }
    val autoLibrary by lazy {
        com.matflixtv.app.data.addons.AutoLibrary(tmdbClient, db.tmdbTitleDao(),
            rows = { k, ids -> if (k == com.matflixtv.app.data.model.Kind.MOVIE) db.movieDao().titles(ids) else db.seriesDao().titles(ids) },
            inUse = { k -> providerRepository.activeProviderId.first()?.let { providerRepository.inUse(it, k) } ?: emptyList() },
            prefs = appContext.getSharedPreferences("auto_library", Context.MODE_PRIVATE),
            rowsPage = { k, ids, limit, offset ->
                if (k == com.matflixtv.app.data.model.Kind.MOVIE) db.movieDao().titlesPage(ids, limit, offset)
                else db.seriesDao().titlesPage(ids, limit, offset)
            })
    }
    val prefs: DataStore<Preferences> by lazy {
        PreferenceDataStoreFactory.create { appContext.preferencesDataStoreFile("settings") }
    }

    /** Local subscription cache, expiry reminder tracker, and manual verifier for Xtream accounts. */
    val subscriptions: com.matflixtv.app.data.subscription.SubscriptionRepository by lazy {
        com.matflixtv.app.data.subscription.SubscriptionRepository(prefs, json, ::sourceFor, background)
    }

    /** A fresh source per call: M3U caches its parse per instance, i.e. per sync. */
    fun sourceFor(p: ProviderEntity): PlaylistSource = when (p.type) {
        ProviderType.XTREAM -> {
            val accountGen = if (p.id > 0L) subscriptions.currentAccountGeneration(p.id) else null
            XtreamSource(
                p.url, p.username.orEmpty(), p.password.orEmpty(), p.streamFormat, http, json, p.userAgent,
                onAccountInfo = if (p.id > 0L) {
                    { snapshot ->
                        subscriptions.recordServerAccount(
                            providerId = p.id,
                            playlistName = p.name,
                            fallbackUsername = p.username,
                            snapshot = snapshot,
                            serverUrl = p.url,
                            expectedGeneration = accountGen,
                        )
                    }
                } else null,
            )
        }
        ProviderType.M3U -> M3uSource(p.url, p.epgOverrideUrls, http, p.userAgent)
        ProviderType.DISPATCHARR -> com.matflixtv.app.data.source.DispatcharrSource(p.url, http, p.userAgent)
        ProviderType.STALKER -> com.matflixtv.app.data.source.StalkerSource(p.id, stalkerLinks.client(p), moviesOff = !p.loads(com.matflixtv.app.data.model.Kind.MOVIE))
        ProviderType.PLEX -> com.matflixtv.app.data.source.PlexSource(p.url, p.password.orEmpty(), plexClientId,
            p.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet(), http, json)
        ProviderType.JELLYFIN, ProviderType.EMBY -> com.matflixtv.app.data.source.JellyfinSource(p.url, p.password.orEmpty(), p.username.orEmpty(), jellyfinHeader,
            p.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet(), http, json, emby = p.type == ProviderType.EMBY)
        ProviderType.SMB -> com.matflixtv.app.data.source.parseShareAddress(p.url).let { a ->
            com.matflixtv.app.data.source.SmbSource(com.matflixtv.app.recording.SmbSettings(a?.first.orEmpty(), a?.second.orEmpty(), a?.third.orEmpty(), p.username.orEmpty(), p.password.orEmpty()),
                p.name, p.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet())
        }
        ProviderType.STREMIO -> com.matflixtv.app.data.source.StremioSource(
            authKey = p.password.orEmpty(),
            skip = p.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet(),
            auth = stremioAuth,
            http = http,
            json = json,
            providerId = p.id,
            providerName = p.name,
            sessionManager = stremioSession,
            allowAddonFallback = { settings.settings.first().allowStremioAddonFallback },
            resolveAuthKey = { db.providerDao().get(p.id)?.password },
        )
    }

    /** Plex's X-Plex-Client-Identifier: this install's Android id (stable, needs no storage). */
    val plexClientId: String by lazy {
        android.provider.Settings.Secure.getString(appContext.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "matflix-tv"
    }
    val plexAuth by lazy { com.matflixtv.app.data.source.PlexAuth(http, json, plexClientId, com.matflixtv.app.data.source.MatflixConfig.APP_NAME) }
    /** Jellyfin's Authorization header without the token; the same device id as Plex. */
    val jellyfinHeader by lazy { com.matflixtv.app.data.source.jellyfinAuthHeader(android.os.Build.MODEL ?: "Android TV", plexClientId, com.matflixtv.app.BuildConfig.VERSION_NAME) }
    val stremioAuth by lazy { com.matflixtv.app.data.source.StremioAuth(http, json) }
    val stremioSession by lazy {
        com.matflixtv.app.data.source.StremioSessionManager(prefs, json).also { sm ->
            sm.setAutoReconnectHandler(
                com.matflixtv.app.data.source.MatflixStremioAutoRecovery(
                    providerDao = db.providerDao(),
                    stremioAuth = stremioAuth,
                    sessionManager = sm,
                )::recover,
            )
            sm.addSessionChangeListener { clearStremioCaches() }
        }
    }
    val jellyfinAuth by lazy { com.matflixtv.app.data.source.JellyfinAuth(http, json, jellyfinHeader) }
    val embyAuth by lazy { com.matflixtv.app.data.source.JellyfinAuth(http, json, jellyfinHeader, emby = true) }

    /** Portal sessions per playlist, shared by sync, playback and recording. */
    val stalkerLinks by lazy { com.matflixtv.app.data.source.StalkerLinks(http) { db.providerDao().get(it) } }

    val catalogueSync: CatalogueSync by lazy {
        CatalogueSync(db, keepLanguage = { if (settings.settings.first().matchTvLanguage) tvLanguage() else null },
            mergeOptions = { with(settings.settings.first()) { com.matflixtv.app.data.repo.MergeOptions(mergeChannels, mergeAcross, mergeBy == com.matflixtv.app.data.settings.MergeBy.RESOLUTION) } })
    }
    val catchUpLinker: com.matflixtv.app.data.repo.CatchUpLinker by lazy {
        com.matflixtv.app.data.repo.CatchUpLinker(db, prefs = prefs)
    }
    val providerRepository: ProviderRepository by lazy {
        // Logo matching runs after the sync result is shown, and one step failing doesn't skip the others.
        ProviderRepository(db, catalogueSync, ::sourceFor, prefs, afterSync = { id ->
            background.launch {
                fun failed(what: String, e: Exception) = android.util.Log.w("AppContainer", "$what after sync failed: $e")
                try { logoPack.rematch(id) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; failed("pack rematch", e) }
                try { if (LogoKind.OPEN_SOURCE in settings.settings.first().logoOrder) logos.refreshBuiltin(id) } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e; failed("tv-logos match", e)
                }
                // A Dispatcharr playlist's channels (or key) may have changed: its server recordings are matched again.
                try { db.providerDao().get(id)?.takeIf { it.type == ProviderType.DISPATCHARR }?.let { recordings.server?.forgetChannels(id); recordings.server?.sync(it) } }
                catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; failed("Dispatcharr recordings", e) }
                try { logos.pruneCustom() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; failed("logo clean-up", e) }
                try {
                    val prov = db.providerDao().get(id)
                    if (prov != null && prov.type == ProviderType.STREMIO) {
                        stremioSession.recordCatalogRefresh(id)
                    }
                    if (prov != null && !prov.type.mediaServer && settings.settings.first().autoLinkCatchUp) {
                        catchUpLinker.relink(id)
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e; failed("catch-up linking", e)
                }
            }
        }, onSyncComplete = { id, result ->
            if (result.isComplete) {
                val enabledStremio = db.providerDao().all().filter { it.enabled && it.type == ProviderType.STREMIO }
                if (enabledStremio.size == 1 && enabledStremio.first().id == id) {
                    settings.markStremioCatalogMembershipRefreshDone()
                }
            }
        }, onProviderRemoved = { id ->
            stremioSession.clearAccountData(id)
            stremioSession.invalidateAutoAssociationForPlaylist(id)
            clearStremioCaches()
        })
    }
    /** App-lifetime work that must not hold up the caller (logo matching after a sync). */
    val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    /** tv-logos list, packs in `<providerId>/` and hand-picked logos in `custom/` share this folder. */
    private val logoDir by lazy { java.io.File(appContext.filesDir, "logos") }
    val logos: LogoRepository by lazy { LogoRepository(db, http, logoDir, tvCountry = { com.matflixtv.app.data.catalogue.tvCountry() }, chosen = { settings.settings.first().logoCountries }) }
    val logoPack: LogoPackRepository by lazy { LogoPackRepository(db, logoDir) }
    val settings: SettingsRepository by lazy { SettingsRepository(prefs) }
    val duplicatePlaylistRecovery: com.matflixtv.app.data.repo.DuplicatePlaylistRecovery by lazy {
        com.matflixtv.app.data.repo.DuplicatePlaylistRecovery(
            db = db,
            prefs = prefs,
            settings = settings,
            providers = providerRepository,
            subscriptions = subscriptions,
            logoPack = logoPack,
            onRemapPlaylistId = { oldId, newId -> stremioSession.remapAssociatedPlaylist(oldId, newId) },
        )
    }

    private val _startupState = kotlinx.coroutines.flow.MutableStateFlow(com.matflixtv.app.ui.StartupMaintenanceState())
    val startupState: kotlinx.coroutines.flow.StateFlow<com.matflixtv.app.ui.StartupMaintenanceState> = _startupState
    internal fun updateStartupState(state: com.matflixtv.app.ui.StartupMaintenanceState) { _startupState.value = state }
    @Volatile internal var retryStartupMaintenance: (() -> Unit)? = null

    private val startupMaintenance = kotlinx.coroutines.CompletableDeferred<Unit>()
    internal fun markStartupMaintenanceComplete() { startupMaintenance.complete(Unit) }
    /** Suspends until one-time startup playlist sealing, duplicate recovery, and active-provider repair finish. */
    suspend fun awaitStartupMaintenance() { startupMaintenance.await() }
    private val betterPostersLazy = lazy {
        com.matflixtv.app.data.addons.BetterPostersRepository(
            cacheDir = java.io.File(appContext.cacheDir, "better_posters"),
            providerDao = db.providerDao(),
            stremioAuth = stremioAuth,
            http = http,
            settings = settings,
            json = json,
            scope = background,
            sessionManager = stremioSession,
            allowAddonFallback = { settings.settings.first().allowStremioAddonFallback },
        )
    }
    val betterPosters: com.matflixtv.app.data.addons.BetterPostersRepository by betterPostersLazy
    private val betterPostersRefreshLock = Any()
    private var betterPostersRefreshJob: kotlinx.coroutines.Job? = null
    private suspend fun activeStremioMetaAddons(): List<com.matflixtv.app.data.source.StremioAddon> {
        stremioSession.ensureLoaded()
        val fallbackOn = settings.settings.first().allowStremioAddonFallback
        return db.providerDao().all()
            .filter { it.type == ProviderType.STREMIO && it.enabled && !it.password.isNullOrBlank() }
            .flatMap { prov ->
                val authKey = prov.password.orEmpty()
                val session = stremioSession.captureSession(prov.id, authKey)
                if (stremioSession.isStaleSession(prov.id, authKey, session.generation)) {
                    emptyList()
                } else if (stremioSession.isInvalidated(prov.id, authKey)) {
                    if (fallbackOn) {
                        val urls = stremioSession.getCachedAddonUrls(prov.id)
                        if (urls.isNotEmpty()) {
                            val loaded = runCatching {
                                stremioAuth.addons(com.matflixtv.app.data.source.STREMIO_ADDONS + urls.joinToString("\n"))
                            }.getOrNull()
                            if (loaded != null && !stremioSession.isStaleSession(prov.id, authKey, session.generation)) {
                                if (stremioSession.setFallbackActive(prov.id, true, expectedGeneration = session.generation)) {
                                    loaded
                                } else emptyList()
                            } else emptyList()
                        } else emptyList()
                    } else emptyList()
                } else {
                    try {
                        val loaded = stremioAuth.addons(authKey)
                        val accepted = if (com.matflixtv.app.data.source.addonUrls(authKey) == null) {
                            stremioSession.recordAuthSuccess(
                                providerId = prov.id,
                                authKey = authKey,
                                addons = loaded,
                                expectedGeneration = session.generation,
                            )
                        } else {
                            !stremioSession.isStaleSession(prov.id, authKey, session.generation)
                        }
                        if (accepted && !stremioSession.isStaleSession(prov.id, authKey, session.generation)) {
                            loaded
                        } else {
                            emptyList()
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val outcome = stremioSession.confirmAndReportError(
                            providerId = prov.id,
                            providerName = prov.name,
                            authKey = authKey,
                            operation = "addonCollectionGet",
                            error = e,
                            userInitiated = false,
                            fallbackAllowed = fallbackOn,
                            expectedGeneration = session.generation,
                            allowBackgroundPrompt = false,
                            confirmAuth = { key -> stremioAuth.userIdentity(key) },
                        )
                        if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                            val freshKey = db.providerDao().get(prov.id)?.password?.takeIf { it.isNotBlank() }
                            if (freshKey != null) {
                                val newSession = stremioSession.captureSession(prov.id, freshKey)
                                val retried = runCatching { stremioAuth.addons(freshKey) }.getOrNull()
                                if (retried != null) {
                                    val accepted = if (com.matflixtv.app.data.source.addonUrls(freshKey) == null) {
                                        stremioSession.recordAuthSuccess(
                                            providerId = prov.id,
                                            authKey = freshKey,
                                            addons = retried,
                                            expectedGeneration = newSession.generation,
                                        )
                                    } else {
                                        !stremioSession.isStaleSession(prov.id, freshKey, newSession.generation)
                                    }
                                    if (accepted && !stremioSession.isStaleSession(prov.id, freshKey, newSession.generation)) {
                                        retried
                                    } else emptyList()
                                } else emptyList()
                            } else emptyList()
                        } else if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.CONFIRMED_EXPIRED &&
                            fallbackOn &&
                            !stremioSession.isStaleSession(prov.id, authKey, session.generation)
                        ) {
                            val urls = stremioSession.getCachedAddonUrls(prov.id)
                            if (urls.isNotEmpty()) {
                                val loaded = runCatching {
                                    stremioAuth.addons(com.matflixtv.app.data.source.STREMIO_ADDONS + urls.joinToString("\n"))
                                }.getOrNull()
                                if (loaded != null && !stremioSession.isStaleSession(prov.id, authKey, session.generation)) {
                                    if (stremioSession.setFallbackActive(prov.id, true, expectedGeneration = session.generation)) {
                                        loaded
                                    } else emptyList()
                                } else emptyList()
                            } else emptyList()
                        } else emptyList()
                    }
                }
            }
            .distinctBy { it.base.lowercase() }
    }

    private val homeEpgArtworkLazy = lazy {
        com.matflixtv.app.data.epg.HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = background,
            betterPostersBackground = betterPosters::resolveBackground,
            tmdbClient = tmdbClient,
            tmdbConfig = { settings.settings.first().let { it.tmdbOn to it.tmdbKey } },
            extraMetaAddons = ::activeStremioMetaAddons,
        )
    }
    val homeEpgArtwork: com.matflixtv.app.data.epg.HomeEpgArtworkRepository by homeEpgArtworkLazy
    private val vodPosterFallbackLazy = lazy {
        com.matflixtv.app.data.addons.VodPosterFallbackRepository(
            http = http,
            json = json,
            scope = background,
            unifiedVodSources = unifiedVodSources,
            tmdbClient = tmdbClient,
            tmdbConfig = { settings.settings.first().let { it.tmdbOn to it.tmdbKey } },
            extraMetaAddons = ::activeStremioMetaAddons,
        )
    }
    val vodPosterFallback: com.matflixtv.app.data.addons.VodPosterFallbackRepository by vodPosterFallbackLazy
    private val vodTrailersLazy = lazy {
        com.matflixtv.app.data.addons.VodTrailerRepository(
            http = http,
            json = json,
            unifiedVodSources = unifiedVodSources,
            tmdbClient = tmdbClient,
            tmdbDao = db.tmdbDao(),
            tmdbConfig = { settings.settings.first().let { it.tmdbOn to it.tmdbKey } },
            extraMetaAddons = ::activeStremioMetaAddons,
        )
    }
    val vodTrailers: com.matflixtv.app.data.addons.VodTrailerRepository by vodTrailersLazy
    // After [settings]: started any earlier, it could run before that field is set (a crash at app start).
    init { background.launch { settings.settings.collect { com.matflixtv.app.data.epg.guideWorkHigh = it.updateSpeed == com.matflixtv.app.data.settings.UpdateSpeed.HIGH } } }
    val parental by lazy { com.matflixtv.app.data.parental.ParentalGate(settings) }
    val epgImporter: EpgImporter by lazy { EpgImporter(db, http, XmltvParser(), wanted = { epgMatcher.wanted(it) }) }
    val epgMatcher: EpgMatcher by lazy { EpgMatcher(db, settings = { settings.settings.first() }, ownUrls = { providerRepository.playlistGuideUrls(it) }) }
    val epgShare: EpgShareSources by lazy {
        // The TV language's countries (user, 2026-11-11): English → UK, US, CA, AU, IE, NZ (~22 MB), not every shown country (~32 MB).
        EpgShareSources(db, countries = { countriesOfLanguage(tvLanguage()) }) { url ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.matflixtv.app.data.epg.retryNetwork(url) {
                    http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
                        if (!r.isSuccessful) throw java.io.IOException("epgshare01: HTTP ${r.code}")
                        r.body!!.string()
                    }
                }
            }
        }
    }

    val backup: com.matflixtv.app.data.backup.BackupRepository by lazy {
        com.matflixtv.app.data.backup.BackupRepository(db, settings, providerRepository)
    }

    val sync: com.matflixtv.app.data.sync.SyncManager by lazy {
        com.matflixtv.app.data.sync.SyncManager(appContext, prefs, backup, afterMirror = { r ->
            // New playlists get matched by the guide import; the rest only when the matcher's inputs changed.
            if (r.added.isNotEmpty()) com.matflixtv.app.work.EpgRefreshWorker.runNow(appContext)
            else if (r.guideChanged) db.providerDao().ids().forEach { epgMatcher.rematch(it) }
        }, background)
    }

    val updater: com.matflixtv.app.data.update.Updater by lazy { com.matflixtv.app.data.update.Updater(appContext, http, json, prefs) {
        // #195: a backup before each in-app update; null with no playlists (nothing to save).
        if (db.providerDao().all().isEmpty()) null
        else com.matflixtv.app.data.backup.writeBackup(appContext, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            com.matflixtv.app.data.backup.encodeBackup(backup.create()) }, settings.settings.first().backupFolder)
    } }

    private val searchLazy = lazy { com.matflixtv.app.data.search.SearchRepository(db) }
    val search: com.matflixtv.app.data.search.SearchRepository by searchLazy
    private val stremioSearchLazy = lazy {
        com.matflixtv.app.data.search.StremioSearchRepository(
            db = db,
            auth = stremioAuth,
            http = http,
            json = json,
            sessionManager = stremioSession,
            allowAddonFallback = { settings.settings.first().allowStremioAddonFallback },
        )
    }
    val stremioSearch: com.matflixtv.app.data.search.StremioSearchRepository by stremioSearchLazy

    /** Clears stale Stremio add-on, search, poster, and unified source caches after reconnect or disconnect. */
    fun clearStremioCaches() {
        if (stremioSearchLazy.isInitialized()) stremioSearch.clearCache()
        if (unifiedVodSourcesLazy.isInitialized()) unifiedVodSources.clear()
        if (vodPosterFallbackLazy.isInitialized()) vodPosterFallback.trimMemory(aggressive = true)
        if (vodTrailersLazy.isInitialized()) vodTrailers.trimMemory(aggressive = true)
        if (homeEpgArtworkLazy.isInitialized()) homeEpgArtwork.trimMemory(aggressive = true)
        if (betterPostersLazy.isInitialized()) {
            betterPosters.invalidateStremioAddons()
            synchronized(betterPostersRefreshLock) {
                betterPostersRefreshJob?.cancel()
                betterPostersRefreshJob = background.launch {
                    runCatching {
                        if (settings.settings.first().posterSource == com.matflixtv.app.data.settings.PosterSource.BETTER_POSTERS_FIRST) {
                            betterPosters.refresh(force = true)
                        } else {
                            betterPosters.cancelInFlightLookups()
                        }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                }
            }
        }
    }

    /** Trims in-memory caches under OS memory pressure without force-initialising unused repositories. */
    fun trimMemory(aggressive: Boolean) {
        if (searchLazy.isInitialized()) search.trimMemory(aggressive)
        if (stremioSearchLazy.isInitialized()) stremioSearch.trimMemory(aggressive)
        if (unifiedVodSourcesLazy.isInitialized()) unifiedVodSources.trimMemory(aggressive)
        if (betterPostersLazy.isInitialized()) betterPosters.trimMemory(aggressive)
        if (vodPosterFallbackLazy.isInitialized()) vodPosterFallback.trimMemory(aggressive)
        if (vodTrailersLazy.isInitialized()) vodTrailers.trimMemory(aggressive)
        if (homeEpgArtworkLazy.isInitialized()) homeEpgArtwork.trimMemory(aggressive)
    }

    /** Redacted cache entry counts for Send Logs diagnostics (never instantiates lazy repositories). */
    data class CacheDiagnostics(
        val searchIndexEntries: Int,
        val searchVodQueryEntries: Int,
        val stremioAddonEntries: Int,
        val stremioResultEntries: Int,
        val unifiedVodGroups: Int,
        val betterPostersImdb: Int,
        val betterPostersUrls: Int,
        val vodPosterFallback: Int,
        val homeEpgResolutions: Int,
        val homeEpgJsonEntries: Int,
    )

    fun cacheDiagnostics(): CacheDiagnostics {
        val (searchIdx, searchQ) = if (searchLazy.isInitialized()) search.cacheStats() else (0 to 0)
        val (sAddons, sResults) = if (stremioSearchLazy.isInitialized()) stremioSearch.cacheStats() else (0 to 0)
        val unified = if (unifiedVodSourcesLazy.isInitialized()) unifiedVodSources.cacheStats() else 0
        val (bpImdb, bpUrls, _) = if (betterPostersLazy.isInitialized()) betterPosters.cacheStats() else Triple(0, 0, 0)
        val (vpf, _, _) = if (vodPosterFallbackLazy.isInitialized()) vodPosterFallback.cacheStats() else Triple(0, 0, 0)
        val (epgRes, epgJson, _) = if (homeEpgArtworkLazy.isInitialized()) homeEpgArtwork.cacheStats() else Triple(0, 0, 0)
        return CacheDiagnostics(
            searchIndexEntries = searchIdx,
            searchVodQueryEntries = searchQ,
            stremioAddonEntries = sAddons,
            stremioResultEntries = sResults,
            unifiedVodGroups = unified,
            betterPostersImdb = bpImdb,
            betterPostersUrls = bpUrls,
            vodPosterFallback = vpf,
            homeEpgResolutions = epgRes,
            homeEpgJsonEntries = epgJson,
        )
    }

    fun playerDiagnostics(): com.matflixtv.app.player.PlayerDiagnostics? =
        if (player.isInitialized()) playerManager.diagnosticsSummary() else null

    private val unifiedVodSourcesLazy = lazy {
        com.matflixtv.app.data.search.UnifiedVodSourceRegistry().also { registry ->
            background.launch {
                combine(
                    settings.settings.map { it.mergeIptvStremioSearch }.distinctUntilChanged(),
                    db.providerDao().observeAll(),
                ) { merge, providers ->
                    merge to com.matflixtv.app.data.search.unifiedSearchConfigSignature(merge, providers)
                }.distinctUntilChanged().collect { (merge, sig) ->
                    val changed = registry.invalidateForConfig(sig)
                    if (!merge && !changed) registry.clear()
                }
            }
        }
    }
    val unifiedVodSources: com.matflixtv.app.data.search.UnifiedVodSourceRegistry by unifiedVodSourcesLazy

    private val player = lazy {
        PlayerManager(appContext).also { p ->
            // Live pause files a killed app left behind.
            java.io.File(appContext.cacheDir, "timeshift").listFiles()?.let { old -> Thread { old.forEach { it.deleteRecursively() } }.start() }
            p.guard = { retry -> recordings.blocksWatching { main.post(retry) } }
            p.resolveLink = stalkerLinks::resolve
            p.smbSettings = { smbSettings(kotlinx.coroutines.runBlocking { settings.settings.first() }) } // on the player's loader thread
        }
    }
    /** First access must be on the main thread. */
    val playerManager: PlayerManager by player
    /** First access on the main thread, like the player (first played movie or episode). */
    val watchProgress by lazy {
        com.matflixtv.app.player.WatchProgress(
            player = playerManager,
            dao = db.progressDao(),
            scope = background,
            catchUpDao = db.catchUpProgressDao(),
        ) { providerRepository.reportProgress(it) }
    }

    /** Catch-up links for [start]–[stop] on [ch], best first (empty = none). M3U uses the channel's catchup-source; Xtream (or an M3U
     *  marked xc) asks in the server's time zone (the TV's when it doesn't say), on the panel's own clock. Its archive is indexed by its
     *  own guide, so when that guide needs an offset (-60: an hour ahead, a UK provider 7 Dec), the programme is asked for at its time
     *  on that guide; otherwise catch-up played the hour before. */
    suspend fun catchUpLinks(prov: ProviderEntity, ch: com.matflixtv.app.data.db.ChannelEntity, start: Long, stop: Long): List<String> {
        if (prov.type == com.matflixtv.app.data.db.ProviderType.M3U) {
            val own = prov.catchUpOffsetMinutes * 60_000L
            com.matflixtv.app.data.source.m3uCatchUpUrl(ch.streamUrl, ch.catchupSource, start + own, stop + own, System.currentTimeMillis())?.let { return listOf(it) }
            if (ch.catchupSource?.substringBefore('|') != "xc") return emptyList()
        }
        val zone = (sourceFor(prov) as? XtreamSource)?.serverTimeZone() ?: java.util.TimeZone.getDefault()
        val shift = (prov.catchUpOffsetMinutes - (db.epgDao().sources(prov.id).firstOrNull { it.origin == com.matflixtv.app.data.db.ORIGIN_PLAYLIST }?.offsetMinutes ?: 0)) * 60_000L
        if (shift != 0L) android.util.Log.i("CatchUp", "on the panel's clock: ${shift / 60_000} min")
        return com.matflixtv.app.data.source.catchUpUrls(ch.streamUrl, start + shift, stop + shift, zone)
    }

    /** Persists Continue Watching removals without deleting saved playback progress or watched status. */
    val continueWatchingDismissals by lazy { com.matflixtv.app.data.repo.ContinueWatchingDismissals(prefs) }

    /** #67: keeps the TV home screen's Play Next row up to date; started on first use. */
    val watchNext by lazy {
        com.matflixtv.app.home.WatchNext(
            appContext,
            db,
            settings.settings,
            providerRepository.activeProviderId,
            continueWatchingDismissals.dismissed,
        ).also { it.start(background) }
    }

    /** The player is showing a provider stream (read from any thread; false before the player exists). */
    fun isWatching(): Boolean = player.isInitialized() && playerManager.playingUrl.value?.let { !com.matflixtv.app.recording.isRecordingLocation(it) } == true

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** Last known stream limit per playlist (Xtream max_connections), for the player guard. */
    private val limits = java.util.concurrent.ConcurrentHashMap<Long, Int>()
    @Volatile private var activeId: Long? = null

    val recordingScheduler: com.matflixtv.app.recording.RecordingScheduler by lazy {
        com.matflixtv.app.recording.RecordingScheduler(appContext, db.recordingDao(), startNow = { recordings.onStart(it) }) // through the gate, as the alarm would
    }

    val live4kRegistry = com.matflixtv.app.player.Live4kRegistry()

    val recordings: com.matflixtv.app.recording.RecordingRepository by lazy {
        background.launch {
            db.providerDao().all().forEach { p -> p.maxConnections?.let { limits[p.id] = it } }
            providerRepository.activeProviderId.collect { activeId = it }
        }
        com.matflixtv.app.recording.RecordingRepository(
            db, settings = { settings.settings.first() }, arm = recordingScheduler::arm, disarm = recordingScheduler::cancel,
            limitOf = ::refreshLimit, storedLimit = { limits[it] }, activeProviderId = { activeId },
            startService = { com.matflixtv.app.recording.RecordingService.start(appContext, it) },
            stopService = { com.matflixtv.app.recording.RecordingService.stop(appContext, it) },
            stopPlayer = { main.post { if (player.isInitialized()) playerManager.stop() } },
            watching = ::isWatching, scope = background,
            server = com.matflixtv.app.recording.ServerRecorder(db, { p ->
                p.password?.takeIf { it.isNotBlank() }?.let { com.matflixtv.app.data.source.DispatcharrApi(p.url, it, http, json) } }, appContext::getString),
            is4kChannel = { live4kRegistry.is4kLiveChannel(it) },
        )
    }

    /** Series and keyword recordings (#219). */
    val recordRules: com.matflixtv.app.recording.RecordRules by lazy {
        val guide = com.matflixtv.app.data.repo.GuideRepository(db)
        suspend fun strip(providerId: Long) = settings.settings.first().let {
            com.matflixtv.app.data.catalogue.channelStrip(db.providerDao().get(providerId)?.nameStrip, it.removeNameSymbols, it.capitaliseNames) }
        com.matflixtv.app.recording.RecordRules(db, recordings, recordingOn = { settings.settings.first().recordingOn },
            airings = { r ->
                val cats = r.categories
                // The search takes the soonest first and checks whole words after, so a common word needs a high cap.
                search.guide(r.providerId, strip(r.providerId), r.text, System.currentTimeMillis(), cap = 5_000) { id, cat ->
                    (r.anyChannel || id == r.channelId) && (cats.isEmpty() || cat in cats) }
            },
            programmes = { ch, from, to -> guide.programmes(listOf(ch), from, to)[ch.id].orEmpty() },
            nameOf = { ch -> ch.displayName(strip(ch.providerId)) },
            is4kChannel = { live4kRegistry.is4kLiveChannel(it) })
    }

    /** Xtream: asks the provider for the login's stream limit and keeps it; falls back to the last known one. */
    private suspend fun refreshLimit(providerId: Long): Int? {
        val p = db.providerDao().get(providerId) ?: return null
        val source = sourceFor(p) as? XtreamSource ?: return null
        val fresh = source.maxConnections()
        if (fresh != null && fresh != p.maxConnections) db.providerDao().setMaxConnections(providerId, fresh)
        return (fresh ?: p.maxConnections)?.also { limits[providerId] = it }
    }

    /** Where Save to points now; null = USB chosen but no drive is plugged in. */
    fun recordingStore(s: com.matflixtv.app.data.settings.AppSettings): com.matflixtv.app.recording.RecordingStore? = when (s.recordTo) {
        com.matflixtv.app.recording.RecStorage.INTERNAL -> com.matflixtv.app.recording.FileStore(s.recordTo, com.matflixtv.app.recording.internalDir(appContext))
        com.matflixtv.app.recording.RecStorage.USB -> com.matflixtv.app.recording.usbDirs(appContext)
            .let { dirs -> dirs.firstOrNull { it.path == s.recordUsbPath } ?: dirs.firstOrNull() }
            ?.let { com.matflixtv.app.recording.FileStore(s.recordTo, it) }
        com.matflixtv.app.recording.RecStorage.SMB -> com.matflixtv.app.recording.SmbStore(smbSettings(s))
    }

    /** Removes a recording's file wherever it is (box, USB drive or network share). Throws on failure. */
    suspend fun deleteRecordingFile(r: com.matflixtv.app.recording.RecordingEntity) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val loc = r.location ?: return@withContext
        if (loc.startsWith("smb://")) {
            com.matflixtv.app.recording.SmbStore(smbSettings(settings.settings.first())).delete(loc)
        } else {
            val f = java.io.File(loc)
            if (f.exists() && !f.delete()) throw java.io.IOException("Could not delete recording file")
            val info = java.io.File(com.matflixtv.app.recording.infoName(loc))
            if (info.exists()) info.delete()
        }
    }

    fun smbSettings(s: com.matflixtv.app.data.settings.AppSettings) =
        com.matflixtv.app.recording.SmbSettings(s.smbServer.trim(), s.smbShare.trim(), s.smbFolder.trim(), s.smbUser.trim(), s.smbPassword)
}
