package com.matflixtv.app.data.catalogue

import com.matflixtv.app.data.db.PopularRow
import com.matflixtv.app.data.logos.compactKey
import com.matflixtv.app.data.logos.logoKey

/** The categories of assets/popular_channels.txt, in the order shown. */
enum class PopularKind { ENTERTAINMENT, SPORTS, NEWS, KIDS, MOVIES, DOCUMENTARIES, MUSIC }

/** One line of assets/popular_channels.txt; [logo] is a tv-logos path (`countries/…`). */
class PopularChannel(val country: String, val kind: PopularKind, val name: String, val keys: List<String>, val logo: String?)

/** A well-known channel the playlist has: its best copy. */
data class PopularPick(val channelId: Long, val kind: PopularKind, val name: String, val logo: String?)
data class PopularCountry(val country: String, val picks: List<PopularPick>)

fun parsePopular(text: String): List<PopularChannel> {
    var country = ""
    return text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && it[0] != '#' }.mapNotNull { line ->
        if (line[0] == '[') { country = line.trim('[', ']'); return@mapNotNull null }
        val (kind, name, others, logo) = line.split('|')
        PopularChannel(country, PopularKind.valueOf(kind.uppercase()), name,
            (listOf(name) + others.split(',')).mapNotNull { compactKey(it) }.distinct(), logo.ifEmpty { null }?.let { "countries/$it" })
    }.toList()
}

/**
 * The [table]'s channels that [rows] (in the playlist's order) has, by country: the TV's country first, then the ones with
 * most matches. A channel's country is its own prefix's ("UK: BBC One"), else its category's. Without one it counts for the TV's country,
 * else for the only country that has such a channel.
 */
fun findPopular(rows: List<PopularRow>, table: List<PopularChannel>, tvCountry: String?): List<PopularCountry> {
    val byCountry = table.groupBy { it.country }.mapValues { (_, cs) -> HashMap<String, PopularChannel>().apply { cs.forEach { c -> c.keys.forEach { putIfAbsent(it, c) } } } }
    fun iso(c: String?) = c?.takeIf { ':' !in it }
    fun unplaced(key: String): PopularChannel? = byCountry[tvCountry]?.get(key)
        // Short names ("5", "Max") mean too many things elsewhere.
        ?: key.takeIf { it.length >= 4 }?.let { k -> byCountry.values.mapNotNull { it[k] }.singleOrNull() }
    val best = HashMap<PopularChannel, Pair<Int, Long>>() // rank, channel
    // The names on every core (47k take 20 s on one of a Chromecast's); the choosing below in the playlist's order.
    val named = rows.parallelStream().map<Triple<PopularRow, String?, com.matflixtv.app.data.logos.LogoKey>?> { r ->
        val country = if (isHeaderChannel(r.name)) return@map null else iso(detectCountry(r.name)) ?: iso(r.country)
        if (country != null && country !in byCountry) null else logoKey(r.name)?.let { Triple(r, country, it) }
    }.collect(java.util.stream.Collectors.toList())
    for (n in named) {
        val (r, country, k) = n ?: continue
        val key = k.key.replace("-", "")
        val hit = (if (country != null) byCountry[country]?.get(key) else unplaced(key)) ?: continue
        val skyTier = if (hit.country == "GB") r.categoryName?.let { com.matflixtv.app.ui.live.ukSkyTvMatchTier(it) } else null
        // UK channels prefer visible UK | SKY TV copies (HD/FHD first, then other non-4K), then fall back
        // to the best matching copy from another eligible category (HD/FHD, non-4K, then 4K last).
        val rank = when (k.quality) {
            "hd" -> when (skyTier) {
                1 -> 0
                2 -> 1
                else -> 4
            }
            null -> when (skyTier) {
                1 -> 2
                2 -> 3
                else -> 5
            }
            else -> when (skyTier) {
                1 -> 6
                2 -> 7
                else -> 8
            }
        }
        if (rank < (best[hit]?.first ?: Int.MAX_VALUE)) best[hit] = rank to r.id
    }
    return table.mapNotNull { c -> best[c]?.let { c to PopularPick(it.second, c.kind, c.name, c.logo) } }
        .groupBy({ it.first.country }, { it.second }).map { PopularCountry(it.key, it.value) }
        .sortedWith(compareByDescending<PopularCountry> { it.country == tvCountry }.thenByDescending { it.picks.size })
}
