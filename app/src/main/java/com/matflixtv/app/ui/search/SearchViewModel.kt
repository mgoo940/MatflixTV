package com.matflixtv.app.ui.search

import com.matflixtv.app.data.model.Kind
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.search.STREMIO_SEARCH_DEBOUNCE_MS
import com.matflixtv.app.data.search.STREMIO_SEARCH_MIN_CHARS
import com.matflixtv.app.data.search.SearchResults
import com.matflixtv.app.data.search.GuideHit
import com.matflixtv.app.data.search.Section
import com.matflixtv.app.data.search.StremioSearchResults
import com.matflixtv.app.data.search.activeStremioProviders
import com.matflixtv.app.data.search.queryWords
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.LogoKind
import com.matflixtv.app.ui.vod.VodItem

/** Typing debounce for local global-search sections (Channels, Movies, Series). */
const val GLOBAL_SEARCH_DEBOUNCE_MS = 250L

/** Slightly staggered typing debounce for EPG/Catch-Up so local catalogue hydration wins SQLite/CPU first. */
const val GLOBAL_EPG_SEARCH_DEBOUNCE_MS = 350L

/**
 * Per-section progressive search state tagged with [query] so stale results from an earlier query
 * can never render or merge with a newer query.
 */
data class SearchSectionState<T>(
    val query: String,
    val loading: Boolean,
    val data: T? = null,
)

/**
 * Results after a 300 ms typing pause; a newer query cancels the running one immediately (debounce
 * runs inside [mapLatest] so in-flight work aborts on the next keystroke). Blank = null at once, no search.
 * A [version] change (catalogue write: hide, rename, sync) re-runs the same query so shown results never go stale.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
fun <T> searchFlow(query: Flow<String>, version: Flow<Long> = flowOf(0L), search: suspend (String) -> T): Flow<T?> =
    combine(query.distinctUntilChanged(), version.distinctUntilChanged()) { q, v -> q to v }
        .distinctUntilChanged()
        .mapLatest { (q, _) ->
            if (queryWords(q).isEmpty()) {
                null
            } else {
                delay(300L)
                search(q)
            }
        }

/**
 * Progressive, debounced, immediately-cancellable per-section search flow:
 * - Emits `null` immediately when [query] has no searchable words (clears all results at once).
 * - Immediately emits `SearchSectionState(query = q, loading = true, data = null)` on a new query so
 *   any previous query's results are cleared at once and loading feedback appears immediately.
 * - Cancels any in-flight search immediately via [transformLatest] on the next keystroke or clear.
 * - Re-runs automatically when [version] changes (catalogue writes).
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun <T> progressiveSearchFlow(
    query: Flow<String>,
    version: Flow<Long> = flowOf(0L),
    debounceMs: Long = GLOBAL_SEARCH_DEBOUNCE_MS,
    search: suspend (String) -> T,
): Flow<SearchSectionState<T>?> =
    combine(query.distinctUntilChanged(), version.distinctUntilChanged()) { q, v -> q to v }
        .distinctUntilChanged()
        .transformLatest { (q, _) ->
            if (queryWords(q).isEmpty()) {
                emit(null)
                return@transformLatest
            }
            emit(SearchSectionState(query = q, loading = true, data = null))
            if (debounceMs > 0L) delay(debounceMs)
            val found = search(q)
            emit(SearchSectionState(query = q, loading = false, data = found))
        }

/** Live remote Stremio search UI state; [active] is false when Stremio is disabled/unlinked or the query is too short. */
data class StremioSearchState(
    val active: Boolean = false,
    val loading: Boolean = false,
    val movies: Section<VodItem> = Section(emptyList(), 0),
    val series: Section<VodItem> = Section(emptyList(), 0),
    val query: String = "",
) {
    companion object {
        val INACTIVE = StremioSearchState()
    }
}

/**
 * Asynchronous, debounced Stremio search flow:
 * - Emits [StremioSearchState.INACTIVE] immediately when Stremio is unavailable or trimmed query < [minChars].
 * - Waits [debounceMs] before issuing a remote search.
 * - Cancels any in-flight request via [flatMapLatest] when the query or Stremio account status changes.
 * - Isolates non-cancellation errors so local search remains unaffected.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
fun stremioSearchFlow(
    query: Flow<String>,
    providerKey: Flow<String?>,
    debounceMs: Long = STREMIO_SEARCH_DEBOUNCE_MS,
    minChars: Int = STREMIO_SEARCH_MIN_CHARS,
    search: suspend (String) -> StremioSearchResults,
): Flow<StremioSearchState> =
    combine(query.map { it.trim() }.distinctUntilChanged(), providerKey.distinctUntilChanged()) { q, key -> q to key }
        .distinctUntilChanged()
        .flatMapLatest { (q, key) ->
            if (key == null || q.length < minChars) {
                flowOf(StremioSearchState.INACTIVE)
            } else {
                flow {
                    if (debounceMs > 0L) delay(debounceMs)
                    emit(StremioSearchState(active = true, loading = true, query = q))
                    val found = try {
                        search(q)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        StremioSearchResults.EMPTY
                    }
                    emit(StremioSearchState(active = true, loading = false, movies = found.movies, series = found.series, query = q))
                }
            }
        }

data class GuideResults(val today: Section<GuideHit>, val later: Section<GuideHit>) {
    companion object { val EMPTY = GuideResults(Section(emptyList(), 0), Section(emptyList(), 0)) }
}

/** [hits] (soonest first) split at the end of [now]'s day, at most [cap] shown in each. */
fun guideResults(hits: List<GuideHit>, now: Long, cap: Int = 50): GuideResults {
    val midnight = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault()).toLocalDate().plusDays(1)
        .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    val (today, later) = hits.partition { it.p.start < midnight }
    return GuideResults(Section(today.take(cap), today.size), Section(later.take(cap), later.size))
}

/** Per-kind (Movie or Series) display state so Movies and Series merge independently as each finishes. */
data class GlobalVodKindDisplay(
    val primary: Section<VodItem> = Section(emptyList(), 0),
    val stremioSeparate: Section<VodItem> = Section(emptyList(), 0),
    val localLoading: Boolean = false,
    val stremioActive: Boolean = false,
    val stremioLoading: Boolean = false,
    val merged: Boolean = true,
    val showSeparateStremio: Boolean = false,
    val query: String = "",
)

/**
 * Pure per-kind combiner for Global Search VOD sections (Movies or Series independently):
 * - Never blocks local results on pending remote Stremio hits.
 * - Ignores stale Stremio hits whose [StremioSearchState.query] does not match the active trimmed query.
 * - Preserves unified merging (Matflix TV priority, zero duplicate cards, source registry registration)
 *   and separate Stremio sections when merging is disabled.
 */
internal fun buildGlobalVodKindDisplay(
    localState: SearchSectionState<Section<VodItem>>?,
    stremioActive: Boolean,
    stremioLoading: Boolean,
    stremioQuery: String,
    stremioSection: Section<VodItem>,
    stremioAvailable: Boolean,
    merge: Boolean,
    providers: Map<Long, com.matflixtv.app.data.db.ProviderEntity>,
    imdbLookup: (VodItem) -> String? = { null },
): Pair<GlobalVodKindDisplay, Map<Pair<Kind, Long>, com.matflixtv.app.data.search.UnifiedVodGroup>> {
    if (localState == null) {
        return GlobalVodKindDisplay(merged = merge) to emptyMap()
    }
    val trimmedQuery = localState.query.trim()
    val stremioEligible = stremioAvailable && trimmedQuery.length >= STREMIO_SEARCH_MIN_CHARS
    val stremioMatchesQuery = stremioActive && stremioQuery.equals(trimmedQuery, ignoreCase = true)
    val stremioLoadingNow = stremioEligible && (!stremioMatchesQuery || stremioLoading)
    val remoteSection = if (stremioMatchesQuery) stremioSection else Section(emptyList(), 0)
    val localSection = localState.data ?: Section(emptyList(), 0)

    if (localState.loading) {
        return GlobalVodKindDisplay(
            localLoading = true,
            stremioActive = stremioEligible,
            stremioLoading = stremioLoadingNow,
            merged = merge,
            showSeparateStremio = !merge && stremioEligible,
            query = localState.query,
        ) to emptyMap()
    }

    if (merge) {
        val mergedResult = com.matflixtv.app.data.search.mergeUnifiedVodResults(
            localItems = localSection.items,
            stremioItems = remoteSection.items,
            providers = providers,
            imdbLookup = imdbLookup,
        )
        return GlobalVodKindDisplay(
            primary = mergedResult.section,
            localLoading = false,
            stremioActive = stremioEligible || stremioMatchesQuery,
            stremioLoading = stremioLoadingNow,
            merged = true,
            showSeparateStremio = false,
            query = localState.query,
        ) to mergedResult.groupsByKey
    }

    val (localStremio, localIptv) = localSection.items.partition {
        providers[it.providerId]?.type == com.matflixtv.app.data.db.ProviderType.STREMIO
    }
    val groupedLocal = com.matflixtv.app.data.search.mergeUnifiedVodResults(
        localItems = localIptv,
        stremioItems = emptyList(),
        providers = providers,
        imdbLookup = imdbLookup,
    )
    val combinedStremio = combineSeparateStremioItems(localStremio, remoteSection.items)
    val collapsedDuplicates = (localIptv.size - groupedLocal.section.items.size).coerceAtLeast(0)
    val iptvTotal = maxOf(groupedLocal.section.items.size, localSection.total - localStremio.size - collapsedDuplicates)
    val stremioTotal = maxOf(combinedStremio.size, remoteSection.total)
    return GlobalVodKindDisplay(
        primary = Section(groupedLocal.section.items, iptvTotal),
        stremioSeparate = Section(combinedStremio, stremioTotal),
        localLoading = false,
        stremioActive = stremioEligible || stremioMatchesQuery || combinedStremio.isNotEmpty(),
        stremioLoading = stremioLoadingNow,
        merged = false,
        showSeparateStremio = stremioEligible || stremioMatchesQuery || combinedStremio.isNotEmpty(),
        query = localState.query,
    ) to groupedLocal.groupsByKey
}

internal fun combineSeparateStremioItems(local: List<VodItem>, remote: List<VodItem>): List<VodItem> {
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

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    private val settingsState: StateFlow<AppSettings> = c.settings.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    private val activeProviderId: StateFlow<Long?> = c.providerRepository.activeProviderId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** #222: playlist names, for the line under a movie or series when the results come from more than one playlist. */
    val playlistNames: StateFlow<Map<Long, String>> = c.db.providerDao().observeAll().map { l -> l.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** #222: more than one playlist in use, so each result says which it's from (user, 18 Dec: always, not only when results mix). */
    val manyVod: StateFlow<Boolean> = c.providerRepository.activeProviderId.combine(c.db.providerDao().observeAll()) { p, _ -> p }
        .mapLatest { p -> p != null && Kind.entries.flatMap { k -> c.providerRepository.inUse(p, k) }.distinct().size > 1 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Observed, so tiles follow an edit of Channel name clean-up while this (activity-long) VM lives.
    val strip: StateFlow<List<String>> = c.providerRepository.activeProviderId
        .flatMapLatest { p -> p?.let { c.db.providerDao().observe(it) } ?: flowOf(null) }
        .combine(c.settings.settings.map { it.removeNameSymbols to it.capitaliseNames }.distinctUntilChanged()) { p, (sym, caps) ->
            com.matflixtv.app.data.catalogue.channelStrip(p?.nameStrip, sym, caps)
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val query = MutableStateFlow("")

    private suspend fun resolveActiveProviderId(): Long? =
        activeProviderId.value ?: c.providerRepository.activeProviderId.first()

    /** Independent progressive live-channel search (never blocked by Movies, Series, EPG, or Stremio). */
    val channelsState: StateFlow<SearchSectionState<Section<ChannelEntity>>?> =
        progressiveSearchFlow(query, c.search.version, debounceMs = GLOBAL_SEARCH_DEBOUNCE_MS) { q ->
            val p = resolveActiveProviderId() ?: return@progressiveSearchFlow Section(emptyList(), 0)
            val ids = c.providerRepository.inUse(p, Kind.LIVE)
            c.search.searchChannels(ids, strip.value, q)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Independent progressive local Movies search (reuses SearchRepository.inCategoryPage & vodQueryCache). */
    val localMoviesState: StateFlow<SearchSectionState<Section<VodItem>>?> =
        progressiveSearchFlow(query, c.search.version, debounceMs = GLOBAL_SEARCH_DEBOUNCE_MS) { q ->
            val p = resolveActiveProviderId() ?: return@progressiveSearchFlow Section(emptyList(), 0)
            val ids = c.providerRepository.inUse(p, Kind.MOVIE)
            c.search.searchVod(ids, Kind.MOVIE, q)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Independent progressive local Series search (reuses SearchRepository.inCategoryPage & vodQueryCache). */
    val localSeriesState: StateFlow<SearchSectionState<Section<VodItem>>?> =
        progressiveSearchFlow(query, c.search.version, debounceMs = GLOBAL_SEARCH_DEBOUNCE_MS) { q ->
            val p = resolveActiveProviderId() ?: return@progressiveSearchFlow Section(emptyList(), 0)
            val ids = c.providerRepository.inUse(p, Kind.SERIES)
            c.search.searchVod(ids, Kind.SERIES, q)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Combined progressive snapshot of local sections; null = nothing searched. */
    val results: StateFlow<SearchResults?> = combine(channelsState, localMoviesState, localSeriesState) { ch, mv, se ->
        if (ch == null && mv == null && se == null) {
            null
        } else {
            SearchResults(
                channels = ch?.data ?: Section(emptyList(), 0),
                movies = mv?.data ?: Section(emptyList(), 0),
                series = se?.data ?: Section(emptyList(), 0),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Fingerprint of linked & enabled Stremio providers; null when Stremio is disconnected or disabled. */
    private val stremioProviderKey: StateFlow<String?> = combine(
        c.providerRepository.activeProviderId,
        c.db.providerDao().observeAll(),
    ) { activeId, providers ->
        val linked = activeStremioProviders(providers, activeId)
        if (linked.isEmpty()) {
            c.stremioSearch.clearCache()
            null
        } else {
            linked.joinToString("|") { "${it.id}:${it.contentOff}:${it.password.hashCode()}" }
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** True when at least one linked, enabled Stremio provider can answer remote searches. */
    val stremioAvailable: StateFlow<Boolean> = stremioProviderKey
        .map { it != null }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Live remote Stremio catalogue results (Cinemeta + compatible search add-ons), isolated from local results. */
    val stremio: StateFlow<StremioSearchState> = stremioSearchFlow(query, stremioProviderKey) { q ->
        c.stremioSearch.search(q, resolveActiveProviderId())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, StremioSearchState.INACTIVE)

    /** Settings › Movies & Series › Merge IPTV & Stremio Search Results (default true). */
    val mergeSearch: StateFlow<Boolean> = c.settings.settings
        .map { it.mergeIptvStremioSearch }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings().mergeIptvStremioSearch)

    private val providersById: StateFlow<Map<Long, com.matflixtv.app.data.db.ProviderEntity>> = c.db.providerDao().observeAll()
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private data class StremioKindSlice(
        val active: Boolean,
        val loading: Boolean,
        val query: String,
        val section: Section<VodItem>,
    )

    private data class VodKindInput(
        val local: SearchSectionState<Section<VodItem>>?,
        val stremio: StremioKindSlice,
        val stremioAvailable: Boolean,
        val merge: Boolean,
        val providers: Map<Long, com.matflixtv.app.data.db.ProviderEntity>,
    )

    private val stremioMoviesSlice: Flow<StremioKindSlice> = stremio
        .map { StremioKindSlice(it.active, it.loading, it.query, it.movies) }
        .distinctUntilChanged()

    private val stremioSeriesSlice: Flow<StremioKindSlice> = stremio
        .map { StremioKindSlice(it.active, it.loading, it.query, it.series) }
        .distinctUntilChanged()

    /** Independent Movies display flow — updates as soon as local Movies finish, then merges Stremio Movies if enabled. */
    val movieDisplay: StateFlow<GlobalVodKindDisplay> = combine(
        localMoviesState,
        stremioMoviesSlice,
        stremioAvailable,
        mergeSearch,
        providersById,
    ) { local, stSlice, avail, merge, providers ->
        VodKindInput(local, stSlice, avail, merge, providers)
    }.mapLatest { input ->
        withContext(Dispatchers.Default) {
            val sig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(input.merge, input.providers.values)
            c.unifiedVodSources.invalidateForConfig(sig)
            val (display, groups) = buildGlobalVodKindDisplay(
                localState = input.local,
                stremioActive = input.stremio.active,
                stremioLoading = input.stremio.loading,
                stremioQuery = input.stremio.query,
                stremioSection = input.stremio.section,
                stremioAvailable = input.stremioAvailable,
                merge = input.merge,
                providers = input.providers,
                imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
            )
            ensureActive()
            if (groups.isNotEmpty()) {
                c.unifiedVodSources.registerAll(groups, configSignature = sig)
            }
            display
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, GlobalVodKindDisplay())

    /** Independent Series display flow — updates as soon as local Series finish, then merges Stremio Series if enabled. */
    val seriesDisplay: StateFlow<GlobalVodKindDisplay> = combine(
        localSeriesState,
        stremioSeriesSlice,
        stremioAvailable,
        mergeSearch,
        providersById,
    ) { local, stSlice, avail, merge, providers ->
        VodKindInput(local, stSlice, avail, merge, providers)
    }.mapLatest { input ->
        withContext(Dispatchers.Default) {
            val sig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(input.merge, input.providers.values)
            c.unifiedVodSources.invalidateForConfig(sig)
            val (display, groups) = buildGlobalVodKindDisplay(
                localState = input.local,
                stremioActive = input.stremio.active,
                stremioLoading = input.stremio.loading,
                stremioQuery = input.stremio.query,
                stremioSection = input.stremio.section,
                stremioAvailable = input.stremioAvailable,
                merge = input.merge,
                providers = input.providers,
                imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
            )
            ensureActive()
            if (groups.isNotEmpty()) {
                c.unifiedVodSources.registerAll(groups, configSignature = sig)
            }
            display
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, GlobalVodKindDisplay())

    /**
     * Effective Movies/Series sections for Global Search.
     * - When [mergeSearch] is enabled: merges IPTV and Stremio results into [movies] and [series]
     *   (prioritising IPTV, preserving playlist titles, deduplicating IPTV variants, and registering
     *   unified playback sources), leaving [stremioMovies] and [stremioSeries] empty.
     * - When [mergeSearch] is disabled: keeps IPTV/local results in [movies]/[series] and Stremio
     *   results in separate [stremioMovies]/[stremioSeries] sections.
     */
    data class VodDisplaySections(
        val movies: Section<VodItem> = Section(emptyList(), 0),
        val series: Section<VodItem> = Section(emptyList(), 0),
        val stremioMovies: Section<VodItem> = Section(emptyList(), 0),
        val stremioSeries: Section<VodItem> = Section(emptyList(), 0),
        val merged: Boolean = true,
        val showSeparateStremio: Boolean = false,
    )

    val vodDisplay: StateFlow<VodDisplaySections> = combine(movieDisplay, seriesDisplay) { mv, se ->
        VodDisplaySections(
            movies = mv.primary,
            series = se.primary,
            stremioMovies = mv.stremioSeparate,
            stremioSeries = se.stremioSeparate,
            merged = mv.merged && se.merged,
            showSeparateStremio = mv.showSeparateStremio || se.showSeparateStremio,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, VodDisplaySections())

    /** Progressive Guide (EPG) search state, independent of local Channels/Movies/Series. */
    val guideState: StateFlow<SearchSectionState<GuideResults>?> =
        progressiveSearchFlow(query, c.search.version, debounceMs = GLOBAL_EPG_SEARCH_DEBOUNCE_MS) { q ->
            val p = resolveActiveProviderId() ?: return@progressiveSearchFlow GuideResults.EMPTY
            val now = System.currentTimeMillis()
            val curStrip = strip.value
            guideResults(
                c.providerRepository.inUse(p, Kind.LIVE).flatMap { c.search.guide(it, curStrip, q, now) }.sortedBy { it.p.start },
                now,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Guide (EPG) matches, split at midnight: airing or starting today, and later. */
    val guide: StateFlow<GuideResults?> = guideState
        .map { it?.data }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Progressive Catch-up search state (#75), newest first; empty with catch-up off. */
    val pastState: StateFlow<SearchSectionState<Section<GuideHit>>?> =
        progressiveSearchFlow(query, c.search.version, debounceMs = GLOBAL_EPG_SEARCH_DEBOUNCE_MS) { q ->
            val p = resolveActiveProviderId()
            val s = settingsState.value
            if (p == null || !s.catchUpOn) return@progressiveSearchFlow Section(emptyList(), 0)
            c.search.past(p, strip.value, q, System.currentTimeMillis(), includeLinkedCatchUp = s.autoLinkCatchUp)
                .let { Section(it.take(50), it.size) }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Catch-up matches (#75), newest first; empty with catch-up off. */
    val past: StateFlow<Section<GuideHit>?> = pastState
        .map { it?.data }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val logoSource: StateFlow<List<LogoKind>> = c.settings.settings.map { it.logoOrder }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings().logoOrder)

    private var warmJob: Job? = null

    /** Builds the name indexes while the user starts typing without duplicating or blocking active per-kind searches. */
    fun warm() {
        warmJob?.cancel()
        warmJob = viewModelScope.launch {
            val p = resolveActiveProviderId() ?: return@launch
            val curStrip = strip.value
            // Warm LIVE first (typically fast), then MOVIE and SERIES so Channels are ready immediately.
            c.search.warm(p, curStrip, listOf(Kind.LIVE, Kind.MOVIE, Kind.SERIES))
            listOf(Kind.MOVIE, Kind.SERIES).forEach { k ->
                c.providerRepository.inUse(p, k).drop(1).forEach { c.search.warm(it, curStrip, listOf(k)) }
            }
        }
    }

    /** The result opened last (section 0–7, index), focused again on return from full screen or detail; null = a fresh visit. */
    var returnTo: Pair<Int, Int>? = null
}
