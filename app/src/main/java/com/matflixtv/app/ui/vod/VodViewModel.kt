package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.db.login
import com.matflixtv.app.R

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
)

fun MovieEntity.item() = VodItem(id, Kind.MOVIE, remoteId, name, poster, year, rating, categoryId, streamUrl, providerId)
fun SeriesEntity.item() = VodItem(id, Kind.SERIES, remoteId, name, poster, year, rating, categoryId, null, providerId)

/** In-category matches: null for a blank query (normal view), else [search] of the scope (kind, category or null = all) after a 300 ms pause. */
@OptIn(kotlinx.coroutines.FlowPreview::class, ExperimentalCoroutinesApi::class)
fun vodMatches(query: kotlinx.coroutines.flow.Flow<String>, scope: kotlinx.coroutines.flow.Flow<Pair<Kind, Long?>>,
               version: kotlinx.coroutines.flow.Flow<Long> = flowOf(0L),
               search: suspend (Kind, Long?, String) -> List<VodItem>): kotlinx.coroutines.flow.Flow<List<VodItem>?> =
    combine(query, scope) { q, s -> q to s }
        .debounce { (q, _) -> if (com.matflixtv.app.data.search.queryWords(q).isEmpty()) 0L else 300L }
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

    /** Every progress row of the playlists in use (movies and episodes; small), newest first. Item ids are unique across playlists. */
    val progress: StateFlow<List<ProgressEntity>> = providerId.flatMapLatest { c.db.progressDao().observeShown(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Movies left part-way, and series with an episode in progress or one watched in the last 30 days (the next is due). */
    val continueWatching: StateFlow<List<VodItem>> = combine(progress, kind) { rows, k -> rows to k }
        .mapLatest { (rows, k) -> continueItems(k, rows) }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Celestial Q's Home: one kind's Continue watching, whichever tab was last open. */
    fun continueWatchingOf(k: Kind): kotlinx.coroutines.flow.Flow<List<VodItem>> = progress.mapLatest { continueItems(k, it) }

    private suspend fun continueItems(k: Kind, rows: List<ProgressEntity>): List<VodItem> {
        val recent = System.currentTimeMillis() - 30L * 24 * 3600_000
        return items(k, rows.filter { it.kind == k }.distinctBy { it.itemId } // newest row per movie/series
            .filter { !it.completed || (k == Kind.SERIES && it.updatedAt > recent) }.map { it.itemId }).let(::oncePerTitle)
    }

    /** Automatic library and Trending: genre id → item ids, and the trending ids, for this tab's kind (worked out off the main thread). */
    private data class Auto(val kind: Kind? = null, val genres: Map<Int, List<Long>> = emptyMap(), val trending: List<Long> = emptyList())
    /** The index only once it is for this tab's kind: just after a tab switch it can still be the other tab's. */
    private fun autoFor(k: Kind) = auto.value.takeIf { it.kind == k } ?: Auto()
    private val autoSeen = java.util.concurrent.ConcurrentHashMap<Triple<Long?, Kind, List<Boolean>>, Auto>()
    private val auto: StateFlow<Auto> = combine(providerId, kind, c.settings.settings.map { listOf(it.vodAutoLibrary, it.vodAutoLibraryAll, it.vodTrending, it.tmdbKey.isNotBlank()) }.distinctUntilChanged(),
        // While the library fills, at most once a minute.
        c.autoLibrary.version.sample(60_000).onStart { emit(0) }, c.autoLibrary.trending) { p, k, s, _, tr -> Triple(p, k, s) to tr }
        .transformLatest { (pks, tr) -> val (p, k, s) = pks; val (library, all, trending, hasKey) = s
            if (!hasKey || !(library || trending)) { emit(Auto()); return@transformLatest }
            // Building the index takes seconds on a slow box: the tab's last one shows at once, the fresh one follows.
            autoSeen[pks]?.let { emit(it) }
            emit(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val ids = c.providerRepository.inUse(p, k) // Trending always looks in every playlist in use
                val series = k == Kind.SERIES
                val rows = if (series) c.db.seriesDao().titles(ids) else c.db.movieDao().titles(ids)
                val genres = if (library) genreIndex(if (all) rows else rows.filter { it.providerId == p }, c.db.tmdbTitleDao().all().associateBy { it.key }, series) else emptyMap()
                Auto(k, genres, if (trending) trendingIds(rows, tr[k].orEmpty(), series) else emptyList()).also { autoSeen[pks] = it }
            })
        }.stateIn(viewModelScope, SharingStarted.Eagerly, Auto())

    // Fills the TMDB cache in the background (does nothing without a key, or with both switches off, or while a run goes).
    init { viewModelScope.launch { val s = c.settings.settings.first(); c.autoLibrary.start(c.background, s.tmdbKey, s.vodAutoLibrary, s.vodTrending) } }

    val categories: StateFlow<List<RailCategory>> = combine(providerId, kind) { p, k -> p to k }
        .flatMapLatest { (p, k) ->
            val counts = if (k == Kind.MOVIE) c.db.movieDao().observeCounts(p) else c.db.seriesDao().observeCounts(p)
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
    /** #134: All shows one grid (Settings › Movies & Series › All as one list). */
    val allOneList: StateFlow<Boolean> = c.settings.settings.map { it.vodAllOneList }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private data class GridQuery(val kind: Kind, val category: CategoryEntity?, val allOneList: Boolean, val categories: List<RailCategory>)
    val grid: StateFlow<List<VodItem>> = combine(kind, gridCategory, allOneList, categories) { k, cat, one, cats -> GridQuery(k, cat, one, cats) }
        .flatMapLatest { (k, cat, one, cats) -> if (cat?.id == CONTINUE_ID) continueWatching else kotlinx.coroutines.flow.flow {
            emit(cat?.let { inCategory(k, it.id, GRID_LIMIT) } ?: if (one) inCategories(k, cats.map { it.category.id }.filter { it >= 0 }) else emptyList())
        } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** The in-category search bar's text; [matches] null = no query, show the normal rows/grid. */
    val query = MutableStateFlow("")
    private val searchScope = combine(kind, gridCategory) { k, g -> k to g?.id }
    private val localMatches: StateFlow<List<VodItem>?> = vodMatches(query, searchScope, c.search.version) { k, cat, q ->
        val p = provider.value ?: return@vodMatches emptyList()
        // All searches every playlist in use (this one's matches first); a category, only its own playlist.
        if (cat == null) inUse(k).flatMap { c.search.inCategory(it, k, null, q) }
        else c.search.inCategory(gridCategory.value?.takeIf { it.id == cat }?.providerId ?: p.id, k, cat.takeIf { it >= 0 }, q)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val providersById: StateFlow<Map<Long, ProviderEntity>> = c.db.providerDao().observeAll()
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val mergeSearch: StateFlow<Boolean> = c.settings.settings
        .map { it.mergeIptvStremioSearch }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.data.settings.AppSettings().mergeIptvStremioSearch)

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

    val vodStremioSearch: StateFlow<com.matflixtv.app.ui.search.StremioSearchState> =
        com.matflixtv.app.ui.search.stremioSearchFlow(query, vodStremioProviderKey) { q ->
            val currentKind = kind.value
            c.stremioSearch.search(
                query = q,
                activeProviderId = c.providerRepository.activeProviderId.first(),
                kinds = setOf(currentKind),
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, com.matflixtv.app.ui.search.StremioSearchState.INACTIVE)

    /** Combined search display model for Movies / Series screens (supports merged mode and separate Stremio mode). */
    data class VodSearchDisplay(
        val primary: List<VodItem>,
        val stremioSeparate: List<VodItem> = emptyList(),
        val stremioActive: Boolean = false,
        val stremioLoading: Boolean = false,
        val merged: Boolean = false,
    )

    private data class VodSearchInputs(
        val local: List<VodItem>?,
        val stremio: com.matflixtv.app.ui.search.StremioSearchState,
        val kind: Kind,
        val gridCat: CategoryEntity?,
        val merge: Boolean,
        val providers: Map<Long, ProviderEntity>,
    )

    val searchDisplay: StateFlow<VodSearchDisplay?> = combine(
        combine(localMatches, vodStremioSearch, kind) { l, s, k -> Triple(l, s, k) },
        combine(gridCategory, mergeSearch, providersById) { g, m, p -> Triple(g, m, p) },
    ) { (local, stremio, k), (cat, merge, providers) ->
        VodSearchInputs(local, stremio, k, cat, merge, providers)
    }.map { input ->
        val local = input.local ?: return@map null
        // Preserve explicitly category-scoped search as strictly local-only.
        if (input.gridCat != null) {
            return@map VodSearchDisplay(primary = local, merged = false)
        }
        val types = input.providers.mapValues { it.value.type }
        val names = input.providers.mapValues { it.value.name }
        val remoteForKind = if (input.stremio.active) {
            if (input.kind == Kind.MOVIE) input.stremio.movies.items else input.stremio.series.items
        } else {
            emptyList()
        }
        if (input.merge) {
            val mergedResult = com.matflixtv.app.data.search.mergeUnifiedVodResults(
                localItems = local,
                stremioItems = remoteForKind,
                providerTypes = types,
                providerNames = names,
                imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
            )
            c.unifiedVodSources.registerAll(mergedResult.groupsByKey)
            VodSearchDisplay(
                primary = mergedResult.section.items,
                stremioActive = input.stremio.active,
                stremioLoading = input.stremio.loading,
                merged = true,
            )
        } else {
            val (localStremio, localIptv) = local.partition { types[it.providerId] == ProviderType.STREMIO }
            val separateStremio = combineSeparateStremio(localStremio, remoteForKind)
            VodSearchDisplay(
                primary = localIptv,
                stremioSeparate = separateStremio,
                stremioActive = input.stremio.active || separateStremio.isNotEmpty(),
                stremioLoading = input.stremio.loading,
                merged = false,
            )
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

    fun warmSearch() { viewModelScope.launch { inUse(kind.value).forEach { c.search.warm(it, emptyList(), listOf(kind.value)) } } }

    val focused = MutableStateFlow<VodItem?>(null)
    /** #55: the title opened from the rows/grid, so Back lands on it (the screen is rebuilt after the detail page). */
    data class Reopen(val kind: Kind, val gridId: Long?, val row: Any?, val index: Int, val listIndex: Int, val listOffset: Int)
    var reopen: Reopen? = null
    val details = MutableStateFlow<Map<Pair<Kind, Long>, VodDetail>>(emptyMap())
    /** Per-episode playback sources keyed by `item.detailKey -> (season, episode) -> UnifiedEpisodeSources`. */
    val episodeSources = MutableStateFlow<Map<Pair<Kind, Long>, Map<Pair<Int, Int>, com.matflixtv.app.data.search.UnifiedEpisodeSources>>>(emptyMap())
    /** Add-ons › TMDB: scores by [detailKey], looked up when a detail page opens. */
    val tmdb = MutableStateFlow<Map<Pair<Kind, Long>, Double>>(emptyMap())
    /** Maps transient negative detailKeys (unimported remote Stremio search hits) to their on-demand Room row id. */
    val resolvedIds = MutableStateFlow<Map<Pair<Kind, Long>, Long>>(emptyMap())
    private val persistMutex = Mutex()

    /** Entry in the unified Choose Source selector on [VodDetailScreen]. */
    data class UnifiedPlayOption(
        val label: String,
        val url: String,
        val sourceProviderId: Long,
        /** True when selecting this option opens the Stremio add-on stream chooser for [url]. */
        val isStremioBrowser: Boolean = false,
    )

    fun unifiedGroupFor(item: VodItem): com.matflixtv.app.data.search.UnifiedVodGroup? =
        c.unifiedVodSources.get(item)

    fun hasUnifiedSourcesForMovie(item: VodItem): Boolean {
        val g = unifiedGroupFor(item) ?: return false
        return g.hasIptv && (g.iptvSources.size > 1 || g.stremioSources.isNotEmpty())
    }

    fun hasUnifiedSourcesForEpisode(item: VodItem, ep: Episode): Boolean {
        val epSrc = episodeSources.value[item.detailKey]?.get(ep.season to ep.number) ?: return false
        return epSrc.hasIptv && (epSrc.iptvChoices.size > 1 || epSrc.stremioChoice != null)
    }

    fun unifiedMovieOptions(item: VodItem): List<UnifiedPlayOption> {
        val group = unifiedGroupFor(item) ?: return emptyList()
        if (!group.hasIptv) return emptyList()
        val iptv = group.iptvSources.filter { !it.item.streamUrl.isNullOrBlank() }
        val stremio = group.stremioSources.firstOrNull { !it.item.streamUrl.isNullOrBlank() }
        if (iptv.size + (if (stremio != null) 1 else 0) <= 1) return emptyList()
        val options = mutableListOf<UnifiedPlayOption>()
        for (opt in iptv) {
            options += UnifiedPlayOption(
                label = formatMatflixOptionLabel(opt.variantLabel, opt.providerName, opt.item.name, iptv.size, iptv.count { it.variantLabel == opt.variantLabel }, iptv.map { it.item.providerId }.distinct().size > 1),
                url = opt.item.streamUrl!!,
                sourceProviderId = opt.item.providerId,
                isStremioBrowser = false,
            )
        }
        if (stremio != null) {
            options += UnifiedPlayOption(
                label = app.getString(R.string.vod_source_stremio_browse),
                url = stremio.item.streamUrl!!,
                sourceProviderId = stremio.item.providerId,
                isStremioBrowser = true,
            )
        }
        return options
    }

    fun unifiedEpisodeOptions(item: VodItem, ep: Episode): List<UnifiedPlayOption> {
        val epSrc = episodeSources.value[item.detailKey]?.get(ep.season to ep.number) ?: return emptyList()
        val iptv = epSrc.iptvChoices
        val stremio = epSrc.stremioChoice
        if (iptv.isEmpty()) return emptyList()
        if (iptv.size + (if (stremio != null) 1 else 0) <= 1) return emptyList()
        val options = mutableListOf<UnifiedPlayOption>()
        val multipleProviders = iptv.map { it.sourceItem.providerId }.distinct().size > 1
        for (choice in iptv) {
            options += UnifiedPlayOption(
                label = formatMatflixOptionLabel(choice.variantLabel, choice.providerName, choice.sourceItem.name, iptv.size, iptv.count { it.variantLabel == choice.variantLabel }, multipleProviders),
                url = choice.episode.streamUrl,
                sourceProviderId = choice.sourceItem.providerId,
                isStremioBrowser = false,
            )
        }
        if (stremio != null) {
            options += UnifiedPlayOption(
                label = app.getString(R.string.vod_source_stremio_browse),
                url = stremio.episode.streamUrl,
                sourceProviderId = stremio.sourceItem.providerId,
                isStremioBrowser = true,
            )
        }
        return options
    }

    private fun formatMatflixOptionLabel(
        variantLabel: String?,
        providerName: String?,
        rawName: String,
        totalIptv: Int,
        sameLabelCount: Int,
        multipleProviders: Boolean,
    ): String {
        if (totalIptv <= 1) return app.getString(R.string.vod_source_matflixtv)
        val suffix = when {
            !variantLabel.isNullOrBlank() && sameLabelCount == 1 -> variantLabel
            !variantLabel.isNullOrBlank() && multipleProviders && !providerName.isNullOrBlank() -> "$variantLabel ($providerName)"
            multipleProviders && !providerName.isNullOrBlank() -> providerName
            !variantLabel.isNullOrBlank() -> "$variantLabel · ${rawName.trim()}"
            else -> rawName.trim()
        }
        return app.getString(R.string.vod_source_matflixtv_variant, suffix)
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
        // Non-sensitive diagnostic summary whenever active provider, kind, category visibility, or display counts change.
        viewModelScope.launch {
            data class VodDiag(val providerId: Long, val kind: Kind, val totalCats: Int, val visibleCats: Int, val hiddenCats: Int, val visibleItems: Int, val totalItems: Int)
            combine(providerId, kind) { p, k -> p to k }
                .flatMapLatest { (p, k) ->
                    val counts = if (k == Kind.MOVIE) c.db.movieDao().observeCounts(p) else c.db.seriesDao().observeCounts(p)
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
    }

    suspend fun inCategory(categoryId: Long, limit: Int = ROW_LIMIT): List<VodItem> =
        inCategory(kind.value, categoryId, limit)

    suspend fun inCategory(k: Kind, categoryId: Long, limit: Int = ROW_LIMIT): List<VodItem> {
        if (categoryId == CONTINUE_ID) return continueWatching.value.take(limit)
        if (categoryId == TRENDING_ID) return items(k, autoFor(k).trending.take(limit))
        if (categoryId <= GENRE_BASE) return items(k, autoFor(k).genres[(GENRE_BASE - categoryId).toInt()].orEmpty().take(limit))
        if (categoryId == RECENT_ID) return inCategories(k, categories.value.map { it.category.id }.filter { it >= 0 }, minOf(limit, GRID_LIMIT), "ADDED")
        val sort = c.settings.settings.first().vodSort.name // Settings › Movies & Series › Sort by
        return if (k == Kind.MOVIE) c.db.movieDao().inCategory(categoryId, limit, sort).map { it.item() }
        else c.db.seriesDao().inCategory(categoryId, limit, sort).map { it.item() }
    }

    // shortcut: All as one list covers this playlist only (the rows view adds the other playlists in use); widen if asked.
    private suspend fun inCategories(k: Kind, ids: List<Long>, limit: Int = GRID_LIMIT, sort: String? = null): List<VodItem> {
        if (ids.isEmpty()) return emptyList()
        val by = sort ?: c.settings.settings.first().vodSort.name
        return if (k == Kind.MOVIE) c.db.movieDao().inCategories(ids, limit, by).map { it.item() }
        else c.db.seriesDao().inCategories(ids, limit, by).map { it.item() }
    }

    private suspend fun items(k: Kind, ids: List<Long>): List<VodItem> {
        if (ids.isEmpty()) return emptyList()
        val byId = if (k == Kind.MOVIE) c.db.movieDao().byIds(ids).associate { it.id to it.item() }
        else c.db.seriesDao().byIds(ids).associate { it.id to it.item() }
        return ids.mapNotNull { byId[it] }
    }

    /** Loads plot/backdrop/episodes once per item; failures are logged and leave the hero without them. */
    fun loadDetail(item: VodItem) {
        val group = unifiedGroupFor(item)
        val needsUnifiedSeriesMerge = item.kind == Kind.SERIES &&
            group != null &&
            (group.iptvSources.size > 1 || group.stremioSources.isNotEmpty()) &&
            !episodeSources.value.containsKey(item.detailKey)
        if (details.value.containsKey(item.detailKey) && !needsUnifiedSeriesMerge) return
        viewModelScope.launch {
            val p = providerOf(item) ?: return@launch
            // M3U has no movie details, and asking would download and hold the whole playlist; Stalker has no detail call.
            if (item.kind == Kind.MOVIE && p.type != ProviderType.XTREAM && !p.type.mediaServer) return@launch
            val primaryDetail = details.value[item.detailKey] ?: runCatching {
                if (item.kind == Kind.MOVIE) source(p).movieDetail(item.remoteId).let {
                    VodDetail(it.backdrop, it.plot, it.genre, it.director, it.cast, it.durationSecs, height = it.height)
                } else source(p).seriesDetail(item.remoteId).let {
                    VodDetail(it.backdrop, it.plot, it.genre, null, null, null, it.episodes)
                }
            }.onFailure { Log.w("MatflixVod", "Detail failed for ${item.name}", it) }.getOrNull()

            if (primaryDetail != null) {
                storeDetail(item, primaryDetail)
            }

            if (item.kind == Kind.SERIES && group != null && (group.iptvSources.size > 1 || group.stremioSources.isNotEmpty())) {
                mergeUnifiedSeriesDetail(item, group, primaryDetail)
            }
        }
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
        primaryDetail: VodDetail?,
    ) {
        val iptvEpisodeSets = mutableListOf<Pair<com.matflixtv.app.data.search.UnifiedSourceOption, List<Episode>>>()
        for (opt in group.iptvSources) {
            val eps = if (opt.item.providerId == item.providerId && opt.item.remoteId == item.remoteId && primaryDetail != null) {
                primaryDetail.episodes
            } else {
                val optProvider = providerOf(opt.item) ?: continue
                runCatching { source(optProvider).seriesDetail(opt.item.remoteId).episodes }
                    .onFailure { Log.w("MatflixVod", "Secondary IPTV series detail failed for ${opt.item.name}", it) }
                    .getOrNull()
                    .orEmpty()
            }
            if (eps.isNotEmpty()) iptvEpisodeSets += opt to eps
        }

        var stremioMeta: com.matflixtv.app.data.model.SeriesDetail? = null
        val stremioOpt = group.stremioSources.firstOrNull()
        val stremioPair = if (stremioOpt != null) {
            val stProvider = providerOf(stremioOpt.item)
            val sd = if (stProvider != null) {
                runCatching { source(stProvider).seriesDetail(stremioOpt.item.remoteId) }
                    .onFailure { Log.w("MatflixVod", "Linked Stremio series detail failed for ${stremioOpt.item.name}", it) }
                    .getOrNull()
            } else null
            stremioMeta = sd
            sd?.episodes?.takeIf { it.isNotEmpty() }?.let { stremioOpt.item to it }
        } else null

        val merged = com.matflixtv.app.data.search.mergeSeriesEpisodes(iptvEpisodeSets, stremioPair)
        val base = primaryDetail ?: VodDetail(
            backdrop = stremioMeta?.backdrop,
            plot = stremioMeta?.plot,
            genre = stremioMeta?.genre,
            director = null,
            cast = null,
            durationSecs = null,
            episodes = emptyList(),
        )
        val enriched = base.copy(
            backdrop = base.backdrop?.takeIf { it.isNotBlank() } ?: stremioMeta?.backdrop,
            plot = base.plot?.takeIf { it.isNotBlank() } ?: stremioMeta?.plot,
            genre = base.genre?.takeIf { it.isNotBlank() } ?: stremioMeta?.genre,
            episodes = if (merged.episodes.isNotEmpty()) merged.episodes else base.episodes,
        )
        storeDetail(item, enriched)
        val resolved = resolvedIds.value[item.detailKey]
        episodeSources.value = buildMap {
            putAll(episodeSources.value)
            put(item.detailKey, merged.sourcesByEpisode)
            if (resolved != null) put(item.kind to resolved, merged.sourcesByEpisode)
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
    private var introJob: kotlinx.coroutines.Job? = null
    /** The episode started last: its link, series and remoteId. */
    private var playing: Triple<String, VodItem, String>? = null

    /** #71: the episode at [url] ended: starts the one after it and returns (series, episode); null = off, the last one, or not an episode. */
    /** [pressed]: the Next episode button, which works with Auto-play off too. */
    fun playNext(url: String, pressed: Boolean = false): Pair<VodItem, com.matflixtv.app.data.model.Episode>? {
        if (!pressed && (!autoplayNext.value || url == stayedOn)) return null
        val (_, item, id) = playing?.takeIf { it.first == url } ?: return null
        val next = nextAfter(url) ?: return null
        stayedOn = null
        c.watchProgress.save() // the one that ended counts as watched before the player moves on
        play(next.streamUrl, item, next.remoteId)
        return item to next
    }

    /** The episode after the one playing from [url]; null = the last one, or not an episode. */
    fun nextAfter(url: String?): com.matflixtv.app.data.model.Episode? = playing?.takeIf { it.first == url }
        ?.let { (_, item, id) -> com.matflixtv.app.player.episodeAfter(details.value[item.detailKey]?.episodes.orEmpty(), id) }

    /** Back on the Next episode button: this episode ends without starting the next. */
    fun stayOn(url: String) { stayedOn = url }
    private var stayedOn: String? = null

    val autoplayNext = c.settings.settings.map { it.autoplayNext }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Plays [url] from [startMs]; for [item] (the movie, or the series [episode] belongs to: its remoteId) remembers
     * the picture height once known, and where it's left (see WatchProgress). [external]: the title, to open it in another
     * player app instead (its position isn't known afterwards, so nothing is remembered).
     * [sourceProviderId]: optional override when playing an alternative unified source (e.g. Stremio or another IPTV variant),
     * while keeping watch progress and Continue Watching anchored to [item].
     */
    fun play(
        url: String,
        item: VodItem? = null,
        episode: String = "",
        startMs: Long = 0,
        external: String? = null,
        sourceProviderId: Long? = null,
    ) {
        viewModelScope.launch {
            val isStremioUrl = url.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)
            val p = sourceProviderId?.let { c.db.providerDao().get(it) }
                ?: (if (isStremioUrl) resolveStremioProviderFor(item) else null)
                ?: item?.let { providerOf(it) }
                ?: provider.value
            // Parental controls: a locked category's titles need the PIN. shortcut: no VOD age ratings (list APIs carry none), add them if a provider field proves reliable.
            val cat = item?.categoryId
            if (cat != null) {
                val locked = c.settings.settings.first().let { s -> s.parentalOn && s.parentalLocked(c.db.categoryDao().get(cat)?.parentalLock == true, null) }
                if (!c.parental.allow(locked, "v${item.kind}${item.id}", Long.MAX_VALUE, ask = true)) return@launch
            }
            val real = if (isStremioUrl && p != null) {
                runCatching { (source(p) as? com.matflixtv.app.data.source.StremioSource)?.stream(url) }.getOrNull()
                    ?: return@launch run { android.widget.Toast.makeText(app, R.string.vod_stremio_no_stream, android.widget.Toast.LENGTH_LONG).show() }
            } else url
            if (external != null) {
                val link = if (com.matflixtv.app.data.source.isStalkerLink(real)) runCatching { c.stalkerLinks.resolve(real) }.getOrNull() else real
                val opened = link != null && com.matflixtv.app.player.canOpenExternally(link) &&
                    com.matflixtv.app.player.openExternally(app, com.matflixtv.app.data.source.streamRequest(link, p?.userAgent, p?.login()), external, startMs)
                if (!opened) android.widget.Toast.makeText(app, R.string.vod_external_none, android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            // #47: Plex keeps sidecar subtitles as separate streams; a failed lookup just plays without them.
            val subs = if (p?.type == com.matflixtv.app.data.db.ProviderType.PLEX && item != null)
                runCatching { source(p).subtitles(episode.ifEmpty { item.remoteId }) }.getOrDefault(emptyList()) else emptyList()
            val persistedItem = item?.let { ensurePersisted(it) }
            startPlay(p, real, persistedItem, episode, startMs, subs + onlineSubs(persistedItem, episode))
        }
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

    /** #41: (label, direct link) for each source the Stremio add-ons have for [url]; empty for other playlists or none. */
    suspend fun sourceChoices(url: String, item: VodItem, sourceProviderId: Long? = null): List<Pair<String, String>> {
        if (!url.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)) return emptyList()
        val p = sourceProviderId?.let { c.db.providerDao().get(it) }
            ?: resolveStremioProviderFor(item)
            ?: providerOf(item)
            ?: provider.value
            ?: return emptyList()
        return runCatching { (source(p) as? com.matflixtv.app.data.source.StremioSource)?.streams(url) }.getOrNull().orEmpty()
    }

    val parentalOn: StateFlow<Boolean> = c.settings.settings.map { it.parentalOn }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    /** Empty = the provider's name again. */
    fun renameCategory(cat: CategoryEntity, name: String) { viewModelScope.launch { c.db.categoryDao().setCustomName(cat.id, name.trim().ifEmpty { null }) } }

    /** Hold OK on a category in the rail › Enable / Disable Parental Lock; unlocking takes the PIN. */
    fun setParentalLock(cat: CategoryEntity, on: Boolean) {
        viewModelScope.launch { if (on || c.parental.askPin()) c.db.categoryDao().setParentalLock(cat.id, on) }
    }

    private fun startPlay(p: ProviderEntity?, url: String, item: VodItem?, episode: String, startMs: Long,
                          subs: List<com.matflixtv.app.data.source.SideSubtitle> = emptyList()) {
        player.play(url, p?.userAgent, p?.login(), vod = true, startMs = startMs, subtitles = subs,
            parallel = p?.type == com.matflixtv.app.data.db.ProviderType.PLEX || p?.type == com.matflixtv.app.data.db.ProviderType.JELLYFIN || p?.type == com.matflixtv.app.data.db.ProviderType.EMBY)
        learn?.cancel()
        introJob?.cancel()
        intro.value = null
        if (p?.type?.mediaServer == true && item?.kind == Kind.SERIES && episode.isNotEmpty()) introJob = viewModelScope.launch {
            runCatching { source(p).intro(episode) }.onFailure { Log.i("MatflixVod", "No intro markers: $it") }.getOrNull()?.let { intro.value = url to it }
        }
        stayedOn = null
        playing = item?.takeIf { it.kind == Kind.SERIES }?.let { Triple(url, it, episode) }
        if (item == null) return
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
    }
}
