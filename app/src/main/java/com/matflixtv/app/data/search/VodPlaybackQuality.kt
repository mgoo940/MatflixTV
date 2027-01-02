package com.matflixtv.app.data.search

import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.settings.PreferredPlaybackQuality
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import java.util.Locale

/**
 * Distinct normalised playback quality tiers recognised across IPTV playlist movie and series titles.
 *
 * Keeps HDR / HDR10+ and Dolby Vision strictly separated so a 4K HDR stream is never mislabelled
 * or collapsed into a 4K Dolby Vision stream (and vice versa).
 */
enum class VodQualityTier(
    /** Quality ordering score used when selecting "Highest available quality" or tie-breaking. */
    val rank: Int,
    /** Human-readable option label shown inside the "Select playback quality" dialog. */
    val displayLabel: String,
    /** Clean visual presentation order inside the quality selector (Full HD first, then 4K tiers, then HD/Standard). */
    val menuOrder: Int,
    /** Short variant badge label used in secondary menus when needed. */
    val variantShortLabel: String?,
) {
    UHD_8K(rank = 70, displayLabel = "8K UHD — 4320p", menuOrder = 55, variantShortLabel = "8K"),
    UHD_4K_DV(rank = 58, displayLabel = "4K Dolby Vision — 2160p", menuOrder = 40, variantShortLabel = "4K DV"),
    UHD_4K_HDR10_PLUS(rank = 56, displayLabel = "4K HDR10+ — 2160p", menuOrder = 35, variantShortLabel = "4K HDR10+"),
    UHD_4K_HDR(rank = 54, displayLabel = "4K HDR — 2160p", menuOrder = 30, variantShortLabel = "4K HDR"),
    UHD_4K(rank = 50, displayLabel = "4K UHD — 2160p", menuOrder = 20, variantShortLabel = "4K"),
    DOLBY_VISION(rank = 48, displayLabel = "Dolby Vision", menuOrder = 45, variantShortLabel = "DV"),
    HDR10_PLUS(rank = 46, displayLabel = "HDR10+", menuOrder = 38, variantShortLabel = "HDR10+"),
    HDR(rank = 44, displayLabel = "HDR", menuOrder = 32, variantShortLabel = "HDR"),
    FULL_HD(rank = 40, displayLabel = "Full HD — 1080p", menuOrder = 10, variantShortLabel = "FHD"),
    HD(rank = 30, displayLabel = "HD — 720p", menuOrder = 50, variantShortLabel = "HD"),
    STANDARD(rank = 25, displayLabel = "Standard", menuOrder = 60, variantShortLabel = null),
    SD(rank = 20, displayLabel = "SD — 480p", menuOrder = 70, variantShortLabel = "SD"),
    CAM(rank = 10, displayLabel = "CAM", menuOrder = 80, variantShortLabel = "CAM"),
}

/** One deduplicated playable playlist quality variant for a movie or a specific series episode. */
data class PlaybackQualityOption(
    val tier: VodQualityTier,
    val label: String,
    val url: String,
    val sourceProviderId: Long,
    val sourceItem: VodItem,
    val sourceEpisodeRemoteId: String? = null,
    val origin: PlaybackOrigin = PlaybackOrigin.MATFLIX_TV,
    val providerName: String? = null,
)

private val BOUNDARY_LEFT = """(?:^|[\s\[\(\{\|\-–—/_.:•·,+])"""
private val BOUNDARY_RIGHT = """(?=$|[\s\]\)\}\|\-–—/_.:•·,])"""

private val RX_8K = Regex("""(?i)$BOUNDARY_LEFT(?:8K|4320P)$BOUNDARY_RIGHT""")
private val RX_4K_COMPOUND_DV = Regex("""(?i)$BOUNDARY_LEFT(?:4KDV|4K[\s\-_./|+]*DV|4K[\s\-_./|+]*DOLBY[\s\-_./|+]*VISION|UHDDV|UHD[\s\-_./|+]*DV|UHD[\s\-_./|+]*DOLBY[\s\-_./|+]*VISION|2160P[\s\-_./|+]*DV|2160P[\s\-_./|+]*DOLBY[\s\-_./|+]*VISION)$BOUNDARY_RIGHT""")
private val RX_4K_COMPOUND_HDR10_PLUS = Regex("""(?i)$BOUNDARY_LEFT(?:4KHDR10\+|4K[\s\-_./|+]*HDR10\+|UHD[\s\-_./|+]*HDR10\+|2160P[\s\-_./|+]*HDR10\+)(?=$|[\s\]\)\}\|\-–—/_.:•·,])""")
private val RX_4K_COMPOUND_HDR = Regex("""(?i)$BOUNDARY_LEFT(?:4KHDR10?|4K[\s\-_./|+]*HDR10?|UHD[\s\-_./|+]*HDR10?|2160P[\s\-_./|+]*HDR10?)$BOUNDARY_RIGHT""")
private val RX_4K = Regex("""(?i)$BOUNDARY_LEFT(?:4KUHD|4K|UHD|2160P)$BOUNDARY_RIGHT""")
private val RX_FHD = Regex("""(?i)$BOUNDARY_LEFT(?:FULL[\s\-_.]*HD|FHD|1080P)$BOUNDARY_RIGHT""")
private val RX_HD = Regex("""(?i)$BOUNDARY_LEFT(?:HD|720P)$BOUNDARY_RIGHT""")
private val RX_SD = Regex("""(?i)$BOUNDARY_LEFT(?:SD|480P|576P)$BOUNDARY_RIGHT""")
private val RX_CAM = Regex("""(?i)$BOUNDARY_LEFT(?:HDCAM|CAMRIP|CAM|TELESYNC|TS)$BOUNDARY_RIGHT""")
private val RX_DV = Regex("""(?i)$BOUNDARY_LEFT(?:DOLBY[\s\-_./]*VISION|DV)$BOUNDARY_RIGHT""")
private val RX_HDR10_PLUS = Regex("""(?i)$BOUNDARY_LEFT(?:HDR10\+)(?=$|[\s\]\)\}\|\-–—/_.:•·,])""")
private val RX_HDR = Regex("""(?i)$BOUNDARY_LEFT(?:HDR10|HDR)$BOUNDARY_RIGHT""")

// Distinct edition markers that must never be collapsed together during variant deduplication.
private val EDITION_RULES: List<Pair<Regex, String>> = listOf(
    Regex("""(?i)$BOUNDARY_LEFT(?:DIRECTOR'?S[\s\-_.]*CUT)$BOUNDARY_RIGHT""") to "directors_cut",
    Regex("""(?i)$BOUNDARY_LEFT(?:FINAL[\s\-_.]*CUT)$BOUNDARY_RIGHT""") to "final_cut",
    Regex("""(?i)$BOUNDARY_LEFT(?:EXTENDED(?:[\s\-_.]*(?:CUT|EDITION))?)$BOUNDARY_RIGHT""") to "extended",
    Regex("""(?i)$BOUNDARY_LEFT(?:THEATRICAL(?:[\s\-_.]*(?:CUT|EDITION))?)$BOUNDARY_RIGHT""") to "theatrical",
    Regex("""(?i)$BOUNDARY_LEFT(?:UNRATED)$BOUNDARY_RIGHT""") to "unrated",
    Regex("""(?i)$BOUNDARY_LEFT(?:UNCUT)$BOUNDARY_RIGHT""") to "uncut",
    Regex("""(?i)$BOUNDARY_LEFT(?:ULTIMATE[\s\-_.]*(?:CUT|EDITION))$BOUNDARY_RIGHT""") to "ultimate",
    Regex("""(?i)$BOUNDARY_LEFT(?:SPECIAL[\s\-_.]*EDITION)$BOUNDARY_RIGHT""") to "special",
    Regex("""(?i)$BOUNDARY_LEFT(?:ANNIVERSARY[\s\-_.]*EDITION)$BOUNDARY_RIGHT""") to "anniversary",
    Regex("""(?i)$BOUNDARY_LEFT(?:REMASTERED)$BOUNDARY_RIGHT""") to "remastered",
    Regex("""(?i)$BOUNDARY_LEFT(?:IMAX)$BOUNDARY_RIGHT""") to "imax",
    Regex("""(?i)$BOUNDARY_LEFT(?:3D|HSBS|HOU)$BOUNDARY_RIGHT""") to "3d",
    Regex("""(?i)$BOUNDARY_LEFT(?:SING[\s\-_.]*ALONG)$BOUNDARY_RIGHT""") to "sing_along",
    Regex("""(?i)$BOUNDARY_LEFT(?:BLACK[\s\-_.]*(?:AND|&)[\s\-_.]*WHITE|NOIR[\s\-_.]*EDITION)$BOUNDARY_RIGHT""") to "bw",
)

/**
 * Classifies the playback quality tier from a raw IPTV playlist title without mutating it.
 *
 * Recognises standalone and compound markers (`4KDV`, `4K DV`, `4K Dolby Vision`, `UHD DV`,
 * `4K HDR10+`, `4K HDR`, `4K`, `UHD`, `2160p`, `Full HD`, `FHD`, `1080p`, `HD`, `720p`,
 * `HDR10+`, `HDR10`, `HDR`, `Dolby Vision`, `SD`, `480p`, `8K`, `4320p`, `CAM`) across prefixes,
 * suffixes, brackets, and separators.
 */
fun classifyVodQuality(rawName: String): VodQualityTier {
    if (rawName.isBlank()) return VodQualityTier.STANDARD

    if (RX_8K.containsMatchIn(rawName)) return VodQualityTier.UHD_8K

    val has4kDvCompound = RX_4K_COMPOUND_DV.containsMatchIn(rawName)
    val has4kHdr10PlusCompound = RX_4K_COMPOUND_HDR10_PLUS.containsMatchIn(rawName)
    val has4kHdrCompound = RX_4K_COMPOUND_HDR.containsMatchIn(rawName)
    val has4k = has4kDvCompound || has4kHdr10PlusCompound || has4kHdrCompound || RX_4K.containsMatchIn(rawName)
    val hasDv = has4kDvCompound || RX_DV.containsMatchIn(rawName)
    val hasHdr10Plus = has4kHdr10PlusCompound || RX_HDR10_PLUS.containsMatchIn(rawName)
    val hasHdr = has4kHdrCompound || RX_HDR.containsMatchIn(rawName)

    if (has4k) {
        return when {
            hasDv -> VodQualityTier.UHD_4K_DV
            hasHdr10Plus -> VodQualityTier.UHD_4K_HDR10_PLUS
            hasHdr -> VodQualityTier.UHD_4K_HDR
            else -> VodQualityTier.UHD_4K
        }
    }

    if (RX_CAM.containsMatchIn(rawName)) return VodQualityTier.CAM
    if (RX_FHD.containsMatchIn(rawName)) return VodQualityTier.FULL_HD
    if (hasDv) return VodQualityTier.DOLBY_VISION
    if (hasHdr10Plus) return VodQualityTier.HDR10_PLUS
    if (hasHdr) return VodQualityTier.HDR
    if (RX_HD.containsMatchIn(rawName)) return VodQualityTier.HD
    if (RX_SD.containsMatchIn(rawName)) return VodQualityTier.SD
    return VodQualityTier.STANDARD
}

/**
 * Classifies the playback quality tier from a raw title, applying the Matflix TV playlist naming
 * convention that unmarked Matflix TV playlist titles are Full HD (1080p) unless an explicit
 * quality marker or known stream resolution ([knownHeight]) indicates otherwise.
 *
 * Never applies this assumption to Stremio streams, media servers (Plex, Jellyfin, Emby, SMB),
 * or unrelated IPTV playlists.
 */
fun classifyVodQuality(
    rawName: String,
    origin: PlaybackOrigin?,
    knownHeight: Int? = null,
): VodQualityTier {
    val explicit = classifyVodQuality(rawName)
    if (explicit != VodQualityTier.STANDARD) return explicit
    if (origin != PlaybackOrigin.MATFLIX_TV) return VodQualityTier.STANDARD
    val h = knownHeight?.takeIf { it > 0 } ?: return VodQualityTier.FULL_HD
    return when {
        h >= 4000 -> VodQualityTier.UHD_8K
        h > 1440 -> VodQualityTier.UHD_4K
        h > 720 -> VodQualityTier.FULL_HD
        h == 720 -> VodQualityTier.HD
        else -> VodQualityTier.SD
    }
}

/**
 * Classifies a single series episode choice, checking explicit series and episode title markers
 * first and falling back to Full HD (1080p) only for unmarked Matflix TV playlist items.
 */
fun classifyEpisodeChoiceQuality(choice: UnifiedEpisodeChoice): VodQualityTier {
    val seriesTier = classifyVodQuality(choice.sourceItem.name)
    if (seriesTier != VodQualityTier.STANDARD) return seriesTier
    val epTier = classifyVodQuality(choice.episode.title)
    if (epTier != VodQualityTier.STANDARD) return epTier
    return if (choice.origin == PlaybackOrigin.MATFLIX_TV) {
        VodQualityTier.FULL_HD
    } else {
        VodQualityTier.STANDARD
    }
}

/**
 * Extracts a normalised edition identifier when [rawName] explicitly specifies a distinct release
 * edition (e.g. Director's Cut, Extended, IMAX, 3D, Unrated, Remastered). Returns null for normal
 * releases so distinct editions are never conflated into one title.
 */
fun extractEditionTag(rawName: String): String? {
    if (rawName.isBlank()) return null
    val matched = EDITION_RULES.mapNotNull { (rx, tag) -> tag.takeIf { rx.containsMatchIn(rawName) } }
    return matched.takeIf { it.isNotEmpty() }?.joinToString("+")
}

private fun qualityOriginPriority(origin: PlaybackOrigin): Int = when (origin) {
    PlaybackOrigin.MATFLIX_TV -> 400
    PlaybackOrigin.IPTV -> 300
    PlaybackOrigin.PLEX, PlaybackOrigin.JELLYFIN, PlaybackOrigin.EMBY, PlaybackOrigin.SMB -> 200
    PlaybackOrigin.STREMIO -> 100
}

/**
 * Builds deduplicated playlist quality options for a movie from local/non-Stremio [sources].
 *
 * - Never includes Stremio sources (Stremio remains on its own stream-selection path).
 * - Treats unmarked Matflix TV playlist titles as Full HD (1080p) unless known resolution
 *   information from [heightResolver] indicates otherwise.
 * - Deduplicates identical quality tiers (including explicitly marked and unmarked Full HD
 *   variants within the same provider, plus identical stream URLs) so a quality tier never
 *   appears twice.
 * - Preserves distinct tiers (e.g. `Full HD — 1080p`, `4K UHD — 2160p`, `4K HDR — 2160p`,
 *   `4K Dolby Vision — 2160p`, `HD — 720p`) in clean presentation order.
 */
fun buildMovieQualityOptions(
    sources: List<UnifiedSourceOption>,
    providerIdFilter: Long? = null,
    urlResolver: (VodItem) -> String? = { it.streamUrl },
    heightResolver: (VodItem) -> Int? = { null },
): List<PlaybackQualityOption> {
    val eligible = sources.filter { src ->
        src.origin != PlaybackOrigin.STREMIO &&
            src.item.streamUrl?.startsWith(STREMIO_PLAY) != true &&
            (providerIdFilter == null || src.item.providerId == providerIdFilter)
    }
    if (eligible.isEmpty()) return emptyList()

    val ordered = eligible.sortedWith(
        compareByDescending<UnifiedSourceOption> { qualityOriginPriority(it.origin) }
            .thenBy { classifyVodQuality(it.item.name, it.origin, heightResolver(it.item)).menuOrder }
            .thenByDescending { if (classifyVodQuality(it.item.name) != VodQualityTier.STANDARD) 1 else 0 }
            .thenBy { it.item.id },
    )

    val byTier = LinkedHashMap<VodQualityTier, PlaybackQualityOption>()
    val seenUrls = HashSet<String>()
    for (src in ordered) {
        val url = urlResolver(src.item)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        val tier = classifyVodQuality(src.item.name, src.origin, heightResolver(src.item))
        if (tier in byTier) continue
        if (!seenUrls.add(url)) continue
        byTier[tier] = PlaybackQualityOption(
            tier = tier,
            label = tier.displayLabel,
            url = url,
            sourceProviderId = src.item.providerId,
            sourceItem = src.item,
            sourceEpisodeRemoteId = null,
            origin = src.origin,
            providerName = src.providerName,
        )
    }
    return byTier.values.sortedWith(compareBy<PlaybackQualityOption> { it.tier.menuOrder }.thenBy { it.sourceItem.id })
}

/**
 * Builds deduplicated playlist quality options for a single series episode matched by `(season, number)`.
 * Only includes sources that actually carry this specific episode with a non-blank stream URL.
 */
fun buildEpisodeQualityOptions(
    episodeChoices: List<UnifiedEpisodeChoice>,
    providerIdFilter: Long? = null,
): List<PlaybackQualityOption> {
    val eligible = episodeChoices.filter { choice ->
        choice.origin != PlaybackOrigin.STREMIO &&
            choice.episode.streamUrl.isNotBlank() &&
            !choice.episode.streamUrl.startsWith(STREMIO_PLAY) &&
            (providerIdFilter == null || choice.sourceItem.providerId == providerIdFilter)
    }
    if (eligible.isEmpty()) return emptyList()

    val ordered = eligible.sortedWith(
        compareByDescending<UnifiedEpisodeChoice> { qualityOriginPriority(it.origin) }
            .thenBy { classifyEpisodeChoiceQuality(it).menuOrder }
            .thenByDescending {
                val explicit = classifyVodQuality(it.sourceItem.name) != VodQualityTier.STANDARD ||
                    classifyVodQuality(it.episode.title) != VodQualityTier.STANDARD
                if (explicit) 1 else 0
            }
            .thenBy { it.sourceItem.id },
    )

    val byTier = LinkedHashMap<VodQualityTier, PlaybackQualityOption>()
    val seenUrls = HashSet<String>()
    for (choice in ordered) {
        val url = choice.episode.streamUrl.trim()
        if (url.isEmpty()) continue
        val tier = classifyEpisodeChoiceQuality(choice)
        if (tier in byTier) continue
        if (!seenUrls.add(url)) continue
        byTier[tier] = PlaybackQualityOption(
            tier = tier,
            label = tier.displayLabel,
            url = url,
            sourceProviderId = choice.sourceItem.providerId,
            sourceItem = choice.sourceItem,
            sourceEpisodeRemoteId = choice.episode.remoteId,
            origin = choice.origin,
            providerName = choice.providerName,
        )
    }
    return byTier.values.sortedWith(compareBy<PlaybackQualityOption> { it.tier.menuOrder }.thenBy { it.sourceItem.id })
}

/**
 * Selects the index inside [options] to auto-highlight (or auto-play during Next Episode):
 *
 * 1. When [retainedTier] is provided (e.g. continuing to the Next Episode), retains that exact
 *    quality tier if available on the target episode.
 * 2. Otherwise applies the user's [preferred] playback quality setting, falling back gracefully
 *    to the closest suitable alternative (preferring Full HD / HD / Standard over demanding 4K
 *    formats unless the user explicitly selected 4K, 4K Dolby Vision, or Highest available quality).
 */
fun selectPreferredQualityIndex(
    options: List<PlaybackQualityOption>,
    preferred: PreferredPlaybackQuality,
    retainedTier: VodQualityTier? = null,
): Int {
    if (options.isEmpty()) return -1
    if (options.size == 1) return 0

    if (retainedTier != null) {
        val exactRetained = options.indexOfFirst { it.tier == retainedTier }
        if (exactRetained >= 0) return exactRetained
    }

    val priorityOrder: List<VodQualityTier> = when (preferred) {
        PreferredPlaybackQuality.FULL_HD -> listOf(
            VodQualityTier.FULL_HD,
            VodQualityTier.HD,
            VodQualityTier.STANDARD,
            VodQualityTier.SD,
            VodQualityTier.UHD_4K,
            VodQualityTier.UHD_4K_HDR,
            VodQualityTier.UHD_4K_HDR10_PLUS,
            VodQualityTier.UHD_4K_DV,
            VodQualityTier.HDR,
            VodQualityTier.HDR10_PLUS,
            VodQualityTier.DOLBY_VISION,
            VodQualityTier.UHD_8K,
            VodQualityTier.CAM,
        )
        PreferredPlaybackQuality.HD -> listOf(
            VodQualityTier.HD,
            VodQualityTier.FULL_HD,
            VodQualityTier.STANDARD,
            VodQualityTier.SD,
            VodQualityTier.UHD_4K,
            VodQualityTier.UHD_4K_HDR,
            VodQualityTier.UHD_4K_HDR10_PLUS,
            VodQualityTier.UHD_4K_DV,
            VodQualityTier.HDR,
            VodQualityTier.HDR10_PLUS,
            VodQualityTier.DOLBY_VISION,
            VodQualityTier.UHD_8K,
            VodQualityTier.CAM,
        )
        PreferredPlaybackQuality.UHD_4K -> listOf(
            VodQualityTier.UHD_4K,
            VodQualityTier.UHD_4K_HDR,
            VodQualityTier.UHD_4K_HDR10_PLUS,
            VodQualityTier.UHD_4K_DV,
            VodQualityTier.FULL_HD,
            VodQualityTier.UHD_8K,
            VodQualityTier.HDR,
            VodQualityTier.HDR10_PLUS,
            VodQualityTier.DOLBY_VISION,
            VodQualityTier.HD,
            VodQualityTier.STANDARD,
            VodQualityTier.SD,
            VodQualityTier.CAM,
        )
        PreferredPlaybackQuality.DOLBY_VISION_4K -> listOf(
            VodQualityTier.UHD_4K_DV,
            VodQualityTier.DOLBY_VISION,
            VodQualityTier.UHD_4K_HDR10_PLUS,
            VodQualityTier.UHD_4K_HDR,
            VodQualityTier.UHD_4K,
            VodQualityTier.UHD_8K,
            VodQualityTier.FULL_HD,
            VodQualityTier.HDR10_PLUS,
            VodQualityTier.HDR,
            VodQualityTier.HD,
            VodQualityTier.STANDARD,
            VodQualityTier.SD,
            VodQualityTier.CAM,
        )
        PreferredPlaybackQuality.HIGHEST -> listOf(
            VodQualityTier.UHD_8K,
            VodQualityTier.UHD_4K_DV,
            VodQualityTier.UHD_4K_HDR10_PLUS,
            VodQualityTier.UHD_4K_HDR,
            VodQualityTier.UHD_4K,
            VodQualityTier.DOLBY_VISION,
            VodQualityTier.HDR10_PLUS,
            VodQualityTier.HDR,
            VodQualityTier.FULL_HD,
            VodQualityTier.HD,
            VodQualityTier.STANDARD,
            VodQualityTier.SD,
            VodQualityTier.CAM,
        )
    }

    for (tier in priorityOrder) {
        val idx = options.indexOfFirst { it.tier == tier }
        if (idx >= 0) return idx
    }
    return 0
}

/**
 * Deduplicates IPTV playlist quality variants within a single displayed catalogue list while
 * strictly preserving catalogue ordering and never altering or deduplicating Stremio items.
 *
 * Returns `(deduplicatedItems, groupsByDetailKey)` where `groupsByDetailKey` holds only multi-variant
 * groups discovered within [items] (which can be registered in [UnifiedVodSourceRegistry]).
 */
fun deduplicateCatalogueQualityVariants(
    items: List<VodItem>,
    providers: Map<Long, ProviderEntity>,
    imdbLookup: (VodItem) -> String? = { null },
): Pair<List<VodItem>, Map<Pair<Kind, Long>, UnifiedVodGroup>> {
    if (items.size <= 1) return items to emptyMap()

    // Never deduplicate or reorder Stremio catalogue rows.
    val hasOnlyStremio = items.all { isStremioVodItem(it, providers) }
    if (hasOnlyStremio) return items to emptyMap()

    val localItems = ArrayList<VodItem>(items.size)
    for (item in items) {
        if (!isStremioVodItem(item, providers)) localItems += item
    }
    if (localItems.size <= 1) return items to emptyMap()

    val merged = mergeUnifiedVodResults(
        localItems = localItems,
        stremioItems = emptyList(),
        providers = providers,
        imdbLookup = imdbLookup,
    )

    // Map every member local item back to its group so we preserve the original catalogue order
    // (keeping each group at the slot of its first appearance in [items]).
    val groupByMemberKey = HashMap<Pair<Kind, Long>, UnifiedVodGroup>(localItems.size)
    for (group in merged.groupsByKey.values) {
        for (src in group.iptvSources) {
            groupByMemberKey[src.item.detailKey] = group
        }
    }

    val emittedGroups = HashSet<Pair<Kind, Long>>(items.size)
    val result = ArrayList<VodItem>(items.size)
    val multiGroups = LinkedHashMap<Pair<Kind, Long>, UnifiedVodGroup>()

    for (item in items) {
        if (isStremioVodItem(item, providers)) {
            result += item
            continue
        }
        val group = groupByMemberKey[item.detailKey]
        if (group == null) {
            result += item
            continue
        }
        if (emittedGroups.add(group.primary.detailKey)) {
            // Keep the first visible item in the catalogue as the displayed card so original
            // category membership, title, and poster remain faithful, while attaching all variants.
            val anchoredGroup = if (group.primary.detailKey == item.detailKey) {
                group
            } else {
                group.copy(primary = item)
            }
            result += item
            if (anchoredGroup.iptvSources.size > 1) {
                multiGroups[item.detailKey] = anchoredGroup
            }
        }
    }

    return result to multiGroups
}

/**
 * On-demand cross-category local variant matcher for a single opened local movie or series [anchor].
 *
 * Cross-references [anchor] against a bounded list of local non-Stremio [candidates] (for example,
 * a 4K or 4KDV version stored in another IPTV category) using conservative rules that never merge
 * different titles, remakes with conflicting release years, or distinct editions.
 *
 * Preserves [anchor] as `UnifiedVodGroup.primary` so Continue Watching, Favourites, watched state,
 * and displayed metadata stay anchored to the opened item without creating duplicate records.
 */
fun matchLocalQualityVariants(
    anchor: VodItem,
    candidates: List<VodItem>,
    providers: Map<Long, ProviderEntity>,
    imdbLookup: (VodItem) -> String? = { null },
): UnifiedVodGroup? {
    if (isStremioVodItem(anchor, providers)) return null
    val eligible = buildList<VodItem> {
        add(anchor)
        for (c in candidates) {
            if (c.kind != anchor.kind) continue
            if (isStremioVodItem(c, providers)) continue
            if (c.providerId == anchor.providerId && c.remoteId == anchor.remoteId) continue
            add(c)
        }
    }
    if (eligible.size <= 1) return null

    val anchorKey = buildVodMatchKey(anchor, imdbLookup)
    val parsedAll = eligible.map { it to buildVodMatchKey(it, imdbLookup) }

    // Remake protection: detect titles that have multiple distinct release years in the pool.
    val yearsByTitle = HashMap<String, MutableSet<Int>>()
    for ((_, key) in parsedAll) {
        val y = key.year ?: continue
        if (key.normalizedTitle.isNotEmpty()) {
            yearsByTitle.getOrPut(key.normalizedTitle) { HashSet(2) }.add(y)
        }
    }
    val ambiguousYearlessTitles = yearsByTitle.filterValues { years -> years.size > 1 }.keys

    val matchedItems = ArrayList<VodItem>()
    matchedItems += anchor
    val seenRemote = HashSet<Pair<Long, String>>()
    seenRemote += (anchor.providerId to anchor.remoteId)

    for ((candidate, candKey) in parsedAll.drop(1)) {
        if (anchorKey.imdbId != null && candKey.imdbId != null && anchorKey.imdbId != candKey.imdbId) continue
        if (anchorKey.year != null && candKey.year != null && anchorKey.year != candKey.year) continue
        if (!isConfidentVodMatch(anchorKey, candKey, ambiguousYearlessTitles)) continue
        if (seenRemote.add(candidate.providerId to candidate.remoteId)) {
            matchedItems += candidate
        }
    }

    if (matchedItems.size <= 1) return null

    val orderedSources = matchedItems
        .map { item ->
            val prov = providers[item.providerId]
            UnifiedSourceOption(
                origin = classifyPlaybackOrigin(prov),
                item = item,
                variantLabel = extractVodVariantLabel(item.name),
                qualityRank = vodQualityRank(item.name),
                providerName = prov?.name,
            )
        }
        .sortedWith(
            compareByDescending<UnifiedSourceOption> { qualityOriginPriority(it.origin) }
                .thenByDescending { it.qualityRank }
                .thenBy { it.item.id },
        )

    return UnifiedVodGroup(
        primary = anchor,
        iptvSources = orderedSources,
        stremioSources = emptyList(),
    )
}

/**
 * Merges newly discovered cross-category local playlist variants ([localGroup]) into an optional
 * [existingGroup] (such as a Stremio-to-playlist browse match).
 *
 * - Keeps [localGroup.primary] as the canonical primary item (preserving Continue Watching,
 *   Favourites, watched state, and Matflix TV priority).
 * - Deduplicates local sources by `(providerId, remoteId)` and orders Matflix TV IPTV first.
 * - Strictly preserves existing Stremio sources when [includeStremio] is true so Choose Source
 *   keeps Stremio available alongside all discovered playlist quality variants.
 */
fun mergeLocalVariantsIntoUnifiedGroup(
    localGroup: UnifiedVodGroup,
    existingGroup: UnifiedVodGroup?,
    includeStremio: Boolean,
): UnifiedVodGroup {
    if (existingGroup == null) {
        return if (includeStremio) localGroup else localGroup.copy(stremioSources = emptyList())
    }
    val combinedIptv = (localGroup.iptvSources + existingGroup.iptvSources)
        .distinctBy { it.item.providerId to it.item.remoteId }
        .sortedWith(
            compareByDescending<UnifiedSourceOption> { qualityOriginPriority(it.origin) }
                .thenByDescending { it.qualityRank }
                .thenBy { it.item.id },
        )
    val preservedStremio = if (includeStremio) {
        (localGroup.stremioSources + existingGroup.stremioSources)
            .distinctBy { it.item.providerId to it.item.remoteId }
    } else {
        emptyList()
    }
    return localGroup.copy(
        primary = localGroup.primary,
        iptvSources = combinedIptv,
        stremioSources = preservedStremio,
    )
}

/** Reason a Play or Choose Source request could not produce a playable stream. */
enum class PlaybackUnavailableReason {
    EPISODES_UNAVAILABLE,
    NO_PLAYABLE_STREAM,
}

/** Resolved outcome when the user triggers Play / Resume / an episode card. */
sealed interface PlaybackActionDecision {
    data class ShowQualitySelector(
        val options: List<PlaybackQualityOption>,
        val preferredIndex: Int,
    ) : PlaybackActionDecision

    data class PlayDirect(
        val url: String,
        val sourceProviderId: Long?,
        val sourceItem: VodItem,
        val episodeRemoteId: String,
    ) : PlaybackActionDecision

    data class Unavailable(
        val reason: PlaybackUnavailableReason,
    ) : PlaybackActionDecision
}

/** Resolved outcome when the user triggers Choose Source on a movie or series episode. */
sealed interface ChooseSourceDecision<out T> {
    data class ShowSourceMenu<T>(
        val options: List<T>,
    ) : ChooseSourceDecision<T>

    data class ShowQualitySelector(
        val options: List<PlaybackQualityOption>,
        val preferredIndex: Int,
    ) : ChooseSourceDecision<Nothing>

    data class OpenStremioStreams(
        val url: String,
        val sourceProviderId: Long?,
        val sourceItem: VodItem,
    ) : ChooseSourceDecision<Nothing>

    data class PlayDirect(
        val url: String,
        val sourceProviderId: Long?,
        val sourceItem: VodItem,
        val episodeRemoteId: String,
    ) : ChooseSourceDecision<Nothing>

    data class Unavailable(
        val reason: PlaybackUnavailableReason,
    ) : ChooseSourceDecision<Nothing>
}

/**
 * Determines the non-silent playback action for a movie after discovery completes.
 * Never returns a silent no-op: opens the quality selector when 2+ qualities exist, plays
 * immediately when 1 playable stream exists, or returns [PlaybackActionDecision.Unavailable].
 */
fun resolveMoviePlayDecision(
    resolvedItem: VodItem,
    qualityOptions: List<PlaybackQualityOption>,
    preferredIndex: Int,
    group: UnifiedVodGroup? = null,
    providerIdFilter: Long? = null,
): PlaybackActionDecision {
    if (qualityOptions.size >= 2) {
        return PlaybackActionDecision.ShowQualitySelector(
            options = qualityOptions,
            preferredIndex = preferredIndex.coerceIn(0, qualityOptions.lastIndex),
        )
    }
    qualityOptions.firstOrNull()?.let { only ->
        return PlaybackActionDecision.PlayDirect(
            url = only.url,
            sourceProviderId = only.sourceProviderId,
            sourceItem = only.sourceItem,
            episodeRemoteId = "",
        )
    }
    val groupIptvFallback = group?.iptvSources
        ?.firstOrNull { src ->
            (providerIdFilter == null || src.item.providerId == providerIdFilter) &&
                !src.item.streamUrl.isNullOrBlank()
        }
    if (groupIptvFallback != null) {
        return PlaybackActionDecision.PlayDirect(
            url = groupIptvFallback.item.streamUrl!!.trim(),
            sourceProviderId = groupIptvFallback.item.providerId,
            sourceItem = groupIptvFallback.item,
            episodeRemoteId = "",
        )
    }
    val directUrl = resolvedItem.streamUrl?.trim()?.takeIf { it.isNotEmpty() }
    if (directUrl != null && (providerIdFilter == null || resolvedItem.providerId == providerIdFilter)) {
        return PlaybackActionDecision.PlayDirect(
            url = directUrl,
            sourceProviderId = resolvedItem.providerId.takeIf { providerIdFilter != null },
            sourceItem = resolvedItem,
            episodeRemoteId = "",
        )
    }
    val stremioFallback = if (providerIdFilter == null) {
        group?.stremioSources?.firstOrNull { !it.item.streamUrl.isNullOrBlank() }
    } else {
        null
    }
    if (stremioFallback != null) {
        return PlaybackActionDecision.PlayDirect(
            url = stremioFallback.item.streamUrl!!.trim(),
            sourceProviderId = stremioFallback.item.providerId,
            sourceItem = stremioFallback.item,
            episodeRemoteId = "",
        )
    }
    return PlaybackActionDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM)
}

/**
 * Determines the non-silent playback action for a series episode after discovery completes.
 * Preserves canonical [episode.remoteId] for Continue Watching / resume tracking, opens the quality
 * selector when 2+ local qualities exist, plays immediately when 1 valid stream exists (falling back
 * cleanly to the primary stream when secondary variants failed), and reports [PlaybackActionDecision.Unavailable]
 * when episodes failed to load or no valid stream URL exists.
 */
fun resolveEpisodePlayDecision(
    episode: Episode?,
    qualityOptions: List<PlaybackQualityOption>,
    preferredIndex: Int,
    episodeSources: UnifiedEpisodeSources?,
    fallbackSourceItem: VodItem,
    providerIdFilter: Long? = null,
): PlaybackActionDecision {
    if (episode == null) {
        return PlaybackActionDecision.Unavailable(PlaybackUnavailableReason.EPISODES_UNAVAILABLE)
    }
    if (qualityOptions.size >= 2) {
        return PlaybackActionDecision.ShowQualitySelector(
            options = qualityOptions,
            preferredIndex = preferredIndex.coerceIn(0, qualityOptions.lastIndex),
        )
    }
    qualityOptions.firstOrNull()?.let { only ->
        return PlaybackActionDecision.PlayDirect(
            url = only.url,
            sourceProviderId = only.sourceProviderId,
            sourceItem = only.sourceItem,
            episodeRemoteId = episode.remoteId,
        )
    }
    val matchingIptv = episodeSources?.iptvChoices?.firstOrNull { choice ->
        choice.episode.streamUrl.isNotBlank() &&
            !choice.episode.streamUrl.startsWith(STREMIO_PLAY) &&
            (providerIdFilter == null || choice.sourceItem.providerId == providerIdFilter)
    }
    if (matchingIptv != null) {
        return PlaybackActionDecision.PlayDirect(
            url = matchingIptv.episode.streamUrl.trim(),
            sourceProviderId = matchingIptv.sourceItem.providerId,
            sourceItem = matchingIptv.sourceItem,
            episodeRemoteId = episode.remoteId,
        )
    }
    val canonicalUrl = episode.streamUrl.trim()
    val canonicalIsStremio = canonicalUrl.startsWith(STREMIO_PLAY)
    if (canonicalUrl.isNotEmpty()) {
        val fallbackSrc = if (canonicalIsStremio) {
            episodeSources?.stremioChoice?.sourceItem ?: fallbackSourceItem
        } else {
            episodeSources?.iptvChoices?.firstOrNull {
                providerIdFilter == null || it.sourceItem.providerId == providerIdFilter
            }?.sourceItem ?: fallbackSourceItem
        }
        val allowCanonical = providerIdFilter == null ||
            fallbackSrc.providerId == providerIdFilter ||
            (!canonicalIsStremio && fallbackSourceItem.providerId == providerIdFilter)
        if (allowCanonical) {
            return PlaybackActionDecision.PlayDirect(
                url = canonicalUrl,
                sourceProviderId = fallbackSrc.providerId,
                sourceItem = fallbackSrc,
                episodeRemoteId = episode.remoteId,
            )
        }
    }
    val stremioFallback = if (providerIdFilter == null) {
        episodeSources?.stremioChoice?.takeIf { it.episode.streamUrl.isNotBlank() }
    } else {
        null
    }
    if (stremioFallback != null) {
        return PlaybackActionDecision.PlayDirect(
            url = stremioFallback.episode.streamUrl.trim(),
            sourceProviderId = stremioFallback.sourceItem.providerId,
            sourceItem = stremioFallback.sourceItem,
            episodeRemoteId = episode.remoteId,
        )
    }
    return PlaybackActionDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM)
}

/**
 * Determines the non-silent Choose Source action for a movie after discovery completes.
 * Never passes an IPTV URL into Stremio stream resolution and never silently returns.
 */
fun <T> resolveMovieChooseSourceDecision(
    resolvedItem: VodItem,
    unifiedOptions: List<T>,
    qualityOptions: List<PlaybackQualityOption>,
    preferredIndex: Int,
    group: UnifiedVodGroup? = null,
): ChooseSourceDecision<T> {
    if (unifiedOptions.size >= 2) {
        return ChooseSourceDecision.ShowSourceMenu(unifiedOptions)
    }
    if (qualityOptions.size >= 2) {
        return ChooseSourceDecision.ShowQualitySelector(
            options = qualityOptions,
            preferredIndex = preferredIndex.coerceIn(0, qualityOptions.lastIndex),
        )
    }
    val stremioSource = group?.stremioSources?.firstOrNull { !it.item.streamUrl.isNullOrBlank() }
    if (stremioSource != null) {
        return ChooseSourceDecision.OpenStremioStreams(
            url = stremioSource.item.streamUrl!!.trim(),
            sourceProviderId = stremioSource.item.providerId,
            sourceItem = stremioSource.item,
        )
    }
    val directUrl = resolvedItem.streamUrl?.trim().orEmpty()
    if (directUrl.startsWith(STREMIO_PLAY)) {
        return ChooseSourceDecision.OpenStremioStreams(
            url = directUrl,
            sourceProviderId = resolvedItem.providerId,
            sourceItem = resolvedItem,
        )
    }
    qualityOptions.firstOrNull()?.let { only ->
        return ChooseSourceDecision.PlayDirect(
            url = only.url,
            sourceProviderId = only.sourceProviderId,
            sourceItem = only.sourceItem,
            episodeRemoteId = "",
        )
    }
    val iptvFallback = group?.iptvSources?.firstOrNull { !it.item.streamUrl.isNullOrBlank() }
    if (iptvFallback != null) {
        return ChooseSourceDecision.PlayDirect(
            url = iptvFallback.item.streamUrl!!.trim(),
            sourceProviderId = iptvFallback.item.providerId,
            sourceItem = iptvFallback.item,
            episodeRemoteId = "",
        )
    }
    if (directUrl.isNotEmpty()) {
        return ChooseSourceDecision.PlayDirect(
            url = directUrl,
            sourceProviderId = resolvedItem.providerId,
            sourceItem = resolvedItem,
            episodeRemoteId = "",
        )
    }
    return ChooseSourceDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM)
}

/**
 * Determines the non-silent Choose Source action for a series episode after discovery completes.
 *
 * - 2+ unified sources -> opens the Choose Source menu (e.g. Matflix TV › + Stremio ›).
 * - 1 local provider with 2+ qualities -> opens the playback quality selector directly.
 * - Stremio-only source -> opens the Stremio stream chooser.
 * - 1 playable direct stream -> starts playback directly.
 * - None -> returns [ChooseSourceDecision.Unavailable] so the UI displays a clear error & retry.
 */
fun <T> resolveEpisodeChooseSourceDecision(
    episode: Episode?,
    unifiedOptions: List<T>,
    qualityOptions: List<PlaybackQualityOption>,
    preferredIndex: Int,
    episodeSources: UnifiedEpisodeSources?,
    fallbackSourceItem: VodItem,
): ChooseSourceDecision<T> {
    if (episode == null) {
        return ChooseSourceDecision.Unavailable(PlaybackUnavailableReason.EPISODES_UNAVAILABLE)
    }
    if (unifiedOptions.size >= 2) {
        return ChooseSourceDecision.ShowSourceMenu(unifiedOptions)
    }
    if (qualityOptions.size >= 2) {
        return ChooseSourceDecision.ShowQualitySelector(
            options = qualityOptions,
            preferredIndex = preferredIndex.coerceIn(0, qualityOptions.lastIndex),
        )
    }
    val stremioChoice = episodeSources?.stremioChoice?.takeIf { it.episode.streamUrl.isNotBlank() }
    val canonicalUrl = episode.streamUrl.trim()
    val hasLocalStream = qualityOptions.isNotEmpty() ||
        episodeSources?.iptvChoices?.any { it.episode.streamUrl.isNotBlank() && !it.episode.streamUrl.startsWith(STREMIO_PLAY) } == true ||
        (canonicalUrl.isNotEmpty() && !canonicalUrl.startsWith(STREMIO_PLAY))

    if (!hasLocalStream && stremioChoice != null) {
        return ChooseSourceDecision.OpenStremioStreams(
            url = stremioChoice.episode.streamUrl.trim(),
            sourceProviderId = stremioChoice.sourceItem.providerId,
            sourceItem = stremioChoice.sourceItem,
        )
    }
    if (!hasLocalStream && canonicalUrl.startsWith(STREMIO_PLAY)) {
        val stremioItem = stremioChoice?.sourceItem ?: fallbackSourceItem
        return ChooseSourceDecision.OpenStremioStreams(
            url = canonicalUrl,
            sourceProviderId = stremioItem.providerId,
            sourceItem = stremioItem,
        )
    }
    qualityOptions.firstOrNull()?.let { only ->
        return ChooseSourceDecision.PlayDirect(
            url = only.url,
            sourceProviderId = only.sourceProviderId,
            sourceItem = only.sourceItem,
            episodeRemoteId = episode.remoteId,
        )
    }
    val iptvFallback = episodeSources?.iptvChoices?.firstOrNull {
        it.episode.streamUrl.isNotBlank() && !it.episode.streamUrl.startsWith(STREMIO_PLAY)
    }
    if (iptvFallback != null) {
        return ChooseSourceDecision.PlayDirect(
            url = iptvFallback.episode.streamUrl.trim(),
            sourceProviderId = iptvFallback.sourceItem.providerId,
            sourceItem = iptvFallback.sourceItem,
            episodeRemoteId = episode.remoteId,
        )
    }
    if (canonicalUrl.isNotEmpty()) {
        return if (canonicalUrl.startsWith(STREMIO_PLAY)) {
            val stremioItem = stremioChoice?.sourceItem ?: fallbackSourceItem
            ChooseSourceDecision.OpenStremioStreams(
                url = canonicalUrl,
                sourceProviderId = stremioItem.providerId,
                sourceItem = stremioItem,
            )
        } else {
            ChooseSourceDecision.PlayDirect(
                url = canonicalUrl,
                sourceProviderId = fallbackSourceItem.providerId,
                sourceItem = fallbackSourceItem,
                episodeRemoteId = episode.remoteId,
            )
        }
    }
    if (stremioChoice != null) {
        return ChooseSourceDecision.OpenStremioStreams(
            url = stremioChoice.episode.streamUrl.trim(),
            sourceProviderId = stremioChoice.sourceItem.providerId,
            sourceItem = stremioChoice.sourceItem,
        )
    }
    return ChooseSourceDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM)
}

/** Category of invalidation event observed by VOD detail screens. */
enum class SourceInvalidationKind {
    /** Provider added/removed/disabled, Stremio disconnected, merge toggle changed, or parental policy changed. */
    STRUCTURAL,
    /** Background movie catalogue or category revision. */
    MOVIE_CATALOGUE_REVISION,
    /** Background series catalogue or category revision. */
    SERIES_CATALOGUE_REVISION,
}

/**
 * Returns true only when [event] should cancel an active playback preparation request or dismiss
 * an open source/quality picker for a detail screen displaying [activeKind].
 *
 * Background movie or series catalogue revisions must never silently cancel in-flight playback
 * requests; only genuine structural source invalidations cancel and prompt revalidation.
 */
fun shouldCancelPendingPlaybackForInvalidation(
    activeKind: Kind,
    event: SourceInvalidationKind,
): Boolean = when (event) {
    SourceInvalidationKind.STRUCTURAL -> true
    SourceInvalidationKind.MOVIE_CATALOGUE_REVISION -> false
    SourceInvalidationKind.SERIES_CATALOGUE_REVISION -> false
}

/**
 * Resolves raw episodes for a single non-Stremio series quality variant during multi-source merging.
 *
 * Strictly reads only from [rawCache] (unmerged single-variant fetches) and NEVER reads from merged
 * UI `details` caches, preventing episodes from Stremio or other quality variants from leaking into
 * a variant's episode list. Also filters out blank URLs and any accidental `stremio://` entries.
 */
suspend fun resolveRawSeriesVariantEpisodes(
    variantKey: Pair<Kind, Long>,
    rawCache: MutableMap<Pair<Kind, Long>, List<Episode>>,
    fetchRaw: suspend () -> List<Episode>,
): List<Episode> {
    val cached = rawCache[variantKey]?.takeIf { it.isNotEmpty() }
    if (cached != null) {
        return cached.filter { it.streamUrl.isNotBlank() && !it.streamUrl.startsWith(STREMIO_PLAY) }
    }
    val fetched = fetchRaw()
        .filter { it.streamUrl.isNotBlank() && !it.streamUrl.startsWith(STREMIO_PLAY) }
    if (fetched.isNotEmpty()) {
        rawCache[variantKey] = fetched
    }
    return fetched
}


