package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.addons.TmdbTitleEntity
import com.matflixtv.app.data.addons.tmdbKey
import com.matflixtv.app.data.db.TitleRow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The cached title for a library [key]; a key with no year ("MOVIE|alien|") takes the most popular of that name. */
private fun resolver(cache: Map<String, TmdbTitleEntity>): (String) -> TmdbTitleEntity? {
    val byName = HashMap<String, TmdbTitleEntity>(cache.size)
    for (e in cache.values) {
        val n = e.key.substringBeforeLast('|')
        if ((byName[n]?.popularity ?: -1.0) < e.popularity) byName[n] = e
    }
    return { k -> cache[k] ?: if (k.endsWith('|')) byName[k.dropLast(1)] else null }
}

/** Parses comma-separated genre ids without allocating intermediate split Lists. */
private inline fun forEachGenreId(genres: String, action: (Int) -> Unit) {
    val len = genres.length
    var acc = 0
    var hasDigit = false
    for (i in 0 until len) {
        val c = genres[i]
        if (c in '0'..'9') {
            acc = acc * 10 + (c - '0')
            hasDigit = true
        } else if (c == ',') {
            if (hasDigit) { action(acc); acc = 0; hasDigit = false }
        }
    }
    if (hasDigit) action(acc)
}

/** Automatic library: genre id → item ids, most popular first, each title once (the first playlist's), at most [limit]. */
fun genreIndex(titles: List<TitleRow>, cache: Map<String, TmdbTitleEntity>, series: Boolean, limit: Int = VodViewModel.GRID_LIMIT): Map<Int, List<Long>> {
    val find = resolver(cache)
    val seen = HashSet<String>()
    val out = HashMap<Int, MutableList<Pair<Double, Long>>>()
    for (r in titles) {
        val e = tmdbKey(series, r.name, r.year)?.let(find) ?: continue
        if (e.genres.isEmpty() || !seen.add(e.key)) continue
        forEachGenreId(e.genres) { g -> out.getOrPut(g) { ArrayList() } += e.popularity to r.id }
    }
    return out.mapValues { (_, l) -> l.sortedByDescending { it.first }.take(limit).map { it.second } }
}

/** Trending: the library's ids for [trending] keys, in that order, each once; a library title with no year matches by name. */
fun trendingIds(titles: List<TitleRow>, trending: List<String>, series: Boolean): List<Long> {
    if (trending.isEmpty()) return emptyList()
    val byKey = HashMap<String, Long>()
    for (r in titles) tmdbKey(series, r.name, r.year)?.let { byKey.putIfAbsent(it, r.id) }
    return trending.mapNotNull { t -> byKey[t] ?: byKey[t.substringBeforeLast('|') + "|"] }.distinct()
}

/**
 * Single-pass paginated builder for BOTH Automatic Library genres and Trending so huge catalogues
 * (100k+ movies/series) are processed in small pages without allocating full `List<TitleRow>` snapshots.
 */
internal suspend fun buildAutoCategoriesPaged(
    series: Boolean,
    library: Boolean,
    allPlaylists: Boolean,
    activeProviderId: Long,
    cache: Map<String, TmdbTitleEntity>,
    trendingKeys: List<String>,
    pageSize: Int = 2_000,
    limit: Int = VodViewModel.GRID_LIMIT,
    readPage: suspend (limit: Int, offset: Int) -> List<TitleRow>,
): Pair<Map<Int, List<Long>>, List<Long>> {
    val find = if (library && cache.isNotEmpty()) resolver(cache) else null
    val seenGenreKey = if (find != null) HashSet<String>(minOf(cache.size, 8192)) else null
    val genreOut = if (find != null) HashMap<Int, MutableList<Pair<Double, Long>>>() else null
    val wantTrending = trendingKeys.isNotEmpty()
    val trendingTargets = if (wantTrending) {
        HashSet<String>(trendingKeys.size * 2).apply {
            for (t in trendingKeys) {
                add(t)
                add(t.substringBeforeLast('|') + "|")
            }
        }
    } else null
    val trendingByKey = if (wantTrending) HashMap<String, Long>(trendingKeys.size * 2) else null

    var offset = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val page = readPage(pageSize, offset)
        if (page.isEmpty()) break
        for (r in page) {
            val k = tmdbKey(series, r.name, r.year) ?: continue
            if (trendingByKey != null && trendingTargets != null && k in trendingTargets) {
                trendingByKey.putIfAbsent(k, r.id)
            }
            if (find != null && seenGenreKey != null && genreOut != null && (allPlaylists || r.providerId == activeProviderId)) {
                val e = find(k)
                if (e != null && e.genres.isNotEmpty() && seenGenreKey.add(e.key)) {
                    forEachGenreId(e.genres) { g -> genreOut.getOrPut(g) { ArrayList() } += e.popularity to r.id }
                }
            }
        }
        if (page.size < pageSize) break
        offset += page.size
    }

    val genres = genreOut?.mapValues { (_, l) -> l.sortedByDescending { it.first }.take(limit).map { it.second } }.orEmpty()
    val trending = if (trendingByKey == null) emptyList() else {
        trendingKeys.mapNotNull { t -> trendingByKey[t] ?: trendingByKey[t.substringBeforeLast('|') + "|"] }.distinct()
    }
    return genres to trending
}
