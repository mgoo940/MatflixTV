package com.matflixtv.app.data.search

import com.matflixtv.app.data.addons.ParsedTitle
import com.matflixtv.app.data.addons.TitleMatcher
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import java.util.concurrent.ConcurrentHashMap

/** Origin category shown in the unified Choose Source selector. */
enum class PlaybackOrigin {
    MATFLIX_TV,
    STREMIO,
}

/** One playable source attached to a unified movie or series search result. */
data class UnifiedSourceOption(
    val origin: PlaybackOrigin,
    val item: VodItem,
    /** Original quality/format variant label (e.g. "4K", "FHD", "HD") for distinguishing multiple IPTV sources. */
    val variantLabel: String? = null,
    /** Higher rank = preferred IPTV stream when multiple quality variants exist. */
    val qualityRank: Int = 0,
    /** Optional provider display name for disambiguating identical variants across multiple playlists. */
    val providerName: String? = null,
)

/**
 * Unified representation of a movie or series that may be backed by one or more IPTV playlist
 * variants (MatflixTV) and/or a Stremio catalogue entry.
 *
 * [primary] is always the preferred IPTV item when IPTV sources exist (preserving its exact original
 * playlist title, Room id, categoryId and poster), or the Stremio item for Stremio-only titles.
 */
data class UnifiedVodGroup(
    val primary: VodItem,
    val iptvSources: List<UnifiedSourceOption>,
    val stremioSources: List<UnifiedSourceOption>,
) {
    val hasIptv: Boolean get() = iptvSources.isNotEmpty()
    val hasStremio: Boolean get() = stremioSources.isNotEmpty()
    val hasMultipleSources: Boolean get() = iptvSources.size + stremioSources.size > 1 || stremioSources.isNotEmpty()
    val allSources: List<UnifiedSourceOption> get() = iptvSources + stremioSources
}

/** Output of merging local and remote Stremio search results for a single VOD kind. */
data class UnifiedVodMergeResult(
    val section: Section<VodItem>,
    val groupsByKey: Map<Pair<Kind, Long>, UnifiedVodGroup>,
)

/** Playable source entry for a single series episode matched by `(season, number)`. */
data class UnifiedEpisodeChoice(
    val origin: PlaybackOrigin,
    val sourceItem: VodItem,
    val episode: Episode,
    val variantLabel: String? = null,
    val providerName: String? = null,
)

/** All sources that actually have a specific `(season, number)` episode. */
data class UnifiedEpisodeSources(
    val iptvChoices: List<UnifiedEpisodeChoice>,
    val stremioChoice: UnifiedEpisodeChoice?,
) {
    val hasMultipleSources: Boolean get() = iptvChoices.size + (if (stremioChoice != null) 1 else 0) > 1 || stremioChoice != null
    val hasIptv: Boolean get() = iptvChoices.isNotEmpty()
    val hasStremio: Boolean get() = stremioChoice != null
}

/** Merged episode list for a unified series plus per-episode source availability keyed by `(season, number)`. */
data class MergedSeriesEpisodes(
    val episodes: List<Episode>,
    val sourcesByEpisode: Map<Pair<Int, Int>, UnifiedEpisodeSources>,
)

/**
 * Lightweight in-memory registry mapping active unified search results to their [UnifiedVodGroup]
 * so [com.matflixtv.app.ui.vod.VodDetailScreen] and [com.matflixtv.app.ui.vod.VodViewModel] can
 * offer unified source selection without creating duplicate Room entries or changing navigation routes.
 */
class UnifiedVodSourceRegistry {
    private val byDetailKey = ConcurrentHashMap<Pair<Kind, Long>, UnifiedVodGroup>()
    private val byRemoteKey = ConcurrentHashMap<String, UnifiedVodGroup>()

    fun registerAll(groups: Map<Pair<Kind, Long>, UnifiedVodGroup>) {
        if (groups.isEmpty()) return
        if (byDetailKey.size > MAX_ENTRIES) {
            byDetailKey.clear()
            byRemoteKey.clear()
        }
        groups.forEach { (key, group) ->
            byDetailKey[key] = group
            byRemoteKey[remoteKey(group.primary)] = group
        }
    }

    fun get(item: VodItem): UnifiedVodGroup? =
        byDetailKey[item.detailKey] ?: byRemoteKey[remoteKey(item)]

    fun clear() {
        byDetailKey.clear()
        byRemoteKey.clear()
    }

    private fun remoteKey(item: VodItem): String = "${item.providerId}:${item.kind}:${item.remoteId}"

    private companion object {
        const val MAX_ENTRIES = 1_000
    }
}

private val QUALITY_8K = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(8K|4320p)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val QUALITY_4K = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(4K|UHD|2160p)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val QUALITY_FHD = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(FHD|1080p)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val QUALITY_HD = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(HD|720p)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val QUALITY_SD = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(SD|480p)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val QUALITY_CAM = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(CAM|HDCAM|TS)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val TAG_HDR_DV = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(DV|DOLBY\s+VISION|HDR10\+?|HDR)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val TAG_SPECIAL = Regex("""(?i)(?:^|[\s\[\(\|\-–—/_.:•·])(IMAX|3D|HEVC|REMUX)(?=$|[\s\]\)\|\-–—/_.:•·])""")
private val LEADING_ARTICLE_RX = Regex("""^(?:the|a|an)\s+""")

/** Extracts a concise human-readable quality/format variant label from an IPTV playlist title without mutating it. */
fun extractVodVariantLabel(rawName: String): String? {
    val parts = mutableListOf<String>()
    when {
        QUALITY_8K.containsMatchIn(rawName) -> parts += "8K"
        QUALITY_4K.containsMatchIn(rawName) -> parts += "4K"
        QUALITY_FHD.containsMatchIn(rawName) -> parts += "FHD"
        QUALITY_HD.containsMatchIn(rawName) -> parts += "HD"
        QUALITY_SD.containsMatchIn(rawName) -> parts += "SD"
        QUALITY_CAM.containsMatchIn(rawName) -> parts += "CAM"
    }
    TAG_HDR_DV.find(rawName)?.groupValues?.getOrNull(1)?.uppercase()?.let { tag ->
        val norm = if (tag.startsWith("DOLBY")) "DV" else tag
        if (norm !in parts) parts += norm
    }
    TAG_SPECIAL.find(rawName)?.groupValues?.getOrNull(1)?.uppercase()?.let { tag ->
        if (tag !in parts) parts += tag
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
}

/** Numeric quality preference rank used to order IPTV variants (highest first) while keeping stable tie-breaking. */
fun vodQualityRank(rawName: String): Int {
    val base = when {
        QUALITY_8K.containsMatchIn(rawName) -> 60
        QUALITY_4K.containsMatchIn(rawName) -> 50
        QUALITY_FHD.containsMatchIn(rawName) -> 40
        QUALITY_HD.containsMatchIn(rawName) -> 30
        QUALITY_SD.containsMatchIn(rawName) -> 20
        QUALITY_CAM.containsMatchIn(rawName) -> 10
        else -> 25
    }
    val bonus = (if (TAG_HDR_DV.containsMatchIn(rawName)) 3 else 0) +
        (if (TAG_SPECIAL.containsMatchIn(rawName)) 1 else 0)
    return base + bonus
}

/** Internal matching fingerprint computed strictly for conservative deduplication; never replaces displayed titles. */
internal data class VodMatchKey(
    val kind: Kind,
    val parsed: ParsedTitle,
    val imdbId: String?,
    val year: Int?,
) {
    val normalizedTitle: String get() = parsed.normalizedTitle
    val withoutArticle: String get() = LEADING_ARTICLE_RX.replaceFirst(parsed.normalizedTitle, "").trim()
}

internal fun buildVodMatchKey(
    item: VodItem,
    imdbLookup: (VodItem) -> String? = { null },
): VodMatchKey {
    val parsed = TitleMatcher.parse(item.name, item.year, item.remoteId)
    val imdb = parsed.directImdbId
        ?: TitleMatcher.extractImdbId(imdbLookup(item))
    return VodMatchKey(
        kind = item.kind,
        parsed = parsed,
        imdbId = imdb?.lowercase(),
        year = parsed.year ?: item.year?.takeIf { it in 1900..2099 },
    )
}

/**
 * Conservative equivalence check between two VOD titles.
 *
 * Rules:
 * 1. Movies and series never match.
 * 2. When both items have IMDb IDs, they match if and only if those IMDb IDs are identical.
 * 3. Otherwise titles must match after conservative normalisation (`TitleMatcher.parse`):
 *    - When both have release years, years must match exactly (prevents merging remakes such as Dune 1984 vs 2021).
 *    - When either item lacks a year, merging is refused if the combined result pool contains multiple distinct
 *      release years for the same normalised title (or if the title is too short/ambiguous).
 */
internal fun isConfidentVodMatch(
    a: VodMatchKey,
    b: VodMatchKey,
    ambiguousYearlessTitles: Set<String> = emptySet(),
): Boolean {
    if (a.kind != b.kind) return false
    if (a.imdbId != null && b.imdbId != null) {
        return a.imdbId == b.imdbId
    }
    if (a.normalizedTitle.length < 2 || b.normalizedTitle.length < 2) return false

    val exactTitle = a.normalizedTitle == b.normalizedTitle
    val articleTitle = !exactTitle &&
        a.withoutArticle.length >= 3 &&
        a.withoutArticle == b.withoutArticle

    if (a.year != null && b.year != null) {
        if (a.year != b.year) return false
        return exactTitle || articleTitle
    }

    // At least one side lacks a release year: require exact normalised title and no conflicting years in the pool.
    if (!exactTitle) return false
    if (a.normalizedTitle.length < 3) return false
    if (a.normalizedTitle in ambiguousYearlessTitles) return false
    return true
}

/**
 * Merges local IPTV search results and Stremio search results (both locally imported Stremio catalogue rows
 * and live remote Stremio hits) into a single deduplicated section.
 *
 * - IPTV items always come first in stable order, preserving the original playlist title, Room id, and poster.
 * - Multiple IPTV quality variants of the same title collapse into one card while retaining every variant
 *   as a selectable `MatflixTV` source.
 * - Matching Stremio items attach to the corresponding IPTV group without shifting the IPTV card's position or id.
 * - Stremio-only titles are appended afterwards (deduplicating imported vs remote Stremio rows).
 */
fun mergeUnifiedVodResults(
    localItems: List<VodItem>,
    stremioItems: List<VodItem>,
    providerTypes: Map<Long, ProviderType>,
    providerNames: Map<Long, String> = emptyMap(),
    imdbLookup: (VodItem) -> String? = { null },
    cap: Int = Int.MAX_VALUE,
): UnifiedVodMergeResult {
    val localIptv = mutableListOf<VodItem>()
    val localStremio = mutableListOf<VodItem>()
    for (item in localItems) {
        if (providerTypes[item.providerId] == ProviderType.STREMIO) localStremio += item
        else localIptv += item
    }

    // Combine locally-imported Stremio items (Room-backed positive ids preferred) with remote Stremio search hits.
    val combinedStremio = mutableListOf<VodItem>()
    val seenStremioKeys = HashSet<String>()
    fun stremioDedupKey(item: VodItem): String {
        val imdb = TitleMatcher.extractImdbId(item.remoteId)
        return if (imdb != null) "${item.kind}:imdb:$imdb" else "${item.kind}:rid:${item.remoteId.lowercase()}"
    }
    for (item in localStremio) {
        if (seenStremioKeys.add(stremioDedupKey(item))) combinedStremio += item
    }
    for (item in stremioItems) {
        if (seenStremioKeys.add(stremioDedupKey(item))) combinedStremio += item
    }

    val iptvKeys = localIptv.map { it to buildVodMatchKey(it, imdbLookup) }
    val stremioKeys = combinedStremio.map { it to buildVodMatchKey(it, imdbLookup) }

    // Detect titles that appear with multiple distinct release years (e.g. remakes like Dune 1984 & 2021)
    // so a yearless item is never ambiguously merged with the wrong remake.
    val yearsByTitle = HashMap<Pair<Kind, String>, MutableSet<Int>>()
    for ((_, key) in iptvKeys + stremioKeys) {
        val y = key.year ?: continue
        if (key.normalizedTitle.isNotEmpty()) {
            yearsByTitle.getOrPut(key.kind to key.normalizedTitle) { HashSet() }.add(y)
        }
    }
    val ambiguousByKind: Map<Kind, Set<String>> = yearsByTitle.entries
        .filter { it.value.size > 1 }
        .groupBy({ it.key.first }, { it.key.second })
        .mapValues { it.value.toSet() }

    class MutableGroup(
        val kind: Kind,
        val keys: MutableList<VodMatchKey>,
        val iptv: MutableList<UnifiedSourceOption>,
        val stremio: MutableList<UnifiedSourceOption>,
    ) {
        fun matches(candidateKey: VodMatchKey): Boolean {
            val ambiguous = ambiguousByKind[kind].orEmpty()
            // Never merge if any existing key in the group has a conflicting IMDb ID or conflicting year.
            if (candidateKey.imdbId != null && keys.any { it.imdbId != null && it.imdbId != candidateKey.imdbId }) {
                return false
            }
            if (candidateKey.year != null && keys.any { it.year != null && it.year != candidateKey.year }) {
                return false
            }
            return keys.any { isConfidentVodMatch(it, candidateKey, ambiguous) }
        }

        fun toUnifiedGroup(): UnifiedVodGroup {
            // Preserve IPTV priority. When multiple IPTV variants exist, prefer higher quality rank while keeping
            // stable first-seen order on ties so local rendering stays consistent before and after Stremio arrives.
            val orderedIptv = iptv.sortedByDescending { it.qualityRank }
            val primary = orderedIptv.firstOrNull()?.item ?: stremio.first().item
            return UnifiedVodGroup(
                primary = primary,
                iptvSources = orderedIptv,
                stremioSources = stremio.toList(),
            )
        }
    }

    val groups = mutableListOf<MutableGroup>()

    // 1. Group IPTV items first (preserving IPTV discovery order & combining multiple IPTV quality variants).
    for ((item, key) in iptvKeys) {
        val option = UnifiedSourceOption(
            origin = PlaybackOrigin.MATFLIX_TV,
            item = item,
            variantLabel = extractVodVariantLabel(item.name),
            qualityRank = vodQualityRank(item.name),
            providerName = providerNames[item.providerId],
        )
        val existing = groups.firstOrNull { it.kind == item.kind && it.matches(key) }
        if (existing != null) {
            if (existing.iptv.none { it.item.providerId == item.providerId && it.item.remoteId == item.remoteId }) {
                existing.iptv += option
                existing.keys += key
            }
        } else {
            groups += MutableGroup(
                kind = item.kind,
                keys = mutableListOf(key),
                iptv = mutableListOf(option),
                stremio = mutableListOf(),
            )
        }
    }

    // 2. Attach matching Stremio items to existing IPTV groups; append unmatched Stremio-only titles after IPTV.
    for ((item, key) in stremioKeys) {
        val option = UnifiedSourceOption(
            origin = PlaybackOrigin.STREMIO,
            item = item,
            providerName = providerNames[item.providerId],
        )
        val existing = groups.firstOrNull { it.kind == item.kind && it.matches(key) }
        if (existing != null) {
            if (existing.stremio.none { it.item.providerId == item.providerId && it.item.remoteId == item.remoteId }) {
                existing.stremio += option
                existing.keys += key
            }
        } else {
            groups += MutableGroup(
                kind = item.kind,
                keys = mutableListOf(key),
                iptv = mutableListOf(),
                stremio = mutableListOf(option),
            )
        }
    }

    val builtGroups = groups.map { it.toUnifiedGroup() }
    val shownGroups = if (cap < builtGroups.size) builtGroups.take(cap) else builtGroups
    val items = shownGroups.map { it.primary }
    val groupMap = builtGroups.associateBy { it.primary.detailKey }
    return UnifiedVodMergeResult(
        section = Section(items = items, total = builtGroups.size),
        groupsByKey = groupMap,
    )
}

/**
 * Merges episode lists across one or more IPTV variants and an optional Stremio series source.
 *
 * Matching is performed strictly by `(season, number)` — never by `remoteId`.
 * - IPTV episodes are preferred as the primary episode entry (preserving IPTV remoteId and streamUrl).
 * - Missing episode thumbnail/plot/duration metadata on IPTV may be enriched from Stremio.
 * - Episodes available only from Stremio (or only from a secondary IPTV variant) are included so the user
 *   can still play episodes missing from their primary playlist.
 * - [UnifiedEpisodeSources] only includes sources that actually contain that specific `(season, number)`.
 */
fun mergeSeriesEpisodes(
    iptvSources: List<Pair<UnifiedSourceOption, List<Episode>>>,
    stremioSource: Pair<VodItem, List<Episode>>?,
): MergedSeriesEpisodes {
    val iptvByKey = LinkedHashMap<Pair<Int, Int>, MutableList<UnifiedEpisodeChoice>>()
    val stremioByKey = LinkedHashMap<Pair<Int, Int>, UnifiedEpisodeChoice>()
    val allKeys = LinkedHashSet<Pair<Int, Int>>()

    for ((option, episodes) in iptvSources) {
        for (ep in episodes) {
            val key = ep.season to ep.number
            allKeys += key
            val list = iptvByKey.getOrPut(key) { mutableListOf() }
            if (list.none { it.sourceItem.providerId == option.item.providerId && it.sourceItem.remoteId == option.item.remoteId }) {
                list += UnifiedEpisodeChoice(
                    origin = PlaybackOrigin.MATFLIX_TV,
                    sourceItem = option.item,
                    episode = ep,
                    variantLabel = option.variantLabel,
                    providerName = option.providerName,
                )
            }
        }
    }

    if (stremioSource != null) {
        val (stremioItem, stremioEpisodes) = stremioSource
        for (ep in stremioEpisodes) {
            val key = ep.season to ep.number
            allKeys += key
            stremioByKey.putIfAbsent(
                key,
                UnifiedEpisodeChoice(
                    origin = PlaybackOrigin.STREMIO,
                    sourceItem = stremioItem,
                    episode = ep,
                ),
            )
        }
    }

    val sortedKeys = allKeys.sortedWith(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))
    val mergedEpisodes = ArrayList<Episode>(sortedKeys.size)
    val sourcesMap = LinkedHashMap<Pair<Int, Int>, UnifiedEpisodeSources>(sortedKeys.size)

    for (key in sortedKeys) {
        val iptvChoices = iptvByKey[key].orEmpty()
        val stremioChoice = stremioByKey[key]
        val primaryEp = iptvChoices.firstOrNull()?.episode ?: stremioChoice?.episode ?: continue
        val stremioEp = stremioChoice?.episode
        val enriched = if (stremioEp != null && iptvChoices.isNotEmpty()) {
            primaryEp.copy(
                plot = primaryEp.plot?.takeIf { it.isNotBlank() } ?: stremioEp.plot,
                thumb = primaryEp.thumb?.takeIf { it.isNotBlank() } ?: stremioEp.thumb,
                durationSecs = primaryEp.durationSecs?.takeIf { it > 0 } ?: stremioEp.durationSecs,
            )
        } else {
            primaryEp
        }
        mergedEpisodes += enriched
        sourcesMap[key] = UnifiedEpisodeSources(
            iptvChoices = iptvChoices,
            stremioChoice = stremioChoice,
        )
    }

    return MergedSeriesEpisodes(
        episodes = mergedEpisodes,
        sourcesByEpisode = sourcesMap,
    )
}
