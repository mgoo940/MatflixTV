package com.matflixtv.app.data.epg

import android.util.Log
import com.matflixtv.app.data.addons.MetaCandidate
import com.matflixtv.app.data.addons.TitleMatcher
import com.matflixtv.app.data.addons.TmdbClient
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.source.CINEMETA
import com.matflixtv.app.data.source.StremioAddon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Minimum width/height ratio for an EPG image to be treated as natively landscape (e.g. 4:3 ≈ 1.33, 16:9 ≈ 1.78). */
const val HOME_LANDSCAPE_MIN_RATIO = 1.25f

/** Returns true when [width] × [height] is suitably landscape for the 16:9 Home channel card. */
fun isSuitablyLandscape(width: Int, height: Int): Boolean =
    width > 0 && height > 0 && (width.toFloat() / height.toFloat()) >= HOME_LANDSCAPE_MIN_RATIO

/** Which artwork source supplied the image for a Home channel card. */
enum class HomeArtSource {
    ORIGINAL_LANDSCAPE,
    BETTER_POSTERS,
    CINEMETA_EPISODE,
    CINEMETA_BACKDROP,
    TMDB_EPISODE,
    TMDB_BACKDROP,
    ADAPTIVE_FALLBACK,
    NONE,
}

/** Resolved display artwork for a single Home channel card (never mutates [GuideProgramme]). */
data class ResolvedHomeArtwork(
    val url: String?,
    val source: HomeArtSource,
    val isLandscape: Boolean,
)

/** Parsed 1-based season and episode numbers from XMLTV metadata. */
data class ParsedEpgEpisode(val season: Int, val episode: Int)

/** Parsed EPG programme metadata used solely for conservative landscape artwork matching. */
data class ParsedEpgProgramme(
    val cleanTitle: String,
    val normalizedTitle: String,
    val year: Int?,
    val episode: ParsedEpgEpisode?,
    val preferredKind: Kind?,
    val skipExternal: Boolean,
)

private val EPG_FILM_PREFIX = Regex("""^\s*(?:film|movie|cinema)\s*[:\-–—]\s*""", RegexOption.IGNORE_CASE)
private val EPG_LIVE_PREFIX = Regex("""^\s*(?:new|premiere|repeat|r)\s*[:\-–—]\s*""", RegexOption.IGNORE_CASE)
private val EPG_BRACKET_FLAGS = Regex(
    """\s*[\(\[\{]\s*(?:r|repeat|new|premiere|ad|s|sl|hd|uhd|4k|live|sub|dub|part\s*\d+|pt\.?\s*\d+)\s*[\)\]\}]""",
    RegexOption.IGNORE_CASE,
)
private val XMLTV_NS_REGEX = Regex("""^\s*(\d+)(?:/\d+)?\s*\.\s*(\d+)(?:/\d+)?(?:\s*\..*)?$""")
private val EP_SXXEXX = Regex("""\bS0?(\d{1,2})\s*[:.\-\s]?\s*E0?(\d{1,3})\b""", RegexOption.IGNORE_CASE)
private val EP_N_X_N = Regex("""\b(\d{1,2})x0?(\d{1,3})\b""", RegexOption.IGNORE_CASE)
private val EP_SERIES_EPISODE = Regex(
    """\b(?:series|season|s)\s*0?(\d{1,2})\s*[,:\-–—/\s]+\s*(?:episode|ep\.?)\s*0?(\d{1,3})\b""",
    RegexOption.IGNORE_CASE,
)
private val TRAILING_EP_IN_TITLE = Regex(
    """(?:\s*[:\-–—|,]\s*|\s+)(?:S0?\d{1,2}\s*[:.\-\s]?\s*E0?\d{1,3}|\d{1,2}x0?\d{1,3}|(?:series|season)\s*\d{1,2}\s*[,:\-–—/\s]+(?:episode|ep\.?)\s*\d{1,3})\s*$""",
    RegexOption.IGNORE_CASE,
)
private val DESC_YEAR_PREFIX = Regex("""^\s*(?:\()?((?:19|20)\d{2})(?:\))?(?:\b|[\s.,:\-])""")

private val SKIP_SPORTS_KEYWORDS = Regex(
    """(?i)\b(?:vs\.?|v\.|premier\s+league|champions\s+league|europa\s+league|conference\s+league|fa\s+cup|carabao\s+cup|efl|uefa|fifa|formula\s*1|f1|grand\s+prix|motogp|ufc|boxing|cricket|test\s+match|ipl|the\s+ashes|golf|pga\s+tour|ryder\s+cup|tennis|wimbledon|rugby|six\s+nations|nfl|nba|mlb|nhl|snooker|darts|horse\s+racing|racing\s+live|match\s+of\s+the\s+day|soccer\s+saturday|goals\s+on\s+sunday|highlights|post[\s\-]?match|pre[\s\-]?match|kick[\s\-]?off|live\s+football|live\s+rugby|live\s+cricket|live\s+tennis|live\s+golf|live\s+boxing|live\s+darts|live\s+snooker|live\s+racing|live\s+nfl|live\s+nba)\b""",
)
private val SKIP_LIVE_TITLE_PREFIX = Regex("""^\s*live\s*[:\-–—]\s*""", RegexOption.IGNORE_CASE)
private val SKIP_VS_PATTERN = Regex("""(?i)\b[a-z]{2,}\s+v\s+[a-z]{2,}\b""")
private val SKIP_NEWS_WEATHER_GENERIC = Regex(
    """(?i)\b(?:news|weather|headlines|breakfast|newsnight|question\s+time|politics\s+live|teleshopping|shopping|to\s+be\s+announced|tba|tbd|programmes?\s+resume|off\s+air|close\s+down|closedown|test\s+card|sign\s+zone|preview|promo|euronews|al\s+jazeera|bloomberg|cnbc|cnn\s+today|bbc\s+news|sky\s+news|itv\s+news|channel\s+4\s+news|gb\s+news|talktv)\b""",
)

/** Parses an XMLTV `episode-num` string (0-based `xmltv_ns` or onscreen patterns) into 1-based season/episode. */
fun parseXmltvEpisodeNumber(raw: String?): ParsedEpgEpisode? {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return null

    // 1. Check onscreen patterns first so "S01E02" or "1x02" isn't confused with numeric dots.
    EP_SXXEXX.find(s)?.let { m ->
        val season = m.groupValues[1].toIntOrNull()
        val ep = m.groupValues[2].toIntOrNull()
        if (season != null && ep != null && season in 1..99 && ep in 1..999) {
            return ParsedEpgEpisode(season, ep)
        }
    }
    EP_N_X_N.find(s)?.let { m ->
        val season = m.groupValues[1].toIntOrNull()
        val ep = m.groupValues[2].toIntOrNull()
        if (season != null && ep != null && season in 1..99 && ep in 1..999) {
            return ParsedEpgEpisode(season, ep)
        }
    }
    EP_SERIES_EPISODE.find(s)?.let { m ->
        val season = m.groupValues[1].toIntOrNull()
        val ep = m.groupValues[2].toIntOrNull()
        if (season != null && ep != null && season in 1..99 && ep in 1..999) {
            return ParsedEpgEpisode(season, ep)
        }
    }

    // 2. XMLTV xmltv_ns format (0-based): "season.episode.part" e.g. "1.3.0/1" => S2E4.
    XMLTV_NS_REGEX.matchEntire(s)?.let { m ->
        val seasonZero = m.groupValues[1].toIntOrNull()
        val epZero = m.groupValues[2].toIntOrNull()
        if (seasonZero != null && epZero != null && seasonZero in 0..98 && epZero in 0..998) {
            return ParsedEpgEpisode(seasonZero + 1, epZero + 1)
        }
    }
    return null
}

/**
 * Conservatively parses a [GuideProgramme] for external landscape artwork lookup.
 * Returns [ParsedEpgProgramme.skipExternal] == true for live sports, news, weather, shopping,
 * generic placeholders, or too-short titles so mismatched external artwork is never fetched.
 */
fun parseEpgProgramme(title: String, episodeNum: String?, desc: String?): ParsedEpgProgramme {
    val rawTitle = title.trim()
    if (rawTitle.isEmpty()) {
        return ParsedEpgProgramme("", "", null, null, null, skipExternal = true)
    }

    val skip = SKIP_LIVE_TITLE_PREFIX.containsMatchIn(rawTitle) ||
        SKIP_SPORTS_KEYWORDS.containsMatchIn(rawTitle) ||
        SKIP_VS_PATTERN.containsMatchIn(rawTitle) ||
        SKIP_NEWS_WEATHER_GENERIC.containsMatchIn(rawTitle)

    var working = rawTitle
    var preferredKind: Kind? = null
    if (EPG_FILM_PREFIX.containsMatchIn(working)) {
        preferredKind = Kind.MOVIE
        working = EPG_FILM_PREFIX.replaceFirst(working, "")
    }
    working = EPG_LIVE_PREFIX.replaceFirst(working, "")
    working = EPG_BRACKET_FLAGS.replace(working, " ").trim()

    val descHead = desc?.trim()?.take(160).orEmpty()
    val episode = parseXmltvEpisodeNumber(episodeNum)
        ?: parseXmltvEpisodeNumber(rawTitle)
        ?: parseXmltvEpisodeNumber(descHead)
    if (episode != null && preferredKind == null) {
        preferredKind = Kind.SERIES
    }

    // Strip trailing episode designator from title before normalising for Cinemeta / TMDB search.
    val titleWithoutEp = TRAILING_EP_IN_TITLE.replace(working, "").trim().ifEmpty { working }
    val descYear = if (preferredKind == Kind.MOVIE || episode == null) {
        DESC_YEAR_PREFIX.find(descHead)?.groupValues?.getOrNull(1)?.toIntOrNull()
    } else {
        null
    }
    val parsed = TitleMatcher.parse(titleWithoutEp, explicitYear = null, remoteId = null)
    val resolvedYear = parsed.year ?: descYear
    val tooShort = parsed.normalizedTitle.length < 3 || parsed.normalizedTitle.all { it.isDigit() }

    return ParsedEpgProgramme(
        cleanTitle = parsed.cleanTitle,
        normalizedTitle = parsed.normalizedTitle,
        year = resolvedYear,
        episode = episode,
        preferredKind = preferredKind,
        skipExternal = skip || tooShort,
    )
}

/**
 * On-demand landscape artwork resolver for Home screen [ChannelCard] tiles only.
 *
 * Strictly follows the Matflix TV priority chain:
 * 1. Original EPG artwork if already suitably landscape (aspect ratio >= 1.25).
 * 2. BetterPosters landscape/background artwork (only when installed and exposing `background`).
 * 3. Cinemeta (or compatible installed metadata add-on) episode thumbnail or backdrop.
 * 4. TMDB episode still or movie/TV backdrop (when existing TMDB integration is enabled).
 * 5. Original portrait/square EPG artwork for adaptive blurred-backdrop presentation.
 * 6. None (caller renders the full-sized channel logo).
 *
 * Bounded concurrency, short timeouts, positive/negative caching, and in-flight deduplication ensure
 * zero impact on EPG import, scrolling smoothness, or lower-powered TV hardware.
 */
class HomeEpgArtworkRepository(
    http: OkHttpClient,
    private val json: Json,
    private val scope: CoroutineScope,
    private val betterPostersBackground: suspend (Kind, String) -> String?,
    private val tmdbClient: TmdbClient,
    private val tmdbConfig: suspend () -> Pair<Boolean, String>,
    private val extraMetaAddons: suspend () -> List<StremioAddon> = { emptyList() },
    private val cinemetaManifestUrl: String = CINEMETA,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Optional dimension probe `(url) -> (width, height)?` (`null` = failed to load).
     * When supplied (e.g. in tests or custom loaders), candidates whose decoded dimensions are
     * non-landscape, invalid (`<= 0`), or unloadable are rejected automatically so resolution
     * steps immediately to the next source in the priority chain.
     */
    private val dimensionValidator: (suspend (String) -> Pair<Int, Int>?)? = null,
) {
    private val client: OkHttpClient = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val cinemetaBase: String = cinemetaManifestUrl.removeSuffix("/manifest.json").trimEnd('/')
    private val networkPermits = Semaphore(MAX_CONCURRENT_LOOKUPS)

    /** Cached intrinsic orientation of artwork URLs (`true` = suitably landscape, `false` = portrait/square/invalid). */
    private val aspectCache = ConcurrentHashMap<String, Boolean>()

    /** Artwork URLs that failed to load so we don't keep retrying broken images. */
    private val failedImageUrls = ConcurrentHashMap<String, Long>()

    /** External artwork URLs rejected for non-landscape or invalid dimensions so fallback tries the next source. */
    private val rejectedLandscapeUrls = ConcurrentHashMap<String, Long>()

    private data class CacheEntry(val result: ResolvedHomeArtwork, val updatedAt: Long, val positive: Boolean)
    private data class JsonCacheEntry(val obj: JsonObject?, val updatedAt: Long)

    private val cacheLock = Any()
    private val resolutionCache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val jsonCacheLock = Any()
    private val jsonCache = object : LinkedHashMap<String, JsonCacheEntry>(MAX_JSON_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JsonCacheEntry>?): Boolean =
            size > MAX_JSON_CACHE_ENTRIES
    }

    private val inFlightLock = Any()
    private val inFlight = HashMap<String, Deferred<ResolvedHomeArtwork>>()

    private val addonsLock = Any()
    private var cachedExtraAddons: List<StremioAddon>? = null
    private var extraAddonsFetchedAt: Long = 0L

    private suspend fun getCachedExtraMetaAddons(): List<StremioAddon> {
        synchronized(addonsLock) {
            val cached = cachedExtraAddons
            if (cached != null && now() - extraAddonsFetchedAt < EXTRA_ADDONS_TTL_MS) {
                return cached
            }
        }
        val fresh = try {
            extraMetaAddons()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        synchronized(addonsLock) {
            cachedExtraAddons = fresh
            extraAddonsFetchedAt = now()
        }
        return fresh
    }

    /** Records measured intrinsic dimensions of a loaded artwork URL. */
    fun recordAspect(url: String?, width: Int, height: Int): Boolean {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val landscape = isSuitablyLandscape(width, height)
        if (aspectCache.size >= MAX_ASPECT_ENTRIES) aspectCache.clear()
        aspectCache[clean] = landscape
        if (landscape) {
            rejectedLandscapeUrls.remove(clean)
        } else {
            if (rejectedLandscapeUrls.size >= MAX_ASPECT_ENTRIES) rejectedLandscapeUrls.clear()
            rejectedLandscapeUrls[clean] = now()
            evictCachedUrl(clean)
        }
        return landscape
    }

    /** Returns cached landscape flag for [url], or null if not yet measured. */
    fun isKnownLandscape(url: String?): Boolean? =
        url?.trim()?.takeIf { it.isNotEmpty() }?.let { aspectCache[it] }

    /** Marks a remote image URL as failed so subsequent lookups bypass it and step to the next source. */
    fun markImageFailed(url: String?) {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (failedImageUrls.size >= MAX_ASPECT_ENTRIES) failedImageUrls.clear()
        failedImageUrls[clean] = now()
        evictCachedUrl(clean)
    }

    /** Marks a remote external artwork URL as non-landscape/invalid so subsequent lookups step to the next source. */
    fun markNotLandscape(url: String?) {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (aspectCache.size >= MAX_ASPECT_ENTRIES) aspectCache.clear()
        aspectCache[clean] = false
        if (rejectedLandscapeUrls.size >= MAX_ASPECT_ENTRIES) rejectedLandscapeUrls.clear()
        rejectedLandscapeUrls[clean] = now()
        evictCachedUrl(clean)
    }

    fun isImageFailed(url: String?): Boolean {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val ts = failedImageUrls[clean] ?: return false
        return now() - ts < FAILED_URL_TTL_MS
    }

    /** Returns true when [url] has failed to load or been verified as non-landscape/invalid. */
    fun isLandscapeRejected(url: String?): Boolean {
        val clean = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (isImageFailed(clean)) return true
        val ts = rejectedLandscapeUrls[clean]
        if (ts != null && now() - ts < FAILED_URL_TTL_MS) return true
        return aspectCache[clean] == false
    }

    private fun evictCachedUrl(cleanUrl: String) = synchronized(cacheLock) {
        val it = resolutionCache.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (entry.positive && entry.result.url == cleanUrl) {
                it.remove()
            }
        }
    }

    /**
     * Resolves the best display artwork for [programme] on a Home [ChannelCard].
     * [originalIsLandscape] should be passed when the original EPG image's dimensions have already been measured.
     */
    suspend fun resolveForProgramme(
        programme: GuideProgramme,
        originalIsLandscape: Boolean? = isKnownLandscape(programme.icon),
    ): ResolvedHomeArtwork {
        val originalIcon = programme.icon?.trim()?.takeIf { it.isNotEmpty() && !isImageFailed(it) }

        // Priority 1: Original EPG artwork is already suitably landscape — keep it with zero network calls.
        if (originalIcon != null && originalIsLandscape == true) {
            return ResolvedHomeArtwork(originalIcon, HomeArtSource.ORIGINAL_LANDSCAPE, isLandscape = true)
        }

        val parsed = parseEpgProgramme(programme.title, programme.episodeNum, programme.desc)
        if (parsed.skipExternal) {
            return fallbackFor(originalIcon)
        }

        val cacheKey = buildCacheKey(parsed)
        cachedExternal(cacheKey)?.let { cached ->
            if (cached.isLandscape && cached.url != null && !isLandscapeRejected(cached.url)) {
                return cached
            }
            if (!cached.isLandscape) {
                return fallbackFor(originalIcon)
            }
        }

        // Deduplicate concurrent lookups for the same programme across visible cards / prefetch.
        val deferred = synchronized(inFlightLock) {
            inFlight[cacheKey] ?: scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    lookupExternal(parsed, cacheKey)
                } finally {
                    synchronized(inFlightLock) { inFlight.remove(cacheKey) }
                }
            }.also { inFlight[cacheKey] = it }
        }
        deferred.start()
        val external = deferred.await()
        return if (external.isLandscape && external.url != null && !isLandscapeRejected(external.url)) {
            external
        } else {
            fallbackFor(originalIcon)
        }
    }

    /**
     * Lightweight, bounded prefetch for a small slice of nearby Home channel cards (never bulk EPG).
     */
    fun prefetch(programmes: List<GuideProgramme>) {
        if (programmes.isEmpty()) return
        programmes.take(MAX_PREFETCH_BATCH).forEach { p ->
            val icon = p.icon?.trim()?.takeIf { it.isNotEmpty() }
            if (icon != null && aspectCache[icon] == true) return@forEach
            val parsed = parseEpgProgramme(p.title, p.episodeNum, p.desc)
            if (parsed.skipExternal) return@forEach
            val key = buildCacheKey(parsed)
            if (cachedExternal(key) != null) return@forEach
            scope.launch(Dispatchers.IO) {
                try {
                    resolveForProgramme(p, originalIsLandscape = isKnownLandscape(icon))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Prefetch failures are silent by design.
                }
            }
        }
    }

    private fun fallbackFor(originalIcon: String?): ResolvedHomeArtwork =
        if (originalIcon != null && !isImageFailed(originalIcon)) {
            ResolvedHomeArtwork(originalIcon, HomeArtSource.ADAPTIVE_FALLBACK, isLandscape = false)
        } else {
            ResolvedHomeArtwork(null, HomeArtSource.NONE, isLandscape = false)
        }

    private fun buildCacheKey(parsed: ParsedEpgProgramme): String {
        val kindTag = parsed.preferredKind?.name ?: "AUTO"
        val epTag = parsed.episode?.let { "s${it.season}e${it.episode}" } ?: ""
        return "$kindTag|${parsed.normalizedTitle}|${parsed.year ?: ""}|$epTag"
    }

    private fun cachedExternal(key: String): ResolvedHomeArtwork? = synchronized(cacheLock) {
        val entry = resolutionCache[key] ?: return null
        val ttl = if (entry.positive) POSITIVE_TTL_MS else NEGATIVE_TTL_MS
        if (now() - entry.updatedAt >= ttl) {
            resolutionCache.remove(key)
            return null
        }
        entry.result
    }

    private fun putCache(key: String, result: ResolvedHomeArtwork, positive: Boolean) = synchronized(cacheLock) {
        resolutionCache[key] = CacheEntry(result, now(), positive)
    }

    private suspend fun lookupExternal(parsed: ParsedEpgProgramme, cacheKey: String): ResolvedHomeArtwork {
        val resolved = networkPermits.withPermit {
            resolveThroughChain(parsed)
        }
        putCache(cacheKey, resolved, positive = resolved.isLandscape && resolved.url != null)
        return resolved
    }

    private suspend fun acceptCandidate(url: String?, source: HomeArtSource): ResolvedHomeArtwork? {
        val clean = url?.trim()?.takeIf { TitleMatcher.isValidPosterUrl(it) && !isLandscapeRejected(it) } ?: return null
        val validator = dimensionValidator ?: return ResolvedHomeArtwork(clean, source, isLandscape = true)
        if (isKnownLandscape(clean) == true) {
            return ResolvedHomeArtwork(clean, source, isLandscape = true)
        }
        val dims = try {
            validator(clean)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (dims == null) {
            markImageFailed(clean)
            return null
        }
        val (w, h) = dims
        if (!isSuitablyLandscape(w, h)) {
            markNotLandscape(clean)
            return null
        }
        recordAspect(clean, w, h)
        return ResolvedHomeArtwork(clean, source, isLandscape = true)
    }

    private suspend fun resolveThroughChain(parsed: ParsedEpgProgramme): ResolvedHomeArtwork {
        val candidateKinds = when {
            parsed.episode != null -> listOf(Kind.SERIES)
            parsed.preferredKind == Kind.MOVIE -> listOf(Kind.MOVIE)
            parsed.preferredKind == Kind.SERIES -> listOf(Kind.SERIES)
            else -> listOf(Kind.SERIES, Kind.MOVIE)
        }

        // 1. Conservatively resolve IMDb ID via Cinemeta search (for BetterPosters + Cinemeta/add-on metadata).
        val imdbMatch = resolveImdbConservatively(parsed, candidateKinds)
        if (imdbMatch != null) {
            val (matchedKind, imdbId) = imdbMatch

            // Priority 2: BetterPosters landscape/background ONLY when installed and exposing genuinely landscape `background`.
            val bpUrl = try {
                betterPostersBackground(matchedKind, imdbId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "BetterPosters background skipped: ${e.javaClass.simpleName}")
                null
            }
            acceptCandidate(bpUrl, HomeArtSource.BETTER_POSTERS)?.let { return it }

            // Priority 3: Cinemeta (or compatible installed metadata add-on) episode thumbnail or backdrop.
            val cinemetaArt = fetchMetaArtwork(cinemetaBase, matchedKind, imdbId, parsed.episode)
            if (cinemetaArt != null) {
                return cinemetaArt
            }

            val addons = getCachedExtraMetaAddons()
            val typeStr = if (matchedKind == Kind.MOVIE) "movie" else "series"
            for (addon in addons) {
                if (addon.base.equals(cinemetaBase, ignoreCase = true)) continue
                if (!addon.serves("meta", typeStr, imdbId)) continue
                val addonArt = fetchMetaArtwork(addon.base, matchedKind, imdbId, parsed.episode)
                if (addonArt != null) return addonArt
            }
        }

        // Priority 4: Existing TMDB integration (only when enabled with a valid configured key).
        val (tmdbOn, tmdbKey) = try {
            tmdbConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false to ""
        }
        if (tmdbOn && tmdbKey.isNotBlank()) {
            val tmdbArt = resolveFromTmdb(tmdbKey, parsed, candidateKinds)
            if (tmdbArt != null) return tmdbArt
        }

        return ResolvedHomeArtwork(null, HomeArtSource.NONE, isLandscape = false)
    }

    private suspend fun resolveImdbConservatively(
        parsed: ParsedEpgProgramme,
        kinds: List<Kind>,
    ): Pair<Kind, String>? {
        val parsedTitle = com.matflixtv.app.data.addons.ParsedTitle(
            cleanTitle = parsed.cleanTitle,
            normalizedTitle = parsed.normalizedTitle,
            year = parsed.year,
            directImdbId = null,
        )
        val matches = ArrayList<Pair<Kind, String>>()
        for (kind in kinds) {
            val candidates = searchCinemeta(kind, parsed.cleanTitle)
            val id = TitleMatcher.pickBestMatch(parsedTitle, kind, candidates)
            if (id != null) {
                matches += kind to id
            }
        }
        return when (matches.size) {
            0 -> null
            1 -> matches[0]
            // Both Movie and Series matched ambiguously with no episode/film hint: skip rather than guess wrong.
            else -> null
        }
    }

    private suspend fun searchCinemeta(kind: Kind, query: String): List<MetaCandidate> {
        val type = if (kind == Kind.MOVIE) "movie" else "series"
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val url = "$cinemetaBase/catalog/$type/top/search=$encoded.json"
        val root = fetchJsonObject(url) ?: return emptyList()
        val metas = root["metas"] as? JsonArray ?: return emptyList()
        return metas.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("imdb_id") ?: obj.str("id") ?: return@mapNotNull null
            val name = obj.str("name") ?: return@mapNotNull null
            val year = TitleMatcher.extractYear(obj.str("releaseInfo"), obj.str("year"))
            val aliases = (obj["aliases"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { a -> a.isNotEmpty() } }
                .orEmpty()
            MetaCandidate(id = id, type = obj.str("type") ?: type, name = name, year = year, aliases = aliases)
        }
    }

    private suspend fun fetchMetaArtwork(
        addonBase: String,
        kind: Kind,
        imdbId: String,
        episode: ParsedEpgEpisode?,
    ): ResolvedHomeArtwork? {
        val type = if (kind == Kind.MOVIE) "movie" else "series"
        val url = "${addonBase.trimEnd('/')}/meta/$type/$imdbId.json"
        val root = fetchJsonObject(url) ?: return null
        val meta = root["meta"] as? JsonObject ?: return null

        // For TV episodes with exact season/episode match, prefer the episode's landscape thumbnail.
        if (kind == Kind.SERIES && episode != null) {
            val videos = meta["videos"] as? JsonArray
            val matchedThumb = videos
                ?.asSequence()
                ?.mapNotNull { it as? JsonObject }
                ?.firstOrNull { v ->
                    val s = v.int("season")
                    val ep = v.int("episode") ?: v.int("number")
                    s == episode.season && ep == episode.episode
                }
                ?.str("thumbnail")
            acceptCandidate(matchedThumb, HomeArtSource.CINEMETA_EPISODE)?.let { return it }
        }

        acceptCandidate(meta.str("background"), HomeArtSource.CINEMETA_BACKDROP)?.let { return it }
        return null
    }

    private suspend fun resolveFromTmdb(
        apiKey: String,
        parsed: ParsedEpgProgramme,
        kinds: List<Kind>,
    ): ResolvedHomeArtwork? {
        val found = ArrayList<Pair<Kind, com.matflixtv.app.data.addons.TmdbArtworkMatch>>()
        for (kind in kinds) {
            val m = try {
                tmdbClient.searchBackdrop(apiKey, series = kind == Kind.SERIES, title = parsed.cleanTitle, year = parsed.year)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "TMDB search failed: ${e.javaClass.simpleName}")
                null
            }
            if (m != null) found += kind to m
        }
        val (matchedKind, match) = when (found.size) {
            1 -> found[0]
            else -> return null
        }

        if (matchedKind == Kind.SERIES && parsed.episode != null) {
            val still = try {
                tmdbClient.episodeStill(apiKey, match.tmdbId, parsed.episode.season, parsed.episode.episode)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            acceptCandidate(still, HomeArtSource.TMDB_EPISODE)?.let { return it }
        }

        acceptCandidate(match.backdropUrl, HomeArtSource.TMDB_BACKDROP)?.let { return it }
        return null
    }

    private suspend fun fetchJsonObject(url: String): JsonObject? {
        synchronized(jsonCacheLock) {
            val cached = jsonCache[url]
            if (cached != null && now() - cached.updatedAt < JSON_CACHE_TTL_MS) {
                return cached.obj
            }
        }
        val fresh = withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val body = resp.body?.string()?.takeIf { it.isNotBlank() } ?: return@withContext null
                    json.parseToJsonElement(body) as? JsonObject
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        synchronized(jsonCacheLock) {
            jsonCache[url] = JsonCacheEntry(fresh, now())
        }
        return fresh
    }

    /** Trims in-memory artwork lookup caches under memory pressure. */
    fun trimMemory(aggressive: Boolean = false) {
        synchronized(jsonCacheLock) { jsonCache.clear() }
        failedImageUrls.clear()
        rejectedLandscapeUrls.clear()
        if (aggressive) {
            synchronized(cacheLock) { resolutionCache.clear() }
            aspectCache.clear()
            synchronized(addonsLock) {
                cachedExtraAddons = null
                extraAddonsFetchedAt = 0L
            }
        }
    }

    /** Redacted cache entry counts for diagnostics: (resolutions, jsonEntries, aspectEntries). */
    fun cacheStats(): Triple<Int, Int, Int> {
        val resCount = synchronized(cacheLock) { resolutionCache.size }
        val jsonCount = synchronized(jsonCacheLock) { jsonCache.size }
        return Triple(resCount, jsonCount, aspectCache.size)
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val TAG = "HomeEpgArtwork"
        private const val MAX_CONCURRENT_LOOKUPS = 3
        private const val MAX_CACHE_ENTRIES = 256
        private const val MAX_JSON_CACHE_ENTRIES = 64
        private const val MAX_ASPECT_ENTRIES = 512
        private const val MAX_PREFETCH_BATCH = 3
        private const val POSITIVE_TTL_MS = 12 * 60 * 60_000L
        private const val NEGATIVE_TTL_MS = 20 * 60_000L
        private const val FAILED_URL_TTL_MS = 30 * 60_000L
        private const val JSON_CACHE_TTL_MS = 15 * 60_000L
        private const val EXTRA_ADDONS_TTL_MS = 15 * 60_000L
    }
}
