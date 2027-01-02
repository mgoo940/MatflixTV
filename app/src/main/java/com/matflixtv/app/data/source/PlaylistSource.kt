package com.matflixtv.app.data.source

import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail

/** A provider's catalogue (spec §4.1). Stream URLs are carried on the models. */
interface PlaylistSource {
    suspend fun liveCategories(): List<Category>
    suspend fun liveChannels(): List<Channel>
    suspend fun vodCategories(): List<Category>
    suspend fun movies(): List<Movie>
    suspend fun movieDetail(id: String): MovieDetail
    suspend fun seriesCategories(): List<Category>
    suspend fun series(): List<Series>
    suspend fun seriesDetail(id: String): SeriesDetail
    fun epgUrls(): List<String>
    /** Malformed entries dropped while reading the source (call after the lists). */
    suspend fun skipped(): Int = 0

    /**
     * Category-aware fetches used by [com.matflixtv.app.data.repo.CatalogueSync] so sources can avoid
     * duplicate category requests and signal partial/incomplete responses that must not trigger
     * destructive pruning of previously stored entries, favourites, or watch history.
     */
    suspend fun fetchLiveChannels(categories: List<Category>): CatalogueFetch<Channel> =
        CatalogueFetch(liveChannels())
    suspend fun fetchMovies(categories: List<Category>): CatalogueFetch<Movie> =
        CatalogueFetch(movies())
    suspend fun fetchSeries(categories: List<Category>): CatalogueFetch<Series> =
        CatalogueFetch(series())

    /**
     * Media servers: one library's (category's) titles, all of them or, with [since] (epoch ms), only those added or changed
     * since then. [fetched] gets (titles so far, the library's total or null). Null = not supported: sync uses movies().
     */
    suspend fun moviesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit): LibraryPage<Movie>? = null
    suspend fun seriesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit): LibraryPage<Series>? = null

    /** Media servers: what the account is part-way through on the server itself, for Continue watching. */
    suspend fun resumePoints(): List<ResumePoint> = emptyList()

    /** Media servers: tell the server where this title was left (Continue watching both ways). Others: nothing. */
    suspend fun reportProgress(p: ProgressReport) {}

    /** Media servers (#71): where episode [id]'s intro is, in ms; null = the server has none marked. */
    suspend fun intro(id: String): LongRange? = null

    /**
     * Media servers: genuine intro and end-credits timestamps for episode [id], in ms.
     * Sources without genuine credits metadata leave [EpisodeMarkers.creditsStartMs] null.
     */
    suspend fun episodeMarkers(id: String): EpisodeMarkers = EpisodeMarkers(intro = intro(id), creditsStartMs = null)

    /** Media servers: subtitle files kept beside movie/episode [id] (not inside the video), for the player to side-load. */
    suspend fun subtitles(id: String): List<SideSubtitle> = emptyList()
}

/** Genuine media-server episode markers in milliseconds. */
data class EpisodeMarkers(
    val intro: LongRange? = null,
    val creditsStartMs: Long? = null,
)

/**
 * Result of fetching a kind's items from a [PlaylistSource].
 *
 * When [partial] is true, the response was incomplete (for example, malformed records were skipped
 * or one or more per-category fallback requests failed or were omitted due to bounds). Sync writes
 * fresh/updated items without deleting previously stored items, favourites, or watch history.
 *
 * [keepCategories] lists categories whose fetches failed completely (retain all cached data).
 * [partialCategories] lists categories whose fetches succeeded only partially (for example, a later
 * pagination page failed): newly fetched items are incorporated while previously cached memberships
 * for those categories are retained.
 */
data class CatalogueFetch<T>(
    val items: List<T>,
    val partial: Boolean = false,
    val keepCategories: Set<String> = emptySet(),
    val partialCategories: Set<String> = emptySet(),
)

/** An external subtitle file: [url] may hold PASS_TOKEN (the player puts the login back); [language] ISO code or null. */
data class SideSubtitle(val url: String, val mime: String, val language: String?, val label: String?)

/** Where a movie ([episode] "") or episode of series [remoteId] was left: [watched], or [positionMs] (0 and not watched = forget it). */
data class ProgressReport(val kind: com.matflixtv.app.data.model.Kind, val remoteId: String, val episode: String, val positionMs: Long, val durationMs: Long,
                          val watched: Boolean, val title: String, val poster: String?)

/** A part-watched movie ([episode] "") or episode of series [remoteId], as the server last saw it ([at] epoch ms). */
data class ResumePoint(val kind: com.matflixtv.app.data.model.Kind, val remoteId: String, val episode: String, val positionMs: Long, val durationMs: Long, val at: Long)

/**
 * A library's titles; [changesOnly] = only those changed since the asked time, out of [total] the library holds now.
 * [failed] = fetching this catalogue failed completely, so previously cached items in this category must be retained.
 * [partial] = some items were fetched before a later page failed, so fetched items should be incorporated while previously cached memberships are retained.
 */
class LibraryPage<T>(
    val items: List<T>,
    val total: Int,
    val changesOnly: Boolean,
    val failed: Boolean = false,
    val partial: Boolean = false,
)
