package org.imdtv.iptvtv.ui.live

import java.util.Locale
import org.imdtv.iptvtv.data.repo.RailEntry

private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
private val QUALITY_TOKENS = setOf("hd", "fhd", "uhd", "4k", "sd", "hevc", "raw")

/**
 * Splits a provider category name into lowercase alphanumeric tokens, stripping common
 * separator/punctuation characters and leading/trailing video quality tags.
 */
internal fun guideCategoryTokens(name: String): List<String> {
    val raw = NON_ALNUM.replace(name.lowercase(Locale.ROOT), " ")
        .trim()
        .split(' ')
        .filter { it.isNotEmpty() }
    if (raw.isEmpty()) return emptyList()
    var start = 0
    var end = raw.size
    while (start < end && raw[start] in QUALITY_TOKENS) start++
    while (end > start && raw[end - 1] in QUALITY_TOKENS) end--
    return if (start < end) raw.subList(start, end) else raw
}

/**
 * Returns the preference tier for matching the preferred initial TV Guide category ("UK Sky TV"):
 * - `1`: exact UK Sky TV variations (e.g. "UK Sky TV", "UK | SKY TV", "UK - Sky TV", "Sky TV UK").
 * - `2`: close "UK Sky" variation without explicit "TV" when no Tier 1 category exists.
 * - `null`: non-matching categories (explicitly excludes UK Sky Sports, UK Sky Cinema, UK Sky Movies,
 *   UK Sky News, Sky Germany, USA TV, etc.).
 */
internal fun ukSkyTvMatchTier(name: String): Int? = when (guideCategoryTokens(name)) {
    listOf("uk", "sky", "tv"),
    listOf("sky", "tv", "uk"),
    listOf("gb", "sky", "tv"),
    listOf("sky", "tv", "gb"),
    listOf("united", "kingdom", "sky", "tv"),
    listOf("sky", "tv", "united", "kingdom") -> 1

    listOf("uk", "sky"),
    listOf("sky", "uk"),
    listOf("gb", "sky"),
    listOf("sky", "gb") -> 2

    else -> null
}

/**
 * Finds the preferred initial TV Guide category ("UK Sky TV") among visible, unlocked
 * provider categories for the active playlist without relying on hardcoded IDs or ordering.
 */
internal fun findPreferredGuideEntry(
    entries: List<RailEntry>,
    parentalOn: Boolean,
): RailEntry? {
    val eligible = entries.filterIsInstance<RailEntry.Provider>().filter { entry ->
        !entry.category.hidden && !(parentalOn && entry.category.parentalLock)
    }
    return eligible.firstOrNull { ukSkyTvMatchTier(it.category.name) == 1 }
        ?: eligible.firstOrNull { ukSkyTvMatchTier(it.category.name) == 2 }
}

/**
 * Resolves which TV Guide category to display according to Matflix TV's priority order:
 * 1. Explicit category navigation request (e.g. switching playlist to a target category).
 * 2. Active in-memory category (preserving navigation across Home, VOD, Settings, fullscreen, or startOn/showInGuide).
 * 3. Active playing stream's category (never jumping away from an already-playing channel).
 * 4. Previously saved TV Guide category for the active playlist (persisted across app restarts).
 * 5. First normal TV Guide visit: preferred "UK Sky TV" category when available and unlocked.
 * 6. Standard fallback: first non-Catch-Up entry, or the first entry if only Catch-Up exists.
 */
internal fun resolveGuideEntry(
    entries: List<RailEntry>,
    pendingEntryKey: String?,
    currentEntryKey: String?,
    playingCategoryId: Long?,
    savedChannelEntryKey: String?,
    savedGuideEntryKey: String?,
    parentalOn: Boolean,
): RailEntry? {
    pendingEntryKey?.let { key ->
        entries.firstOrNull { it.key == key }?.let { return it }
    }
    currentEntryKey?.let { key ->
        entries.firstOrNull { it.key == key }?.let { return it }
    }
    if (playingCategoryId != null) {
        savedChannelEntryKey?.let { key ->
            entries.firstOrNull { it.key == key }?.let { return it }
        }
        entries.firstOrNull { it is RailEntry.Provider && it.category.id == playingCategoryId }?.let { return it }
    }
    savedGuideEntryKey?.let { key ->
        entries.firstOrNull { it.key == key }?.let { return it }
    }
    findPreferredGuideEntry(entries, parentalOn)?.let { return it }
    return entries.firstOrNull { it != RailEntry.CatchUp } ?: entries.firstOrNull()
}
