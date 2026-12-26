package com.matflixtv.app.ui.search

import com.matflixtv.app.data.model.Kind
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.catalogue.parseStripList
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

/**
 * Results after a 300 ms typing pause; a newer query cancels the running one. Blank = null at once, no search.
 * A [version] change (catalogue write: hide, rename, sync) re-runs the same query so shown results never go stale.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
fun <T> searchFlow(query: Flow<String>, version: Flow<Long> = kotlinx.coroutines.flow.flowOf(0L), search: suspend (String) -> T): Flow<T?> =
    query.debounce { if (queryWords(it).isEmpty()) 0L else 300L }
        .distinctUntilChanged()
        .combine(version) { q, v -> q to v }
        .distinctUntilChanged()
        .mapLatest { (q, _) -> if (queryWords(q).isEmpty()) null else search(q) }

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
        .debounce { (q, key) -> if (key == null || q.length < minChars) 0L else debounceMs }
        .distinctUntilChanged()
        .flatMapLatest { (q, key) ->
            if (key == null || q.length < minChars) {
                flowOf(StremioSearchState.INACTIVE)
            } else {
                flow {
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

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    /** #222: playlist names, for the line under a movie or series when the results come from more than one playlist. */
    val playlistNames: StateFlow<Map<Long, String>> = c.db.providerDao().observeAll().map { l -> l.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    /** #222: more than one playlist in use, so each result says which it's from (user, 18 Dec: always, not only when results mix). */
    val manyVod: StateFlow<Boolean> = c.providerRepository.activeProviderId.combine(c.db.providerDao().observeAll()) { p, _ -> p }
        .mapLatest { p -> p != null && Kind.entries.flatMap { k -> c.providerRepository.inUse(p, k) }.distinct().size > 1 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val query = MutableStateFlow("")

    /** null = nothing searched. */
    val results: StateFlow<SearchResults?> = searchFlow(query, c.search.version) { q ->
        val p = c.providerRepository.activeProviderId.first() ?: return@searchFlow SearchResults.EMPTY
        val strip = com.matflixtv.app.data.catalogue.channelStrip(c.db.providerDao().get(p)?.nameStrip, c.settings.settings.first().removeNameSymbols, c.settings.settings.first().capitaliseNames)
        // Every playlist in use (user, 18 Dec), each result with its playlist's name. shortcut: the active playlist's name
        // clean-up applies to all of them; use each one's own if another playlist's names look wrong.
        c.search.universal(p, strip, q, vod = { k -> c.providerRepository.inUse(p, k) }, live = true)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Fingerprint of linked & enabled Stremio providers; null when Stremio is disconnected or disabled. */
    private val stremioProviderKey: Flow<String?> = combine(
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
    }.distinctUntilChanged()

    /** Live remote Stremio catalogue results (Cinemeta + compatible search add-ons), isolated from local results. */
    val stremio: StateFlow<StremioSearchState> = stremioSearchFlow(query, stremioProviderKey) { q ->
        c.stremioSearch.search(q, c.providerRepository.activeProviderId.first())
    }.stateIn(viewModelScope, SharingStarted.Eagerly, StremioSearchState.INACTIVE)

    /** Settings › Movies & Series › Merge IPTV & Stremio Search Results (default true). */
    val mergeSearch: StateFlow<Boolean> = c.settings.settings
        .map { it.mergeIptvStremioSearch }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings().mergeIptvStremioSearch)

    private val providersById: StateFlow<Map<Long, com.matflixtv.app.data.db.ProviderEntity>> = c.db.providerDao().observeAll()
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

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

    private data class VodDisplayInput(
        val results: SearchResults?,
        val stremio: StremioSearchState,
        val merge: Boolean,
        val providers: Map<Long, com.matflixtv.app.data.db.ProviderEntity>,
    )

    val vodDisplay: StateFlow<VodDisplaySections> = combine(results, stremio, mergeSearch, providersById) { r, st, merge, providers ->
        VodDisplayInput(r, st, merge, providers)
    }.mapLatest { input ->
        withContext(Dispatchers.Default) {
            val sig = com.matflixtv.app.data.search.unifiedSearchConfigSignature(input.merge, input.providers.values)
            c.unifiedVodSources.invalidateForConfig(sig)
            if (!input.merge) c.unifiedVodSources.clear()
            val r = input.results ?: return@withContext VodDisplaySections(merged = input.merge)
            val st = input.stremio
            if (input.merge) {
                val mergedMovies = com.matflixtv.app.data.search.mergeUnifiedVodResults(
                    localItems = r.movies.items,
                    stremioItems = if (st.active) st.movies.items else emptyList(),
                    providers = input.providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                )
                ensureActive()
                val mergedSeries = com.matflixtv.app.data.search.mergeUnifiedVodResults(
                    localItems = r.series.items,
                    stremioItems = if (st.active) st.series.items else emptyList(),
                    providers = input.providers,
                    imdbLookup = { c.betterPosters.cachedImdbId(it.kind, it.remoteId, it.name, it.year) },
                )
                ensureActive()
                c.unifiedVodSources.registerAll(mergedMovies.groupsByKey, configSignature = sig)
                c.unifiedVodSources.registerAll(mergedSeries.groupsByKey, configSignature = sig)
                VodDisplaySections(
                    movies = mergedMovies.section,
                    series = mergedSeries.section,
                    merged = true,
                    showSeparateStremio = false,
                )
            } else {
                val (localStremioMovies, iptvMovies) = r.movies.items.partition {
                    input.providers[it.providerId]?.type == com.matflixtv.app.data.db.ProviderType.STREMIO
                }
                val (localStremioSeries, iptvSeries) = r.series.items.partition {
                    input.providers[it.providerId]?.type == com.matflixtv.app.data.db.ProviderType.STREMIO
                }
                val combinedStremioMovies = combineSeparateStremio(localStremioMovies, if (st.active) st.movies.items else emptyList())
                val combinedStremioSeries = combineSeparateStremio(localStremioSeries, if (st.active) st.series.items else emptyList())
                VodDisplaySections(
                    movies = Section(iptvMovies, maxOf(iptvMovies.size, r.movies.total - localStremioMovies.size)),
                    series = Section(iptvSeries, maxOf(iptvSeries.size, r.series.total - localStremioSeries.size)),
                    stremioMovies = Section(combinedStremioMovies, maxOf(combinedStremioMovies.size, st.movies.total)),
                    stremioSeries = Section(combinedStremioSeries, maxOf(combinedStremioSeries.size, st.series.total)),
                    merged = false,
                    showSeparateStremio = st.active || combinedStremioMovies.isNotEmpty() || combinedStremioSeries.isNotEmpty(),
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, VodDisplaySections())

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

    /** Guide (EPG) matches, split at midnight: airing or starting today, and later. Its own flow, so the slower guide never holds up the rest. */
    val guide: StateFlow<GuideResults?> = searchFlow(query, c.search.version) { q ->
        val p = c.providerRepository.activeProviderId.first() ?: return@searchFlow GuideResults.EMPTY
        val strip = com.matflixtv.app.data.catalogue.channelStrip(c.db.providerDao().get(p)?.nameStrip, c.settings.settings.first().removeNameSymbols, c.settings.settings.first().capitaliseNames)
        val now = System.currentTimeMillis()
        guideResults(c.providerRepository.inUse(p, Kind.LIVE).flatMap { c.search.guide(it, strip, q, now) }.sortedBy { it.p.start }, now)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Catch-up matches (#75), newest first; empty with catch-up off. */
    val past: StateFlow<Section<GuideHit>?> = searchFlow(query, c.search.version) { q ->
        val p = c.providerRepository.activeProviderId.first()
        val s = c.settings.settings.first()
        if (p == null || !s.catchUpOn) return@searchFlow Section(emptyList(), 0)
        val strip = com.matflixtv.app.data.catalogue.channelStrip(c.db.providerDao().get(p)?.nameStrip, s.removeNameSymbols, s.capitaliseNames)
        c.search.past(p, strip, q, System.currentTimeMillis(), includeLinkedCatchUp = s.autoLinkCatchUp).let { Section(it.take(50), it.size) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val logoSource: StateFlow<List<LogoKind>> = c.settings.settings.map { it.logoOrder }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings().logoOrder)

    // Observed, so tiles follow an edit of Channel name clean-up while this (activity-long) VM lives.
    val strip: StateFlow<List<String>> = c.providerRepository.activeProviderId
        .flatMapLatest { p -> p?.let { c.db.providerDao().observe(it) } ?: kotlinx.coroutines.flow.flowOf(null) }
        .combine(c.settings.settings.map { it.removeNameSymbols to it.capitaliseNames }.distinctUntilChanged()) { p, (sym, caps) -> com.matflixtv.app.data.catalogue.channelStrip(p?.nameStrip, sym, caps) }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Builds the name indexes while the user starts typing (the first build takes seconds on a Chromecast). */
    fun warm() {
        viewModelScope.launch {
            val p = c.providerRepository.activeProviderId.first() ?: return@launch
            val strip = com.matflixtv.app.data.catalogue.channelStrip(c.db.providerDao().get(p)?.nameStrip, c.settings.settings.first().removeNameSymbols, c.settings.settings.first().capitaliseNames)
            c.search.warm(p, strip)
            listOf(Kind.MOVIE, Kind.SERIES).forEach { k -> c.providerRepository.inUse(p, k).drop(1).forEach { c.search.warm(it, strip, listOf(k)) } }
        }
    }

    /** The result opened last (section 0–7, index), focused again on return from full screen or detail; null = a fresh visit. */
    var returnTo: Pair<Int, Int>? = null
}
