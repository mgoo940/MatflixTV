package com.matflixtv.app.data.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.matflixtv.app.R
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail
import com.matflixtv.app.data.security.PASS_TOKEN

// --- Jellyfin JSON (only the fields the app reads) ---

@Serializable data class JfInfo(@SerialName("ServerName") val name: String = "Jellyfin")
@Serializable data class JfQuickConnect(@SerialName("Code") val code: String = "", @SerialName("Secret") val secret: String = "", @SerialName("Authenticated") val authenticated: Boolean = false)
@Serializable data class JfUser(@SerialName("Id") val id: String)
@Serializable data class JfAuth(@SerialName("AccessToken") val token: String, @SerialName("User") val user: JfUser)
@Serializable data class JfPerson(@SerialName("Name") val name: String = "", @SerialName("Type") val type: String = "")
@Serializable data class JfItem(
    @SerialName("Id") val id: String, @SerialName("Name") val name: String = "", @SerialName("CollectionType") val collection: String? = null,
    @SerialName("ProductionYear") val year: Int? = null, @SerialName("CommunityRating") val rating: Double? = null,
    @SerialName("DateCreated") val created: String? = null, @SerialName("ImageTags") val images: Map<String, String> = emptyMap(),
    @SerialName("BackdropImageTags") val backdrops: List<String> = emptyList(), @SerialName("Overview") val overview: String? = null,
    @SerialName("Genres") val genres: List<String> = emptyList(), @SerialName("People") val people: List<JfPerson> = emptyList(),
    @SerialName("RunTimeTicks") val ticks: Long? = null, @SerialName("Height") val height: Int? = null,
    @SerialName("ParentIndexNumber") val season: Int? = null, @SerialName("IndexNumber") val number: Int? = null,
    @SerialName("LocationType") val location: String? = null,
    @SerialName("Type") val type: String = "", @SerialName("SeriesId") val seriesId: String? = null, @SerialName("UserData") val userData: JfUserData? = null,
)
@Serializable data class JfChapter(@SerialName("StartPositionTicks") val start: Long = 0, @SerialName("MarkerType") val marker: String? = null)
@Serializable data class JfChapters(@SerialName("Chapters") val chapters: List<JfChapter> = emptyList())
@Serializable data class JfSegment(@SerialName("Type") val type: String = "", @SerialName("StartTicks") val start: Long = 0, @SerialName("EndTicks") val end: Long = 0)
@Serializable data class JfSegments(@SerialName("Items") val items: List<JfSegment> = emptyList())
@Serializable data class JfUserData(@SerialName("PlaybackPositionTicks") val positionTicks: Long = 0, @SerialName("LastPlayedDate") val lastPlayed: String? = null)
@Serializable data class JfItems(@SerialName("Items") val items: List<JfItem> = emptyList(), @SerialName("TotalRecordCount") val total: Int? = null)

/** The server address as typed (scheme optional, maybe copied from the web app's address bar) as the API base. */
fun jellyfinBase(typed: String): String {
    val t = typed.trim().substringBefore('#').replace(Regex("/web(/.*)?$"), "").trimEnd('/')
    return if ("://" in t) t else "http://$t"
}

/** Emby (#25): the same API under /emby, which Jellyfin was forked from; "nas:8096/emby" and "nas:8096" both work. */
fun embyBase(typed: String) = jellyfinBase(typed).removeSuffix("/emby") + "/emby"

/** Jellyfin: the token inside Authorization; Emby: X-Emby-Authorization and X-Emby-Token. */
internal fun Request.Builder.mbAuth(header: String, token: String?, emby: Boolean) =
    if (emby) header("X-Emby-Authorization", header).apply { if (token != null) header("X-Emby-Token", token) }
    else header("Authorization", if (token == null) header else "$header, Token=\"$token\"")

/** The Authorization header Jellyfin (and Emby) wants on every call; [token] once signed in. */
fun jellyfinAuthHeader(device: String, deviceId: String, version: String) =
    "MediaBrowser Client=\"Matflix TV\", Device=\"${device.replace("\"", "")}\", DeviceId=\"$deviceId\", Version=\"$version\""

class JellyfinException(val code: Int, path: String = "", private val emby: Boolean = false) : java.io.IOException("${if (emby) "Emby" else "Jellyfin"} request failed: HTTP $code $path"), UiMessage {
    override val resId: Int? get() = if (code == 401) R.string.set_b_jf_wrong_login else if (emby) R.string.set_b_emby_failed else R.string.set_b_jf_failed
    override val args: List<Any> get() = if (code == 401) emptyList() else listOf(code)
}

private suspend fun <T> OkHttpClient.jf(json: Json, r: Request, s: DeserializationStrategy<T>, emby: Boolean): T = withContext(Dispatchers.IO) {
    newCall(r).execute().use { resp ->
        if (!resp.isSuccessful) throw JellyfinException(resp.code, r.url.encodedPath, emby)
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        resp.body!!.byteStream().use { json.decodeFromStream(s, it) }
    }
}

/** Sign-in: Quick Connect (a code approved in another signed-in Jellyfin app) or username + password; Emby has no Quick Connect. */
class JellyfinAuth(private val http: OkHttpClient, private val json: Json, private val header: String, val emby: Boolean = false) {
    private fun req(url: String, token: String? = null) = Request.Builder().url(url).header("Accept", "application/json").mbAuth(header, token, emby)
    private suspend fun <T> OkHttpClient.jf(json: Json, r: Request, s: DeserializationStrategy<T>) = jf(json, r, s, emby)
    private fun body(vararg kv: Pair<String, String>) =
        kotlinx.serialization.json.JsonObject(kv.associate { (k, v) -> k to kotlinx.serialization.json.JsonPrimitive(v) }).toString()
            .toRequestBody("application/json".toMediaType())

    /**
     * The address to use (after redirects: "nas:8096" may land on https, and a redirected sign-in POST turns into a GET)
     * and the server's name; throws when nothing at [base] answers like Jellyfin.
     */
    suspend fun resolve(base: String): Pair<String, String> = withContext(Dispatchers.IO) {
        http.newCall(req("$base/System/Info/Public").build()).execute().use { resp ->
            if (!resp.isSuccessful) throw JellyfinException(resp.code, resp.request.url.encodedPath, emby)
            val name = json.decodeFromString(JfInfo.serializer(), resp.body!!.string()).name
            resp.request.url.toString().substringBefore("/System/Info/Public") to name
        }
    }
    suspend fun quickConnectEnabled(base: String): Boolean = !emby &&
        runCatching { http.jf(json, req("$base/QuickConnect/Enabled").build(), Boolean.serializer()) }.getOrDefault(false)
    suspend fun initiate(base: String): JfQuickConnect = http.jf(json, req("$base/QuickConnect/Initiate").post(ByteArray(0).toRequestBody()).build(), JfQuickConnect.serializer())
    /** True once the code was approved; throws [JellyfinException] 404 when it expired. */
    suspend fun approved(base: String, secret: String): Boolean =
        http.jf(json, req("$base/QuickConnect/Connect?secret=$secret").build(), JfQuickConnect.serializer()).authenticated
    suspend fun withQuickConnect(base: String, secret: String): JfAuth =
        http.jf(json, req("$base/Users/AuthenticateWithQuickConnect").post(body("Secret" to secret)).build(), JfAuth.serializer())
    suspend fun withPassword(base: String, user: String, password: String): JfAuth =
        http.jf(json, req("$base/Users/AuthenticateByName").post(body("Username" to user, "Pw" to password)).build(), JfAuth.serializer())

    /** Movie and show libraries as (id, title, kind). */
    suspend fun libraries(base: String, a: JfAuth): List<Triple<String, String, Kind>> =
        http.jf(json, req("$base/Users/${a.user.id}/Views", a.token).build(), JfItems.serializer()).items.mapNotNull { v ->
            when (v.collection) { "movies" -> Kind.MOVIE; "tvshows" -> Kind.SERIES; else -> null }?.let { Triple(v.id, v.name, it) }
        }
}

/**
 * A Jellyfin (or, with [emby], Emby) server's Movies and TV Shows libraries as a playlist's VOD (no live). Saved stream links carry
 * `api_key=PASS_TOKEN` and the player puts the token back (withLogin); images need no token.
 */
class JellyfinSource(
    baseUrl: String, private val token: String, private val userId: String, private val header: String, private val skip: Set<String>,
    private val http: OkHttpClient, private val json: Json, private val emby: Boolean = false,
) : PlaylistSource {
    private val base = baseUrl.trim().trimEnd('/')

    private fun url(path: String, vararg q: Pair<String, String>): HttpUrl =
        "$base$path".toHttpUrl().newBuilder().apply { q.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
    private suspend fun <T> get(u: HttpUrl, s: DeserializationStrategy<T>): T =
        http.jf(json, Request.Builder().url(u).header("Accept", "application/json").mbAuth(header, token, emby).build(), s, emby)

    private var viewCache: List<JfItem>? = null
    private suspend fun views(type: String) = (viewCache ?: get(url("/Users/$userId/Views"), JfItems.serializer()).items.also { viewCache = it })
        .filter { it.collection == type && it.id !in skip }

    /** Library [parent]'s items of [type] (only those saved since [since], epoch ms, when given) and how many it holds. */
    private suspend fun all(parent: String, type: String, since: Long?, fetched: (Int, Int?) -> Unit): LibraryPage<JfItem> {
        fun q(vararg extra: Pair<String, String>) = url("/Users/$userId/Items", "ParentId" to parent, "IncludeItemTypes" to type, "Recursive" to "true", *extra)
        val filter = listOfNotNull(since?.let { "MinDateLastSaved" to java.time.Instant.ofEpochMilli(it).toString() }).toTypedArray()
        val out = ArrayList<JfItem>()
        while (true) {
            val page = get(q(*filter, "Fields" to "DateCreated", "SortBy" to "SortName", "EnableUserData" to "false", "EnableImageTypes" to "Primary", "ImageTypeLimit" to "1",
                "StartIndex" to "${out.size}", "Limit" to "$PAGE"), JfItems.serializer())
            out += page.items // StartIndex by the items returned: a server may send fewer per page
            fetched(out.size, page.total)
            if (page.items.isEmpty() || out.size >= (page.total ?: 0)) break
        }
        val total = if (since == null) out.size else get(q("Limit" to "0"), JfItems.serializer()).total ?: 0
        return LibraryPage(out, total, since != null)
    }

    fun stream(id: String) = url("/Videos/$id/stream", "static" to "true", "api_key" to PASS_TOKEN).toString()
    private fun image(item: JfItem, w: Int) = if ("Primary" in item.images) url("/Items/${item.id}/Images/Primary", "maxWidth" to "$w").toString() else null
    private fun backdrop(item: JfItem) = if (item.backdrops.isNotEmpty()) url("/Items/${item.id}/Images/Backdrop", "maxWidth" to "1280").toString() else null
    private fun JfItem.added() = created?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
    private fun JfItem.secs() = ticks?.let { (it / 10_000_000).toInt() }
    private fun JfItem.movie(cat: String?) = Movie(id, cat, name, image(this, 300), year, rating, stream(id), added())
    private fun JfItem.series(cat: String?) = Series(id, cat, name, image(this, 300), year, rating, added())
    private fun List<String>.text() = joinToString().ifEmpty { null }

    override suspend fun liveCategories(): List<Category> = emptyList()
    override suspend fun liveChannels(): List<Channel> = emptyList()
    override fun epgUrls(): List<String> = emptyList()
    override suspend fun vodCategories() = views("movies").map { Category(it.id, it.name, Kind.MOVIE) }
    override suspend fun seriesCategories() = views("tvshows").map { Category(it.id, it.name, Kind.SERIES) }
    override suspend fun movies() = views("movies").flatMap { v -> moviesIn(v.id, null) { _, _ -> }.items }
    override suspend fun series() = views("tvshows").flatMap { v -> seriesIn(v.id, null) { _, _ -> }.items }
    override suspend fun moviesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit) =
        all(cat, "Movie", since, fetched).let { p -> LibraryPage(p.items.map { it.movie(cat) }, p.total, p.changesOnly) }
    override suspend fun seriesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit) =
        all(cat, "Series", since, fetched).let { p -> LibraryPage(p.items.map { it.series(cat) }, p.total, p.changesOnly) }

    /** The user's Resume list: part-watched movies and episodes. */
    override suspend fun resumePoints() = get(url("/Users/$userId/Items/Resume", "IncludeItemTypes" to "Movie,Episode", "Recursive" to "true",
        "Fields" to "RunTimeTicks", "EnableImages" to "false"), JfItems.serializer()).items.mapNotNull { i ->
        val pos = (i.userData?.positionTicks ?: 0) / 10_000
        if (pos <= 0) return@mapNotNull null
        val at = i.userData?.lastPlayed?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
        val dur = (i.ticks ?: 0) / 10_000
        when (i.type) {
            "Movie" -> ResumePoint(Kind.MOVIE, i.id, "", pos, dur, at)
            "Episode" -> i.seriesId?.let { ResumePoint(Kind.SERIES, it, i.id, pos, dur, at) }
            else -> null
        }
    }

    /** Played / unplayed, or a position saved as a stopped playback (what Jellyfin clients send when you stop). */
    override suspend fun reportProgress(p: ProgressReport) {
        val id = p.episode.ifEmpty { p.remoteId }
        val r = Request.Builder().mbAuth(header, token, emby).let { b ->
            when {
                p.watched -> b.url(url("/Users/$userId/PlayedItems/$id")).post(ByteArray(0).toRequestBody())
                p.positionMs > 0 -> b.url(url("/Sessions/Playing/Stopped"))
                    .post("""{"ItemId":"$id","PositionTicks":${p.positionMs * 10_000}}""".toRequestBody("application/json".toMediaType()))
                else -> b.url(url("/Users/$userId/PlayedItems/$id")).delete()
            }
        }.build()
        withContext(Dispatchers.IO) { http.newCall(r).execute().use { if (!it.isSuccessful) throw JellyfinException(it.code, r.url.encodedPath, emby) } }
    }

    /** Jellyfin 10.10+: Intro/Outro media segments; Emby: IntroStart/IntroEnd and CreditsStart chapters. */
    override suspend fun episodeMarkers(id: String): EpisodeMarkers = if (emby) {
        val ch = get(url("/Users/$userId/Items/$id", "Fields" to "Chapters"), JfChapters.serializer()).chapters
        val start = ch.find { it.marker == "IntroStart" }?.start
        val end = ch.find { it.marker == "IntroEnd" }?.start
        val intro = if (start != null && end != null && end > start) start / 10_000..end / 10_000 else null
        val credits = ch.find { it.marker == "CreditsStart" }?.start?.takeIf { it > 0L }?.let { it / 10_000 }
        EpisodeMarkers(intro = intro, creditsStartMs = credits)
    } else {
        val items = get(url("/MediaSegments/$id", "includeSegmentTypes" to "Intro,Outro"), JfSegments.serializer()).items
        val intro = items.firstOrNull { it.type.equals("Intro", ignoreCase = true) && it.end > it.start }
            ?.let { it.start / 10_000..it.end / 10_000 }
        val credits = items.firstOrNull { it.type.equals("Outro", ignoreCase = true) && it.start > 0L }
            ?.let { it.start / 10_000 }
        EpisodeMarkers(intro = intro, creditsStartMs = credits)
    }

    override suspend fun intro(id: String): LongRange? = episodeMarkers(id).intro

    override suspend fun movieDetail(id: String): MovieDetail {
        val m = get(url("/Users/$userId/Items/$id"), JfItem.serializer())
        return MovieDetail(m.movie(null), backdrop(m), m.overview, m.genres.text(), m.people.filter { it.type == "Director" }.map { it.name }.text(),
            m.people.filter { it.type == "Actor" }.take(6).map { it.name }.text(), m.secs(), m.height)
    }

    override suspend fun seriesDetail(id: String): SeriesDetail {
        val s = get(url("/Users/$userId/Items/$id"), JfItem.serializer())
        val eps = get(url("/Shows/$id/Episodes", "UserId" to userId, "Fields" to "Overview"), JfItems.serializer()).items
            .filter { it.location != "Virtual" } // listed as missing, no file
            .map { e -> Episode(e.id, e.season ?: 0, e.number ?: 0, e.name, e.overview, image(e, 400), e.secs(), stream(e.id)) }
        return SeriesDetail(s.series(null), backdrop(s), s.overview, s.genres.text(), eps)
    }

    companion object { const val PAGE = 2000 }
}
