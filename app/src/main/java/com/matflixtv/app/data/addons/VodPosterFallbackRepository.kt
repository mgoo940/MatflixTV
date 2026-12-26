package com.matflixtv.app.data.addons

import android.util.Log
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.UnifiedVodSourceRegistry
import com.matflixtv.app.data.search.normalizePosterUrl
import com.matflixtv.app.data.source.CINEMETA
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.ui.vod.VodItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Resolves fallback poster artwork for movies and series (especially Stremio search results and merged
 * IPTV/Stremio cards) when the primary poster is missing, invalid, or fails to download/decode.
 *
 * Resolution chain (applied only on demand for visible cards):
 * 1. Primary item poster ([VodItem.poster])
 * 2. Alternative merged source posters from [UnifiedVodSourceRegistry]
 * 3. Cinemeta or matching Stremio metadata add-on poster (using direct IMDb / Stremio ID when available,
 *    or conservative Cinemeta title/year search otherwise)
 * 4. TMDB poster artwork (only when existing TMDB integration is enabled and configured)
 * 5. Caller's existing title placeholder card as last resort
 */
class VodPosterFallbackRepository(
    private val http: OkHttpClient,
    private val json: Json,
    private val scope: CoroutineScope,
    private val unifiedVodSources: UnifiedVodSourceRegistry,
    private val tmdbClient: TmdbClient? = null,
    private val tmdbConfig: suspend () -> Pair<Boolean, String> = { false to "" },
    private val extraMetaAddons: suspend () -> List<StremioAddon> = { emptyList() },
    private val cinemetaManifestUrl: String = CINEMETA,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class CacheEntry(val url: String?, val updatedAt: Long)

    private class InFlight(val deferred: Deferred<String?>, var waiters: Int = 1)

    private val networkPermits = Semaphore(MAX_CONCURRENT_REQUESTS)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val transientMisses = ConcurrentHashMap<String, Long>()
    private val failedImageUrls = ConcurrentHashMap<String, Long>()
    private val inFlightLock = Any()
    private val inFlight = HashMap<String, InFlight>()

    private val lookupHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    private val cinemetaBase: String
        get() = cinemetaManifestUrl.removeSuffix("/manifest.json").trimEnd('/')

    /**
     * Synchronous ordered list of validated direct poster candidates for [item]:
     * primary [VodItem.poster] first, followed by alternative posters from merged sources in
     * [UnifiedVodSourceRegistry], excluding blank, malformed, or recently failed URLs.
     */
    fun directCandidates(item: VodItem): List<String> {
        val seen = LinkedHashSet<String>()
        normalizePosterUrl(item.poster)?.takeIf { !isImageFailed(it) }?.let { seen += it }
        val group = unifiedVodSources.get(item)
        if (group != null) {
            for (opt in group.iptvSources) {
                normalizePosterUrl(opt.item.poster)?.takeIf { !isImageFailed(it) }?.let { seen += it }
            }
            for (opt in group.stremioSources) {
                normalizePosterUrl(opt.item.poster)?.takeIf { !isImageFailed(it) }?.let { seen += it }
            }
        }
        return seen.toList()
    }

    /** Synchronous cache hit check for a previously resolved metadata/TMDB fallback poster. */
    fun cachedFallbackPoster(item: VodItem): String? {
        val key = cacheKeyFor(item) ?: return null
        val entry = cache[key] ?: return null
        val url = entry.url ?: return null
        if (now() - entry.updatedAt > POSITIVE_TTL_MS) return null
        if (isImageFailed(url)) return null
        return url
    }

    /** Records an image load/decode failure so broken URLs are skipped cleanly without retry loops. */
    fun markImageFailed(url: String?) {
        val clean = normalizePosterUrl(url) ?: return
        failedImageUrls[clean] = now()
        cache.entries.removeIf { it.value.url == clean }
    }

    fun isImageFailed(url: String?): Boolean {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val failedAt = failedImageUrls[clean] ?: return false
        if (now() - failedAt > FAILED_IMAGE_TTL_MS) {
            failedImageUrls.remove(clean)
            return false
        }
        return true
    }

    /**
     * Asynchronously resolves a fallback poster from Cinemeta / Stremio metadata add-ons and
     * (when enabled) TMDB. Deduplicates concurrent requests for the same title and caps concurrency.
     */
    suspend fun resolveFallbackPoster(item: VodItem): String? {
        val key = cacheKeyFor(item) ?: return null
        val existing = cache[key]
        if (existing != null) {
            val ttl = if (existing.url != null) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
            if (now() - existing.updatedAt <= ttl) {
                val u = existing.url
                if (u == null) return null
                if (!isImageFailed(u)) return u
            }
        }
        val transientAt = transientMisses[key]
        if (transientAt != null) {
            if (now() - transientAt <= TRANSIENT_MISS_TTL_MS) return null
            transientMisses.remove(key)
        }

        val entry = synchronized(inFlightLock) {
            val running = inFlight[key]
            if (running != null && running.deferred.isActive && running.waiters > 0) {
                running.waiters++
                running
            } else {
                if (running != null) inFlight.remove(key)
                val deferred = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    resolveUncached(item, key)
                }
                val created = InFlight(deferred, waiters = 1)
                inFlight[key] = created
                deferred.invokeOnCompletion {
                    synchronized(inFlightLock) {
                        if (inFlight[key] === created) inFlight.remove(key)
                    }
                }
                created
            }
        }
        entry.deferred.start()
        return try {
            entry.deferred.await()
        } finally {
            var cancelDeferred: Deferred<String?>? = null
            synchronized(inFlightLock) {
                entry.waiters--
                if (entry.waiters <= 0 && inFlight[key] === entry) {
                    inFlight.remove(key)
                    cancelDeferred = entry.deferred
                }
            }
            cancelDeferred?.cancel()
        }
    }

    private suspend fun resolveUncached(item: VodItem, cacheKey: String): String? {
        val parsed = TitleMatcher.parse(item.name, item.year, item.remoteId)
        val group = unifiedVodSources.get(item)
        val imdbId = parsed.directImdbId
            ?: group?.stremioSources?.firstNotNullOfOrNull { TitleMatcher.extractImdbId(it.item.remoteId) }
            ?: group?.iptvSources?.firstNotNullOfOrNull { TitleMatcher.extractImdbId(it.item.remoteId) }
        val stremioRemoteId = item.remoteId.takeIf {
            item.streamUrl?.startsWith(STREMIO_PLAY) == true || it.startsWith("tt", ignoreCase = true) || it.contains(':')
        } ?: group?.stremioSources?.firstOrNull()?.item?.remoteId
        val type = if (item.kind == Kind.SERIES) "series" else "movie"

        var sawTransientFailure = false
        val resolved = networkPermits.withPermit {
            // 1. Direct Cinemeta / metadata add-on lookup using existing IMDb ID or Stremio metadata ID.
            if (imdbId != null) {
                when (val r = fetchMetaPoster(cinemetaBase, type, imdbId)) {
                    is FetchResult.Hit -> return@withPermit r.url
                    FetchResult.TransientError -> sawTransientFailure = true
                    FetchResult.Miss -> Unit
                }
                val addons = runCatching { extraMetaAddons() }.getOrDefault(emptyList())
                for (addon in matchingMetaAddons(addons, type, imdbId).take(MAX_EXTRA_META_ADDONS)) {
                    when (val r = fetchMetaPoster(addon.base, type, imdbId)) {
                        is FetchResult.Hit -> return@withPermit r.url
                        FetchResult.TransientError -> sawTransientFailure = true
                        FetchResult.Miss -> Unit
                    }
                }
            } else if (!stremioRemoteId.isNullOrBlank()) {
                val addons = runCatching { extraMetaAddons() }.getOrDefault(emptyList())
                for (addon in matchingMetaAddons(addons, type, stremioRemoteId).take(MAX_EXTRA_META_ADDONS)) {
                    when (val r = fetchMetaPoster(addon.base, type, stremioRemoteId)) {
                        is FetchResult.Hit -> return@withPermit r.url
                        FetchResult.TransientError -> sawTransientFailure = true
                        FetchResult.Miss -> Unit
                    }
                }
            }

            // 2. Conservative Cinemeta search when no direct metadata ID resolved a usable poster.
            if (imdbId == null && parsed.normalizedTitle.isNotEmpty()) {
                when (val r = searchCinemetaPoster(type, parsed)) {
                    is FetchResult.Hit -> return@withPermit r.url
                    FetchResult.TransientError -> sawTransientFailure = true
                    FetchResult.Miss -> Unit
                }
            }

            // 3. TMDB poster fallback (only when existing TMDB integration is enabled and configured).
            val client = tmdbClient
            if (client != null) {
                val (tmdbOn, tmdbKey) = runCatching { tmdbConfig() }.getOrDefault(false to "")
                if (tmdbOn && tmdbKey.isNotBlank()) {
                    val tmdbPoster = runCatching {
                        val isSeries = item.kind == Kind.SERIES
                        (imdbId?.let { client.posterByImdbId(tmdbKey, isSeries, it) }
                            ?: parsed.cleanTitle.takeIf { it.isNotBlank() }?.let { client.searchPoster(tmdbKey, isSeries, it, parsed.year) })
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        sawTransientFailure = true
                        Log.i(TAG, "TMDB poster fallback failed: ${e.javaClass.simpleName}")
                    }.getOrNull()
                    normalizePosterUrl(tmdbPoster)?.takeIf { !isImageFailed(it) }?.let { return@withPermit it }
                }
            }

            null
        }

        val ts = now()
        if (resolved != null) {
            putCache(cacheKey, CacheEntry(resolved, ts))
            transientMisses.remove(cacheKey)
        } else if (sawTransientFailure) {
            transientMisses[cacheKey] = ts
        } else {
            putCache(cacheKey, CacheEntry(null, ts))
            transientMisses.remove(cacheKey)
        }
        return resolved
    }

    private sealed interface FetchResult {
        data class Hit(val url: String) : FetchResult
        data object Miss : FetchResult
        data object TransientError : FetchResult
    }

    private suspend fun fetchMetaPoster(base: String, type: String, id: String): FetchResult {
        val cleanBase = base.trimEnd('/')
        if (cleanBase.isEmpty()) return FetchResult.Miss
        val encodedId = URLEncoder.encode(id.trim(), "UTF-8").replace("+", "%20")
        val url = "$cleanBase/meta/$type/$encodedId.json"
        return when (val resp = fetchJson(url)) {
            is HttpOutcome.Ok -> {
                val meta = (resp.element as? JsonObject)?.get("meta") as? JsonObject ?: return FetchResult.Miss
                val poster = extractPosterFromMeta(meta)
                if (poster != null) FetchResult.Hit(poster) else FetchResult.Miss
            }
            HttpOutcome.NotFound -> FetchResult.Miss
            HttpOutcome.TransientError -> FetchResult.TransientError
        }
    }

    private suspend fun searchCinemetaPoster(type: String, parsed: ParsedTitle): FetchResult {
        val query = parsed.cleanTitle.trim()
        if (query.isEmpty()) return FetchResult.Miss
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val url = "$cinemetaBase/catalog/$type/top/search=$encoded.json"
        return when (val resp = fetchJson(url)) {
            is HttpOutcome.Ok -> {
                val metas = ((resp.element as? JsonObject)?.get("metas") as? JsonArray).orEmpty()
                    .mapNotNull { it as? JsonObject }
                if (metas.isEmpty()) return FetchResult.Miss
                val byId = LinkedHashMap<String, JsonObject>(metas.size)
                val candidates = metas.mapNotNull { obj ->
                    val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val release = (obj["releaseInfo"] as? JsonPrimitive)?.contentOrNull
                        ?: (obj["year"] as? JsonPrimitive)?.contentOrNull
                    byId.putIfAbsent(id.lowercase(Locale.ROOT), obj)
                    MetaCandidate(
                        id = id,
                        type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: type,
                        name = name,
                        year = TitleMatcher.extractYear(release),
                    )
                }
                val kind = if (type == "movie") Kind.MOVIE else Kind.SERIES
                val bestId = TitleMatcher.pickBestMatch(parsed, kind, candidates)
                    ?: return FetchResult.Miss
                val direct = byId[bestId.lowercase(Locale.ROOT)]?.let(::extractPosterFromMeta)
                if (direct != null) return FetchResult.Hit(direct)
                fetchMetaPoster(cinemetaBase, type, bestId)
            }
            HttpOutcome.NotFound -> FetchResult.Miss
            HttpOutcome.TransientError -> FetchResult.TransientError
        }
    }

    private fun extractPosterFromMeta(obj: JsonObject): String? {
        val rawPoster = (obj["poster"] as? JsonPrimitive)?.contentOrNull
        normalizePosterUrl(rawPoster)?.takeIf { !isImageFailed(it) }?.let { return it }
        val rawThumb = (obj["thumbnail"] as? JsonPrimitive)?.contentOrNull
        normalizePosterUrl(rawThumb)?.takeIf { !isImageFailed(it) }?.let { return it }
        return null
    }

    private fun matchingMetaAddons(addons: List<StremioAddon>, type: String, id: String): List<StremioAddon> =
        addons.filter { addon ->
            !addon.configurationRequired &&
                !addon.base.equals(cinemetaBase, ignoreCase = true) &&
                !addon.id.contains("cinemeta", ignoreCase = true) &&
                addon.serves("meta", type, id)
        }

    private sealed interface HttpOutcome {
        data class Ok(val element: JsonElement) : HttpOutcome
        data object NotFound : HttpOutcome
        data object TransientError : HttpOutcome
    }

    private suspend fun fetchJson(url: String): HttpOutcome = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url).header("Accept", "application/json").build()
            lookupHttp.newCall(req).execute().use { resp ->
                when {
                    resp.code == 404 || resp.code == 410 -> HttpOutcome.NotFound
                    !resp.isSuccessful -> HttpOutcome.TransientError
                    else -> {
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank()) HttpOutcome.NotFound
                        else HttpOutcome.Ok(json.parseToJsonElement(body))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.i(TAG, "Poster fallback network error: ${e.javaClass.simpleName}")
            HttpOutcome.TransientError
        } catch (e: Exception) {
            Log.i(TAG, "Poster fallback parse error: ${e.javaClass.simpleName}")
            HttpOutcome.NotFound
        }
    }

    private fun cacheKeyFor(item: VodItem): String? {
        val parsed = TitleMatcher.parse(item.name, item.year, item.remoteId)
        val group = unifiedVodSources.get(item)
        val imdbId = parsed.directImdbId
            ?: group?.stremioSources?.firstNotNullOfOrNull { TitleMatcher.extractImdbId(it.item.remoteId) }
        if (imdbId != null) return "${item.kind.name}|imdb|$imdbId"
        if (item.streamUrl?.startsWith(STREMIO_PLAY) == true && item.remoteId.isNotBlank()) {
            return "${item.kind.name}|stremio|${item.remoteId.trim().lowercase(Locale.ROOT)}"
        }
        if (parsed.normalizedTitle.isEmpty()) return null
        return TitleMatcher.matchKey(item.kind, parsed)
    }

    private fun putCache(key: String, entry: CacheEntry) {
        if (cache.size >= MAX_CACHE_ENTRIES) {
            val oldest = cache.entries.minByOrNull { it.value.updatedAt }?.key
            if (oldest != null) cache.remove(oldest)
        }
        cache[key] = entry
    }

    fun clearCaches() {
        cache.clear()
        transientMisses.clear()
        failedImageUrls.clear()
    }

    /** Trims transient caches under memory pressure; clears resolved cache when [aggressive] is true. */
    fun trimMemory(aggressive: Boolean = false) {
        transientMisses.clear()
        failedImageUrls.clear()
        if (aggressive) cache.clear()
    }

    /** Redacted cache entry counts for diagnostics: (resolved, transientMisses, failedUrls). */
    fun cacheStats(): Triple<Int, Int, Int> = Triple(cache.size, transientMisses.size, failedImageUrls.size)

    companion object {
        private const val TAG = "VodPosterFallback"
        private const val MAX_CONCURRENT_REQUESTS = 4
        private const val MAX_EXTRA_META_ADDONS = 2
        private const val MAX_CACHE_ENTRIES = 1_500
        private const val LOOKUP_TIMEOUT_MS = 4_500L
        private const val POSITIVE_TTL_MS = 24 * 60 * 60 * 1000L
        private const val NEGATIVE_TTL_MS = 60 * 60 * 1000L
        private const val TRANSIENT_MISS_TTL_MS = 5 * 60 * 1000L
        private const val FAILED_IMAGE_TTL_MS = 30 * 60 * 1000L
    }
}
