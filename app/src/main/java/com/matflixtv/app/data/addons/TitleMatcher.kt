package com.matflixtv.app.data.addons

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.matflixtv.app.data.model.Kind
import java.text.Normalizer
import kotlin.math.abs

/** Parsed metadata extracted strictly for external artwork matching; never used to alter displayed playlist titles. */
data class ParsedTitle(
    val cleanTitle: String,
    val normalizedTitle: String,
    val year: Int?,
    val directImdbId: String?,
)

/** Candidate metadata record returned by a search catalog (e.g. Cinemeta) for IMDb ID resolution. */
data class MetaCandidate(
    val id: String,
    val type: String?,
    val name: String,
    val year: Int?,
    val aliases: List<String> = emptyList(),
)

/**
 * Cleans IPTV playlist movie/series titles strictly for matching against external metadata catalogues
 * while preserving original playlist names untouched.
 */
object TitleMatcher {
    private val IMDB_ANY = Regex("""(?i)(?:^|[^a-z0-9])(tt\d{6,9})(?:$|[^0-9])""")
    private val IMDB_EXACT = Regex("""^tt\d{6,9}$""", RegexOption.IGNORE_CASE)
    private val YEAR_4 = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val BRACKETED_YEAR = Regex("""[\(\[\{]\s*(19\d{2}|20\d{2})\s*[\)\]\}]""")
    private val TRAILING_YEAR = Regex("""(?:[\s\-–—:|/]+)(19\d{2}|20\d{2})\s*$""")
    private val LEADING_BAR_TAG = Regex("""^\s*\|[^|]{1,14}\|\s*""")
    private val LEADING_BRACKET_TAG = Regex("""^\s*[\[\(][^\]\)]{1,18}[\]\)]\s*""")
    private val LEADING_PREFIX = Regex(
        """^\s*(?:[A-Z]{2,4}|4KDV|4K\s*DV|4K\s*UHD|4K\s*HDR10\+?|4K\s*HDR|4K\s*DOLBY\s*VISION|UHD\s*DV|UHD\s*HDR|FULL\s*HD|4K|8K|UHD|FHD|HD|SD|2160P|1080P|720P|480P|3D|VIP|RAW|NEW|TOP(?:\s*250)?|CAM|HDR10\+?|HDR|DV|MULTI|VOSTFR|SUB|DUB|IMAX|IMDB|HEVC|H265|H264|X265|X264|NF|AMZN|DSNP|ATVP|HMAX|APPLE|NETFLIX|DISNEY|PRIME|MOVIES?|SERIES|SHOWS|VOD|KIDS|ANIME|DOCS?|DOCUMENTARY|BOXSET|NEW\s*RELEASES|LATEST|POPULAR|TRENDING|CINEMA|ENGLISH|BRITISH|INDIAN|HINDI|ARABIC|FRENCH|SPANISH|GERMAN|ITALIAN|TURKISH)\s*(?:\||:|-\s+|–\s+|—\s+|/\s*)\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_QUALITY_SPACE = Regex(
        """^\s*(?:4KDV|4K\s+DV|4K\s+UHD|4K\s+HDR10\+?|4K\s+HDR|4K\s+DOLBY\s+VISION|UHD\s+DV|UHD\s+HDR|FULL\s+HD|4K|8K|UHD|FHD|2160P|1080P|720P|HDR10\+?)\s+""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_TWO_LETTER_SPACE = Regex(
        """^\s*(?:UK|US|EN|FR|DE|ES|IT|NL|PT|PL|TR|AR|IN|CA|AU|SE|NO|DK|FI|RU|GR|RO|BG|HU|CZ|SK|HR|RS|AL|BR|MX|LAT|EU)\s*[\|\-–—:]\s*""",
        RegexOption.IGNORE_CASE,
    )
    /** Dots separating multi-character words/years in scene-style IPTV names ("The.Dark.Knight.2008"), preserving "S.W.A.T.", "Mr.", "H.265". */
    private val WORD_DOT = Regex("""(?<=[\p{L}\p{N}]{2})\.(?=[\p{L}\p{N}]{2})""")
    private val SINGLE_TAG_TOKEN =
        """(?:4KDV|4K\s*DV|4K\s*UHD|4K\s*HDR10\+?|4K\s*HDR|4K\s*DOLBY\s*VISION|UHD\s*DV|UHD\s*HDR|FULL\s*HD|4K|8K|UHD|FHD|HD|SD|CAM|HDCAM|TS|4320P|2160P|1080P|720P|480P|HDR10\+?|HDR|DV|DOLBY\s*VISION|DOLBY\s*ATMOS|ATMOS|HEVC|H\.?265|H\.?264|X265|X264|AV1|10BIT|60FPS|50FPS|30FPS|WEB-?DL|WEBRIP|BLU-?RAY|BDRIP|BRRIP|DVDRIP|REMUX|PROPER|REPACK|MULTI(?:\s*AUDIO)?|DUAL(?:\s*AUDIO)?|VOSTFR|SUB(?:BED)?|DUB(?:BED)?|EXTENDED(?:\s*(?:CUT|EDITION))?|DIRECTOR'?S\s*CUT|FINAL\s*CUT|THEATRICAL(?:\s*(?:CUT|EDITION))?|ULTIMATE\s*(?:CUT|EDITION)|SPECIAL\s*EDITION|ANNIVERSARY\s*EDITION|UNRATED|UNCUT|REMASTERED|IMAX|3D|HSBS|HOU|RAW|VIP|NF|AMZN|DSNP|ATVP|HMAX|UK|US|EN|FR|DE|ES|IT|NL|PT|TR|AR|PL|RU|IN|LAT|SUB\s*[A-Z]{2}|DUB\s*[A-Z]{2}|tt\d{6,9})"""
    private val BRACKETED_TAG = Regex(
        """[\(\[\{]\s*$SINGLE_TAG_TOKEN(?:[\s|/+•·\-]+$SINGLE_TAG_TOKEN)*\s*[\)\]\}]""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_TAG_GROUP = Regex(
        """(?:^|[\s\|/\-–—•·]+)(?:4KDV|4K\s+DV|4K\s+UHD|4K\s+HDR10\+?|4K\s+HDR|4K\s+DOLBY\s+VISION|UHD\s+DV|UHD\s+HDR|FULL\s+HD|4K|8K|UHD|FHD|HD|SD|CAM|HDCAM|TS|4320P|2160P|1080P|720P|480P|HDR10\+?|HDR|DV|DOLBY\s+VISION|DOLBY\s+ATMOS|ATMOS|HEVC|H\.?265|H\.?264|X265|X264|AV1|10BIT|60FPS|50FPS|30FPS|WEB-?DL|WEBRIP|BLU-?RAY|BDRIP|BRRIP|DVDRIP|REMUX|PROPER|REPACK|MULTI(?:\s+AUDIO)?|DUAL(?:\s+AUDIO)?|VOSTFR|SUBBED|DUBBED|EXTENDED(?:\s+(?:CUT|EDITION))?|DIRECTOR'?S\s+CUT|FINAL\s+CUT|THEATRICAL(?:\s+(?:CUT|EDITION))?|ULTIMATE\s+(?:CUT|EDITION)|SPECIAL\s+EDITION|ANNIVERSARY\s+EDITION|UNRATED|UNCUT|REMASTERED|IMAX|3D|HSBS|HOU|RAW|VIP|NF|AMZN|DSNP|ATVP|HMAX|MULTISUB|ENG\s+SUB|EN\s+SUB|SUB\s+EN|EN|UK|US|FR|DE|ES|IT|NL|PT|TR|AR)(?=$|[\s\|/\-–—•·]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_SHORT_LANG = Regex("""(?:\s*[\|\-–—/]\s*|\s+)(?:SUB|DUB)\s*$""", RegexOption.IGNORE_CASE)
    private val EDGE_SEPARATORS = Regex("""^[\s\|:\-–—/•·._]+|[\s\|:\-–—/•·._]+$""")
    private val APOSTROPHES = Regex("""['’`´]""")
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")
    private val MULTI_SPACE = Regex("""\s+""")
    private val LEADING_ARTICLE = Regex("""^(?:the|a|an)\s+""")

    /** Extracts a valid `tt...` IMDb ID from [raw] (e.g. `tt0133093` or `tt0903747:1:2`). */
    fun extractImdbId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return IMDB_ANY.find(raw)?.groupValues?.getOrNull(1)?.lowercase()
    }

    /** Extracts a plausible release year (1900..2099) from strings like `"2021"`, `"2021–2024"`, `"2021-"`. */
    fun extractYear(releaseInfo: String?, fallbackYear: String? = null): Int? {
        for (src in listOf(releaseInfo, fallbackYear)) {
            if (src.isNullOrBlank()) continue
            val y = YEAR_4.find(src)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (y != null && y in 1900..2099) return y
        }
        return null
    }

    /**
     * Parses [rawName], [explicitYear] and optional [remoteId] into a cleaned title, normalised key,
     * release year and direct IMDb ID (if present).
     */
    fun parse(rawName: String, explicitYear: Int?, remoteId: String? = null): ParsedTitle {
        val directImdb = extractImdbId(remoteId) ?: extractImdbId(rawName)
        var s = rawName.trim()
        var year = explicitYear?.takeIf { it in 1900..2099 }

        // 1. Strip repeatable IPTV country / language / quality prefixes (e.g. "UK | ", "|EN|", "[4K] ", "4KDV ").
        repeat(4) {
            val before = s
            s = LEADING_BAR_TAG.replaceFirst(s, "")
            s = LEADING_TWO_LETTER_SPACE.replaceFirst(s, "")
            s = LEADING_PREFIX.replaceFirst(s, "")
            val withoutQualitySpace = LEADING_QUALITY_SPACE.replaceFirst(s, "")
            if (withoutQualitySpace != s && normalizeTitle(withoutQualitySpace).isNotEmpty()) {
                s = withoutQualitySpace
            }
            val withoutBracket = LEADING_BRACKET_TAG.replaceFirst(s, "")
            if (withoutBracket.isNotBlank() && withoutBracket != s) {
                val bracketedYr = BRACKETED_YEAR.find(s.substring(0, s.length - withoutBracket.length))?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (year == null && bracketedYr != null) year = bracketedYr
                s = withoutBracket
            }
            if (s == before) return@repeat
        }

        // 1b. Normalise underscore and scene-style dot word separators ("The.Dark.Knight.2008.1080p") without breaking abbreviations.
        s = WORD_DOT.replace(s.replace('_', ' '), " ")

        // 2. Strip bracketed quality / audio / edition / IMDb tags anywhere in the title.
        s = BRACKETED_TAG.replace(s, " ")

        // 3. Extract and remove bracketed release year "(1999)" / "[1999]" when other title text remains.
        val bracketYears = BRACKETED_YEAR.findAll(s).toList()
        if (bracketYears.isNotEmpty()) {
            val lastYearMatch = bracketYears.last()
            val candidateWithoutYear = (s.substring(0, lastYearMatch.range.first) + " " + s.substring(lastYearMatch.range.last + 1)).trim()
            if (normalizeTitle(candidateWithoutYear).isNotEmpty()) {
                if (year == null) year = lastYearMatch.groupValues[1].toIntOrNull()
                s = candidateWithoutYear
            }
        }

        // 4. Strip trailing quality / format / edition tags repeatedly (from right to left so title words stay intact).
        repeat(6) {
            val trimmed = EDGE_SEPARATORS.replace(s, "").trim()
            val match = TRAILING_TAG_GROUP.findAll(trimmed).lastOrNull()
            if (match != null && match.range.last == trimmed.lastIndex) {
                val candidate = trimmed.substring(0, match.range.first).trim()
                if (normalizeTitle(candidate).isNotEmpty()) {
                    s = candidate
                    return@repeat
                }
            }
            val subDub = TRAILING_SHORT_LANG.find(trimmed)
            if (subDub != null) {
                val candidate = trimmed.substring(0, subDub.range.first).trim()
                if (normalizeTitle(candidate).isNotEmpty()) {
                    s = candidate
                    return@repeat
                }
            }
            return@repeat
        }

        // 5. Extract trailing standalone year ("The Matrix 1999" or "Dune - 2021") only when title text precedes it.
        val afterTags = EDGE_SEPARATORS.replace(s, "").trim()
        val trailingYr = TRAILING_YEAR.find(afterTags)
        if (trailingYr != null) {
            val candidate = afterTags.substring(0, trailingYr.range.first).trim()
            if (normalizeTitle(candidate).isNotEmpty()) {
                if (year == null) year = trailingYr.groupValues[1].toIntOrNull()
                s = candidate
            } else {
                s = afterTags
            }
        } else {
            s = afterTags
        }

        // 6. One final trailing tag sweep in case tags appeared before the year (e.g. "Dune 4K (2021)").
        repeat(4) {
            val trimmed = EDGE_SEPARATORS.replace(s, "").trim()
            val match = TRAILING_TAG_GROUP.findAll(trimmed).lastOrNull()
            if (match != null && match.range.last == trimmed.lastIndex) {
                val candidate = trimmed.substring(0, match.range.first).trim()
                if (normalizeTitle(candidate).isNotEmpty()) {
                    s = candidate
                    return@repeat
                }
            }
            return@repeat
        }

        val clean = MULTI_SPACE.replace(EDGE_SEPARATORS.replace(s, "").trim(), " ").ifBlank { rawName.trim() }
        val normalized = normalizeTitle(clean).ifEmpty { normalizeTitle(rawName) }
        return ParsedTitle(cleanTitle = clean, normalizedTitle = normalized, year = year, directImdbId = directImdb)
    }

    /** Normalises text for exact title comparison (Unicode folded, `&` -> `and`, punctuation removed, lowercased). */
    fun normalizeTitle(raw: String): String {
        if (raw.isBlank()) return ""
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val noDiacritics = decomposed.filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
        val withAnd = noDiacritics.replace("&", " and ")
        val noApostrophes = APOSTROPHES.replace(withAnd, "")
        return MULTI_SPACE.replace(NON_ALNUM.replace(noApostrophes.lowercase(), " ").trim(), " ")
    }

    private fun stripLeadingArticle(normalized: String): String =
        LEADING_ARTICLE.replaceFirst(normalized, "").trim()

    /** Shared cache key across quality/tag variants of the same movie or series (e.g. 4K, FHD, HD, HDR). */
    fun matchKey(kind: Kind, parsed: ParsedTitle): String =
        if (parsed.directImdbId != null) "${kind.name.lowercase()}|id:${parsed.directImdbId}"
        else "${kind.name.lowercase()}|${parsed.normalizedTitle}|${parsed.year ?: ""}"

    /**
     * Selects the single unambiguous IMDb ID matching [parsed] and [kind] from [candidates], or returns null
     * when no confident match exists (avoiding false positives across remakes or unrelated titles).
     */
    fun pickBestMatch(parsed: ParsedTitle, kind: Kind, candidates: List<MetaCandidate>): String? {
        if (parsed.directImdbId != null) return parsed.directImdbId
        val targetNorm = parsed.normalizedTitle
        if (targetNorm.isEmpty()) return null
        val expectedType = if (kind == Kind.MOVIE) "movie" else "series"
        val valid = candidates
            .filter { IMDB_EXACT.matches(it.id.trim()) }
            .filter { it.type == null || it.type.equals(expectedType, ignoreCase = true) }
            .distinctBy { it.id.lowercase() }
        if (valid.isEmpty()) return null

        fun candidateNorms(c: MetaCandidate): List<String> =
            (listOf(c.name) + c.aliases).map(::normalizeTitle).filter { it.isNotEmpty() }

        val exactMatches = valid.filter { c -> candidateNorms(c).any { it == targetNorm } }
        val targetNoArticle = stripLeadingArticle(targetNorm)
        val articleMatches = if (exactMatches.isEmpty() && targetNoArticle.isNotEmpty()) {
            valid.filter { c -> candidateNorms(c).any { stripLeadingArticle(it) == targetNoArticle } }
        } else {
            emptyList()
        }

        val targetYear = parsed.year
        if (targetYear != null) {
            val exactYear = exactMatches.filter { it.year == targetYear }
            if (exactYear.size == 1) return exactYear[0].id.lowercase()
            if (exactYear.size > 1) {
                val primary = exactYear.filter { normalizeTitle(it.name) == targetNorm }
                if (primary.size == 1) return primary[0].id.lowercase()
                return null
            }
            val nearYear = exactMatches.filter { it.year != null && abs(it.year - targetYear) == 1 }
            if (nearYear.size == 1) return nearYear[0].id.lowercase()
            val articleExactYear = articleMatches.filter { it.year == targetYear }
            if (articleExactYear.size == 1) return articleExactYear[0].id.lowercase()
            val articleNearYear = articleMatches.filter { it.year != null && abs(it.year - targetYear) == 1 }
            if (articleNearYear.size == 1) return articleNearYear[0].id.lowercase()
            return null
        } else {
            if (exactMatches.size == 1) return exactMatches[0].id.lowercase()
            if (exactMatches.size > 1) {
                val primary = exactMatches.filter { normalizeTitle(it.name) == targetNorm }
                if (primary.size == 1) return primary[0].id.lowercase()
                return null
            }
            if (articleMatches.size == 1) return articleMatches[0].id.lowercase()
            return null
        }
    }

    /** Validates that a returned poster URL is a well-formed HTTP(S) URL with a non-empty host. */
    fun isValidPosterUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            return false
        }
        if (trimmed.any { it.isWhitespace() }) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return parsed.host.isNotBlank()
    }
}
