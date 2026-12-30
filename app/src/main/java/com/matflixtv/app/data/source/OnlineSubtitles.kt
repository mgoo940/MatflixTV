package com.matflixtv.app.data.source

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/** #133: subtitles fetched from OpenSubtitles or SubDL with the user's own API key, added to a movie/episode at play. */
enum class OnlineSubs { OFF, OPENSUBTITLES, SUBDL }

/**
 * A playlist title as subtitle sites and TMDB name films: without its tags ("EN - ", "|EN| ", stacked "4K-NF - " / "4K TOP - "),
 * its "(2020)" year and anything after it (" HEVC"), and a last "(Original title)".
 */
fun subtitleQuery(name: String): String {
    var t = if ('(' in name || '[' in name) name.replace(YEAR_ON, "") else name
    if (':' in t || '|' in t || '-' in t || '[' in t) {
        while (true) {
            val n = t.replace(TAGS, "")
            if (n == t) break
            t = n
        }
    }
    if (')' in t) t = t.replace(LAST_BRACKET, "")
    return t.replace(QUALITY, "").trim()
}
private val YEAR_ON = Regex("\\s*[(\\[](?:19|20)\\d{2}[)\\]].*$")
// The separator needs a space after it, so "WALL-E" keeps its dash.
private val TAGS = Regex("^\\s*(\\|[^|]{1,6}\\||\\[[^]]{1,6}]|([A-Z0-9+]{2,4}[\\s-]+)*[A-Z0-9+]{2,4}\\s*[-:|]\\s+)\\s*")
private val LAST_BRACKET = Regex("\\s*\\([^()]*\\)\\s*$")
private val QUALITY = Regex("(\\s+(HEVC|H\\.?265|x265|4K|UHD|HDR|FHD|HD|SD|\\d{3,4}p))+\\s*$", RegexOption.IGNORE_CASE)

class OnlineSubtitles(private val http: OkHttpClient, private val cacheDir: File) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The best match in [language] (ISO 639-1) saved to the cache, or none; never throws, gives up after a few seconds. */
    suspend fun find(source: OnlineSubs, key: String, title: String, year: Int?, season: Int?, episode: Int?, language: String): List<SideSubtitle> {
        if (source == OnlineSubs.OFF || key.isBlank() || title.isBlank()) return emptyList()
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = when (source) {
                        OnlineSubs.OPENSUBTITLES -> openSubtitles(key.trim(), title, year, season, episode, language)
                        OnlineSubs.SUBDL -> subdl(key.trim(), title, year, season, episode, language)
                        OnlineSubs.OFF -> null
                    } ?: return@runCatching emptyList()
                    val f = File(cacheDir, "online-subs").apply { mkdirs() }.let { File(it, "${source.name.lowercase()}-$language.srt") }
                    f.writeBytes(bytes)
                    listOf(SideSubtitle(android.net.Uri.fromFile(f).toString(), "application/x-subrip", language, source.label))
                }.onFailure { Log.i(TAG, "No online subtitles: $it") }.getOrDefault(emptyList())
            }
        } ?: emptyList()
    }

    private fun openSubtitles(key: String, title: String, year: Int?, season: Int?, episode: Int?, lang: String): ByteArray? {
        val url = "$OS_API/subtitles".toHttpUrl().newBuilder().addQueryParameter("query", title).addQueryParameter("languages", lang).apply {
            if (season != null && episode != null) { addQueryParameter("season_number", "$season"); addQueryParameter("episode_number", "$episode") }
            else if (year != null) addQueryParameter("year", "$year")
        }.build()
        val found = get(Request.Builder().url(url).osHeaders(key).build()) ?: return null
        val fileId = json.parseToJsonElement(found).jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("attributes")?.jsonObject?.get("files")?.jsonArray?.firstOrNull()?.jsonObject?.get("file_id")?.jsonPrimitive?.longOrNull ?: return null
        val dl = get(Request.Builder().url("$OS_API/download").osHeaders(key)
            .post("""{"file_id":$fileId}""".toRequestBody("application/json".toMediaType())).build()) ?: return null
        val link = (json.parseToJsonElement(dl) as? JsonObject)?.get("link")?.jsonPrimitive?.contentOrNull ?: return null
        return bytes(Request.Builder().url(link).build())
    }

    private fun subdl(key: String, title: String, year: Int?, season: Int?, episode: Int?, lang: String): ByteArray? {
        val tv = season != null && episode != null
        val url = "$SUBDL_API/subtitles".toHttpUrl().newBuilder().addQueryParameter("api_key", key).addQueryParameter("film_name", title)
            .addQueryParameter("languages", lang.uppercase()).addQueryParameter("type", if (tv) "tv" else "movie").apply {
                if (tv) { addQueryParameter("season_number", "$season"); addQueryParameter("episode_number", "$episode") }
                else if (year != null) addQueryParameter("year", "$year")
            }.build()
        val found = get(Request.Builder().url(url).build()) ?: return null
        // Series results mix single episodes with whole-season packs: the episode's own file first.
        val subs = json.parseToJsonElement(found).jsonObject["subtitles"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val exact = subs.firstOrNull { tv && it["episode"]?.jsonPrimitive?.contentOrNull == "$episode" }
        val path = (exact ?: subs.firstOrNull())?.get("url")?.jsonPrimitive?.contentOrNull ?: return null
        val zip = bytes(Request.Builder().url("$SUBDL_DL$path").build()) ?: return null
        return firstSrt(zip, if (tv && exact == null) episodeTag(season!!, episode!!) else null)
    }

    private fun Request.Builder.osHeaders(key: String) = header("Api-Key", key).header("User-Agent", OS_UA).header("Accept", "application/json")
    private fun get(r: Request): String? = http.newCall(r).execute().use { if (it.isSuccessful) it.body?.string() else null.also { _ -> Log.i(TAG, "${r.url.host} ${it.code}") } }
    private fun bytes(r: Request): ByteArray? = http.newCall(r).execute().use { if (it.isSuccessful) it.body?.bytes() else null }

    private companion object {
        const val TAG = "MatflixSubs"
        const val TIMEOUT_MS = 6_000L
        const val OS_API = "https://api.opensubtitles.com/api/v1"
        val OS_UA = "Matflix TV v${com.matflixtv.app.BuildConfig.VERSION_NAME}"
        const val SUBDL_API = "https://api.subdl.com/api/v1"
        const val SUBDL_DL = "https://dl.subdl.com"
        val OnlineSubs.label get() = if (this == OnlineSubs.SUBDL) "SubDL" else "OpenSubtitles"
    }
}

/** S01E02 or 1x02 in a file name, for picking an episode out of a season pack. */
internal fun episodeTag(season: Int, episode: Int) = Regex("(?i)(s0*$season\\W?e0*$episode|\\b0*${season}x0*$episode)(?!\\d)")

/** The first .srt in a zip (SubDL serves zips) whose name matches [episode] when given (picking one out of a season pack). */
internal fun firstSrt(zip: ByteArray, episode: Regex? = null): ByteArray? = java.util.zip.ZipInputStream(zip.inputStream()).use { z ->
    generateSequence { z.nextEntry }.firstOrNull { it.name.endsWith(".srt", ignoreCase = true) && (episode == null || episode.containsMatchIn(it.name)) }?.let { z.readBytes() }
}
