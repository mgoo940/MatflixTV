package com.matflixtv.app.data.catalogue

/**
 * Display-only movie and series title prefix cleaning.
 *
 * - When [removeQualityPrefixes] is true (applied by default for Matflix TV playlist titles,
 *   independently of the Remove Title Prefixes setting), strips leading resolution and quality
 *   prefixes (for example `4KDV:`, `4K:`, `FHD:`, `UHD:`, `4K HDR:`, `[4K]`, `4K - `,
 *   `4K Dolby Vision:`) while preserving editions (`IMAX`, `3D`, `Director's Cut`, `Extended`,
 *   `Remastered`, etc.), release years, and genuine title words.
 * - When [removePrefixes] is true (Settings › Movies & Series › Remove Title Prefixes), strips
 *   recognised leading provider, country, and language prefixes (for example `EN - `, `UK | `,
 *   `TOP - `, `NF - `, `[UK] `, `|EN| `).
 *
 * Display-only: never mutates stored database titles, artwork lookups, TMDB queries, search
 * indexes, quality classification, or stream URLs.
 */
fun cleanVodDisplayTitle(
    raw: String,
    removePrefixes: Boolean,
    removeQualityPrefixes: Boolean = false,
): String {
    if (!removePrefixes && !removeQualityPrefixes) return raw
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return raw

    var current = trimmed
    var iterations = 0
    while (iterations < 6) {
        val next = stripOneLeadingPrefix(current, removePrefixes, removeQualityPrefixes) ?: break
        if (next.isEmpty() || next == current || ONLY_YEAR_OR_PUNCT_RE.matches(next)) break
        current = next
        iterations++
    }
    return current.ifEmpty { trimmed }
}

private val QUALITY_PREFIX_SINGLE_TOKENS = setOf(
    "8K", "4320P",
    "4K", "4KUHD", "UHD4K", "UHD", "2160P",
    "4KDV", "UHDDV", "2160PDV",
    "4KHDR", "4KHDR10", "4KHDR10+",
    "UHDHDR", "UHDHDR10", "UHDHDR10+",
    "2160PHDR", "2160PHDR10", "2160PHDR10+",
    "FHD", "FULLHD", "1080P",
    "QHD", "1440P",
    "HD", "720P",
    "SD", "576P", "480P",
    "HDR", "HDR10", "HDR10+",
    "DV", "DOLBYVISION",
)

private val SHORT_AMBIGUOUS_HYPHEN_QUALITY_TOKENS = setOf("HD", "SD", "DV")

private val FULL_HD_PHRASE_RE = Regex("""\bFULL[\s\-_]+HD\b""")
private val DOLBY_VISION_PHRASE_RE = Regex("""\bDOLBY[\s\-_]+VISION\b""")
private val QUALITY_TOKEN_SPLIT_RE = Regex("""(?<!10)\+|[\s\-/|]+""")
private val ONLY_YEAR_OR_PUNCT_RE = Regex("""^[\s\[\]()\-–—:|/•·]*(?:(19|20)\d{2})?[\s\[\]()\-–—:|/•·]*$""")

private val PRESERVED_QUALITY_TOKENS = setOf(
    "4K", "8K", "UHD", "FHD", "QHD", "HD", "SD",
    "2160P", "1080P", "720P", "576P", "480P",
    "HDR", "HDR10", "HDR10+", "DV", "DOLBY", "DOLBY VISION", "ATMOS",
    "IMAX", "3D", "60FPS", "50FPS", "HFR",
    "HEVC", "H265", "H.265", "X265", "H264", "H.264", "X264", "AV1",
    "REMUX", "BLURAY", "BLU-RAY", "BDRIP", "WEB-DL", "WEBRIP", "DVDRIP",
    "4K UHD", "UHD 4K", "4K HDR", "UHD HDR", "4K DV", "4K IMAX",
    "DIRECTOR'S CUT", "DIRECTORS CUT", "EXTENDED", "EXTENDED CUT", "EXTENDED EDITION",
    "UNRATED", "UNCUT", "REMASTERED", "SPECIAL EDITION", "THEATRICAL", "THEATRICAL CUT",
    "FINAL CUT", "ULTIMATE EDITION", "COLLECTOR'S EDITION", "ANNIVERSARY EDITION",
)

private val PROVIDER_PREFIXES = setOf(
    "TOP", "NF", "NETFLIX", "AMZ", "AMAZON", "PRIME", "PRIME VIDEO",
    "DISNEY", "DISNEY+", "D+", "DISNEY PLUS", "HBO", "HBO MAX", "MAX",
    "APPLE", "APPLE TV", "APPLE TV+", "ATV", "ATV+", "SKY", "SKY CINEMA",
    "PARAMOUNT", "PARAMOUNT+", "P+", "HULU", "PEACOCK", "SHOWTIME", "STARZ",
    "CRUNCHYROLL", "DISCOVERY", "DISCOVERY+", "BBC", "ITV", "CHANNEL 4", "C4",
    "STAN", "BINGE", "CRAVE", "NOW", "NOW TV", "MUBI", "SHUDDER", "BRITBOX",
    "VOD", "VIP", "RAW", "PPV", "CAM", "TS", "NEW", "HOT", "CINEMA",
    "MOVIE", "MOVIES", "FILM", "FILMS", "SERIES", "SHOW", "SHOWS", "TV",
    "BOXSET", "BOXSETS", "KIDS", "ANIME", "DOC", "DOCS", "DOCUMENTARY",
    "MULTI", "MULTI-SUB", "MULTISUB", "DUAL", "SUB", "SUBS", "SUBBED", "DUB", "DUBBED",
    "VOSTFR", "VOST", "VF", "TRUEFRENCH", "FRENCH", "ENGLISH", "SPANISH", "GERMAN",
    "ITALIAN", "PORTUGUESE", "DUTCH", "POLISH", "TURKISH", "ARABIC", "HINDI",
)

private val COUNTRY_LANGUAGE_PREFIXES = setOf(
    "UK", "GB", "US", "USA", "EN", "ENG", "IE", "IR", "CA", "AU", "AUS", "NZ",
    "EU", "INT", "INTL", "EX-YU", "EXYU",
    "FR", "FRE", "FRA", "BE", "CH",
    "DE", "GER", "DEU", "AT",
    "ES", "SPA", "ESP", "MX", "LA", "LAT", "LATINO", "CASTELLANO", "AR-ES",
    "IT", "ITA", "NL", "NLD", "DUT", "PT", "POR", "BR", "BRA",
    "PL", "POL", "RO", "ROU", "BG", "BGR", "CZ", "CZE", "SK", "SVK", "HU", "HUN",
    "GR", "GRE", "EL", "TR", "TUR", "AR", "ARA", "IL", "HE", "HEB", "FA", "PER",
    "RU", "RUS", "UA", "UKR", "RS", "SRB", "HR", "HRV", "BA", "SI", "AL", "ALB", "MK",
    "SE", "SWE", "SV", "NO", "NOR", "DK", "DEN", "DA", "FI", "FIN", "IS", "ICE", "NORDIC",
    "IN", "IND", "HI", "HIN", "TA", "TAM", "TE", "TEL", "ML", "MAL", "PA", "PUN", "PK", "PAK", "UR",
    "JP", "JPN", "JA", "KR", "KOR", "KO", "CN", "CHN", "ZH", "HK", "TW", "TH", "VN", "ID", "MY", "PH",
    "ZA", "AF", "AFR", "NG", "EG",
)

/**
 * 2-letter/short words that are common real movie title words before a colon (`It: Chapter Two`, `Us: ...`, `Max: ...`).
 * These are still stripped when formatted with clear IPTV separators (`IT - ...`, `[IT] ...`, `|IT| ...`),
 * but are NOT stripped before `:` alone.
 */
private val COLON_AMBIGUOUS_PREFIXES = setOf(
    "IT", "IN", "NO", "US", "IS", "LA", "AT", "BE", "HE", "MY", "OR", "TO", "UP",
    "TOP", "MAX", "NOW", "NEW", "RAW", "HOT", "SHOW", "FILM", "MOVIE", "TV", "STAR",
)

private val BRACKET_PREFIX_RE = Regex("""^(\[([^\[\]]{1,28})\]|\(([^()]{1,28})\)|\|([^|]{1,28})\|)\s*(?:[-–—:|/•·]\s*)?(.+)$""")
private val DELIM_PREFIX_RE = Regex("""^([A-Za-z0-9+&.]{2,18}(?:(?:\s+|-(?!\s)|/(?!\s))[A-Za-z0-9+&.]{1,12}){0,3})\s*([-–—|/•·:])\s*(.+)$""")
private val SPACE_QUALITY_PREFIX_RE = Regex(
    """(?i)^((?:4K|8K|UHD|2160P|4320P|FHD|FULL[\s\-]HD|FULLHD|1080P|QHD|1440P|720P|480P|576P|4KDV|4KUHD|UHD4K|UHDDV|2160PDV|4KHDR10\+|4KHDR10?|UHDHDR10\+|UHDHDR10?|2160PHDR10\+|2160PHDR10?)(?:\s+(?:UHD|4K|HDR10\+|HDR10?|DV|DOLBY[\s\-]VISION))*)\s+(.+)$""",
)

private fun stripOneLeadingPrefix(
    text: String,
    removePrefixes: Boolean,
    removeQualityPrefixes: Boolean,
): String? {
    BRACKET_PREFIX_RE.matchEntire(text)?.let { m ->
        val inner = (m.groupValues[2].ifEmpty { m.groupValues[3] }.ifEmpty { m.groupValues[4] }).trim()
        val rest = m.groupValues[5].trim()
        if (rest.isNotEmpty() && !ONLY_YEAR_OR_PUNCT_RE.matches(rest) &&
            isStrippableTag(inner, colonSeparator = false, removePrefixes = removePrefixes, removeQualityPrefixes = removeQualityPrefixes)
        ) {
            return rest
        }
    }

    DELIM_PREFIX_RE.matchEntire(text)?.let { m ->
        val token = m.groupValues[1].trim()
        val sep = m.groupValues[2].trim()
        val rest = m.groupValues[3].trim()
        if (rest.isEmpty() || ONLY_YEAR_OR_PUNCT_RE.matches(rest)) return null
        if (sep == "-" || sep == "/") {
            val range = m.groups[2]!!.range
            val spaceBefore = range.first > 0 && text[range.first - 1].isWhitespace()
            val spaceAfter = range.last + 1 < text.length && text[range.last + 1].isWhitespace()
            val isQuality = removeQualityPrefixes && isQualityPrefixToken(token)
            if (isQuality) {
                val upper = token.uppercase()
                if (upper in SHORT_AMBIGUOUS_HYPHEN_QUALITY_TOKENS) {
                    if (!(spaceBefore && spaceAfter)) return null
                } else if (!(spaceBefore || spaceAfter)) {
                    return null
                }
            } else if (!(spaceBefore && spaceAfter)) {
                // Require whitespace around hyphen/slash separators so hyphenated words like "Spider-Man" or "US-Made" never match.
                return null
            }
        }
        if (isStrippableTag(token, colonSeparator = sep == ":", removePrefixes = removePrefixes, removeQualityPrefixes = removeQualityPrefixes)) {
            return rest
        }
    }

    if (removeQualityPrefixes) {
        SPACE_QUALITY_PREFIX_RE.matchEntire(text)?.let { m ->
            val rest = m.groupValues[2].trim()
            if (rest.isNotEmpty() && !ONLY_YEAR_OR_PUNCT_RE.matches(rest)) {
                return rest
            }
        }
    }

    return null
}

private fun isStrippableTag(
    rawToken: String,
    colonSeparator: Boolean,
    removePrefixes: Boolean,
    removeQualityPrefixes: Boolean,
): Boolean {
    val token = rawToken.trim().replace(Regex("""\s+"""), " ")
    if (token.isEmpty()) return false
    val upper = token.uppercase()

    // Never strip year tags like (2024) or [1999]
    if (Regex("""^(19|20)\d{2}$""").matches(upper)) return false

    if (removeQualityPrefixes && isQualityPrefixToken(token)) return true

    // Never strip quality, resolution, codec, HDR, or edition markers as provider/country prefixes
    if (!removePrefixes) return false

    // Compound prefix inside brackets/pipes like "UK - NF", "EN / TOP", or "UK - 4K" (when both enabled)
    val parts = token.split(Regex("""\s*[-–—|/]\s*""")).filter { it.isNotBlank() }
    if (parts.size > 1) {
        return parts.all { part ->
            (removeQualityPrefixes && isQualityPrefixToken(part)) ||
                isSinglePrefixToken(part, colonSeparator)
        }
    }
    if (isPreservedQualityOrEdition(upper)) return false
    return isSinglePrefixToken(token, colonSeparator)
}

private fun isQualityPrefixToken(rawToken: String): Boolean {
    val trimmed = rawToken.trim()
    if (trimmed.isEmpty()) return false
    val upper = trimmed.uppercase()
        .replace(FULL_HD_PHRASE_RE, "FULLHD")
        .replace(DOLBY_VISION_PHRASE_RE, "DOLBYVISION")
    val parts = upper.split(QUALITY_TOKEN_SPLIT_RE).filter { it.isNotBlank() }
    return parts.isNotEmpty() && parts.all { it in QUALITY_PREFIX_SINGLE_TOKENS }
}

private fun isPreservedQualityOrEdition(upper: String): Boolean {
    if (upper in PRESERVED_QUALITY_TOKENS) return true
    val words = upper.split(' ', '-', '/', '+').filter { it.isNotBlank() }
    if (words.isNotEmpty() && words.any { it in PRESERVED_QUALITY_TOKENS }) return true
    return false
}

private fun isSinglePrefixToken(rawToken: String, colonSeparator: Boolean): Boolean {
    val token = rawToken.trim()
    val upper = token.uppercase()
    if (isPreservedQualityOrEdition(upper)) return false

    val isKnownProvider = upper in PROVIDER_PREFIXES
    val isKnownCountryLang = upper in COUNTRY_LANGUAGE_PREFIXES
    if (!isKnownProvider && !isKnownCountryLang) return false

    if (colonSeparator && upper in COLON_AMBIGUOUS_PREFIXES) return false

    // Short 2-3 letter codes and ambiguous words must be uppercase (e.g. "UK", "EN", "TOP", "NF", "IT"),
    // so normal title-cased words like "It: Chapter Two" or "Top Gun: Maverick" are never stripped.
    val hasLetters = token.any { it.isLetter() }
    val isAllCaps = hasLetters && token == upper
    if (!isAllCaps) {
        // Allow well-known brand names in mixed case only when they are multi-character brand labels like "Netflix - ..."
        val brandMixedCaseAllowed = upper in setOf(
            "NETFLIX", "AMAZON", "PRIME VIDEO", "DISNEY", "DISNEY+", "DISNEY PLUS",
            "HBO MAX", "APPLE TV", "APPLE TV+", "SKY CINEMA", "PARAMOUNT", "PARAMOUNT+",
            "PEACOCK", "SHOWTIME", "STARZ", "CRUNCHYROLL", "DISCOVERY+", "BRITBOX", "VOSTFR",
        )
        if (!brandMixedCaseAllowed) return false
    }
    return true
}
