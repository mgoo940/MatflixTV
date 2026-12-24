package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.addons.TmdbTitleEntity
import com.matflixtv.app.data.addons.tmdbKey
import com.matflixtv.app.data.db.TitleRow

/** The cached title for a library [key]; a key with no year ("MOVIE|alien|") takes the most popular of that name. */
private fun resolver(cache: Map<String, TmdbTitleEntity>): (String) -> TmdbTitleEntity? {
    val byName = HashMap<String, TmdbTitleEntity>()
    for (e in cache.values) { val n = e.key.substringBeforeLast('|'); if ((byName[n]?.popularity ?: -1.0) < e.popularity) byName[n] = e }
    return { k -> cache[k] ?: if (k.endsWith('|')) byName[k.dropLast(1)] else null }
}

/** Automatic library: genre id → item ids, most popular first, each title once (the first playlist's), at most [limit]. */
fun genreIndex(titles: List<TitleRow>, cache: Map<String, TmdbTitleEntity>, series: Boolean, limit: Int = VodViewModel.GRID_LIMIT): Map<Int, List<Long>> {
    val find = resolver(cache)
    val seen = HashSet<String>()
    val out = HashMap<Int, MutableList<Pair<Double, Long>>>()
    for (r in titles) {
        val e = tmdbKey(series, r.name, r.year)?.let(find) ?: continue
        if (e.genres.isEmpty() || !seen.add(e.key)) continue
        for (g in e.genres.split(',')) g.toIntOrNull()?.let { out.getOrPut(it) { ArrayList() } += e.popularity to r.id }
    }
    return out.mapValues { (_, l) -> l.sortedByDescending { it.first }.take(limit).map { it.second } }
}

/** Trending: the library's ids for [trending] keys, in that order, each once; a library title with no year matches by name. */
fun trendingIds(titles: List<TitleRow>, trending: List<String>, series: Boolean): List<Long> {
    val byKey = HashMap<String, Long>()
    for (r in titles) tmdbKey(series, r.name, r.year)?.let { byKey.putIfAbsent(it, r.id) }
    return trending.mapNotNull { t -> byKey[t] ?: byKey[t.substringBeforeLast('|') + "|"] }.distinct()
}
