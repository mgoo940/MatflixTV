package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.db.login
import com.matflixtv.app.R

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import com.matflixtv.app.data.parental.parentalLocked
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.MutableStateFlow
import com.matflixtv.app.data.catalogue.cleaned
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.PlaylistSource
import com.matflixtv.app.ui.live.RailCategory

/** A movie or a series, as shown on posters and in the hero. */
data class VodItem(
    val id: Long, val kind: Kind, val remoteId: String, val name: String, val poster: String?,
    val year: Int?, val rating: Double?, val categoryId: Long?, val streamUrl: String?,
    /** Its playlist: Continue watching and Favourites show every playlist's. */
    val providerId: Long,
)

private val TITLE_TAG = Regex("^[\\[(|]?[A-Z0-9+]{2,5}[\\])|]?\\s*[-|:]\\s+")
private val TITLE_YEAR = Regex("[(\\[]((?:19|20)\\d{2})[)\\]]")

/** The first of each title: the same film from two playlists or categories ("EN - GoodFellas (1990)", "GoodFellas") shows once. Two years known and different = two films. */
internal fun oncePerTitle(items: List<VodItem>): List<VodItem> {
    val seen = HashMap<String, MutableList<Int?>>()
    return items.filter { i ->
        val title = com.matflixtv.app.data.search.foldForSearch(i.name.replace(TITLE_TAG, "").replace(TITLE_YEAR, " ")).trim()
        val year = TITLE_YEAR.find(i.name)?.groupValues?.get(1)?.toInt() ?: i.year
        val years = seen.getOrPut(title) { ArrayList() }
        (title.isEmpty() || years.none { it == null || year == null || it == year }).also { if (it) years += year }
    }
}

/** Movies and series have their own tables, so ids repeat across the two kinds: key per-item caches by both. */
val VodItem.detailKey get() = kind to id

/** Fetched on demand from the provider (Xtream get_vod_info / get_series_info). */
data class VodDetail(
    val backdrop: String?, val plot: String?, val genre: String?, val director: String?, val cast: String?,
    val durationSecs: Int?, val episodes: List<Episode> = emptyList(), val height: Int? = null,
    val trailer: String? = null, val trailerFromStremio: Boolean = false,
)

fun MovieEntity.item() = VodItem(id, Kind.MOVIE, remoteId, name, poster, year, rating, categoryId, streamUrl, providerId)
fun SeriesEntity.item() = VodItem(id, Kind.SERIES, remoteId, name, poster, year, rating, categoryId, null, providerId)

const val VOD_SEARCH_PAGE_SIZE = com.matflixtv.app.data.search.SearchRepository.DEFAULT_VOD_PAGE_SIZE
const val VOD_SEARCH_DEBOUNCE_MS = 300L

/** Local VOD search state for Movies / Series tabs with immediate loading feedback and incremental paging. */
data class VodLocalSearchState(
    val query: String,
    val loading: Boolean,
    val items: List<VodItem> = emptyList(),
    val total: Int = 0,
    val loadingMore: Boolean = false,
) {
    val hasMore: Boolean get() = items.size < total
}

/**
 * Progressive, debounced, cancellable local VOD search flow:
 * - Emits `null` immediately when [query] has no searchable words (normal rows/grid view).
 * - Immediately emits `VodLocalSearchState(query, loading = true)` on any non-blank query, clearing stale
 *   results from a prior query while waiting [debounceMs] for typing to settle.
 * - Cancels outdated in-flight searches via [transformLatest] when [query], [scope], or [version] changes.
 * - Expands incrementally without re-debouncing or clearing visible items when [limit] grows for the same query.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun vodPagedSearchFlow(
    query: kotlinx.coroutines.flow.Flow<String>,
    scope: kotlinx.coroutines.flow.Flow<Pair<Kind, Long?>>,
    limit: kotlinx.coroutines.flow.Flow<Int>,
    version: kotlinx.coroutines.flow.Flow<Long> = flowOf(0L),
    debounceMs: Long = VOD_SEARCH_DEBOUNCE_MS,
    search: suspend (Kind, Long?, String, Int) -> com.matflixtv.app.data.search.Section<VodItem>,
): kotlinx.coroutines.flow.Flow<VodLocalSearchState?> =
    combine(query, scope, version) { q, s, v -> Triple(q, s, v) }
        .distinctUntilChanged()
        .transformLatest { (q, s, _) ->
            if (com.matflixtv.app.data.search.queryWords(q).isEmpty()) {
                emit(null)
                return@transformLatest
            }
            emit(VodLocalSearchState(query = q, loading = true))
            if (debounceMs > 0L) kotlinx.coroutines.delay(debounceMs)
            var loaded: com.matflixtv.app.data.search.Section<VodItem>? = null
            limit.distinctUntilChanged().collectLatest { currentLimit ->
                val prev = loaded
                if (prev != null) {
                    if (prev.items.size >= prev.total || currentLimit <= prev.items.size) return@collectLatest
                    emit(VodLocalSearchState(query = q, loading = false, items = prev.items, total = prev.total, loadingMore = true))
                }
                val next = search(s.first, s.second, q, currentLimit)
                loaded = next
                emit(VodLocalSearchState(query = q, loading = false, items = next.items, total = next.total, loadingMore = false))
            }
        }

/** In-category matches: null for a blank query (normal view), else [search] of the scope (kind, category or null = all) after a 300 ms pause. */
@OptIn(kotlinx.coroutines.FlowPreview::class, ExperimentalCoroutinesApi::class)
fun vodMatches(query: kotlinx.coroutines.flow.Flow<String>, scope: kotlinx.coroutines.flow.Flow<Pair<Kind, Long?>>,
               version: kotlinx.coroutines.flow.Flow<Long> = flowOf(0L),
               search: suspend (Kind, Long?, String) -> List<VodItem>): kotlinx.coroutines.flow.Flow<List<VodItem>?> =
    combine(query, scope) { q, s -> q to s }
        .debounce { (q, _) -> if (com.matflixtv.app.data.search.queryWords(q).isEmpty()) 0L else VOD_SEARCH_DEBOUNCE_MS }
        .distinctUntilChanged()
        .combine(version) { qs, _ -> qs } // a catalogue write re-runs the same query
        .mapLatest { (q, s) -> if (com.matflixtv.app.data.search.queryWords(q).isEmpty()) null else search(s.first, s.second, q) }

/** A new kind or category starts with an empty search bar. */
suspend fun clearQueryOnScopeChange(scope: kotlinx.coroutines.flow.Flow<Pair<Kind, Long?>>, query: MutableStateFlow<String>) =
    scope.distinctUntilChanged().drop(1).collect { query.value = "" }

/** How far the latest play of [item] got (0–1), for a poster bar; null if never played or watched. [rows] newest first. */
fun progressFraction(item: VodItem, rows: List<ProgressEntity>): Float? =
    rows.firstOrNull { it.kind == item.kind && it.itemId == item.id }?.takeIf { !it.completed && it.durationMs > 0 }
        ?.let { (it.positionMs.toFloat() / it.durationMs).coerceIn(0f, 1f) }

/**
 * Evaluates playback parental restrictions against BOTH the primary item and the actual selected
 * playback source item (e.g. an alternative IPTV quality variant, Plex/Jellyfin/Emby/SMB entry, or
 * a Stremio source). Neither selecting a restricted variant nor switching to an uncategorised
 * Stremio source can bypass parental controls or `lockUnrated`.
 */
internal suspend fun evaluateVodParentalLock(
    settings: com.matflixtv.app.data.settings.AppSettings,
    primaryItem: VodItem?,
    selectedSourceItem: VodItem?,
    isCategoryLocked: suspend (Long) -> Boolean,
): Boolean {
    if (!settings.parentalOn || settings.parentalPin == null) return false
    if (primaryItem == null && selectedSourceItem == null) return false
    val categoryIds = buildList(2) {
        selectedSourceItem?.categoryId?.let { add(it) }
        primaryItem?.categoryId?.let { if (it !in this) add(it) }
    }
    var categoryLocked = false
    for (catId in categoryIds) {
        if (isCategoryLocked(catId)) {
            categoryLocked = true
            break
        }
    }
    return settings.parentalLocked(categoryLocked = categoryLocked, age = null)
}

/**
 * Formats a direct (non-Stremio) playback option label for the Choose Source dialog.
 * Preserves accurate provider identities (MatflixTV only for the Matflix TV playlist; Plex,
 * Jellyfin, Emby, SMB, and custom IPTV names for all other providers) and appends quality/variant
 * suffixes only when needed to disambiguate multiple entries sharing the same provider label.
 */
internal fun formatUnifiedDirectOptionLabel(
    origin: com.matflixtv.app.data.search.PlaybackOrigin,
    variantLabel: String?,
    providerName: String?,
    rawName: String,
    sameBaseCount: Int,
    sameBaseVariantCount: Int,
    matflixLabel: String,
    formatVariant: (base: String, suffix: String) -> String,
): String {
    val base = com.matflixtv.app.data.search.sourceDisplayName(origin, providerName, matflixLabel)
    if (sameBaseCount <= 1) return base
    val suffix = when {
        !variantLabel.isNullOrBlank() && sameBaseVariantCount == 1 -> variantLabel
        !variantLabel.isNullOrBlank() -> "$variantLabel · ${rawName.trim()}"
        else -> rawName.trim()
    }
    return formatVariant(base, suffix)
}

/**
 * Revalidates a resolved local (non-Stremio) playback target immediately before starting playback
 * so a deleted title, disabled/removed provider, or newly hidden/locked category cannot be played
 * from a stale browse or unified match.
 */
internal suspend fun isLocalPlaybackTargetStillValid(
    db: com.matflixtv.app.data.db.AppDatabase,
    targetItem: VodItem,
    activeProviderId: Long?,
): Boolean {
    val prov = db.providerDao().get(targetItem.providerId) ?: return false
    if (prov.type == ProviderType.STREMIO) return false
    if (!prov.enabled && prov.id != activeProviderId) return false
    if (!prov.loads(targetItem.kind)) return false
    val exists = when (targetItem.kind) {
        Kind.MOVIE -> db.movieDao().byIds(listOf(targetItem.id)).isNotEmpty()
        Kind.SERIES -> db.seriesDao().byIds(listOf(targetItem.id)).isNotEmpty()
        Kind.LIVE -> true
    }
    if (!exists) return false
    val catId = targetItem.categoryId
    if (catId != null) {
        val cat = db.categoryDao().get(catId)
        if (cat != null && (cat.hidden || cat.locked)) return false
    }
    return true
}

/** Classified Stremio stream resolution / playback failure shown to the user with actionable recovery options. */
data class StremioPlaybackError(
    val reason: com.matflixtv.app.data.source.StremioStreamFailureReason,
    val providerId: Long?,
    val url: String,
    val item: VodItem?,
    val episode: String,
    val startMs: Long,
    val external: String?,
    val sourceProviderId: Long?,
    val sourceItem: VodItem?,
    val hasOtherSources: Boolean = false,
)

/** Loaded or loading filmography for a selected actor, director, or producer, matched against playable playlists. */
data class PersonFilmographyState(
    val person: com.matflixtv.app.data.addons.TmdbPerson,
    val loading: Boolean = true,
    val starring: List<VodItem> = emptyList(),
    val directedProduced: List<VodItem> = emptyList(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class VodViewModel(private val app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    val player get() = c.playerManager

    private val provider: StateFlow<ProviderEntity?> = c.providerRepository.activeProviderId
        .flatMapLatest { id -> id?.let { c.db.providerDao().observe(it) } ?: flowOf(null) } // an edit applies at once
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // One source per provider row: Xtream checks credentials once per instance; an edited row gets a new one.
    // Keyed by provider id so unified IPTV + Stremio playback/detail fetches don't evict each other.
    private val sources = java.util.concurrent.ConcurrentHashMap<Long, Pair<ProviderEntity, PlaylistSource>>()
    private fun source(p: ProviderEntity): PlaylistSource = sources[p.id]?.takeIf { it.first == p }?.second
        ?: c.sourceFor(p).also { sources[p.id] = p to it }

    /** The playlist in use: the rail's section header for its categories. */
    val activeProvider: StateFlow<ProviderEntity?> get() = provider
    val kind = MutableStateFlow(Kind.MOVIE)
    // Rows key on the id only: the provider row also changes on every sync and name clean-up edit.
    private val providerId = provider.filterNotNull().map { it.id }.distinctUntilChanged()
    private val providerKey = provider.filterNotNull().map { it.id to it.type }.distinctUntilChanged()

    private val categoryStrip = provider.map { com.matflixtv.app.data.catalogue.parseStripList(it?.categoryStrip.orEmpty()) }.distinctUntilChanged()

    /** The playlist is updating and hasn't finished this tab's kind yet (it is loaded, and kinds sync in order). */
    val updating: StateFlow<Boolean> = combine(provider, c.providerRepository.syncing, kind) { p, s, k ->
        p != null && p.loads(k) && (s[p.id]?.let { it.ordinal <= k.ordinal } ?: false)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Settings › Movies & Series › Sort by; exposed so row loaders re-run when sort order changes. */
    val vodSort: StateFlow<com.matflixtv.app.data.settings.VodSort> = c.settings.settings
        .map { it.vodSort }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.data.settings.AppSettings().vodSort)

    /** Settings › Movies & Series › Randomise playlist catalogues; exposed so rows & grids update immediately. */
    val randomisePlaylistCatalogues: StateFlow<Boolean> = c.settings.settings
        .map { it.randomisePlaylistCatalogues }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.data.settings.AppSettings().randomisePlaylistCatalogues)

    /** Every progress row of the playlists in use (movies and episodes; small), newest first. Item ids are unique across playlists. */
    val progress: StateFlow<List<ProgressEntity>> = providerId.flatMapLatest { c.db.progressDao().observeShown(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Movies left part-way, and series with an episode in progress or one watched in the last 30 days (the next is due). */
    val continueWatching: StateFlow<List<VodItem>> = combine(progress, kind, c.continueWatchingDismissals.dismissed) { rows, k, dismissed -> Triple(rows, k, dismissed) }
        .mapLatest { (rows, k, dismissed) -> continueItems(k, rows, dismissed) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Celestial Q's Home: one kind's Continue watching, whichever tab was last open. */
    fun continueWatchingOf(k: Kind): kotlinx.coroutines.flow.Flow<List<VodItem>> =
        combine(progress, c.continueWatchingDismissals.dismissed) { rows, dismissed -> rows to dismissed }
            .mapLatest { (rows, dismissed) -> continueItems(k, rows, dismissed) }

    private suspend fun continueItems(k: Kind, rows: List<ProgressEntity>, dismissed: Map<String, Long>): List<VodItem> {
        val recent = System.currentTimeMillis() - 30L * 24 * 3600_000
        val latestByItem = rows.filter { it.kind == k }
            .distinctBy { it.itemId } // newest row per movie/series (observeShown is ordered newest first)
            .filter { !it.completed || (k == Kind.SERIES && it.updatedAt > recent) }
        if (latestByItem.isEmpty()) return emptyList()
        val updatedAtByItem = latestByItem.associate { it.itemId to it.updatedAt }
        val loaded = items(k, latestByItem.map { it.itemId })
        val visible = loaded.filterNot { item ->
            com.matflixtv.app.data.repo.ContinueWatchingDismissals.isDismissed(
                dismissed = dismissed,
                providerId = item.providerId,
                kind = item.kind,
                itemId = item.id,
                remoteId = item.remoteId,
                name = item.name,
                year = item.year,
                latestUpdatedAt = updatedAtByItem[item.id] ?: 0L,
            )
        }
        return oncePerTitle(visible)
    }

    /**
     * Removes [item] (a movie or an entire series) from Continue Watching while preserving all saved
     * playback positions and watched episode statuses. Handles IPTV, Stremio, merged/unified sources,
     * and media servers consistently, persists across restarts and playlist refreshes, and automatically
     * reappears if the user resumes watching the title in the future.
     */
    fun removeFromContinueWatching(item: VodItem) {
        viewModelScope.launch {
            val rows = progress.value.filter { it.kind == item.kind }
            val latestByItemId = rows.groupBy { it.itemId }.mapValues { (_, list) -> list.maxOfOrNull { it.updatedAt } ?: 0L }
            val targets = LinkedHashMap<Pair<Long, Long>, com.matflixtv.app.data.repo.ContinueWatchingDismissals.Target>()

            fun addTarget(candidate: VodItem) {
                val cid = resolvedId(candidate).takeIf { it > 0L } ?: candidate.id
                val key = candidate.providerId to cid
                val latestAt = latestByItemId[cid] ?: latestByItemId[candidate.id] ?: 0L
                val existing = targets[key]
                if (existing == null || latestAt > existing.latestProgressUpdatedAt) {
                    targets[key] = com.matflixtv.app.data.repo.ContinueWatchingDismissals.Target(
                        providerId = candidate.providerId,
                        kind = candidate.kind,
                        itemId = cid,
                        remoteId = candidate.remoteId,
                        name = candidate.name,
                        year = candidate.year,
                        latestProgressUpdatedAt = latestAt,
                    )
                }
            }

            addTarget(item)
            unifiedGroupFor(item)?.allSources?.forEach { addTarget(it.item) }

            // Also cover any other provider/playlist copy of the same title currently present in progress rows
            // (which oncePerTitle collapses under this single card) so a hidden sibling doesn't pop in behind it.
            val otherProgressIds = latestByItemId.keys.filter { it != item.id }
            if (otherProgressIds.isNotEmpty()) {
                items(item.kind, otherProgressIds).forEach { sibling ->
                    if (com.matflixtv.app.data.repo.ContinueWatchingDismissals.sameContinueTitle(
                            item.name, item.year, sibling.name, sibling.year,
                        )
                    ) {
                        addTarget(sibling)
                    }
                }
            }

            val nowMs = System.currentTimeMillis()
            val maxAt = targets.values.maxOfOrNull { it.latestProgressUpdatedAt } ?: 0L
            c.continueWatchingDismissals.dismiss(targets.values, atMs = maxOf(nowMs, maxAt))
        }
    }

    /** Automatic library and Trending: genre id → item ids, and the trending ids, for this tab's kind (worked out off the main thread). */
    private data class Auto(val kind: Kind? = null, val genres: Map<Int, List<Long>> = emptyMap(), val trending: List<Long> = emptyList())
    /** The index only once it is for this tab's kind: just after a tab switch it can still be the other tab's. */
    private fun autoFor(k: Kind) = auto.value.takeIf { it.kind == k } ?: Auto()
    /** Bounded LRU cache (max 8 entries) to prevent unbounded memory growth across provider/setting switches. */
    private val autoSeen = object : java.util.LinkedHashMap<Triple<Long?, Kind, List<Boolean>>, Auto>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<Long?, Kind, List<Boolean>>, Auto>?): Boolean = size > 8
    }
    private val auto: StateFlow<Auto> = combine(providerId, kind, c.settings.settings.map { listOf(it.vodAutoLibrary, it.vodAutoLibraryAll, it.vodTrending, it.tmdbKey.isNotBlank()) }.distinctUntilChanged(),
        // While the library fills, at most once a minute.
        c.autoLibrary.version.sample(60_000).onStart { emit(0) }, c.autoLibrary.trending) { p, k, s, _, tr -> Triple(p, k, s) to tr }
        .transformLatest { (pks, tr) -> val (p, k, s) = pks; val (library, all, trending, hasKey) = s
            if (!hasKey || !(library || trending)) { emit(Auto()); return@transformLatest }
            // Building the index takes seconds on a slow box: the tab's last one shows at once, the fresh one follows.
            synchronized(autoSeen) { autoSeen[pks] }?.let { emit(it) }
            emit(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val ids = c.providerRepository.inUse(p, k) // Trending always looks in every playlist in use
                if (ids.isEmpty()) return@withContext Auto(k)
                val series = k == Kind.SERIES
                val cache = if (library) c.db.tmdbTitleDao().all().associateBy { it.key } else emptyMap()
                val (genres, trend) = buildAutoCategoriesPaged(
                    series = series,
                    library = library,
                    allPlaylists = all,
                    activeProviderId = p,
                    cache = cache,
                    trendingKeys = if (trending) tr[k].orEmpty() else emptyList(),
                    readPage = { limit, offset ->
                        if (series) c.db.seriesDao().titlesPage(ids, limit, offset)
                        else c.db.movieDao().titlesPage(ids, limit, offset)
                    },
                )
                Auto(k, genres, trend).also { built -> synchronized(autoSeen) { autoSeen[pks] = built } }
            })
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(10_000), Auto())

    // Fills the TMDB cache in the background (does nothing without a key, or with both switches off, or while a run goes).
    init { viewModelScope.launch { val s = c.settings.settings.first(); c.autoLibrary.start(c.background, s.tmdbKey, s.vodAutoLibrary, s.vodTrending) } }

    val categories: StateFlow<List<RailCategory>> = combine(providerKey, kind) { (p, type), k -> Triple(p, type, k) }
        .flatMapLatest { (p, type, k) ->
            val isStremio = type == ProviderType.STREMIO
            val counts = if (k == Kind.MOVIE) {
                if (isStremio) c.db.movieDao().observeMembershipCounts(p) else c.db.movieDao().observeCounts(p)
            } else {
                if (isStremio) c.db.seriesDao().observeMembershipCounts(p) else c.db.seriesDao().observeCounts(p)
            }
            combine(c.db.categoryDao().observeVisible(p, k), counts, categoryStrip, continueWatching, c.settings.settings.map { it.vodRecentlyAdded }.distinctUntilChanged()) { cats, n, strip, cont, recent ->
                val byId = n.associate { it.categoryId to it.n }
                val shown = cats.map { RailCategory(it.cleaned(strip), byId[it.id] ?: 0) }.filter { it.count > 0 }
                // Continue watching is a category too, so every theme's rows, rails and lists show it first.
                listOfNotNull(cont.takeIf { it.isNotEmpty() }?.let { RailCategory(CategoryEntity(CONTINUE_ID, p, k, "", app.getString(R.string.vod_continue_watching)), it.size) },
                    // #201: the newest titles of every shown category.
                    shown.takeIf { recent && it.isNotEmpty() }?.let { l -> RailCategory(CategoryEntity(RECENT_ID, p, k, "", app.getString(R.string.vod_recently_added)), minOf(l.sumOf { it.count }, GRID_LIMIT)) }) + shown
            }.let { base -> combine(base, auto, c.autoLibrary.genreNames) { l, a0, names -> val a = a0.takeIf { it.kind == k } ?: Auto()
                // Trending, then the genres A–Z, after Continue watching and Recently added.
                val extra = listOfNotNull(a.trending.takeIf { it.isNotEmpty() }?.let { RailCategory(CategoryEntity(TRENDING_ID, p, k, "", app.getString(R.string.vod_trending)), it.size) }) +
                    a.genres.mapNotNull { (g, ids) -> names[k]?.get(g)?.let { n -> RailCategory(CategoryEntity(GENRE_BASE - g, p, k, "", n), ids.size) } }.sortedBy { it.category.name }
                val at = l.indexOfFirst { it.category.id >= 0 }.let { if (it < 0) l.size else it }
                l.take(at) + extra + l.drop(at)
            } }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val favourites: StateFlow<List<VodItem>> = combine(providerId, kind) { p, k -> p to k }
        .flatMapLatest { (p, k) -> c.settings.settings.map { it.favouritesPerPlaylist }.distinctUntilChanged().flatMapLatest { own -> (if (own) c.db.favouriteDao().observe(p, k) else c.db.favouriteDao().observeShown(p, k)).map { k to it } } }
        .mapLatest { (k, favs) -> items(k, favs.map(FavouriteEntity::itemId)) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Category shown as a full poster grid (picked from the rail); null = home rows. */
    val gridCategory = MutableStateFlow<CategoryEntity?>(null)

    /** The rail's sections for the other playlists (this tab's kind on), and which are opened (this session only). */
    val otherPlaylists: StateFlow<List<com.matflixtv.app.data.repo.OtherPlaylist>> =
        com.matflixtv.app.data.repo.otherPlaylists(c.db, c.providerRepository.activeProviderId, kind, c.settings.settings.map { it.playlistOrder }.distinctUntilChanged())
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList()) // only while a rail shows: counts re-run on every sync write
    val expandedPlaylists = MutableStateFlow<Set<Long>>(emptySet())
    private var pendingGrid: CategoryEntity? = null

    /** Opens [cat]'s grid once its playlist (being switched to) has loaded its categories. */
    fun openAfterSwitch(cat: CategoryEntity) { pendingGrid = cat; gridCategory.value = null; focused.value = null }

    private var serverGrid: Long? = null // the media-server grid openOther opened, kept when the rail's categories change
    /**
     * OK on another playlist's category. A media server's grid opens right here: switching to it made it the active
     * playlist, which emptied Live TV and moved the open-source guide sync onto it (Reddit / Thomson report, 0.7.0).
     * True = the caller switches to that playlist (IPTV playlists, as before).
     */
    fun openOther(cat: CategoryEntity): Boolean {
        if (otherPlaylists.value.find { it.provider.id == cat.providerId }?.provider?.type?.mediaServer != true) {
            openAfterSwitch(cat); return true
        }
        serverGrid = cat.id; gridCategory.value = cat; focused.value = null
        return false
    }
    /** Tracks the last opened quick-access tile per kind so Back restores focus to that shortcut even after opening titles inside the grid. */
    var quickAccessReturnTile: Pair<Kind, QuickAccessTileType>? = null

    /** Opens a quick-access Stremio catalogue tile in the existing full catalogue grid without switching the active IPTV playlist. */
    fun openQuickAccess(tile: QuickAccessTile) {
        quickAccessReturnTile = kind.value to tile.type
        serverGrid = tile.category.id
        gridCategory.value = tile.category
        focused.value = null
    }

    /** #134: All shows one grid (Settings › Movies & Series › All as one list). */
    val allOneList: StateFlow<Boolean> = c.settings.settings.map { it.vodAllOneList }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private data class GridQuery(
        val kind: Kind,
        val category: CategoryEntity?,
        val allOneList: Boolean,
        val categories: List<RailCategory>,
        val vodSort: com.matflixtv.app.data.settings.VodSort,
        val randomise: Boolean,
    )
    val grid: StateFlow<List<VodItem>> = combine(
        combine(kind, gridCategory, allOneList, categories) { k, cat, one, cats -> Triple(k, cat, one to cats) },
        combine(vodSort, randomisePlaylistCatalogues) { sort, rand -> sort to rand },
    ) { (k, cat, oneCats), (sort, rand) -> GridQuery(k, cat, oneCats.first, oneCats.second, sort, rand) }
        .flatMapLatest { (k, cat, one, cats, _, _) -> if (cat?.id == CONTINUE_ID) continueWatching else kotlinx.coroutines.flow.flow {
            emit(cat?.let { inCategory(k, it.id, GRID_LIMIT) } ?: if (one) inCategories(k, cats.map { it.category.id }.filter { it >= 0 }) else emptyList())
        } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The in-category search bar's text; [searchDisplay] null = no query, show the normal rows/grid. */
    val query = MutableStateFlow("")
    private val searchLimit = MutableStateFlow(VOD_SEARCH_PAGE_SIZE)
    private val searchScope = combine(kind, gridCategory) { k, g -> k to g?.id }

    init {
        viewModelScope.launch {
            combine(query, searchScope) { q, s -> q to s }.distinctUntilChanged().collect {
                searchLimit.value = VOD_SEARCH_PAGE_SIZE
            }
        }
    }

    fun setQuery(text: String) {
        if (query.value != text) {
            searchLimit.value = VOD_SEARCH_PAGE_SIZE
            query.value = text
        }
    }

    fun loadMoreSearchResults() {
        val current = searchDisplay.value ?: return
        if (current.localLoading || current.loadingMore || !current.hasMoreLocal) return
        searchLimit.update { it + VOD_SEARCH_PAGE_SIZE }
    }

    private val localSearchState: StateFlow<VodLocalSearchState?> = vodPagedSearchFlow(
        query = query,
        scope = searchScope,
        limit = searchLimit,
        version = c.search.version,
    ) { k, cat, q, limit ->
        val p = provider.value ?: return@vodPagedSearchFlow com.matflixtv.app.data.search.Section(emptyList(), 0)
        // All searches every playlist in use (active first); a category searches only its own playlist.
        val providerIds = if (cat == null) inUse(k) else listOf(gridCategory.value?.takeIf { it.id == cat }?.providerId ?: p.id)
        c.search.inCategoryPage(providerIds, k, cat?.takeIf { it >= 0 }, q, limit)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val providersById: StateFlow<Map<Long, ProviderEntity>> = c.db.providerDao().observeAll()
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /**
     * Locally resolved quick-access Matflix Premium catalogue tiles (Latest, Trending, Netflix, Disney+)
     * for the current tab ([kind]). Uses only synced Room categories/counts and cached Stremio
     * metadata — zero extra network calls.
     */
    val quickAccessTiles: StateFlow<List<QuickAccessTile>> = combine(
        combine(kind, providersById, c.providerRepository.activeProviderId) { k, provs, activeId -> Triple(k, provs, activeId) },
        combine(otherPlaylists, categories, c.stremioSession.metaByProvider) { others, cats, meta -> Triple(others, cats, meta) },
        c.settings.settings.map { it.parentalOn }.distinctUntilChanged(),
    ) { (k, provs, activeId), (others, cats, meta), parental ->
        val catsByProvider = HashMap<Long, List<Pair<CategoryEntity, Int>>>()
        others.forEach { o ->
            if (o.provider.type == ProviderType.STREMIO) {
                catsByProvider[o.provider.id] = o.categories
            }
        }
        // Also support the edge case where a Stremio provider is the active provider.
        if (activeId != null && provs[activeId]?.type == ProviderType.STREMIO) {
            catsByProvider[activeId] = cats
                .filter { it.category.id >= 0 && it.category.providerId == activeId }
                .map { it.category to it.count }
        }
        resolveQuickAccessTiles(
            kind = k,
            providers = provs.values.toList(),
            activeProviderId = activeId,
            categoriesByProvider = catsByProvider,
            metaByProvider = meta,
            parentalOn = parental,
        )
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val mergeSearch: StateFlow<Boolean> = c.settings.settings
        .map { it.mergeIptvStremioSearch }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.data.settings.AppSettings().mergeIptvStremioSearch)

    val preferredPlaybackQuality: StateFlow<com.matflixtv.app.data.settings.PreferredPlaybackQuality> = c.settings.settings
        .map { it.preferredPlaybackQuality }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.data.settings.AppSettings().preferredPlaybackQuality)

    private val parentalPolicySignature: StateFlow<String> = c.settings.settings
        .map { "${it.parentalOn}|${it.parentalPin != null}|${it.lockUnrated}|${it.ageLimit.name}" }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, "false|false|false|A12")

    /** Increments/changes whenever unified source availability is invalidated by settings, parental, or provider changes. */
    val unifiedSourceVersion: StateFlow<Long> = combine(
        c.unifiedVodSources.generation,
        mergeSearch,
        providersById,
        parentalPolicySignature,
    ) { gen, merge, providers, parentalSig ->
        (gen * 31L + com.matflixtv.app.data.search.unifiedSearchConfigSignature(merge, providers.values).hashCode()) * 31L +
            parentalSig.hashCode()
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, 0L)

    /**
     * Changes only on genuine structural source invalidations (merge setting, providers, or parental
     * policy) — never when a newly discovered quality group finishes registering or when an unrelated
     * background movie/series catalogue revision occurs.
     */
    val sourceInvalidationVersion: StateFlow<Long> = combine(
        mergeSearch,
        providersById,
        parentalPolicySignature,
    ) { merge, providers, parentalSig ->
        com.matflixtv.app.data.search.unifiedSearchConfigSignature(merge, providers.values).hashCode().toLong() * 31L +
            parentalSig.hashCode()
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, 0L)

    /**
     * Live Stremio catalogue search for Search All Movies / Search All Series (`gridCategory == null`).
     * Explicitly category-scoped searches (`gridCategory != null`) emit `null` key so they stay strictly local.
     */
    private val vodStremioProviderKey: kotlinx.coroutines.flow.Flow<String?> = combine(
        kind,
        gridCategory,
        c.providerRepository.activeProviderId,
        c.db.providerDao().observeAll(),
    ) { k, cat, activeId, providers ->
        if (cat != null) return@combine null
        val linked = com.matflixtv.app.data.search.activeStremioProviders(providers, activeId)
            .filter { it.loads(k) }
        if (linked.isEmpty()) null
        else "${k.name}::" + linked.joinToString("|") { "${it.id}:${it.contentOff}:${it.password.hashCode()}" }
    }.distinctUntilChanged()

    private val vodStremioAvailable: StateFlow<Boolean> = vodStremioProviderKey.map { it != null }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val vodStremioSearch: StateFlow<com.matflixtv.app.ui.search.StremioSearchState> =
        com.matflixtv.app.ui.search.stremioSearchFlow(query, vodStremioProviderKey) { q ->
            val currentKind = kind.value
            c.stremioSearch.search(
                query = q,
                activeProviderId = c.providerRepository.activeProviderId.first(),
                kinds = setOf(currentKind),
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.ui.search.StremioSearchState.INACTIVE)

    /** Combined search display model for Movies / Series screens (supports merged mode, separate Stremio mode, immediate loading, and incremental paging). */
    data class VodSearchDisplay(
        val primary: List<VodItem>,
        val stremioSeparate: List<VodItem> = emptyList(),
        val stremioActive: Boolean = false,
        val stremioLoading: Boolean = false,
        val merged: Boolean = false,
        val query: String = "",
        val localLoading: Boolean = false,
        val loadingMore: Boolean = false,
        val totalLocal: Int = primary.size,
        val hasMoreLocal: Boolean = false,
    )

    private data class VodSearchMeta(
        val kind: Kind,
        val gridCat: CategoryEntity?,
        val merge: Boolean,
        val providers: Map<Long, ProviderEntity>,
    )

    private data class VodSearchInputs(
        val local: VodLocalSearchState?,
        val stremio: com.matflixtv.app.ui.search.StremioSearchState,
        val stremioAvailable: Boolean,
        val kind: Kind,
        val gridCat: CategoryEntity?,
        val merge: Boolean,
        val providers: Map<Long, ProviderEntity>,
    )

    val searchDisplay: StateFlow<VodSearchDisplay?> = combine(
        combine(localSearchState, vodStremioSearch, vodStremioAvailable) { l, s, avail -> Triple(l, s, avail) },
        combine(kind, gridCategory, mergeSearch, providersById) { k, g, m, p -> VodSearchMeta(k, g, m, p) },
    ) { (local, stremio, avail), meta ->
        VodSearchInputs(
            local = local,
            stremio = stremio,
            stremioAvailable = avail,
            kind = meta.kind,
            gridCat = meta.gridCat,
            merge = meta.merge,
            providers = meta.providers,
        )
    }.mapLatest { input ->
        withContext(Dispatchers.Default) {
            val sig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(input.merge, input.providers.values)
            c.unifiedVodSources.invalidateForConfig(sig)
            val localState = input.local ?: return@withContext null
            val trimmedQuery = localState.query.trim()
            val stremioEligible = input.gridCat == null && input.stremioAvailable &&
                trimmedQuery.length >= com.matflixtv.app.data.search.STREMIO_SEARCH_MIN_CHARS
            val stremioForCurrentQuery = input.stremio.active && input.stremio.query == trimmedQuery
            val stremioLoadingNow = stremioEligible && (!stremioForCurrentQuery || input.stremio.loading)

            // While the new query is debouncing or running its initial local lookup, show immediate loading feedback
            // and never surface stale results from an earlier query.
            if (localState.loading) {
                return@withContext VodSearchDisplay(
                    primary = emptyList(),
                    stremioActive = stremioEligible,
                    stremioLoading = stremioLoadingNow,
                    merged = input.merge && input.gridCat == null,
                    query = localState.query,
                    localLoading = true,
                    loadingMore = false,
                    totalLocal = 0,
                    hasMoreLocal = false,
                )
            }

            val local = localState.items
            // Preserve explicitly category-scoped search as strictly local-only, while still grouping
            // IPTV playlist quality variants within non-Stremio categories.
            if (input.gridCat != null) {
                val (dedupedLocal, localGroups) = com.matflixtv.app.data.search.deduplicateCatalogueQualityVariants(
                    items = local,
                    providers = input.providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                )
                ensureActive()
                if (localGroups.isNotEmpty()) {
                    registerLocalGroupsPreservingStremio(localGroups, sig)
                }
                return@withContext VodSearchDisplay(
                    primary = dedupedLocal,
                    merged = false,
                    query = localState.query,
                    localLoading = false,
                    loadingMore = localState.loadingMore,
                    totalLocal = localState.total,
                    hasMoreLocal = localState.hasMore,
                )
            }
            val remoteForKind = if (stremioForCurrentQuery) {
                if (input.kind == Kind.MOVIE) input.stremio.movies.items else input.stremio.series.items
            } else {
                emptyList()
            }
            if (input.merge) {
                val mergedResult = com.matflixtv.app.data.search.mergeUnifiedVodResults(
                    localItems = local,
                    stremioItems = remoteForKind,
                    providers = input.providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                )
                ensureActive()
                c.unifiedVodSources.registerAll(mergedResult.groupsByKey, configSignature = sig)
                VodSearchDisplay(
                    primary = mergedResult.section.items,
                    stremioActive = stremioEligible || stremioForCurrentQuery,
                    stremioLoading = stremioLoadingNow,
                    merged = true,
                    query = localState.query,
                    localLoading = false,
                    loadingMore = localState.loadingMore,
                    totalLocal = localState.total,
                    hasMoreLocal = localState.hasMore,
                )
            } else {
                val (localStremio, localIptv) = local.partition {
                    input.providers[it.providerId]?.type == ProviderType.STREMIO
                }
                val groupedIptv = com.matflixtv.app.data.search.mergeUnifiedVodResults(
                    localItems = localIptv,
                    stremioItems = emptyList(),
                    providers = input.providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                )
                ensureActive()
                if (groupedIptv.groupsByKey.isNotEmpty()) {
                    c.unifiedVodSources.registerAll(groupedIptv.groupsByKey, configSignature = sig)
                }
                val separateStremio = combineSeparateStremio(localStremio, remoteForKind)
                VodSearchDisplay(
                    primary = groupedIptv.section.items,
                    stremioSeparate = separateStremio,
                    stremioActive = stremioEligible || stremioForCurrentQuery || separateStremio.isNotEmpty(),
                    stremioLoading = stremioLoadingNow,
                    merged = false,
                    query = localState.query,
                    localLoading = false,
                    loadingMore = localState.loadingMore,
                    totalLocal = localState.total,
                    hasMoreLocal = localState.hasMore,
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun combineSeparateStremio(local: List<VodItem>, remote: List<VodItem>): List<VodItem> {
        if (local.isEmpty()) return remote
        if (remote.isEmpty()) return local
        val seen = HashSet<String>(local.size + remote.size)
        val out = ArrayList<VodItem>(local.size + remote.size)
        fun key(v: VodItem): String =
            com.matflixtv.app.data.addons.TitleMatcher.extractImdbId(v.remoteId)?.let { "imdb:$it" } ?: "rid:${v.remoteId.lowercase()}"
        for (v in local) if (seen.add(key(v))) out += v
        for (v in remote) if (seen.add(key(v))) out += v
        return out
    }

    val matches: StateFlow<List<VodItem>?> = searchDisplay.map { it?.primary }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private suspend fun inUse(k: Kind): List<Long> = provider.value?.id?.let { c.providerRepository.inUse(it, k) } ?: emptyList()

    /** Media servers' own part-watched titles into Continue watching (each at most every 5 min). */
    fun refreshResume() { viewModelScope.launch { inUse(kind.value).forEach { c.providerRepository.importResume(it) } } }

    private var warmJob: kotlinx.coroutines.Job? = null

    fun warmSearch() {
        val targetKind = kind.value
        warmJob?.cancel()
        warmJob = viewModelScope.launch {
            inUse(targetKind).forEach { c.search.warm(it, emptyList(), listOf(targetKind)) }
        }
    }

    val focused = MutableStateFlow<VodItem?>(null)
    /** #55: the title opened from the rows/grid, so Back lands on it (the screen is rebuilt after the detail page). */
    data class Reopen(val kind: Kind, val gridId: Long?, val row: Any?, val index: Int, val listIndex: Int, val listOffset: Int)
    var reopen: Reopen? = null
    enum class DetailLoadState { LOADING, LOADED, FAILED }

    val details = MutableStateFlow<Map<Pair<Kind, Long>, VodDetail>>(emptyMap())
    val detailLoadStates = MutableStateFlow<Map<Pair<Kind, Long>, DetailLoadState>>(emptyMap())
    /** Per-episode playback sources keyed by `item.detailKey -> (season, episode) -> UnifiedEpisodeSources`. */
    val episodeSources = MutableStateFlow<Map<Pair<Kind, Long>, Map<Pair<Int, Int>, com.matflixtv.app.data.search.UnifiedEpisodeSources>>>(emptyMap())
    /** Add-ons › TMDB: scores by [detailKey], looked up when a detail page opens. */
    val tmdb = MutableStateFlow<Map<Pair<Kind, Long>, Double>>(emptyMap())
    /** Maps transient negative detailKeys (unimported remote Stremio search hits) to their on-demand Room row id. */
    val resolvedIds = MutableStateFlow<Map<Pair<Kind, Long>, Long>>(emptyMap())
    private val persistMutex = Mutex()

    /** Tracks which `details` keys were enriched with unified merged episodes so they are evicted on structural invalidation. */
    private val mergedDetailKeys = java.util.Collections.synchronizedSet(HashSet<Pair<Kind, Long>>())
    /** Raw unmerged per-variant series details & episodes — never populated with merged UI details. */
    private val rawSeriesDetails = java.util.concurrent.ConcurrentHashMap<Pair<Kind, Long>, VodDetail>()
    private val rawSeriesEpisodes = java.util.concurrent.ConcurrentHashMap<Pair<Kind, Long>, List<Episode>>()
    private val primaryDetailJobs = java.util.concurrent.ConcurrentHashMap<Pair<Kind, Long>, kotlinx.coroutines.Job>()
    private val seriesMergeJobs = java.util.concurrent.ConcurrentHashMap<Pair<Kind, Long>, kotlinx.coroutines.Job>()
    private val seriesMergeJobSignatures = java.util.concurrent.ConcurrentHashMap<Pair<Kind, Long>, String>()
    private val mergedEpisodeSourceSignatures = java.util.concurrent.ConcurrentHashMap<Pair<Kind, Long>, String>()

    /**
     * On-demand Stremio-to-playlist matches resolved when opening a single Stremio catalogue title,
     * keyed by the opened Stremio item's `detailKey`. Never populated by bulk-scanning catalogues.
     */
    val resolvedBrowseGroups = MutableStateFlow<Map<Pair<Kind, Long>, com.matflixtv.app.data.search.UnifiedVodGroup>>(emptyMap())
    private val stremioBrowseCache = com.matflixtv.app.data.search.StremioBrowseMatchCache(maxEntries = 128)
    private val stremioBrowseGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val stremioBrowseLock = Any()
    private var stremioBrowseJob: kotlinx.coroutines.Job? = null
    private var stremioBrowseKey: Pair<Kind, Long>? = null
    private var stremioBrowseDeferred: kotlinx.coroutines.CompletableDeferred<com.matflixtv.app.data.search.UnifiedVodGroup?>? = null
    @Volatile private var stremioBrowseKind: Kind? = null

    /**
     * Cancels any in-flight on-demand Stremio-to-playlist resolution when leaving a detail page,
     * disabling unified matching, or invalidating the affected VOD [kindFilter].
     */
    fun cancelStremioBrowseResolution(kindFilter: Kind? = null) {
        val jobToCancel = synchronized(stremioBrowseLock) {
            if (kindFilter != null && stremioBrowseKind != kindFilter) return
            stremioBrowseGen.incrementAndGet()
            val job = stremioBrowseJob
            stremioBrowseJob = null
            stremioBrowseKind = null
            stremioBrowseKey = null
            stremioBrowseDeferred = null
            job
        }
        jobToCancel?.cancel()
    }

    /** Returns true when [item] belongs to a Stremio catalogue/provider. */
    fun isStremioCatalogItem(item: VodItem): Boolean =
        com.matflixtv.app.data.search.isStremioVodItem(item, providersById.value)

    fun isMatflixPlaylistItem(item: VodItem): Boolean =
        providersById.value[item.providerId]?.let { com.matflixtv.app.data.search.isMatflixIptvProvider(it) } == true

    /**
     * Returns the matched Matflix TV / local playlist primary item for an opened Stremio catalogue item
     * when unified matching is enabled and the resolved match is still backed by active providers,
     * or [item] itself otherwise.
     */
    fun resolvedBrowseItem(item: VodItem): VodItem {
        if (!mergeSearch.value) return item
        val group = resolvedBrowseGroups.value[item.detailKey] ?: return item
        val sets = activeProviderIdSets(item.kind) ?: return group.primary
        val active = group.filterActive(sets.first, sets.second)
        return if (active != null && active.hasIptv && item.providerId in sets.second) active.primary else item
    }

    /**
     * On-demand single-title cross-reference for a Stremio catalogue item opened by the user.
     *
     * Runs strictly for [item], reuses any active in-flight lookup for the same item, cancels
     * superseded requests for other items, uses targeted per-kind VOD revisions (unaffected by
     * live channel or EPG updates), revalidates generation, merge setting, provider availability,
     * category visibility, and parental restrictions immediately before publishing, keeps resolved
     * records bounded, and performs zero external metadata network calls.
     */
    suspend fun resolveStremioBrowseItem(item: VodItem): com.matflixtv.app.data.search.UnifiedVodGroup? {
        var activeToReuse: kotlinx.coroutines.CompletableDeferred<com.matflixtv.app.data.search.UnifiedVodGroup?>? = null
        var prevJob: kotlinx.coroutines.Job? = null
        var myGen = 0L
        synchronized(stremioBrowseLock) {
            val active = stremioBrowseDeferred
            if (stremioBrowseKey == item.detailKey && active != null && active.isActive) {
                activeToReuse = active
            } else {
                myGen = stremioBrowseGen.incrementAndGet()
                prevJob = stremioBrowseJob
                stremioBrowseJob = null
                stremioBrowseKey = null
                stremioBrowseDeferred = null
                stremioBrowseKind = item.kind
            }
        }
        activeToReuse?.let { return it.await() }
        prevJob?.cancel()

        val providers = providersById.value
        if (!mergeSearch.value || !com.matflixtv.app.data.search.isStremioVodItem(item, providers)) {
            if (resolvedBrowseGroups.value.containsKey(item.detailKey)) {
                resolvedBrowseGroups.update { it - item.detailKey }
            }
            return null
        }

        val sigBase = com.matflixtv.app.data.search.unifiedSearchConfigSignature(true, providers.values)
        val startVodRev = c.search.vodRevision(item.kind)
        val startParentalSig = parentalPolicySignature.value
        val parentalActive = parentalOn.value
        val cacheSig = "$sigBase|rev=$startVodRev|p=$startParentalSig"

        fun isRequestStillValid(): Boolean =
            com.matflixtv.app.data.search.StremioBrowseValidationContext(
                expectedGen = myGen,
                currentGen = stremioBrowseGen.get(),
                mergeEnabled = mergeSearch.value,
                expectedConfigSig = sigBase,
                currentConfigSig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(
                    mergeSearch.value,
                    providersById.value.values,
                ),
                expectedVodRev = startVodRev,
                currentVodRev = c.search.vodRevision(item.kind),
                expectedParentalSig = startParentalSig,
                currentParentalSig = parentalPolicySignature.value,
            ).isStillValid()

        suspend fun revalidateCandidateGroup(
            candidate: com.matflixtv.app.data.search.UnifiedVodGroup,
        ): com.matflixtv.app.data.search.UnifiedVodGroup? {
            if (!isRequestStillValid()) return null
            val sets = activeProviderIdSets(item.kind)
            val filtered = if (sets != null) {
                if (item.providerId !in sets.second) return null
                candidate.filterActive(sets.first, sets.second)
            } else {
                candidate
            } ?: return null
            if (!filtered.hasIptv) return null
            val primaryCatId = filtered.primary.categoryId
            if (primaryCatId != null) {
                val cat = c.db.categoryDao().get(primaryCatId)
                if (cat != null && (cat.hidden || cat.locked || (parentalOn.value && cat.parentalLock))) {
                    return null
                }
            }
            return if (isRequestStillValid()) filtered else null
        }

        // Reuse an already-registered unified group if still valid (e.g. opened from unified search).
        unifiedGroupFor(item)?.takeIf { it.hasIptv }?.let { existing ->
            val validated = revalidateCandidateGroup(existing)
            if (validated != null && isRequestStillValid()) {
                resolvedBrowseGroups.update {
                    com.matflixtv.app.data.search.putBoundedBrowseGroup(it, item.detailKey, validated, maxEntries = 64)
                }
                return validated
            }
        }

        val (hit, cachedGroup) = stremioBrowseCache.get(item.detailKey, cacheSig)
        if (hit) {
            if (!isRequestStillValid()) return null
            if (cachedGroup != null) {
                val validated = revalidateCandidateGroup(cachedGroup)
                if (validated != null && isRequestStillValid()) {
                    val registered = c.unifiedVodSources.registerAll(
                        mapOf(validated.primary.detailKey to validated, item.detailKey to validated),
                        configSignature = sigBase,
                    )
                    if (registered && isRequestStillValid()) {
                        resolvedBrowseGroups.update {
                            com.matflixtv.app.data.search.putBoundedBrowseGroup(it, item.detailKey, validated, maxEntries = 64)
                        }
                        return validated
                    }
                }
                stremioBrowseCache.remove(item.detailKey)
                resolvedBrowseGroups.update { it - item.detailKey }
                return null
            } else {
                if (resolvedBrowseGroups.value.containsKey(item.detailKey)) {
                    resolvedBrowseGroups.update { it - item.detailKey }
                }
                return null
            }
        }

        val deferred = kotlinx.coroutines.CompletableDeferred<com.matflixtv.app.data.search.UnifiedVodGroup?>()
        val job = viewModelScope.launch(Dispatchers.Default) {
            try {
                val activeId = provider.value?.id
                val localProviderIds = providers.values
                    .filter { it.type != ProviderType.STREMIO && (it.enabled || it.id == activeId) && it.loads(item.kind) }
                    .sortedWith(
                        compareBy<ProviderEntity>(
                            { !com.matflixtv.app.data.search.isMatflixIptvProvider(it) },
                            { it.id != activeId },
                            { it.type.mediaServer },
                            { it.id },
                        ),
                    )
                    .map { it.id }

                if (localProviderIds.isEmpty()) {
                    if (isRequestStillValid()) {
                        stremioBrowseCache.put(item.detailKey, cacheSig, null)
                    }
                    deferred.complete(null)
                    return@launch
                }

                val candidateMap = LinkedHashMap<Pair<Long, Long>, VodItem>()

                // 1) Direct local remoteId lookup when the item carries an IMDb/TMDB ID that a local provider may share.
                val rawRemoteId = item.remoteId.trim()
                if (rawRemoteId.isNotEmpty()) {
                    val directIds = ArrayList<Long>()
                    for (pid in localProviderIds) {
                        ensureActive()
                        if (!isRequestStillValid()) {
                            deferred.complete(null)
                            return@launch
                        }
                        val rows = if (item.kind == Kind.MOVIE) c.db.movieDao().idsFor(pid, listOf(rawRemoteId))
                        else c.db.seriesDao().idsFor(pid, listOf(rawRemoteId))
                        rows.forEach { directIds += it.id }
                    }
                    if (directIds.isNotEmpty()) {
                        items(item.kind, directIds.distinct()).forEach { v ->
                            candidateMap.putIfAbsent(v.providerId to v.id, v)
                        }
                    }
                }

                // 2) Fast bounded lookup through the existing in-memory SearchRepository folded title index.
                val queries = com.matflixtv.app.data.search.buildLocalCandidateQueries(item)
                for (q in queries) {
                    ensureActive()
                    if (!isRequestStillValid()) {
                        deferred.complete(null)
                        return@launch
                    }
                    val page = c.search.inCategoryPage(
                        providerIds = localProviderIds,
                        kind = item.kind,
                        categoryId = null,
                        query = q,
                        limit = 40,
                    )
                    for (v in page.items) {
                        candidateMap.putIfAbsent(v.providerId to v.id, v)
                        if (candidateMap.size >= 64) break
                    }
                    if (candidateMap.size >= 64) break
                }

                if (candidateMap.isEmpty()) {
                    if (isRequestStillValid()) {
                        stremioBrowseCache.put(item.detailKey, cacheSig, null)
                    }
                    deferred.complete(null)
                    return@launch
                }

                // 3) Respect hidden, locked, and parental-locked categories for the narrow candidate set.
                val categoryIds = candidateMap.values.mapNotNull { it.categoryId }.distinct()
                val blockedCatIds = HashSet<Long>()
                for (catId in categoryIds) {
                    ensureActive()
                    val cat = c.db.categoryDao().get(catId)
                    if (cat != null && (cat.hidden || cat.locked || (parentalActive && cat.parentalLock))) {
                        blockedCatIds += catId
                    }
                }
                val visibleCandidates = candidateMap.values.filter { v ->
                    v.categoryId == null || v.categoryId !in blockedCatIds
                }

                // 4) Local-only TMDB ID cache lookup (zero network calls).
                val isSeries = item.kind == Kind.SERIES
                val localTmdbIds = HashMap<Pair<Kind, Long>, Long>()
                suspend fun lookupLocalTmdb(v: VodItem) {
                    val direct = com.matflixtv.app.data.search.extractLocalTmdbId(v.remoteId)
                    if (direct != null) {
                        localTmdbIds[v.detailKey] = direct
                        return
                    }
                    val dbKey = com.matflixtv.app.data.addons.tmdbKey(isSeries, v.name, v.year) ?: return
                    runCatching { c.db.tmdbDao().get(dbKey)?.tmdbId }.getOrNull()?.let { id ->
                        localTmdbIds[v.detailKey] = id
                    }
                }
                lookupLocalTmdb(item)
                for (cand in visibleCandidates) {
                    ensureActive()
                    lookupLocalTmdb(cand)
                }

                val matchedGroup = com.matflixtv.app.data.search.matchStremioTitleToLocalCandidates(
                    stremioItem = item,
                    localCandidates = visibleCandidates,
                    providers = providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                    tmdbLookup = { localTmdbIds[it.detailKey] },
                )

                // Final pre-publish revalidation: generation, merge toggle, provider availability,
                // targeted VOD revision, category visibility, and parental restrictions must all still hold.
                ensureActive()
                if (!isRequestStillValid()) {
                    deferred.complete(null)
                    return@launch
                }

                val validatedGroup = matchedGroup?.let { revalidateCandidateGroup(it) }
                if (!isRequestStillValid()) {
                    deferred.complete(null)
                    return@launch
                }

                if (validatedGroup != null) {
                    val registered = c.unifiedVodSources.registerAll(
                        mapOf(
                            validatedGroup.primary.detailKey to validatedGroup,
                            item.detailKey to validatedGroup,
                        ),
                        configSignature = sigBase,
                    )
                    if (registered && isRequestStillValid()) {
                        stremioBrowseCache.put(item.detailKey, cacheSig, validatedGroup)
                        resolvedBrowseGroups.update {
                            com.matflixtv.app.data.search.putBoundedBrowseGroup(it, item.detailKey, validatedGroup, maxEntries = 64)
                        }
                        deferred.complete(validatedGroup)
                    } else {
                        deferred.complete(null)
                    }
                } else {
                    stremioBrowseCache.put(item.detailKey, cacheSig, null)
                    if (resolvedBrowseGroups.value.containsKey(item.detailKey)) {
                        resolvedBrowseGroups.update { it - item.detailKey }
                    }
                    deferred.complete(null)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                deferred.complete(null)
                throw ce
            } catch (t: Throwable) {
                Log.w("MatflixVod", "Stremio browse match failed for ${item.name}", t)
                deferred.complete(null)
            } finally {
                synchronized(stremioBrowseLock) {
                    if (stremioBrowseDeferred === deferred) {
                        stremioBrowseJob = null
                        stremioBrowseKey = null
                        stremioBrowseDeferred = null
                        stremioBrowseKind = null
                    }
                }
            }
        }
        synchronized(stremioBrowseLock) {
            if (stremioBrowseGen.get() == myGen) {
                stremioBrowseJob = job
                stremioBrowseKey = item.detailKey
                stremioBrowseDeferred = deferred
                stremioBrowseKind = item.kind
            } else {
                job.cancel()
                deferred.complete(null)
            }
        }
        return deferred.await()
    }

    private val localVariantCache = com.matflixtv.app.data.search.StremioBrowseMatchCache(maxEntries = 128)
    private val localVariantGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val localVariantLock = Any()
    private var localVariantJob: kotlinx.coroutines.Job? = null
    private var localVariantKey: Pair<Kind, Long>? = null
    private var localVariantDeferred: kotlinx.coroutines.CompletableDeferred<com.matflixtv.app.data.search.UnifiedVodGroup?>? = null
    @Volatile private var localVariantKind: Kind? = null

    /** Cancels any in-flight on-demand cross-category local quality variant lookup. */
    fun cancelLocalVariantResolution(kindFilter: Kind? = null) {
        val jobToCancel = synchronized(localVariantLock) {
            if (kindFilter != null && localVariantKind != kindFilter) return
            localVariantGen.incrementAndGet()
            val job = localVariantJob
            localVariantJob = null
            localVariantKind = null
            localVariantKey = null
            localVariantDeferred = null
            job
        }
        jobToCancel?.cancel()
    }

    private fun currentUnifiedConfigSig(): String =
        com.matflixtv.app.data.search.unifiedSearchConfigSignature(mergeSearch.value, providersById.value.values)

    private fun registerLocalGroupsPreservingStremio(
        groups: Map<Pair<Kind, Long>, com.matflixtv.app.data.search.UnifiedVodGroup>,
        configSignature: String,
    ) {
        if (groups.isEmpty()) return
        val toRegister = LinkedHashMap<Pair<Kind, Long>, com.matflixtv.app.data.search.UnifiedVodGroup>(groups.size)
        for ((key, incoming) in groups) {
            val existing = c.unifiedVodSources.get(incoming.primary)
            val merged = if (existing != null && existing.stremioSources.isNotEmpty() && incoming.stremioSources.isEmpty()) {
                val combinedIptv = (incoming.iptvSources + existing.iptvSources)
                    .distinctBy { it.item.providerId to it.item.remoteId }
                incoming.copy(
                    iptvSources = combinedIptv,
                    stremioSources = existing.stremioSources,
                )
            } else {
                incoming
            }
            toRegister[key] = merged
        }
        c.unifiedVodSources.registerAll(toRegister, configSignature = configSignature)
    }

    /**
     * On-demand cross-category local quality variant resolution for a single opened local movie or series.
     *
     * Runs independently of [mergeSearch] so Full HD / 4K / 4K DV / HD quality selection works across
     * all IPTV catalogues, Recently Added, Continue Watching, Favourites, Search, and matched Stremio
     * entries — even when variants live in separate playlist categories (e.g. "4K Movies" vs "Movies").
     * Strictly preserves any existing linked Stremio sources when [mergeSearch] is enabled and keeps
     * both [item.detailKey] and optional [stremioOriginKey] mapped to the expanded unified group.
     */
    suspend fun resolveLocalQualityVariants(
        item: VodItem,
        stremioOriginKey: Pair<Kind, Long>? = null,
    ): com.matflixtv.app.data.search.UnifiedVodGroup? {
        val originKey = stremioOriginKey?.takeIf { it != item.detailKey }
        val providers = providersById.value
        if (com.matflixtv.app.data.search.isStremioVodItem(item, providers)) return null

        val sigBase = com.matflixtv.app.data.search.unifiedSearchConfigSignature(mergeSearch.value, providers.values)

        fun attachOriginIfNeeded(group: com.matflixtv.app.data.search.UnifiedVodGroup?): com.matflixtv.app.data.search.UnifiedVodGroup? {
            if (group == null || originKey == null || !mergeSearch.value) return group
            val existingOrigin = resolvedBrowseGroups.value[originKey]
            val merged = com.matflixtv.app.data.search.mergeLocalVariantsIntoUnifiedGroup(
                localGroup = group,
                existingGroup = existingOrigin,
                includeStremio = true,
            )
            val sets = activeProviderIdSets(item.kind)
            val validated = if (sets != null) merged.filterActive(sets.first, sets.second) else merged
            if (validated == null) return group
            val currentSig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(mergeSearch.value, providersById.value.values)
            val entries = linkedMapOf(item.detailKey to validated)
            if (validated.stremioSources.isNotEmpty()) {
                entries[originKey] = validated
            }
            c.unifiedVodSources.registerAll(entries, configSignature = currentSig)
            if (validated.stremioSources.isNotEmpty()) {
                resolvedBrowseGroups.update {
                    com.matflixtv.app.data.search.putBoundedBrowseGroup(it, originKey, validated, maxEntries = 64)
                }
            }
            return validated
        }

        // Reuse any active in-flight lookup for the same local title instead of cancelling/restarting it.
        var activeToReuse: kotlinx.coroutines.CompletableDeferred<com.matflixtv.app.data.search.UnifiedVodGroup?>? = null
        var prevJob: kotlinx.coroutines.Job? = null
        var myGen = 0L
        synchronized(localVariantLock) {
            val active = localVariantDeferred
            if (localVariantKey == item.detailKey && active != null && active.isActive) {
                activeToReuse = active
            } else {
                myGen = localVariantGen.incrementAndGet()
                prevJob = localVariantJob
                localVariantJob = null
                localVariantKey = null
                localVariantDeferred = null
                localVariantKind = item.kind
            }
        }
        activeToReuse?.let { return attachOriginIfNeeded(it.await()) }
        prevJob?.cancel()

        val startVodRev = c.search.vodRevision(item.kind)
        val startParentalSig = parentalPolicySignature.value
        val parentalActive = parentalOn.value
        val cacheSig = "$sigBase|rev=$startVodRev|p=$startParentalSig"

        fun isRequestStillValid(): Boolean =
            myGen == localVariantGen.get() &&
                sigBase == com.matflixtv.app.data.search.unifiedSearchConfigSignature(mergeSearch.value, providersById.value.values) &&
                startVodRev == c.search.vodRevision(item.kind) &&
                startParentalSig == parentalPolicySignature.value

        fun mergeWithExistingStremio(localGroup: com.matflixtv.app.data.search.UnifiedVodGroup): com.matflixtv.app.data.search.UnifiedVodGroup {
            val existingCandidates = listOfNotNull(
                c.unifiedVodSources.get(item),
                originKey?.let { resolvedBrowseGroups.value[it] },
            )
            val existing = existingCandidates.firstOrNull { it.stremioSources.isNotEmpty() }
                ?: existingCandidates.firstOrNull()
            return com.matflixtv.app.data.search.mergeLocalVariantsIntoUnifiedGroup(
                localGroup = localGroup,
                existingGroup = existing,
                includeStremio = mergeSearch.value,
            )
        }

        fun publishGroup(localGroup: com.matflixtv.app.data.search.UnifiedVodGroup): com.matflixtv.app.data.search.UnifiedVodGroup? {
            if (!isRequestStillValid()) return null
            val sets = activeProviderIdSets(item.kind)
            val combined = mergeWithExistingStremio(localGroup)
            val validated = if (sets != null) {
                combined.filterActive(sets.first, if (mergeSearch.value) sets.second else emptySet())
            } else {
                combined
            } ?: return null
            if (validated.iptvSources.size <= 1 && validated.stremioSources.isEmpty()) return null
            val entries = linkedMapOf(item.detailKey to validated)
            if (originKey != null && mergeSearch.value && validated.stremioSources.isNotEmpty()) {
                entries[originKey] = validated
            }
            val registered = c.unifiedVodSources.registerAll(
                entries,
                configSignature = sigBase,
            )
            if (!registered || !isRequestStillValid()) return null
            if (originKey != null && mergeSearch.value && validated.stremioSources.isNotEmpty()) {
                resolvedBrowseGroups.update {
                    com.matflixtv.app.data.search.putBoundedBrowseGroup(it, originKey, validated, maxEntries = 64)
                }
            }
            if (item.kind == Kind.SERIES && (validated.iptvSources.size > 1 || (mergeSearch.value && validated.stremioSources.isNotEmpty()))) {
                val sig = episodeMergeSignature(validated)
                if (mergedEpisodeSourceSignatures[item.detailKey] != sig) {
                    // Mark merge signature stale without wiping existing usable episodeSources mid-flight;
                    // the next series merge will atomically replace episodeSources once ready.
                    mergedEpisodeSourceSignatures.remove(item.detailKey)
                }
            }
            return validated
        }

        val (hit, cachedGroup) = localVariantCache.get(item.detailKey, cacheSig)
        if (hit) {
            if (!isRequestStillValid()) return null
            return if (cachedGroup != null) publishGroup(cachedGroup) else unifiedGroupFor(item)
        }

        val deferred = kotlinx.coroutines.CompletableDeferred<com.matflixtv.app.data.search.UnifiedVodGroup?>()
        val job = viewModelScope.launch(Dispatchers.Default) {
            try {
                val activeId = provider.value?.id
                val localProviderIds = providers.values
                    .filter { it.type != ProviderType.STREMIO && (it.enabled || it.id == activeId) && it.loads(item.kind) }
                    .sortedWith(
                        compareBy<ProviderEntity>(
                            { !com.matflixtv.app.data.search.isMatflixIptvProvider(it) },
                            { it.id != activeId },
                            { it.type.mediaServer },
                            { it.id },
                        ),
                    )
                    .map { it.id }

                if (localProviderIds.isEmpty()) {
                    if (isRequestStillValid()) localVariantCache.put(item.detailKey, cacheSig, null)
                    deferred.complete(unifiedGroupFor(item))
                    return@launch
                }

                val candidateMap = LinkedHashMap<Pair<Long, Long>, VodItem>()
                val queries = com.matflixtv.app.data.search.buildLocalCandidateQueries(item)
                for (q in queries) {
                    ensureActive()
                    if (!isRequestStillValid()) {
                        deferred.complete(null)
                        return@launch
                    }
                    val page = c.search.inCategoryPage(
                        providerIds = localProviderIds,
                        kind = item.kind,
                        categoryId = null,
                        query = q,
                        limit = 40,
                    )
                    for (v in page.items) {
                        candidateMap.putIfAbsent(v.providerId to v.id, v)
                        if (candidateMap.size >= 64) break
                    }
                    if (candidateMap.size >= 64) break
                }

                if (candidateMap.isEmpty()) {
                    if (isRequestStillValid()) localVariantCache.put(item.detailKey, cacheSig, null)
                    deferred.complete(unifiedGroupFor(item))
                    return@launch
                }

                val categoryIds = candidateMap.values.mapNotNull { it.categoryId }.distinct()
                val blockedCatIds = HashSet<Long>()
                for (catId in categoryIds) {
                    ensureActive()
                    val cat = c.db.categoryDao().get(catId)
                    if (cat != null && (cat.hidden || cat.locked || (parentalActive && cat.parentalLock))) {
                        blockedCatIds += catId
                    }
                }
                val visibleCandidates = candidateMap.values.filter { v ->
                    v.categoryId == null || v.categoryId !in blockedCatIds
                }

                val matchedLocal = com.matflixtv.app.data.search.matchLocalQualityVariants(
                    anchor = item,
                    candidates = visibleCandidates,
                    providers = providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                )

                ensureActive()
                if (!isRequestStillValid()) {
                    deferred.complete(null)
                    return@launch
                }

                if (matchedLocal != null) {
                    localVariantCache.put(item.detailKey, cacheSig, matchedLocal)
                    deferred.complete(publishGroup(matchedLocal))
                } else {
                    localVariantCache.put(item.detailKey, cacheSig, null)
                    deferred.complete(unifiedGroupFor(item))
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                deferred.complete(unifiedGroupFor(item))
                throw ce
            } catch (t: Throwable) {
                Log.w("MatflixVod", "Local variant resolution failed for ${item.name}", t)
                deferred.complete(unifiedGroupFor(item))
            } finally {
                synchronized(localVariantLock) {
                    if (localVariantDeferred === deferred) {
                        localVariantJob = null
                        localVariantKey = null
                        localVariantDeferred = null
                        localVariantKind = null
                    }
                }
            }
        }
        synchronized(localVariantLock) {
            if (localVariantGen.get() == myGen) {
                localVariantJob = job
                localVariantKey = item.detailKey
                localVariantDeferred = deferred
                localVariantKind = item.kind
            } else {
                job.cancel()
                deferred.complete(null)
            }
        }
        return deferred.await()
    }

    /**
     * Awaits any relevant in-flight Stremio browse matching and cross-category local quality variant
     * lookup for a movie before deciding whether to open the quality selector or start playback.
     * Reuses existing in-flight jobs and caches; bounded by [timeoutMs] with graceful fallback.
     */
    suspend fun awaitMovieQualityDiscovery(
        navItem: VodItem,
        currentItem: VodItem,
        timeoutMs: Long = MOVIE_QUALITY_DISCOVERY_TIMEOUT_MS,
    ): VodItem {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            if (mergeSearch.value && isStremioCatalogItem(navItem)) {
                resolveStremioBrowseItem(navItem)
            }
            val effective = resolvedBrowseItem(navItem).takeIf { it != navItem } ?: currentItem
            if (!isStremioCatalogItem(effective)) {
                resolveLocalQualityVariants(
                    item = effective,
                    stremioOriginKey = navItem.detailKey.takeIf { it != effective.detailKey },
                )
            }
        }
        return resolvedBrowseItem(navItem).takeIf { it != navItem } ?: currentItem
    }

    /**
     * Awaits any relevant in-flight Stremio browse matching, cross-category local variant lookup,
     * and secondary series variant episode merge for [navItem] before deciding whether to show the
     * episode quality selector or start playback. Reuses existing in-flight jobs and caches; bounded
     * by [timeoutMs] with graceful fallback so unavailable alternative sources never block playback.
     */
    suspend fun awaitEpisodeQualityDiscovery(
        navItem: VodItem,
        currentItem: VodItem,
        timeoutMs: Long = EPISODE_QUALITY_DISCOVERY_TIMEOUT_MS,
        forceRetryDetail: Boolean = false,
    ): VodItem {
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            if (mergeSearch.value && isStremioCatalogItem(navItem)) {
                resolveStremioBrowseItem(navItem)
            }
            val effective = resolvedBrowseItem(navItem).takeIf { it != navItem } ?: currentItem
            if (effective.kind == Kind.SERIES) {
                val missingPrimary = details.value[effective.detailKey]?.episodes.isNullOrEmpty()
                if (forceRetryDetail || missingPrimary) {
                    loadDetail(effective, forceRetry = forceRetryDetail || missingPrimary)
                }
            }
            if (!isStremioCatalogItem(effective)) {
                resolveLocalQualityVariants(
                    item = effective,
                    stremioOriginKey = navItem.detailKey.takeIf { it != effective.detailKey },
                )
            }
            if (effective.kind == Kind.SERIES) {
                val group = unifiedGroupFor(effective)
                val missingPrimary = details.value[effective.detailKey]?.episodes.isNullOrEmpty()
                if (forceRetryDetail || missingPrimary || needsSeriesEpisodeMerge(effective, group)) {
                    loadDetail(effective, forceRetry = forceRetryDetail || missingPrimary)
                }
                primaryDetailJobs[effective.detailKey]?.join()
                val latestGroup = unifiedGroupFor(effective)
                if (needsSeriesEpisodeMerge(effective, latestGroup)) {
                    ensureSeriesEpisodeMerge(effective)
                }
                seriesMergeJobs[effective.detailKey]?.join()
            }
        }
        return resolvedBrowseItem(navItem).takeIf { it != navItem } ?: currentItem
    }

    /** Entry in the unified Choose Source selector on [VodDetailScreen]. */
    data class UnifiedPlayOption(
        val label: String,
        val url: String,
        val sourceProviderId: Long,
        /** True when selecting this option opens the Stremio add-on stream chooser for [url]. */
        val isStremioBrowser: Boolean = false,
        /** True when selecting this option opens the centralised "Select playback quality" popup for [sourceProviderId]. */
        val opensQualityPicker: Boolean = false,
        /** Actual underlying source item selected, used for parental control and provider checks. */
        val sourceItem: VodItem? = null,
        /** Source-specific episode remote identifier (used for media-server subtitles/intros). */
        val sourceEpisodeRemoteId: String? = null,
    )

    private fun activeProviderIdSets(kind: Kind): Pair<Set<Long>, Set<Long>>? {
        val providers = providersById.value
        if (providers.isEmpty()) return null
        val activeId = provider.value?.id
        val validDirectIds = providers.values
            .filter { it.type != ProviderType.STREMIO && (it.enabled || it.id == activeId) }
            .mapTo(HashSet()) { it.id }
        val validStremioIds = com.matflixtv.app.data.search.activeStremioProviders(providers.values.toList(), activeId)
            .filter { it.loads(kind) }
            .mapTo(HashSet()) { it.id }
        return validDirectIds to validStremioIds
    }

    fun unifiedGroupFor(item: VodItem): com.matflixtv.app.data.search.UnifiedVodGroup? {
        val raw = c.unifiedVodSources.get(item) ?: return null
        val sets = activeProviderIdSets(item.kind)
        val allowStremio = mergeSearch.value
        return if (sets != null) {
            raw.filterActive(sets.first, if (allowStremio) sets.second else emptySet())
        } else if (!allowStremio) {
            if (raw.iptvSources.isEmpty()) null else raw.copy(stremioSources = emptyList())
        } else {
            raw
        }
    }

    private fun activeEpisodeSourcesFor(item: VodItem, ep: Episode): com.matflixtv.app.data.search.UnifiedEpisodeSources? {
        val epSrc = episodeSources.value[item.detailKey]?.get(ep.season to ep.number) ?: return null
        val sets = activeProviderIdSets(item.kind)
        val direct = if (sets != null) epSrc.iptvChoices.filter { it.sourceItem.providerId in sets.first } else epSrc.iptvChoices
        val stremio = if (mergeSearch.value) {
            epSrc.stremioChoice?.takeIf { sets == null || it.sourceItem.providerId in sets.second }
        } else {
            null
        }
        if (direct.isEmpty() && stremio == null) return null
        return com.matflixtv.app.data.search.UnifiedEpisodeSources(direct, stremio)
    }

    /**
     * Returns deduplicated local playlist playback quality options for [item] (optionally scoped to
     * [providerIdFilter]) paired with the auto-highlighted index for the user's preferred quality.
     */
    fun movieQualityOptions(
        item: VodItem,
        providerIdFilter: Long? = null,
    ): Pair<List<com.matflixtv.app.data.search.PlaybackQualityOption>, Int> {
        val group = unifiedGroupFor(item) ?: return emptyList<com.matflixtv.app.data.search.PlaybackQualityOption>() to -1
        val options = com.matflixtv.app.data.search.buildMovieQualityOptions(
            sources = group.iptvSources,
            providerIdFilter = providerIdFilter,
            heightResolver = { details.value[it.detailKey]?.height },
        )
        if (options.isEmpty()) return emptyList<com.matflixtv.app.data.search.PlaybackQualityOption>() to -1
        val preferredIdx = com.matflixtv.app.data.search.selectPreferredQualityIndex(
            options = options,
            preferred = preferredPlaybackQuality.value,
        )
        return options to preferredIdx
    }

    /**
     * Returns deduplicated local playlist playback quality options for series episode [ep]
     * (optionally scoped to [providerIdFilter]) paired with the preferred quality index.
     */
    fun episodeQualityOptions(
        item: VodItem,
        ep: Episode,
        providerIdFilter: Long? = null,
    ): Pair<List<com.matflixtv.app.data.search.PlaybackQualityOption>, Int> {
        val epSrc = activeEpisodeSourcesFor(item, ep) ?: return emptyList<com.matflixtv.app.data.search.PlaybackQualityOption>() to -1
        val options = com.matflixtv.app.data.search.buildEpisodeQualityOptions(
            episodeChoices = epSrc.iptvChoices,
            providerIdFilter = providerIdFilter,
        )
        if (options.isEmpty()) return emptyList<com.matflixtv.app.data.search.PlaybackQualityOption>() to -1
        val preferredIdx = com.matflixtv.app.data.search.selectPreferredQualityIndex(
            options = options,
            preferred = preferredPlaybackQuality.value,
        )
        return options to preferredIdx
    }

    fun hasUnifiedSourcesForMovie(item: VodItem): Boolean = unifiedMovieOptions(item).size >= 2

    fun hasUnifiedSourcesForEpisode(item: VodItem, ep: Episode): Boolean = unifiedEpisodeOptions(item, ep).size >= 2

    /**
     * Returns true while a multi-provider series (e.g. Matflix TV + Stremio, or 2+ local providers)
     * still has a pending episode source merge so the Choose Source button stays available and
     * awaits discovery when pressed instead of flickering or becoming unresponsive.
     */
    fun hasPotentialUnifiedSourcesForSeries(item: VodItem): Boolean {
        if (item.kind != Kind.SERIES) return false
        val group = unifiedGroupFor(item) ?: return false
        val hasMultipleProviders = group.iptvSources.map { it.item.providerId }.distinct().size >= 2
        val hasIptvAndStremio = mergeSearch.value && group.hasIptv && group.stremioSources.isNotEmpty()
        if (!hasMultipleProviders && !hasIptvAndStremio) return false
        return needsSeriesEpisodeMerge(item, group) || seriesMergeJobs[item.detailKey]?.isActive == true
    }

    fun unifiedMovieOptions(item: VodItem): List<UnifiedPlayOption> {
        val group = unifiedGroupFor(item) ?: return emptyList()
        if (!group.hasIptv) return emptyList()
        val iptv = group.iptvSources.filter { !it.item.streamUrl.isNullOrBlank() }
        val stremio = group.stremioSources.firstOrNull { !it.item.streamUrl.isNullOrBlank() }
        if (iptv.isEmpty()) return emptyList()

        val matflixLabel = app.getString(R.string.vod_source_matflixtv)
        val byProvider = LinkedHashMap<Long, MutableList<com.matflixtv.app.data.search.UnifiedSourceOption>>()
        for (src in iptv) {
            byProvider.getOrPut(src.item.providerId) { ArrayList(2) }.add(src)
        }
        val options = mutableListOf<UnifiedPlayOption>()
        for ((provId, provSources) in byProvider) {
            val first = provSources.first()
            val qualityOpts = com.matflixtv.app.data.search.buildMovieQualityOptions(
                sources = provSources,
                providerIdFilter = provId,
                heightResolver = { details.value[it.detailKey]?.height },
            )
            if (qualityOpts.isEmpty()) continue
            val displayBase = com.matflixtv.app.data.search.sourceDisplayName(first.origin, first.providerName, matflixLabel)
            if (qualityOpts.size >= 2) {
                val label = if (first.origin == com.matflixtv.app.data.search.PlaybackOrigin.MATFLIX_TV) {
                    app.getString(R.string.vod_source_matflixtv_browse)
                } else {
                    "$displayBase ›"
                }
                val prefIdx = com.matflixtv.app.data.search.selectPreferredQualityIndex(qualityOpts, preferredPlaybackQuality.value).coerceAtLeast(0)
                val primaryOpt = qualityOpts[prefIdx]
                options += UnifiedPlayOption(
                    label = label,
                    url = primaryOpt.url,
                    sourceProviderId = provId,
                    isStremioBrowser = false,
                    opensQualityPicker = true,
                    sourceItem = primaryOpt.sourceItem,
                )
            } else {
                val only = qualityOpts.first()
                options += UnifiedPlayOption(
                    label = displayBase,
                    url = only.url,
                    sourceProviderId = provId,
                    isStremioBrowser = false,
                    opensQualityPicker = false,
                    sourceItem = only.sourceItem,
                )
            }
        }
        if (stremio != null) {
            options += UnifiedPlayOption(
                label = app.getString(R.string.vod_source_stremio_browse),
                url = stremio.item.streamUrl!!,
                sourceProviderId = stremio.item.providerId,
                isStremioBrowser = true,
                opensQualityPicker = false,
                sourceItem = stremio.item,
            )
        }
        return if (options.size >= 2) options else emptyList()
    }

    fun unifiedEpisodeOptions(item: VodItem, ep: Episode): List<UnifiedPlayOption> {
        val epSrc = activeEpisodeSourcesFor(item, ep) ?: return emptyList()
        val iptv = epSrc.iptvChoices
        val stremio = epSrc.stremioChoice
        if (iptv.isEmpty()) return emptyList()

        val matflixLabel = app.getString(R.string.vod_source_matflixtv)
        val byProvider = LinkedHashMap<Long, MutableList<com.matflixtv.app.data.search.UnifiedEpisodeChoice>>()
        for (choice in iptv) {
            byProvider.getOrPut(choice.sourceItem.providerId) { ArrayList(2) }.add(choice)
        }
        val options = mutableListOf<UnifiedPlayOption>()
        for ((provId, provChoices) in byProvider) {
            val first = provChoices.first()
            val qualityOpts = com.matflixtv.app.data.search.buildEpisodeQualityOptions(provChoices, providerIdFilter = provId)
            if (qualityOpts.isEmpty()) continue
            val displayBase = com.matflixtv.app.data.search.sourceDisplayName(first.origin, first.providerName, matflixLabel)
            if (qualityOpts.size >= 2) {
                val label = if (first.origin == com.matflixtv.app.data.search.PlaybackOrigin.MATFLIX_TV) {
                    app.getString(R.string.vod_source_matflixtv_browse)
                } else {
                    "$displayBase ›"
                }
                val prefIdx = com.matflixtv.app.data.search.selectPreferredQualityIndex(qualityOpts, preferredPlaybackQuality.value).coerceAtLeast(0)
                val primaryOpt = qualityOpts[prefIdx]
                options += UnifiedPlayOption(
                    label = label,
                    url = primaryOpt.url,
                    sourceProviderId = provId,
                    isStremioBrowser = false,
                    opensQualityPicker = true,
                    sourceItem = primaryOpt.sourceItem,
                    sourceEpisodeRemoteId = primaryOpt.sourceEpisodeRemoteId,
                )
            } else {
                val only = qualityOpts.first()
                options += UnifiedPlayOption(
                    label = displayBase,
                    url = only.url,
                    sourceProviderId = provId,
                    isStremioBrowser = false,
                    opensQualityPicker = false,
                    sourceItem = only.sourceItem,
                    sourceEpisodeRemoteId = only.sourceEpisodeRemoteId,
                )
            }
        }
        if (stremio != null) {
            options += UnifiedPlayOption(
                label = app.getString(R.string.vod_source_stremio_browse),
                url = stremio.episode.streamUrl,
                sourceProviderId = stremio.sourceItem.providerId,
                isStremioBrowser = true,
                opensQualityPicker = false,
                sourceItem = stremio.sourceItem,
                sourceEpisodeRemoteId = stremio.episode.remoteId,
            )
        }
        return if (options.size >= 2) options else emptyList()
    }

    fun resolvedId(item: VodItem): Long = resolvedIds.value[item.detailKey] ?: item.id

    fun loadTmdb(item: VodItem) {
        if (tmdb.value.containsKey(item.detailKey)) return
        viewModelScope.launch {
            val s = c.settings.settings.first()
            if (!s.tmdbOn) return@launch
            c.tmdb.score(s.tmdbKey, item.kind == Kind.SERIES, item.name, item.year)?.let { score ->
                val resolved = resolvedIds.value[item.detailKey]
                tmdb.value = buildMap {
                    putAll(tmdb.value)
                    put(item.detailKey, score)
                    if (resolved != null) put(item.kind to resolved, score)
                }
            }
        }
    }

    /** Cast, directors & producers keyed by item detailKey (bounded LRU). */
    val credits = MutableStateFlow<Map<Pair<Kind, Long>, com.matflixtv.app.data.addons.TmdbCredits>>(emptyMap())
    /** TMDB "More Like This" recommendations matched to playable library items, keyed by detailKey (bounded LRU). */
    val recommendations = MutableStateFlow<Map<Pair<Kind, Long>, List<VodItem>>>(emptyMap())
    /** Active Person Filmography screen state. */
    val personState = MutableStateFlow<PersonFilmographyState?>(null)

    private val extrasLock = Any()
    private val tmdbIdCache = object : LinkedHashMap<Pair<Kind, Long>, Long?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Kind, Long>, Long?>?): Boolean = size > EXTRAS_CACHE_LIMIT
    }
    private val externalImdbCache = object : LinkedHashMap<Long, String?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String?>?): Boolean = size > EXTRAS_CACHE_LIMIT
    }
    private val creditsCache = object : LinkedHashMap<Pair<Kind, Long>, com.matflixtv.app.data.addons.TmdbCredits>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Kind, Long>, com.matflixtv.app.data.addons.TmdbCredits>?): Boolean = size > EXTRAS_CACHE_LIMIT
    }
    private val recommendationsCache = object : LinkedHashMap<Pair<Kind, Long>, List<VodItem>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Kind, Long>, List<VodItem>>?): Boolean = size > EXTRAS_CACHE_LIMIT
    }
    private var extrasJob: kotlinx.coroutines.Job? = null
    private var personJob: kotlinx.coroutines.Job? = null

    private suspend fun resolveTmdbId(tmdbKey: String, item: VodItem): Long? {
        if (tmdbKey.isBlank()) return null
        val key = item.detailKey
        synchronized(extrasLock) {
            if (tmdbIdCache.containsKey(key)) return tmdbIdCache[key]
        }
        val isSeries = item.kind == Kind.SERIES
        var found: Long? = null
        // 1) Local TMDB score cache may already have the TMDB ID.
        com.matflixtv.app.data.addons.tmdbKey(isSeries, item.name, item.year)?.let { dbKey ->
            found = runCatching { c.db.tmdbDao().get(dbKey)?.tmdbId }.getOrNull()
        }
        // 2) IMDb ID from remoteId or unified sources.
        if (found == null) {
            val imdb = extractImdbFromItem(item, selectedSourceItem = null, episode = "")
            if (imdb != null) {
                found = runCatching { c.tmdbClient.findTmdbIdByImdb(tmdbKey, isSeries, imdb) }.getOrNull()
            }
        }
        // 3) Conservative TMDB title+year lookup.
        if (found == null) {
            val clean = com.matflixtv.app.data.source.subtitleQuery(item.name)
            if (clean.isNotBlank()) {
                found = runCatching { c.tmdbClient.searchTmdbId(tmdbKey, isSeries, clean, item.year) }.getOrNull()
            }
        }
        synchronized(extrasLock) { tmdbIdCache[key] = found }
        return found
    }

    private fun extractImdbFromItem(item: VodItem, selectedSourceItem: VodItem?, episode: String): String? {
        com.matflixtv.app.data.addons.IntroDbClient.normalizeImdbId(selectedSourceItem?.remoteId)?.let { return it }
        com.matflixtv.app.data.addons.IntroDbClient.normalizeImdbId(item.remoteId)?.let { return it }
        com.matflixtv.app.data.addons.IntroDbClient.normalizeImdbId(episode)?.let { return it }
        unifiedGroupFor(item)?.allSources?.forEach { src ->
            com.matflixtv.app.data.addons.IntroDbClient.normalizeImdbId(src.item.remoteId)?.let { return it }
        }
        return null
    }

    private suspend fun resolveEpisodeImdbId(
        item: VodItem,
        selectedSourceItem: VodItem?,
        episode: String,
        tmdbKey: String,
    ): String? {
        extractImdbFromItem(item, selectedSourceItem, episode)?.let { return it }
        if (tmdbKey.isBlank()) return null
        val tmdbId = resolveTmdbId(tmdbKey, item) ?: return null
        synchronized(extrasLock) {
            if (externalImdbCache.containsKey(tmdbId)) return externalImdbCache[tmdbId]
        }
        val fetched = runCatching { c.tmdbClient.externalImdbId(tmdbKey, series = true, tmdbId = tmdbId) }.getOrNull()
        synchronized(extrasLock) { externalImdbCache[tmdbId] = fetched }
        return fetched
    }

    /**
     * Loads TMDB Cast & Crew and More Like This recommendations asynchronously for [item].
     * Cancels any superseded detail-page lookup and fails gracefully when TMDB is off or unavailable.
     */
    fun loadExtras(item: VodItem) {
        val key = item.detailKey
        if (credits.value.containsKey(key) && recommendations.value.containsKey(key)) return
        extrasJob?.cancel()
        extrasJob = viewModelScope.launch {
            val s = c.settings.settings.first()
            if (s.tmdbKey.isBlank()) return@launch
            val tmdbId = resolveTmdbId(s.tmdbKey, item) ?: return@launch
            val isSeries = item.kind == Kind.SERIES
            kotlinx.coroutines.coroutineScope {
                val creditsDeferred = launch {
                    if (credits.value.containsKey(key)) return@launch
                    val fetched = runCatching { c.tmdbClient.credits(s.tmdbKey, isSeries, tmdbId) }.getOrNull() ?: return@launch
                    synchronized(extrasLock) {
                        creditsCache[key] = fetched
                        credits.value = LinkedHashMap(creditsCache)
                    }
                }
                val recsDeferred = launch {
                    if (recommendations.value.containsKey(key)) return@launch
                    val raw = runCatching { c.tmdbClient.recommendations(s.tmdbKey, isSeries, tmdbId) }.getOrDefault(emptyList())
                    val matched = if (raw.isEmpty()) emptyList() else matchLibraryTitles(
                        candidates = raw.map { Triple(it.series, it.title, it.year) },
                        excludeKey = key,
                        limit = 20,
                    )
                    synchronized(extrasLock) {
                        recommendationsCache[key] = matched
                        recommendations.value = LinkedHashMap(recommendationsCache)
                    }
                }
                creditsDeferred.join()
                recsDeferred.join()
            }
        }
    }

    /** Loads a person's combined acting and directing/producing filmography matched against enabled playable catalogues. */
    fun loadPerson(person: com.matflixtv.app.data.addons.TmdbPerson) {
        personJob?.cancel()
        personState.value = PersonFilmographyState(person = person, loading = true)
        personJob = viewModelScope.launch {
            val s = c.settings.settings.first()
            if (s.tmdbKey.isBlank()) {
                personState.value = PersonFilmographyState(person = person, loading = false)
                return@launch
            }
            val pc = runCatching { c.tmdbClient.personCredits(s.tmdbKey, person.id) }
                .getOrElse { com.matflixtv.app.data.addons.TmdbPersonCredits(emptyList(), emptyList()) }
            val starring = matchLibraryTitles(
                candidates = pc.starring.map { Triple(it.series, it.title, it.year) },
                limit = 24,
            )
            val crew = matchLibraryTitles(
                candidates = pc.directedProduced.map { Triple(it.series, it.title, it.year) },
                limit = 24,
            )
            personState.value = PersonFilmographyState(
                person = person,
                loading = false,
                starring = starring,
                directedProduced = crew,
            )
        }
    }

    /**
     * Matches ordered TMDB `(isSeries, title, year)` candidates against enabled, visible, unlocked playlists.
     * Prioritises IPTV / active providers over Stremio, preserves original playlist titles & artwork,
     * deduplicates overlapping sources, and scans paginated slim rows to stay fast and memory-safe.
     */
    private suspend fun matchLibraryTitles(
        candidates: List<Triple<Boolean, String, Int?>>,
        excludeKey: Pair<Kind, Long>? = null,
        limit: Int = 24,
    ): List<VodItem> = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext emptyList()
        val providers = providersById.value
        val activeId = provider.value?.id

        suspend fun orderedProviderIds(k: Kind): Pair<List<Long>, Map<Long, Int>> {
            val inUseIds = inUse(k).toSet()
            val ids = providers.values
                .filter { (it.id == activeId || it.id in inUseIds) && it.loads(k) }
                .sortedWith(
                    compareBy<ProviderEntity>(
                        { it.type == ProviderType.STREMIO }, // IPTV & media servers first, Stremio second
                        { it.id != activeId }, // active playlist highest priority
                        { it.id },
                    ),
                )
                .map { it.id }
            return ids to ids.withIndex().associate { (idx, id) -> id to idx }
        }

        suspend fun matchForKind(k: Kind, targets: List<Triple<Int, String, Int?>>): Map<Int, VodItem> {
            if (targets.isEmpty()) return emptyMap()
            val (pIds, priority) = orderedProviderIds(k)
            if (pIds.isEmpty()) return emptyMap()
            val isSeries = k == Kind.SERIES

            // Index targets by normalized title -> list of (orderIndex, year)
            val targetsByTitle = HashMap<String, MutableList<Pair<Int, Int?>>>(targets.size * 2)
            for ((ord, title, year) in targets) {
                val norm = com.matflixtv.app.data.addons.TitleMatcher.normalizeTitle(
                    com.matflixtv.app.data.source.subtitleQuery(title).ifBlank { title },
                )
                if (norm.isNotEmpty()) {
                    targetsByTitle.getOrPut(norm) { ArrayList(2) }.add(ord to year)
                }
            }
            if (targetsByTitle.isEmpty()) return emptyMap()

            // Track best (priority, exactYearMatch, rowId) per target orderIndex
            val bestByOrder = HashMap<Int, Triple<Int, Boolean, Long>>()
            val pageSize = 2_000
            var offset = 0
            while (true) {
                coroutineContext.ensureActive()
                val page = if (isSeries) c.db.seriesDao().titlesPage(pIds, pageSize, offset)
                else c.db.movieDao().titlesPage(pIds, pageSize, offset)
                if (page.isEmpty()) break
                for (row in page) {
                    if (excludeKey != null && excludeKey.first == k && excludeKey.second == row.id) continue
                    val clean = com.matflixtv.app.data.source.subtitleQuery(row.name).ifBlank { row.name }
                    val norm = com.matflixtv.app.data.addons.TitleMatcher.normalizeTitle(clean)
                    val matchingTargets = targetsByTitle[norm] ?: continue
                    val rowYear = row.year
                    val rowPrio = priority[row.providerId] ?: Int.MAX_VALUE
                    for ((ord, targetYear) in matchingTargets) {
                        val yearOk = targetYear == null || rowYear == null || kotlin.math.abs(rowYear - targetYear) <= 1
                        if (!yearOk) continue
                        val exactYear = targetYear != null && rowYear == targetYear
                        val prev = bestByOrder[ord]
                        val better = prev == null ||
                            rowPrio < prev.first ||
                            (rowPrio == prev.first && exactYear && !prev.second)
                        if (better) {
                            bestByOrder[ord] = Triple(rowPrio, exactYear, row.id)
                        }
                    }
                }
                if (page.size < pageSize) break
                offset += pageSize
            }
            if (bestByOrder.isEmpty()) return emptyMap()

            val matchedIds = bestByOrder.values.map { it.third }.distinct()
            val hydrated = items(k, matchedIds).associateBy { it.id }
            val result = HashMap<Int, VodItem>(bestByOrder.size)
            for ((ord, pick) in bestByOrder) {
                hydrated[pick.third]?.let { result[ord] = it }
            }
            return result
        }

        val movieTargets = ArrayList<Triple<Int, String, Int?>>()
        val seriesTargets = ArrayList<Triple<Int, String, Int?>>()
        candidates.forEachIndexed { idx, (isSeries, title, year) ->
            if (isSeries) seriesTargets += Triple(idx, title, year)
            else movieTargets += Triple(idx, title, year)
        }
        val movieMatches = matchForKind(Kind.MOVIE, movieTargets)
        val seriesMatches = matchForKind(Kind.SERIES, seriesTargets)

        val seenKeys = HashSet<String>()
        val ordered = ArrayList<VodItem>(minOf(limit, movieMatches.size + seriesMatches.size))
        for (idx in candidates.indices) {
            val item = movieMatches[idx] ?: seriesMatches[idx] ?: continue
            val dedupKey = "${item.kind}|${com.matflixtv.app.data.addons.TitleMatcher.normalizeTitle(com.matflixtv.app.data.source.subtitleQuery(item.name).ifBlank { item.name })}|${item.year ?: ""}"
            if (seenKeys.add(dedupKey)) {
                ordered += item
                if (ordered.size >= limit) break
            }
        }
        ordered
    }

    init {
        viewModelScope.launch { clearQueryOnScopeChange(searchScope, query) }
        // Leave a grid whose category vanished or belongs to a previously active provider.
        viewModelScope.launch {
            categories.collect { list ->
                pendingGrid?.let { p -> list.find { it.category.id == p.id }?.let { gridCategory.value = it.category; pendingGrid = null } }
                // shortcut: a media server's grid (openOther) stays open even if that server is removed meanwhile; check otherPlaylists if that bites.
                gridCategory.value?.let { g -> if (g.id != serverGrid && list.none { it.category.id == g.id }) gridCategory.value = null }
            }
        }
        // Invalidate cached unified source groups, browse matches, merged episode availability, and merged series details
        // whenever merge search is disabled, Stremio is disconnected/replaced, parental controls change, or any provider changes.
        viewModelScope.launch {
            data class UnifiedInvalidationKey(
                val merge: Boolean,
                val validProviderIds: Set<Long>,
                val configSig: String,
                val parentalSig: String,
            )
            combine(mergeSearch, providersById, parentalPolicySignature) { merge, providers, parentalSig ->
                UnifiedInvalidationKey(
                    merge = merge,
                    validProviderIds = providers.keys.toSet(),
                    configSig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(merge, providers.values),
                    parentalSig = parentalSig,
                )
            }.distinctUntilChanged().drop(1).collect { key ->
                // Cancel any active in-flight browse, local variant, or series merge jobs before clearing caches.
                cancelStremioBrowseResolution()
                cancelLocalVariantResolution()
                cancelSeriesDetailJobs()
                val configChanged = c.unifiedVodSources.invalidateForConfig(key.configSig)
                if (!configChanged) c.unifiedVodSources.clear()
                stremioBrowseCache.clear()
                localVariantCache.clear()
                resolvedBrowseGroups.value = emptyMap()
                episodeSources.value = emptyMap()
                rawSeriesDetails.clear()
                rawSeriesEpisodes.clear()
                val staleDetailKeys = synchronized(mergedDetailKeys) {
                    val copy = mergedDetailKeys.toSet()
                    mergedDetailKeys.clear()
                    copy
                }
                if (staleDetailKeys.isNotEmpty()) {
                    details.value = details.value - staleDetailKeys
                    detailLoadStates.value = detailLoadStates.value - staleDetailKeys
                }
                sources.keys.retainAll(key.validProviderIds)
            }
        }
        // Targeted invalidation on movie catalogue or category changes (unaffected by live channel / EPG writes).
        viewModelScope.launch {
            c.search.vodMovieRevision.drop(1).collect {
                cancelStremioBrowseResolution(Kind.MOVIE)
                cancelLocalVariantResolution(Kind.MOVIE)
                stremioBrowseCache.invalidateKind(Kind.MOVIE)
                localVariantCache.invalidateKind(Kind.MOVIE)
                resolvedBrowseGroups.update { map ->
                    if (map.keys.any { it.first == Kind.MOVIE }) map.filterKeys { it.first != Kind.MOVIE } else map
                }
                c.unifiedVodSources.invalidateKind(Kind.MOVIE)
            }
        }
        // Targeted non-destructive invalidation on series catalogue or category changes:
        // marks lookup & merge signatures stale for clean revalidation without cancelling active
        // primary episode fetches or wiping already-loaded details/episodeSources mid-playback.
        viewModelScope.launch {
            c.search.vodSeriesRevision.drop(1).collect {
                cancelStremioBrowseResolution(Kind.SERIES)
                cancelLocalVariantResolution(Kind.SERIES)
                stremioBrowseCache.invalidateKind(Kind.SERIES)
                localVariantCache.invalidateKind(Kind.SERIES)
                resolvedBrowseGroups.update { map ->
                    if (map.keys.any { it.first == Kind.SERIES }) map.filterKeys { it.first != Kind.SERIES } else map
                }
                c.unifiedVodSources.invalidateKind(Kind.SERIES)
                mergedEpisodeSourceSignatures.keys.removeAll { it.first == Kind.SERIES }
                rawSeriesDetails.keys.removeAll { it.first == Kind.SERIES }
                rawSeriesEpisodes.keys.removeAll { it.first == Kind.SERIES }
            }
        }
        // Non-sensitive diagnostic summary whenever active provider, kind, category visibility, or display counts change.
        viewModelScope.launch {
            data class VodDiag(val providerId: Long, val kind: Kind, val totalCats: Int, val visibleCats: Int, val hiddenCats: Int, val visibleItems: Int, val totalItems: Int)
            combine(providerKey, kind) { (p, type), k -> Triple(p, type, k) }
                .flatMapLatest { (p, type, k) ->
                    val isStremio = type == ProviderType.STREMIO
                    val counts = if (k == Kind.MOVIE) {
                        if (isStremio) c.db.movieDao().observeMembershipCounts(p) else c.db.movieDao().observeCounts(p)
                    } else {
                        if (isStremio) c.db.seriesDao().observeMembershipCounts(p) else c.db.seriesDao().observeCounts(p)
                    }
                    combine(c.db.categoryDao().observeAll(p, k), counts) { allCats, countRows ->
                        val byId = countRows.associate { it.categoryId to it.n }
                        val visibleCats = allCats.filter { !it.hidden }
                        val visibleItems = visibleCats.sumOf { byId[it.id] ?: 0 }
                        val totalItems = countRows.sumOf { it.n }
                        VodDiag(p, k, allCats.size, visibleCats.size, allCats.size - visibleCats.size, visibleItems, totalItems)
                    }
                }
                .distinctUntilChanged()
                .collect { d ->
                    Log.i("VodViewModel", "VOD state provider=${d.providerId} kind=${d.kind} categoriesTotal=${d.totalCats} visibleCategories=${d.visibleCats} hiddenCategories=${d.hiddenCats} itemsAvailableForDisplay=${d.visibleItems} itemsPersisted=${d.totalItems}")
                }
        }
    }

    fun setKind(k: Kind) {
        if (kind.value == k) return
        kind.value = k
        gridCategory.value = null
        focused.value = null
        quickAccessReturnTile = null
    }

    suspend fun inCategory(categoryId: Long, limit: Int = ROW_LIMIT): List<VodItem> =
        inCategory(kind.value, categoryId, limit)

    private fun deduplicateAndRegisterLocalCatalogue(raw: List<VodItem>): List<VodItem> {
        if (raw.size <= 1) return raw
        val providers = providersById.value
        val (deduped, groups) = com.matflixtv.app.data.search.deduplicateCatalogueQualityVariants(
            items = raw,
            providers = providers,
            imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
        )
        if (groups.isNotEmpty()) {
            registerLocalGroupsPreservingStremio(groups, currentUnifiedConfigSig())
        }
        return deduped
    }

    suspend fun inCategory(k: Kind, categoryId: Long, limit: Int = ROW_LIMIT): List<VodItem> {
        if (categoryId == CONTINUE_ID) return continueWatching.value.take(limit)
        if (categoryId == TRENDING_ID) return deduplicateAndRegisterLocalCatalogue(items(k, autoFor(k).trending.take(limit)))
        if (categoryId <= GENRE_BASE) return deduplicateAndRegisterLocalCatalogue(items(k, autoFor(k).genres[(GENRE_BASE - categoryId).toInt()].orEmpty().take(limit)))
        if (categoryId == RECENT_ID) return inCategories(k, categories.value.map { it.category.id }.filter { it >= 0 }, minOf(limit, GRID_LIMIT), "ADDED")
        val providerType = resolveCategoryProviderType(categoryId)
        if (providerType == ProviderType.STREMIO) {
            return if (k == Kind.MOVIE) {
                c.db.movieDao().inCategoryByMembership(categoryId, limit).map { it.item().copy(categoryId = categoryId) }
            } else {
                c.db.seriesDao().inCategoryByMembership(categoryId, limit).map { it.item().copy(categoryId = categoryId) }
            }
        }
        val s = c.settings.settings.first()
        val order = com.matflixtv.app.data.db.resolveEffectiveVodOrder(
            providerType = providerType,
            vodSort = s.vodSort,
            randomisePlaylistCatalogues = s.randomisePlaylistCatalogues,
        )
        val raw = if (order == com.matflixtv.app.data.db.VodEffectiveOrder.RANDOM) {
            val seed = c.vodRandomSeed
            if (k == Kind.MOVIE) c.db.movieDao().inCategoryRandom(categoryId, limit, 0, seed.seedA, seed.seedB).map { it.item() }
            else c.db.seriesDao().inCategoryRandom(categoryId, limit, 0, seed.seedA, seed.seedB).map { it.item() }
        } else {
            if (k == Kind.MOVIE) c.db.movieDao().inCategory(categoryId, limit, order.name).map { it.item() }
            else c.db.seriesDao().inCategory(categoryId, limit, order.name).map { it.item() }
        }
        return deduplicateAndRegisterLocalCatalogue(raw)
    }

    private suspend fun resolveCategoryProviderType(categoryId: Long): ProviderType? {
        val knownProviderId = categories.value.firstOrNull { it.category.id == categoryId }?.category?.providerId
            ?: gridCategory.value?.takeIf { it.id == categoryId }?.providerId
            ?: otherPlaylists.value.asSequence().flatMap { it.categories.asSequence() }.firstOrNull { it.first.id == categoryId }?.first?.providerId
            ?: c.db.categoryDao().get(categoryId)?.providerId
            ?: return provider.value?.type
        return providersById.value[knownProviderId]?.type ?: c.db.providerDao().get(knownProviderId)?.type
    }

    // shortcut: All as one list covers this playlist only (the rows view adds the other playlists in use); widen if asked.
    private suspend fun inCategories(k: Kind, ids: List<Long>, limit: Int = GRID_LIMIT, sort: String? = null): List<VodItem> {
        if (ids.isEmpty()) return emptyList()
        val isStremio = provider.value?.type == ProviderType.STREMIO
        val raw = if (sort != null) {
            when {
                isStremio && k == Kind.MOVIE -> c.db.movieDao().inCategoriesByMembership(ids, limit, sort).map { it.item() }
                isStremio -> c.db.seriesDao().inCategoriesByMembership(ids, limit, sort).map { it.item() }
                k == Kind.MOVIE -> c.db.movieDao().inCategories(ids, limit, sort).map { it.item() }
                else -> c.db.seriesDao().inCategories(ids, limit, sort).map { it.item() }
            }
        } else {
            val s = c.settings.settings.first()
            val order = com.matflixtv.app.data.db.resolveEffectiveVodOrder(
                providerType = provider.value?.type,
                vodSort = s.vodSort,
                randomisePlaylistCatalogues = s.randomisePlaylistCatalogues,
            )
            if (order == com.matflixtv.app.data.db.VodEffectiveOrder.RANDOM) {
                val seed = c.vodRandomSeed
                if (k == Kind.MOVIE) c.db.movieDao().inCategoriesRandom(ids, limit, 0, seed.seedA, seed.seedB).map { it.item() }
                else c.db.seriesDao().inCategoriesRandom(ids, limit, 0, seed.seedA, seed.seedB).map { it.item() }
            } else {
                when {
                    isStremio && k == Kind.MOVIE -> c.db.movieDao().inCategoriesByMembership(ids, limit, order.name).map { it.item() }
                    isStremio -> c.db.seriesDao().inCategoriesByMembership(ids, limit, order.name).map { it.item() }
                    k == Kind.MOVIE -> c.db.movieDao().inCategories(ids, limit, order.name).map { it.item() }
                    else -> c.db.seriesDao().inCategories(ids, limit, order.name).map { it.item() }
                }
            }
        }
        return if (isStremio) raw else deduplicateAndRegisterLocalCatalogue(raw)
    }

    private suspend fun items(k: Kind, ids: List<Long>): List<VodItem> {
        if (ids.isEmpty()) return emptyList()
        val byId = if (k == Kind.MOVIE) c.db.movieDao().byIds(ids).associate { it.id to it.item() }
        else c.db.seriesDao().byIds(ids).associate { it.id to it.item() }
        return ids.mapNotNull { byId[it] }
    }

    private fun episodeMergeSignature(group: com.matflixtv.app.data.search.UnifiedVodGroup): String {
        val iptvPart = group.iptvSources.joinToString(",") { "${it.item.providerId}:${it.item.remoteId}" }
        val stremioPart = if (mergeSearch.value) {
            group.stremioSources.joinToString(",") { "${it.item.providerId}:${it.item.remoteId}" }
        } else {
            ""
        }
        return "$iptvPart|$stremioPart"
    }

    private fun needsSeriesEpisodeMerge(
        item: VodItem,
        group: com.matflixtv.app.data.search.UnifiedVodGroup?,
    ): Boolean {
        if (item.kind != Kind.SERIES || group == null) return false
        val hasMultipleSources = group.iptvSources.size > 1 || (mergeSearch.value && group.stremioSources.isNotEmpty())
        if (!hasMultipleSources) return false
        val sig = episodeMergeSignature(group)
        return mergedEpisodeSourceSignatures[item.detailKey] != sig || !episodeSources.value.containsKey(item.detailKey)
    }

    private fun cancelSeriesDetailJobs(kindFilter: Kind? = null) {
        val primaryIter = primaryDetailJobs.entries.iterator()
        while (primaryIter.hasNext()) {
            val e = primaryIter.next()
            if (kindFilter == null || e.key.first == kindFilter) {
                e.value.cancel()
                primaryIter.remove()
            }
        }
        val mergeIter = seriesMergeJobs.entries.iterator()
        while (mergeIter.hasNext()) {
            val e = mergeIter.next()
            if (kindFilter == null || e.key.first == kindFilter) {
                e.value.cancel()
                mergeIter.remove()
            }
        }
        if (kindFilter == null) {
            seriesMergeJobSignatures.clear()
            mergedEpisodeSourceSignatures.clear()
        } else {
            seriesMergeJobSignatures.keys.removeAll { it.first == kindFilter }
            mergedEpisodeSourceSignatures.keys.removeAll { it.first == kindFilter }
        }
    }

    private fun ensureSeriesEpisodeMerge(item: VodItem): kotlinx.coroutines.Job? {
        val group = unifiedGroupFor(item) ?: return null
        if (!needsSeriesEpisodeMerge(item, group)) return seriesMergeJobs[item.detailKey]
        val key = item.detailKey
        val sig = episodeMergeSignature(group)
        val activeJob = seriesMergeJobs[key]
        if (activeJob != null && activeJob.isActive && seriesMergeJobSignatures[key] == sig) {
            return activeJob
        }
        activeJob?.cancel()
        val newJob = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[kotlinx.coroutines.Job]
            try {
                // Always seed merges from raw unmerged primary detail, never from previously merged UI details.
                mergeUnifiedSeriesDetail(item, group, rawSeriesDetails[key], sig)
            } finally {
                if (seriesMergeJobs[key] === self) {
                    seriesMergeJobs.remove(key)
                    seriesMergeJobSignatures.remove(key)
                }
            }
        }
        seriesMergeJobs[key] = newJob
        seriesMergeJobSignatures[key] = sig
        newJob.start()
        return newJob
    }

    private fun updateDetailLoadState(item: VodItem, state: DetailLoadState) {
        val resolved = resolvedIds.value[item.detailKey]
        detailLoadStates.update { cur ->
            buildMap {
                putAll(cur)
                put(item.detailKey, state)
                if (resolved != null) put(item.kind to resolved, state)
            }
        }
    }

    /** Loads plot/backdrop/episodes once per item; keeps primary episodes immediately responsive while alternative series variants merge in the background. */
    fun loadDetail(item: VodItem, forceRetry: Boolean = false) {
        val key = item.detailKey
        val group = unifiedGroupFor(item)
        val needsMerge = needsSeriesEpisodeMerge(item, group)
        val existingDetail = details.value[key]
        val hasUsableDetail = existingDetail != null && (item.kind == Kind.MOVIE || existingDetail.episodes.isNotEmpty())
        if (hasUsableDetail && !forceRetry) {
            if (needsMerge) ensureSeriesEpisodeMerge(item)
            return
        }
        if (existingDetail != null && !forceRetry && item.kind == Kind.SERIES && existingDetail.episodes.isEmpty()) {
            if (needsMerge) ensureSeriesEpisodeMerge(item)
            return
        }
        if (primaryDetailJobs[key]?.isActive == true) return
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[kotlinx.coroutines.Job]
            try {
                val p = providerOf(item)
                if (p == null) {
                    if (item.kind == Kind.SERIES && details.value[key]?.episodes.isNullOrEmpty()) {
                        updateDetailLoadState(item, DetailLoadState.FAILED)
                    }
                    return@launch
                }
                // M3U has no movie details, and asking would download and hold the whole playlist; Stalker has no detail call.
                if (item.kind == Kind.MOVIE && p.type != ProviderType.XTREAM && !p.type.mediaServer) return@launch
                if (item.kind == Kind.SERIES) {
                    updateDetailLoadState(item, DetailLoadState.LOADING)
                }
                val primaryDetail = try {
                    val isStremio = p.type == ProviderType.STREMIO
                    if (item.kind == Kind.MOVIE) source(p).movieDetail(item.remoteId).let {
                        VodDetail(
                            it.backdrop, it.plot, it.genre, it.director, it.cast, it.durationSecs,
                            height = it.height, trailer = it.trailer, trailerFromStremio = isStremio && !it.trailer.isNullOrBlank(),
                        )
                    } else source(p).seriesDetail(item.remoteId).let {
                        VodDetail(
                            it.backdrop, it.plot, it.genre, null, null, null, it.episodes,
                            trailer = it.trailer, trailerFromStremio = isStremio && !it.trailer.isNullOrBlank(),
                        )
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w("MatflixVod", "Detail failed for ${item.name}", t)
                    null
                }

                if (primaryDetail != null) {
                    if (item.kind == Kind.SERIES) {
                        rawSeriesDetails[key] = primaryDetail
                        val resolved = resolvedIds.value[key]
                        if (resolved != null) rawSeriesDetails[item.kind to resolved] = primaryDetail
                        if (p.type != ProviderType.STREMIO && primaryDetail.episodes.isNotEmpty()) {
                            rawSeriesEpisodes[key] = primaryDetail.episodes
                            if (resolved != null) rawSeriesEpisodes[item.kind to resolved] = primaryDetail.episodes
                        }
                        updateDetailLoadState(item, DetailLoadState.LOADED)
                    }
                    // Never overwrite an already-enriched multi-source episode list with an empty retry response.
                    val existing = details.value[key]
                    if (existing == null || item.kind == Kind.MOVIE || primaryDetail.episodes.isNotEmpty() || existing.episodes.isEmpty()) {
                        storeDetail(item, primaryDetail)
                    }
                } else if (item.kind == Kind.SERIES && details.value[key]?.episodes.isNullOrEmpty()) {
                    updateDetailLoadState(item, DetailLoadState.FAILED)
                }

                // Re-read the latest unified group in case cross-category local variants finished while primary detail was loading.
                val latestGroup = unifiedGroupFor(item)
                if (needsSeriesEpisodeMerge(item, latestGroup)) {
                    ensureSeriesEpisodeMerge(item)
                }
            } finally {
                if (primaryDetailJobs[key] === self) {
                    primaryDetailJobs.remove(key)
                }
            }
        }
        primaryDetailJobs[key] = job
        job.start()
    }

    /** Resolves a trailer on demand for the currently opened detail page (never called during browsing or search). */
    suspend fun resolveTrailer(
        item: VodItem,
        detail: VodDetail?,
    ): com.matflixtv.app.data.addons.TrailerTarget? {
        val isStremio = detail?.trailerFromStremio == true ||
            item.streamUrl?.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY) == true ||
            providerOf(item)?.type == ProviderType.STREMIO
        return c.vodTrailers.resolve(
            item = item,
            detailTrailer = detail?.trailer,
            isStremioItem = isStremio,
        )
    }

    private fun storeDetail(item: VodItem, detail: VodDetail) {
        val resolved = resolvedIds.value[item.detailKey]
        details.value = buildMap {
            putAll(details.value)
            put(item.detailKey, detail)
            if (resolved != null) put(item.kind to resolved, detail)
        }
    }

    private suspend fun mergeUnifiedSeriesDetail(
        item: VodItem,
        group: com.matflixtv.app.data.search.UnifiedVodGroup,
        rawPrimaryDetail: VodDetail?,
        mergeSignature: String,
    ) {
        // Place the canonical opened series variant first so mergeSeriesEpisodes always preserves its
        // canonical Episode remoteIds for Continue Watching, resume, and watched-state continuity.
        val orderedIptvSources = group.iptvSources.sortedBy { opt ->
            if (opt.item.providerId == item.providerId && opt.item.remoteId == item.remoteId) 0 else 1
        }
        var fetchedPrimaryDetail = rawPrimaryDetail

        // Fetch raw per-variant episodes and optional Stremio enrichment concurrently with per-source
        // bounded timeouts so a slow/failed secondary variant or Stremio add-on never blocks primary
        // playback or pollutes a variant with another variant's merged episode list.
        val (iptvEpisodeSets, stremioOutcome) = kotlinx.coroutines.coroutineScope {
            val iptvDeferreds = orderedIptvSources.map { opt ->
                val isPrimary = opt.item.providerId == item.providerId && opt.item.remoteId == item.remoteId
                async(Dispatchers.IO) {
                    val eps = com.matflixtv.app.data.search.resolveRawSeriesVariantEpisodes(
                        variantKey = opt.item.detailKey,
                        rawCache = rawSeriesEpisodes,
                        fetchRaw = {
                            if (isPrimary) {
                                val rawEps = rawPrimaryDetail?.episodes?.takeIf { it.isNotEmpty() }
                                if (rawEps != null) {
                                    rawEps
                                } else {
                                    val optProvider = providerOf(opt.item) ?: return@resolveRawSeriesVariantEpisodes emptyList()
                                    try {
                                        val sd = source(optProvider).seriesDetail(opt.item.remoteId)
                                        val d = VodDetail(
                                            sd.backdrop, sd.plot, sd.genre, null, null, null, sd.episodes,
                                            trailer = sd.trailer, trailerFromStremio = false,
                                        )
                                        rawSeriesDetails[item.detailKey] = d
                                        fetchedPrimaryDetail = d
                                        sd.episodes
                                    } catch (ce: kotlinx.coroutines.CancellationException) {
                                        throw ce
                                    } catch (t: Throwable) {
                                        Log.w("MatflixVod", "Primary IPTV series detail failed during merge for ${opt.item.name}", t)
                                        emptyList()
                                    }
                                }
                            } else {
                                val optProvider = providerOf(opt.item) ?: return@resolveRawSeriesVariantEpisodes emptyList()
                                try {
                                    kotlinx.coroutines.withTimeoutOrNull(SECONDARY_SERIES_DETAIL_TIMEOUT_MS) {
                                        source(optProvider).seriesDetail(opt.item.remoteId).episodes
                                    } ?: emptyList()
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Log.w("MatflixVod", "Secondary IPTV series detail failed for ${opt.item.name}", t)
                                    emptyList()
                                }
                            }
                        },
                    )
                    if (eps.isNotEmpty()) opt to eps else null
                }
            }

            val stremioDeferred = async(Dispatchers.IO) {
                var stremioMeta: com.matflixtv.app.data.model.SeriesDetail? = null
                var stremioPair: Pair<VodItem, List<Episode>>? = null
                if (mergeSearch.value) {
                    for (stremioOpt in group.stremioSources) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val stProvider = providerOf(stremioOpt.item) ?: continue
                        val sd = try {
                            kotlinx.coroutines.withTimeoutOrNull(SECONDARY_SERIES_DETAIL_TIMEOUT_MS) {
                                val src = source(stProvider)
                                if (src is com.matflixtv.app.data.source.StremioSource) {
                                    src.seriesDetailForEnrichment(stremioOpt.item.remoteId)
                                } else {
                                    src.seriesDetail(stremioOpt.item.remoteId)
                                }
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            Log.w("MatflixVod", "Linked Stremio series detail failed for ${stremioOpt.item.name}", t)
                            null
                        }
                        if (sd != null && stremioMeta == null) stremioMeta = sd
                        if (sd != null && sd.episodes.isNotEmpty()) {
                            stremioMeta = sd
                            stremioPair = stremioOpt.item to sd.episodes
                            break
                        }
                    }
                }
                stremioMeta to stremioPair
            }

            iptvDeferreds.awaitAll().filterNotNull() to stremioDeferred.await()
        }

        val (stremioMeta, stremioPair) = stremioOutcome
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val merged = com.matflixtv.app.data.search.mergeSeriesEpisodes(iptvEpisodeSets, stremioPair)
        val cleanPrimary = fetchedPrimaryDetail ?: rawSeriesDetails[item.detailKey]
        if (cleanPrimary == null && merged.episodes.isEmpty() && stremioMeta == null) {
            if (details.value[item.detailKey]?.episodes.isNullOrEmpty()) {
                updateDetailLoadState(item, DetailLoadState.FAILED)
            }
            return
        }
        val stremioTrailer = stremioMeta?.trailer?.takeIf { it.isNotBlank() }
        val base = cleanPrimary ?: VodDetail(
            backdrop = stremioMeta?.backdrop,
            plot = stremioMeta?.plot,
            genre = stremioMeta?.genre,
            director = null,
            cast = null,
            durationSecs = null,
            episodes = emptyList(),
            trailer = stremioTrailer,
            trailerFromStremio = stremioTrailer != null,
        )
        val enriched = base.copy(
            backdrop = base.backdrop?.takeIf { it.isNotBlank() } ?: stremioMeta?.backdrop,
            plot = base.plot?.takeIf { it.isNotBlank() } ?: stremioMeta?.plot,
            genre = base.genre?.takeIf { it.isNotBlank() } ?: stremioMeta?.genre,
            episodes = if (merged.episodes.isNotEmpty()) merged.episodes else base.episodes,
            trailer = stremioTrailer ?: base.trailer,
            trailerFromStremio = stremioTrailer != null || base.trailerFromStremio,
        )
        storeDetail(item, enriched)
        if (enriched.episodes.isNotEmpty()) {
            updateDetailLoadState(item, DetailLoadState.LOADED)
        }
        val resolved = resolvedIds.value[item.detailKey]
        mergedDetailKeys += item.detailKey
        if (resolved != null) mergedDetailKeys += (item.kind to resolved)
        if (merged.sourcesByEpisode.isNotEmpty()) {
            mergedEpisodeSourceSignatures[item.detailKey] = mergeSignature
            if (resolved != null) mergedEpisodeSourceSignatures[item.kind to resolved] = mergeSignature
            episodeSources.value = buildMap {
                putAll(episodeSources.value)
                put(item.detailKey, merged.sourcesByEpisode)
                if (resolved != null) put(item.kind to resolved, merged.sourcesByEpisode)
            }
        }
    }

    /** The item's own playlist (another one's, from Continue watching or Favourites). */
    private suspend fun providerOf(item: VodItem): ProviderEntity? =
        provider.value?.takeIf { it.id == item.providerId } ?: c.db.providerDao().get(item.providerId)

    /**
     * Persists a single unimported remote search item (negative transient id) into Room with `categoryId = null`
     * on demand when the user explicitly favourites, marks watched, or plays it. Already-persisted items are
     * returned unchanged without extra writes.
     */
    internal suspend fun ensurePersisted(item: VodItem): VodItem {
        if (item.id > 0L) return item
        resolvedIds.value[item.detailKey]?.let { return item.copy(id = it) }
        return persistMutex.withLock {
            resolvedIds.value[item.detailKey]?.let { return@withLock item.copy(id = it) }
            val existingId = if (item.kind == Kind.MOVIE) {
                c.db.movieDao().idsFor(item.providerId, listOf(item.remoteId)).firstOrNull()?.id
            } else {
                c.db.seriesDao().idsFor(item.providerId, listOf(item.remoteId)).firstOrNull()?.id
            }
            val persistedId = existingId ?: run {
                val now = System.currentTimeMillis()
                if (item.kind == Kind.MOVIE) {
                    c.db.movieDao().upsert(listOf(
                        MovieEntity(
                            providerId = item.providerId,
                            categoryId = null,
                            remoteId = item.remoteId,
                            name = item.name,
                            poster = item.poster,
                            year = item.year,
                            rating = item.rating,
                            streamUrl = item.streamUrl,
                            addedAt = now,
                        )
                    ))
                    c.db.movieDao().idsFor(item.providerId, listOf(item.remoteId)).firstOrNull()?.id
                } else {
                    c.db.seriesDao().upsert(listOf(
                        SeriesEntity(
                            providerId = item.providerId,
                            categoryId = null,
                            remoteId = item.remoteId,
                            name = item.name,
                            poster = item.poster,
                            year = item.year,
                            rating = item.rating,
                            addedAt = now,
                        )
                    ))
                    c.db.seriesDao().idsFor(item.providerId, listOf(item.remoteId)).firstOrNull()?.id
                }
            } ?: return@withLock item
            resolvedIds.value = resolvedIds.value + (item.detailKey to persistedId)
            val persistedKey = item.kind to persistedId
            details.value[item.detailKey]?.let { d ->
                if (!details.value.containsKey(persistedKey)) details.value = details.value + (persistedKey to d)
            }
            detailLoadStates.value[item.detailKey]?.let { st ->
                if (!detailLoadStates.value.containsKey(persistedKey)) detailLoadStates.value = detailLoadStates.value + (persistedKey to st)
            }
            rawSeriesDetails[item.detailKey]?.let { rd ->
                rawSeriesDetails.putIfAbsent(persistedKey, rd)
            }
            rawSeriesEpisodes[item.detailKey]?.let { re ->
                rawSeriesEpisodes.putIfAbsent(persistedKey, re)
            }
            tmdb.value[item.detailKey]?.let { s ->
                if (!tmdb.value.containsKey(persistedKey)) tmdb.value = tmdb.value + (persistedKey to s)
            }
            episodeSources.value[item.detailKey]?.let { es ->
                if (!episodeSources.value.containsKey(persistedKey)) episodeSources.value = episodeSources.value + (persistedKey to es)
            }
            item.copy(id = persistedId)
        }
    }

    fun toggleFavourite(item: VodItem) {
        viewModelScope.launch {
            val target = ensurePersisted(item)
            val isFav = favourites.value.any { it.id == target.id } ||
                c.db.favouriteDao().list(target.providerId, target.kind).any { it.itemId == target.id }
            if (isFav) c.db.favouriteDao().remove(target.providerId, target.kind, target.id)
            else c.db.favouriteDao().add(FavouriteEntity(target.providerId, target.kind, target.id, System.currentTimeMillis()))
        }
    }

    /** This movie's progress row, or one of this series' episodes ([episode] = its remoteId). */
    fun progressOf(item: VodItem, episode: String = ""): ProgressEntity? {
        val targetId = resolvedId(item)
        return progress.value.find { it.kind == item.kind && it.itemId == targetId && it.episode == episode }
    }

    /** Mark watched (Play then starts over) or unwatched (forgets the position too). */
    fun setWatched(item: VodItem, watched: Boolean, episode: String = "") {
        viewModelScope.launch {
            val target = ensurePersisted(item)
            val row = ProgressEntity(target.providerId, target.kind, target.id, 0, progressOf(target, episode)?.durationMs ?: 0,
                System.currentTimeMillis(), completed = watched, episode = episode)
            if (watched) c.db.progressDao().upsert(row) else c.db.progressDao().delete(target.providerId, target.kind, target.id, episode)
            c.providerRepository.reportProgress(row) // unwatched: position 0, not completed = the server forgets it too
        }
    }

    // shortcut: learned heights live in a small prefs file, not Room; move them to the DB if the list grows large.
    private val heightPrefs = app.getSharedPreferences("vod_heights", android.content.Context.MODE_PRIVATE)
    private fun heightKey(item: VodItem) = "${item.providerId}:${item.kind}:${item.remoteId}"
    /** Heights read from streams as they played (B1), so the detail page can show them next time. */
    val learnedHeights = MutableStateFlow<Map<String, Int>>(emptyMap())
    init {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) { // a file read: off the main thread
            learnedHeights.value = heightPrefs.all.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap() + learnedHeights.value
        }
    }
    fun learnedHeight(item: VodItem): Int? = learnedHeights.value[heightKey(item)]
    private var learn: kotlinx.coroutines.Job? = null
    /** #71: the link playing and where its intro is. */
    val intro = MutableStateFlow<Pair<String, LongRange>?>(null)
    /** Optional IntroDB recap skip range for the currently playing TV episode. */
    val recap = MutableStateFlow<Pair<String, LongRange>?>(null)
    /** Genuine credits/outro start timestamp in ms for the currently playing episode (Plex/Jellyfin/Emby). */
    val creditsStart = MutableStateFlow<Pair<String, Long>?>(null)
    private var introJob: kotlinx.coroutines.Job? = null
    /** Active series episode playback metadata, including selected source and quality tier for Next Episode transitions. */
    private data class PlayingEpisode(
        val url: String,
        val item: VodItem,
        val episodeRemoteId: String,
        val preferredProviderId: Long?,
        val preferredSourceItemId: Long?,
        val preferredIsStremio: Boolean,
        val preferredQualityTier: com.matflixtv.app.data.search.VodQualityTier? = null,
    )
    private var playing: PlayingEpisode? = null
    /** Prevents duplicate transitions if the user presses Next / Play Next Episode right as STATE_ENDED fires. */
    private var transitionedFromUrl: String? = null
    /** True while an episode transition or async play resolution is in flight, preventing double triggers. */
    val transitioningNext = MutableStateFlow(false)
    private var playJob: kotlinx.coroutines.Job? = null
    @Volatile private var playGen = 0L

    /**
     * Starts the next episode after [url] (including across seasons) and returns `(series, nextEpisode)`.
     * Preserves the user's selected playback source and quality tier where the next episode is available,
     * falling back cleanly to the preferred playback quality or closest available stream when not.
     * Always uses the next episode's own stream URL and runs full parental-control checks via [play].
     *
     * [markCurrentCompleted]: true when advancing at end-of-episode (end-credits prompt), false when manually
     * skipping mid-episode via the player Next button so partial watch progress is saved accurately.
     */
    fun playNext(
        url: String,
        pressed: Boolean = false,
        markCurrentCompleted: Boolean = pressed,
    ): Pair<VodItem, com.matflixtv.app.data.model.Episode>? {
        if (transitioningNext.value || transitionedFromUrl == url) return null
        if (!pressed && (!autoplayNext.value || url == stayedOn)) return null
        val current = playing?.takeIf { it.url == url } ?: return null
        val next = nextAfter(url) ?: return null
        transitionedFromUrl = url
        transitioningNext.value = true
        stayedOn = null
        // Save current episode progress immediately: end-credits Play Next marks completed; manual mid-episode Next saves exact position.
        c.watchProgress.save(forceCompleted = markCurrentCompleted)
        val selection = selectNextEpisodePlayback(
            nextEpisode = next,
            availableSources = activeEpisodeSourcesFor(current.item, next),
            preferredProviderId = current.preferredProviderId,
            preferredSourceItemId = current.preferredSourceItemId,
            preferredIsStremio = current.preferredIsStremio,
            preferredQualityTier = current.preferredQualityTier,
            preferredPlaybackQuality = preferredPlaybackQuality.value,
        )
        play(
            url = selection.streamUrl,
            item = current.item,
            episode = next.remoteId,
            sourceProviderId = selection.sourceProviderId,
            sourceItem = selection.sourceItem,
            selectedQualityTier = selection.qualityTier ?: current.preferredQualityTier,
        )
        return current.item to next
    }

    /** Manually skips from the player Next control to the next episode without falsely marking a partially watched episode completed. */
    fun skipToNextEpisode(url: String): Pair<VodItem, com.matflixtv.app.data.model.Episode>? =
        playNext(url = url, pressed = true, markCurrentCompleted = false)

    /** The episode after the one playing from [url]; null = the last one, or not an episode. */
    fun nextAfter(url: String?): com.matflixtv.app.data.model.Episode? = playing?.takeIf { it.url == url }
        ?.let { cur -> com.matflixtv.app.player.episodeAfter(details.value[cur.item.detailKey]?.episodes.orEmpty(), cur.episodeRemoteId) }

    /** Back on the Play Next Episode button: dismisses the prompt and prevents auto-advance for this episode. */
    fun stayOn(url: String) { stayedOn = url }
    private var stayedOn: String? = null

    val autoplayNext = c.settings.settings.map { it.autoplayNext }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val nextEpisodeThresholdSec = c.settings.settings.map { it.nextEpisodeThresholdSec }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), com.matflixtv.app.data.settings.AppSettings().nextEpisodeThresholdSec)

    val stremioPlaybackError = MutableStateFlow<StremioPlaybackError?>(null)
    /** True only while the active VOD playback request targets a Stremio source; false for Matflix TV IPTV, Plex, and other providers. */
    val activePlaybackIsStremio = MutableStateFlow(false)

    fun currentPlayGen(): Long = playGen

    fun dismissStremioPlaybackError() {
        stremioPlaybackError.value = null
    }

    fun reportStremioPlaybackError(error: StremioPlaybackError, expectedPlayGen: Long? = null) {
        if (expectedPlayGen != null && expectedPlayGen != playGen) return
        val currentUrl = player.playingUrl.value
        if (!activePlaybackIsStremio.value && !currentUrl.isNullOrBlank() && !currentUrl.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)) {
            return
        }
        stremioPlaybackError.value = error
    }

    fun retryStremioPlaybackError() {
        val err = stremioPlaybackError.value ?: return
        stremioPlaybackError.value = null
        play(
            url = err.url,
            item = err.item,
            episode = err.episode,
            startMs = err.startMs,
            external = err.external,
            sourceProviderId = err.sourceProviderId,
            sourceItem = err.sourceItem,
        )
    }

    /**
     * Plays [url] from [startMs]; for [item] (the movie, or the series [episode] belongs to: its remoteId) remembers
     * the picture height once known, and where it's left (see WatchProgress). [external]: the title, to open it in another
     * player app instead (its position isn't known afterwards, so nothing is remembered).
     * [sourceProviderId] / [sourceItem]: optional override when playing an alternative unified source (e.g. Stremio,
     * Plex/Jellyfin/Emby/SMB, or another IPTV variant), validating parental controls against the actual selected source
     * while keeping watch progress and Continue Watching anchored to [item].
     */
    fun play(
        url: String,
        item: VodItem? = null,
        episode: String = "",
        startMs: Long = 0,
        external: String? = null,
        sourceProviderId: Long? = null,
        sourceItem: VodItem? = null,
        selectedQualityTier: com.matflixtv.app.data.search.VodQualityTier? = null,
    ) {
        playJob?.cancel()
        val myGen = ++playGen
        val isStremioUrl = url.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)
        // Synchronously clear stale Stremio errors and isolate playback source state BEFORE Screen.Player is pushed,
        // so switching to Matflix TV IPTV or Plex can never be popped or blocked by Stremio errors/prompts.
        stremioPlaybackError.value = null
        activePlaybackIsStremio.value = isStremioUrl
        if (!isStremioUrl) {
            c.stremioSession.clearUrgentPrompt()
        }
        playJob = viewModelScope.launch {
            var started = false
            try {
            val effectiveSourceItem = sourceItem ?: resolveSourceItemForPlayback(url, item, episode, sourceProviderId)
            val effectiveProviderId = sourceProviderId ?: effectiveSourceItem?.providerId
            // Pre-playback revalidation for resolved local sources: prevent playing a removed title,
            // disabled/removed provider, or newly hidden/locked category from a stale match.
            if (!isStremioUrl && effectiveSourceItem != null && effectiveSourceItem.id > 0L) {
                val stillValid = isLocalPlaybackTargetStillValid(
                    db = c.db,
                    targetItem = effectiveSourceItem,
                    activeProviderId = provider.value?.id,
                )
                if (!stillValid) {
                    item?.let {
                        stremioBrowseCache.remove(it.detailKey)
                        resolvedBrowseGroups.update { map -> map - it.detailKey }
                        c.unifiedVodSources.remove(it.detailKey)
                    }
                    stremioBrowseCache.remove(effectiveSourceItem.detailKey)
                    c.unifiedVodSources.remove(effectiveSourceItem.detailKey)
                    return@launch
                }
            }
            val p = effectiveProviderId?.let { c.db.providerDao().get(it) }
                ?: (if (isStremioUrl) resolveStremioProviderFor(item) else null)
                ?: item?.let { providerOf(it) }?.takeIf { isStremioUrl || it.type != ProviderType.STREMIO }
                ?: provider.value?.takeIf { isStremioUrl || it.type != ProviderType.STREMIO }
            // Parental controls: validate BOTH the actual selected source item and the primary item's category
            // restrictions (plus lockUnrated for uncategorised/Stremio items) so alternative variants or
            // manually selected sources can never bypass parental locks.
            val locked = evaluateVodParentalLock(
                settings = c.settings.settings.first(),
                primaryItem = item,
                selectedSourceItem = effectiveSourceItem,
                isCategoryLocked = { catId -> c.db.categoryDao().get(catId)?.parentalLock == true },
            )
            if (locked) {
                val target = effectiveSourceItem ?: item
                val unlockKey = buildString {
                    append("v").append(target?.kind ?: item?.kind).append(target?.id ?: item?.id ?: 0L)
                    val pid = effectiveProviderId ?: target?.providerId ?: item?.providerId
                    if (pid != null) append(":p").append(pid)
                    val cid = target?.categoryId ?: item?.categoryId
                    if (cid != null) append(":c").append(cid)
                }
                if (!c.parental.allow(true, unlockKey, Long.MAX_VALUE, ask = true)) return@launch
            }
            val real = if (isStremioUrl && p != null) {
                val stremioSrc = source(p) as? com.matflixtv.app.data.source.StremioSource
                val streamResult = try {
                    stremioSrc?.streamsResult(url)
                        ?: com.matflixtv.app.data.source.StremioStreamResult.Failure(
                            com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS,
                        )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    com.matflixtv.app.data.source.StremioStreamResult.Failure(
                        com.matflixtv.app.data.source.StremioStreamFailureReason.SOURCE_PLAYBACK_FAILED,
                    )
                }
                when (streamResult) {
                    is com.matflixtv.app.data.source.StremioStreamResult.Success -> {
                        val first = streamResult.streams.firstOrNull()?.second
                        if (first.isNullOrBlank()) {
                            if (myGen == playGen) {
                                stremioPlaybackError.value = StremioPlaybackError(
                                    reason = com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS,
                                    providerId = p.id,
                                    url = url,
                                    item = item,
                                    episode = episode,
                                    startMs = startMs,
                                    external = external,
                                    sourceProviderId = sourceProviderId,
                                    sourceItem = sourceItem,
                                    hasOtherSources = item != null && hasAnyAlternativeSource(item, episode),
                                )
                            }
                            return@launch
                        }
                        first
                    }
                    is com.matflixtv.app.data.source.StremioStreamResult.Failure -> {
                        if (myGen == playGen) {
                            stremioPlaybackError.value = StremioPlaybackError(
                                reason = streamResult.reason,
                                providerId = p.id,
                                url = url,
                                item = item,
                                episode = episode,
                                startMs = startMs,
                                external = external,
                                sourceProviderId = sourceProviderId,
                                sourceItem = sourceItem,
                                hasOtherSources = item != null && hasAnyAlternativeSource(item, episode),
                            )
                        }
                        return@launch
                    }
                }
            } else url
            if (external != null) {
                val link = if (com.matflixtv.app.data.source.isStalkerLink(real)) runCatching { c.stalkerLinks.resolve(real) }.getOrNull() else real
                val opened = link != null && com.matflixtv.app.player.canOpenExternally(link) &&
                    com.matflixtv.app.player.openExternally(app, com.matflixtv.app.data.source.streamRequest(link, p?.userAgent, p?.login()), external, startMs)
                if (!opened) android.widget.Toast.makeText(app, R.string.vod_external_none, android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            // #47: Plex keeps sidecar subtitles as separate streams; a failed lookup just plays without them.
            val subTarget = effectiveSourceItem ?: item
            val sourceEpisodeId = resolveSourceEpisodeRemoteId(url, item, episode, effectiveProviderId) ?: episode
            val subs = if (p?.type == com.matflixtv.app.data.db.ProviderType.PLEX && subTarget != null)
                runCatching { source(p).subtitles(sourceEpisodeId.ifEmpty { subTarget.remoteId }) }.getOrDefault(emptyList()) else emptyList()
            val persistedItem = item?.let { ensurePersisted(it) }
            started = true
            startPlay(
                p = p,
                url = real,
                item = persistedItem,
                episode = episode,
                startMs = startMs,
                subs = subs + onlineSubs(persistedItem, episode),
                sourceEpisodeRemoteId = sourceEpisodeId,
                selectedSourceItem = effectiveSourceItem,
                wasStremio = isStremioUrl || p?.type == ProviderType.STREMIO,
                selectedQualityTier = selectedQualityTier,
            )
            } finally {
                if (myGen == playGen) {
                    transitioningNext.value = false
                    if (!started) transitionedFromUrl = null
                }
            }
        }
    }

    private fun resolveSourceEpisodeRemoteId(
        url: String,
        item: VodItem?,
        episode: String,
        sourceProviderId: Long?,
    ): String? {
        if (item == null || item.kind != Kind.SERIES) return null
        val epMap = episodeSources.value[item.detailKey] ?: return null
        for (epSrc in epMap.values) {
            epSrc.iptvChoices.firstOrNull { it.episode.streamUrl == url }?.let { return it.episode.remoteId }
            epSrc.stremioChoice?.takeIf { it.episode.streamUrl == url }?.let { return it.episode.remoteId }
        }
        val canonicalEp = details.value[item.detailKey]?.episodes?.firstOrNull { it.remoteId == episode } ?: return null
        val epSrc = epMap[canonicalEp.season to canonicalEp.number] ?: return null
        if (sourceProviderId != null) {
            epSrc.iptvChoices.firstOrNull { it.sourceItem.providerId == sourceProviderId }?.let { return it.episode.remoteId }
            epSrc.stremioChoice?.takeIf { it.sourceItem.providerId == sourceProviderId }?.let { return it.episode.remoteId }
        }
        return null
    }

    private fun resolveSourceItemForPlayback(
        url: String,
        item: VodItem?,
        episode: String,
        sourceProviderId: Long?,
    ): VodItem? {
        item ?: return null
        val isStremioUrl = url.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)
        val group = unifiedGroupFor(item)
        if (item.kind == Kind.MOVIE) {
            if (!isStremioUrl) {
                group?.iptvSources?.firstOrNull { opt ->
                    opt.item.streamUrl == url ||
                        (sourceProviderId != null && opt.item.providerId == sourceProviderId)
                }?.let { return it.item }
            }
            group?.allSources?.firstOrNull { opt ->
                opt.item.streamUrl == url ||
                    (sourceProviderId != null && opt.item.providerId == sourceProviderId)
            }?.let { return it.item }
            return item
        }
        val epMap = episodeSources.value[item.detailKey]
        if (epMap != null) {
            for (epSrc in epMap.values) {
                epSrc.iptvChoices.firstOrNull {
                    it.episode.streamUrl == url ||
                        (!isStremioUrl && episode.isNotEmpty() && it.episode.remoteId == episode && (sourceProviderId == null || it.sourceItem.providerId == sourceProviderId))
                }?.let { return it.sourceItem }
                if (isStremioUrl || sourceProviderId != null) {
                    epSrc.stremioChoice?.takeIf {
                        it.episode.streamUrl == url ||
                            (sourceProviderId != null && it.sourceItem.providerId == sourceProviderId && (episode.isEmpty() || it.episode.remoteId == episode))
                    }?.let { return it.sourceItem }
                }
            }
        }
        return item
    }

    private suspend fun resolveStremioProviderFor(item: VodItem?): ProviderEntity? {
        item?.let { providerOf(it) }?.takeIf { it.type == ProviderType.STREMIO }?.let { return it }
        val linkedId = item?.let { unifiedGroupFor(it)?.stremioSources?.firstOrNull()?.item?.providerId }
        if (linkedId != null) {
            c.db.providerDao().get(linkedId)?.takeIf { it.type == ProviderType.STREMIO }?.let { return it }
        }
        return com.matflixtv.app.data.search.activeStremioProviders(c.db.providerDao().all(), provider.value?.id).firstOrNull()
    }

    /** #133: a subtitle file from the user's OpenSubtitles/SubDL account; none when it's off or nothing matches. */
    private suspend fun onlineSubs(item: VodItem?, episode: String): List<com.matflixtv.app.data.source.SideSubtitle> {
        item ?: return emptyList()
        val s = c.settings.settings.first()
        val src = runCatching { com.matflixtv.app.data.source.OnlineSubs.valueOf(s.onlineSubs) }.getOrDefault(com.matflixtv.app.data.source.OnlineSubs.OFF)
        if (src == com.matflixtv.app.data.source.OnlineSubs.OFF) return emptyList()
        val ep = details.value[item.detailKey]?.episodes?.firstOrNull { it.remoteId == episode }
        return c.onlineSubtitles.find(src, s.onlineSubsKey, com.matflixtv.app.data.source.subtitleQuery(item.name), item.year,
            ep?.season, ep?.number, s.subtitleLanguage ?: java.util.Locale.getDefault().language)
    }

    private fun hasAnyAlternativeSource(item: VodItem, episode: String): Boolean {
        if (item.kind == Kind.MOVIE) return hasUnifiedSourcesForMovie(item)
        val ep = details.value[item.detailKey]?.episodes?.firstOrNull { it.remoteId == episode } ?: return false
        return hasUnifiedSourcesForEpisode(item, ep)
    }

    /** Classified stream choices from Stremio add-ons for [url], preserving direct add-on fallback and exact failure reasons. */
    suspend fun sourceChoicesResult(
        url: String,
        item: VodItem,
        sourceProviderId: Long? = null,
    ): com.matflixtv.app.data.source.StremioStreamResult {
        if (!url.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)) {
            return com.matflixtv.app.data.source.StremioStreamResult.Success(emptyList())
        }
        val p = sourceProviderId?.let { c.db.providerDao().get(it) }
            ?: resolveStremioProviderFor(item)
            ?: providerOf(item)
            ?: provider.value
            ?: return com.matflixtv.app.data.source.StremioStreamResult.Failure(
                com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS,
            )
        return try {
            (source(p) as? com.matflixtv.app.data.source.StremioSource)?.streamsResult(url)
                ?: com.matflixtv.app.data.source.StremioStreamResult.Failure(
                    com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS,
                )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            com.matflixtv.app.data.source.StremioStreamResult.Failure(
                com.matflixtv.app.data.source.StremioStreamFailureReason.SOURCE_PLAYBACK_FAILED,
            )
        }
    }

    /** #41: (label, direct link) for each source the Stremio add-ons have for [url]; empty for other playlists or none. */
    suspend fun sourceChoices(url: String, item: VodItem, sourceProviderId: Long? = null): List<Pair<String, String>> =
        when (val res = sourceChoicesResult(url, item, sourceProviderId)) {
            is com.matflixtv.app.data.source.StremioStreamResult.Success -> res.streams
            is com.matflixtv.app.data.source.StremioStreamResult.Failure -> emptyList()
        }

    val parentalOn: StateFlow<Boolean> = c.settings.settings.map { it.parentalOn }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    /** Empty = the provider's name again. */
    fun renameCategory(cat: CategoryEntity, name: String) { viewModelScope.launch { c.db.categoryDao().setCustomName(cat.id, name.trim().ifEmpty { null }) } }

    /** Hold OK on a category in the rail › Enable / Disable Parental Lock; unlocking takes the PIN. */
    fun setParentalLock(cat: CategoryEntity, on: Boolean) {
        viewModelScope.launch { if (on || c.parental.askPin()) c.db.categoryDao().setParentalLock(cat.id, on) }
    }

    private fun startPlay(
        p: ProviderEntity?,
        url: String,
        item: VodItem?,
        episode: String,
        startMs: Long,
        subs: List<com.matflixtv.app.data.source.SideSubtitle> = emptyList(),
        sourceEpisodeRemoteId: String = episode,
        selectedSourceItem: VodItem? = null,
        wasStremio: Boolean = false,
        selectedQualityTier: com.matflixtv.app.data.search.VodQualityTier? = null,
    ) {
        activePlaybackIsStremio.value = wasStremio
        player.play(url, p?.userAgent, p?.login(), vod = true, startMs = startMs, subtitles = subs,
            parallel = p?.type == com.matflixtv.app.data.db.ProviderType.PLEX || p?.type == com.matflixtv.app.data.db.ProviderType.JELLYFIN || p?.type == com.matflixtv.app.data.db.ProviderType.EMBY)
        learn?.cancel()
        introJob?.cancel()
        intro.value = null
        recap.value = null
        creditsStart.value = null
        val markerId = sourceEpisodeRemoteId.ifEmpty { episode }
        if (item?.kind == Kind.SERIES && markerId.isNotEmpty()) introJob = viewModelScope.launch {
            // 1) Native Plex/Jellyfin/Emby episode markers always take precedence.
            var hasNativeIntro = false
            if (p?.type?.mediaServer == true) {
                runCatching { source(p).episodeMarkers(markerId) }
                    .onFailure { Log.i("MatflixVod", "No episode markers: $it") }
                    .getOrNull()
                    ?.let { markers ->
                        markers.intro?.let {
                            intro.value = url to it
                            hasNativeIntro = true
                        }
                        markers.creditsStartMs?.let { creditsStart.value = url to it }
                    }
            }
            // 2) Optional IntroDB lookup (series episodes only; never movies, live TV, or credentials).
            val s = c.settings.settings.first()
            if (s.introDbEnabled) {
                val ep = details.value[item.detailKey]?.episodes?.firstOrNull {
                    it.remoteId == episode || it.remoteId == sourceEpisodeRemoteId
                }
                if (ep != null && ep.season > 0 && ep.number > 0) {
                    val imdbId = resolveEpisodeImdbId(item, selectedSourceItem, markerId, s.tmdbKey)
                    if (imdbId != null) {
                        val segs = c.introDb.segments(imdbId, ep.season, ep.number)
                        if (!hasNativeIntro && segs.intro != null) {
                            intro.value = url to segs.intro
                        }
                        if (segs.recap != null) {
                            recap.value = url to segs.recap
                        }
                    }
                }
            }
        }
        stayedOn = null
        transitionedFromUrl = null
        transitioningNext.value = false
        val inferredTier = selectedQualityTier ?: if (!wasStremio) {
            val origin = com.matflixtv.app.data.search.classifyPlaybackOrigin(p)
            val epMatch = item?.let { itItem ->
                episodeSources.value[itItem.detailKey]?.values?.asSequence()
                    ?.flatMap { it.iptvChoices.asSequence() }
                    ?.firstOrNull { it.episode.streamUrl == url }
            }
            if (epMatch != null) {
                com.matflixtv.app.data.search.classifyEpisodeChoiceQuality(epMatch)
            } else {
                val tierItem = selectedSourceItem ?: item
                tierItem?.let { srcItem ->
                    com.matflixtv.app.data.search.classifyVodQuality(
                        rawName = srcItem.name,
                        origin = origin,
                        knownHeight = details.value[srcItem.detailKey]?.height,
                    )
                }
            }
        } else {
            null
        }
        playing = item?.takeIf { it.kind == Kind.SERIES && episode.isNotEmpty() }?.let {
            PlayingEpisode(
                url = url,
                item = it,
                episodeRemoteId = episode,
                preferredProviderId = p?.id ?: selectedSourceItem?.providerId,
                preferredSourceItemId = selectedSourceItem?.id,
                preferredIsStremio = wasStremio,
                preferredQualityTier = inferredTier,
            )
        }
        if (item == null) return
        // Resuming or re-watching a previously removed title restores it to Continue Watching automatically.
        viewModelScope.launch {
            val restoreTargets = buildList {
                add(
                    com.matflixtv.app.data.repo.ContinueWatchingDismissals.Target(
                        providerId = item.providerId,
                        kind = item.kind,
                        itemId = item.id,
                        remoteId = item.remoteId,
                        name = item.name,
                        year = item.year,
                    ),
                )
                selectedSourceItem?.takeIf { it.id != item.id || it.providerId != item.providerId }?.let { src ->
                    add(
                        com.matflixtv.app.data.repo.ContinueWatchingDismissals.Target(
                            providerId = src.providerId,
                            kind = src.kind,
                            itemId = src.id,
                            remoteId = src.remoteId,
                            name = src.name,
                            year = src.year,
                        ),
                    )
                }
                unifiedGroupFor(item)?.allSources?.forEach { opt ->
                    add(
                        com.matflixtv.app.data.repo.ContinueWatchingDismissals.Target(
                            providerId = opt.item.providerId,
                            kind = opt.item.kind,
                            itemId = opt.item.id,
                            remoteId = opt.item.remoteId,
                            name = opt.item.name,
                            year = opt.item.year,
                        ),
                    )
                }
            }
            c.continueWatchingDismissals.clearFor(restoreTargets)
        }
        // Anchor Watch Progress and Continue Watching to the primary unified item so switching sources stays unified.
        val progressProviderId = item.providerId.takeIf { it > 0L } ?: p?.id
        progressProviderId?.let { c.watchProgress.start(it, item.kind, item.id, episode, url) }
        val key = heightKey(item)
        learn = viewModelScope.launch {
            // Only while this stream is still the one playing: a live channel tuned after a failed start mustn't count.
            val h = player.formats.takeWhile { player.playingUrl.value == url }.firstOrNull { f -> f.height != null }?.height ?: return@launch
            if (learnedHeights.value[key] != h) { heightPrefs.edit().putInt(key, h).apply(); learnedHeights.value = learnedHeights.value + (key to h) }
        }
    }

    // --- Multi-Watch VOD support (Movies & Series Episodes) ---

    sealed interface TilePlayResult {
        data object Started : TilePlayResult
        data class Error(val message: String, val isStremio: Boolean = false) : TilePlayResult
    }

    /** Visible non-hidden categories of [k] for the Multi-Watch picker. */
    suspend fun pickerCategories(k: Kind): List<CategoryEntity> = withContext(Dispatchers.IO) {
        val pid = provider.value?.id ?: return@withContext emptyList()
        c.db.categoryDao().observeAll(pid, k).first().filter { !it.hidden && !it.locked }
    }

    /** Movies or Series for the Multi-Watch picker: Continue Watching when [categoryId] is null, else category items. */
    suspend fun pickerItems(k: Kind, categoryId: Long?, limit: Int = 80): List<VodItem> = withContext(Dispatchers.IO) {
        if (categoryId == null) {
            return@withContext continueWatchingOf(k).first().take(limit)
        }
        if (resolveCategoryProviderType(categoryId) == ProviderType.STREMIO) {
            return@withContext if (k == Kind.MOVIE) {
                c.db.movieDao().inCategoryByMembership(categoryId, limit).map { it.item().copy(categoryId = categoryId) }
            } else {
                c.db.seriesDao().inCategoryByMembership(categoryId, limit).map { it.item().copy(categoryId = categoryId) }
            }
        }
        val sort = c.settings.settings.first().vodSort.name
        if (k == Kind.MOVIE) {
            c.db.movieDao().inCategory(categoryId, limit, sort).map { it.item() }
        } else {
            c.db.seriesDao().inCategory(categoryId, limit, sort).map { it.item() }
        }
    }

    /** Episodes of [series] for the Multi-Watch picker, ordered by season and episode number. */
    suspend fun pickerEpisodes(series: VodItem): List<Episode> = withContext(Dispatchers.IO) {
        val cached = details.value[series.detailKey]?.episodes
        if (!cached.isNullOrEmpty()) return@withContext cached.sortedWith(compareBy({ it.season }, { it.number }))
        val p = providerOf(series) ?: return@withContext emptyList()
        val fetched = runCatching { source(p).seriesDetail(series.remoteId) }.getOrNull()
        fetched?.episodes.orEmpty().sortedWith(compareBy({ it.season }, { it.number }))
    }

    /** Saved resume position for [item] (and optional [episodeRemoteId]) when launching a Multi-Watch tile. */
    suspend fun resumePositionFor(item: VodItem, episodeRemoteId: String = ""): Long = withContext(Dispatchers.IO) {
        val rows = c.db.progressDao().observeShown(item.providerId).first()
            .filter { it.kind == item.kind && it.itemId == item.id }
        val row = if (item.kind == Kind.SERIES && episodeRemoteId.isNotEmpty()) {
            rows.firstOrNull { it.episode == episodeRemoteId }
        } else {
            rows.firstOrNull()
        }
        com.matflixtv.app.player.resumeAt(row)
    }

    /**
     * Plays a VOD [tile] (Movie or Series Episode) inside its dedicated Multi-Watch [pm].
     * Enforces parental controls, disables local timeshift, and strictly isolates Stremio resolution/auth
     * failures to this tile only so independent IPTV or live tiles are never interrupted.
     */
    suspend fun playInTile(pm: com.matflixtv.app.player.PlayerManager, tile: com.matflixtv.app.ui.MultiTile.Vod): TilePlayResult {
        val settingsNow = c.settings.settings.first()
        val effectiveSourceItem = tile.sourceItem ?: tile.item
        val locked = evaluateVodParentalLock(
            settings = settingsNow,
            primaryItem = tile.item,
            selectedSourceItem = effectiveSourceItem,
            isCategoryLocked = { catId -> c.db.categoryDao().get(catId)?.parentalLock == true },
        )
        if (locked) {
            val unlockKey = "v${tile.item.kind}${tile.item.id}:p${tile.sourceProviderId ?: tile.item.providerId}"
            if (!c.parental.allow(true, unlockKey, Long.MAX_VALUE, ask = true)) {
                return TilePlayResult.Error(app.getString(R.string.multi_locked))
            }
        }
        val isStremioUrl = tile.isStremio
        val p = (tile.sourceProviderId ?: effectiveSourceItem.providerId).let { c.db.providerDao().get(it) }
            ?: (if (isStremioUrl) resolveStremioProviderFor(tile.item) else null)
            ?: providerOf(tile.item)
        val realUrl = if (isStremioUrl) {
            val stremioSrc = p?.let { source(it) as? com.matflixtv.app.data.source.StremioSource }
            val result = try {
                stremioSrc?.streamsResult(tile.streamUrl)
                    ?: com.matflixtv.app.data.source.StremioStreamResult.Failure(
                        com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS,
                    )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                com.matflixtv.app.data.source.StremioStreamResult.Failure(
                    com.matflixtv.app.data.source.StremioStreamFailureReason.SOURCE_PLAYBACK_FAILED,
                )
            }
            when (result) {
                is com.matflixtv.app.data.source.StremioStreamResult.Success -> {
                    val first = result.streams.firstOrNull()?.second
                    if (first.isNullOrBlank()) {
                        return TilePlayResult.Error(app.getString(R.string.vod_stremio_err_no_streams_title), isStremio = true)
                    }
                    first
                }
                is com.matflixtv.app.data.source.StremioStreamResult.Failure -> {
                    val msgRes = when (result.reason) {
                        com.matflixtv.app.data.source.StremioStreamFailureReason.SESSION_EXPIRED -> R.string.vod_stremio_err_session_expired_title
                        com.matflixtv.app.data.source.StremioStreamFailureReason.AUTH_UNAVAILABLE -> R.string.vod_stremio_err_auth_unavailable_title
                        com.matflixtv.app.data.source.StremioStreamFailureReason.ADDON_TIMEOUT -> R.string.vod_stremio_err_addon_timeout_title
                        com.matflixtv.app.data.source.StremioStreamFailureReason.ADDON_UNAVAILABLE -> R.string.vod_stremio_err_addon_unavailable_title
                        com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS -> R.string.vod_stremio_err_no_streams_title
                        com.matflixtv.app.data.source.StremioStreamFailureReason.SOURCE_PLAYBACK_FAILED -> R.string.vod_stremio_err_source_failed_title
                    }
                    return TilePlayResult.Error(app.getString(msgRes), isStremio = true)
                }
            }
        } else {
            tile.streamUrl
        }
        val persisted = ensurePersisted(tile.item)
        tilePersistedItems[tile.tileKey] = persisted
        val resumeMs = if (tile.startMs > 0L) tile.startMs else resumePositionFor(persisted, tile.episode?.remoteId.orEmpty())
        pm.play(
            url = realUrl,
            userAgent = p?.userAgent,
            login = p?.login(),
            vod = true,
            startMs = resumeMs,
            disableLocalTimeshift = true,
        )
        return TilePlayResult.Started
    }

    private val tilePersistedItems = java.util.concurrent.ConcurrentHashMap<String, VodItem>()

    /**
     * Saves watch progress for a Multi-Watch VOD tile independently without touching main WatchProgress
     * or any other tile's progress. Must be invoked on the Main thread (reads ExoPlayer position).
     */
    fun saveTileProgress(tile: com.matflixtv.app.ui.MultiTile.Vod, pm: com.matflixtv.app.player.PlayerManager) {
        if (pm.playingUrl.value == null) return
        val p = pm.player
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = p.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0L } ?: 0L
        val done = p.playbackState == androidx.media3.common.Player.STATE_ENDED || com.matflixtv.app.player.isWatched(pos, dur)
        if (!done && pos < com.matflixtv.app.player.MIN_PROGRESS_MS) return
        val cachedItem = tilePersistedItems[tile.tileKey] ?: tile.item
        val updatedAt = System.currentTimeMillis()
        c.background.launch {
            val persisted = if (cachedItem.id > 0L) cachedItem else ensurePersisted(cachedItem).also {
                tilePersistedItems[tile.tileKey] = it
            }
            if (persisted.id <= 0L) return@launch
            val row = ProgressEntity(
                providerId = persisted.providerId,
                kind = persisted.kind,
                itemId = persisted.id,
                positionMs = if (done) 0L else pos,
                durationMs = dur,
                updatedAt = updatedAt,
                completed = done,
                episode = tile.episode?.remoteId.orEmpty(),
            )
            c.db.progressDao().upsert(row)
        }
    }

    companion object {
        const val ROW_LIMIT = 30
        const val GRID_LIMIT = 600
        /** The Continue watching pseudo-category (not a row in the category table). */
        const val CONTINUE_ID = -2L
        /** #201 Recently added pseudo-category. */
        const val RECENT_ID = -3L
        /** Trending (TMDB) pseudo-category. */
        const val TRENDING_ID = -4L
        /** Automatic library: genre g is the pseudo-category GENRE_BASE - g. */
        const val GENRE_BASE = -100L
        private const val EXTRAS_CACHE_LIMIT = 48
        internal const val MOVIE_QUALITY_DISCOVERY_TIMEOUT_MS = 2_500L
        internal const val EPISODE_QUALITY_DISCOVERY_TIMEOUT_MS = 4_000L
        internal const val SECONDARY_SERIES_DETAIL_TIMEOUT_MS = 2_500L
    }
}

/** Resolved playback target for transitioning to the next episode while preserving source and quality preference. */
internal data class NextEpisodeSelection(
    val streamUrl: String,
    val sourceProviderId: Long?,
    val sourceItem: VodItem?,
    val qualityTier: com.matflixtv.app.data.search.VodQualityTier? = null,
)

/**
 * Selects the playback source for [nextEpisode], preserving the user's currently selected source
 * (Stremio account, specific IPTV quality variant / [preferredQualityTier], or media server) when
 * that source offers [nextEpisode], and falling back cleanly to [preferredPlaybackQuality] or the
 * closest available stream when it does not.
 */
internal fun selectNextEpisodePlayback(
    nextEpisode: com.matflixtv.app.data.model.Episode,
    availableSources: com.matflixtv.app.data.search.UnifiedEpisodeSources?,
    preferredProviderId: Long?,
    preferredSourceItemId: Long?,
    preferredIsStremio: Boolean,
    preferredQualityTier: com.matflixtv.app.data.search.VodQualityTier? = null,
    preferredPlaybackQuality: com.matflixtv.app.data.settings.PreferredPlaybackQuality = com.matflixtv.app.data.settings.PreferredPlaybackQuality.FULL_HD,
): NextEpisodeSelection {
    if (availableSources == null) {
        return NextEpisodeSelection(
            streamUrl = nextEpisode.streamUrl,
            sourceProviderId = preferredProviderId,
            sourceItem = null,
            qualityTier = preferredQualityTier,
        )
    }
    if (preferredIsStremio) {
        val stremio = availableSources.stremioChoice?.takeIf { preferredProviderId == null || it.sourceItem.providerId == preferredProviderId }
            ?: availableSources.stremioChoice
        if (stremio != null) {
            return NextEpisodeSelection(
                streamUrl = stremio.episode.streamUrl,
                sourceProviderId = stremio.sourceItem.providerId,
                sourceItem = stremio.sourceItem,
                qualityTier = null,
            )
        }
        val fallbackOpts = com.matflixtv.app.data.search.buildEpisodeQualityOptions(availableSources.iptvChoices)
        if (fallbackOpts.isNotEmpty()) {
            val idx = com.matflixtv.app.data.search.selectPreferredQualityIndex(fallbackOpts, preferredPlaybackQuality).coerceAtLeast(0)
            val chosenOpt = fallbackOpts[idx]
            return NextEpisodeSelection(
                streamUrl = chosenOpt.url,
                sourceProviderId = chosenOpt.sourceProviderId,
                sourceItem = chosenOpt.sourceItem,
                qualityTier = chosenOpt.tier,
            )
        }
        return NextEpisodeSelection(
            streamUrl = nextEpisode.streamUrl,
            sourceProviderId = preferredProviderId,
            sourceItem = null,
            qualityTier = null,
        )
    }

    val providerScopedOpts = if (preferredProviderId != null) {
        com.matflixtv.app.data.search.buildEpisodeQualityOptions(availableSources.iptvChoices, providerIdFilter = preferredProviderId)
    } else {
        emptyList()
    }
    val candidateOpts = providerScopedOpts.ifEmpty {
        com.matflixtv.app.data.search.buildEpisodeQualityOptions(availableSources.iptvChoices)
    }
    if (candidateOpts.isNotEmpty()) {
        // 1) Retain the exact quality tier selected for the previous episode if available on this episode.
        val exactRetained = if (preferredQualityTier != null) {
            candidateOpts.firstOrNull { it.tier == preferredQualityTier && (preferredSourceItemId == null || it.sourceItem.id == preferredSourceItemId) }
                ?: candidateOpts.firstOrNull { it.tier == preferredQualityTier }
        } else {
            // Legacy caller without explicit tier: keep exact source item if still available.
            candidateOpts.firstOrNull { preferredSourceItemId != null && it.sourceItem.id == preferredSourceItemId }
        }
        val picked = exactRetained ?: run {
            val idx = com.matflixtv.app.data.search.selectPreferredQualityIndex(
                options = candidateOpts,
                preferred = preferredPlaybackQuality,
                retainedTier = preferredQualityTier,
            ).coerceAtLeast(0)
            candidateOpts[idx]
        }
        return NextEpisodeSelection(
            streamUrl = picked.url,
            sourceProviderId = picked.sourceProviderId,
            sourceItem = picked.sourceItem,
            qualityTier = picked.tier,
        )
    }

    val stremioFallback = availableSources.stremioChoice
    return if (stremioFallback != null) {
        NextEpisodeSelection(
            streamUrl = stremioFallback.episode.streamUrl,
            sourceProviderId = stremioFallback.sourceItem.providerId,
            sourceItem = stremioFallback.sourceItem,
            qualityTier = null,
        )
    } else {
        NextEpisodeSelection(
            streamUrl = nextEpisode.streamUrl,
            sourceProviderId = preferredProviderId,
            sourceItem = null,
            qualityTier = preferredQualityTier,
        )
    }
}
