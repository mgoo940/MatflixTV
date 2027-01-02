package com.matflixtv.app.data.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.room.InvalidationTracker
import kotlinx.coroutines.flow.update
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.catalogue.isHeaderChannel
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.SearchRow
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SQL_CHUNK
import com.matflixtv.app.data.epg.effectiveOffsetMinutes
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.item

data class Section<T>(val items: List<T>, val total: Int)

/** A guide search result: a programme (on the channel's clock) and the channel showing it. */
data class GuideHit(val ch: ChannelEntity, val p: com.matflixtv.app.data.repo.GuideProgramme)

data class SearchResults(val channels: Section<ChannelEntity>, val movies: Section<VodItem>, val series: Section<VodItem>) {
    companion object { val EMPTY = SearchResults(Section(emptyList(), 0), Section(emptyList(), 0), Section(emptyList(), 0)) }
}

/**
 * Name search over the active playlist's visible items (search spec). The folded names are cached per
 * (provider, kind) and rebuilt after any write to the tables they come from (Room's invalidation tracker: a sync,
 * hide/show, rename) or a clean-up list change, so a query is a scan of folded strings in memory, off the main thread.
 */
class SearchRepository(private val db: AppDatabase) {
    /** Bumped by every write that could change results; screens re-run their query on it. */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** Targeted revision counters for VOD catalogues: unaffected by unrelated live channel / EPG writes. */
    private val _vodMovieRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val vodMovieRevision: kotlinx.coroutines.flow.StateFlow<Long> = _vodMovieRevision
    private val _vodSeriesRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val vodSeriesRevision: kotlinx.coroutines.flow.StateFlow<Long> = _vodSeriesRevision

    /** Writes per table, so a channel write (logo/guide rematch) rebuilds only the channel index. */
    private val writes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    init {
        db.invalidationTracker.addObserver(
            object : InvalidationTracker.Observer(
                arrayOf("provider", "category", "channel", "movie", "series", "movie_category", "series_category"),
            ) {
                override fun onInvalidated(tables: Set<String>) {
                    tables.forEach { t -> writes.merge(t, 1L, Long::plus) }
                    version.update { it + 1 }
                    if ("movie" in tables || "movie_category" in tables || "category" in tables || "provider" in tables) {
                        _vodMovieRevision.update { it + 1 }
                    }
                    if ("series" in tables || "series_category" in tables || "category" in tables || "provider" in tables) {
                        _vodSeriesRevision.update { it + 1 }
                    }
                }
            },
        )
    }

    /** Writes seen so far to [table] ("category", "channel"…), for callers caching their own results. */
    fun writesTo(table: String): Long = writes[table] ?: 0

    /** Targeted VOD revision for [kind], unaffected by live channel or EPG updates. */
    fun vodRevision(kind: Kind): Long = when (kind) {
        Kind.MOVIE -> _vodMovieRevision.value
        Kind.SERIES -> _vodSeriesRevision.value
        Kind.LIVE -> version.value
    }

    private fun tableOf(kind: Kind) = when (kind) { Kind.LIVE -> "channel"; Kind.MOVIE -> "movie"; Kind.SERIES -> "series" }
    private fun membershipTableOf(kind: Kind): String? = when (kind) { Kind.LIVE -> null; Kind.MOVIE -> "movie_category"; Kind.SERIES -> "series_category" }

    private class Entry(val id: Long, val folded: String, val number: Int?, val categoryId: Long?)
    private class Index(val key: String, val entries: List<Entry>)

    private data class VodQueryKey(
        val providerIds: List<Long>,
        val kind: Kind,
        val categoryId: Long?,
        val words: List<String>,
        val indexKey: String,
    )

    private class CachedVodMatches(
        val key: VodQueryKey,
        val ids: List<Long>,
        val hydrated: List<VodItem>,
    )

    private val locks = java.util.concurrent.ConcurrentHashMap<Pair<Long, Kind>, Mutex>()
    private val cache = java.util.concurrent.ConcurrentHashMap<Pair<Long, Kind>, Index>()
    private val vodQueryLocks = java.util.concurrent.ConcurrentHashMap<Kind, Mutex>()
    private val vodQueryCache = java.util.concurrent.ConcurrentHashMap<Kind, CachedVodMatches>()

    private fun indexKey(kind: Kind, strip: List<String>): String =
        listOfNotNull("provider", "category", tableOf(kind), membershipTableOf(kind))
            .joinToString(",") { "${writes[it] ?: 0}" } + "|" +
            (if (kind == Kind.LIVE) strip.joinToString("\u001f") else "")

    /** Builds the name indexes ahead of the first query without blocking an active per-kind lookup on another kind. */
    suspend fun warm(providerId: Long, strip: List<String>, kinds: List<Kind> = Kind.entries) =
        withContext(Dispatchers.Default) {
            for (k in kinds) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                index(providerId, k, strip)
            }
        }

    /**
     * Searches visible live channels across [providerIds] (in order) using the cached folded live index,
     * hydrating only up to [cap] matching rows while returning the full match count.
     */
    suspend fun searchChannels(
        providerIds: List<Long>,
        strip: List<String>,
        query: String,
        cap: Int = DEFAULT_VOD_PAGE_SIZE,
    ): Section<ChannelEntity> = withContext(Dispatchers.Default) {
        val words = queryWords(query)
        if (words.isEmpty() || providerIds.isEmpty() || cap <= 0) return@withContext Section(emptyList(), 0)
        val ids = buildList {
            for (pid in providerIds) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                addAll(find(pid, Kind.LIVE, strip, words, null))
            }
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        Section(load(ids.take(cap)) { db.channelDao().byIds(it).associateBy { c -> c.id } }, ids.size)
    }

    /**
     * Searches visible movies or series across [providerIds] (in order), reusing the optimised
     * [inCategoryPage] index and hydrated query cache shared with the Movies & Series search screens.
     */
    suspend fun searchVod(
        providerIds: List<Long>,
        kind: Kind,
        query: String,
        cap: Int = DEFAULT_VOD_PAGE_SIZE,
    ): Section<VodItem> {
        require(kind != Kind.LIVE) { "Use searchChannels for live channels" }
        return inCategoryPage(providerIds, kind, categoryId = null, query = query, limit = cap)
    }

    /** Channels, movies and series from every playlist [vod] gives per kind (that one's matches first; channels: [providerId] only by default). */
    suspend fun universal(providerId: Long, strip: List<String>, query: String, cap: Int = 50,
                          vod: suspend (Kind) -> List<Long> = { listOf(providerId) }, live: Boolean = false): SearchResults = withContext(Dispatchers.Default) {
        val words = queryWords(query)
        if (words.isEmpty()) return@withContext SearchResults.EMPTY
        coroutineScope {
            val chDeferred = async {
                searchChannels(if (live) vod(Kind.LIVE) else listOf(providerId), strip, query, cap)
            }
            val mvDeferred = async {
                searchVod(vod(Kind.MOVIE), Kind.MOVIE, query, cap)
            }
            val seDeferred = async {
                searchVod(vod(Kind.SERIES), Kind.SERIES, query, cap)
            }
            SearchResults(chDeferred.await(), mvDeferred.await(), seDeferred.await())
        }
    }

    /**
     * Programmes not yet ended whose title has every word, on the playlist's searchable channels, soonest first (at most
     * [cap]). A guide channel shown by several channels (HD and SD) lists once, on the best-ranked of them.
     */
    suspend fun guide(providerId: Long, strip: List<String>, query: String, now: Long, cap: Int = 300,
                      /** SportsHub: descriptions count too, and only programmes starting by [startsBy] (and at most a day before). */
                      inDesc: Boolean = false, startsBy: Long = Long.MAX_VALUE / 2,
                      /** Recording rules: only these channels (channel id, category id). */ keep: (Long, Long?) -> Boolean = { _, _ -> true }): List<GuideHit> = withContext(Dispatchers.Default) {
        val words = queryWords(query)
        if (words.isEmpty()) return@withContext emptyList()
        val order = index(providerId, Kind.LIVE, strip).filter { keep(it.id, it.categoryId) }.withIndex().associate { (i, e) -> e.id to i }
        val links = order.keys.chunked(SQL_CHUNK).flatMap { db.epgDao().linksFor(it) }
            .sortedBy { order[it.channelId] }.distinctBy { ProgrammeEntity.key(it.sourceId, it.xmltvId) }
        if (links.isEmpty()) return@withContext emptyList()
        val byKey = links.associateBy { ProgrammeEntity.key(it.sourceId, it.xmltvId) }
        // shortcut: SQLite LIKE folds ASCII case only, so the longest word narrows in SQL and the rest (and non-ASCII case) are checked here.
        val longest = words.maxBy { it.length }
        val pattern = "%" + longest.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val sources = db.epgDao().sources(providerId).associateBy { it.id }
        // Rows are on the guide's clock until shifted below: widen by the largest offset, so none ending "now" is missed.
        val slack = maxOf(db.channelDao().maxEpgOffset(providerId), sources.values.maxOfOrNull { kotlin.math.abs(it.offsetMinutes) } ?: 0) * 60_000L
        val rows = byKey.keys.chunked(SQL_CHUNK).flatMap { if (inDesc) db.programmeDao().searchWithDesc(it, now - slack, pattern, cap, startsBy - 86_400_000L - slack, startsBy + slack) else db.programmeDao().search(it, now - slack, pattern, cap) }
            .filter { matchesAll(foldForSearch(if (inDesc) it.title + " " + it.desc.orEmpty() else it.title), words) }
        val channels = rows.mapNotNull { byKey[it.epgChannelKey]?.channelId }.distinct().chunked(SQL_CHUNK).flatMap { db.channelDao().byIds(it) }.associateBy { it.id }
        rows.mapNotNull { r ->
            val ch = channels[byKey[r.epgChannelKey]?.channelId] ?: return@mapNotNull null
            val off = sources[r.sourceId]?.let { effectiveOffsetMinutes(ch, it) * 60_000L } ?: 0L
            GuideHit(ch, com.matflixtv.app.data.repo.GuideProgramme(r.title, r.desc, r.episodeNum, r.start + off, r.stop + off, r.ageRating, icon = r.icon))
        }.filter { it.p.stop > now }.sortedBy { it.p.start }.take(cap)
    }

    /** Catch-up (#75): programmes that are over, still in their channel's archive (native or linked when enabled), whose title has every word; newest first. */
    suspend fun past(providerId: Long, strip: List<String>, query: String, now: Long, cap: Int = 300, includeLinkedCatchUp: Boolean = true): List<GuideHit> = withContext(Dispatchers.Default) {
        val words = queryWords(query)
        if (words.isEmpty()) return@withContext emptyList()
        val visible = index(providerId, Kind.LIVE, strip).mapTo(HashSet()) { it.id }
        val nativeChannels = db.channelDao().withArchive(providerId).filter { it.id in visible }
        val daysById = HashMap<Long, Int>(nativeChannels.size)
        val channels = HashMap<Long, ChannelEntity>(nativeChannels.size)
        for (ch in nativeChannels) {
            val d = ch.archiveDays?.takeIf { it > 0 } ?: continue
            channels[ch.id] = ch
            daysById[ch.id] = d
        }
        if (includeLinkedCatchUp) {
            val linkedRows = db.catchUpLinkDao().byProvider(providerId)
                .filter { it.channelId in visible && it.channelId !in channels && it.donorArchiveDays > 0 }
            if (linkedRows.isNotEmpty()) {
                val linkedMap = linkedRows.associate { it.channelId to it.donorArchiveDays }
                val fetched = linkedRows.map { it.channelId }.chunked(SQL_CHUNK).flatMap { db.channelDao().byIds(it) }
                for (ch in fetched) {
                    if (!ch.hidden && ch.mergedInto == null) {
                        val d = linkedMap[ch.id] ?: continue
                        channels[ch.id] = ch
                        daysById[ch.id] = d
                    }
                }
            }
        }
        if (channels.isEmpty()) return@withContext emptyList()
        val byKey = channels.keys.chunked(SQL_CHUNK).flatMap { db.epgDao().linksFor(it) }.filter { !it.isNoGuide }.groupBy { ProgrammeEntity.key(it.sourceId, it.xmltvId) }
        if (byKey.isEmpty()) return@withContext emptyList()
        val sources = db.epgDao().sources(providerId).associateBy { it.id }
        val pattern = "%" + words.maxBy { it.length }.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" // as in guide()
        val slack = maxOf(db.channelDao().maxEpgOffset(providerId), sources.values.maxOfOrNull { kotlin.math.abs(it.offsetMinutes) } ?: 0) * 60_000L
        val maxDays = daysById.values.maxOrNull() ?: 0
        if (maxDays <= 0) return@withContext emptyList()
        val from = now - maxDays * 86_400_000L
        byKey.keys.chunked(SQL_CHUNK).flatMap { db.programmeDao().searchPast(it, from - slack, now + slack, pattern, cap) }
            .filter { matchesAll(foldForSearch(it.title), words) }
            .mapNotNull { r ->
                // One result per programme: the channel (HD, SD…) keeping it longest.
                val ch = byKey[r.epgChannelKey].orEmpty().mapNotNull { channels[it.channelId] }.maxByOrNull { daysById[it.id] ?: 0 } ?: return@mapNotNull null
                val off = sources[r.sourceId]?.let { effectiveOffsetMinutes(ch, it) * 60_000L } ?: 0L
                GuideHit(ch, com.matflixtv.app.data.repo.GuideProgramme(r.title, r.desc, r.episodeNum, r.start + off, r.stop + off, r.ageRating, icon = r.icon))
            }.filter { it.p.stop <= now && it.p.start >= now - (daysById[it.ch.id] ?: 0) * 86_400_000L }.sortedByDescending { it.p.start }.take(cap)
    }

    /** [categoryId] null = every visible item of [kind]. No cap. */
    suspend fun inCategory(providerId: Long, kind: Kind, categoryId: Long?, query: String): List<VodItem> {
        val words = queryWords(query)
        if (words.isEmpty()) return emptyList()
        val ids = find(providerId, kind, emptyList(), words, categoryId)
        return withContext(Dispatchers.Default) {
            ids.chunked(SQL_CHUNK).flatMap { part ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                hydrateVod(kind, part)
            }
        }
    }

    /**
     * Searches [providerIds] (in order) for visible items of [kind] matching [query] (optionally scoped to
     * [categoryId]) and hydrates only up to [limit] rows from SQLite while returning the full [Section.total].
     *
     * Caches ranked matching IDs and already-hydrated prefix rows for the active query + catalogue write version
     * so incremental "load more" calls hydrate only newly requested rows without re-scanning or re-ranking.
     */
    suspend fun inCategoryPage(
        providerIds: List<Long>,
        kind: Kind,
        categoryId: Long?,
        query: String,
        limit: Int = DEFAULT_VOD_PAGE_SIZE,
    ): Section<VodItem> = withContext(Dispatchers.Default) {
        val words = queryWords(query)
        if (words.isEmpty() || providerIds.isEmpty() || limit <= 0) return@withContext Section(emptyList(), 0)
        val queryKey = VodQueryKey(providerIds, kind, categoryId, words, indexKey(kind, emptyList()))

        // Fast path: cached ranked IDs already hydrated to at least [limit] (or all matches).
        vodQueryCache[kind]?.takeIf { it.key == queryKey }?.let { hit ->
            val target = minOf(limit, hit.ids.size)
            if (hit.hydrated.size >= target) {
                return@withContext Section(
                    items = if (hit.hydrated.size == target) hit.hydrated else hit.hydrated.take(target),
                    total = hit.ids.size,
                )
            }
        }

        val queryMutex = vodQueryLocks.computeIfAbsent(kind) { Mutex() }
        queryMutex.withLock {
            val existing = vodQueryCache[kind]?.takeIf { it.key == queryKey }
            val ids = existing?.ids ?: buildList {
                for (pid in providerIds) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    addAll(find(pid, kind, emptyList(), words, categoryId))
                }
            }
            val target = minOf(limit, ids.size)
            val already = existing?.hydrated.orEmpty()
            val hydrated = if (already.size >= target) {
                if (already.size == target) already else already.take(target)
            } else {
                val missing = ids.subList(already.size, target)
                val added = missing.chunked(SQL_CHUNK).flatMap { part ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    hydrateVod(kind, part)
                }
                val combined = ArrayList<VodItem>(already.size + added.size)
                combined.addAll(already)
                combined.addAll(added)
                vodQueryCache[kind] = CachedVodMatches(queryKey, ids, combined)
                combined
            }
            if (existing == null) {
                vodQueryCache[kind] = CachedVodMatches(queryKey, ids, hydrated)
            }
            Section(hydrated, ids.size)
        }
    }

    private suspend fun hydrateVod(kind: Kind, ids: List<Long>): List<VodItem> = load(ids) {
        if (kind == Kind.MOVIE) db.movieDao().byIds(it).associate { m -> m.id to m.item() }
        else db.seriesDao().byIds(it).associate { s -> s.id to s.item() }
    }

    /** Ranked ids of the matches. */
    private suspend fun find(providerId: Long, kind: Kind, strip: List<String>, words: List<String>, categoryId: Long?): List<Long> {
        val entries = index(providerId, kind, strip)
        val memberIds: Set<Long>? = if (categoryId != null && kind != Kind.LIVE && db.providerDao().get(providerId)?.type == ProviderType.STREMIO) {
            val ids = if (kind == Kind.MOVIE) db.movieDao().memberIdsInCategory(categoryId) else db.seriesDao().memberIdsInCategory(categoryId)
            ids.toHashSet()
        } else {
            null
        }
        return withContext(Dispatchers.Default) {
            val hits = ArrayList<Hit<Long>>()
            var seen = 0
            for (e in entries) {
                if ((++seen and 511) == 0) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val inCategory = when {
                    categoryId == null -> true
                    memberIds != null -> e.id in memberIds
                    else -> e.categoryId == categoryId
                }
                if (inCategory && matchesAll(e.folded, words)) {
                    hits += Hit(e.id, e.folded, e.number)
                }
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            rank(hits, words)
        }
    }

    private suspend fun index(providerId: Long, kind: Kind, strip: List<String>): List<Entry> {
        val pair = providerId to kind
        val fastKey = indexKey(kind, strip)
        cache[pair]?.takeIf { it.key == fastKey }?.let { return it.entries }
        val mutex = locks.computeIfAbsent(pair) { Mutex() }
        return mutex.withLock {
            // Read before loading: a write during the build bumps it again, so the next query rebuilds.
            val key = indexKey(kind, strip)
            cache[pair]?.takeIf { it.key == key }?.let { return@withLock it.entries }
            val isStremio = kind != Kind.LIVE && db.providerDao().get(providerId)?.type == ProviderType.STREMIO
            val rows: List<SearchRow> = when (kind) {
                Kind.LIVE -> db.channelDao().searchable(providerId)
                Kind.MOVIE -> if (isStremio) db.movieDao().searchableByMembership(providerId) else db.movieDao().searchable(providerId)
                Kind.SERIES -> if (isStremio) db.seriesDao().searchableByMembership(providerId) else db.seriesDao().searchable(providerId)
            }
            val entries = withContext(Dispatchers.Default) {
                val out = ArrayList<Entry>(rows.size)
                var processed = 0
                for (r in rows) {
                    if ((++processed and 255) == 0) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    when {
                        kind != Kind.LIVE -> out += Entry(r.id, foldForSearch(r.name), null, r.categoryId)
                        isHeaderChannel(r.name) -> Unit // "#### SKY CINEMA ####" divider rows are not channels
                        // Shown name first (ranking reads its start), then the provider name so a stripped tag still matches.
                        else -> out += Entry(r.id, foldForSearch(displayName(r.name, r.customName, strip)) + " " + foldForSearch(r.name), r.number, r.categoryId)
                    }
                }
                out
            }
            cache[pair] = Index(key, entries)
            entries
        }
    }

    /** Full rows for [ids], kept in [ids] order. */
    private suspend fun <T> load(ids: List<Long>, fetch: suspend (List<Long>) -> Map<Long, T>): List<T> {
        if (ids.isEmpty()) return emptyList()
        val byId = fetch(ids)
        return ids.mapNotNull { byId[it] }
    }

    /** Releases cached VOD query results, and on [aggressive] trims folded search indexes (rebuilt lazily off-UI). */
    fun trimMemory(aggressive: Boolean = false) {
        vodQueryCache.clear()
        if (aggressive) cache.clear()
    }

    /** Redacted cache counts for diagnostics: (indexedEntries, cachedVodQueries). */
    fun cacheStats(): Pair<Int, Int> = cache.values.sumOf { it.entries.size } to vodQueryCache.size

    companion object {
        const val DEFAULT_VOD_PAGE_SIZE = 50
    }
}
