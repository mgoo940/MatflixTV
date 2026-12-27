package com.matflixtv.app.data.catalogue

import com.matflixtv.app.data.db.PopularRow
import com.matflixtv.app.data.logos.compactKey
import com.matflixtv.app.data.logos.logoKey
import com.matflixtv.app.data.repo.CatchUpMatcher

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

private data class PopularCandidateMatch(
    val row: PopularRow,
    val country: String?,
    val primaryKey: String?,
    val fallbackKey: String?,
    val quality: String?,
)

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
    val named = rows.parallelStream().map<PopularCandidateMatch?> { r ->
        if (isHeaderChannel(r.name)) return@map null
        val prefixCountry = iso(detectCountry(r.name))
        val catCountry = iso(r.country)
        val isUkCat = CatchUpMatcher.isUkCategory(r.categoryName)
        val country = prefixCountry ?: catCountry ?: if (isUkCat) "GB" else null
        if (country != null && country !in byCountry) return@map null

        val isUkContext = country == "GB" || (country == null && isUkCat)
        val ukIdentity = if (isUkContext) {
            CatchUpMatcher.popularChannelIdentity(r.name, r.categoryName, r.country)
        } else {
            null
        }
        // Timeshift channels (+1, +2, +24) must never be selected as a primary popular channel.
        if (ukIdentity?.hasTimeshift == true) return@map null

        val strippedForLogo = CatchUpMatcher.stripLeadingChannelNumberPreservingCountry(
            r.name,
            allowUkNumericAlias = isUkContext,
        )
        val lk = logoKey(strippedForLogo)
        val logoCompact = lk?.key?.replace("-", "")?.takeIf { it.isNotEmpty() }
        val primaryKey = ukIdentity?.compactKey ?: logoCompact
        val fallbackKey = if (ukIdentity?.compactKey != null && logoCompact != ukIdentity.compactKey) logoCompact else null
        if (primaryKey == null && fallbackKey == null) return@map null

        // Preserve UHD/4K classification whenever detected by either path so 4K never outranks standard/HD copies.
        val quality = when {
            ukIdentity?.quality == "uhd" || lk?.quality == "uhd" -> "uhd"
            ukIdentity?.quality == "hd" || lk?.quality == "hd" -> "hd"
            else -> null
        }
        PopularCandidateMatch(r, country, primaryKey, fallbackKey, quality)
    }.collect(java.util.stream.Collectors.toList())
    for (n in named) {
        if (n == null) continue
        val r = n.row
        val country = n.country
        fun lookup(key: String?): PopularChannel? = key?.let { k ->
            if (country != null) byCountry[country]?.get(k) else unplaced(k)
        }
        val hit = lookup(n.primaryKey) ?: lookup(n.fallbackKey) ?: continue
        val skyTier = if (hit.country == "GB") {
            r.categoryName?.let { catName ->
                com.matflixtv.app.ui.live.ukSkyTvMatchTier(catName)
                    ?: if (CatchUpMatcher.isUkSkyTvCategory(catName)) 2 else null
            }
        } else {
            null
        }
        // Exact UK selection priority:
        // 1. HD/FHD channel from UK | SKY TV (ranks 0..1)
        // 2. Other non-4K channel from UK | SKY TV (ranks 2..3)
        // 3. HD/FHD equivalent from another eligible category (rank 4)
        // 4. Other eligible standard-quality equivalents (rank 5)
        // 5. 4K equivalents only as fallback (ranks 6..8)
        val rank = when (n.quality) {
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
