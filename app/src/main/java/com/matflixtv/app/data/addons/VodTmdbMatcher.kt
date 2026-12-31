package com.matflixtv.app.data.addons

import com.matflixtv.app.data.db.VodMatchRow
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/**
 * Candidate TMDB title to cross-reference against locally available VOD catalogues.
 * Never renames playlist titles; only used to locate matching local row IDs.
 */
data class TmdbMatchCandidate(
    val tmdbId: Long,
    val series: Boolean,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val imdbId: String? = null,
)

/**
 * Identifies the currently viewed VOD item (and all of its quality/source variants) so it is
 * excluded from More Like This recommendations.
 */
data class ExcludeTitleSpec(
    val detailKey: Pair<Kind, Long>,
    val tmdbId: Long? = null,
    val imdbId: String? = null,
    val normalizedTitle: String? = null,
    val noArticleTitle: String? = null,
    val year: Int? = null,
)

/** Ordered list of active/enabled providers for a VOD kind, plus cache-invalidation fingerprint. */
data class VodLibraryScope(
    val kind: Kind,
    val orderedProviderIds: List<Long>,
    val stremioProviderIds: Set<Long>,
    val lockUnrated: Boolean,
    val fingerprint: String,
)

/** One batch of candidates to match within a shared library scan (e.g. starring vs crew). */
data class CandidateBatch(
    val candidates: List<TmdbMatchCandidate>,
    val exclude: ExcludeTitleSpec? = null,
    val limit: Int = 24,
)

/**
 * High-performance, bounded-memory TMDB-to-VOD-library matcher designed for Fire OS 7 TV devices.
 *
 * Matching priority order:
 * 1. Confirmed local TMDB ID mappings (`tmdb_score` table)
 * 2. Verified local IMDb IDs (`remoteId` or cached BetterPosters mapping, zero network calls)
 * 3. Normalised title + release year via [TitleMatcher.parse] (with strict remake protection)
 * 4. Conservative alternative-title matching (`original_title` / `original_name`) when unambiguous
 *
 * Source ranking:
 * - Matflix TV / active IPTV playlists first, other enabled IPTV/media servers next, Stremio last.
 * - Within the same source tier, prefers stronger match tier, active playlist, higher quality tag,
 *   and newer items — while keeping original playlist titles and artwork untouched.
 *
 * Caching & scalability:
 * - Uses O(N) keyset pagination (`id > afterId`) instead of O(N^2) `OFFSET`.
 * - Caches compact per-kind indexes up to [MAX_CACHED_INDEX_ROWS] rows (with automatic invalidation
 *   on provider, category visibility, parental-lock, or catalogue-sync fingerprint changes).
 * - For ultra-large catalogues exceeding [MAX_CACHED_INDEX_ROWS], seamlessly falls back to a
 *   single streaming keyset pass across all batches (e.g. starring + directed/produced together)
 *   to keep heap usage minimal.
 */
class VodTmdbMatcher(
    private val readRowsAfter: suspend (Kind, List<Long>, Long, Int) -> List<VodMatchRow>,
    private val lookupTmdbScoresByIds: suspend (List<Long>) -> List<TmdbScoreEntity>,
    private val lookupCachedImdbId: (Kind, String, String, Int?) -> String? = { _, remoteId, name, _ ->
        TitleMatcher.extractImdbId(remoteId) ?: TitleMatcher.extractImdbId(name)
    },
    private val now: () -> Long = System::currentTimeMillis,
    private val maxCachedIndexRows: Int = MAX_CACHED_INDEX_ROWS,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    private val indexLock = Any()
    private val cachedIndexes = HashMap<Kind, CachedLibraryIndex>(2)

    /** Clears all cached library indexes (e.g. on provider refresh, settings change, or memory trim). */
    fun clear() {
        synchronized(indexLock) { cachedIndexes.clear() }
    }

    /**
     * Matches one or more [batches] of TMDB candidates (which may mix movies and series) against
     * locally available titles in [movieScope] and [seriesScope].
     *
     * Returns matched local `(Kind, rowId)` pairs in TMDB priority order for each batch, already
     * deduplicated and respecting [CandidateBatch.exclude] and [CandidateBatch.limit].
     */
    suspend fun matchBatches(
        batches: List<CandidateBatch>,
        movieScope: VodLibraryScope,
        seriesScope: VodLibraryScope,
    ): List<List<Pair<Kind, Long>>> = withContext(Dispatchers.Default) {
        if (batches.isEmpty() || batches.all { it.candidates.isEmpty() }) {
            return@withContext batches.map { emptyList() }
        }

        // Gather all distinct TMDB IDs (candidates + excluded items) for a single bulk DAO lookup.
        val allTmdbIds = LinkedHashSet<Long>()
        for (batch in batches) {
            for (c in batch.candidates) {
                if (c.tmdbId > 0L) allTmdbIds += c.tmdbId
            }
            batch.exclude?.tmdbId?.takeIf { it > 0L }?.let { allTmdbIds += it }
        }

        val confirmedMovieKeysByTmdbId = HashMap<Long, MutableSet<String>>()
        val confirmedSeriesKeysByTmdbId = HashMap<Long, MutableSet<String>>()
        if (allTmdbIds.isNotEmpty()) {
            val idList = allTmdbIds.toList()
            for (chunk in idList.chunked(TMDB_ID_SQL_CHUNK)) {
                coroutineContext.ensureActive()
                val rows = runCatching { lookupTmdbScoresByIds(chunk) }.getOrDefault(emptyList())
                for (row in rows) {
                    val tid = row.tmdbId ?: continue
                    when {
                        row.key.startsWith("MOVIE|") -> confirmedMovieKeysByTmdbId.getOrPut(tid) { HashSet(2) }.add(row.key)
                        row.key.startsWith("SERIES|") -> confirmedSeriesKeysByTmdbId.getOrPut(tid) { HashSet(2) }.add(row.key)
                    }
                }
            }
        }

        val hasMovies = batches.any { b -> b.candidates.any { !it.series } }
        val hasSeries = batches.any { b -> b.candidates.any { it.series } }

        val movieMatchesByBatch: List<Map<Int, MatchedRowPick>> = if (hasMovies && movieScope.orderedProviderIds.isNotEmpty()) {
            matchKindAcrossBatches(
                scope = movieScope,
                batches = batches,
                confirmedKeysByTmdbId = confirmedMovieKeysByTmdbId,
            )
        } else {
            List(batches.size) { emptyMap() }
        }

        val seriesMatchesByBatch: List<Map<Int, MatchedRowPick>> = if (hasSeries && seriesScope.orderedProviderIds.isNotEmpty()) {
            matchKindAcrossBatches(
                scope = seriesScope,
                batches = batches,
                confirmedKeysByTmdbId = confirmedSeriesKeysByTmdbId,
            )
        } else {
            List(batches.size) { emptyMap() }
        }

        // Assemble final ordered, deduplicated (Kind, rowId) list per batch.
        batches.indices.map { batchIdx ->
            val batch = batches[batchIdx]
            val moviePicks = movieMatchesByBatch[batchIdx]
            val seriesPicks = seriesMatchesByBatch[batchIdx]
            val out = ArrayList<Pair<Kind, Long>>(minOf(batch.limit, moviePicks.size + seriesPicks.size))
            val seenRowKeys = HashSet<Pair<Kind, Long>>()
            val seenTmdbIds = HashSet<Pair<Kind, Long>>()
            val seenImdbIds = HashSet<Pair<Kind, String>>()
            val seenTitleYears = HashMap<Pair<Kind, String>, MutableList<Int?>>()

            for (candIdx in batch.candidates.indices) {
                val cand = batch.candidates[candIdx]
                val kind = if (cand.series) Kind.SERIES else Kind.MOVIE
                val pick = (if (cand.series) seriesPicks else moviePicks)[candIdx] ?: continue
                val row = pick.row

                if (cand.tmdbId > 0L && (kind to cand.tmdbId) in seenTmdbIds) continue
                val rowKey = kind to row.id
                if (rowKey in seenRowKeys) continue
                if (row.imdbId != null && (kind to row.imdbId) in seenImdbIds) continue

                val titleKey = kind to row.normalizedTitle
                val prevYears = seenTitleYears[titleKey]
                val duplicateTitle = prevYears != null && prevYears.any { prevYear ->
                    yearsCompatibleForDedup(prevYear, row.year)
                }
                if (duplicateTitle) continue

                seenRowKeys += rowKey
                if (cand.tmdbId > 0L) seenTmdbIds += (kind to cand.tmdbId)
                if (row.imdbId != null) seenImdbIds += (kind to row.imdbId)
                seenTitleYears.getOrPut(titleKey) { ArrayList(2) }.add(row.year)
                out += rowKey
                if (out.size >= batch.limit) break
            }
            out
        }
    }

    private suspend fun matchKindAcrossBatches(
        scope: VodLibraryScope,
        batches: List<CandidateBatch>,
        confirmedKeysByTmdbId: Map<Long, Set<String>>,
    ): List<Map<Int, MatchedRowPick>> {
        val kind = scope.kind
        val isSeries = kind == Kind.SERIES

        // Compile candidate specs per batch for this kind only.
        val compiledBatches = batches.map { batch ->
            val targets = ArrayList<CompiledCandidate>()
            batch.candidates.forEachIndexed { idx, c ->
                if (c.series == isSeries) {
                    compileCandidate(idx, c, confirmedKeysByTmdbId[c.tmdbId].orEmpty())?.let { targets += it }
                }
            }
            val exclude = batch.exclude?.takeIf { it.detailKey.first == kind }
            val excludeTmdbKeys = exclude?.tmdbId?.takeIf { it > 0L }?.let { confirmedKeysByTmdbId[it] }.orEmpty()
            CompiledBatch(targets = targets, exclude = exclude, excludeTmdbKeys = excludeTmdbKeys)
        }
        if (compiledBatches.all { it.targets.isEmpty() }) {
            return List(batches.size) { emptyMap() }
        }

        // Fast path: reuse valid cached index if already built for this kind + fingerprint.
        val existingIndex = getCachedIndex(scope)
        if (existingIndex != null) {
            return compiledBatches.map { compiled ->
                matchUsingIndex(existingIndex, compiled)
            }
        }

        // Build or stream with a single O(N) keyset-paginated scan!
        val providerPriority = scope.orderedProviderIds.withIndex().associate { (i, id) -> id to i }
        val builtRows = ArrayList<IndexedVodRow>()
        var streamingFallback = false

        // Build streaming lookup tables lazily only if we exceed maxCachedIndexRows.
        var streamingState: StreamingMatchState? = null

        var afterId = 0L
        while (true) {
            coroutineContext.ensureActive()
            val page = readRowsAfter(kind, scope.orderedProviderIds, afterId, pageSize)
            if (page.isEmpty()) break
            for (raw in page) {
                if (scope.lockUnrated && raw.categoryId == null) continue
                val indexed = indexRow(
                    kind = kind,
                    row = raw,
                    providerPriority = providerPriority[raw.providerId] ?: Int.MAX_VALUE,
                    isStremio = raw.providerId in scope.stremioProviderIds,
                ) ?: continue

                if (!streamingFallback) {
                    if (builtRows.size < maxCachedIndexRows) {
                        builtRows += indexed
                    } else {
                        // Ultra-large library (> maxCachedIndexRows): switch to single-pass streaming
                        // so heap stays bounded while finishing all batches in this same scan.
                        streamingFallback = true
                        val state = StreamingMatchState(compiledBatches)
                        for (prev in builtRows) state.consume(prev)
                        builtRows.clear()
                        builtRows.trimToSize()
                        state.consume(indexed)
                        streamingState = state
                    }
                } else {
                    streamingState!!.consume(indexed)
                }
            }
            val nextAfterId = page.last().id
            if (nextAfterId <= afterId || page.size < pageSize) break
            afterId = nextAfterId
        }

        if (!streamingFallback) {
            val index = LibraryKindIndex.fromRows(builtRows)
            putCachedIndex(scope, index)
            return compiledBatches.map { compiled ->
                matchUsingIndex(index, compiled)
            }
        }

        return streamingState!!.finish()
    }

    private fun getCachedIndex(scope: VodLibraryScope): LibraryKindIndex? {
        val currentMs = now()
        synchronized(indexLock) {
            val cached = cachedIndexes[scope.kind] ?: return null
            if (cached.fingerprint == scope.fingerprint && currentMs - cached.builtAtMs < INDEX_TTL_MS) {
                return cached.index
            }
            cachedIndexes.remove(scope.kind)
            return null
        }
    }

    private fun putCachedIndex(scope: VodLibraryScope, index: LibraryKindIndex) {
        synchronized(indexLock) {
            cachedIndexes[scope.kind] = CachedLibraryIndex(
                fingerprint = scope.fingerprint,
                builtAtMs = now(),
                index = index,
            )
        }
    }

    private fun indexRow(
        kind: Kind,
        row: VodMatchRow,
        providerPriority: Int,
        isStremio: Boolean,
    ): IndexedVodRow? {
        val parsed = TitleMatcher.parse(row.name, row.year, row.remoteId)
        val norm = parsed.normalizedTitle
        if (norm.isEmpty()) return null
        val noArticle = TitleMatcher.stripLeadingArticle(norm)
        val imdb = parsed.directImdbId ?: lookupCachedImdbId(kind, row.remoteId, row.name, parsed.year)
        val isSeries = kind == Kind.SERIES
        val primaryScoreKey = tmdbKey(isSeries, row.name, row.year)
        val cleanScoreKey = tmdbKey(isSeries, parsed.cleanTitle, parsed.year)
            ?.takeIf { it != primaryScoreKey }
        return IndexedVodRow(
            id = row.id,
            providerId = row.providerId,
            providerPriority = providerPriority,
            isStremio = isStremio,
            normalizedTitle = norm,
            noArticleTitle = noArticle,
            year = parsed.year,
            imdbId = imdb,
            tmdbScoreKey = primaryScoreKey,
            altTmdbScoreKey = cleanScoreKey,
            qualityRank = detectQualityRank(row.name),
            addedAt = row.addedAt,
        )
    }

    private fun compileCandidate(
        orderIndex: Int,
        c: TmdbMatchCandidate,
        confirmedTmdbKeys: Set<String>,
    ): CompiledCandidate? {
        val parsed = TitleMatcher.parse(c.title, c.year)
        val norm = parsed.normalizedTitle
        val noArticle = TitleMatcher.stripLeadingArticle(norm)
        val altNorm = c.originalTitle
            ?.takeIf { it.isNotBlank() }
            ?.let { TitleMatcher.parse(it, c.year).normalizedTitle }
            ?.takeIf { it.length >= MIN_FALLBACK_TITLE_LEN && it != norm }
        val imdb = c.imdbId?.let { TitleMatcher.extractImdbId(it) }
        if (norm.isEmpty() && altNorm == null && imdb == null && confirmedTmdbKeys.isEmpty()) return null
        return CompiledCandidate(
            orderIndex = orderIndex,
            tmdbId = c.tmdbId,
            year = parsed.year,
            norm = norm,
            noArticle = noArticle.takeIf { it.length >= MIN_FALLBACK_TITLE_LEN && it != norm },
            altNorm = altNorm,
            imdbId = imdb,
            confirmedTmdbKeys = confirmedTmdbKeys,
        )
    }

    private fun matchUsingIndex(
        index: LibraryKindIndex,
        compiled: CompiledBatch,
    ): Map<Int, MatchedRowPick> {
        if (compiled.targets.isEmpty()) return emptyMap()
        val bestByOrder = HashMap<Int, MatchedRowPick>(compiled.targets.size)

        for (target in compiled.targets) {
            var best: MatchedRowPick? = null

            fun consider(row: IndexedVodRow, tier: Int) {
                if (isExcluded(row, compiled.exclude, compiled.excludeTmdbKeys)) return
                val candPick = MatchedRowPick(row = row, matchTier = tier)
                if (best == null || isBetterPick(candPick, best!!)) {
                    best = candPick
                }
            }

            // Tier 1: Confirmed TMDB ID mappings from tmdb_score.
            for (k in target.confirmedTmdbKeys) {
                index.byTmdbKey[k]?.forEach { row ->
                    if (yearCompatibleWithConfirmedId(target.year, row.year)) {
                        consider(row, MATCH_TIER_TMDB_ID)
                    }
                }
            }

            // Tier 2: Verified IMDb ID.
            target.imdbId?.let { imdb ->
                index.byImdbId[imdb]?.forEach { row ->
                    consider(row, MATCH_TIER_IMDB_ID)
                }
            }

            // Tier 3a/3b/3c: Exact normalised title + release year (with strict remake protection).
            if (target.norm.isNotEmpty()) {
                val rows = index.byNormTitle[target.norm]
                if (!rows.isNullOrEmpty()) {
                    val knownYears = index.knownYearsByNorm[target.norm].orEmpty()
                    val hasExactYearInLibrary = target.year != null && target.year in knownYears
                    for (row in rows) {
                        val tier = evaluateTitleYearTier(
                            targetYear = target.year,
                            rowYear = row.year,
                            knownYears = knownYears,
                            hasExactYearInLibrary = hasExactYearInLibrary,
                        )
                        if (tier != null) consider(row, tier)
                    }
                }
            }

            // Tier 3d: Leading-article stripped fallback (conservative, only when exact title missed or lower).
            target.noArticle?.let { na ->
                val rows = index.byNoArticleTitle[na]
                if (!rows.isNullOrEmpty()) {
                    val knownYears = index.knownYearsByNoArticle[na].orEmpty()
                    val hasExactYearInLibrary = target.year != null && target.year in knownYears
                    for (row in rows) {
                        if (row.normalizedTitle == target.norm) continue // already evaluated in Tier 3a-c
                        val baseTier = evaluateTitleYearTier(
                            targetYear = target.year,
                            rowYear = row.year,
                            knownYears = knownYears,
                            hasExactYearInLibrary = hasExactYearInLibrary,
                        )
                        if (baseTier != null && baseTier <= MATCH_TIER_TITLE_NEAR_YEAR) {
                            consider(row, MATCH_TIER_ARTICLE_STRIPPED)
                        } else if (baseTier == MATCH_TIER_TITLE_NO_YEAR && knownYears.size <= 1) {
                            consider(row, MATCH_TIER_ARTICLE_STRIPPED)
                        }
                    }
                }
            }

            // Tier 4: Conservative alternative-title match (original_title / original_name).
            target.altNorm?.let { alt ->
                val rows = index.byNormTitle[alt]
                if (!rows.isNullOrEmpty()) {
                    val knownYears = index.knownYearsByNorm[alt].orEmpty()
                    val hasExactYearInLibrary = target.year != null && target.year in knownYears
                    for (row in rows) {
                        val baseTier = evaluateTitleYearTier(
                            targetYear = target.year,
                            rowYear = row.year,
                            knownYears = knownYears,
                            hasExactYearInLibrary = hasExactYearInLibrary,
                        )
                        if (baseTier != null) {
                            consider(row, MATCH_TIER_ALT_TITLE)
                        }
                    }
                }
            }

            if (best != null) {
                bestByOrder[target.orderIndex] = best!!
            }
        }
        return bestByOrder
    }

    /**
     * Single-pass streaming matcher for ultra-large catalogues (> [maxCachedIndexRows] rows).
     * Retains only candidate lookup tables and winning picks per target, keeping heap usage tiny.
     */
    private inner class StreamingMatchState(
        private val compiledBatches: List<CompiledBatch>,
    ) {
        private val byTmdbKey = HashMap<String, MutableList<Pair<Int, CompiledCandidate>>>()
        private val byImdbId = HashMap<String, MutableList<Pair<Int, CompiledCandidate>>>()
        private val byNorm = HashMap<String, MutableList<Pair<Int, CompiledCandidate>>>()
        private val byNoArticle = HashMap<String, MutableList<Pair<Int, CompiledCandidate>>>()
        private val byAltNorm = HashMap<String, MutableList<Pair<Int, CompiledCandidate>>>()

        // Track observed known years only for candidate-relevant titles to preserve remake protection.
        private val observedYearsByNorm = HashMap<String, MutableSet<Int>>()
        private val observedYearsByNoArticle = HashMap<String, MutableSet<Int>>()

        // Deferred weak/no-year candidates per (batchIdx, orderIndex) so remake checks resolve after the scan.
        private val bestByBatch = List(compiledBatches.size) { HashMap<Int, MatchedRowPick>() }
        private val unyearedCandidates = List(compiledBatches.size) { HashMap<Int, MutableList<Pair<IndexedVodRow, Int>>>() }

        init {
            compiledBatches.forEachIndexed { batchIdx, batch ->
                for (t in batch.targets) {
                    val ref = batchIdx to t
                    for (k in t.confirmedTmdbKeys) byTmdbKey.getOrPut(k) { ArrayList(2) }.add(ref)
                    t.imdbId?.let { byImdbId.getOrPut(it) { ArrayList(2) }.add(ref) }
                    if (t.norm.isNotEmpty()) byNorm.getOrPut(t.norm) { ArrayList(2) }.add(ref)
                    t.noArticle?.let { byNoArticle.getOrPut(it) { ArrayList(2) }.add(ref) }
                    t.altNorm?.let { byAltNorm.getOrPut(it) { ArrayList(2) }.add(ref) }
                }
            }
        }

        fun consume(row: IndexedVodRow) {
            if (row.year != null) {
                if (byNorm.containsKey(row.normalizedTitle) || byAltNorm.containsKey(row.normalizedTitle)) {
                    observedYearsByNorm.getOrPut(row.normalizedTitle) { HashSet(2) }.add(row.year)
                }
                if (byNoArticle.containsKey(row.noArticleTitle)) {
                    observedYearsByNoArticle.getOrPut(row.noArticleTitle) { HashSet(2) }.add(row.year)
                }
            }

            fun offer(batchIdx: Int, target: CompiledCandidate, tier: Int, deferRemakeCheck: Boolean = false) {
                val batch = compiledBatches[batchIdx]
                if (isExcluded(row, batch.exclude, batch.excludeTmdbKeys)) return
                if (deferRemakeCheck) {
                    val list = unyearedCandidates[batchIdx].getOrPut(target.orderIndex) { ArrayList(2) }
                    val newPick = MatchedRowPick(row, tier)
                    if (list.size < 8) {
                        list += (row to tier)
                    } else {
                        var worstIdx = -1
                        var worstPick: MatchedRowPick? = null
                        for (i in list.indices) {
                            val existing = MatchedRowPick(list[i].first, list[i].second)
                            if (worstPick == null || isBetterPick(worstPick, existing)) {
                                worstPick = existing
                                worstIdx = i
                            }
                        }
                        if (worstIdx >= 0 && worstPick != null && isBetterPick(newPick, worstPick)) {
                            list[worstIdx] = row to tier
                        }
                    }
                    return
                }
                val map = bestByBatch[batchIdx]
                val pick = MatchedRowPick(row, tier)
                val prev = map[target.orderIndex]
                if (prev == null || isBetterPick(pick, prev)) {
                    map[target.orderIndex] = pick
                }
            }

            // Tier 1: Confirmed TMDB key
            row.tmdbScoreKey?.let { key ->
                byTmdbKey[key]?.forEach { (bIdx, t) ->
                    if (yearCompatibleWithConfirmedId(t.year, row.year)) offer(bIdx, t, MATCH_TIER_TMDB_ID)
                }
            }
            row.altTmdbScoreKey?.let { key ->
                byTmdbKey[key]?.forEach { (bIdx, t) ->
                    if (yearCompatibleWithConfirmedId(t.year, row.year)) offer(bIdx, t, MATCH_TIER_TMDB_ID)
                }
            }

            // Tier 2: Verified IMDb ID
            row.imdbId?.let { imdb ->
                byImdbId[imdb]?.forEach { (bIdx, t) -> offer(bIdx, t, MATCH_TIER_IMDB_ID) }
            }

            // Tier 3: Exact normalised title
            byNorm[row.normalizedTitle]?.forEach { (bIdx, t) ->
                when {
                    t.year != null && row.year != null -> {
                        val diff = abs(t.year - row.year)
                        if (diff == 0) offer(bIdx, t, MATCH_TIER_TITLE_EXACT_YEAR)
                        else if (diff == 1) offer(bIdx, t, MATCH_TIER_TITLE_NEAR_YEAR, deferRemakeCheck = true)
                    }
                    else -> offer(bIdx, t, MATCH_TIER_TITLE_NO_YEAR, deferRemakeCheck = true)
                }
            }

            // Tier 3d: Article-stripped
            byNoArticle[row.noArticleTitle]?.forEach { (bIdx, t) ->
                if (row.normalizedTitle != t.norm) {
                    if (t.year != null && row.year != null) {
                        val diff = abs(t.year - row.year)
                        if (diff == 0) offer(bIdx, t, MATCH_TIER_ARTICLE_STRIPPED)
                        else if (diff == 1) offer(bIdx, t, MATCH_TIER_ARTICLE_STRIPPED, deferRemakeCheck = true)
                    } else {
                        offer(bIdx, t, MATCH_TIER_ARTICLE_STRIPPED, deferRemakeCheck = true)
                    }
                }
            }

            // Tier 4: Alternative title
            byAltNorm[row.normalizedTitle]?.forEach { (bIdx, t) ->
                if (t.year != null && row.year != null) {
                    val diff = abs(t.year - row.year)
                    if (diff == 0) offer(bIdx, t, MATCH_TIER_ALT_TITLE)
                    else if (diff == 1) offer(bIdx, t, MATCH_TIER_ALT_TITLE, deferRemakeCheck = true)
                } else {
                    offer(bIdx, t, MATCH_TIER_ALT_TITLE, deferRemakeCheck = true)
                }
            }
        }

        fun finish(): List<Map<Int, MatchedRowPick>> {
            compiledBatches.forEachIndexed { batchIdx, batch ->
                val targetByOrder = batch.targets.associateBy { it.orderIndex }
                val map = bestByBatch[batchIdx]
                for ((orderIdx, deferred) in unyearedCandidates[batchIdx]) {
                    val target = targetByOrder[orderIdx] ?: continue
                    for ((row, tier) in deferred) {
                        val knownYears = if (tier == MATCH_TIER_ARTICLE_STRIPPED) {
                            observedYearsByNoArticle[row.noArticleTitle].orEmpty()
                        } else {
                            observedYearsByNorm[row.normalizedTitle].orEmpty()
                        }
                        val hasExact = target.year != null && target.year in knownYears
                        val validated = evaluateTitleYearTier(
                            targetYear = target.year,
                            rowYear = row.year,
                            knownYears = knownYears,
                            hasExactYearInLibrary = hasExact,
                        )
                        if (validated != null) {
                            val effectiveTier = when (tier) {
                                MATCH_TIER_ARTICLE_STRIPPED -> MATCH_TIER_ARTICLE_STRIPPED
                                MATCH_TIER_ALT_TITLE -> MATCH_TIER_ALT_TITLE
                                else -> validated
                            }
                            val pick = MatchedRowPick(row, effectiveTier)
                            val prev = map[orderIdx]
                            if (prev == null || isBetterPick(pick, prev)) {
                                map[orderIdx] = pick
                            }
                        }
                    }
                }
            }
            return bestByBatch
        }
    }

    private data class CachedLibraryIndex(
        val fingerprint: String,
        val builtAtMs: Long,
        val index: LibraryKindIndex,
    )

    private data class CompiledBatch(
        val targets: List<CompiledCandidate>,
        val exclude: ExcludeTitleSpec?,
        val excludeTmdbKeys: Set<String>,
    )

    private data class CompiledCandidate(
        val orderIndex: Int,
        val tmdbId: Long,
        val year: Int?,
        val norm: String,
        val noArticle: String?,
        val altNorm: String?,
        val imdbId: String?,
        val confirmedTmdbKeys: Set<String>,
    )

    private data class IndexedVodRow(
        val id: Long,
        val providerId: Long,
        val providerPriority: Int,
        val isStremio: Boolean,
        val normalizedTitle: String,
        val noArticleTitle: String,
        val year: Int?,
        val imdbId: String?,
        val tmdbScoreKey: String?,
        val altTmdbScoreKey: String?,
        val qualityRank: Int,
        val addedAt: Long,
    )

    private data class MatchedRowPick(
        val row: IndexedVodRow,
        val matchTier: Int,
    )

    private class LibraryKindIndex(
        val byTmdbKey: Map<String, List<IndexedVodRow>>,
        val byImdbId: Map<String, List<IndexedVodRow>>,
        val byNormTitle: Map<String, List<IndexedVodRow>>,
        val byNoArticleTitle: Map<String, List<IndexedVodRow>>,
        val knownYearsByNorm: Map<String, Set<Int>>,
        val knownYearsByNoArticle: Map<String, Set<Int>>,
    ) {
        companion object {
            fun fromRows(rows: List<IndexedVodRow>): LibraryKindIndex {
                val byTmdbKey = HashMap<String, MutableList<IndexedVodRow>>(rows.size)
                val byImdbId = HashMap<String, MutableList<IndexedVodRow>>(rows.size / 4 + 1)
                val byNormTitle = HashMap<String, MutableList<IndexedVodRow>>(rows.size)
                val byNoArticleTitle = HashMap<String, MutableList<IndexedVodRow>>(rows.size)
                val knownYearsByNorm = HashMap<String, MutableSet<Int>>(rows.size / 2 + 1)
                val knownYearsByNoArticle = HashMap<String, MutableSet<Int>>(rows.size / 2 + 1)

                for (r in rows) {
                    r.tmdbScoreKey?.let { byTmdbKey.getOrPut(it) { ArrayList(2) }.add(r) }
                    r.altTmdbScoreKey?.let { byTmdbKey.getOrPut(it) { ArrayList(2) }.add(r) }
                    r.imdbId?.let { byImdbId.getOrPut(it) { ArrayList(2) }.add(r) }
                    byNormTitle.getOrPut(r.normalizedTitle) { ArrayList(2) }.add(r)
                    if (r.noArticleTitle.length >= MIN_FALLBACK_TITLE_LEN) {
                        byNoArticleTitle.getOrPut(r.noArticleTitle) { ArrayList(2) }.add(r)
                    }
                    if (r.year != null) {
                        knownYearsByNorm.getOrPut(r.normalizedTitle) { HashSet(2) }.add(r.year)
                        if (r.noArticleTitle.length >= MIN_FALLBACK_TITLE_LEN) {
                            knownYearsByNoArticle.getOrPut(r.noArticleTitle) { HashSet(2) }.add(r.year)
                        }
                    }
                }
                return LibraryKindIndex(
                    byTmdbKey = byTmdbKey,
                    byImdbId = byImdbId,
                    byNormTitle = byNormTitle,
                    byNoArticleTitle = byNoArticleTitle,
                    knownYearsByNorm = knownYearsByNorm,
                    knownYearsByNoArticle = knownYearsByNoArticle,
                )
            }
        }
    }

    companion object {
        const val MAX_CACHED_INDEX_ROWS = 35_000
        const val DEFAULT_PAGE_SIZE = 2_000
        private const val INDEX_TTL_MS = 5 * 60_000L
        private const val TMDB_ID_SQL_CHUNK = 500
        private const val MIN_FALLBACK_TITLE_LEN = 3

        private const val MATCH_TIER_TMDB_ID = 0
        private const val MATCH_TIER_IMDB_ID = 1
        private const val MATCH_TIER_TITLE_EXACT_YEAR = 2
        private const val MATCH_TIER_TITLE_NEAR_YEAR = 3
        private const val MATCH_TIER_TITLE_NO_YEAR = 4
        private const val MATCH_TIER_ARTICLE_STRIPPED = 5
        private const val MATCH_TIER_ALT_TITLE = 6

        private val QUALITY_4K = Regex("""(?i)(?:^|[\s\[\(\|/\-–—])(?:4K|2160P|UHD|8K)(?:$|[\s\]\)\|/\-–—])""")
        private val QUALITY_FHD = Regex("""(?i)(?:^|[\s\[\(\|/\-–—])(?:FHD|1080P)(?:$|[\s\]\)\|/\-–—])""")
        private val QUALITY_HD = Regex("""(?i)(?:^|[\s\[\(\|/\-–—])(?:HD|720P)(?:$|[\s\]\)\|/\-–—])""")
        private val QUALITY_SD = Regex("""(?i)(?:^|[\s\[\(\|/\-–—])(?:SD|480P|CAM|TS)(?:$|[\s\]\)\|/\-–—])""")

        internal fun detectQualityRank(rawName: String): Int = when {
            QUALITY_4K.containsMatchIn(rawName) -> 4
            QUALITY_FHD.containsMatchIn(rawName) -> 3
            QUALITY_HD.containsMatchIn(rawName) -> 2
            QUALITY_SD.containsMatchIn(rawName) -> 0
            else -> 1
        }

        private fun evaluateTitleYearTier(
            targetYear: Int?,
            rowYear: Int?,
            knownYears: Set<Int>,
            hasExactYearInLibrary: Boolean,
        ): Int? {
            if (targetYear != null && rowYear != null) {
                val diff = abs(targetYear - rowYear)
                return when {
                    diff == 0 -> MATCH_TIER_TITLE_EXACT_YEAR
                    diff == 1 && !hasExactYearInLibrary -> MATCH_TIER_TITLE_NEAR_YEAR
                    else -> null // Strict remake protection: reject mismatched release years
                }
            }
            if (targetYear != null && rowYear == null) {
                // Allow missing year in playlist (e.g. "UK | The Truman Show") ONLY when the library
                // does not exclusively hold a conflicting-year remake of the same title.
                val hasCompatibleOrNoKnownYears = knownYears.isEmpty() || knownYears.any { abs(it - targetYear) <= 1 }
                return if (hasCompatibleOrNoKnownYears) MATCH_TIER_TITLE_NO_YEAR else null
            }
            // targetYear == null: accept only when the library has at most one release year for this title.
            return if (knownYears.size <= 1) MATCH_TIER_TITLE_NO_YEAR else null
        }

        private fun yearCompatibleWithConfirmedId(targetYear: Int?, rowYear: Int?): Boolean {
            if (targetYear == null || rowYear == null) return true
            return abs(targetYear - rowYear) <= 1
        }

        private fun yearsCompatibleForDedup(y1: Int?, y2: Int?): Boolean {
            if (y1 == null || y2 == null) return true
            return abs(y1 - y2) <= 1
        }

        private fun isExcluded(
            row: IndexedVodRow,
            exclude: ExcludeTitleSpec?,
            excludeTmdbKeys: Set<String>,
        ): Boolean {
            if (exclude == null) return false
            if (row.id == exclude.detailKey.second) return true
            if (exclude.imdbId != null && row.imdbId == exclude.imdbId) return true
            if (excludeTmdbKeys.isNotEmpty() && (row.tmdbScoreKey in excludeTmdbKeys || row.altTmdbScoreKey in excludeTmdbKeys)) {
                return true
            }
            val exNorm = exclude.normalizedTitle
            if (!exNorm.isNullOrEmpty() && row.normalizedTitle == exNorm && yearsCompatibleForDedup(row.year, exclude.year)) {
                return true
            }
            val exNoArt = exclude.noArticleTitle
            if (!exNoArt.isNullOrEmpty() && exNoArt.length >= MIN_FALLBACK_TITLE_LEN &&
                row.noArticleTitle == exNoArt && exclude.year != null && row.year == exclude.year
            ) {
                return true
            }
            return false
        }

        private fun isBetterPick(candidate: MatchedRowPick, current: MatchedRowPick): Boolean {
            // 1) IPTV / active playlists ALWAYS outrank Stremio so Matflix TV titles take priority.
            if (candidate.row.isStremio != current.row.isStremio) {
                return !candidate.row.isStremio
            }
            // 2) Within same source tier, stronger match tier wins (TMDB ID > IMDb ID > exact title+year > ...).
            if (candidate.matchTier != current.matchTier) {
                return candidate.matchTier < current.matchTier
            }
            // 3) Active playlist before secondary playlists.
            if (candidate.row.providerPriority != current.row.providerPriority) {
                return candidate.row.providerPriority < current.row.providerPriority
            }
            // 4) Higher quality variant within the same playlist (4K > FHD > HD > plain > SD).
            if (candidate.row.qualityRank != current.row.qualityRank) {
                return candidate.row.qualityRank > current.row.qualityRank
            }
            // 5) Newer addedAt, then deterministic lower row ID.
            if (candidate.row.addedAt != current.row.addedAt) {
                return candidate.row.addedAt > current.row.addedAt
            }
            return candidate.row.id < current.row.id
        }
    }
}
