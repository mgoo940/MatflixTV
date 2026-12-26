package com.matflixtv.app.data.addons

import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.UnifiedVodSourceRegistry
import com.matflixtv.app.data.source.CINEMETA
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.data.source.extractStremioMetaTrailer
import com.matflixtv.app.ui.vod.VodItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Which metadata source supplied a resolved trailer. */
enum class TrailerSource {
    STREMIO_CINEMETA,
    TMDB,
    IPTV_PROVIDER,
}

/** Authorised playback target type for a resolved trailer. */
enum class TrailerKind {
    YOUTUBE,
    DIRECT_URL,
}

/** Validated, ready-to-launch trailer target. */
data class TrailerTarget(
    val kind: TrailerKind,
    val youtubeId: String? = null,
    val url: String,
    val source: TrailerSource,
)

/**
 * On-demand Movie and TV Series trailer resolution for individual VOD detail pages.
 *
 * Completely independent of [BetterPostersRepository] and never runs during browsing, search,
 * highlighting, or catalogue imports.
 *
 * Priority order:
 * 1. Stremio / Cinemeta metadata (`trailers` / `trailerStreams`, via direct IMDb ID, linked
 *    unified Stremio sources, or conservative title/year matching).
 * 2. TMDB video metadata (`/3/{movie|tv}/{id}/videos`), when TMDB is enabled and configured,
 *    preferring official trailers in the user's preferred language with English fallback.
 * 3. IPTV provider-supplied trailer metadata (e.g. Xtream `youtube_trailer` / `trailer`).
 *
 * Resource safeguards for Fire TV devices:
 * - Short independent OkHttp timeouts (never delays Play button access).
 * - Ref-counted in-flight deduplication so duplicate requests share one call and cancelling
 *   the detail screen cancels active network calls cleanly.
 * - Bounded positive/negative cache with transient error cooldown and `trimMemory` support.
 */
class VodTrailerRepository(
    http: OkHttpClient,
    private val json: Json,
    private val unifiedVodSources: UnifiedVodSourceRegistry? = null,
    private val tmdbClient: TmdbClient? = null,
    private val tmdbDao: TmdbDao? = null,
    private val tmdbConfig: suspend () -> Pair<Boolean, String> = { false to "" },
    private val extraMetaAddons: suspend () -> List<StremioAddon> = { emptyList() },
    private val cinemetaBase: String = CINEMETA.removeSuffix("/manifest.json"),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lookupHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class CacheEntry(val target: TrailerTarget?, val timestamp: Long)
    private data class InFlightEntry(val deferred: Deferred<TrailerTarget?>, var waiters: Int)

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val transientMisses = HashMap<String, Long>()

    private val inFlightLock = Any()
    private val inFlight = HashMap<String, InFlightEntry>()

    /**
     * Resolves the best trailer for [item] on demand when its detail page is open.
     * Returns `null` if no valid trailer is available (or if cancelled).
     */
    suspend fun resolve(
        item: VodItem,
        detailTrailer: String? = null,
        isStremioItem: Boolean = false,
        preferredLanguage: String? = Locale.getDefault().language,
    ): TrailerTarget? {
        // Fast path 1: Stremio item whose detail payload already included Cinemeta/Stremio trailer metadata.
        if (isStremioItem && !detailTrailer.isNullOrBlank()) {
            parseTrailerSpec(detailTrailer, TrailerSource.STREMIO_CINEMETA)?.let { return it }
        }

        val parsed = TitleMatcher.parse(item.name, item.year)
        val imdbCandidates = collectImdbIds(item, parsed)
        val primaryImdb = imdbCandidates.firstOrNull()
        val lang = preferredLanguage?.trim()?.lowercase(Locale.ROOT)?.take(2)?.takeIf { it.length == 2 } ?: "en"
        val (tmdbOn, tmdbKeyRaw) = runCatching { tmdbConfig() }.getOrDefault(false to "")
        val tmdbKey = tmdbKeyRaw.trim()
        val tmdbAvailable = tmdbClient != null && tmdbOn && tmdbKey.isNotEmpty()

        val cacheKey = buildString {
            append(item.kind.name).append('|')
            append(primaryImdb ?: parsed.normalizedTitle).append('|')
            append(parsed.year ?: "").append('|')
            append(if (tmdbAvailable) "t1" else "t0").append('|')
            append(lang)
        }

        val nowMs = now()
        val cachedState = synchronized(cacheLock) {
            val entry = cache[cacheKey]
            val ttl = if (entry?.target != null) HIT_TTL_MS else MISS_TTL_MS
            when {
                entry != null && nowMs - entry.timestamp < ttl -> CacheLookup.Hit(entry.target)
                transientMisses[cacheKey]?.let { nowMs - it < TRANSIENT_COOLDOWN_MS } == true -> CacheLookup.Cooldown
                else -> CacheLookup.Miss
            }
        }

        val remoteTarget: TrailerTarget? = when (cachedState) {
            is CacheLookup.Hit -> cachedState.target
            CacheLookup.Cooldown -> null
            CacheLookup.Miss -> {
                val entry = synchronized(inFlightLock) {
                    val existing = inFlight[cacheKey]
                    if (existing != null && existing.deferred.isActive) {
                        existing.waiters++
                        existing
                    } else {
                        val d = requestScope.async {
                            resolveRemote(
                                item = item,
                                parsed = parsed,
                                imdbCandidates = imdbCandidates,
                                tmdbAvailable = tmdbAvailable,
                                tmdbKey = tmdbKey,
                                preferredLanguage = lang,
                                cacheKey = cacheKey,
                            )
                        }
                        InFlightEntry(d, 1).also { inFlight[cacheKey] = it }
                    }
                }
                try {
                    entry.deferred.await()
                } finally {
                    val cancelDeferred = synchronized(inFlightLock) {
                        entry.waiters--
                        if (entry.waiters <= 0) {
                            if (inFlight[cacheKey] === entry) inFlight.remove(cacheKey)
                            entry.deferred
                        } else {
                            null
                        }
                    }
                    cancelDeferred?.cancel()
                }
            }
        }

        if (remoteTarget != null) return remoteTarget

        // Priority 3: IPTV provider-supplied trailer metadata (e.g. Xtream youtube_trailer / trailer).
        if (!isStremioItem && !detailTrailer.isNullOrBlank()) {
            parseTrailerSpec(detailTrailer, TrailerSource.IPTV_PROVIDER)?.let { return it }
        }
        return null
    }

    private sealed interface CacheLookup {
        data class Hit(val target: TrailerTarget?) : CacheLookup
        data object Cooldown : CacheLookup
        data object Miss : CacheLookup
    }

    private suspend fun resolveRemote(
        item: VodItem,
        parsed: ParsedTitle,
        imdbCandidates: List<String>,
        tmdbAvailable: Boolean,
        tmdbKey: String,
        preferredLanguage: String,
        cacheKey: String,
    ): TrailerTarget? {
        val type = if (item.kind == Kind.MOVIE) "movie" else "series"
        var sawTransientFailure = false
        var resolvedImdbId: String? = imdbCandidates.firstOrNull()

        // ── Priority 1: Stremio / Cinemeta metadata ──────────────────────────────────────────────
        var found: TrailerTarget? = null

        if (imdbCandidates.isNotEmpty()) {
            for (imdbId in imdbCandidates) {
                when (val res = fetchMetaTrailer(cinemetaBase, type, imdbId)) {
                    is FetchResult.Hit -> {
                        found = res.target
                        break
                    }
                    FetchResult.TransientError -> sawTransientFailure = true
                    FetchResult.Miss -> Unit
                }
            }
            if (found == null) {
                val extraAddons = runCatching { extraMetaAddons() }.getOrDefault(emptyList())
                outer@ for (imdbId in imdbCandidates) {
                    for (addon in matchingMetaAddons(extraAddons, type, imdbId)) {
                        when (val res = fetchMetaTrailer(addon.base, type, imdbId)) {
                            is FetchResult.Hit -> {
                                found = res.target
                                break@outer
                            }
                            FetchResult.TransientError -> sawTransientFailure = true
                            FetchResult.Miss -> Unit
                        }
                    }
                }
            }
        } else if (parsed.cleanTitle.isNotEmpty()) {
            when (val res = searchCinemetaTrailer(type, parsed)) {
                is SearchResult.Hit -> {
                    found = res.target
                    if (resolvedImdbId == null) resolvedImdbId = res.imdbId
                }
                is SearchResult.MatchedNoTrailer -> {
                    if (resolvedImdbId == null) resolvedImdbId = res.imdbId
                }
                SearchResult.TransientError -> sawTransientFailure = true
                SearchResult.Miss -> Unit
            }
        }

        // ── Priority 2: TMDB trailer metadata (when enabled & configured) ────────────────────────
        if (found == null && tmdbAvailable && tmdbClient != null) {
            val series = item.kind == Kind.SERIES
            try {
                val cachedTmdbId = tmdbDao?.let { dao ->
                    tmdbKey(series, item.name, item.year)?.let { k ->
                        runCatching { dao.get(k)?.tmdbId }.getOrNull()
                    }
                }
                val tmdbId = cachedTmdbId
                    ?: resolvedImdbId?.let { id -> tmdbClient.findTmdbIdByImdb(tmdbKey, series, id) }
                    ?: parsed.cleanTitle.takeIf { it.isNotEmpty() }?.let { title ->
                        tmdbClient.searchTmdbId(tmdbKey, series, title, parsed.year)
                    }
                if (tmdbId != null && tmdbId > 0L) {
                    val videos = tmdbClient.videos(tmdbKey, series, tmdbId, preferredLanguage)
                    found = pickBestTmdbVideo(videos, preferredLanguage)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: TmdbRefused) {
                sawTransientFailure = true
            } catch (_: Throwable) {
                sawTransientFailure = true
            }
        }

        val ts = now()
        synchronized(cacheLock) {
            if (found != null) {
                cache[cacheKey] = CacheEntry(found, ts)
                transientMisses.remove(cacheKey)
            } else if (sawTransientFailure) {
                transientMisses[cacheKey] = ts
            } else {
                cache[cacheKey] = CacheEntry(null, ts)
                transientMisses.remove(cacheKey)
            }
        }
        return found
    }

    private fun collectImdbIds(item: VodItem, parsed: ParsedTitle): List<String> {
        val out = LinkedHashSet<String>(3)
        TitleMatcher.extractImdbId(item.remoteId)?.let(out::add)
        parsed.directImdbId?.let(out::add)
        unifiedVodSources?.get(item)?.stremioSources?.forEach { opt ->
            TitleMatcher.extractImdbId(opt.item.remoteId)?.let(out::add)
        }
        return out.toList()
    }

    private sealed interface FetchResult {
        data class Hit(val target: TrailerTarget) : FetchResult
        data object Miss : FetchResult
        data object TransientError : FetchResult
    }

    private sealed interface SearchResult {
        data class Hit(val target: TrailerTarget, val imdbId: String?) : SearchResult
        data class MatchedNoTrailer(val imdbId: String?) : SearchResult
        data object Miss : SearchResult
        data object TransientError : SearchResult
    }

    private suspend fun fetchMetaTrailer(base: String, type: String, id: String): FetchResult {
        val cleanBase = base.trimEnd('/')
        if (cleanBase.isEmpty()) return FetchResult.Miss
        val encodedId = URLEncoder.encode(id.trim(), "UTF-8").replace("+", "%20")
        val url = "$cleanBase/meta/$type/$encodedId.json"
        return when (val resp = fetchJson(url)) {
            is HttpOutcome.Ok -> {
                val meta = (resp.element as? JsonObject)?.get("meta") as? JsonObject ?: return FetchResult.Miss
                val target = extractCinemetaTrailer(meta)
                if (target != null) FetchResult.Hit(target) else FetchResult.Miss
            }
            HttpOutcome.NotFound -> FetchResult.Miss
            HttpOutcome.TransientError -> FetchResult.TransientError
        }
    }

    private suspend fun searchCinemetaTrailer(type: String, parsed: ParsedTitle): SearchResult {
        val query = parsed.cleanTitle.trim()
        if (query.isEmpty()) return SearchResult.Miss
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val url = "$cinemetaBase/catalog/$type/top/search=$encoded.json"
        return when (val resp = fetchJson(url)) {
            is HttpOutcome.Ok -> {
                val metas = ((resp.element as? JsonObject)?.get("metas") as? JsonArray).orEmpty()
                    .mapNotNull { it as? JsonObject }
                if (metas.isEmpty()) return SearchResult.Miss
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
                    ?: return SearchResult.Miss
                val imdbId = TitleMatcher.extractImdbId(bestId)
                // Check if catalog entry already carried trailers before fetching full meta.
                byId[bestId.lowercase(Locale.ROOT)]?.let(::extractCinemetaTrailer)?.let { direct ->
                    return SearchResult.Hit(direct, imdbId)
                }
                when (val metaRes = fetchMetaTrailer(cinemetaBase, type, bestId)) {
                    is FetchResult.Hit -> SearchResult.Hit(metaRes.target, imdbId)
                    FetchResult.Miss -> SearchResult.MatchedNoTrailer(imdbId)
                    FetchResult.TransientError -> SearchResult.TransientError
                }
            }
            HttpOutcome.NotFound -> SearchResult.Miss
            HttpOutcome.TransientError -> SearchResult.TransientError
        }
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
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        val call = lookupHttp.newCall(req)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            call.execute().use { resp ->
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
        } catch (_: Throwable) {
            HttpOutcome.TransientError
        } finally {
            cancelHandle?.dispose()
        }
    }

    /** Trims in-memory trailer cache under OS memory pressure or Stremio account changes. */
    fun trimMemory(aggressive: Boolean) {
        synchronized(cacheLock) {
            if (aggressive) {
                cache.clear()
                transientMisses.clear()
            } else {
                val target = MAX_CACHE_ENTRIES / 2
                val iter = cache.entries.iterator()
                while (cache.size > target && iter.hasNext()) {
                    iter.next()
                    iter.remove()
                }
                transientMisses.clear()
            }
        }
    }

    /** Cache entry count for diagnostics. */
    fun cacheStats(): Int = synchronized(cacheLock) { cache.size }

    companion object {
        const val MAX_CACHE_ENTRIES = 160
        const val HIT_TTL_MS = 6L * 3_600_000L
        const val MISS_TTL_MS = 30L * 60_000L
        const val TRANSIENT_COOLDOWN_MS = 2L * 60_000L

        private val YOUTUBE_ID_RX = Regex("""^[A-Za-z0-9_-]{11}$""")
        private val YOUTUBE_PATH_ID_RX = Regex("""^/(?:embed|shorts|live|v)/([A-Za-z0-9_-]{11})(?:[/?#].*)?$""")

        /**
         * Validates and normalises a raw trailer specifier (11-character YouTube ID, YouTube URL,
         * `vnd.youtube:` URI, or direct HTTP(S) media URL) into a [TrailerTarget].
         */
        fun parseTrailerSpec(raw: String?, source: TrailerSource): TrailerTarget? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null

            // Direct 11-character YouTube video ID (e.g. Xtream `youtube_trailer` or Cinemeta `source`/`ytId`).
            if (YOUTUBE_ID_RX.matches(clean)) {
                return youtubeTarget(clean, source)
            }

            // `vnd.youtube:<id>`
            if (clean.startsWith("vnd.youtube:", ignoreCase = true)) {
                val id = clean.substringAfter(':').substringBefore('?').substringBefore('&').trim()
                return if (YOUTUBE_ID_RX.matches(id)) youtubeTarget(id, source) else null
            }

            val parsedUrl = clean.toHttpUrlOrNull() ?: return null
            if (parsedUrl.scheme != "http" && parsedUrl.scheme != "https") return null

            val host = parsedUrl.host.lowercase(Locale.ROOT)
            // Extract YouTube ID from official YouTube watch/short/embed URLs.
            if (host == "youtu.be" || host == "www.youtu.be") {
                val seg = parsedUrl.pathSegments.firstOrNull()?.trim().orEmpty()
                return if (YOUTUBE_ID_RX.matches(seg)) youtubeTarget(seg, source) else null
            }
            if (host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")) {
                val vParam = parsedUrl.queryParameter("v")?.trim().orEmpty()
                if (YOUTUBE_ID_RX.matches(vParam)) return youtubeTarget(vParam, source)
                val pathMatch = YOUTUBE_PATH_ID_RX.matchEntire(parsedUrl.encodedPath)
                val pathId = pathMatch?.groupValues?.get(1).orEmpty()
                return if (YOUTUBE_ID_RX.matches(pathId)) youtubeTarget(pathId, source) else null
            }

            return TrailerTarget(
                kind = TrailerKind.DIRECT_URL,
                youtubeId = null,
                url = parsedUrl.toString(),
                source = source,
            )
        }

        private fun youtubeTarget(id: String, source: TrailerSource) = TrailerTarget(
            kind = TrailerKind.YOUTUBE,
            youtubeId = id,
            url = "https://www.youtube.com/watch?v=$id",
            source = source,
        )

        /** Extracts and validates a trailer from a Cinemeta / Stremio `meta` object. */
        fun extractCinemetaTrailer(meta: JsonObject): TrailerTarget? {
            val raw = extractStremioMetaTrailer(meta) ?: return null
            return parseTrailerSpec(raw, TrailerSource.STREMIO_CINEMETA)
        }

        /**
         * Selects the best YouTube trailer from TMDB `/videos` results.
         * Prioritises official trailers in [preferredLanguage], falling back to English (`"en"`),
         * then other languages; prefers `Trailer` over `Teaser` and ignores clips/featurettes.
         */
        fun pickBestTmdbVideo(videos: List<TmdbVideo>, preferredLanguage: String?): TrailerTarget? {
            if (videos.isEmpty()) return null
            val prefLang = preferredLanguage?.trim()?.lowercase(Locale.ROOT)?.take(2)?.takeIf { it.length == 2 } ?: "en"

            var bestVideo: TmdbVideo? = null
            var bestScore = Int.MIN_VALUE

            for (v in videos) {
                if (!v.site.equals("YouTube", ignoreCase = true)) continue
                if (!YOUTUBE_ID_RX.matches(v.key.trim())) continue
                val typeScore = when {
                    v.type.equals("Trailer", ignoreCase = true) -> 1000
                    v.type.equals("Teaser", ignoreCase = true) -> 400
                    else -> continue // Ignore Behind the Scenes, Clips, Bloopers, Featurettes
                }
                val officialScore = if (v.official) 300 else 0
                val vLang = v.language?.trim()?.lowercase(Locale.ROOT)?.take(2)
                val langScore = when {
                    vLang == prefLang -> 200
                    vLang == "en" -> 100
                    vLang.isNullOrEmpty() -> 50
                    else -> 0
                }
                val lowerName = v.name.lowercase(Locale.ROOT)
                val nameScore = when {
                    lowerName.contains("official") && lowerName.contains("trailer") -> 40
                    lowerName.contains("trailer") -> 20
                    else -> 0
                }
                val sizeScore = (v.size / 100).coerceIn(0, 20)
                val total = typeScore + officialScore + langScore + nameScore + sizeScore
                if (total > bestScore) {
                    bestScore = total
                    bestVideo = v
                }
            }

            val winner = bestVideo ?: return null
            return youtubeTarget(winner.key.trim(), TrailerSource.TMDB)
        }
    }
}
