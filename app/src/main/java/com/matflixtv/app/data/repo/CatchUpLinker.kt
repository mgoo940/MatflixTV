package com.matflixtv.app.data.repo

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CatchUpLinkEntity
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.SQL_CHUNK
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Redacted numeric catch-up summary attached to Send Logs diagnostics. */
data class CatchUpDiagnostics(
    val nativeChannels: Int,
    val linkedChannels: Int,
    val sameCategoryLinks: Int,
    val crossCategoryLinks: Int,
    val ukSkyTvLinkedChannels: Int,
)

/**
 * Automatic Catch-up Source Linking.
 *
 * Allows live channels without native provider catch-up (`archiveDays == null`) to use the catch-up
 * archive of a high-confidence equivalent channel within the **same playlist**, while keeping live
 * playback, category, logo, name, number, favourites, and parental controls strictly on the original channel.
 *
 * Matching is intentionally conservative:
 * - Strips genuine leading EPG / Sky channel number prefixes (e.g. `101 BBC One FHD`, `401 Sky Sports Main Event HD`,
 *   `203 ITV1 +1 HD`, `UK: 101 BBC One FHD`) for matching ONLY, without altering display names or channel numbers.
 * - Preserves numerical identities that are part of channel names (`BBC One` vs `BBC Two`, `Channel 4` vs `Channel 5`,
 *   `ITV1` vs `ITV1 +1`, `Sky Sports 1` vs `2`, `4Music`, `5Star`, `5USA`, `4Seven`, `24/7`, years).
 * - Never links across different providers/playlists.
 * - Never links channels with conflicting time-shift markers (`+1`, `+2`, `+24`).
 * - Never links channels with conflicting regional/local tags (e.g. `BBC One Scotland` vs `BBC One London` or generic `BBC One`).
 * - Never links channels with conflicting country codes (`UK` vs `US` / `IE`).
 * - Never links channels whose resolved EPG IDs or current/recent EPG schedules conflict.
 * - Supports donors across all categories in the same playlist (including hidden categories), while never allowing
 *   a parental-locked donor channel/category to serve catch-up to an unlocked channel.
 * - Recognises main UK Sky TV category variations (`UK | SKY TV`, `UK | SKY UK`, etc.) without misclassifying
 *   specialty categories such as `UK | SKY SPORTS` or `UK | SKY CINEMA`.
 */
object CatchUpMatcher {

    /** Minimal channel metadata needed for pure, deterministic catch-up source matching. */
    data class Candidate(
        val id: Long,
        val providerId: Long,
        val name: String,
        val tvgId: String?,
        val categoryName: String?,
        val categoryCountry: String?,
        val archiveDays: Int?,
        val streamUrl: String,
        val hidden: Boolean = false,
        val epgXmltvId: String? = null,
        val recentProgrammeTitles: Set<String> = emptySet(),
        val channelNumber: Int? = null,
        val categoryId: Long? = null,
        val parentalLocked: Boolean = false,
    )

    data class MatchDecision(
        val channelId: Long,
        val donorChannelId: Long,
        val donorArchiveDays: Int,
        val confidence: Int,
    )

    /**
     * Explicit hard-coded catch-up donor exceptions for three specific main UK Sky TV regional
     * channels whose national equivalent in another category of the same playlist provides catch-up.
     *
     * Strictly scoped to these three channels — never relaxes regional matching or EPG safeguards
     * for any other channel.
     */
    internal enum class ExplicitUkSkyCatchUpException(val donorBaseKey: String) {
        BBC_ONE_LONDON("bbc 1"),
        BBC_TWO_NETWORK_ENGLAND_SCOTLAND("bbc 2"),
        ITV1_LONDON("itv 1"),
    }

    internal const val CONFIDENCE_EXPLICIT_UK_SKY_EXCEPTION = 75
    private const val MIN_EXACT_MATCH_CONFIDENCE = 80

    internal data class ChannelProfile(
        val candidate: Candidate,
        val baseKey: String,
        val country: String?,
        val region: String?,
        val timeshift: String?,
        val numbers: List<String>,
        val tvgKey: String?,
        val epgKey: String?,
        val isUkSkyTvCategory: Boolean,
        val isUkContext: Boolean,
        val usedAmbiguousAlias: Boolean,
        val explicitUkSkyException: ExplicitUkSkyCatchUpException?,
        val qualityScore: Int,
    )

    private val PREFIX_COUNTRY_RX = Regex(
        """^\s*[\[(|]?\s*(UK|GB|US|USA|IE|IRE|ROI|CA|CAN|AU|AUS|DE|FR|ES|IT|NL|PT|BE|SE|NO|DK|FI|PL|TR|IN|ZA|NZ)\s*[\])|:\-]+\s*""",
        RegexOption.IGNORE_CASE,
    )
    // Bracketed / explicitly delimited leading channel number prefixes, e.g. "[101] BBC One", "101: BBC One",
    // "101 - BBC One", "101 | BBC One", "101. BBC One", "01) BBC One".
    private val EXPLICIT_LEADING_NUM_RX = Regex("""^\s*(?:\[(\d{1,4})\]|\((\d{1,4})\)|(\d{1,4})\s*[:|\-.)]+)\s+(.+)$""")
    // Bare whitespace-separated 3-digit (Sky/EPG 100..999) or 4-digit non-year leading channel number prefixes,
    // e.g. "101 BBC One FHD", "401 Sky Sports Main Event HD", "203 ITV1 +1 HD".
    // Deliberately excludes single-digit (e.g. "4 Music", "5 Star") and 2-digit bare prefixes unless matched
    // against explicit separator or candidate channelNumber, and excludes glued digits like "4Music" / "5Star" / "24/7".
    private val BARE_LEADING_NUM_RX = Regex("""^\s*(\d{2,4})\s+(.+)$""")
    private val TIMESHIFT_RX = Regex("""(?:\+\s*(1|2|3|4|12|24)|plus\s*(1|2|24))\b""", RegexOption.IGNORE_CASE)
    private val QUALITY_TOKENS = setOf(
        "uhd", "4k", "fhd", "hd", "sd", "hevc", "h265", "265", "h264", "264", "raw",
        "50fps", "60fps", "30fps", "fps", "hdr", "hdr10", "dv", "dolby", "1080p", "720p", "2160p",
        "vip", "low", "lq", "hq", "backup", "bk", "bu", "s1", "s2", "s3", "multi", "audio",
    )

    // Multi-word regional markers checked before single-word markers.
    private val MULTI_WORD_REGIONS = listOf(
        "northern ireland" to "ni",
        "north west" to "north_west",
        "north east" to "north_east",
        "south west" to "south_west",
        "south east" to "south_east",
        "west midlands" to "west_midlands",
        "east midlands" to "east_midlands",
        "tyne tees" to "tyne_tees",
        "east yorkshire" to "yorkshire",
        "west country" to "west_country",
        "channel islands" to "channel_islands",
        "isle of man" to "isle_of_man",
        "east anglia" to "anglia",
    )

    private val MULTI_WORD_REGION_PATTERNS = MULTI_WORD_REGIONS.map { (phrase, canonical) ->
        Regex("\\b" + Regex.escape(phrase) + "\\b") to canonical
    }
    private val ANY_MULTI_WORD_REGION_RX = Regex(
        "\\b(?:" + MULTI_WORD_REGIONS.joinToString("|") { Regex.escape(it.first) } + ")\\b",
    )

    private val SINGLE_WORD_REGIONS = mapOf(
        "scotland" to "scotland",
        "scottish" to "scotland",
        "stv" to "stv",
        "alba" to "alba",
        "wales" to "wales",
        "welsh" to "wales",
        "cymru" to "wales",
        "ni" to "ni",
        "ulster" to "ni",
        "utv" to "utv",
        "ireland" to "ireland",
        "irish" to "ireland",
        "eire" to "ireland",
        "roi" to "ireland",
        "london" to "london",
        "granada" to "granada",
        "yorkshire" to "yorkshire",
        "meridian" to "meridian",
        "anglia" to "anglia",
        "central" to "central",
        "border" to "border",
        "midlands" to "midlands",
        "oxford" to "oxford",
        "cambridge" to "cambridge",
        "wessex" to "wessex",
        "west" to "west",
        "east" to "east",
        "north" to "north",
        "south" to "south",
        "pacific" to "pacific",
        "mountain" to "mountain",
        "atlantic" to "atlantic",
    )

    // Channels whose canonical brand name legitimately contains a directional word (not a regional feed).
    private val BRAND_DIRECTION_WHITELIST = setOf(
        "sky atlantic",
        "comedy central",
        "central news",
    )

    private val WORD_NUMBER_MAP = mapOf(
        "one" to "1",
        "two" to "2",
        "three" to "3",
        "four" to "4",
        "five" to "5",
    )

    /**
     * Curated UK channel alias dictionary strictly for internal catch-up source matching.
     * Applied after leading Sky channel number / quality / region / timeshift normalisation
     * and BEFORE extracting numerical channel identities so equivalent names share one canonical
     * identity without introducing unrestricted fuzzy matching.
     */
    private val UK_CHANNEL_ALIASES = mapOf(
        "channel 5" to "channel 5",
        "five" to "channel 5",
        "channel 4" to "channel 4",
        "bbc 1" to "bbc 1",
        "bbc1" to "bbc 1",
        "bbc 2" to "bbc 2",
        "bbc2" to "bbc 2",
        "bbc 3" to "bbc 3",
        "bbc3" to "bbc 3",
        "bbc 4" to "bbc 4",
        "bbc4" to "bbc 4",
        "itv" to "itv 1",
        "itv1" to "itv 1",
        "itv 1" to "itv 1",
        "itv2" to "itv 2",
        "itv 2" to "itv 2",
        "itv3" to "itv 3",
        "itv 3" to "itv 3",
        "itv4" to "itv 4",
        "itv 4" to "itv 4",
        "5star" to "5star",
        "5 star" to "5star",
        "five star" to "5star",
        "5usa" to "5usa",
        "5 usa" to "5usa",
        "five usa" to "5usa",
        "4seven" to "4seven",
        "4 seven" to "4seven",
        "four seven" to "4seven",
        "sky sports main event" to "sky sports main event",
        "sky sports me" to "sky sports main event",
        "sky sports premier league" to "sky sports premier league",
        "sky sports pl" to "sky sports premier league",
        "sky sports football" to "sky sports football",
        "sky sports fb" to "sky sports football",
        "sky sports f1" to "sky sports f1",
        "sky sports formula 1" to "sky sports f1",
    )

    /**
     * Standalone numeric UK aliases (e.g. `"105 5 HD"` -> `"5"` -> `"channel 5"`, `"104 4 HD"` -> `"4"` -> `"channel 4"`).
     * Strictly restricted to verified UK category/country context and validated against supporting metadata.
     */
    private val UK_AMBIGUOUS_NUMERIC_ALIASES = mapOf(
        "4" to "channel 4",
        "5" to "channel 5",
    )

    private val NUMBER_TOKEN_RX = Regex("""\b(\d{1,3})\b""")
    private val NON_ALNUM_RX = Regex("""[^a-z0-9+]+""")
    private val NON_ALNUM_UPPER_RX = Regex("""[^A-Z0-9]+""")
    private val UK_WORD_RX = Regex("""\b(UK|GB|UNITED KINGDOM)\b""")
    private val SKY_TV_WORD_RX = Regex("""\bSKY\s+TV\b""")
    private val SKY_UK_WORD_RX = Regex("""\bSKY\s+UK\b""")
    private val SKY_SPECIALTY_RX = Regex("""\b(SPORTS?|CINEMA|MOVIES?|BOX\s+OFFICE|PPV|KIDS|NEWS|MUSIC|DOCS?|DOCUMENTAR\w*)\b""")
    private val QUALITY_4K_RX = Regex("""(?i)\b(4k|uhd|2160p|3840p|4320p)\b""")
    private val QUALITY_FHD_RX = Regex("""(?i)\b(fhd|1080p|1080i)\b""")
    private val QUALITY_HD_RX = Regex("""(?i)\b(hd|720p)\b""")
    private val QUALITY_SD_RX = Regex("""(?i)\b(sd|480p)\b""")

    /**
     * Lightweight channel identity summary for non-catch-up matching (such as onboarding popular
     * channel selection). Reuses [CatchUpMatcher]'s Sky/EPG number stripping, UK alias dictionary,
     * and explicit UK Sky TV regional exceptions without depending on catch-up settings or archives.
     */
    internal data class PopularChannelIdentity(
        val compactKey: String?,
        val quality: String?,
        val hasTimeshift: Boolean,
        val isUkSkyTvCategory: Boolean,
    )

    private fun normaliseCountry(code: String?): String? = when (code?.trim()?.uppercase(Locale.ROOT)) {
        "UK", "GB", "ENG", "GBR" -> "UK"
        "US", "USA" -> "US"
        "IE", "IRE", "ROI", "IRL" -> "IE"
        "CA", "CAN" -> "CA"
        "AU", "AUS" -> "AU"
        null, "" -> null
        else -> code.trim().uppercase(Locale.ROOT)
    }

    private fun normaliseId(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.length >= 3 && it != "none" && it != "n/a" && it != "null" }

    /**
     * Identifies main UK Sky TV category variations (`UK | SKY TV`, `UK | SKY UK`, `UK - Sky TV`, etc.)
     * while excluding specialty Sky categories (`UK | SKY SPORTS`, `UK | SKY CINEMA`, `UK | SKY MOVIES`, etc.).
     */
    internal fun isUkSkyTvCategory(categoryName: String?): Boolean {
        val norm = categoryName?.trim()?.uppercase(Locale.ROOT)
            ?.let { NON_ALNUM_UPPER_RX.replace(it, " ").trim() }
            ?: return false
        if (norm.isEmpty()) return false
        if (SKY_SPECIALTY_RX.containsMatchIn(norm)) return false
        val hasUk = UK_WORD_RX.containsMatchIn(norm)
        val hasSkyTv = SKY_TV_WORD_RX.containsMatchIn(norm)
        val hasSkyUk = SKY_UK_WORD_RX.containsMatchIn(norm)
        val isExactUkSky = norm == "UK SKY" || norm == "GB SKY"
        return (hasUk && hasSkyTv) || hasSkyUk || isExactUkSky
    }

    /** Returns true when [categoryName] explicitly identifies a UK/GB category (e.g. `UK | SKY TV`, `UK Entertainment`). */
    internal fun isUkCategory(categoryName: String?): Boolean {
        val norm = categoryName?.trim()?.uppercase(Locale.ROOT)
            ?.let { NON_ALNUM_UPPER_RX.replace(it, " ").trim() }
            ?: return false
        if (norm.isEmpty()) return false
        return UK_WORD_RX.containsMatchIn(norm) || SKY_UK_WORD_RX.containsMatchIn(norm)
    }

    /**
     * Conservatively strips a genuine leading EPG / Sky channel number prefix (e.g. `101 BBC One FHD`,
     * `105 5 HD`, `401 Sky Sports Main Event HD`, `203 ITV1 +1 HD`, `101: BBC One HD`, `[104] Channel 4 HD`)
     * for matching identity ONLY. Never alters numerical parts of channel names such as `4Music`,
     * `5Star`, `5USA`, `4Seven`, `24/7`, `24 7`, years (`1900..2099`), or `Channel 4` / `BBC One`.
     */
    internal fun stripLeadingChannelNumberPrefix(
        input: String,
        channelNumber: Int? = null,
        allowUkNumericAlias: Boolean = false,
    ): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return trimmed

        // Never strip 24/7 or percentage-based channel names (e.g. "24/7 Comedy", "100% Hits").
        if (trimmed.startsWith("24/7", ignoreCase = true) || trimmed.startsWith("24 7 ")) return trimmed

        fun hasSubstantiveRemainder(rem: String): Boolean {
            val withoutTs = TIMESHIFT_RX.replace(rem, " ").trim()
            val cleaned = NON_ALNUM_RX.replace(withoutTs.lowercase(Locale.ROOT), " ").trim()
            val nonQuality = cleaned.split(' ').filter { tok ->
                tok.isNotEmpty() &&
                    tok !in QUALITY_TOKENS &&
                    tok != "uk" &&
                    tok != "gb"
            }
            if (nonQuality.isEmpty()) return false
            // In UK context, allow standalone "4" or "5" remainders (e.g. "105 5 HD", "104 4 +1 HD").
            if (allowUkNumericAlias && nonQuality.size == 1 && nonQuality[0] in UK_AMBIGUOUS_NUMERIC_ALIASES) {
                return true
            }
            val letterTokens = nonQuality.filter { tok -> tok.any { it in 'a'..'z' } }
            return letterTokens.isNotEmpty() && letterTokens.sumOf { it.count { ch -> ch in 'a'..'z' } } >= 2
        }

        // Case 1: Explicit bracketed or punctuated channel number prefix ("101: BBC One", "101 - BBC One", "[101] BBC One").
        val explicitMatch = EXPLICIT_LEADING_NUM_RX.matchEntire(trimmed)
        if (explicitMatch != null) {
            val numStr = explicitMatch.groupValues[1]
                .ifEmpty { explicitMatch.groupValues[2] }
                .ifEmpty { explicitMatch.groupValues[3] }
            val num = numStr.toIntOrNull()
            val remainder = explicitMatch.groupValues[4].trim()
            if (num != null && num !in 1900..2099 && !remainder.startsWith("/") && !remainder.startsWith("%")) {
                if (hasSubstantiveRemainder(remainder)) return remainder
            }
        }

        // Case 2: Bare whitespace-separated leading EPG number prefix ("101 BBC One FHD", "105 5 HD", "401 Sky Sports Main Event HD").
        val bareMatch = BARE_LEADING_NUM_RX.matchEntire(trimmed)
        if (bareMatch != null) {
            val numStr = bareMatch.groupValues[1]
            val num = numStr.toIntOrNull()
            val remainder = bareMatch.groupValues[2].trim()
            if (num != null && num !in 1900..2099 && !remainder.startsWith("/") && !remainder.startsWith("%")) {
                // Standard Sky/EPG 3-digit (100..999) or 4-digit non-year (1000..1899) prefixes,
                // or a 2-digit prefix only when it explicitly matches the channel's assigned number.
                val looksLikeEpgPrefix = when {
                    numStr.length == 3 && num in 100..999 -> true
                    numStr.length == 4 && num in 1000..1899 -> true
                    numStr.length == 2 && channelNumber != null && channelNumber == num && num != 24 -> true
                    else -> false
                }
                if (looksLikeEpgPrefix && hasSubstantiveRemainder(remainder)) {
                    return remainder
                }
            }
        }

        return trimmed
    }

    private fun qualityScore(name: String): Int = when {
        QUALITY_FHD_RX.containsMatchIn(name) -> 40
        QUALITY_HD_RX.containsMatchIn(name) -> 30
        QUALITY_4K_RX.containsMatchIn(name) -> 25 // Catch-up donors are typically HD/FHD; avoid preferring fragile 4K streams
        QUALITY_SD_RX.containsMatchIn(name) -> 10
        else -> 20
    }

    internal fun profileOf(c: Candidate): ChannelProfile {
        var working = c.name.trim()
        var prefixCountry: String? = null
        val catCountry = normaliseCountry(c.categoryCountry)
        val ukCat = isUkCategory(c.categoryName)
        val tvgKey = normaliseId(c.tvgId)
        val epgKey = normaliseId(c.epgXmltvId)
        val ukIdHint = tvgKey?.endsWith(".uk") == true || epgKey?.endsWith(".uk") == true

        // Handle both "UK: 101 BBC One FHD" and "101 UK: BBC One FHD" / "101 BBC One FHD" / "105 5 HD".
        val prefixBefore = PREFIX_COUNTRY_RX.find(working)
        if (prefixBefore != null) {
            prefixCountry = normaliseCountry(prefixBefore.groupValues[1])
            working = working.substring(prefixBefore.range.last + 1).trim()
        }

        val preliminaryUkContext = (prefixCountry ?: catCountry) == "UK" ||
            ((prefixCountry ?: catCountry) == null && (ukCat || ukIdHint))
        working = stripLeadingChannelNumberPrefix(working, c.channelNumber, allowUkNumericAlias = preliminaryUkContext)

        if (prefixCountry == null) {
            val prefixAfter = PREFIX_COUNTRY_RX.find(working)
            if (prefixAfter != null) {
                prefixCountry = normaliseCountry(prefixAfter.groupValues[1])
                working = working.substring(prefixAfter.range.last + 1).trim()
            }
        }

        val country = prefixCountry ?: catCountry ?: if (ukCat) "UK" else null
        val isUkContext = country == "UK" || (country == null && (ukCat || ukIdHint))

        // Extract explicit time-shift suffix (+1, +2, +24) before cleaning.
        val tsMatch = TIMESHIFT_RX.find(working)
        val timeshift = tsMatch?.let { m ->
            val digits = m.groupValues[1].ifEmpty { m.groupValues[2] }
            "+$digits"
        }
        if (tsMatch != null) {
            working = working.removeRange(tsMatch.range).trim()
        }

        // Fold punctuation while preserving numbers and regional identifiers.
        val lowered = working.lowercase(Locale.ROOT)
            .replace('&', ' ')
            .replace('\'', ' ')
            .replace('.', ' ')
        val cleaned = NON_ALNUM_RX.replace(lowered, " ").trim()

        // Strip trailing/inline technical quality tags only (never strip channel numbers or regions).
        val tokens = cleaned.split(' ').filter { it.isNotEmpty() }.mapNotNull { tok ->
            when {
                tok in QUALITY_TOKENS -> null
                tok == "uk" || tok == "gb" -> null
                else -> tok
            }
        }
        val rejoined = tokens.joinToString(" ")

        // Detect regional variant (skipping brand-name directional words like "Sky Atlantic", "Comedy Central").
        var region: String? = null
        val isWhitelistedBrand = BRAND_DIRECTION_WHITELIST.any { rejoined.contains(it) }
        var withoutRegion = rejoined
        if (!isWhitelistedBrand) {
            if (' ' in withoutRegion && ANY_MULTI_WORD_REGION_RX.containsMatchIn(withoutRegion)) {
                for ((rx, canonical) in MULTI_WORD_REGION_PATTERNS) {
                    if (rx.containsMatchIn(withoutRegion)) {
                        region = canonical
                        withoutRegion = rx.replace(withoutRegion, " ").trim()
                        break
                    }
                }
            }
            if (region == null) {
                val remTokens = tokens
                // Only treat a single-word region as a regional tag if there is a base channel name alongside it.
                if (remTokens.size >= 2) {
                    val foundIdx = remTokens.indexOfLast { it in SINGLE_WORD_REGIONS }
                    if (foundIdx > 0) {
                        region = SINGLE_WORD_REGIONS[remTokens[foundIdx]]
                        withoutRegion = remTokens.filterIndexed { idx, _ -> idx != foundIdx }.joinToString(" ")
                    }
                }
            }
        }

        val finalTokens = if (withoutRegion === rejoined) tokens else withoutRegion.split(' ').filter { it.isNotEmpty() }
        val rawBeforeWordFold = finalTokens.joinToString(" ").trim()

        // Canonicalise spoken small numbers (BBC One -> bbc 1, ITV Two -> itv 2) while keeping digits distinct.
        val preAliasKey = finalTokens.joinToString(" ") { tok -> WORD_NUMBER_MAP[tok] ?: tok }.trim()

        // Apply curated UK channel aliases BEFORE extracting numerical identities.
        var usedAmbiguousAlias = false
        val aliasedKey = when {
            // Non-ambiguous UK broadcaster aliases (never applied to explicitly non-UK countries such as US/DE/FR).
            (country == null || country == "UK") && rawBeforeWordFold in UK_CHANNEL_ALIASES ->
                UK_CHANNEL_ALIASES.getValue(rawBeforeWordFold)
            (country == null || country == "UK") && preAliasKey in UK_CHANNEL_ALIASES ->
                UK_CHANNEL_ALIASES.getValue(preAliasKey)
            // Ambiguous standalone numbers ("4", "5") strictly restricted to verified UK category/country context.
            isUkContext && preAliasKey in UK_AMBIGUOUS_NUMERIC_ALIASES -> {
                usedAmbiguousAlias = true
                UK_AMBIGUOUS_NUMERIC_ALIASES.getValue(preAliasKey)
            }
            else -> preAliasKey
        }

        val baseKey = aliasedKey.ifEmpty { fallbackBaseKey(c.name) }
        val numbers = if (baseKey.any(Char::isDigit)) {
            NUMBER_TOKEN_RX.findAll(baseKey).map { it.groupValues[1] }.toList()
        } else {
            emptyList()
        }
        val isUkSkyTv = isUkSkyTvCategory(c.categoryName)
        val explicitException = detectExplicitUkSkyException(
            isUkSkyTv = isUkSkyTv,
            timeshift = timeshift,
            rejoined = rejoined,
            baseKey = baseKey,
            region = region,
        )

        return ChannelProfile(
            candidate = c,
            baseKey = baseKey,
            country = country,
            region = region,
            timeshift = timeshift,
            numbers = numbers,
            tvgKey = tvgKey,
            epgKey = epgKey,
            isUkSkyTvCategory = isUkSkyTv,
            isUkContext = isUkContext,
            usedAmbiguousAlias = usedAmbiguousAlias,
            explicitUkSkyException = explicitException,
            qualityScore = qualityScore(c.name),
        )
    }

    private fun detectExplicitUkSkyException(
        isUkSkyTv: Boolean,
        timeshift: String?,
        rejoined: String,
        baseKey: String,
        region: String?,
    ): ExplicitUkSkyCatchUpException? {
        if (!isUkSkyTv || timeshift != null) return null
        if (baseKey == "bbc 1" && region == "london") {
            return ExplicitUkSkyCatchUpException.BBC_ONE_LONDON
        }
        if (baseKey == "itv 1" && region == "london") {
            return ExplicitUkSkyCatchUpException.ITV1_LONDON
        }
        val foldedFull = rejoined.split(' ')
            .filter { it.isNotEmpty() && it != "and" }
            .map { tok ->
                when (tok) {
                    "bbc2" -> "bbc 2"
                    else -> WORD_NUMBER_MAP[tok] ?: tok
                }
            }
            .joinToString(" ")
        if (foldedFull == "bbc 2 network england scotland" || foldedFull == "bbc 2 network scotland england") {
            return ExplicitUkSkyCatchUpException.BBC_TWO_NETWORK_ENGLAND_SCOTLAND
        }
        return null
    }

    /** Conservative local fallback when stripping quality/country tokens leaves no base name. */
    private fun fallbackBaseKey(name: String): String =
        NON_ALNUM_RX.replace(name.trim().lowercase(Locale.ROOT), " ").trim()

    /**
     * Strips a genuine leading Sky/EPG channel number prefix (whether before or after a country prefix
     * such as `"101 U&Dave HD"` or `"UK: 101 U&Dave HD"`) while leaving the rest of the name intact for
     * standard logo-key normalisation (`&` -> `and`, accents, brackets).
     */
    internal fun stripLeadingChannelNumberPreservingCountry(
        name: String,
        allowUkNumericAlias: Boolean = false,
    ): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return trimmed
        val prefix = PREFIX_COUNTRY_RX.find(trimmed)
        if (prefix != null) {
            val head = trimmed.substring(0, prefix.range.last + 1)
            val tail = trimmed.substring(prefix.range.last + 1).trim()
            val strippedTail = stripLeadingChannelNumberPrefix(tail, allowUkNumericAlias = allowUkNumericAlias)
            return "$head$strippedTail"
        }
        return stripLeadingChannelNumberPrefix(trimmed, allowUkNumericAlias = allowUkNumericAlias)
    }

    /**
     * Computes a canonical popular-channel matching identity using [CatchUpMatcher]'s Sky/EPG number
     * stripping, UK channel alias table, and explicit UK Sky TV regional exceptions without depending
     * on catch-up settings or archive availability.
     *
     * Safety invariants:
     * - Timeshift variants (`+1`, `+2`, `+24`) always report [PopularChannelIdentity.hasTimeshift] = true
     *   and return a null [PopularChannelIdentity.compactKey].
     * - Unrelated regional channels (e.g. `BBC One Scotland`, `ITV 1 Granada`) preserve their regional
     *   token in [PopularChannelIdentity.compactKey] so they never collapse into a national channel.
     * - Only the three recognised UK Sky TV regional exceptions (`BBC One London`, `BBC Two Network
     *   (England & Scotland)`, `ITV 1 London`) resolve to their canonical national identity.
     */
    internal fun popularChannelIdentity(
        name: String,
        categoryName: String?,
        categoryCountry: String?,
    ): PopularChannelIdentity {
        val isAscii = name.all { it.code < 128 }
        val normalized = if (isAscii) name else java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC)
        val quality = when {
            QUALITY_4K_RX.containsMatchIn(normalized) -> "uhd"
            QUALITY_FHD_RX.containsMatchIn(normalized) || QUALITY_HD_RX.containsMatchIn(normalized) -> "hd"
            else -> null
        }
        val profile = profileOf(
            Candidate(
                id = 0L,
                providerId = 0L,
                name = normalized,
                tvgId = null,
                categoryName = categoryName,
                categoryCountry = categoryCountry,
                archiveDays = null,
                streamUrl = "",
            ),
        )
        if (profile.timeshift != null) {
            return PopularChannelIdentity(
                compactKey = null,
                quality = quality,
                hasTimeshift = true,
                isUkSkyTvCategory = profile.isUkSkyTvCategory,
            )
        }
        val compactKey = when {
            profile.explicitUkSkyException != null ->
                profile.explicitUkSkyException.donorBaseKey.replace(" ", "")
            profile.region != null ->
                (profile.baseKey + " " + profile.region).replace(" ", "").replace("_", "")
            else ->
                profile.baseKey.replace(" ", "")
        }.takeIf { it.isNotEmpty() }
        return PopularChannelIdentity(
            compactKey = compactKey,
            quality = quality,
            hasTimeshift = false,
            isUkSkyTvCategory = profile.isUkSkyTvCategory,
        )
    }

    /**
     * Evaluates whether [donor] is a high-confidence catch-up source for [target].
     * Returns confidence score (`82..100` for normal exact matches, `75` for the three explicit
     * UK Sky TV regional exceptions) or `null` if rejected.
     */
    internal fun matchConfidence(target: ChannelProfile, donor: ChannelProfile): Int? {
        if (target.candidate.id == donor.candidate.id) return null
        if (target.candidate.providerId != donor.candidate.providerId) return null
        if (target.candidate.archiveDays != null && target.candidate.archiveDays > 0) return null
        if (donor.candidate.archiveDays == null || donor.candidate.archiveDays <= 0) return null
        if (donor.candidate.hidden || donor.candidate.streamUrl.isBlank()) return null
        // Never bypass parental controls by linking a locked donor into an unlocked recipient.
        if (donor.candidate.parentalLocked && !target.candidate.parentalLocked) return null

        // 1. Evaluate strict exact/regional match first so exact regional donors always take priority.
        val exactConfidence = matchExactConfidence(target, donor)
        if (exactConfidence != null) return exactConfidence

        // 2. Fallback strictly for the three explicit UK Sky TV regional exceptions to their
        //    national UK equivalent donor within the same playlist.
        val exception = target.explicitUkSkyException ?: return null
        if (isExplicitUkSkyExceptionDonor(exception, donor)) {
            return CONFIDENCE_EXPLICIT_UK_SKY_EXCEPTION
        }
        return null
    }

    private fun matchExactConfidence(target: ChannelProfile, donor: ChannelProfile): Int? {
        // Hard structural guards — never mismatch time-shift, region, country, or channel numbers.
        if (target.timeshift != donor.timeshift) return null
        if (target.region != donor.region) return null
        if (target.numbers != donor.numbers) return null
        if (target.country != null && donor.country != null && target.country != donor.country) return null

        // Ambiguous standalone numeric aliases (e.g. "4" -> Channel 4, "5" -> Channel 5) require verified
        // UK category/country context on both sides and compatible supporting metadata.
        if ((target.usedAmbiguousAlias || donor.usedAmbiguousAlias) && (!target.isUkContext || !donor.isUkContext)) {
            return null
        }

        // EPG identity conflict check: if both have explicit resolved EPG IDs and they differ, reject.
        val epgExact = target.epgKey != null && donor.epgKey != null && target.epgKey == donor.epgKey
        if (target.epgKey != null && donor.epgKey != null && !epgExact) return null

        val tvgExact = target.tvgKey != null && donor.tvgKey != null && target.tvgKey == donor.tvgKey
        val nameExact = target.baseKey.length >= 2 && target.baseKey == donor.baseKey

        // Require at least nameExact OR an explicit ID match whose base names are not contradictory.
        if (!nameExact && !epgExact && !tvgExact) return null
        if (!nameExact) {
            // Even when tvg/epg IDs match, verify names share significant overlap so misassigned EPG IDs never cross-link unrelated channels.
            val tWords = target.baseKey.split(' ').filter { it.length >= 2 }.toSet()
            val dWords = donor.baseKey.split(' ').filter { it.length >= 2 }.toSet()
            if (tWords.isEmpty() || dWords.isEmpty() || tWords.intersect(dWords).isEmpty()) return null
        }

        // Schedule compatibility check when both channels have programme titles in the same window.
        val tProgs = target.candidate.recentProgrammeTitles
        val dProgs = donor.candidate.recentProgrammeTitles
        if (tProgs.size >= 2 && dProgs.size >= 2 && tProgs.intersect(dProgs).isEmpty()) {
            return null
        }

        return when {
            nameExact && (epgExact || tvgExact) -> 100
            nameExact && target.country != null && target.country == donor.country -> 92
            nameExact -> 86
            epgExact || tvgExact -> 82
            else -> null
        }
    }

    private fun isExplicitUkSkyExceptionDonor(
        exception: ExplicitUkSkyCatchUpException,
        donor: ChannelProfile,
    ): Boolean {
        if (!donor.isUkContext) return false
        if (donor.timeshift != null) return false
        if (donor.region != null) return false
        return donor.baseKey == exception.donorBaseKey
    }

    /**
     * Computes high-confidence catch-up links for all non-catch-up channels of a single provider using
     * O(1)-amortised hash indices by normalised base name, TVG ID, and EPG ID.
     */
    fun computeLinks(candidates: List<Candidate>): List<MatchDecision> {
        if (candidates.isEmpty()) return emptyList()
        val profiles = candidates.map(::profileOf)
        val donors = profiles.filter {
            !it.candidate.hidden &&
                it.candidate.streamUrl.isNotBlank() &&
                (it.candidate.archiveDays ?: 0) > 0
        }
        if (donors.isEmpty()) return emptyList()

        val byBaseKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byTvgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byEpgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)

        for (d in donors) {
            if (d.baseKey.length >= 2) {
                byBaseKey.getOrPut(d.baseKey) { ArrayList(2) }.add(d)
            }
            d.tvgKey?.let { byTvgKey.getOrPut(it) { ArrayList(2) }.add(d) }
            d.epgKey?.let { byEpgKey.getOrPut(it) { ArrayList(2) }.add(d) }
        }

        val results = ArrayList<MatchDecision>()
        for (target in profiles) {
            if (target.candidate.hidden) continue
            if ((target.candidate.archiveDays ?: 0) > 0) continue

            val pool = LinkedHashSet<ChannelProfile>(4)
            if (target.baseKey.length >= 2) byBaseKey[target.baseKey]?.let(pool::addAll)
            target.explicitUkSkyException?.let { ex -> byBaseKey[ex.donorBaseKey]?.let(pool::addAll) }
            target.tvgKey?.let { byTvgKey[it]?.let(pool::addAll) }
            target.epgKey?.let { byEpgKey[it]?.let(pool::addAll) }
            if (pool.isEmpty()) continue

            var bestDonor: ChannelProfile? = null
            var bestConfidence = -1
            for (donor in pool) {
                val conf = matchConfidence(target, donor) ?: continue
                if (bestDonor == null || isBetterDonor(donor, conf, bestDonor, bestConfidence)) {
                    bestDonor = donor
                    bestConfidence = conf
                }
            }
            if (bestDonor != null) {
                results += MatchDecision(
                    channelId = target.candidate.id,
                    donorChannelId = bestDonor.candidate.id,
                    donorArchiveDays = bestDonor.candidate.archiveDays!!,
                    confidence = bestConfidence,
                )
            }
        }
        return results
    }

    /**
     * Returns the subset of channel IDs that participate in at least one structurally compatible
     * exact `(target, donor)` candidate pair, so SQLite programme-window queries only inspect channels
     * that actually need schedule-conflict verification.
     */
    internal fun candidateChannelIdsForScheduleCheck(candidates: List<Candidate>): Set<Long> {
        if (candidates.isEmpty()) return emptySet()
        val profiles = candidates.map(::profileOf)
        val donors = profiles.filter {
            !it.candidate.hidden &&
                it.candidate.streamUrl.isNotBlank() &&
                (it.candidate.archiveDays ?: 0) > 0
        }
        if (donors.isEmpty()) return emptySet()

        val byBaseKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byTvgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byEpgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        for (d in donors) {
            if (d.baseKey.length >= 2) byBaseKey.getOrPut(d.baseKey) { ArrayList(2) }.add(d)
            d.tvgKey?.let { byTvgKey.getOrPut(it) { ArrayList(2) }.add(d) }
            d.epgKey?.let { byEpgKey.getOrPut(it) { ArrayList(2) }.add(d) }
        }

        val needed = HashSet<Long>()
        for (target in profiles) {
            if (target.candidate.hidden || (target.candidate.archiveDays ?: 0) > 0) continue
            val pool = LinkedHashSet<ChannelProfile>(4)
            if (target.baseKey.length >= 2) byBaseKey[target.baseKey]?.let(pool::addAll)
            target.tvgKey?.let { byTvgKey[it]?.let(pool::addAll) }
            target.epgKey?.let { byEpgKey[it]?.let(pool::addAll) }
            for (donor in pool) {
                val conf = matchConfidence(target, donor) ?: continue
                if (conf >= MIN_EXACT_MATCH_CONFIDENCE) {
                    needed.add(target.candidate.id)
                    needed.add(donor.candidate.id)
                }
            }
        }
        return needed
    }

    private fun isBetterDonor(
        candidate: ChannelProfile,
        candidateConfidence: Int,
        currentBest: ChannelProfile,
        currentBestConfidence: Int,
    ): Boolean {
        // 0. Always prioritise exact / exact-regional matches over explicit regional fallback exceptions.
        val candidateIsExact = candidateConfidence >= MIN_EXACT_MATCH_CONFIDENCE
        val currentIsExact = currentBestConfidence >= MIN_EXACT_MATCH_CONFIDENCE
        if (candidateIsExact != currentIsExact) {
            return candidateIsExact
        }
        // 1. Strongly prioritise main UK Sky TV donors whenever both are in the same match tier.
        if (candidate.isUkSkyTvCategory != currentBest.isUkSkyTvCategory) {
            return candidate.isUkSkyTvCategory
        }
        // 2. Higher matching confidence.
        if (candidateConfidence != currentBestConfidence) {
            return candidateConfidence > currentBestConfidence
        }
        // 3. Longer catch-up archive window.
        val cDays = candidate.candidate.archiveDays ?: 0
        val bDays = currentBest.candidate.archiveDays ?: 0
        if (cDays != bDays) return cDays > bDays
        // 4. Higher stream quality score (FHD > HD > SD).
        if (candidate.qualityScore != currentBest.qualityScore) {
            return candidate.qualityScore > currentBest.qualityScore
        }
        // 5. Deterministic tie-break by lowest channel id.
        return candidate.candidate.id < currentBest.candidate.id
    }
}

/**
 * Coordinates computing, caching, and invalidating automatic catch-up donor links per playlist.
 *
 * Workload safeguards for low-powered Fire TV devices:
 * - Runs off the main thread and serialises heavy linking across providers via [workMutex] so
 *   playlist sync, EPG refresh, and manual toggles never pile up concurrently.
 * - Bails out immediately (zero EPG/programme queries) when a playlist has no eligible catch-up
 *   donors or no non-catch-up targets.
 * - Tracks [MATCHER_VERSION] per provider in DataStore so matching upgrades automatically invalidate
 *   and recalculate stale cached links on upgrade without requiring manual user action or DB migrations.
 * - Skips redundant recomputation when the structural channel + EPG-link fingerprint is unchanged.
 * - Queries `programmeDao().window(...)` ONLY for channels that actually participate in a
 *   candidate `(target, donor)` match rather than scanning the entire playlist's EPG history.
 */
class CatchUpLinker(
    private val db: AppDatabase,
    private val prefs: DataStore<Preferences>? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val workMutex = Mutex()
    private val checkedProviders = ConcurrentHashMap.newKeySet<Long>()
    private val lastFingerprints = ConcurrentHashMap<Long, Long>()

    private fun versionKey(providerId: Long) = intPreferencesKey("catchup_linker_v_$providerId")

    private suspend fun recordMatcherVersion(providerId: Long) {
        val store = prefs ?: return
        runCatching { store.edit { it[versionKey(providerId)] = MATCHER_VERSION } }
    }

    /** Recomputes and caches catch-up donor links for [providerId]. */
    suspend fun relink(providerId: Long, force: Boolean = false): Int = withContext(Dispatchers.Default) {
        workMutex.withLock {
            val channels = db.channelDao().byProvider(providerId)
            val hasEligibleDonor = channels.any { !it.hidden && (it.archiveDays ?: 0) > 0 && it.streamUrl.isNotBlank() }
            val hasEligibleTarget = channels.any { !it.hidden && (it.archiveDays ?: 0) <= 0 }
            if (!hasEligibleDonor || !hasEligibleTarget) {
                if (db.catchUpLinkDao().countForProvider(providerId) > 0) {
                    db.catchUpLinkDao().replaceForProvider(providerId, emptyList())
                }
                lastFingerprints[providerId] = 0L
                recordMatcherVersion(providerId)
                checkedProviders.add(providerId)
                return@withLock 0
            }

            // Includes ALL categories in the same playlist (including hidden categories) so cross-category
            // catch-up donors work seamlessly while parental lock flags remain enforced.
            val categoriesById = db.categoryDao().all(providerId, Kind.LIVE).associateBy { it.id }
            val linksByChannel = channels.map { it.id }.chunked(SQL_CHUNK)
                .flatMap { db.epgDao().linksFor(it) }
                .filter { !it.isNoGuide }
                .associateBy { it.channelId }

            val fingerprint = computeInputFingerprint(channels, categoriesById, linksByChannel)
            if (!force && lastFingerprints[providerId] == fingerprint) {
                recordMatcherVersion(providerId)
                checkedProviders.add(providerId)
                return@withLock db.catchUpLinkDao().countForProvider(providerId)
            }

            // Pass 1: build structural candidates without programme titles and identify only the channels
            // that actually have a structurally compatible donor/target match.
            val baseCandidates = channels.map { ch ->
                val cat = ch.categoryId?.let(categoriesById::get)
                val epgLink = linksByChannel[ch.id]
                CatchUpMatcher.Candidate(
                    id = ch.id,
                    providerId = ch.providerId,
                    name = ch.name,
                    tvgId = ch.tvgId,
                    categoryName = cat?.name,
                    categoryCountry = cat?.country,
                    archiveDays = ch.archiveDays,
                    streamUrl = ch.streamUrl,
                    hidden = ch.hidden,
                    epgXmltvId = epgLink?.xmltvId,
                    channelNumber = ch.number,
                    categoryId = ch.categoryId,
                    parentalLocked = ch.parentalLock || (cat?.parentalLock == true),
                )
            }

            val scheduleCheckIds = CatchUpMatcher.candidateChannelIdsForScheduleCheck(baseCandidates)

            // Pass 2: fetch a compact current/recent programme sample (last 6h to +2h) ONLY for candidate-matched channels.
            val titlesByEpgKey = HashMap<String, MutableSet<String>>()
            if (scheduleCheckIds.isNotEmpty()) {
                val epgKeys = scheduleCheckIds.mapNotNull { chId ->
                    linksByChannel[chId]?.let { ProgrammeEntity.key(it.sourceId, it.xmltvId) }
                }.distinct()
                if (epgKeys.isNotEmpty()) {
                    val currentMs = now()
                    val sampleStart = currentMs - 6 * 3_600_000L
                    val sampleEnd = currentMs + 2 * 3_600_000L
                    for (chunk in epgKeys.chunked(SQL_CHUNK)) {
                        for (p in db.programmeDao().window(chunk, sampleStart, sampleEnd)) {
                            val normTitle = p.title.trim().lowercase(Locale.ROOT)
                            if (normTitle.length >= 3) {
                                titlesByEpgKey.getOrPut(p.epgChannelKey) { HashSet(4) }.add(normTitle)
                            }
                        }
                    }
                }
            }

            val candidates = if (titlesByEpgKey.isEmpty()) {
                baseCandidates
            } else {
                baseCandidates.map { cand ->
                    val epgLink = linksByChannel[cand.id]
                    val epgKey = epgLink?.let { ProgrammeEntity.key(it.sourceId, it.xmltvId) }
                    val titles = epgKey?.let(titlesByEpgKey::get)
                    if (titles.isNullOrEmpty()) cand else cand.copy(recentProgrammeTitles = titles)
                }
            }

            val decisions = CatchUpMatcher.computeLinks(candidates)
            val stamp = now()
            val entities = decisions.map {
                CatchUpLinkEntity(
                    channelId = it.channelId,
                    providerId = providerId,
                    donorChannelId = it.donorChannelId,
                    donorArchiveDays = it.donorArchiveDays,
                    confidence = it.confidence,
                    updatedAt = stamp,
                )
            }
            db.catchUpLinkDao().replaceForProvider(providerId, entities)
            lastFingerprints[providerId] = fingerprint
            recordMatcherVersion(providerId)
            checkedProviders.add(providerId)
            runCatching { Log.i("CatchUpLinker", "Linked ${entities.size} catch-up sources for provider=$providerId (v$MATCHER_VERSION)") }
            entities.size
        }
    }

    /**
     * Ensures an existing installation has computed catch-up links using the current [MATCHER_VERSION]
     * for [providerId] without repeating work on subsequent launches once up to date.
     */
    suspend fun ensureLinked(providerId: Long) {
        if (providerId in checkedProviders) return
        val storedVersion = prefs?.let { store ->
            runCatching { store.data.first()[versionKey(providerId)] ?: 0 }.getOrDefault(0)
        } ?: MATCHER_VERSION
        val versionCurrent = storedVersion >= MATCHER_VERSION
        val existingCount = withContext(Dispatchers.IO) { db.catchUpLinkDao().countForProvider(providerId) }
        if (existingCount > 0 && versionCurrent) {
            checkedProviders.add(providerId)
            return
        }
        relink(providerId, force = !versionCurrent)
    }

    /** Resolves a validated catch-up donor channel for [ch], prioritising native catch-up first. */
    suspend fun resolveDonor(ch: ChannelEntity, autoLinkEnabled: Boolean): ChannelEntity? {
        if ((ch.archiveDays ?: 0) > 0) return ch
        if (!autoLinkEnabled) return null
        val donorId = withContext(Dispatchers.IO) { db.catchUpLinkDao().donorIdFor(ch.id) } ?: return null
        val donor = withContext(Dispatchers.IO) { db.channelDao().get(donorId) }
        val donorLocked = donor != null && (
            donor.parentalLock ||
                (donor.categoryId != null && withContext(Dispatchers.IO) { db.categoryDao().get(donor.categoryId)?.parentalLock == true })
            )
        val recipientLocked = ch.parentalLock ||
            (ch.categoryId != null && withContext(Dispatchers.IO) { db.categoryDao().get(ch.categoryId)?.parentalLock == true })
        val valid = donor != null &&
            donor.providerId == ch.providerId &&
            !donor.hidden &&
            (donor.archiveDays ?: 0) > 0 &&
            donor.streamUrl.isNotBlank() &&
            (!donorLocked || recipientLocked)
        if (!valid) {
            // Donor disappeared, lost catch-up, or became parental-locked: invalidate stale link immediately.
            withContext(Dispatchers.IO) { db.catchUpLinkDao().deleteForChannel(ch.id) }
            lastFingerprints.remove(ch.providerId)
            return null
        }
        return donor
    }

    /** Lightweight redacted catch-up counts for Send Logs diagnostics (no channel names or URLs). */
    suspend fun diagnosticsSummary(providerId: Long? = null): CatchUpDiagnostics = withContext(Dispatchers.IO) {
        val providers = if (providerId != null) {
            listOf(providerId)
        } else {
            db.providerDao().all().filter { !it.type.mediaServer && it.enabled }.map { it.id }
        }
        if (providers.isEmpty()) return@withContext CatchUpDiagnostics(0, 0, 0, 0, 0)
        var native = 0
        var linked = 0
        var sameCat = 0
        var crossCat = 0
        var ukSkyTv = 0
        for (pid in providers) {
            val channels = db.channelDao().byProvider(pid)
            if (channels.isEmpty()) continue
            val byId = channels.associateBy { it.id }
            val catsById = db.categoryDao().all(pid, Kind.LIVE).associateBy { it.id }
            native += channels.count { !it.hidden && (it.archiveDays ?: 0) > 0 }
            val links = db.catchUpLinkDao().byProvider(pid)
            for (link in links) {
                val target = byId[link.channelId] ?: continue
                val donor = byId[link.donorChannelId] ?: continue
                linked++
                if (target.categoryId != null && target.categoryId == donor.categoryId) sameCat++ else crossCat++
                val targetCatName = target.categoryId?.let(catsById::get)?.name
                if (CatchUpMatcher.isUkSkyTvCategory(targetCatName)) ukSkyTv++
            }
        }
        CatchUpDiagnostics(
            nativeChannels = native,
            linkedChannels = linked,
            sameCategoryLinks = sameCat,
            crossCategoryLinks = crossCat,
            ukSkyTvLinkedChannels = ukSkyTv,
        )
    }

    private fun computeInputFingerprint(
        channels: List<ChannelEntity>,
        categoriesById: Map<Long, CategoryEntity>,
        linksByChannel: Map<Long, com.matflixtv.app.data.db.EpgLinkEntity>,
    ): Long {
        var h = 1125899906842597L
        h = h * 31L + MATCHER_VERSION
        for (ch in channels) {
            h = h * 31L + ch.id
            h = h * 31L + ch.name.hashCode()
            h = h * 31L + (ch.number ?: -1)
            h = h * 31L + (ch.archiveDays ?: -1)
            h = h * 31L + if (ch.hidden) 1 else 0
            h = h * 31L + if (ch.parentalLock) 1 else 0
            h = h * 31L + (ch.categoryId ?: -1L)
            val cat = ch.categoryId?.let(categoriesById::get)
            if (cat != null) {
                h = h * 31L + cat.name.hashCode()
                h = h * 31L + if (cat.parentalLock) 1 else 0
            }
            h = h * 31L + (ch.tvgId?.hashCode() ?: 0)
            val link = linksByChannel[ch.id]
            if (link != null) {
                h = h * 31L + link.sourceId
                h = h * 31L + link.xmltvId.hashCode()
            }
        }
        return h
    }

    companion object {
        /** Bump whenever catch-up matching rules change so upgraded installs refresh cached links automatically. */
        const val MATCHER_VERSION = 4
    }
}
