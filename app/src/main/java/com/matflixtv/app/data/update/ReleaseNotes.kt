package com.matflixtv.app.data.update

import android.content.Context
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import com.matflixtv.app.R

/** Lightweight icon identifier for each release note section rendered in [WhatsNewDialog]. */
enum class ReleaseNoteIcon {
    MOVIES_SERIES,
    LIVE_TV,
    LOADING,
    SETUP,
    STREMIO,
    STABILITY,
    GENERAL,
}

/** A single visual group inside a version's structured What's New dialog. */
data class ReleaseNoteSection(
    val title: String,
    val icon: ReleaseNoteIcon,
    val items: List<String>,
)

/** Structured What's New content shown once after upgrading to [version]. */
data class ReleaseNotes(
    val version: String,
    val heading: String,
    val intro: String? = null,
    val sections: List<ReleaseNoteSection>,
    val footer: String? = null,
)

private data class ReleaseSectionSpec(
    @StringRes val titleRes: Int,
    val icon: ReleaseNoteIcon,
    @ArrayRes val itemsRes: Int,
)

private data class BundledReleaseSpec(
    val version: String,
    @StringRes val headingRes: Int? = null,
    @StringRes val introRes: Int? = null,
    val sections: List<ReleaseSectionSpec>,
    @StringRes val footerRes: Int? = null,
)

/**
 * Resource-backed release notes catalog.
 *
 * Future releases can add a new [BundledReleaseSpec] entry and corresponding resources in
 * `res/values/strings_whats_new.xml` without modifying the dialog UI.
 */
object ReleaseNotesCatalog {
    private val bundled: Map<String, BundledReleaseSpec> = mapOf(
        "1.3.2" to BundledReleaseSpec(
            version = "1.3.2",
            introRes = R.string.whats_new_1_3_2_intro,
            sections = listOf(
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_3_2_sec_movies_series,
                    icon = ReleaseNoteIcon.MOVIES_SERIES,
                    itemsRes = R.array.whats_new_1_3_2_items_movies_series,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_3_2_sec_live_tv,
                    icon = ReleaseNoteIcon.LIVE_TV,
                    itemsRes = R.array.whats_new_1_3_2_items_live_tv,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_3_2_sec_loading,
                    icon = ReleaseNoteIcon.LOADING,
                    itemsRes = R.array.whats_new_1_3_2_items_loading,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_3_2_sec_setup,
                    icon = ReleaseNoteIcon.SETUP,
                    itemsRes = R.array.whats_new_1_3_2_items_setup,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_3_2_sec_stremio,
                    icon = ReleaseNoteIcon.STREMIO,
                    itemsRes = R.array.whats_new_1_3_2_items_stremio,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_3_2_sec_stability,
                    icon = ReleaseNoteIcon.STABILITY,
                    itemsRes = R.array.whats_new_1_3_2_items_stability,
                ),
            ),
            footerRes = R.string.whats_new_1_3_2_footer,
        ),
        "1.4.0" to BundledReleaseSpec(
            version = "1.4.0",
            headingRes = R.string.whats_new_1_4_0_heading,
            introRes = R.string.whats_new_1_4_0_intro,
            sections = listOf(
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_4_0_sec_performance,
                    icon = ReleaseNoteIcon.LOADING,
                    itemsRes = R.array.whats_new_1_4_0_items_performance,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_4_0_sec_movies_series,
                    icon = ReleaseNoteIcon.MOVIES_SERIES,
                    itemsRes = R.array.whats_new_1_4_0_items_movies_series,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_4_0_sec_live_tv,
                    icon = ReleaseNoteIcon.LIVE_TV,
                    itemsRes = R.array.whats_new_1_4_0_items_live_tv,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_4_0_sec_stremio,
                    icon = ReleaseNoteIcon.STREMIO,
                    itemsRes = R.array.whats_new_1_4_0_items_stremio,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_4_0_sec_multi_watch,
                    icon = ReleaseNoteIcon.GENERAL,
                    itemsRes = R.array.whats_new_1_4_0_items_multi_watch,
                ),
                ReleaseSectionSpec(
                    titleRes = R.string.whats_new_1_4_0_sec_user_experience,
                    icon = ReleaseNoteIcon.SETUP,
                    itemsRes = R.array.whats_new_1_4_0_items_user_experience,
                ),
            ),
            footerRes = R.string.whats_new_1_4_0_footer,
        ),
    )

    /** Normalizes tags like `v1.4.0` or `1.4.0-tvtest` into the canonical release key (`1.4.0`). */
    internal fun normalizeVersionKey(version: String): String =
        version.trim().trimStart('v', 'V').substringBefore('-')

    /** True if structured bundled release notes exist locally for [version]. */
    fun hasBundledNotes(version: String): Boolean = normalizeVersionKey(version) in bundled

    /** Loads the bundled structured release notes for [version] from Android resources, or null if none exist. */
    fun forVersion(context: Context, version: String): ReleaseNotes? {
        val normalized = normalizeVersionKey(version)
        val spec = bundled[normalized] ?: return null
        val sections = spec.sections.mapNotNull { sec ->
            val items = context.resources.getStringArray(sec.itemsRes)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (items.isEmpty()) null else ReleaseNoteSection(
                title = context.getString(sec.titleRes),
                icon = sec.icon,
                items = items,
            )
        }
        if (sections.isEmpty()) return null
        return ReleaseNotes(
            version = normalized,
            heading = spec.headingRes?.let { context.getString(it) }
                ?: context.getString(R.string.whats_new_heading, normalized),
            intro = spec.introRes?.let { context.getString(it) },
            sections = sections,
            footer = spec.footerRes?.let { context.getString(it) },
        )
    }
}

/**
 * Fallback parser for future remote GitHub release notes when a future version does not have
 * bundled resource notes yet. Produces a structured [ReleaseNotes] suitable for [WhatsNewDialog].
 */
internal fun parseReleaseNotesMarkdown(
    version: String,
    heading: String,
    markdown: String,
    defaultSectionTitle: String = "Highlights",
): ReleaseNotes? {
    val clean = plainNotes(markdown, max = Int.MAX_VALUE)
    if (clean.isBlank()) return null

    val sections = mutableListOf<ReleaseNoteSection>()
    var currentTitle: String? = null
    val currentItems = mutableListOf<String>()
    val introLines = mutableListOf<String>()

    fun flushSection() {
        if (currentItems.isNotEmpty()) {
            val title = currentTitle ?: defaultSectionTitle
            sections += ReleaseNoteSection(
                title = title,
                icon = inferReleaseNoteIcon(title),
                items = currentItems.toList(),
            )
            currentItems.clear()
        }
    }

    for (rawLine in markdown.lines()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue
        when {
            trimmed.startsWith("#") -> {
                flushSection()
                val title = trimmed.trimStart('#', ' ')
                    .replace("**", "")
                    .replace(Regex("""\[([^\]]+)\]\([^)]*\)"""), "$1")
                    .trim()
                if (title.isNotEmpty()) currentTitle = title
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ") -> {
                val bullet = trimmed.drop(2)
                    .replace("**", "")
                    .replace(Regex("""\[([^\]]+)\]\([^)]*\)"""), "$1")
                    .trim()
                if (bullet.isNotEmpty()) currentItems += bullet
            }
            else -> {
                val text = trimmed
                    .replace("**", "")
                    .replace(Regex("""\[([^\]]+)\]\([^)]*\)"""), "$1")
                    .trim()
                if (text.isNotEmpty()) {
                    if (currentTitle == null && sections.isEmpty()) introLines += text
                    else currentItems += text
                }
            }
        }
    }
    flushSection()

    val finalSections = if (sections.isNotEmpty()) {
        sections
    } else if (introLines.isNotEmpty()) {
        listOf(ReleaseNoteSection(title = defaultSectionTitle, icon = ReleaseNoteIcon.GENERAL, items = introLines))
    } else {
        return null
    }

    return ReleaseNotes(
        version = ReleaseNotesCatalog.normalizeVersionKey(version),
        heading = heading,
        intro = if (sections.isNotEmpty() && introLines.isNotEmpty()) introLines.joinToString(" ") else null,
        sections = finalSections,
        footer = null,
    )
}

private fun inferReleaseNoteIcon(title: String): ReleaseNoteIcon {
    val lower = title.lowercase()
    return when {
        "movie" in lower || "series" in lower || "trailer" in lower -> ReleaseNoteIcon.MOVIES_SERIES
        "live" in lower || "catch" in lower || "channel" in lower && "load" !in lower -> ReleaseNoteIcon.LIVE_TV
        "load" in lower || "vpn" in lower || "network" in lower -> ReleaseNoteIcon.LOADING
        "setup" in lower || "onboard" in lower -> ReleaseNoteIcon.SETUP
        "stremio" in lower -> ReleaseNoteIcon.STREMIO
        "stabil" in lower || "perform" in lower || "fix" in lower -> ReleaseNoteIcon.STABILITY
        else -> ReleaseNoteIcon.GENERAL
    }
}
