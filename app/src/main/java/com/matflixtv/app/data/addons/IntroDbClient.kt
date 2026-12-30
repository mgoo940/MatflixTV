package com.matflixtv.app.data.addons

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Validated intro and recap skip windows (milliseconds) returned by IntroDB for a single episode. */
data class IntroDbSegments(
    val intro: LongRange? = null,
    val recap: LongRange? = null,
) {
    val isEmpty: Boolean get() = intro == null && recap == null
}

/**
 * Optional, privacy-respecting IntroDB client for TV series episodes.
 *
 * Only sends `(imdb_id, season, episode)` to `api.introdb.app` — never sends IPTV server URLs,
 * credentials, account details, movie titles, or live TV channel data.
 * Responses (both hits and misses) are kept in a bounded LRU cache so repeated episode opens
 * avoid redundant network requests.
 */
class IntroDbClient(
    http: OkHttpClient,
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL.toHttpUrl(),
    private val maxCacheEntries: Int = MAX_CACHE_ENTRIES,
) {
    private val client: OkHttpClient = http.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, IntroDbSegments>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntroDbSegments>?): Boolean =
            size > maxCacheEntries
    }

    /**
     * Fetches validated intro/recap ranges for a single TV series episode.
     * Returns an empty [IntroDbSegments] on invalid inputs, network failure, HTTP errors, or missing data.
     * Propagates [CancellationException] so episode switches cancel cleanly.
     */
    suspend fun segments(imdbId: String, season: Int, episode: Int): IntroDbSegments {
        val cleanImdb = normalizeImdbId(imdbId) ?: return EMPTY
        if (season <= 0 || episode <= 0) return EMPTY
        val key = "$cleanImdb:$season:$episode"
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }

        val result = try {
            withContext(Dispatchers.IO) {
                val url = baseUrl.newBuilder()
                    .addPathSegments("segments")
                    .addQueryParameter("imdb_id", cleanImdb)
                    .addQueryParameter("season", season.toString())
                    .addQueryParameter("episode", episode.toString())
                    .build()
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        // Cache 404 misses; leave transient 5xx/429 uncached so a later attempt can recover.
                        if (resp.code == 404) return@withContext EMPTY to true
                        return@withContext EMPTY to false
                    }
                    val body = resp.body?.string().orEmpty()
                    parseSegments(body) to true
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            android.util.Log.d("IntroDbClient", "IntroDB lookup unavailable for $key: ${t.javaClass.simpleName}")
            EMPTY to false
        }

        val (segments, shouldCache) = result
        if (shouldCache) {
            synchronized(cacheLock) {
                cache[key] = segments
            }
        }
        return segments
    }

    internal fun parseSegments(body: String): IntroDbSegments {
        if (body.isBlank()) return EMPTY
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return EMPTY
        val noIntro = root["no_intro"]?.jsonPrimitive?.booleanOrNull == true
        val noRecap = root["no_recap"]?.jsonPrimitive?.booleanOrNull == true
        val intro = if (noIntro) null else parseRange(root["intro"] as? JsonObject)
        val recap = if (noRecap) null else parseRange(root["recap"] as? JsonObject)
        return IntroDbSegments(intro = intro, recap = recap)
    }

    private fun parseRange(obj: JsonObject?): LongRange? {
        if (obj == null) return null
        val startMs = obj["start_ms"]?.jsonPrimitive?.longOrNull
            ?: obj["start_sec"]?.jsonPrimitive?.doubleOrNull?.let { (it * 1000.0).toLong() }
            ?: return null
        val endMs = obj["end_ms"]?.jsonPrimitive?.longOrNull
            ?: obj["end_sec"]?.jsonPrimitive?.doubleOrNull?.let { (it * 1000.0).toLong() }
            ?: return null
        val lengthMs = endMs - startMs
        if (startMs < 0L || endMs <= startMs) return null
        if (lengthMs < MIN_SEGMENT_MS || lengthMs > MAX_SEGMENT_MS) return null
        return startMs..endMs
    }

    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.introdb.app/"
        private const val CALL_TIMEOUT_SECONDS = 5L
        private const val MAX_CACHE_ENTRIES = 128
        private const val MIN_SEGMENT_MS = 2_000L
        private const val MAX_SEGMENT_MS = 15 * 60_000L
        private val IMDB_REGEX = Regex("^tt\\d{5,12}$", RegexOption.IGNORE_CASE)
        val EMPTY = IntroDbSegments()

        fun normalizeImdbId(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val extracted = TitleMatcher.extractImdbId(raw) ?: raw.trim()
            val lower = extracted.lowercase()
            return lower.takeIf { IMDB_REGEX.matches(it) }
        }
    }
}
