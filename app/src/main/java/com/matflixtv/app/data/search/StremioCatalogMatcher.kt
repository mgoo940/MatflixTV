package com.matflixtv.app.data.search

import com.matflixtv.app.data.addons.TitleMatcher
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import java.util.Locale

private val TMDB_ID_RX = Regex("""(?i)(?:^|[:/])tmdb[:/](\d{1,10})(?:$|[:/])""")
private val AMPERSAND_RX = Regex("""\s*&\s*""")
private val LEADING_ARTICLE_ALT_RX = Regex("""^(?:the|a|an)\s+""")
private val ROMAN_TOKEN_MAP = mapOf(
    "ii" to "2",
    "iii" to "3",
    "iv" to "4",
    "v" to "5",
    "vi" to "6",
    "vii" to "7",
    "viii" to "8",
    "ix" to "9",
    "x" to "10",
)

/** Returns true when [item] originates from a Stremio provider/catalogue. */
fun isStremioVodItem(item: VodItem, providers: Map<Long, ProviderEntity>): Boolean =
    providers[item.providerId]?.type == ProviderType.STREMIO ||
        item.streamUrl?.startsWith(STREMIO_PLAY) == true

/** Extracts a numeric TMDB identifier from a remoteId string such as `"tmdb:12345"`, if present. */
fun extractLocalTmdbId(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    return TMDB_ID_RX.find(raw.trim())?.groupValues?.getOrNull(1)?.toLongOrNull()
}

/**
 * Generates up to 2 concise, high-signal local search queries for on-demand lookup of a single
 * Stremio title against the in-memory [SearchRepository] folded index.
 *
 * Strips quality/country markers and trailing years strictly for querying — never alters display titles.
 */
fun buildLocalCandidateQueries(item: VodItem): List<String> {
    val parsed = TitleMatcher.parse(item.name, item.year, item.remoteId)
    val base = parsed.cleanTitle.trim().ifEmpty { item.name.trim() }
    if (base.isEmpty()) return emptyList()

    val queries = LinkedHashSet<String>(2)
    queries += base

    // Add a safe secondary query when the title contains an ampersand or subtitle separator
    // (e.g. "Fast & Furious" vs "Fast and Furious", or "Mission: Impossible - Fallout").
    val alt = when {
        '&' in base -> AMPERSAND_RX.replace(base, " and ").trim()
        base.contains(" and ", ignoreCase = true) -> base.replace(Regex("""(?i)\s+and\s+"""), " & ").trim()
        ':' in base -> base.substringBefore(':').trim().takeIf { it.length >= 4 }
        else -> null
    }
    if (!alt.isNullOrBlank() && !alt.equals(base, ignoreCase = true)) {
        queries += alt
    }
    return queries.toList()
}

/**
 * Conservative alternative-title normalisation used ONLY as Tier 3 fallback after exact IMDb/TMDB ID
 * and exact normalised title + year matching. Handles `&` ↔ `and`, leading articles (`the`/`a`/`an`),
 * and simple Roman numeral sequel tokens (`II` → `2`) without collapsing unrelated titles.
 */
internal fun conservativeAlternativeTitle(normalizedTitle: String): String {
    if (normalizedTitle.isBlank()) return ""
    val replacedAmp = AMPERSAND_RX.replace(normalizedTitle, " and ")
    val tokens = replacedAmp.lowercase(Locale.ROOT)
        .replace(Regex("""[^a-z0-9\s]+"""), " ")
        .trim()
        .split(Regex("""\s+"""))
        .filter { it.isNotEmpty() }
        .map { token -> ROMAN_TOKEN_MAP[token] ?: token }
    val joined = tokens.joinToString(" ")
    return LEADING_ARTICLE_ALT_RX.replaceFirst(joined, "").trim()
}

/** Priority rank for ordering matched local playlist sources (Matflix TV IPTV highest). */
private fun browseOriginPriority(origin: PlaybackOrigin): Int = when (origin) {
    PlaybackOrigin.MATFLIX_TV -> 400
    PlaybackOrigin.IPTV -> 300
    PlaybackOrigin.PLEX, PlaybackOrigin.JELLYFIN, PlaybackOrigin.EMBY, PlaybackOrigin.SMB -> 200
    PlaybackOrigin.STREMIO -> 100
}

/**
 * On-demand single-title matcher that cross-references ONE opened Stremio catalogue title against
 * a bounded list of locally available non-Stremio playlist candidates.
 *
 * Matching priority:
 * 1. Verified local IMDb ID or TMDB ID (exact match, same [Kind]).
 * 2. Normalised title + release year (handling quality markers, country prefixes, and leading articles;
 *    never merges remakes with differing years or ambiguous yearless remake sets).
 * 3. Conservative, unambiguous alternative-title match (requiring same [Kind], substantive length,
 *    and compatible release year when present, with zero conflicting candidates).
 *
 * When matched, returns a [UnifiedVodGroup] with:
 * - `primary` = highest-priority local playlist item (Matflix TV IPTV first, preserving its exact
 *   original title, quality markers, Room ID, category ID, and poster),
 * - `iptvSources` = all matching local variants ordered by origin priority and quality rank,
 * - `stremioSources` = `[stremioOption]` so the user can always switch to Stremio via Choose Source.
 *
 * Returns `null` when no reliable local match exists so the original Stremio playback flow is preserved.
 */
fun matchStremioTitleToLocalCandidates(
    stremioItem: VodItem,
    localCandidates: List<VodItem>,
    providers: Map<Long, ProviderEntity>,
    imdbLookup: (VodItem) -> String? = { null },
    tmdbLookup: (VodItem) -> Long? = { null },
): UnifiedVodGroup? {
    if (localCandidates.isEmpty()) return null

    // Filter out wrong kind or any Stremio items that slipped into candidates.
    val eligible = localCandidates.filter { candidate ->
        candidate.kind == stremioItem.kind &&
            providers[candidate.providerId]?.type != ProviderType.STREMIO &&
            candidate.streamUrl?.startsWith(STREMIO_PLAY) != true
    }
    if (eligible.isEmpty()) return null

    val stremioKey = buildVodMatchKey(stremioItem, imdbLookup)
    val stremioTmdbId = extractLocalTmdbId(stremioItem.remoteId) ?: tmdbLookup(stremioItem)
    val stremioAlt = conservativeAlternativeTitle(stremioKey.normalizedTitle)

    data class ScoredCandidate(
        val item: VodItem,
        val key: VodMatchKey,
        val tmdbId: Long?,
        val altTitle: String,
    )

    val parsedCandidates = eligible.map { candidate ->
        val key = buildVodMatchKey(candidate, imdbLookup)
        val tmdbId = extractLocalTmdbId(candidate.remoteId) ?: tmdbLookup(candidate)
        ScoredCandidate(
            item = candidate,
            key = key,
            tmdbId = tmdbId,
            altTitle = conservativeAlternativeTitle(key.normalizedTitle),
        )
    }

    // Detect titles that appear with multiple distinct release years in the candidate pool (remake guard).
    val yearsByTitle = HashMap<String, MutableSet<Int>>()
    val yearsByAlt = HashMap<String, MutableSet<Int>>()
    for (c in parsedCandidates) {
        c.key.year?.let { y ->
            if (c.key.normalizedTitle.isNotEmpty()) {
                yearsByTitle.getOrPut(c.key.normalizedTitle) { HashSet() }.add(y)
            }
            if (c.altTitle.isNotEmpty()) {
                yearsByAlt.getOrPut(c.altTitle) { HashSet() }.add(y)
            }
        }
    }
    stremioKey.year?.let { y ->
        if (stremioKey.normalizedTitle.isNotEmpty()) {
            yearsByTitle.getOrPut(stremioKey.normalizedTitle) { HashSet() }.add(y)
        }
        if (stremioAlt.isNotEmpty()) {
            yearsByAlt.getOrPut(stremioAlt) { HashSet() }.add(y)
        }
    }
    val ambiguousYearlessTitles = yearsByTitle.filterValues { years ->
        years.size > 1 && (years.max() - years.min()) > 1
    }.keys
    val ambiguousYearlessAlts = yearsByAlt.filterValues { years ->
        years.size > 1 && (years.max() - years.min()) > 1
    }.keys

    // Tier 1: Verified local IMDb ID or TMDB ID match (preserving distinct editions).
    val tier1 = parsedCandidates.filter { c ->
        if (stremioKey.editionTag != c.key.editionTag) return@filter false
        val imdbMatch = stremioKey.imdbId != null && c.key.imdbId != null && stremioKey.imdbId == c.key.imdbId
        val imdbConflict = stremioKey.imdbId != null && c.key.imdbId != null && stremioKey.imdbId != c.key.imdbId
        val tmdbMatch = !imdbConflict && stremioTmdbId != null && c.tmdbId != null && stremioTmdbId == c.tmdbId
        imdbMatch || tmdbMatch
    }

    // Tier 2: Normalised title + release year (reusing conservative UnifiedVodSearch rules, plus ±1 year tolerance
    // when no exact-year remake exists in the pool).
    val tier2 = if (tier1.isNotEmpty()) {
        tier1
    } else {
        parsedCandidates.filter { c ->
            if (stremioKey.editionTag != c.key.editionTag) return@filter false
            // If both sides have verified differing IMDb/TMDB IDs, never match.
            if (stremioKey.imdbId != null && c.key.imdbId != null && stremioKey.imdbId != c.key.imdbId) return@filter false
            if (stremioTmdbId != null && c.tmdbId != null && stremioTmdbId != c.tmdbId) return@filter false

            if (isConfidentVodMatch(stremioKey, c.key, ambiguousYearlessTitles)) return@filter true

            // Allow ±1 release year difference (common festival vs theatrical year skew between Stremio and IPTV)
            // ONLY when normalised title matches exactly and there are no conflicting remake years in the pool.
            val sy = stremioKey.year
            val cy = c.key.year
            sy != null && cy != null &&
                kotlin.math.abs(sy - cy) == 1 &&
                stremioKey.normalizedTitle.length >= 3 &&
                (stremioKey.normalizedTitle == c.key.normalizedTitle ||
                    (stremioKey.withoutArticle.length >= 3 && stremioKey.withoutArticle == c.key.withoutArticle)) &&
                stremioKey.normalizedTitle !in ambiguousYearlessTitles
        }
    }

    // Tier 3: Conservative unambiguous alternative-title match (e.g. "&" vs "and", Roman numeral sequel,
    // leading article normalization) requiring substantive title length and compatible release year.
    val matched = if (tier2.isNotEmpty()) {
        tier2
    } else if (stremioAlt.length >= 4 && stremioAlt !in ambiguousYearlessAlts) {
        val altHits = parsedCandidates.filter { c ->
            if (stremioKey.editionTag != c.key.editionTag) return@filter false
            if (stremioKey.imdbId != null && c.key.imdbId != null && stremioKey.imdbId != c.key.imdbId) return@filter false
            if (stremioTmdbId != null && c.tmdbId != null && stremioTmdbId != c.tmdbId) return@filter false
            if (c.altTitle != stremioAlt) return@filter false
            val sy = stremioKey.year
            val cy = c.key.year
            when {
                sy != null && cy != null -> kotlin.math.abs(sy - cy) <= 1
                // If one side lacks a year, require at least 5 chars and no multi-year ambiguity.
                else -> stremioAlt.length >= 5 && c.altTitle !in ambiguousYearlessAlts
            }
        }
        // Only accept Tier 3 if all matched candidates agree on the same release year (unambiguous).
        val distinctYears = altHits.mapNotNull { it.key.year }.distinct()
        val yearSpan = if (distinctYears.size >= 2) distinctYears.max() - distinctYears.min() else 0
        if (yearSpan <= 1) altHits else emptyList()
    } else {
        emptyList()
    }

    if (matched.isEmpty()) return null

    // Deduplicate by (providerId, id) and order with Matflix TV IPTV first, then other IPTV,
    // then media servers, then exact release-year match, then highest video quality rank.
    val stremioYear = stremioKey.year
    val orderedLocal = matched
        .distinctBy { it.item.providerId to it.item.id }
        .map { sc ->
            val prov = providers[sc.item.providerId]
            val origin = classifyPlaybackOrigin(prov)
            val option = UnifiedSourceOption(
                origin = origin,
                item = sc.item,
                variantLabel = extractVodVariantLabel(sc.item.name),
                qualityRank = vodQualityRank(sc.item.name),
                providerName = prov?.name,
            )
            val exactYear = stremioYear != null && sc.key.year == stremioYear
            Triple(option, exactYear, sc.item.id)
        }
        .sortedWith(
            compareByDescending<Triple<UnifiedSourceOption, Boolean, Long>> { browseOriginPriority(it.first.origin) }
                .thenByDescending { it.second }
                .thenByDescending { it.first.qualityRank }
                .thenBy { it.third },
        )
        .map { it.first }

    if (orderedLocal.isEmpty()) return null

    val stremioProvider = providers[stremioItem.providerId]
    val stremioOption = UnifiedSourceOption(
        origin = PlaybackOrigin.STREMIO,
        item = stremioItem,
        variantLabel = null,
        qualityRank = 0,
        providerName = stremioProvider?.name ?: "Stremio",
    )

    return UnifiedVodGroup(
        primary = orderedLocal.first().item,
        iptvSources = orderedLocal,
        stremioSources = listOf(stremioOption),
    )
}

/**
 * Bounded thread-safe LRU cache for on-demand Stremio-to-playlist detail matches.
 * Tracks signatures per [Kind] so refreshing movies does not evict cached series matches,
 * and supports targeted [invalidateKind] as well as full [clear].
 */
class StremioBrowseMatchCache(private val maxEntries: Int = 128) {
    private val lock = Any()
    private val lastSignatureByKind = HashMap<Kind, String>()
    // Nullable value wrapper differentiates a cached miss (no playlist match) from an uncached entry.
    private data class Entry(val group: UnifiedVodGroup?)
    private val lru = object : LinkedHashMap<Pair<Kind, Long>, Entry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Kind, Long>, Entry>?): Boolean =
            size > maxEntries
    }

    private fun evictKindLocked(kind: Kind) {
        val it = lru.entries.iterator()
        while (it.hasNext()) {
            if (it.next().key.first == kind) it.remove()
        }
    }

    fun get(detailKey: Pair<Kind, Long>, signature: String): Pair<Boolean, UnifiedVodGroup?> {
        synchronized(lock) {
            val kind = detailKey.first
            if (lastSignatureByKind[kind] != signature) {
                lastSignatureByKind[kind] = signature
                evictKindLocked(kind)
                return false to null
            }
            val hit = lru[detailKey] ?: return false to null
            return true to hit.group
        }
    }

    fun put(detailKey: Pair<Kind, Long>, signature: String, group: UnifiedVodGroup?) {
        synchronized(lock) {
            val kind = detailKey.first
            if (lastSignatureByKind[kind] != signature) {
                lastSignatureByKind[kind] = signature
                evictKindLocked(kind)
            }
            lru[detailKey] = Entry(group)
        }
    }

    /** Removes a single entry (e.g. after pre-playback revalidation detects a removed or hidden item). */
    fun remove(detailKey: Pair<Kind, Long>) {
        synchronized(lock) {
            lru.remove(detailKey)
        }
    }

    /** Targeted invalidation for a single VOD [kind] without disturbing cached entries of the other kind. */
    fun invalidateKind(kind: Kind) {
        synchronized(lock) {
            lastSignatureByKind.remove(kind)
            evictKindLocked(kind)
        }
    }

    fun clear() {
        synchronized(lock) {
            lastSignatureByKind.clear()
            lru.clear()
        }
    }

    fun size(): Int = synchronized(lock) { lru.size }
}

/**
 * Returns a new bounded [LinkedHashMap] containing [key] -> [group] with LRU-like insertion-order
 * eviction so long browsing sessions never accumulate unbounded resolved title records.
 */
fun putBoundedBrowseGroup(
    current: Map<Pair<Kind, Long>, UnifiedVodGroup>,
    key: Pair<Kind, Long>,
    group: UnifiedVodGroup,
    maxEntries: Int = 64,
): Map<Pair<Kind, Long>, UnifiedVodGroup> {
    if (maxEntries <= 0) return emptyMap()
    val next = LinkedHashMap<Pair<Kind, Long>, UnifiedVodGroup>(minOf(current.size + 1, maxEntries) + 1)
    for ((k, v) in current) {
        if (k != key) next[k] = v
    }
    while (next.size >= maxEntries) {
        val oldestKey = next.keys.firstOrNull() ?: break
        next.remove(oldestKey)
    }
    next[key] = group
    return next
}

/**
 * Snapshot of live request generation, matching configuration, targeted VOD table revision,
 * and parental control state used to guard in-flight Stremio browse lookups before publishing.
 */
data class StremioBrowseValidationContext(
    val expectedGen: Long,
    val currentGen: Long,
    val mergeEnabled: Boolean,
    val expectedConfigSig: String,
    val currentConfigSig: String,
    val expectedVodRev: Long,
    val currentVodRev: Long,
    val expectedParentalSig: String,
    val currentParentalSig: String,
) {
    fun isStillValid(): Boolean =
        expectedGen == currentGen &&
            mergeEnabled &&
            expectedConfigSig == currentConfigSig &&
            expectedVodRev == currentVodRev &&
            expectedParentalSig == currentParentalSig
}

