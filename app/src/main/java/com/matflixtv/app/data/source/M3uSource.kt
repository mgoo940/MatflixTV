package com.matflixtv.app.data.source

import com.matflixtv.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

/**
 * M3U playlist source. The playlist is fetched once per instance (one instance per sync).
 * M3U has no ids, so an entry's URL is its remoteId and a group-title is its category's remoteId.
 */
class M3uSource(
    private val url: String,
    private val epgUrls: List<String>,
    private val http: OkHttpClient,
    private val userAgent: String?,
) : PlaylistSource {

    private class Catalogue(
        val live: List<M3uEntry>,
        val movies: List<M3uEntry>,
        val series: Map<String, SeriesDetail>,
        val skipped: Int,
    )

    private val mutex = Mutex()
    private var cached: Catalogue? = null

    /** Malformed lines skipped by the last fetch. */
    override suspend fun skipped(): Int = catalogue().skipped

    private suspend fun catalogue(): Catalogue = mutex.withLock {
        cached ?: build(fetch()).also { cached = it }
    }

    private suspend fun fetch(): M3uParseResult = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw UiIOException("Playlist request failed: HTTP ${resp.code} ${resp.message}", R.string.set_b_m3u_request_failed, listOf(resp.code, resp.message))
            // A web page parses as an empty playlist; refuse it instead (wrong address, or a block page on this network).
            if (resp.peekBody(512).string().trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("<")) {
                android.util.Log.w("M3U", "web page instead of a playlist from ${resp.request.url.host}, server '${resp.header("Server")}'")
                throw webPage()
            }
            M3uParser.parse(resp.body!!.byteStream())
        }
    }

    private fun build(parsed: M3uParseResult): Catalogue {
        val live = ArrayList<M3uEntry>()
        val movies = ArrayList<M3uEntry>()
        val seriesEps = LinkedHashMap<String, MutableList<M3uEntry>>()
        for (e in parsed.entries) {
            val kind = M3uParser.classify(e)
            if (kind == Kind.LIVE) { live += e; continue }
            val title = showTitle(e, kind)
            when {
                title != null -> seriesEps.getOrPut(seriesId(title)) { ArrayList() } += e
                kind == Kind.SERIES -> seriesEps.getOrPut(seriesId(e.name)) { ArrayList() } += e
                else -> movies += e
            }
        }
        val series = seriesEps.mapValues { (id, eps) ->
            val first = eps.first()
            val s = Series(
                remoteId = id,
                categoryRemoteId = first.attrs["group-title"],
                name = showTitle(first, M3uParser.classify(first)) ?: first.name,
                poster = first.attrs["tvg-logo"],
                year = null, rating = null,
            )
            val episodes = eps.distinctBy { it.key }.mapIndexed { i, e ->
                val (season, number) = M3uParser.seasonEpisode(e.name) ?: (1 to i + 1)
                Episode(e.key, season, number, e.name, null, e.attrs["tvg-logo"], null, e.url)
            }.sortedWith(compareBy({ it.season }, { it.number }))
            SeriesDetail(s, backdrop = null, plot = null, genre = null, episodes = episodes)
        }
        return Catalogue(live, movies, series, parsed.skipped)
    }

    /** The show's name; an episode called only "Season 1 E01 - …" (#225) has it in its group. */
    private fun showTitle(e: M3uEntry, kind: Kind) = M3uParser.seriesTitle(e.name)
        ?: e.attrs["group-title"]?.takeIf { kind == Kind.SERIES && it.isNotBlank() && M3uParser.seasonEpisode(e.name) != null }

    private fun seriesId(title: String) = "series:" + title.trim().lowercase()

    private fun categories(entries: List<M3uEntry>, kind: Kind) =
        entries.mapNotNull { it.attrs["group-title"]?.takeIf(String::isNotBlank) }
            .distinct().map { Category(it, it, kind) }

    /** The link without its "|Header=…" suffix: the sync key, so a header change doesn't re-key the user's data. */
    private val M3uEntry.key get() = splitStreamHeaders(url).first

    private fun M3uEntry.toMovie() = Movie(key, attrs["group-title"], name, attrs["tvg-logo"], null, null, url)

    override suspend fun liveCategories() = categories(catalogue().live, Kind.LIVE)

    override suspend fun liveChannels() = catalogue().live.map {
        Channel(
            remoteId = it.key,
            categoryRemoteId = it.attrs["group-title"]?.takeIf(String::isNotBlank),
            name = it.name,
            logo = it.attrs["tvg-logo"]?.takeIf(String::isNotBlank),
            number = it.attrs["tvg-chno"]?.toIntOrNull(),
            tvgId = it.attrs["tvg-id"]?.takeIf(String::isNotBlank),
            streamUrl = it.url,
            drm = it.drm,
            archiveDays = M3uParser.catchUp(it).first,
            catchupSource = M3uParser.catchUp(it).second,
        )
    }

    override suspend fun vodCategories() = categories(catalogue().movies, Kind.MOVIE)
    override suspend fun movies() = catalogue().movies.map { it.toMovie() }

    override suspend fun movieDetail(id: String): MovieDetail {
        val e = catalogue().movies.firstOrNull { it.key == id } ?: throw NoSuchElementException("No movie $id")
        return MovieDetail(e.toMovie(), null, null, null, null, null, null)
    }

    override suspend fun seriesCategories() =
        catalogue().series.values.mapNotNull { it.series.categoryRemoteId?.takeIf(String::isNotBlank) }
            .distinct().map { Category(it, it, Kind.SERIES) }

    override suspend fun series() = catalogue().series.values.map { it.series }

    override suspend fun seriesDetail(id: String) =
        catalogue().series[id] ?: throw NoSuchElementException("No series $id")

    override fun epgUrls() = epgUrls
}
