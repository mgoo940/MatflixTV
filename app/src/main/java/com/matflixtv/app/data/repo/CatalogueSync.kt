package com.matflixtv.app.data.repo

import androidx.room.withTransaction
import com.matflixtv.app.data.db.ChannelFromProvider
import com.matflixtv.app.data.db.MovieFromProvider
import com.matflixtv.app.data.db.SeriesFromProvider
import com.matflixtv.app.data.catalogue.detectCountry
import com.matflixtv.app.data.catalogue.matchesLanguage
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.MovieCategoryEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SeriesCategoryEntity
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.CatalogueFetch
import com.matflixtv.app.data.source.LibraryPage
import com.matflixtv.app.data.source.PlaylistSource
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class SyncResult(
    val categories: Int,
    val channels: Int,
    val movies: Int,
    val series: Int,
    val newlyHidden: Int,
    /** Malformed source entries skipped (spec §7). */
    val skipped: Int = 0,
    /** Number of catalogues that failed or returned only partial pagination pages during this sync. */
    val incompleteCatalogs: Int = 0,
) {
    /** True only when every applicable catalogue in this sync completed without failed or partial responses. */
    val isComplete: Boolean get() = incompleteCatalogs == 0
    fun summary() = "$categories categories, $channels channels, $movies movies, $series series, $newlyHidden hidden, $skipped skipped."
}

/** Where a sync is, for the loading screen; only what the importer knows ([total] null = not known yet). */
sealed interface SyncStage {
    data object Connecting : SyncStage
    data class Loading(val kind: Kind, val done: Int? = null, val total: Int? = null) : SyncStage
    /** [items] null: this playlist doesn't load that kind. */
    data class Loaded(val kind: Kind, val items: Int?) : SyncStage
}

/**
 * Writes a source's catalogue into Room (spec §4.2/§4.3): upsert by (providerId, remoteId), keep user
 * fields, delete what disappeared (with its favourites/progress), hide new categories matching a hide rule.
 * Everything is fetched before any write, so a network failure leaves the cached catalogue untouched.
 */
class CatalogueSync(
    private val db: AppDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    /** "Match TV language": the language new categories must have to start shown, or null when off. */
    private val keepLanguage: suspend () -> String? = { null },
    /** Settings › Channels › Merge channels and Merge across, read at the end of each live sync. */
    private val mergeOptions: suspend () -> MergeOptions = { MergeOptions(on = false, across = false) },
) {
    companion object {
        private const val TAG = "CatalogueSync"
        /** remoteId of the synthetic per-kind category for items with no (known) category. */
        const val UNCATEGORISED = ""
    }


    /**
     * Kinds are fetched and written one after another to bound peak memory on low-RAM TV boxes.
     * Each kind is fully fetched before its transaction, so a failure keeps that kind's cached data.
     */
    /**
     * A kind [loads] says no to isn't fetched; it syncs as empty, which removes what was there. [loads] is asked again
     * at the end, so a kind switched off while this sync runs (before, during or after its turn) is removed too.
     */
    /** [since] (epoch ms): media servers fetch only what changed since then, per library, when nothing was removed there. */
    suspend fun sync(providerId: Long, source: PlaylistSource, loads: suspend (Kind) -> Boolean = { true }, onProgress: (String) -> Unit = {},
                     onKind: (Kind) -> Unit = {}, since: Long? = null, onStage: (SyncStage) -> Unit = {}): SyncResult {
        // The first answer from the provider (its categories; an M3U's whole file) is the connection.
        var connected = false
        onStage(SyncStage.Connecting)
        suspend fun kind(k: Kind, categories: suspend () -> List<Category>, fetch: suspend (List<Category>) -> KindResult): KindResult {
            onKind(k)
            if (!loads(k)) { clear(providerId, k); onStage(SyncStage.Loaded(k, null)); return KindResult(0, 0, 0) }
            if (connected) onStage(SyncStage.Loading(k))
            return try {
                val cats = categories()
                if (!connected) { connected = true; onStage(SyncStage.Loading(k)) }
                fetch(cats).also { onStage(SyncStage.Loaded(k, it.items)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Catalogue sync failed provider=$providerId kind=$k error=${e::class.simpleName}")
                throw e
            }
        }
        // English like the rest of the sync steps; counts tick per page / write chunk so a long sync visibly moves.
        fun n(i: Int) = "%,d".format(i)
        fun step(k: Kind, what: String, done: Int, total: Int?, savedSoFar: String) {
            onStage(SyncStage.Loading(k, done, total))
            onProgress("$what… ${n(done)}" + (total?.let { " of ${n(it)}" } ?: "") + (if (savedSoFar.isEmpty()) "" else " · $savedSoFar saved"))
        }
        val isStremio = db.providerDao().get(providerId)?.type == ProviderType.STREMIO
        onProgress("Downloading channels…")
        val live = kind(Kind.LIVE, source::liveCategories) { cats ->
            val fetched = source.fetchLiveChannels(cats)
            syncLive(providerId, cats, fetched.items, fetched.keepCategories, fetched.partial) { d, t ->
                step(Kind.LIVE, "Saving channels", d, t, "")
            }
        }
        val liveSaved = if (live.items > 0) "${n(live.items)} channels" else ""
        onProgress("Downloading movies…" + if (liveSaved.isEmpty()) "" else " · $liveSaved saved")
        val vod = kind(Kind.MOVIE, source::vodCategories) { cats ->
            val lib = byLibrary(
                cats,
                { if (isStremio) db.movieDao().byCategoryMembership(providerId) else db.movieDao().byCategory(providerId) },
                since,
                { it.remoteId },
                { d, t -> step(Kind.MOVIE, "Downloading movies", d, t, liveSaved) },
            ) { c, s, f -> source.moviesIn(c, s, f) }
            val fetched = if (lib != null) {
                CatalogueFetch(lib.items, keepCategories = lib.keep, partialCategories = lib.partial)
            } else {
                source.fetchMovies(cats)
            }
            val incompleteCount = if (lib != null) {
                lib.failed.size + lib.partial.size
            } else {
                val explicit = fetched.keepCategories.size + fetched.partialCategories.size
                if (explicit > 0) explicit else if (fetched.partial) 1 else 0
            }
            syncMovies(
                providerId,
                cats,
                fetched.items,
                keepCats = fetched.keepCategories,
                partialCats = fetched.partialCategories,
                preserveExisting = fetched.partial,
                isStremio = isStremio,
            ) { d, t ->
                step(Kind.MOVIE, "Saving movies", d, t, liveSaved)
            }.copy(incompleteCatalogs = incompleteCount)
        }
        val vodSaved = listOf(liveSaved, if (vod.items > 0) "${n(vod.items)} movies" else "").filter { it.isNotEmpty() }.joinToString(", ")
        onProgress("Downloading series…" + if (vodSaved.isEmpty()) "" else " · $vodSaved saved")
        val ser = kind(Kind.SERIES, source::seriesCategories) { cats ->
            val lib = byLibrary(
                cats,
                { if (isStremio) db.seriesDao().byCategoryMembership(providerId) else db.seriesDao().byCategory(providerId) },
                since,
                { it.remoteId },
                { d, t -> step(Kind.SERIES, "Downloading series", d, t, vodSaved) },
            ) { c, s, f -> source.seriesIn(c, s, f) }
            val fetched = if (lib != null) {
                CatalogueFetch(lib.items, keepCategories = lib.keep, partialCategories = lib.partial)
            } else {
                source.fetchSeries(cats)
            }
            val incompleteCount = if (lib != null) {
                lib.failed.size + lib.partial.size
            } else {
                val explicit = fetched.keepCategories.size + fetched.partialCategories.size
                if (explicit > 0) explicit else if (fetched.partial) 1 else 0
            }
            syncSeries(
                providerId,
                cats,
                fetched.items,
                keepCats = fetched.keepCategories,
                partialCats = fetched.partialCategories,
                preserveExisting = fetched.partial,
                isStremio = isStremio,
            ) { d, t ->
                step(Kind.SERIES, "Saving series", d, t, vodSaved)
            }.copy(incompleteCatalogs = incompleteCount)
        }
        Kind.entries.forEach { if (!loads(it)) clear(providerId, it) } // switched off mid-sync; cheap when already empty
        val result = SyncResult(
            categories = live.categories + vod.categories + ser.categories,
            channels = live.items, movies = vod.items, series = ser.items,
            newlyHidden = live.newlyHidden + vod.newlyHidden + ser.newlyHidden,
            skipped = source.skipped(),
            incompleteCatalogs = live.incompleteCatalogs + vod.incompleteCatalogs + ser.incompleteCatalogs,
        )
        Log.i(TAG, "Completed catalogue sync provider=$providerId categories=${result.categories} channels=${result.channels} movies=${result.movies} series=${result.series} newlyHidden=${result.newlyHidden} skipped=${result.skipped} incompleteCatalogs=${result.incompleteCatalogs}")
        return result
    }

    /** Removes one kind of [providerId]'s catalogue (with its favourites/progress) without fetching anything. */
    suspend fun clear(providerId: Long, kind: Kind) {
        val isStremio = db.providerDao().get(providerId)?.type == ProviderType.STREMIO
        when (kind) {
            Kind.LIVE -> syncLive(providerId, emptyList(), emptyList())
            Kind.MOVIE -> syncMovies(providerId, emptyList(), emptyList(), isStremio = isStremio, clearing = true)
            Kind.SERIES -> syncSeries(providerId, emptyList(), emptyList(), isStremio = isStremio, clearing = true)
        }
    }

    /** Items with no category, or one the provider didn't list, go to a synthetic "Uncategorised" category. */
    private fun withUncategorised(cats: List<Category>, kind: Kind, itemCats: List<String?>): Pair<List<Category>, (String?) -> String> {
        val known = cats.mapTo(HashSet()) { it.remoteId }
        val resolve = { r: String? ->
            val normalized = r?.trim()?.takeIf { it.isNotEmpty() }
            if (normalized != null && normalized in known) normalized else UNCATEGORISED
        }
        val needed = itemCats.any {
            val normalized = it?.trim()?.takeIf { s -> s.isNotEmpty() }
            normalized == null || normalized !in known
        }
        return (if (needed) cats + Category(UNCATEGORISED, "Uncategorised", kind) else cats) to resolve
    }

    private data class KindResult(
        val categories: Int,
        val items: Int,
        val newlyHidden: Int,
        val incompleteCatalogs: Int = 0,
    )
    private class Library<T>(
        val items: List<T>,
        val keep: Set<String>,
        val partial: Set<String> = emptySet(),
        val failed: Set<String> = emptySet(),
    )

    /**
     * A media server's titles library by library (null when [cats] is empty or the source can't). With [since], a library
     * whose new titles plus the ones stored add up to its total had nothing removed: only its changes come back and its stored
     * titles stay ([Library.keep]); otherwise it's fetched whole. [progress] gets (titles so far, total when every library told).
     */
    private suspend fun <T> byLibrary(cats: List<Category>, stored: suspend () -> List<com.matflixtv.app.data.db.CategoryItem>, since: Long?,
        id: (T) -> String, progress: (Int, Int?) -> Unit, fetch: suspend (String, Long?, (Int, Int?) -> Unit) -> LibraryPage<T>?): Library<T>? = coroutineScope {
        if (cats.isEmpty()) return@coroutineScope null
        val have = if (since == null) emptyMap() else stored().groupBy({ it.cat }, { it.remoteId }).mapValues { it.value.toHashSet() }
        val counts = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int?>>()
        fun report(c: String): (Int, Int?) -> Unit = { done, total ->
            counts[c] = done to total
            val v = counts.values.toList()
            progress(v.sumOf { it.first }, if (v.size == cats.size && v.all { it.second != null }) v.sumOf { it.second!! } else null)
        }
        val libs = cats.map { c -> async<Library<T>?> {
            val p = fetch(c.remoteId, since, report(c.remoteId)) ?: return@async null
            val mine = have[c.remoteId].orEmpty()
            when {
                p.failed -> Library<T>(emptyList(), keep = setOf(c.remoteId), failed = setOf(c.remoteId))
                p.partial -> Library(p.items, keep = emptySet(), partial = setOf(c.remoteId))
                !p.changesOnly -> Library(p.items, keep = emptySet())
                mine.size + p.items.count { id(it) !in mine } == p.total -> Library(p.items, keep = setOf(c.remoteId))
                else -> {
                    val full = fetch(c.remoteId, null, report(c.remoteId))!! // something was removed: the whole library
                    when {
                        full.failed -> Library<T>(emptyList(), keep = setOf(c.remoteId), failed = setOf(c.remoteId))
                        full.partial -> Library(full.items, keep = emptySet(), partial = setOf(c.remoteId))
                        else -> Library(full.items, keep = emptySet())
                    }
                }
            }
        } }.awaitAll()
        if (libs.any { it == null }) {
            null
        } else {
            Library(
                items = libs.flatMap { it!!.items },
                keep = libs.flatMapTo(HashSet()) { it!!.keep },
                partial = libs.flatMapTo(HashSet()) { it!!.partial },
                failed = libs.flatMapTo(HashSet()) { it!!.failed },
            )
        }
    }
    private data class CatResult(
        val idByRemote: Map<String, Long>,
        val newlyHidden: Int,
        val visible: Int,
        val hidden: Int,
        val deletedIds: Set<Long> = emptySet(),
    )

    private suspend fun syncCategories(
        providerId: Long,
        kind: Kind,
        incoming: List<Category>,
        preserveExisting: Boolean = false,
        keepRemoteIds: Set<String> = emptySet(),
        deleteMissing: Boolean = true,
    ): CatResult {
        val dao = db.categoryDao()
        val hideRules = db.ruleDao().hideRules(providerId, kind).mapNotNull {
            runCatching { Regex(it.regex, RegexOption.IGNORE_CASE) }.getOrNull()
        }
        val existing = dao.byRemoteIds(providerId, kind).associateBy { it.remoteId }
        // Match TV Language filtering applies only to Live TV categories so Movies and Series remain visible.
        val language = if (kind == Kind.LIVE) keepLanguage() else null
        var nextOrder = (existing.values.maxOfOrNull { it.sortOrder } ?: -1) + 1
        var newlyHidden = 0
        val unique = incoming.distinctBy { it.remoteId }
        val rows = unique.map { c ->
            existing[c.remoteId]?.let { e ->
                val country = detectCountry(c.name)
                // Newly detected as another language (a country added to the list, a renamed category): hide it like a new one.
                // A category whose detection didn't change keeps the user's own Shown/Hidden choice.
                val nowForeign = language != null && country != e.country && !e.hidden && matchesLanguage(e.country, language) && !matchesLanguage(country, language)
                if (nowForeign) newlyHidden++
                e.copy(name = c.name, country = country, hidden = e.hidden || nowForeign)
            } ?: run {
                val country = detectCountry(c.name)
                val hidden = hideRules.any { it.containsMatchIn(c.name) } || (language != null && !matchesLanguage(country, language))
                if (hidden) newlyHidden++
                CategoryEntity(providerId = providerId, kind = kind, remoteId = c.remoteId, name = c.name,
                    sortOrder = nextOrder++, hidden = hidden, country = country)
            }
        }
        dao.upsert(rows)
        val deletedIds = if (!preserveExisting && deleteMissing) {
            val retain = if (keepRemoteIds.isEmpty()) unique.map { it.remoteId } else (unique.map { it.remoteId } + keepRemoteIds).distinct()
            dao.deleteMissing(providerId, kind, retain).toHashSet()
        } else {
            emptySet()
        }
        val persistedCats = dao.byRemoteIds(providerId, kind)
        val hiddenCount = persistedCats.count { it.hidden }
        return CatResult(
            idByRemote = persistedCats.associate { it.remoteId to it.id },
            newlyHidden = newlyHidden,
            visible = persistedCats.size - hiddenCount,
            hidden = hiddenCount,
            deletedIds = deletedIds,
        )
    }

    private suspend fun pruneMissingCategories(
        providerId: Long,
        kind: Kind,
        incoming: List<Category>,
        keepRemoteIds: Set<String>,
        base: CatResult,
    ): CatResult {
        val dao = db.categoryDao()
        val unique = incoming.distinctBy { it.remoteId }
        val retain = if (keepRemoteIds.isEmpty()) unique.map { it.remoteId } else (unique.map { it.remoteId } + keepRemoteIds).distinct()
        val deletedIds = db.withTransaction { dao.deleteMissing(providerId, kind, retain).toHashSet() }
        val persistedCats = dao.byRemoteIds(providerId, kind)
        val hiddenCount = persistedCats.count { it.hidden }
        return base.copy(
            idByRemote = persistedCats.associate { it.remoteId to it.id },
            visible = persistedCats.size - hiddenCount,
            hidden = hiddenCount,
            deletedIds = deletedIds,
        )
    }

    // No transaction around a whole kind (46k channels, 185k movies): new rows go in chunks, rows the provider changed
    // get a provider-columns-only update, unchanged rows aren't written at all, so user writes never wait long.
    // Destructive pruning of removed items and categories only runs AFTER all batched writes complete without cancellation.
    private suspend fun syncLive(
        providerId: Long,
        cats: List<Category>,
        channels: List<com.matflixtv.app.data.model.Channel>,
        keepCats: Set<String> = emptySet(),
        preserveExisting: Boolean = false,
        saved: (Int, Int) -> Unit = { _, _ -> },
    ): KindResult {
        val unique = channels.distinctBy { it.remoteId }
        val (allCats, resolve) = withUncategorised(cats, Kind.LIVE, unique.map { it.categoryRemoteId })
        var c = db.withTransaction { syncCategories(providerId, Kind.LIVE, allCats, preserveExisting, keepCats, deleteMissing = false) }
        val dao = db.channelDao()
        val existingList = dao.byProvider(providerId)
        val existing = HashMap<String, ChannelEntity>(existingList.size * 4 / 3 + 1)
        for (e in existingList) existing[e.remoteId] = e
        val fresh = ArrayList<ChannelEntity>()
        val changed = ArrayList<ChannelFromProvider>()
        for (ch in unique) {
            val catId = c.idByRemote[resolve(ch.categoryRemoteId)]
            val old = existing[ch.remoteId]
            val drmType = ch.drm?.type
            val drmKey = ch.drm?.key
            if (old == null) {
                fresh += ChannelEntity(providerId = providerId, categoryId = catId, remoteId = ch.remoteId, name = ch.name,
                    logo = ch.logo, number = ch.number, tvgId = ch.tvgId, streamUrl = ch.streamUrl, drmType = drmType, drmKey = drmKey, archiveDays = ch.archiveDays, catchupSource = ch.catchupSource)
            } else if (old.name != ch.name || old.logo != ch.logo || old.number != ch.number || old.tvgId != ch.tvgId ||
                old.streamUrl != ch.streamUrl || old.categoryId != catId || old.drmType != drmType || old.drmKey != drmKey ||
                old.archiveDays != ch.archiveDays || old.catchupSource != ch.catchupSource
            ) {
                changed += ChannelFromProvider(old.id, ch.name, ch.logo, ch.number, ch.tvgId, ch.streamUrl, catId, drmType, drmKey, ch.archiveDays, ch.catchupSource)
            }
        }
        val writes = fresh.size + changed.size
        var idx = 0
        while (idx < fresh.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(idx + WRITE_CHUNK, fresh.size)
            dao.upsert(fresh.subList(idx, end))
            saved(end, writes)
            idx = end
        }
        idx = 0
        while (idx < changed.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(idx + WRITE_CHUNK, changed.size)
            dao.updateFromProvider(changed.subList(idx, end))
            saved(fresh.size + end, writes)
            idx = end
        }
        currentCoroutineContext().ensureActive()
        if (!preserveExisting) {
            val keep = unique.mapTo(HashSet(unique.size * 4 / 3 + 1)) { it.remoteId }
            val keepIds = keepCats.mapNotNullTo(HashSet()) { c.idByRemote[it] }
            val gone = ArrayList<Long>()
            for (e in existingList) {
                if (e.remoteId !in keep && e.categoryId !in keepIds) gone += e.id
            }
            var gIdx = 0
            while (gIdx < gone.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(gIdx + SQL_DELETE_CHUNK, gone.size)
                val ids = gone.subList(gIdx, end)
                db.withTransaction { dao.unmergeFrom(ids); dao.deleteIds(ids); db.favouriteDao().deleteForItems(providerId, Kind.LIVE, ids) }
                gIdx = end
            }
            currentCoroutineContext().ensureActive()
            c = pruneMissingCategories(providerId, Kind.LIVE, allCats, keepCats, c)
        } else {
            Log.w(TAG, "Skipping destructive pruning provider=$providerId kind=LIVE (partial response; retained existing entries)")
        }
        ChannelMerge.applyAuto(db, providerId, mergeOptions()) // new duplicates join, gone ones leave
        val persisted = dao.countForProvider(providerId)
        Log.i(TAG, "Persisted provider=$providerId kind=LIVE categoriesReceived=${cats.size} categoriesPersisted=${c.idByRemote.size} visibleCategories=${c.visible} hiddenCategories=${c.hidden} itemsReceived=${channels.size} itemsUnique=${unique.size} itemsPersisted=$persisted partial=$preserveExisting")
        return KindResult(c.idByRemote.size, persisted, c.newlyHidden)
    }

    /**
     * [keepCats]: categories whose stored titles not in [movies] stay (unchanged media server libraries or failed catalogues).
     * [partialCats]: categories with partially fetched pagination pages; newly fetched titles are incorporated while previously cached memberships are retained.
     * [preserveExisting]: true for partial/incomplete responses; skips all deletions of movies, categories, favourites, and progress.
     * [clearing]: true only when explicitly clearing a disabled kind; allows pruning Stremio user data along with the disabled kind.
     */
    private suspend fun syncMovies(
        providerId: Long,
        cats: List<Category>,
        movies: List<com.matflixtv.app.data.model.Movie>,
        keepCats: Set<String> = emptySet(),
        partialCats: Set<String> = emptySet(),
        preserveExisting: Boolean = false,
        isStremio: Boolean = false,
        clearing: Boolean = false,
        saved: (Int, Int) -> Unit = { _, _ -> },
    ): KindResult {
        val protectedCats = if (partialCats.isEmpty()) keepCats else keepCats + partialCats
        val unique = movies.distinctBy { it.remoteId }
        val (allCats, resolve) = withUncategorised(
            cats,
            Kind.MOVIE,
            if (isStremio) movies.map { it.categoryRemoteId } else unique.map { it.categoryRemoteId },
        )
        val dao = db.movieDao()
        // Read existing rows ONCE before writes so we can protect on-demand persisted titles (categoryId == null) without extra scans.
        val existingList = dao.byProvider(providerId)
        val originallyNullCategoryIds = if (!preserveExisting) {
            existingList.mapNotNullTo(HashSet()) { if (it.categoryId == null) it.id else null }
        } else {
            emptySet()
        }
        var c = db.withTransaction { syncCategories(providerId, Kind.MOVIE, allCats, preserveExisting, protectedCats, deleteMissing = false) }
        val existing = HashMap<String, MovieEntity>(existingList.size * 4 / 3 + 1)
        for (e in existingList) existing[e.remoteId] = e
        val t = now()
        val fresh = ArrayList<MovieEntity>()
        val changed = ArrayList<MovieFromProvider>()
        for (m in unique) {
            val catId = c.idByRemote[resolve(m.categoryRemoteId)]
            val old = existing[m.remoteId]
            if (old == null) {
                fresh += MovieEntity(providerId = providerId, categoryId = catId, remoteId = m.remoteId, name = m.name,
                    poster = m.poster, year = m.year, rating = m.rating, streamUrl = m.streamUrl, addedAt = m.added ?: t)
            } else {
                val nextAdded = m.added ?: old.addedAt
                if (old.name != m.name || old.poster != m.poster || old.year != m.year || old.rating != m.rating ||
                    old.streamUrl != m.streamUrl || old.categoryId != catId || old.addedAt != nextAdded
                ) {
                    changed += MovieFromProvider(old.id, m.name, m.poster, m.year, m.rating, m.streamUrl, catId, nextAdded)
                }
            }
        }
        val writes = fresh.size + changed.size
        var idx = 0
        while (idx < fresh.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(idx + WRITE_CHUNK, fresh.size)
            dao.upsert(fresh.subList(idx, end))
            saved(end, writes)
            idx = end
        }
        idx = 0
        while (idx < changed.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(idx + WRITE_CHUNK, changed.size)
            dao.updateFromProvider(changed.subList(idx, end))
            saved(fresh.size + end, writes)
            idx = end
        }
        currentCoroutineContext().ensureActive()
        var membershipsWritten = 0
        var survivingMemberIds: Set<Long> = emptySet()
        if (isStremio) {
            val idByRemote = dao.remoteIds(providerId).associate { it.remoteId to it.id }
            val membershipsByCat = LinkedHashMap<Long, ArrayList<MovieCategoryEntity>>()
            val seenInCat = HashMap<Long, HashSet<Long>>()
            for (m in movies) {
                val resolvedRemoteCat = resolve(m.categoryRemoteId)
                if (resolvedRemoteCat in keepCats) continue
                val catId = c.idByRemote[resolvedRemoteCat] ?: continue
                val movieId = idByRemote[m.remoteId] ?: continue
                val seen = seenInCat.getOrPut(catId) { HashSet() }
                if (seen.add(movieId)) {
                    val list = membershipsByCat.getOrPut(catId) { ArrayList() }
                    list += MovieCategoryEntity(
                        providerId = providerId,
                        categoryId = catId,
                        movieId = movieId,
                        position = list.size,
                    )
                }
            }
            val allMemberships = membershipsByCat.values.flatten()
            membershipsWritten = allMemberships.size
            val allCatRemotes = allCats.mapTo(HashSet()) { it.remoteId }
            val clearCatIds = if (preserveExisting) {
                if (protectedCats.isEmpty()) emptyList()
                else allCatRemotes.filter { it !in protectedCats }.mapNotNull { c.idByRemote[it] }
            } else {
                val refreshedCatIds = allCatRemotes.filter { it !in protectedCats }.mapNotNull { c.idByRemote[it] }
                val removedCatIds = c.idByRemote.filterKeys { it !in allCatRemotes && it !in protectedCats }.values
                (refreshedCatIds + removedCatIds).distinct()
            }
            db.withTransaction {
                if (!preserveExisting && allCats.isEmpty() && protectedCats.isEmpty()) {
                    dao.deleteCategoryMembershipsForProvider(providerId)
                } else if (clearCatIds.isNotEmpty()) {
                    clearCatIds.chunked(SQL_DELETE_CHUNK).forEach { dao.deleteCategoryMemberships(it) }
                }
                if (allMemberships.isNotEmpty()) {
                    allMemberships.chunked(WRITE_CHUNK).forEach { dao.upsertCategoryMemberships(it) }
                }
            }
            if (!preserveExisting) {
                survivingMemberIds = dao.memberMovieIds(providerId).toHashSet()
            }
        }
        currentCoroutineContext().ensureActive()
        if (!preserveExisting) {
            val keep = unique.mapTo(HashSet(unique.size * 4 / 3 + 1)) { it.remoteId }
            val keepIds = protectedCats.mapNotNullTo(HashSet()) { c.idByRemote[it] }
            // Protect titles with user data (favourites, Continue Watching, watch history):
            // - Stremio (during sync): retain canonical row as uncategorised/on-demand (categoryId = null) while user data exists.
            // - Non-Stremio: retain existing on-demand persisted remote search titles (originally categoryId == null).
            val protectedUserDataIds = if (!clearing && (isStremio || (originallyNullCategoryIds.isNotEmpty() && (cats.isNotEmpty() || movies.isNotEmpty())))) {
                val favIds = db.favouriteDao().list(providerId, Kind.MOVIE).map { it.itemId }
                val progIds = db.progressDao().all(providerId).filter { it.kind == Kind.MOVIE }.map { it.itemId }
                (favIds + progIds).toHashSet()
            } else {
                emptySet()
            }
            val gone = ArrayList<Long>()
            val detachCategoryIds = ArrayList<Long>()
            for (e in existingList) {
                val keptByMembership = isStremio && e.id in survivingMemberIds
                if (e.remoteId !in keep && !keptByMembership && e.categoryId !in keepIds) {
                    val keepForUserData = if (isStremio) {
                        e.id in protectedUserDataIds
                    } else {
                        e.id in originallyNullCategoryIds && e.id in protectedUserDataIds
                    }
                    if (keepForUserData) {
                        if (isStremio && e.categoryId != null) {
                            detachCategoryIds += e.id
                        }
                    } else {
                        gone += e.id
                    }
                }
            }
            var dIdx = 0
            while (dIdx < detachCategoryIds.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(dIdx + SQL_DELETE_CHUNK, detachCategoryIds.size)
                val ids = detachCategoryIds.subList(dIdx, end)
                db.withTransaction { dao.clearCategoryIds(ids) }
                dIdx = end
            }
            var gIdx = 0
            while (gIdx < gone.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(gIdx + SQL_DELETE_CHUNK, gone.size)
                val ids = gone.subList(gIdx, end)
                db.withTransaction {
                    dao.deleteIds(ids)
                    db.favouriteDao().deleteForItems(providerId, Kind.MOVIE, ids)
                    db.progressDao().deleteForItems(providerId, Kind.MOVIE, ids)
                }
                gIdx = end
            }
            currentCoroutineContext().ensureActive()
            c = pruneMissingCategories(providerId, Kind.MOVIE, allCats, protectedCats, c)
        } else {
            Log.w(TAG, "Skipping destructive pruning provider=$providerId kind=MOVIE (partial response; retained existing entries, favourites, and progress)")
        }
        val persisted = dao.countForProvider(providerId)
        Log.i(TAG, "Persisted provider=$providerId kind=MOVIE categoriesReceived=${cats.size} categoriesPersisted=${c.idByRemote.size} visibleCategories=${c.visible} hiddenCategories=${c.hidden} itemsReceived=${movies.size} itemsUnique=${unique.size} itemsPersisted=$persisted memberships=$membershipsWritten partial=$preserveExisting partialCats=${partialCats.size}")
        return KindResult(c.idByRemote.size, persisted, c.newlyHidden)
    }

    private suspend fun syncSeries(
        providerId: Long,
        cats: List<Category>,
        series: List<com.matflixtv.app.data.model.Series>,
        keepCats: Set<String> = emptySet(),
        partialCats: Set<String> = emptySet(),
        preserveExisting: Boolean = false,
        isStremio: Boolean = false,
        clearing: Boolean = false,
        saved: (Int, Int) -> Unit = { _, _ -> },
    ): KindResult {
        val protectedCats = if (partialCats.isEmpty()) keepCats else keepCats + partialCats
        val unique = series.distinctBy { it.remoteId }
        val (allCats, resolve) = withUncategorised(
            cats,
            Kind.SERIES,
            if (isStremio) series.map { it.categoryRemoteId } else unique.map { it.categoryRemoteId },
        )
        val dao = db.seriesDao()
        val existingList = dao.byProvider(providerId)
        val originallyNullCategoryIds = if (!preserveExisting) {
            existingList.mapNotNullTo(HashSet()) { if (it.categoryId == null) it.id else null }
        } else {
            emptySet()
        }
        var c = db.withTransaction { syncCategories(providerId, Kind.SERIES, allCats, preserveExisting, protectedCats, deleteMissing = false) }
        val existing = HashMap<String, SeriesEntity>(existingList.size * 4 / 3 + 1)
        for (e in existingList) existing[e.remoteId] = e
        val t = now()
        val fresh = ArrayList<SeriesEntity>()
        val changed = ArrayList<SeriesFromProvider>()
        for (s in unique) {
            val catId = c.idByRemote[resolve(s.categoryRemoteId)]
            val old = existing[s.remoteId]
            if (old == null) {
                fresh += SeriesEntity(providerId = providerId, categoryId = catId, remoteId = s.remoteId, name = s.name,
                    poster = s.poster, year = s.year, rating = s.rating, addedAt = s.added ?: t)
            } else {
                val nextAdded = s.added ?: old.addedAt
                if (old.name != s.name || old.poster != s.poster || old.year != s.year || old.rating != s.rating ||
                    old.categoryId != catId || old.addedAt != nextAdded
                ) {
                    changed += SeriesFromProvider(old.id, s.name, s.poster, s.year, s.rating, catId, nextAdded)
                }
            }
        }
        val writes = fresh.size + changed.size
        var idx = 0
        while (idx < fresh.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(idx + WRITE_CHUNK, fresh.size)
            dao.upsert(fresh.subList(idx, end))
            saved(end, writes)
            idx = end
        }
        idx = 0
        while (idx < changed.size) {
            currentCoroutineContext().ensureActive()
            val end = minOf(idx + WRITE_CHUNK, changed.size)
            dao.updateFromProvider(changed.subList(idx, end))
            saved(fresh.size + end, writes)
            idx = end
        }
        currentCoroutineContext().ensureActive()
        var membershipsWritten = 0
        var survivingMemberIds: Set<Long> = emptySet()
        if (isStremio) {
            val idByRemote = dao.remoteIds(providerId).associate { it.remoteId to it.id }
            val membershipsByCat = LinkedHashMap<Long, ArrayList<SeriesCategoryEntity>>()
            val seenInCat = HashMap<Long, HashSet<Long>>()
            for (s in series) {
                val resolvedRemoteCat = resolve(s.categoryRemoteId)
                if (resolvedRemoteCat in keepCats) continue
                val catId = c.idByRemote[resolvedRemoteCat] ?: continue
                val seriesId = idByRemote[s.remoteId] ?: continue
                val seen = seenInCat.getOrPut(catId) { HashSet() }
                if (seen.add(seriesId)) {
                    val list = membershipsByCat.getOrPut(catId) { ArrayList() }
                    list += SeriesCategoryEntity(
                        providerId = providerId,
                        categoryId = catId,
                        seriesId = seriesId,
                        position = list.size,
                    )
                }
            }
            val allMemberships = membershipsByCat.values.flatten()
            membershipsWritten = allMemberships.size
            val allCatRemotes = allCats.mapTo(HashSet()) { it.remoteId }
            val clearCatIds = if (preserveExisting) {
                if (protectedCats.isEmpty()) emptyList()
                else allCatRemotes.filter { it !in protectedCats }.mapNotNull { c.idByRemote[it] }
            } else {
                val refreshedCatIds = allCatRemotes.filter { it !in protectedCats }.mapNotNull { c.idByRemote[it] }
                val removedCatIds = c.idByRemote.filterKeys { it !in allCatRemotes && it !in protectedCats }.values
                (refreshedCatIds + removedCatIds).distinct()
            }
            db.withTransaction {
                if (!preserveExisting && allCats.isEmpty() && protectedCats.isEmpty()) {
                    dao.deleteCategoryMembershipsForProvider(providerId)
                } else if (clearCatIds.isNotEmpty()) {
                    clearCatIds.chunked(SQL_DELETE_CHUNK).forEach { dao.deleteCategoryMemberships(it) }
                }
                if (allMemberships.isNotEmpty()) {
                    allMemberships.chunked(WRITE_CHUNK).forEach { dao.upsertCategoryMemberships(it) }
                }
            }
            if (!preserveExisting) {
                survivingMemberIds = dao.memberSeriesIds(providerId).toHashSet()
            }
        }
        currentCoroutineContext().ensureActive()
        if (!preserveExisting) {
            val keep = unique.mapTo(HashSet(unique.size * 4 / 3 + 1)) { it.remoteId }
            val keepIds = protectedCats.mapNotNullTo(HashSet()) { c.idByRemote[it] }
            // Protect titles with user data (favourites, Continue Watching, watch history, episode progress):
            // - Stremio (during sync): retain canonical row as uncategorised/on-demand (categoryId = null) while user data exists.
            // - Non-Stremio: retain existing on-demand persisted remote search titles (originally categoryId == null).
            val protectedUserDataIds = if (!clearing && (isStremio || (originallyNullCategoryIds.isNotEmpty() && (cats.isNotEmpty() || series.isNotEmpty())))) {
                val favIds = db.favouriteDao().list(providerId, Kind.SERIES).map { it.itemId }
                val progIds = db.progressDao().all(providerId).filter { it.kind == Kind.SERIES }.map { it.itemId }
                (favIds + progIds).toHashSet()
            } else {
                emptySet()
            }
            val gone = ArrayList<Long>()
            val detachCategoryIds = ArrayList<Long>()
            for (e in existingList) {
                val keptByMembership = isStremio && e.id in survivingMemberIds
                if (e.remoteId !in keep && !keptByMembership && e.categoryId !in keepIds) {
                    val keepForUserData = if (isStremio) {
                        e.id in protectedUserDataIds
                    } else {
                        e.id in originallyNullCategoryIds && e.id in protectedUserDataIds
                    }
                    if (keepForUserData) {
                        if (isStremio && e.categoryId != null) {
                            detachCategoryIds += e.id
                        }
                    } else {
                        gone += e.id
                    }
                }
            }
            var dIdx = 0
            while (dIdx < detachCategoryIds.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(dIdx + SQL_DELETE_CHUNK, detachCategoryIds.size)
                val ids = detachCategoryIds.subList(dIdx, end)
                db.withTransaction { dao.clearCategoryIds(ids) }
                dIdx = end
            }
            var gIdx = 0
            while (gIdx < gone.size) {
                currentCoroutineContext().ensureActive()
                val end = minOf(gIdx + SQL_DELETE_CHUNK, gone.size)
                val ids = gone.subList(gIdx, end)
                db.withTransaction {
                    dao.deleteIds(ids)
                    db.favouriteDao().deleteForItems(providerId, Kind.SERIES, ids)
                    db.progressDao().deleteForItems(providerId, Kind.SERIES, ids) // series progress rows are keyed by the series id
                }
                gIdx = end
            }
            currentCoroutineContext().ensureActive()
            c = pruneMissingCategories(providerId, Kind.SERIES, allCats, protectedCats, c)
        } else {
            Log.w(TAG, "Skipping destructive pruning provider=$providerId kind=SERIES (partial response; retained existing entries, favourites, and progress)")
        }
        val persisted = dao.countForProvider(providerId)
        Log.i(TAG, "Persisted provider=$providerId kind=SERIES categoriesReceived=${cats.size} categoriesPersisted=${c.idByRemote.size} visibleCategories=${c.visible} hiddenCategories=${c.hidden} itemsReceived=${series.size} itemsUnique=${unique.size} itemsPersisted=$persisted memberships=$membershipsWritten partial=$preserveExisting partialCats=${partialCats.size}")
        return KindResult(c.idByRemote.size, persisted, c.newlyHidden)
    }
}

private const val WRITE_CHUNK = 2_000
private const val SQL_DELETE_CHUNK = 900 // SQLite's bound-variable limit
