package com.matflixtv.app.data.addons

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import com.matflixtv.app.data.db.ProviderDao
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.settings.PosterSource
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.source.CINEMETA
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.data.source.StremioAuth
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Current BetterPosters discovery status for Settings › Appearance › Movies & Series. */
enum class BetterPostersStatus {
    NOT_CONNECTED,
    CHECKING,
    DETECTED,
    NOT_INSTALLED,
}

/** Observable BetterPosters readiness and active configuration fingerprint. */
data class BetterPostersState(
    val source: PosterSource = PosterSource.PLAYLIST_ONLY,
    val status: BetterPostersStatus = BetterPostersStatus.NOT_CONNECTED,
    val configFingerprint: String? = null,
    val generation: Int = 0,
) {
    /** True when BetterPosters should be queried for movie/series posters. */
    val active: Boolean
        get() = source == PosterSource.BETTER_POSTERS_FIRST && status == BetterPostersStatus.DETECTED && configFingerprint != null
}

@Serializable
private data class CachedEntry(
    val value: String? = null,
    val updatedAt: Long = 0L,
)

private const val CACHE_VERSION = 2

@Serializable
private data class PersistedPosterCache(
    val version: Int = CACHE_VERSION,
    val configFingerprint: String? = null,
    val imdb: Map<String, CachedEntry> = emptyMap(),
    val posters: Map<String, CachedEntry> = emptyMap(),
)

/**
 * Discovers the BetterPosters add-on installed in the user's connected Stremio account (or standalone Stremio add-ons)
 * and resolves high-resolution movie/series poster artwork on demand with bounded concurrency, in-flight deduplication,
 * and persistent caching. Never hardcodes personal tokens or URLs, and never alters playlist titles or stream URLs.
 */
class BetterPostersRepository(
    private val cacheDir: File,
    private val providerDao: ProviderDao,
    private val stremioAuth: StremioAuth,
    private val http: OkHttpClient,
    private val settings: SettingsRepository,
    private val json: Json,
    private val scope: CoroutineScope,
    private val cinemetaManifestUrl: String = CINEMETA,
    private val now: () -> Long = System::currentTimeMillis,
    private val discoveryRefreshMs: Long = DISCOVERY_TTL_MS,
    private val discoveryRetryMs: Long = DISCOVERY_RETRY_MS,
    private val sessionManager: com.matflixtv.app.data.source.StremioSessionManager? = null,
    private val allowAddonFallback: suspend () -> Boolean = { true },
) {
    private val cacheFile = File(cacheDir, CACHE_FILE_NAME)
    private val cacheLoaded = CompletableDeferred<Unit>()
    private val discoveryMutex = Mutex()
    private val diskMutex = Mutex()
    private val networkPermits = Semaphore(MAX_CONCURRENT_REQUESTS)
    private val imdbCache = ConcurrentHashMap<String, CachedEntry>()
    private val posterCache = ConcurrentHashMap<String, CachedEntry>()
    private val transientMisses = ConcurrentHashMap<String, Long>()
    private val failedImageUrls = ConcurrentHashMap<String, Long>()

    private class InFlight(val deferred: Deferred<String?>, var waiters: Int = 1)
    private val inFlightLock = Any()
    private val inFlight = HashMap<String, InFlight>()

    @Volatile private var activeAddon: StremioAddon? = null
    @Volatile private var cachedPosterFingerprint: String? = null
    @Volatile private var lastDiscoveryAt: Long = 0L
    @Volatile private var lastDiscoveryFailed: Boolean = false
    @Volatile private var stremioGeneration: Long = 0L
    @Volatile private var lastProviderSig: String = ""
    @Volatile private var latestProviders: List<ProviderEntity> = emptyList()
    @Volatile private var saveJob: Job? = null
    private val periodicLock = Any()
    private var periodicDiscoveryJob: Job? = null
    private var periodicIntervalMs: Long? = null

    private val _state = MutableStateFlow(BetterPostersState())
    val state: StateFlow<BetterPostersState> = _state.asStateFlow()

    private val lookupHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    init {
        scope.launch(Dispatchers.IO) {
            loadDiskCache()
            cacheLoaded.complete(Unit)
        }
        scope.launch {
            combine(
                providerDao.observeAll(),
                settings.settings.map { it.posterSource }.distinctUntilChanged(),
            ) { providers, source ->
                providers to source
            }.collect { (providers, source) ->
                latestProviders = providers
                val prev = _state.value
                val sourceChanged = prev.source != source
                if (sourceChanged) {
                    if (source != PosterSource.BETTER_POSTERS_FIRST) {
                        cancelInFlightLookups()
                    }
                    _state.value = prev.copy(source = source, generation = prev.generation + 1)
                }
                val sig = providerSignature(providers)
                val sigChanged = sig != lastProviderSig
                if (source == PosterSource.BETTER_POSTERS_FIRST) {
                    if (sigChanged) {
                        lastProviderSig = sig
                    }
                    if (sigChanged || sourceChanged || isDiscoveryStale()) {
                        discover(providers, force = sigChanged || activeAddon == null)
                    }
                } else if (sigChanged) {
                    // Playlist Artwork selected: avoid Stremio add-on discovery network requests.
                    lastProviderSig = sig
                    lastDiscoveryAt = 0L
                    if (!hasConnectedStremio(providers)) {
                        applyDiscoveredAddon(null, BetterPostersStatus.NOT_CONNECTED)
                    }
                }
                updatePeriodicDiscovery(providers, source)
            }
        }
    }

    /** Refreshes Stremio add-on discovery (e.g. when opening Settings › Appearance or after Stremio config changes). */
    suspend fun refresh(force: Boolean = false) {
        if (!force && _state.value.source != PosterSource.BETTER_POSTERS_FIRST) return
        if (!force && !isDiscoveryStale()) return
        val providers = runCatching { providerDao.all() }.getOrElse { latestProviders }
        latestProviders = providers
        discover(providers, force = force)
    }

    /** Cancels all active in-flight BetterPosters and Cinemeta lookups when switching back to Playlist Artwork. */
    fun cancelInFlightLookups() {
        val toCancel = synchronized(inFlightLock) {
            val active = inFlight.values.map { it.deferred }
            inFlight.clear()
            active
        }
        toCancel.forEach { it.cancel() }
    }

    /**
     * Invalidates cached BetterPosters poster URLs and cancels in-flight lookups whenever a Stremio
     * account is replaced, removed, reconnected, or its installed add-ons change.
     */
    fun invalidateStremioAddons() {
        stremioGeneration++
        cancelInFlightLookups()
        posterCache.clear()
        transientMisses.clear()
        failedImageUrls.clear()
        lastDiscoveryAt = 0L
        lastDiscoveryFailed = false
    }

    /**
     * Synchronous fast-path for composables: returns a cached valid BetterPosters URL immediately when available,
     * or null if BetterPosters is disabled/unavailable or not yet cached.
     */
    fun cachedPoster(kind: Kind, remoteId: String, name: String, year: Int?): String? {
        val st = _state.value
        if (!st.active) return null
        val addon = activeAddon ?: return null
        val parsed = TitleMatcher.parse(name, year, remoteId)
        val imdbId = parsed.directImdbId ?: lookupCachedImdb(TitleMatcher.matchKey(kind, parsed)) ?: return null
        val posterKey = posterCacheKey(kind, imdbId)
        val entry = posterCache[posterKey] ?: return null
        val url = entry.value ?: return null
        if (now() - entry.updatedAt > POSTER_POSITIVE_TTL_MS) return null
        if (isImageFailed(url)) return null
        if (!TitleMatcher.isValidPosterUrl(url)) return null
        if (!canServe(addon, kind, imdbId)) return null
        return url
    }

    /**
     * Resolves a BetterPosters poster URL on demand for a visible movie or series card.
     * Returns null on any disabled setting, missing add-on, ambiguous match, timeout, HTTP error, or invalid URL,
     * allowing the caller to immediately use the original playlist poster.
     */
    suspend fun resolvePoster(kind: Kind, remoteId: String, name: String, year: Int?): String? {
        cacheLoaded.await()
        val currentState = _state.value
        if (currentState.source != PosterSource.BETTER_POSTERS_FIRST) return null
        if (isDiscoveryStale() && hasConnectedStremio(latestProviders)) {
            discover(latestProviders, force = false)
        }
        val addon = activeAddon ?: return null
        if (!_state.value.active) return null

        val parsed = TitleMatcher.parse(name, year, remoteId)
        if (parsed.directImdbId == null && parsed.normalizedTitle.isEmpty()) return null
        val matchKey = TitleMatcher.matchKey(kind, parsed)

        cachedPoster(kind, remoteId, name, year)?.let { return it }

        val cachedImdb: CacheLookup = parsed.directImdbId?.let { CacheLookup.Hit(it) } ?: readImdbCache(matchKey)
        if (cachedImdb is CacheLookup.Miss) return null
        if (cachedImdb is CacheLookup.Hit) {
            val pk = posterCacheKey(kind, cachedImdb.value)
            when (val p = readPosterCache(pk)) {
                is CacheLookup.Hit -> return if (!isImageFailed(p.value)) p.value else null
                is CacheLookup.Miss -> return null
                CacheLookup.Absent -> Unit
            }
        }
        if (isTransientMiss(matchKey)) return null

        val expectedFingerprint = _state.value.configFingerprint ?: return null
        val flightKey = "$expectedFingerprint|$matchKey"

        val entry = synchronized(inFlightLock) {
            val existing = inFlight[flightKey]
            if (existing != null && existing.deferred.isActive && existing.waiters > 0) {
                existing.waiters++
                existing
            } else {
                if (existing != null) inFlight.remove(flightKey)
                val deferred = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    resolveUncached(addon, expectedFingerprint, kind, parsed, matchKey)
                }
                val created = InFlight(deferred, waiters = 1)
                inFlight[flightKey] = created
                deferred.invokeOnCompletion {
                    synchronized(inFlightLock) {
                        if (inFlight[flightKey] === created) {
                            inFlight.remove(flightKey)
                        }
                    }
                }
                created
            }
        }
        return awaitAndRelease(flightKey, entry)
    }

    /** Records a poster image URL that failed to download/decode so callers fall back immediately. */
    fun markImageFailed(url: String) {
        if (url.isBlank()) return
        failedImageUrls[url] = now()
        pruneFailedImages()
    }

    /**
     * Returns an already-resolved IMDb ID from the local cache (or directly from [remoteId]/[name])
     * without triggering any network request. Used by unified IPTV/Stremio search matching.
     */
    fun cachedImdbId(kind: Kind, remoteId: String, name: String, year: Int?): String? {
        val parsed = TitleMatcher.parse(name, year, remoteId)
        if (parsed.directImdbId != null) return parsed.directImdbId
        val matchKey = TitleMatcher.matchKey(kind, parsed)
        return when (val cached = readImdbCache(matchKey)) {
            is CacheLookup.Hit -> cached.value
            else -> null
        }
    }

    /**
     * Checks whether the currently active BetterPosters add-on exposes a landscape `background`
     * image for [imdbId]. Gracefully returns `null` when BetterPosters is inactive or does not
     * provide landscape/background artwork (never forces a portrait poster into landscape slots).
     */
    suspend fun resolveBackground(kind: Kind, imdbId: String): String? {
        val current = _state.value
        val addon = activeAddon ?: return null
        if (!current.active) return null
        if (!canServe(addon, kind, imdbId)) return null
        val type = stremioType(kind)
        if (!addon.serves("meta", type, imdbId)) return null
        val startStremioGen = stremioGeneration
        val expectedFingerprint = current.configFingerprint
        return try {
            networkPermits.withPermit {
                val root = fetchJson("${addon.base}/meta/$type/${encodePathSegment(imdbId)}.json")
                if (stremioGeneration != startStremioGen || _state.value.configFingerprint != expectedFingerprint) {
                    return@withPermit null
                }
                val meta = (root as? JsonObject)?.get("meta") as? JsonObject
                val bg = (meta?.str("background") ?: (root as? JsonObject)?.str("background"))?.trim()
                bg?.takeIf { TitleMatcher.isValidPosterUrl(it) && !isImageFailed(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    internal fun inFlightCount(): Int = synchronized(inFlightLock) { inFlight.size }

    private suspend fun awaitAndRelease(key: String, entry: InFlight): String? {
        try {
            entry.deferred.start()
            return entry.deferred.await()
        } catch (e: CancellationException) {
            if (coroutineContext.isActive) return null
            throw e
        } finally {
            var cancelJob = false
            synchronized(inFlightLock) {
                entry.waiters--
                if (entry.waiters <= 0) {
                    if (inFlight[key] === entry) inFlight.remove(key)
                    cancelJob = true
                }
            }
            if (cancelJob) entry.deferred.cancel()
        }
    }

    private suspend fun resolveUncached(
        addon: StremioAddon,
        expectedFingerprint: String,
        kind: Kind,
        parsed: ParsedTitle,
        matchKey: String,
    ): String? {
        val imdbId = parsed.directImdbId ?: when (val c = readImdbCache(matchKey)) {
            is CacheLookup.Hit -> c.value
            is CacheLookup.Miss -> return null
            CacheLookup.Absent -> resolveImdbViaCinemeta(kind, parsed, matchKey) ?: return null
        }

        if (!canServe(addon, kind, imdbId)) return null
        val posterKey = posterCacheKey(kind, imdbId)
        when (val p = readPosterCache(posterKey)) {
            is CacheLookup.Hit -> return p.value.takeUnless(::isImageFailed)
            is CacheLookup.Miss -> return null
            CacheLookup.Absent -> Unit
        }
        if (isTransientMiss(posterKey)) return null

        val type = stremioType(kind)
        val startStremioGen = stremioGeneration
        return try {
            val posterUrl = networkPermits.withPermit {
                fetchBetterPoster(addon, kind, type, imdbId)
            }
            if (_state.value.configFingerprint != expectedFingerprint || stremioGeneration != startStremioGen) {
                return null
            }
            if (posterUrl != null && TitleMatcher.isValidPosterUrl(posterUrl) && !isImageFailed(posterUrl)) {
                posterCache[posterKey] = CachedEntry(posterUrl, now())
                scheduleSave()
                posterUrl
            } else {
                posterCache[posterKey] = CachedEntry(null, now())
                scheduleSave()
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            if (e.code == 404) {
                posterCache[posterKey] = CachedEntry(null, now())
                scheduleSave()
            } else {
                warn("BetterPosters (${addon.name}): lookup failed (HTTP ${e.code})")
                transientMisses[posterKey] = now()
            }
            null
        } catch (e: Exception) {
            warn("BetterPosters (${addon.name}): lookup failed (${e.javaClass.simpleName})")
            transientMisses[posterKey] = now()
            null
        }
    }

    private suspend fun resolveImdbViaCinemeta(kind: Kind, parsed: ParsedTitle, matchKey: String): String? {
        val type = stremioType(kind)
        val base = cinemetaManifestUrl.removeSuffix("/manifest.json").trimEnd('/')
        return try {
            var candidates = queryCinemeta(base, type, parsed.cleanTitle)
            var matched = TitleMatcher.pickBestMatch(parsed, kind, candidates)
            if (matched == null && candidates.isEmpty() &&
                parsed.normalizedTitle.isNotBlank() &&
                !parsed.normalizedTitle.equals(parsed.cleanTitle, ignoreCase = true)
            ) {
                candidates = queryCinemeta(base, type, parsed.normalizedTitle)
                matched = TitleMatcher.pickBestMatch(parsed, kind, candidates)
            }
            imdbCache[matchKey] = CachedEntry(matched, now())
            scheduleSave()
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("BetterPosters: Cinemeta search failed (${e.javaClass.simpleName})")
            transientMisses[matchKey] = now()
            null
        }
    }

    private suspend fun queryCinemeta(base: String, type: String, query: String): List<MetaCandidate> {
        // Stremio extra args require literal "search=" (encoding '=' as %3D breaks catalog search routing).
        val searchUrl = "$base/catalog/$type/top/search=${encodePathSegment(query)}.json"
        val root = networkPermits.withPermit { fetchJson(searchUrl) }
        val metas = (root as? JsonObject)?.get("metas") as? JsonArray
        return metas.orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val title = obj.str("name") ?: return@mapNotNull null
            val aliases = (obj["aliases"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { a -> a.isNotBlank() } }
            MetaCandidate(
                id = id,
                type = obj.str("type"),
                name = title,
                year = TitleMatcher.extractYear(obj.str("releaseInfo"), obj.str("year")),
                aliases = aliases,
            )
        }
    }

    private suspend fun fetchBetterPoster(addon: StremioAddon, kind: Kind, type: String, imdbId: String): String? {
        if (addon.serves("meta", type, imdbId)) {
            val root = fetchJson("${addon.base}/meta/$type/${encodePathSegment(imdbId)}.json")
            val meta = (root as? JsonObject)?.get("meta") as? JsonObject
            val poster = (meta?.str("poster") ?: (root as? JsonObject)?.str("poster"))?.trim()
            if (TitleMatcher.isValidPosterUrl(poster)) return poster
            return null
        }
        val searchCat = addon.searchCatalogs.firstOrNull { it.kind == kind } ?: return null
        val root = fetchJson("${addon.base}/catalog/${searchCat.type}/${searchCat.id}/search=${encodePathSegment(imdbId)}.json")
        val metas = (root as? JsonObject)?.get("metas") as? JsonArray ?: return null
        val hit = metas.firstOrNull { (it as? JsonObject)?.str("id").equals(imdbId, ignoreCase = true) } as? JsonObject
        val poster = hit?.str("poster")?.trim()
        return poster?.takeIf { TitleMatcher.isValidPosterUrl(it) }
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    private suspend fun fetchJson(url: String): JsonElement = withTimeout(LOOKUP_TIMEOUT_MS) {
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(url).header("Accept", "application/json").build()
            val call = lookupHttp.newCall(req)
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            if (!cont.isActive) return
                            if (!resp.isSuccessful) {
                                cont.resumeWithException(HttpStatusException(resp.code))
                                return
                            }
                            try {
                                val parsed = json.parseToJsonElement(resp.body?.string().orEmpty())
                                if (cont.isActive) cont.resume(parsed)
                            } catch (t: Throwable) {
                                if (cont.isActive) cont.resumeWithException(t)
                            }
                        }
                    }
                })
            }
        }
    }

    private fun isDiscoveryStale(): Boolean {
        if (lastDiscoveryAt == 0L) return true
        val interval = if (lastDiscoveryFailed) discoveryRetryMs else discoveryRefreshMs
        return now() - lastDiscoveryAt >= interval
    }

    private fun updatePeriodicDiscovery(providers: List<ProviderEntity>, source: PosterSource) {
        val desiredInterval = if (source == PosterSource.BETTER_POSTERS_FIRST && hasConnectedStremio(providers)) {
            (if (lastDiscoveryFailed) discoveryRetryMs else discoveryRefreshMs).coerceAtLeast(10L)
        } else {
            null
        }
        synchronized(periodicLock) {
            if (desiredInterval == null) {
                periodicDiscoveryJob?.cancel()
                periodicDiscoveryJob = null
                periodicIntervalMs = null
                return
            }
            if (periodicDiscoveryJob?.isActive == true && periodicIntervalMs == desiredInterval) return
            periodicDiscoveryJob?.cancel()
            periodicIntervalMs = desiredInterval
            periodicDiscoveryJob = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    val waitMs = (if (lastDiscoveryFailed) discoveryRetryMs else discoveryRefreshMs).coerceAtLeast(10L)
                    delay(waitMs)
                    val p = latestProviders
                    if (_state.value.source == PosterSource.BETTER_POSTERS_FIRST && hasConnectedStremio(p)) {
                        discover(p, force = false)
                    }
                }
            }
        }
    }

    private suspend fun discover(providers: List<ProviderEntity>, force: Boolean) {
        discoveryMutex.withLock {
            cacheLoaded.await()
            if (!force && !isDiscoveryStale()) return
            val stremioProviders = providers.filter {
                it.type == ProviderType.STREMIO && it.enabled && !it.password.isNullOrBlank()
            }
            if (stremioProviders.isEmpty()) {
                lastDiscoveryAt = now()
                lastDiscoveryFailed = false
                applyDiscoveredAddon(null, BetterPostersStatus.NOT_CONNECTED)
                updatePeriodicDiscovery(providers, _state.value.source)
                return
            }

            if (activeAddon == null) {
                _state.value = _state.value.copy(status = BetterPostersStatus.CHECKING)
            }

            val startStremioGen = stremioGeneration
            var found: StremioAddon? = null
            var anySucceeded = false
            var allInvalidated = true
            val fallbackOn = allowAddonFallback()
            sessionManager?.ensureLoaded()
            for (provider in stremioProviders) {
                if (stremioGeneration != startStremioGen) return
                val authKey = provider.password.orEmpty()
                if (authKey.isBlank()) continue
                val session = sessionManager?.captureSession(provider.id, authKey)
                if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) {
                    continue
                }
                if (sessionManager?.isInvalidated(provider.id, authKey) == true) {
                    if (fallbackOn) {
                        val cachedUrls = sessionManager.getCachedAddonUrls(provider.id)
                        if (cachedUrls.isNotEmpty()) {
                            allInvalidated = false
                            val directAddons = runCatching {
                                stremioAuth.addons(com.matflixtv.app.data.source.STREMIO_ADDONS + cachedUrls.joinToString("\n"))
                            }.getOrNull()
                            if (directAddons != null &&
                                stremioGeneration == startStremioGen &&
                                !sessionManager.isStaleSession(provider.id, authKey, session?.generation)
                            ) {
                                if (sessionManager.setFallbackActive(provider.id, true, expectedGeneration = session?.generation)) {
                                    anySucceeded = true
                                    val hit = directAddons.firstOrNull { isBetterPostersAddon(it) && !it.configurationRequired }
                                    if (hit != null) {
                                        found = hit
                                        break
                                    }
                                }
                            }
                        }
                    }
                    continue
                }
                allInvalidated = false
                var recoveredAddons: List<StremioAddon>? = null
                val addons = try {
                    val loaded = stremioAuth.addons(authKey)
                    val accepted = if (com.matflixtv.app.data.source.addonUrls(authKey) == null) {
                        sessionManager?.recordAuthSuccess(
                            providerId = provider.id,
                            authKey = authKey,
                            addons = loaded,
                            expectedGeneration = session?.generation,
                        ) ?: true
                    } else {
                        sessionManager?.isStaleSession(provider.id, authKey, session?.generation) != true
                    }
                    if (accepted && stremioGeneration == startStremioGen && sessionManager?.isStaleSession(provider.id, authKey, session?.generation) != true) {
                        loaded
                    } else {
                        null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val outcome = sessionManager?.confirmAndReportError(
                        providerId = provider.id,
                        providerName = provider.name,
                        authKey = authKey,
                        operation = "addonCollectionGet",
                        error = e,
                        userInitiated = false,
                        fallbackAllowed = fallbackOn,
                        expectedGeneration = session?.generation,
                        allowBackgroundPrompt = false,
                        confirmAuth = { key -> stremioAuth.userIdentity(key) },
                    )
                    if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN) {
                        null
                    } else if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                        val freshKey = providerDao.get(provider.id)?.password?.takeIf { it.isNotBlank() }
                        if (freshKey != null) {
                            val newSession = sessionManager.captureSession(provider.id, freshKey)
                            val retried = runCatching { stremioAuth.addons(freshKey) }.getOrNull()
                            if (retried != null) {
                                val accepted = if (com.matflixtv.app.data.source.addonUrls(freshKey) == null) {
                                    sessionManager.recordAuthSuccess(
                                        providerId = provider.id,
                                        authKey = freshKey,
                                        addons = retried,
                                        expectedGeneration = newSession.generation,
                                    )
                                } else {
                                    !sessionManager.isStaleSession(provider.id, freshKey, newSession.generation)
                                }
                                if (accepted && !sessionManager.isStaleSession(provider.id, freshKey, newSession.generation)) {
                                    recoveredAddons = retried
                                }
                            }
                        }
                        null
                    } else if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.CONFIRMED_EXPIRED) {
                        warn("BetterPosters: Stremio session expired for provider=${provider.id}; fallback=$fallbackOn")
                        if (fallbackOn &&
                            stremioGeneration == startStremioGen &&
                            !sessionManager.isStaleSession(provider.id, authKey, session?.generation)
                        ) {
                            val cachedUrls = sessionManager.getCachedAddonUrls(provider.id)
                            if (cachedUrls.isNotEmpty()) {
                                val fallbackLoaded = runCatching {
                                    stremioAuth.addons(com.matflixtv.app.data.source.STREMIO_ADDONS + cachedUrls.joinToString("\n"))
                                }.getOrNull()
                                if (fallbackLoaded != null &&
                                    stremioGeneration == startStremioGen &&
                                    !sessionManager.isStaleSession(provider.id, authKey, session?.generation) &&
                                    sessionManager.setFallbackActive(provider.id, true, expectedGeneration = session?.generation)
                                ) {
                                    fallbackLoaded
                                } else null
                            } else null
                        } else null
                    } else {
                        warn("BetterPosters: Stremio add-on discovery failed (${e.javaClass.simpleName})")
                        null
                    }
                }
                val resolvedAddons = recoveredAddons ?: addons?.takeIf {
                    stremioGeneration == startStremioGen &&
                        sessionManager?.isStaleSession(provider.id, authKey, session?.generation) != true
                }
                if (resolvedAddons != null) {
                    anySucceeded = true
                    val hit = resolvedAddons.firstOrNull { isBetterPostersAddon(it) && !it.configurationRequired }
                    if (hit != null) {
                        found = hit
                        break
                    }
                }
            }

            if (stremioGeneration != startStremioGen) return
            lastDiscoveryAt = now()
            val allStillInvalid = stremioProviders.all { p ->
                val k = p.password.orEmpty()
                k.isBlank() || (sessionManager?.isInvalidated(p.id, k) == true && !fallbackOn)
            }
            when {
                found != null -> {
                    lastDiscoveryFailed = false
                    applyDiscoveredAddon(found, BetterPostersStatus.DETECTED)
                }
                anySucceeded -> {
                    lastDiscoveryFailed = false
                    applyDiscoveredAddon(null, BetterPostersStatus.NOT_INSTALLED)
                }
                allInvalidated || allStillInvalid -> {
                    // All Stremio sessions are invalidated: clear active add-on and stop retrying until reconnect.
                    lastDiscoveryFailed = false
                    applyDiscoveredAddon(null, BetterPostersStatus.NOT_CONNECTED)
                    periodicDiscoveryJob?.cancel()
                    periodicDiscoveryJob = null
                    return
                }
                else -> {
                    // Network error while checking Stremio: preserve last known good add-on if we had one, else NOT_INSTALLED.
                    lastDiscoveryFailed = true
                    if (activeAddon == null) {
                        applyDiscoveredAddon(null, BetterPostersStatus.NOT_INSTALLED)
                    }
                }
            }
            updatePeriodicDiscovery(providers, _state.value.source)
        }
    }

    /** Releases transient and excess in-memory poster entries under system memory pressure. */
    fun trimMemory(aggressive: Boolean = false) {
        transientMisses.clear()
        failedImageUrls.clear()
        if (aggressive) {
            if (posterCache.size > 200) posterCache.clear()
            if (imdbCache.size > 200) imdbCache.clear()
        }
    }

    /** Redacted cache counts for diagnostics: (imdbEntries, posterEntries, transientMisses). */
    fun cacheStats(): Triple<Int, Int, Int> = Triple(imdbCache.size, posterCache.size, transientMisses.size)

    private fun applyDiscoveredAddon(addon: StremioAddon?, status: BetterPostersStatus) {
        val newFp = addon?.let(::fingerprintOf)
        val prevFp = cachedPosterFingerprint ?: _state.value.configFingerprint
        val changed = newFp != prevFp
        activeAddon = addon
        if (changed && newFp != null) {
            // BetterPosters config or version changed: invalidate cached poster URLs (keep IMDb matches).
            posterCache.clear()
            transientMisses.clear()
            failedImageUrls.clear()
            cachedPosterFingerprint = newFp
            scheduleSave()
        } else if (newFp == null) {
            transientMisses.clear()
        }
        val prev = _state.value
        val bump = prev.status != status || prev.configFingerprint != newFp
        _state.value = prev.copy(
            status = status,
            configFingerprint = newFp,
            generation = if (bump) prev.generation + 1 else prev.generation,
        )
    }

    private fun canServe(addon: StremioAddon, kind: Kind, imdbId: String): Boolean {
        val type = stremioType(kind)
        return addon.serves("meta", type, imdbId) || addon.searchCatalogs.any { it.kind == kind }
    }

    private sealed interface CacheLookup {
        data class Hit(val value: String) : CacheLookup
        data object Miss : CacheLookup
        data object Absent : CacheLookup
    }

    private fun lookupCachedImdb(matchKey: String): String? =
        (readImdbCache(matchKey) as? CacheLookup.Hit)?.value

    private fun readImdbCache(matchKey: String): CacheLookup {
        val e = imdbCache[matchKey] ?: return CacheLookup.Absent
        val age = now() - e.updatedAt
        return if (e.value != null) {
            if (age <= IMDB_POSITIVE_TTL_MS) CacheLookup.Hit(e.value) else CacheLookup.Absent
        } else {
            if (age <= IMDB_NEGATIVE_TTL_MS) CacheLookup.Miss else CacheLookup.Absent
        }
    }

    private fun readPosterCache(posterKey: String): CacheLookup {
        val e = posterCache[posterKey] ?: return CacheLookup.Absent
        val age = now() - e.updatedAt
        return if (e.value != null) {
            if (age <= POSTER_POSITIVE_TTL_MS) CacheLookup.Hit(e.value) else CacheLookup.Absent
        } else {
            if (age <= POSTER_NEGATIVE_TTL_MS) CacheLookup.Miss else CacheLookup.Absent
        }
    }

    private fun isTransientMiss(key: String): Boolean {
        val ts = transientMisses[key] ?: return false
        if (now() - ts <= TRANSIENT_MISS_TTL_MS) return true
        transientMisses.remove(key, ts)
        return false
    }

    private fun isImageFailed(url: String): Boolean {
        val ts = failedImageUrls[url] ?: return false
        if (now() - ts <= IMAGE_FAILURE_TTL_MS) return true
        failedImageUrls.remove(url, ts)
        return false
    }

    private fun pruneFailedImages() {
        if (failedImageUrls.size <= 256) return
        val cutoff = now() - IMAGE_FAILURE_TTL_MS
        failedImageUrls.entries.removeIf { it.value < cutoff }
    }

    private fun loadDiskCache() {
        if (!cacheFile.isFile) return
        runCatching {
            val persisted = json.decodeFromString(PersistedPosterCache.serializer(), cacheFile.readText())
            // Discard stale v1 caches that may contain 7-day negative IMDb misses from the pre-fix URL encoding.
            if (persisted.version != CACHE_VERSION) return
            val t = now()
            persisted.imdb.forEach { (k, v) ->
                val ttl = if (v.value != null) IMDB_POSITIVE_TTL_MS else IMDB_NEGATIVE_TTL_MS
                if (t - v.updatedAt <= ttl) imdbCache[k] = v
            }
            persisted.posters.forEach { (k, v) ->
                val ttl = if (v.value != null) POSTER_POSITIVE_TTL_MS else POSTER_NEGATIVE_TTL_MS
                if (t - v.updatedAt <= ttl && (v.value == null || TitleMatcher.isValidPosterUrl(v.value))) {
                    posterCache[k] = v
                }
            }
            if (!persisted.configFingerprint.isNullOrBlank()) {
                cachedPosterFingerprint = persisted.configFingerprint
                _state.value = _state.value.copy(configFingerprint = persisted.configFingerprint)
            }
        }.onFailure {
            warn("BetterPosters: cache read failed (${it.javaClass.simpleName})")
        }
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch(Dispatchers.IO) {
            delay(SAVE_DEBOUNCE_MS)
            flushDiskCache()
        }
    }

    /** Persists the in-memory cache immediately (also useful in tests). */
    suspend fun flushDiskCache() {
        withContext(Dispatchers.IO) {
            diskMutex.withLock {
                runCatching {
                    cacheDir.mkdirs()
                    val t = now()
                    val boundedImdb = imdbCache.entries
                        .filter { (_, v) -> t - v.updatedAt <= if (v.value != null) IMDB_POSITIVE_TTL_MS else IMDB_NEGATIVE_TTL_MS }
                        .sortedByDescending { it.value.updatedAt }
                        .take(MAX_CACHE_ENTRIES)
                        .associate { it.key to it.value }
                    val boundedPosters = posterCache.entries
                        .filter { (_, v) -> t - v.updatedAt <= if (v.value != null) POSTER_POSITIVE_TTL_MS else POSTER_NEGATIVE_TTL_MS }
                        .sortedByDescending { it.value.updatedAt }
                        .take(MAX_CACHE_ENTRIES)
                        .associate { it.key to it.value }
                    val payload = PersistedPosterCache(
                        configFingerprint = cachedPosterFingerprint ?: _state.value.configFingerprint,
                        imdb = boundedImdb,
                        posters = boundedPosters,
                    )
                    val tmp = File(cacheDir, "$CACHE_FILE_NAME.tmp")
                    tmp.writeText(json.encodeToString(PersistedPosterCache.serializer(), payload))
                    if (!tmp.renameTo(cacheFile)) {
                        tmp.copyTo(cacheFile, overwrite = true)
                        tmp.delete()
                    }
                }.onFailure {
                    warn("BetterPosters: cache write failed (${it.javaClass.simpleName})")
                }
            }
        }
    }

    private fun warn(msg: String) {
        runCatching { Log.w("BetterPosters", msg) }
    }

    companion object {
        private const val CACHE_FILE_NAME = "better_posters_cache.json"
        private const val MAX_CONCURRENT_REQUESTS = 4
        private const val MAX_CACHE_ENTRIES = 4_000
        private const val SAVE_DEBOUNCE_MS = 1_500L
        private const val LOOKUP_TIMEOUT_MS = 5_000L
        private const val DISCOVERY_TTL_MS = 15L * 60 * 1000
        private const val DISCOVERY_RETRY_MS = 2L * 60 * 1000
        private const val IMDB_POSITIVE_TTL_MS = 30L * 24 * 3600 * 1000
        private const val IMDB_NEGATIVE_TTL_MS = 7L * 24 * 3600 * 1000
        private const val POSTER_POSITIVE_TTL_MS = 7L * 24 * 3600 * 1000
        private const val POSTER_NEGATIVE_TTL_MS = 24L * 3600 * 1000
        private const val TRANSIENT_MISS_TTL_MS = 5L * 60 * 1000
        private const val IMAGE_FAILURE_TTL_MS = 15L * 60 * 1000

        private fun stremioType(kind: Kind): String = if (kind == Kind.MOVIE) "movie" else "series"
        private fun posterCacheKey(kind: Kind, imdbId: String): String = "${stremioType(kind)}:${imdbId.lowercase()}"
        private fun encodePathSegment(raw: String): String =
            URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

        private fun JsonObject.str(key: String): String? =
            (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

        private fun hasConnectedStremio(providers: List<ProviderEntity>): Boolean =
            providers.any { it.type == ProviderType.STREMIO && it.enabled && !it.password.isNullOrBlank() }

        /** Identifies a BetterPosters add-on by manifest ID, display name, or host without exposing personal config URLs. */
        fun isBetterPostersAddon(addon: StremioAddon): Boolean {
            val id = addon.id.lowercase()
            val name = addon.name.lowercase()
            val host = addon.manifestUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
            return "betterposters" in id ||
                "better-posters" in id ||
                "better_posters" in id ||
                "btttr" in id ||
                "betterposters" in name ||
                "better posters" in name ||
                "better-posters" in name ||
                host == "btttr.cc" ||
                host.endsWith(".btttr.cc") ||
                "betterposters" in host
        }

        /** One-way SHA-256 fingerprint of the configured BetterPosters manifest URL + version (never leaks tokens). */
        fun fingerprintOf(addon: StremioAddon): String = sha256("${addon.manifestUrl}|${addon.version}|${addon.id}")

        private fun providerSignature(providers: List<ProviderEntity>): String =
            providers
                .filter { it.type == ProviderType.STREMIO }
                .sortedBy { it.id }
                .joinToString(";") { "${it.id}:${it.enabled}:${sha256(it.password.orEmpty())}" }

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
