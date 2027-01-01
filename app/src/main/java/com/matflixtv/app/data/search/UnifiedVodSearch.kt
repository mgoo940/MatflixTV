package com.matflixtv.app.data.search

import com.matflixtv.app.data.addons.ParsedTitle
import com.matflixtv.app.data.addons.TitleMatcher
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** Origin category shown in the unified Choose Source selector. */
enum class PlaybackOrigin {
    MATFLIX_TV,
    IPTV,
    PLEX,
    JELLYFIN,
    EMBY,
    SMB,
    STREMIO,
}

/**
 * Returns true strictly for the Matflix TV IPTV playlist (Xtream pointing at the Matflix TV server
 * or saved with the Matflix TV playlist identity). Never returns true for Plex, Jellyfin, Emby, SMB,
 * Stremio, or unrelated third-party playlists.
 */
fun isMatflixIptvProvider(provider: ProviderEntity): Boolean {
    if (provider.type != ProviderType.XTREAM) return false
    if (MatflixConfig.isMatflixServer(provider.url)) return true
    val trimmed = provider.name.trim()
    return trimmed.equals(MatflixConfig.XTREAM_PLAYLIST_NAME, ignoreCase = true) ||
        trimmed.equals("MatflixTV", ignoreCase = true)
}

/** Maps a [ProviderEntity] to its accurate [PlaybackOrigin] without mislabelling media servers or other playlists. */
fun classifyPlaybackOrigin(provider: ProviderEntity?): PlaybackOrigin = when (provider?.type) {
    null -> PlaybackOrigin.IPTV
    ProviderType.STREMIO -> PlaybackOrigin.STREMIO
    ProviderType.PLEX -> PlaybackOrigin.PLEX
    ProviderType.JELLYFIN -> PlaybackOrigin.JELLYFIN
    ProviderType.EMBY -> PlaybackOrigin.EMBY
    ProviderType.SMB -> PlaybackOrigin.SMB
    ProviderType.XTREAM -> if (isMatflixIptvProvider(provider)) PlaybackOrigin.MATFLIX_TV else PlaybackOrigin.IPTV
    ProviderType.M3U, ProviderType.DISPATCHARR, ProviderType.STALKER -> PlaybackOrigin.IPTV
}

/**
 * Human-readable source label for Choose Source menus.
 * Only uses [matflixLabel] ("MatflixTV") for [PlaybackOrigin.MATFLIX_TV]; preserves Plex, Jellyfin,
 * Emby, SMB, and custom IPTV playlist names accurately.
 */
fun sourceDisplayName(
    origin: PlaybackOrigin,
    providerName: String?,
    matflixLabel: String = "MatflixTV",
): String {
    val cleanName = providerName?.trim()?.takeIf { it.isNotEmpty() }
    return when (origin) {
        PlaybackOrigin.MATFLIX_TV -> matflixLabel
        PlaybackOrigin.STREMIO -> "Stremio"
        PlaybackOrigin.PLEX -> if (cleanName == null || cleanName.equals("Plex", ignoreCase = true)) "Plex" else "Plex ($cleanName)"
        PlaybackOrigin.JELLYFIN -> if (cleanName == null || cleanName.equals("Jellyfin", ignoreCase = true)) "Jellyfin" else "Jellyfin ($cleanName)"
        PlaybackOrigin.EMBY -> if (cleanName == null || cleanName.equals("Emby", ignoreCase = true)) "Emby" else "Emby ($cleanName)"
        PlaybackOrigin.SMB -> if (cleanName == null || cleanName.equals("SMB", ignoreCase = true)) "SMB" else "SMB ($cleanName)"
        PlaybackOrigin.IPTV -> cleanName ?: "IPTV"
    }
}

/** Priority rank of non-Stremio origins inside a merged group (higher = preferred primary). */
private fun originPriority(origin: PlaybackOrigin): Int = when (origin) {
    PlaybackOrigin.MATFLIX_TV -> 400
    PlaybackOrigin.IPTV -> 300
    PlaybackOrigin.PLEX, PlaybackOrigin.JELLYFIN, PlaybackOrigin.EMBY, PlaybackOrigin.SMB -> 200
    PlaybackOrigin.STREMIO -> 100
}

/** One playable source attached to a unified movie or series search result. */
data class UnifiedSourceOption(
    val origin: PlaybackOrigin,
    val item: VodItem,
    /** Original quality/format variant label (e.g. "4K", "FHD", "HD") for distinguishing multiple variants. */
    val variantLabel: String? = null,
    /** Higher rank = preferred stream within the same origin when multiple quality variants exist. */
    val qualityRank: Int = 0,
    /** Provider display name for accurate Plex/Jellyfin/Emby/SMB/custom IPTV labelling. */
    val providerName: String? = null,
)

/**
 * Unified representation of a movie or series that may be backed by one or more direct/local
 * sources (MatflixTV IPTV, other IPTV playlists, Plex, Jellyfin, Emby, SMB) and/or a Stremio
 * catalogue entry.
 *
 * [primary] is always the preferred non-Stremio item when available (prioritising MatflixTV IPTV,
 * preserving its exact original playlist title, Room id, categoryId and poster), or the Stremio
 * item for Stremio-only titles.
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

    /** Returns a copy restricted to currently active/enabled [validProviderIds], or null if no valid sources remain. */
    fun filterActive(
        validProviderIds: Set<Long>,
        validStremioProviderIds: Set<Long>,
    ): UnifiedVodGroup? {
        val activeDirect = iptvSources.filter { it.item.providerId in validProviderIds }
        val activeStremio = stremioSources.filter { it.item.providerId in validStremioProviderIds }
        if (activeDirect.isEmpty() && activeStremio.isEmpty()) return null
        val newPrimary = activeDirect.firstOrNull()?.item ?: activeStremio.first().item
        return UnifiedVodGroup(
            primary = newPrimary,
            iptvSources = activeDirect,
            stremioSources = activeStremio,
        )
    }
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
 * Computes a deterministic signature of the merge search toggle and currently available providers
 * so cached unified groups and merged episode maps are invalidated immediately whenever the merge
 * setting is disabled, Stremio is disconnected/disabled, or any provider is removed/edited.
 */
fun unifiedSearchConfigSignature(
    mergeEnabled: Boolean,
    providers: Collection<ProviderEntity>,
): String = buildString {
    append("merge=").append(mergeEnabled)
    providers.sortedBy { it.id }.forEach { p ->
        append('|')
            .append(p.id).append(':')
            .append(p.type.name).append(':')
            .append(p.enabled).append(':')
            .append(p.contentOff).append(':')
            .append(p.skipLibraries).append(':')
            .append(p.username.orEmpty()).append(':')
            .append(p.password?.hashCode() ?: 0).append(':')
            .append(p.name).append(':')
            .append(p.url)
    }
}

/**
 * Lightweight bounded in-memory registry mapping active unified search and on-demand browse results
 * to their [UnifiedVodGroup] so [com.matflixtv.app.ui.vod.VodDetailScreen] and
 * [com.matflixtv.app.ui.vod.VodViewModel] can offer unified source selection without creating
 * duplicate Room entries or changing navigation routes.
 *
 * Supports bounded LRU eviction, config-signature guarded registration, and targeted per-[Kind]
 * invalidation so stale merged groups are never reused after disabling unified matching, replacing
 * Stremio, removing/disabling providers, changing parental settings, or refreshing a VOD catalogue.
 */
class UnifiedVodSourceRegistry(private val maxEntries: Int = MAX_ENTRIES) {
    private val lock = Any()
    private val byDetailKey = object : LinkedHashMap<Pair<Kind, Long>, UnifiedVodGroup>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Kind, Long>, UnifiedVodGroup>?): Boolean {
            if (size > maxEntries) {
                eldest?.value?.let { evicted ->
                    val rk = remoteKey(evicted.primary)
                    if (byRemoteKey[rk] === evicted) byRemoteKey.remove(rk)
                }
                return true
            }
            return false
        }
    }
    private val byRemoteKey = HashMap<String, UnifiedVodGroup>()
    private val _generation = MutableStateFlow(0L)
    val generation: StateFlow<Long> = _generation.asStateFlow()

    @Volatile private var lastConfigSignature: String? = null

    fun registerAll(groups: Map<Pair<Kind, Long>, UnifiedVodGroup>, configSignature: String? = null): Boolean {
        if (groups.isEmpty()) return false
        synchronized(lock) {
            if (configSignature != null && lastConfigSignature != null && lastConfigSignature != configSignature) {
                return false
            }
            groups.forEach { (key, group) ->
                byDetailKey[key] = group
                byRemoteKey[remoteKey(group.primary)] = group
            }
            return true
        }
    }

    fun get(item: VodItem): UnifiedVodGroup? = synchronized(lock) {
        byDetailKey[item.detailKey] ?: byRemoteKey[remoteKey(item)]
    }

    /** Removes a single stale detail key and its matching primary remote key if present. */
    fun remove(detailKey: Pair<Kind, Long>) {
        synchronized(lock) {
            val removed = byDetailKey.remove(detailKey)
            if (removed != null) {
                val rk = remoteKey(removed.primary)
                if (byRemoteKey[rk] === removed) byRemoteKey.remove(rk)
                _generation.value = _generation.value + 1L
            }
        }
    }

    /**
     * Targeted invalidation for a single VOD [kind] (e.g. movie catalogue refresh does not evict
     * series groups). Returns true when at least one entry of [kind] was removed.
     */
    fun invalidateKind(kind: Kind): Boolean {
        synchronized(lock) {
            var removedAny = false
            val detailIt = byDetailKey.entries.iterator()
            while (detailIt.hasNext()) {
                if (detailIt.next().key.first == kind) {
                    detailIt.remove()
                    removedAny = true
                }
            }
            val remoteIt = byRemoteKey.entries.iterator()
            while (remoteIt.hasNext()) {
                if (remoteIt.next().value.primary.kind == kind) {
                    remoteIt.remove()
                    removedAny = true
                }
            }
            if (removedAny) {
                _generation.value = _generation.value + 1L
            }
            return removedAny
        }
    }

    /**
     * Invalidates all cached unified groups whenever [signature] changes (e.g. merge toggle switched,
     * Stremio disconnected/replaced, parental controls changed, or any provider removed).
     * Returns true if cache was invalidated.
     */
    fun invalidateForConfig(signature: String): Boolean {
        synchronized(lock) {
            if (lastConfigSignature == signature) return false
            lastConfigSignature = signature
            byDetailKey.clear()
            byRemoteKey.clear()
            _generation.value = _generation.value + 1L
            return true
        }
    }

    fun clear() {
        synchronized(lock) {
            byDetailKey.clear()
            byRemoteKey.clear()
            _generation.value = _generation.value + 1L
        }
    }

    /** Releases cached unified source entries under aggressive memory pressure. */
    fun trimMemory(aggressive: Boolean = false) {
        if (!aggressive) return
        synchronized(lock) {
            if (byDetailKey.isNotEmpty() || byRemoteKey.isNotEmpty()) {
                byDetailKey.clear()
                byRemoteKey.clear()
            }
        }
    }

    /** Redacted count of cached unified source groups for diagnostics. */
    fun cacheStats(): Int = synchronized(lock) { byDetailKey.size }

    private fun remoteKey(item: VodItem): String = "${item.providerId}:${item.kind}:${item.remoteId}"

    private companion object {
        const val MAX_ENTRIES = 256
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

/** Extracts a concise human-readable quality/format variant label from a title without mutating it. */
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

/** Numeric quality preference rank used to order variants (highest first) while keeping stable tie-breaking. */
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
 * Merges local search results (MatflixTV IPTV, other IPTV playlists, Plex, Jellyfin, Emby, SMB,
 * and locally imported Stremio catalogue rows) with live remote Stremio hits into a single
 * deduplicated section using O(1)-amortised hash indices (by IMDb ID, normalised title + year,
 * article-stripped title + year, and exact title) to avoid quadratic matching on large result sets.
 *
 * Intended to be invoked off the main UI thread (e.g. `Dispatchers.Default`).
 */
fun mergeUnifiedVodResults(
    localItems: List<VodItem>,
    stremioItems: List<VodItem>,
    providers: Map<Long, ProviderEntity>,
    imdbLookup: (VodItem) -> String? = { null },
    cap: Int = Int.MAX_VALUE,
): UnifiedVodMergeResult = mergeUnifiedVodResultsInternal(
    localItems = localItems,
    stremioItems = stremioItems,
    originOf = { item -> classifyPlaybackOrigin(providers[item.providerId]) },
    providerNameOf = { item -> providers[item.providerId]?.name },
    imdbLookup = imdbLookup,
    cap = cap,
)

/** Convenience overload for unit tests that only supply provider types and optional names/Matflix IDs. */
fun mergeUnifiedVodResults(
    localItems: List<VodItem>,
    stremioItems: List<VodItem>,
    providerTypes: Map<Long, ProviderType>,
    providerNames: Map<Long, String> = emptyMap(),
    matflixProviderIds: Set<Long>? = null,
    imdbLookup: (VodItem) -> String? = { null },
    cap: Int = Int.MAX_VALUE,
): UnifiedVodMergeResult = mergeUnifiedVodResultsInternal(
    localItems = localItems,
    stremioItems = stremioItems,
    originOf = { item ->
        val type = providerTypes[item.providerId]
        val name = providerNames[item.providerId]
        when (type) {
            null -> PlaybackOrigin.IPTV
            ProviderType.STREMIO -> PlaybackOrigin.STREMIO
            ProviderType.PLEX -> PlaybackOrigin.PLEX
            ProviderType.JELLYFIN -> PlaybackOrigin.JELLYFIN
            ProviderType.EMBY -> PlaybackOrigin.EMBY
            ProviderType.SMB -> PlaybackOrigin.SMB
            ProviderType.XTREAM -> {
                val isMatflix = if (matflixProviderIds != null) {
                    item.providerId in matflixProviderIds
                } else {
                    name == null ||
                        name.trim().equals(MatflixConfig.XTREAM_PLAYLIST_NAME, ignoreCase = true) ||
                        name.trim().equals("MatflixTV", ignoreCase = true)
                }
                if (isMatflix) PlaybackOrigin.MATFLIX_TV else PlaybackOrigin.IPTV
            }
            ProviderType.M3U, ProviderType.DISPATCHARR, ProviderType.STALKER -> PlaybackOrigin.IPTV
        }
    },
    providerNameOf = { item -> providerNames[item.providerId] },
    imdbLookup = imdbLookup,
    cap = cap,
)

private fun mergeUnifiedVodResultsInternal(
    localItems: List<VodItem>,
    stremioItems: List<VodItem>,
    originOf: (VodItem) -> PlaybackOrigin,
    providerNameOf: (VodItem) -> String?,
    imdbLookup: (VodItem) -> String?,
    cap: Int,
): UnifiedVodMergeResult {
    val localDirect = ArrayList<VodItem>(localItems.size)
    val localStremio = ArrayList<VodItem>()
    for (item in localItems) {
        if (originOf(item) == PlaybackOrigin.STREMIO) localStremio += item
        else localDirect += item
    }

    // Combine locally-imported Stremio items (Room-backed positive ids preferred) with remote Stremio search hits.
    val combinedStremio = ArrayList<VodItem>(localStremio.size + stremioItems.size)
    val seenStremioKeys = HashSet<String>(localStremio.size + stremioItems.size)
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

    val directKeys = localDirect.map { it to buildVodMatchKey(it, imdbLookup) }
    val stremioKeys = combinedStremio.map { it to buildVodMatchKey(it, imdbLookup) }

    // Detect titles that appear with multiple distinct release years (e.g. remakes like Dune 1984 & 2021)
    // so a yearless item is never ambiguously merged with the wrong remake.
    val yearsByTitle = HashMap<Pair<Kind, String>, MutableSet<Int>>()
    for ((_, key) in directKeys) {
        val y = key.year ?: continue
        if (key.normalizedTitle.isNotEmpty()) {
            yearsByTitle.getOrPut(key.kind to key.normalizedTitle) { HashSet(2) }.add(y)
        }
    }
    for ((_, key) in stremioKeys) {
        val y = key.year ?: continue
        if (key.normalizedTitle.isNotEmpty()) {
            yearsByTitle.getOrPut(key.kind to key.normalizedTitle) { HashSet(2) }.add(y)
        }
    }
    val ambiguousByKind: Map<Kind, Set<String>> = yearsByTitle.entries
        .filter { it.value.size > 1 }
        .groupBy({ it.key.first }, { it.key.second })
        .mapValues { it.value.toSet() }

    class MutableGroup(
        val index: Int,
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
            // Preserve MatflixTV IPTV priority first, then other IPTV, then media servers (Plex/Jellyfin/Emby/SMB),
            // sorting within the same origin by quality rank while keeping stable discovery order on ties.
            val orderedDirect = iptv.sortedWith(
                compareByDescending<UnifiedSourceOption> { originPriority(it.origin) }
                    .thenByDescending { it.qualityRank },
            )
            val primary = orderedDirect.firstOrNull()?.item ?: stremio.first().item
            return UnifiedVodGroup(
                primary = primary,
                iptvSources = orderedDirect,
                stremioSources = stremio.toList(),
            )
        }
    }

    // O(1) lookup indices to prevent quadratic scans on large Movies/Series result lists.
    val groups = ArrayList<MutableGroup>(directKeys.size + stremioKeys.size)
    val byImdb = HashMap<Pair<Kind, String>, MutableGroup>()
    val byTitleYear = HashMap<Triple<Kind, String, Int>, MutableList<MutableGroup>>()
    val byArticleYear = HashMap<Triple<Kind, String, Int>, MutableList<MutableGroup>>()
    val byExactTitle = HashMap<Pair<Kind, String>, MutableList<MutableGroup>>()

    fun indexKey(group: MutableGroup, key: VodMatchKey) {
        key.imdbId?.let { imdb -> byImdb.putIfAbsent(key.kind to imdb, group) }
        if (key.normalizedTitle.length >= 2) {
            key.year?.let { y ->
                val tyBucket = byTitleYear.getOrPut(Triple(key.kind, key.normalizedTitle, y)) { ArrayList(2) }
                if (group !in tyBucket) tyBucket += group
                val noArt = key.withoutArticle
                if (noArt.length >= 3) {
                    val ayBucket = byArticleYear.getOrPut(Triple(key.kind, noArt, y)) { ArrayList(2) }
                    if (group !in ayBucket) ayBucket += group
                }
            }
            if (key.normalizedTitle.length >= 3) {
                val etBucket = byExactTitle.getOrPut(key.kind to key.normalizedTitle) { ArrayList(2) }
                if (group !in etBucket) etBucket += group
            }
        }
    }

    fun findMatchingGroup(key: VodMatchKey): MutableGroup? {
        // 1. Direct O(1) IMDb ID hit.
        key.imdbId?.let { imdb ->
            val hit = byImdb[key.kind to imdb]
            if (hit != null && hit.matches(key)) return hit
        }

        val ambiguous = ambiguousByKind[key.kind].orEmpty()
        var best: MutableGroup? = null
        fun consider(bucket: List<MutableGroup>?) {
            if (bucket == null) return
            for (g in bucket) {
                if (best != null && g.index >= best!!.index) continue
                if (g.matches(key)) best = g
            }
        }

        if (key.year != null) {
            consider(byTitleYear[Triple(key.kind, key.normalizedTitle, key.year)])
            if (key.withoutArticle.length >= 3) {
                consider(byArticleYear[Triple(key.kind, key.withoutArticle, key.year)])
            }
            // A year-bearing item may match a yearless group only when the title is unambiguous in this pool.
            if (key.normalizedTitle.length >= 3 && key.normalizedTitle !in ambiguous) {
                consider(byExactTitle[key.kind to key.normalizedTitle])
            }
        } else if (key.normalizedTitle.length >= 3 && key.normalizedTitle !in ambiguous) {
            consider(byExactTitle[key.kind to key.normalizedTitle])
        }
        return best
    }

    // 1. Group non-Stremio local items first (preserving stable discovery order & combining quality/provider variants).
    for ((item, key) in directKeys) {
        val option = UnifiedSourceOption(
            origin = originOf(item),
            item = item,
            variantLabel = extractVodVariantLabel(item.name),
            qualityRank = vodQualityRank(item.name),
            providerName = providerNameOf(item),
        )
        val existing = findMatchingGroup(key)
        if (existing != null) {
            if (existing.iptv.none { it.item.providerId == item.providerId && it.item.remoteId == item.remoteId }) {
                existing.iptv += option
                existing.keys += key
                indexKey(existing, key)
            }
        } else {
            val created = MutableGroup(
                index = groups.size,
                kind = item.kind,
                keys = mutableListOf(key),
                iptv = mutableListOf(option),
                stremio = mutableListOf(),
            )
            groups += created
            indexKey(created, key)
        }
    }

    // 2. Attach matching Stremio items to existing groups; append unmatched Stremio-only titles after local results.
    for ((item, key) in stremioKeys) {
        val option = UnifiedSourceOption(
            origin = PlaybackOrigin.STREMIO,
            item = item,
            providerName = providerNameOf(item),
        )
        val existing = findMatchingGroup(key)
        if (existing != null) {
            if (existing.stremio.none { it.item.providerId == item.providerId && it.item.remoteId == item.remoteId }) {
                existing.stremio += option
                existing.keys += key
                indexKey(existing, key)
            }
        } else {
            val created = MutableGroup(
                index = groups.size,
                kind = item.kind,
                keys = mutableListOf(key),
                iptv = mutableListOf(),
                stremio = mutableListOf(option),
            )
            groups += created
            indexKey(created, key)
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
 * Merges episode lists across one or more non-Stremio variants (MatflixTV IPTV, other IPTV, Plex,
 * Jellyfin, Emby, SMB) and an optional Stremio series source.
 *
 * Matching is performed strictly by `(season, number)` — never by `remoteId`.
 * - Non-Stremio episodes are preferred as the primary episode entry (preserving primary remoteId and streamUrl).
 * - Missing episode thumbnail/plot/duration metadata may be enriched from Stremio.
 * - Episodes available only from Stremio (or only from a secondary variant) are included so the user
 *   can still play episodes missing from their primary source.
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
            if (ep.streamUrl.isBlank()) continue
            val key = ep.season to ep.number
            allKeys += key
            val list = iptvByKey.getOrPut(key) { mutableListOf() }
            if (list.none { it.sourceItem.providerId == option.item.providerId && it.sourceItem.remoteId == option.item.remoteId }) {
                list += UnifiedEpisodeChoice(
                    origin = option.origin,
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
            if (ep.streamUrl.isBlank()) continue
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
