package com.matflixtv.app.ui.live

import java.util.Locale
import com.matflixtv.app.data.repo.RailEntry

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

internal enum class GuideSelectionOrigin {
    NONE,
    AUTO_FALLBACK,
    AUTO_PREFERRED,
    EXPLICIT,
}

internal data class GuideResolution(
    val entry: RailEntry?,
    val origin: GuideSelectionOrigin,
)

private fun providerMatchTier(entry: RailEntry.Provider): Int? {
    val tiers = listOfNotNull(
        ukSkyTvMatchTier(entry.originalName),
        ukSkyTvMatchTier(entry.category.name),
    )
    return tiers.minOrNull()
}

/**
 * Finds the preferred initial TV Guide category ("UK Sky TV") among visible, unlocked
 * provider categories for the active playlist without relying on hardcoded IDs or ordering.
 * Considers both the original provider category name and the displayed (stripped/custom) name.
 */
internal fun findPreferredGuideEntry(
    entries: List<RailEntry>,
    parentalOn: Boolean,
): RailEntry? {
    val eligible = entries.filterIsInstance<RailEntry.Provider>().filter { entry ->
        !entry.category.hidden && !(parentalOn && entry.category.parentalLock)
    }
    return eligible.firstOrNull { providerMatchTier(it) == 1 }
        ?: eligible.firstOrNull { providerMatchTier(it) == 2 }
}

/**
 * Resolves which TV Guide category to display according to Matflix TV's priority order,
 * tracking whether the result came from an explicit choice or an automatic fallback/default:
 * 1. Explicit category navigation request (e.g. switching playlist to a target category).
 * 2. Active explicit in-memory category (user selection, startOn/showInGuide, or restored preference).
 * 3. Active playing stream's category (never jumping away from an already-playing channel).
 * 4. Previously saved TV Guide category for the active playlist (persisted across app restarts).
 * 5. First normal TV Guide visit: preferred "UK Sky TV" category when available and unlocked
 *    (superseding any temporary automatic fallback chosen while the playlist was still loading).
 * 6. Existing automatic fallback if still present, or standard fallback (first non-Catch-Up entry).
 */
internal fun resolveGuideEntryWithOrigin(
    entries: List<RailEntry>,
    pendingEntryKey: String?,
    currentEntryKey: String?,
    currentOrigin: GuideSelectionOrigin,
    playingCategoryId: Long?,
    savedChannelEntryKey: String?,
    savedGuideEntryKey: String?,
    parentalOn: Boolean,
): GuideResolution {
    if (entries.isEmpty()) return GuideResolution(null, GuideSelectionOrigin.NONE)
    pendingEntryKey?.let { key ->
        entries.firstOrNull { it.key == key }?.let { return GuideResolution(it, GuideSelectionOrigin.EXPLICIT) }
    }
    if (currentOrigin == GuideSelectionOrigin.EXPLICIT) {
        currentEntryKey?.let { key ->
            entries.firstOrNull { it.key == key }?.let { return GuideResolution(it, GuideSelectionOrigin.EXPLICIT) }
        }
    }
    if (playingCategoryId != null) {
        savedChannelEntryKey?.let { key ->
            entries.firstOrNull { it.key == key }?.let { return GuideResolution(it, GuideSelectionOrigin.EXPLICIT) }
        }
        entries.firstOrNull { it is RailEntry.Provider && it.category.id == playingCategoryId }
            ?.let { return GuideResolution(it, GuideSelectionOrigin.EXPLICIT) }
    }
    savedGuideEntryKey?.let { key ->
        entries.firstOrNull { it.key == key }?.let { return GuideResolution(it, GuideSelectionOrigin.EXPLICIT) }
    }
    findPreferredGuideEntry(entries, parentalOn)?.let {
        return GuideResolution(it, GuideSelectionOrigin.AUTO_PREFERRED)
    }
    if (currentOrigin == GuideSelectionOrigin.AUTO_FALLBACK) {
        currentEntryKey?.let { key ->
            entries.firstOrNull { it.key == key }?.let { return GuideResolution(it, GuideSelectionOrigin.AUTO_FALLBACK) }
        }
    }
    val fallback = entries.firstOrNull { it != RailEntry.CatchUp } ?: entries.firstOrNull()
    return GuideResolution(
        entry = fallback,
        origin = if (fallback != null) GuideSelectionOrigin.AUTO_FALLBACK else GuideSelectionOrigin.NONE,
    )
}

/**
 * Convenience wrapper retaining compatibility for callers/tests where a non-null [currentEntryKey]
 * represents an already-confirmed explicit category selection.
 */
internal fun resolveGuideEntry(
    entries: List<RailEntry>,
    pendingEntryKey: String?,
    currentEntryKey: String?,
    playingCategoryId: Long?,
    savedChannelEntryKey: String?,
    savedGuideEntryKey: String?,
    parentalOn: Boolean,
): RailEntry? = resolveGuideEntryWithOrigin(
    entries = entries,
    pendingEntryKey = pendingEntryKey,
    currentEntryKey = currentEntryKey,
    currentOrigin = if (currentEntryKey != null) GuideSelectionOrigin.EXPLICIT else GuideSelectionOrigin.NONE,
    playingCategoryId = playingCategoryId,
    savedChannelEntryKey = savedChannelEntryKey,
    savedGuideEntryKey = savedGuideEntryKey,
    parentalOn = parentalOn,
).entry
