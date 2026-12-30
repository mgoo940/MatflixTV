package com.matflixtv.app.data.search

import android.util.Log
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.CINEMETA
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.data.source.StremioCatalog
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.item
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class StremioSearchResults(
    val movies: Section<VodItem> = Section(emptyList(), 0),
    val series: Section<VodItem> = Section(emptyList(), 0),
) {
    companion object {
        val EMPTY = StremioSearchResults()
    }
}

internal data class StremioSearchHit(
    val providerId: Long,
    val kind: Kind,
    val remoteId: String,
    val imdbId: String?,
    val name: String,
    val poster: String?,
    val year: Int?,
    val rating: Double?,
)

private val IMDB_ID_REGEX = Regex("""^(tt\d+)""", RegexOption.IGNORE_CASE)

/** Minimum trimmed query length required before firing remote Stremio catalogue search requests. */
internal const val STREMIO_SEARCH_MIN_CHARS = 3

/** Debounce interval before firing remote Stremio catalogue search requests. */
internal const val STREMIO_SEARCH_DEBOUNCE_MS = 500L

/** Deterministic negative transient id for unimported remote Stremio titles (never collides with Room ids or pseudo-category ids). */
internal fun transientStremioId(providerId: Long, kind: Kind, remoteId: String): Long {
    var hash = 1125899906842597L
    val key = "$providerId:${kind.name}:${remoteId.trim().lowercase(Locale.ROOT)}"
    for (ch in key) {
        hash = 31L * hash + ch.code.toLong()
    }
    val positive = (hash and 0x7FFF_FFFF_FFFF_FFFFL) % 1_000_000_000L + 100_000L
    return -positive
}

/** Encodes a search query as a single Stremio catalog path segment (`search=<encoded>.json`). */
internal fun encodeStremioSearchSegment(query: String): String =
    URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")

/** Normalizes an IMDb identifier such as `"tt0133093"` or `"TT0133093:1:1"` to `"tt0133093"`. */
internal fun extractImdbId(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return IMDB_ID_REGEX.find(trimmed)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
}

/**
 * Normalizes and validates a poster URL string from a playlist or Stremio catalogue response.
 * Upgrades protocol-relative (`//host/path`) URLs to `https://` and rejects blank, placeholder,
 * or malformed URLs so downstream artwork fallbacks trigger cleanly.
 */
fun normalizePosterUrl(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val normalized = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    return normalized.takeIf { com.matflixtv.app.data.addons.TitleMatcher.isValidPosterUrl(it) }
}

/**
 * Computes a stable deduplication key for a Stremio search result across Cinemeta and installed add-ons.
 * Prioritises IMDb IDs, then other stable metadata IDs, falling back to normalised title + year.
 */
internal fun stremioDedupKey(hit: StremioSearchHit): String {
    val imdb = extractImdbId(hit.imdbId) ?: extractImdbId(hit.remoteId)
    if (imdb != null) return "${hit.kind.name}:imdb:$imdb"
    val stableId = hit.remoteId.trim().lowercase(Locale.ROOT)
    if (stableId.isNotEmpty()) return "${hit.kind.name}:id:$stableId"
    val normName = hit.name.trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")
    return "${hit.kind.name}:name:$normName:${hit.year ?: 0}"
}

/**
 * Deduplicates Stremio hits while preserving order of first appearance, preferring IMDb `tt...` remote IDs
 * and filling any missing artwork/year/rating fields from duplicate entries.
 */
internal fun deduplicateStremioHits(hits: List<StremioSearchHit>): List<StremioSearchHit> {
    val merged = LinkedHashMap<String, StremioSearchHit>(hits.size)
    for (hit in hits) {
        val key = stremioDedupKey(hit)
        val existing = merged[key]
        if (existing == null) {
            merged[key] = hit
        } else {
            val preferIncomingId = extractImdbId(existing.remoteId) == null && extractImdbId(hit.remoteId) != null
            val canonicalRemoteId = if (preferIncomingId) hit.remoteId else existing.remoteId
            val canonicalImdb = existing.imdbId ?: hit.imdbId ?: extractImdbId(canonicalRemoteId)
            merged[key] = existing.copy(
                remoteId = canonicalRemoteId,
                imdbId = canonicalImdb,
                poster = existing.poster?.takeIf { it.isNotBlank() } ?: hit.poster?.takeIf { it.isNotBlank() },
                year = existing.year ?: hit.year,
                rating = existing.rating ?: hit.rating,
            )
        }
    }
    return merged.values.toList()
}

/** Returns linked, enabled Stremio providers eligible for live global search. */
internal fun activeStremioProviders(providers: List<ProviderEntity>, activeProviderId: Long?): List<ProviderEntity> =
    providers.filter { p ->
        p.type == ProviderType.STREMIO &&
            !p.password.isNullOrBlank() &&
            (p.id == activeProviderId || p.enabled) &&
            (p.loads(Kind.MOVIE) || p.loads(Kind.SERIES))
    }

/**
 * Live remote search across Cinemeta and compatible installed Stremio add-ons that advertise movie or
 * series catalogue search support. Results are never persisted wholesale to Room and never trigger a
 * full catalogue refresh.
 */
class StremioSearchRepository(
    private val db: AppDatabase,
    private val auth: StremioAuth,
    http: OkHttpClient,
    private val json: Json,
    private val cinemetaManifestUrl: String = CINEMETA,
    private val now: () -> Long = System::currentTimeMillis,
    private val resultCacheTtlMs: Long = 2 * 60_000L,
    private val addonCacheTtlMs: Long = 5 * 60_000L,
    maxConcurrentRequests: Int = 4,
    private val sessionManager: com.matflixtv.app.data.source.StremioSessionManager? = null,
    private val allowAddonFallback: suspend () -> Boolean = { true },
) {
    private val searchHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val semaphore = Semaphore(maxConcurrentRequests.coerceAtLeast(1))
    private val inFlightSearches = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<StremioSearchResults>>()

    private data class CachedAddons(val addons: List<StremioAddon>, val fetchedAt: Long)
    private data class CachedResult(val results: StremioSearchResults, val fetchedAt: Long)

    private val cacheLock = Any()
    private var cacheGeneration = 0L
    private val addonCache = LinkedHashMap<String, CachedAddons>(8, 0.75f, true)
    private val resultCache = object : LinkedHashMap<String, CachedResult>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedResult>?): Boolean = size > 32
    }

    /** Clears all in-memory search and add-on manifest caches and cancels stale in-flight searches. */
    fun clearCache() {
        synchronized(cacheLock) {
            cacheGeneration++
            addonCache.clear()
            resultCache.clear()
        }
        val active = inFlightSearches.values.toList()
        inFlightSearches.clear()
        active.forEach { it.cancel() }
    }

    /** Releases memory under system memory pressure. */
    fun trimMemory(aggressive: Boolean = false) {
        synchronized(cacheLock) {
            resultCache.clear()
            if (aggressive) addonCache.clear()
        }
    }

    /** Redacted cache entry counts for diagnostics. */
    fun cacheStats(): Pair<Int, Int> = synchronized(cacheLock) { addonCache.size to resultCache.size }

    /**
     * Queries Cinemeta and compatible installed search add-ons for every active linked Stremio provider.
     * [kinds] restricts both queried catalogues and returned sections (e.g. `setOf(Kind.MOVIE)` for
     * Search All Movies, `setOf(Kind.SERIES)` for Search All Series, or both for Global Search).
     * Returns [StremioSearchResults.EMPTY] when no Stremio provider is linked/enabled or [query] has fewer
     * than [STREMIO_SEARCH_MIN_CHARS] trimmed characters.
     */
    suspend fun search(
        query: String,
        activeProviderId: Long?,
        cap: Int = 50,
        kinds: Set<Kind> = ALL_VOD_KINDS,
    ): StremioSearchResults {
        val trimmed = query.trim()
        val effectiveKinds = kinds.filter { it == Kind.MOVIE || it == Kind.SERIES }.toSet()
        if (trimmed.length < STREMIO_SEARCH_MIN_CHARS || effectiveKinds.isEmpty()) return StremioSearchResults.EMPTY

        val providers = activeStremioProviders(db.providerDao().all(), activeProviderId)
            .filter { p -> effectiveKinds.any { k -> p.loads(k) } }
        if (providers.isEmpty()) {
            if (effectiveKinds == ALL_VOD_KINDS) clearCache()
            return StremioSearchResults.EMPTY
        }

        val fingerprint = providers.joinToString("|") { "${it.id}:${it.contentOff}:${it.password.hashCode()}" }
        val kindsKey = effectiveKinds.map { it.name }.sorted().joinToString(",")
        val cacheKey = "$fingerprint::$kindsKey::${trimmed.lowercase(Locale.ROOT)}::$cap"
        val tNow = now()
        val startCacheGen = synchronized(cacheLock) {
            resultCache[cacheKey]?.takeIf { tNow - it.fetchedAt <= resultCacheTtlMs }?.let { return it.results }
            cacheGeneration
        }

        val candidate = kotlinx.coroutines.CompletableDeferred<StremioSearchResults>()
        val existing = inFlightSearches.putIfAbsent(cacheKey, candidate)
        if (existing != null) return existing.await()

        return try {
            val encoded = encodeStremioSearchSegment(trimmed)
            val autoRecovered = java.util.concurrent.atomic.AtomicBoolean(false)
            val rawHits = coroutineScope {
                providers.map { provider ->
                    async { searchProvider(provider, encoded, effectiveKinds, autoRecovered) }
                }.awaitAll().flatten()
            }

            val dedupedMovies = if (Kind.MOVIE in effectiveKinds) {
                deduplicateStremioHits(rawHits.filter { it.kind == Kind.MOVIE })
            } else {
                emptyList()
            }
            val dedupedSeries = if (Kind.SERIES in effectiveKinds) {
                deduplicateStremioHits(rawHits.filter { it.kind == Kind.SERIES })
            } else {
                emptyList()
            }

            val movieItems = if (dedupedMovies.isNotEmpty()) toVodItems(Kind.MOVIE, dedupedMovies.take(cap)) else emptyList()
            val seriesItems = if (dedupedSeries.isNotEmpty()) toVodItems(Kind.SERIES, dedupedSeries.take(cap)) else emptyList()
            val results = StremioSearchResults(
                movies = Section(movieItems, dedupedMovies.size),
                series = Section(seriesItems, dedupedSeries.size),
            )

            val stillCurrent = synchronized(cacheLock) {
                if (cacheGeneration == startCacheGen) {
                    resultCache[cacheKey] = CachedResult(results, now())
                    true
                } else {
                    false
                }
            }
            val finalResults = if (stillCurrent || autoRecovered.get()) results else StremioSearchResults.EMPTY
            candidate.complete(finalResults)
            finalResults
        } catch (t: Throwable) {
            candidate.completeExceptionally(t)
            throw t
        } finally {
            inFlightSearches.remove(cacheKey, candidate)
        }
    }

    private suspend fun searchProvider(
        provider: ProviderEntity,
        encodedQuery: String,
        kinds: Set<Kind>,
        autoRecovered: java.util.concurrent.atomic.AtomicBoolean,
    ): List<StremioSearchHit> {
        val authKey = provider.password?.takeIf { it.isNotBlank() } ?: return emptyList()
        val wantMovie = Kind.MOVIE in kinds && provider.loads(Kind.MOVIE)
        val wantSeries = Kind.SERIES in kinds && provider.loads(Kind.SERIES)
        if (!wantMovie && !wantSeries) return emptyList()

        sessionManager?.ensureLoaded()
        val initialSession = sessionManager?.captureSession(provider.id, authKey)
        if (sessionManager?.isStaleSession(provider.id, authKey, initialSession?.generation) == true) {
            return emptyList()
        }

        val addons = loadSearchAddons(provider, authKey, initialSession, autoRecovered)
        if (addons.isEmpty()) return emptyList()

        val activeKey = if (autoRecovered.get()) {
            db.providerDao().get(provider.id)?.password?.takeIf { it.isNotBlank() } ?: authKey
        } else {
            authKey
        }
        val activeSession = if (autoRecovered.get()) {
            sessionManager?.captureSession(provider.id, activeKey)
        } else {
            initialSession
        }

        val targets = buildSearchTargets(addons, wantMovie, wantSeries)
        if (targets.isEmpty()) return emptyList()

        val hits = coroutineScope {
            targets.map { (addon, catalog) ->
                async {
                    semaphore.withPermit {
                        queryCatalog(provider.id, addon, catalog, encodedQuery)
                    }
                }
            }.awaitAll().flatten()
        }
        if (sessionManager?.isStaleSession(provider.id, activeKey, activeSession?.generation) == true) {
            return emptyList()
        }
        return hits
    }

    private suspend fun loadSearchAddons(
        provider: ProviderEntity,
        authKey: String,
        capturedSession: com.matflixtv.app.data.source.StremioSessionHandle? = null,
        autoRecovered: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): List<StremioAddon> {
        sessionManager?.ensureLoaded()
        val session = capturedSession ?: sessionManager?.captureSession(provider.id, authKey)
        if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) {
            return emptyList()
        }
        val fallbackOn = allowAddonFallback()
        val invalidated = sessionManager?.isInvalidated(provider.id, authKey) == true
        val cacheKey = if (invalidated && fallbackOn) "${provider.id}:fallback" else authKey
        val tNow = now()
        val startCacheGen = synchronized(cacheLock) {
            addonCache[cacheKey]?.takeIf { tNow - it.fetchedAt <= addonCacheTtlMs }?.let { return it.addons }
            cacheGeneration
        }
        if (invalidated) {
            if (!fallbackOn) return emptyList()
            val cachedUrls = sessionManager?.getCachedAddonUrls(provider.id).orEmpty()
            if (cachedUrls.isEmpty()) return emptyList()
            val directLoaded = runCatching {
                auth.addons(com.matflixtv.app.data.source.STREMIO_ADDONS + cachedUrls.joinToString("\n"))
            }.getOrDefault(emptyList())
            if (directLoaded.isEmpty()) return emptyList()
            if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) return emptyList()
            val applied = sessionManager?.setFallbackActive(provider.id, true, expectedGeneration = session?.generation) ?: true
            if (!applied) return emptyList()
            val withCinemeta = ensureCinemetaSearchAddon(directLoaded)
            if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) return emptyList()
            synchronized(cacheLock) {
                if (cacheGeneration == startCacheGen) addonCache[cacheKey] = CachedAddons(withCinemeta, now())
            }
            return withCinemeta
        }
        var fetchSucceeded = false
        val installed = try {
            val loaded = auth.addons(authKey)
            fetchSucceeded = true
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
            if (!accepted || sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) {
                return emptyList()
            }
            loaded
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
                confirmAuth = { key -> auth.userIdentity(key) },
            )
            if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN) {
                return emptyList()
            }
            if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                autoRecovered?.set(true)
                val freshKey = db.providerDao().get(provider.id)?.password?.takeIf { it.isNotBlank() } ?: return emptyList()
                val newSession = sessionManager.captureSession(provider.id, freshKey)
                val postRecoveryCacheGen = synchronized(cacheLock) { cacheGeneration }
                val retried = try {
                    auth.addons(freshKey)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return emptyList()
                }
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
                if (!accepted || sessionManager.isStaleSession(provider.id, freshKey, newSession.generation)) {
                    return emptyList()
                }
                val withCinemeta = ensureCinemetaSearchAddon(retried)
                if (sessionManager.isStaleSession(provider.id, freshKey, newSession.generation)) {
                    return emptyList()
                }
                synchronized(cacheLock) {
                    if (cacheGeneration == postRecoveryCacheGen && withCinemeta.isNotEmpty()) {
                        addonCache[freshKey] = CachedAddons(withCinemeta, now())
                    }
                }
                return withCinemeta
            }
            if (outcome == com.matflixtv.app.data.source.StremioAuthConfirmOutcome.CONFIRMED_EXPIRED) {
                synchronized(cacheLock) { addonCache.remove(authKey) }
                if (fallbackOn) {
                    val cachedUrls = sessionManager?.getCachedAddonUrls(provider.id).orEmpty()
                    if (cachedUrls.isNotEmpty()) {
                        val fallbackAddons = runCatching {
                            auth.addons(com.matflixtv.app.data.source.STREMIO_ADDONS + cachedUrls.joinToString("\n"))
                        }.getOrDefault(emptyList())
                        if (fallbackAddons.isNotEmpty() && sessionManager?.isStaleSession(provider.id, authKey, session?.generation) != true) {
                            val applied = sessionManager?.setFallbackActive(provider.id, true, expectedGeneration = session?.generation) ?: true
                            if (!applied) return emptyList()
                            val withCinemeta = ensureCinemetaSearchAddon(fallbackAddons)
                            if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) return emptyList()
                            synchronized(cacheLock) {
                                if (cacheGeneration == startCacheGen) addonCache["${provider.id}:fallback"] = CachedAddons(withCinemeta, now())
                            }
                            return withCinemeta
                        }
                    }
                }
                return emptyList()
            }
            runCatching { Log.w(TAG, "Failed to load Stremio add-ons for search (${e.javaClass.simpleName})") }
            emptyList()
        }
        if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) {
            return emptyList()
        }
        val withCinemeta = ensureCinemetaSearchAddon(installed)
        if (sessionManager?.isStaleSession(provider.id, authKey, session?.generation) == true) {
            return emptyList()
        }
        if (fetchSucceeded && withCinemeta.isNotEmpty()) {
            synchronized(cacheLock) {
                if (cacheGeneration == startCacheGen) addonCache[authKey] = CachedAddons(withCinemeta, now())
            }
        }
        return withCinemeta
    }

    private suspend fun ensureCinemetaSearchAddon(installed: List<StremioAddon>): List<StremioAddon> {
        val cinemetaBase = cinemetaManifestUrl.removeSuffix("/manifest.json").trimEnd('/')
        val hasCinemeta = installed.any {
            it.id.contains("cinemeta", ignoreCase = true) ||
                it.base.equals(cinemetaBase, ignoreCase = true)
        }
        val full = if (hasCinemeta) {
            installed
        } else {
            val cm = try {
                fetchAddonManifest(cinemetaManifestUrl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Cinemeta manifest fallback failed: ${e.message}")
                null
            }
            if (cm != null) listOf(cm) + installed else installed
        }
        // Prioritise Cinemeta first so canonical IMDb metadata leads deduplication.
        val (cinemeta, others) = full.partition {
            it.id.contains("cinemeta", ignoreCase = true) || it.base.equals(cinemetaBase, ignoreCase = true)
        }
        return cinemeta + others
    }

    private suspend fun fetchAddonManifest(url: String): StremioAddon? {
        val element = getJson(url)
        val addon = StremioAddon.of(url, element)
        return addon.takeIf { it.id.isNotEmpty() }
    }

    private fun buildSearchTargets(
        addons: List<StremioAddon>,
        wantMovie: Boolean,
        wantSeries: Boolean,
    ): List<Pair<StremioAddon, StremioCatalog>> {
        val seen = HashSet<String>()
        val targets = ArrayList<Pair<StremioAddon, StremioCatalog>>()
        for (addon in addons) {
            if (addon.configurationRequired) continue
            for (cat in addon.searchCatalogs) {
                val wanted = (cat.kind == Kind.MOVIE && wantMovie) || (cat.kind == Kind.SERIES && wantSeries)
                if (!wanted) continue
                val key = "${addon.base.lowercase(Locale.ROOT)}|${cat.type}|${cat.id}"
                if (seen.add(key)) {
                    targets += addon to cat
                }
            }
        }
        return targets
    }

    private suspend fun queryCatalog(
        providerId: Long,
        addon: StremioAddon,
        catalog: StremioCatalog,
        encodedQuery: String,
    ): List<StremioSearchHit> {
        val url = "${addon.base}/catalog/${catalog.type}/${catalog.id}/search=$encodedQuery.json"
        return try {
            val root = getJson(url)
            parseSearchMetas(providerId, catalog.kind, root)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Stremio search failed for ${addon.name}/${catalog.id}: ${e.message}")
            emptyList()
        }
    }

    private fun parseSearchMetas(providerId: Long, kind: Kind, root: JsonElement): List<StremioSearchHit> {
        val metas = ((root as? JsonObject)?.get("metas") as? JsonArray).orEmpty()
        if (metas.isEmpty()) return emptyList()
        return metas.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val rawId = obj.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = obj.str("name")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val imdbId = extractImdbId(obj.str("imdb_id")) ?: extractImdbId(rawId)
            val poster = normalizePosterUrl(obj.str("poster")) ?: normalizePosterUrl(obj.str("thumbnail"))
            val year = (obj.str("releaseInfo") ?: obj.str("year"))?.take(4)?.toIntOrNull()
            val rating = obj["imdbRating"]?.let {
                (it as? JsonPrimitive)?.doubleOrNull ?: (it as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
            }
            StremioSearchHit(
                providerId = providerId,
                kind = kind,
                remoteId = rawId,
                imdbId = imdbId,
                name = name,
                poster = poster,
                year = year,
                rating = rating,
            )
        }
    }

    private suspend fun toVodItems(kind: Kind, hits: List<StremioSearchHit>): List<VodItem> {
        if (hits.isEmpty()) return emptyList()
        // Reuse existing Room rows when a Stremio search hit is already imported locally (never inserts new rows).
        val existingByProvider = HashMap<Long, Map<String, VodItem>>()
        for ((providerId, group) in hits.groupBy { it.providerId }) {
            val remoteIds = group.map { it.remoteId }.distinct()
            val rows = if (kind == Kind.MOVIE) db.movieDao().idsFor(providerId, remoteIds) else db.seriesDao().idsFor(providerId, remoteIds)
            if (rows.isNotEmpty()) {
                val ids = rows.map { it.id }
                val items = if (kind == Kind.MOVIE) db.movieDao().byIds(ids).map { it.item() } else db.seriesDao().byIds(ids).map { it.item() }
                existingByProvider[providerId] = items.associateBy { it.remoteId }
            }
        }
        return hits.map { hit ->
            val existing = existingByProvider[hit.providerId]?.get(hit.remoteId)
            if (existing != null) {
                existing.copy(
                    poster = normalizePosterUrl(existing.poster) ?: hit.poster,
                    year = existing.year ?: hit.year,
                    rating = existing.rating ?: hit.rating,
                )
            } else {
                VodItem(
                    id = transientStremioId(hit.providerId, kind, hit.remoteId),
                    kind = kind,
                    remoteId = hit.remoteId,
                    name = hit.name,
                    poster = hit.poster,
                    year = hit.year,
                    rating = hit.rating,
                    categoryId = null,
                    streamUrl = if (kind == Kind.MOVIE) "${STREMIO_PLAY}movie/${hit.remoteId}" else null,
                    providerId = hit.providerId,
                )
            }
        }
    }

    private suspend fun getJson(url: String): JsonElement {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .build()
        return suspendCancellableCoroutine { cont ->
            val call = searchHttp.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (cont.isActive) cont.resumeWithException(IOException("HTTP ${resp.code}"))
                                return
                            }
                            val body = resp.body?.string().orEmpty()
                            val parsed = json.parseToJsonElement(body)
                            if (cont.isActive) cont.resume(parsed)
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
            })
        }
    }

    private fun JsonObject.str(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val TAG = "StremioSearch"
        val ALL_VOD_KINDS: Set<Kind> = setOf(Kind.MOVIE, Kind.SERIES)
    }
}
