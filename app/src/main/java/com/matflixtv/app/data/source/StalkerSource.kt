package com.matflixtv.app.data.source

import com.matflixtv.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder

/** A Stalker portal problem; [message] is shown to the user as is. */
class StalkerException(message: String, @androidx.annotation.StringRes override val resId: Int? = null, override val args: List<Any> = emptyList()) : Exception(message), UiMessage

/** The box identity a Stalker portal knows the user by. Stored as provider username = MAC, password = "serial\ndeviceId[\ndeviceId2[\nmodel]]". */
data class StalkerLogin(
    val mac: String, val serial: String? = null, val deviceId: String? = null,
    val deviceId2: String? = null, val model: String? = null,
) {
    fun packed(): String? = listOf(serial, deviceId, deviceId2, model).map { it.orEmpty().trim() }
        .dropLastWhile { it.isEmpty() }.takeIf { it.isNotEmpty() }?.joinToString("\n")

    companion object {
        fun from(username: String?, password: String?) = password.orEmpty().split('\n', limit = 4).map { it.trim().ifEmpty { null } }.let {
            StalkerLogin(username.orEmpty().trim().uppercase(), it[0], it.getOrNull(1), it.getOrNull(2), it.getOrNull(3))
        }
    }
}

private val MAC = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")
fun isValidMac(mac: String) = MAC.matches(mac.trim().uppercase())

/** The portal root: what is left after the usual client paths (`/c/`, `/portal.php`, `/stalker_portal/…`). */
fun portalBase(url: String): String {
    var u = url.trim().trimEnd('/')
    for (suffix in listOf("/c", "/portal.php", "/server/load.php", "/stalker_portal")) u = u.removeSuffix(suffix).trimEnd('/')
    return u
}

/** Saved links hold no token or MAC: `stalker://<providerId>/<itv|vod>?cmd=…[&series=n]`, resolved per play with create_link. */
data class StalkerLink(val providerId: Long, val module: String, val cmd: String, val series: Int? = null) {
    override fun toString() = "stalker://$providerId/$module?cmd=" + URLEncoder.encode(cmd, "UTF-8") + (series?.let { "&series=$it" } ?: "")

    companion object {
        fun parse(s: String): StalkerLink? {
            if (!s.startsWith("stalker://")) return null
            val rest = s.removePrefix("stalker://")
            val id = rest.substringBefore('/').toLongOrNull() ?: return null
            val module = rest.substringAfter('/').substringBefore('?')
            val q = rest.substringAfter('?', "").split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
            return StalkerLink(id, module, q["cmd"] ?: return null, q["series"]?.toIntOrNull())
        }
    }
}

fun isStalkerLink(s: String) = s.startsWith("stalker://")

private val STREAM_URL = Regex("""(?:^|\s)((?:https?|rtmp|rtsp|udp)://\S+)""")
/** `ffmpeg http://…` / `auto http://…` → the URL; null if there is none. */
internal fun cmdUrl(cmd: String?): String? = cmd?.let { STREAM_URL.find(it.trim())?.groupValues?.get(1) }

private val EMPTY_STREAM = Regex("""([?&]stream=)(?=&|$)""")
/** Some portals' create_link answers with the stream number left out (`…live.php?mac=…&stream=&…`), which their server refuses: it's in the channel's own [cmd]. */
internal fun withStreamId(url: String, cmd: String): String {
    val id = Regex("""[?&]stream=([^&\s]+)""").find(cmd)?.groupValues?.get(1) ?: return url
    return EMPTY_STREAM.replace(url) { it.groupValues[1] + id }
}

private const val MAG_AGENT = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3"

/** One portal session: finds the endpoint, handshakes, and handshakes again once when the token stops working. */
class StalkerClient(
    private val portalUrl: String,
    private val login: StalkerLogin,
    private val http: OkHttpClient,
    userAgent: String?,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {
    /** Where the portal is: the typed address, or where that one forwards to (see [handshake]). */
    @Volatile var base = portalBase(portalUrl); private set
    val agent = userAgent ?: MAG_AGENT
    private val mutex = Mutex()
    private var endpoint: String? = null
    private var token: String? = null

    private class Expired : Exception()

    /** The `js` part of the answer to [params] (type, action, …). */
    suspend fun call(vararg params: Pair<String, String>): JsonElement = call(params.toList(), ::readJs)

    /** Every live channel in one answer; empty when the portal doesn't offer that (callers then page per genre). */
    suspend fun allChannels(): List<StalkerChannelRow> = call(listOf("type" to "itv", "action" to "get_all_channels"), ::readAllChannels)

    /** Like [call], with [read] turning the answer into a value; it throws [Expired] when the answer isn't one. */
    private suspend fun <T> call(params: List<Pair<String, String>>, read: (okhttp3.ResponseBody) -> T): T {
        val (ep, tok) = session(null)
        return try { request(ep, tok, params, read) } catch (e: Expired) {
            val (ep2, tok2) = session(tok) // the token ran out or the portal restarted: one fresh login, then give up
            try { request(ep2, tok2, params, read) } catch (e: Expired) { throw StalkerException("The portal stopped accepting this box. Check the MAC address.", R.string.set_b_st_stopped) }
        }
    }

    /** The current session, or a new one if there is none or [stale] is the token that just failed. */
    private suspend fun session(stale: String?): Pair<String, String> = mutex.withLock {
        val ep = endpoint; val tok = token
        if (ep != null && tok != null && tok != stale) return@withLock ep to tok
        handshake().also { (e, t) -> endpoint = e; token = t }
    }

    private suspend fun handshake(): Pair<String, String> {
        if (base.toHttpUrlOrNull() == null) throw StalkerException("Enter the portal address, e.g. http://portal.example.com/c/", R.string.set_b_st_enter_address)
        return try { handshakeAt(base) } catch (e: StalkerException) {
            if (e.resId != R.string.set_b_st_none_found) throw e
            val to = forwardedTo() ?: throw e
            base = to
            handshakeAt(to)
        }
    }

    /**
     * The portal root a web forwarder sends [portalUrl] to, when that is somewhere else: forwarders answer every path with
     * the real portal's start page, so only its final address tells where the portal is (email 18 Dec).
     */
    private suspend fun forwardedTo(): String? = withContext(Dispatchers.IO) {
        try {
            val end = http.newCall(Request.Builder().url(portalUrl.trim()).header("User-Agent", agent).build()).execute().use { it.request.url }
            val page = end.newBuilder().query(null).fragment(null).apply { if ('.' in end.pathSegments.last()) setPathSegment(end.pathSize - 1, "") }.build()
            portalBase(page.toString()).takeIf { it != base }
        } catch (e: IOException) { null } catch (e: IllegalArgumentException) { null }
    }

    private suspend fun handshakeAt(base: String): Pair<String, String> {
        var last: Exception? = null
        for (path in listOf("/portal.php", "/server/load.php", "/stalker_portal/server/load.php")) {
            val ep = base + path
            val js = try { request(ep, null, listOf("type" to "stb", "action" to "handshake", "token" to "", "prehash" to "0")) }
                catch (e: Expired) { last = e; continue } catch (e: IOException) { last = e; continue }
            val tok = (js as? JsonObject)?.str("token") ?: continue
            profile(ep, tok)
            return ep to tok
        }
        throw if (last is IOException && last.message?.startsWith("HTTP") != true) StalkerException("Couldn't reach the portal: ${last.message}", R.string.set_b_st_unreachable, listOf(last.message ?: "")).apply { initCause(last) }
            else StalkerException("No Stalker portal found at $base", R.string.set_b_st_none_found, listOf(base))
    }

    private suspend fun profile(ep: String, tok: String) {
        val id = login.deviceId.orEmpty()
        val js = try {
            request(ep, tok, listOf("type" to "stb", "action" to "get_profile", "hd" to "1", "ver" to "ImageDescription: 0.2.18-r23-250; ImageDate: Wed Aug 29 10:49:53 EEST 2018; PORTAL version: 5.6.2; API Version: JS API version: 343; STB API version: 146; Player Engine version: 0x58c",
                "num_banks" to "2", "sn" to login.serial.orEmpty(), "stb_type" to (login.model ?: "MAG250"), "image_version" to "218", "video_out" to "hdmi",
                "device_id" to id, "device_id2" to (login.deviceId2 ?: id), "signature" to "", "auth_second_step" to "1", "hw_version" to "1.7-BD-00", "not_valid_token" to "0"))
        } catch (e: Expired) { throw StalkerException("The portal didn't accept this MAC address", R.string.set_b_st_mac) }
        val o = js as? JsonObject ?: throw StalkerException("The portal didn't accept this MAC address", R.string.set_b_st_mac)
        (o.str("block_msg") ?: o.str("msg").takeIf { o.str("id") == null })?.let { raw ->
            val it = raw.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()
            // Refused with no serial typed: many portals tie the MAC to one, and the form has the fields.
            throw StalkerException("Portal: $it", if (login.serial == null) R.string.set_b_st_portal_says_ids else R.string.set_b_st_portal_says, listOf(it))
        }
    }

    private suspend fun request(ep: String, tok: String?, params: List<Pair<String, String>>): JsonElement = request(ep, tok, params, ::readJs)

    private fun readJs(body: okhttp3.ResponseBody): JsonElement {
        val text = body.string()
        if ("Authorization failed" in text) throw Expired()
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: throw Expired() // HTML/text: not (or no longer) logged in
        return root["js"] ?: JsonNull
    }

    /**
     * get_all_channels read straight from the stream into small rows: a big portal's list as one string and JSON tree
     * took 200+ MB and crashed 384 MB boxes (email 10 Dec). Not JSON: Expired, as for [readJs]; JSON of another shape: empty.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun readAllChannels(body: okhttp3.ResponseBody): List<StalkerChannelRow> {
        val source = body.source()
        val head = source.peek().apply { request(256) }.buffer.snapshot().utf8().trimStart()
        if (!head.startsWith("{") || "Authorization failed" in head) throw Expired()
        return try { json.decodeFromStream(StalkerAllChannels.serializer(), source.inputStream()).js?.data.orEmpty() }
            catch (e: kotlinx.serialization.SerializationException) { emptyList() }
    }

    private suspend fun <T> request(ep: String, tok: String?, params: List<Pair<String, String>>, read: (okhttp3.ResponseBody) -> T): T = withContext(Dispatchers.IO) {
        val url = ep.toHttpUrl().newBuilder().apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
            addQueryParameter("JsHttpRequest", "1-xml")
        }.build()
        val req = Request.Builder().url(url)
            .header("User-Agent", agent)
            .header("X-User-Agent", "Model: ${login.model ?: "MAG250"}; Link: WiFi")
            .header("Referer", "$base/c/")
            .header("Cookie", "mac=${URLEncoder.encode(login.mac, "UTF-8")}; stb_lang=en; timezone=${URLEncoder.encode(java.util.TimeZone.getDefault().id, "UTF-8")}")
            .apply { tok?.let { header("Authorization", "Bearer $it") } }
            .build()
        for (attempt in 0..RATE_LIMIT_RETRIES) {
            val wait = http.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) throw Expired()
                // 429 = "too many requests" (#161): back off and ask again instead of failing the whole import
                if (resp.code == 429 && attempt < RATE_LIMIT_RETRIES) slowDown(rateLimitWait(resp.header("Retry-After"), attempt))
                else {
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    return@withContext read(resp.body!!)
                }
            }
            kotlinx.coroutines.delay(wait)
        }
        error("unreachable: the last attempt returns or throws")
    }

    private val pace = Mutex()
    /** Milliseconds between list pages once the portal has said "too many requests"; 0 = as fast as they come. */
    @Volatile private var gap = 0L
    @Volatile private var pausedUntil = 0L

    /** A 429 slows every list page down from then on, not only the one refused: the others kept hitting the limit until one ran out of tries (emails 17 and 18 Dec). */
    @Synchronized private fun slowDown(wait: Long): Long {
        val now = System.currentTimeMillis()
        if (now >= pausedUntil) gap = (gap * 2).coerceIn(250, 2000) // once per pause, however many pages were refused together
        pausedUntil = maxOf(pausedUntil, now + wait)
        return pausedUntil - now
    }

    /** Every row of a paged `get_ordered_list`, four pages at a time (one by one after a 429). */
    suspend fun paged(vararg params: Pair<String, String>): List<JsonObject> {
        suspend fun page(p: Int): JsonObject? {
            if (gap > 0) pace.withLock { kotlinx.coroutines.delay(maxOf(gap, pausedUntil - System.currentTimeMillis())) }
            return call(*params, "action" to "get_ordered_list", "p" to "$p") as? JsonObject
        }
        val first = page(1) ?: return emptyList()
        val rows = first.rows().toMutableList()
        val perPage = first.str("max_page_items")?.toIntOrNull()?.takeIf { it > 0 } ?: rows.size.takeIf { it > 0 } ?: return rows
        val total = first.str("total_items")?.toIntOrNull() ?: return rows
        val pages = (total + perPage - 1) / perPage
        // shortcut: the whole VOD list is imported (portals give 10–20 rows a page); load per category on demand if that is too slow.
        (2..pages).chunked(4).forEach { chunk ->
            val got = coroutineScope { chunk.map { async { page(it)?.rows().orEmpty() } }.awaitAll() }
            got.forEach { rows += it }
            if (got.any { it.isEmpty() }) return rows // the portal ran out early
        }
        return rows
    }

    /** create_link: the playable URL for a saved [link]. */
    suspend fun createLink(link: StalkerLink): String {
        var lost: IOException? = null
        val js = try {
            call("type" to link.module, "action" to "create_link", "cmd" to link.cmd, "series" to (link.series?.toString() ?: ""),
                "forced_storage" to "undefined", "disable_ad" to "0", "download" to "0")
        } catch (e: StalkerException) { throw e } catch (e: IOException) { android.util.Log.w("Stalker", "create_link failed: ${e.message}"); lost = e; null }
        val fallback = cmdUrl(link.cmd)?.takeIf { "localhost" !in it } // some portals' cmd is already the stream
        return cmdUrl((js as? JsonObject)?.str("cmd"))?.let { withStreamId(it, link.cmd) } ?: fallback ?: throw StalkerException("The portal didn't give a stream link for this item", R.string.set_b_st_no_link).apply { lost?.let(::initCause) }
    }
}

internal const val RATE_LIMIT_RETRIES = 6

/** Milliseconds to wait after a 429: the portal's Retry-After (seconds, capped at 60) or 2, 4, 8… s. */
internal fun rateLimitWait(retryAfter: String?, attempt: Int): Long =
    retryAfter?.trim()?.toLongOrNull()?.coerceIn(1, 60)?.times(1000) ?: (2000L shl attempt.coerceAtMost(4))

private fun String.toHttpUrlOrNull() = runCatching { toHttpUrl() }.getOrNull()

internal fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
private fun JsonObject.rows(): List<JsonObject> = (this["data"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonElement.list(): List<JsonObject> = when (this) {
    is JsonArray -> mapNotNull { it as? JsonObject }
    is JsonObject -> rows() // get_all_channels: {"data":[…]}
    else -> emptyList()
}

/** A Stalker/Ministra portal as a playlist (spec 2026-11-15-stalker-portal-design). One instance per sync. */
class StalkerSource(
    private val providerId: Long,
    private val client: StalkerClient,
    /** Movies switched off for this playlist: the film pages are then read only if its series are in them. */
    private val moviesOff: Boolean = false,
) : PlaylistSource {

    private fun logo(s: String?): String? = when {
        s == null -> null
        s.startsWith("http") -> s
        s.startsWith("/") -> client.base.toHttpUrl().resolve(s)?.toString()
        else -> null
    }

    private fun categories(js: JsonElement, kind: Kind, prefix: String = "") = js.list().mapNotNull { c ->
        val id = c.str("id")?.takeIf { it != "*" } ?: return@mapNotNull null
        Category(prefix + id, c.str("title") ?: id, kind)
    }

    override suspend fun liveCategories() = categories(client.call("type" to "itv", "action" to "get_genres"), Kind.LIVE)

    override suspend fun liveChannels(): List<Channel> {
        val all = try { client.allChannels() } catch (e: java.io.IOException) { emptyList() }
        val genres = liveCategories().map { it.remoteId }
        val rows = if (all.isEmpty()) genres.flatMap { genre(it) } else all + leftOut(all, genres)
        return rows.mapNotNull { r ->
            val id = r.id ?: return@mapNotNull null
            val cmd = r.cmd ?: return@mapNotNull null
            Channel(id, r.genre, r.name ?: id, logo(r.logo), r.number?.toIntOrNull(), r.xmltvId, StalkerLink(providerId, "itv", cmd).toString())
        }
    }

    private suspend fun genre(id: String) = client.paged("type" to "itv", "genre" to id).map { r ->
        StalkerChannelRow(r.str("id"), r.str("name"), r.str("cmd"), r.str("tv_genre_id") ?: id, r.str("logo"), r.str("number"), r.str("xmltv_id"))
    }

    /**
     * Some portals leave censored genres (often adult ones) out of get_all_channels and only give them per genre
     * (email 12 Dec: "For Adults", 0 channels on a Stalker portal). Each empty genre is asked once, as for Xtream.
     */
    private suspend fun leftOut(all: List<StalkerChannelRow>, genres: List<String>): List<StalkerChannelRow> {
        val have = all.mapNotNullTo(HashSet()) { it.genre }
        val seen = all.mapNotNullTo(HashSet()) { it.id }
        // shortcut: at most 40 empty genres asked, so a portal full of empty ones isn't hit hundreds of times; raise if one needs more.
        val empty = genres.filter { it !in have }.take(40)
        return empty.flatMap { id ->
            try { genre(id) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyList() }
        }.filter { it.id != null && seen.add(it.id) }
            .also { if (it.isNotEmpty()) android.util.Log.i("Stalker", "${it.size} live channels only given per genre (${empty.size} asked)") }
    }

    private class Vod(val categories: List<Category>, val movies: List<Movie>, val series: List<Series>, val seriesCategories: List<Category>)
    private val vodMutex = Mutex()
    private var vod: Vod? = null

    /** VOD lists once per instance: movies and the old-style series (is_series=1) come from the same pages. */
    private suspend fun vod(): Vod = vodMutex.withLock {
        vod ?: run {
            val cats = categories(client.call("type" to "vod", "action" to "get_categories"), Kind.MOVIE)
            val movies = ArrayList<Movie>(); val series = ArrayList<Series>(); val seriesCats = LinkedHashSet<Category>()
            cats.forEach { c ->
                client.paged("type" to "vod", "category" to c.remoteId, "sortby" to "added").forEach { r ->
                    val id = r.str("id") ?: return@forEach
                    val name = r.str("name") ?: r.str("o_name") ?: id
                    if (r.str("is_series") == "1") {
                        series += Series("vod:$id", "vod:${c.remoteId}", name, logo(r.str("screenshot_uri")), r.str("year")?.let(::yearOf), r.str("rating_imdb")?.toDoubleOrNull(), addedMs(r.str("added")))
                        seriesCats += Category("vod:${c.remoteId}", c.name, Kind.SERIES)
                    } else {
                        val cmd = r.str("cmd") ?: return@forEach
                        movies += Movie(id, c.remoteId, name, logo(r.str("screenshot_uri")), r.str("year")?.let(::yearOf),
                            r.str("rating_imdb")?.toDoubleOrNull(), StalkerLink(providerId, "vod", cmd).toString(), addedMs(r.str("added")))
                    }
                }
            }
            Vod(cats, movies, series, seriesCats.toList()).also { vod = it }
        }
    }

    override suspend fun vodCategories() = vod().categories
    override suspend fun movies() = vod().movies
    override suspend fun movieDetail(id: String): MovieDetail =
        throw UnsupportedOperationException("Stalker movies have no detail call") // VodViewModel doesn't ask (spec)

    /** Older portals have no series module: then only the VOD ones. */
    private suspend fun <T> optional(block: suspend () -> List<T>): List<T> =
        try { block() } catch (e: StalkerException) { throw e } catch (e: Exception) { emptyList() }

    private suspend fun ownSeriesCategories() = optional { categories(client.call("type" to "series", "action" to "get_categories"), Kind.SERIES) }

    /** Series mixed into the film pages; with Movies off and a series module, not worth reading every film for. */
    private suspend fun vodForSeries(own: List<Category>): Vod? = if (moviesOff && own.isNotEmpty()) null else vod()

    override suspend fun seriesCategories() = ownSeriesCategories().let { it + vodForSeries(it)?.seriesCategories.orEmpty() }

    override suspend fun series(): List<Series> {
        val cats = ownSeriesCategories()
        val own = optional {
            cats.flatMap { c ->
                client.paged("type" to "series", "category" to c.remoteId).mapNotNull { r ->
                    val id = r.str("id") ?: return@mapNotNull null
                    Series(id, c.remoteId, r.str("name") ?: id, logo(r.str("screenshot_uri")), r.str("year")?.let(::yearOf), r.str("rating_imdb")?.toDoubleOrNull())
                }
            }
        }
        return own + vodForSeries(cats)?.series.orEmpty()
    }

    override suspend fun seriesDetail(id: String): SeriesDetail {
        val module = if (id.startsWith("vod:")) "vod" else "series"
        val movieId = id.removePrefix("vod:")
        val seasons = client.paged("type" to module, "movie_id" to movieId, "season_id" to "0", "episode_id" to "0")
        val episodes = seasons.flatMapIndexed { i, s ->
            val seasonNo = s.str("season_number")?.toIntOrNull() ?: s.str("name")?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() } ?: (i + 1)
            val numbers = (s["series"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }.orEmpty()
            val seasonCmd = s.str("cmd")
            if (numbers.isNotEmpty() && seasonCmd != null) numbers.map { n ->
                // Old style: the season's cmd plus series=<episode>.
                Episode("${s.str("id")}:$n", seasonNo, n, "Episode $n", null, null, null, StalkerLink(providerId, "vod", seasonCmd, n).toString())
            } else client.paged("type" to module, "movie_id" to movieId, "season_id" to (s.str("id") ?: return@flatMapIndexed emptyList()), "episode_id" to "0")
                .mapIndexedNotNull { j, e ->
                    val cmd = e.str("cmd") ?: return@mapIndexedNotNull null
                    val n = e.str("series_number")?.toIntOrNull() ?: (j + 1)
                    Episode(e.str("id") ?: "${s.str("id")}:$n", seasonNo, n, e.str("name") ?: "Episode $n", e.str("description"),
                        logo(e.str("screenshot_uri")), null, StalkerLink(providerId, "vod", cmd).toString())
                }
        }.distinctBy { it.remoteId }.sortedWith(compareBy({ it.season }, { it.number }))
        val first = seasons.firstOrNull()
        return SeriesDetail(Series(id, null, first?.str("name") ?: id, null, null, null), null, first?.str("description"), first?.str("genres_str"), episodes)
    }

    override fun epgUrls() = emptyList<String>() // Stalker has no XMLTV link; users add one in TV guide settings
}

/** Resolves saved `stalker://` links at play or record time, keeping one portal session per playlist. */
class StalkerLinks(
    private val http: OkHttpClient,
    private val provider: suspend (Long) -> com.matflixtv.app.data.db.ProviderEntity?,
) {
    private val clients = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, StalkerClient>>()

    fun client(p: com.matflixtv.app.data.db.ProviderEntity): StalkerClient {
        val key = listOf(p.url, p.username, p.password, p.userAgent).joinToString("\u0000") // an edited playlist gets a new session
        clients[p.id]?.takeIf { it.first == key }?.let { return it.second }
        return StalkerClient(p.url, StalkerLogin.from(p.username, p.password), http, p.userAgent).also { clients[p.id] = key to it }
    }

    /** The real stream URL for [link], with the portal's user agent as a link header; other links come back unchanged. */
    suspend fun resolve(link: String): String {
        val l = StalkerLink.parse(link) ?: return link
        val p = provider(l.providerId) ?: throw StalkerException("This playlist was removed", R.string.set_b_st_removed)
        val c = client(p)
        return withStreamHeaders(c.createLink(l), mapOf("User-Agent" to c.agent))
    }
}

/** Stalker's "added" ("2024-05-01 18:30:00", portal time taken as UTC: only the order matters); null when absent or odd. */
internal fun addedMs(s: String?): Long? = runCatching { java.time.LocalDateTime.parse(s!!.trim().replace(' ', 'T')).toEpochSecond(java.time.ZoneOffset.UTC) * 1000 }.getOrNull()

@kotlinx.serialization.Serializable
private class StalkerAllChannels(val js: StalkerAllChannelsJs? = null)

@kotlinx.serialization.Serializable
private class StalkerAllChannelsJs(val data: List<StalkerChannelRow> = emptyList())

/** One get_all_channels row: only the fields a [Channel] needs, so a 50k-channel portal stays small in memory. */
@kotlinx.serialization.Serializable
class StalkerChannelRow(
    val id: LString = null, val name: LString = null, val cmd: LString = null,
    @kotlinx.serialization.SerialName("tv_genre_id") val genre: LString = null, val logo: LString = null,
    val number: LString = null, @kotlinx.serialization.SerialName("xmltv_id") val xmltvId: LString = null,
)
