package com.matflixtv.app.ui.vod

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.StremioAccountMeta
import com.matflixtv.app.data.source.StremioAddonSummary
import com.matflixtv.app.data.source.StremioSessionManager
import com.matflixtv.app.data.source.addonUrls
import com.matflixtv.app.ui.FocusBox
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** Stable LazyColumn item key for the quick-access catalogue tiles row. */
internal const val QUICK_ACCESS_ROW_KEY = "quick_access"

/** Fixed quick-access catalogue tiles rendered above Continue Watching on Movies and Series tabs. */
enum class QuickAccessTileType(
    @StringRes val labelRes: Int,
    val accentHex: Long,
    val testTagSuffix: String,
    @DrawableRes val logoRes: Int? = null,
) {
    LATEST(R.string.vod_quick_latest, 0xFF38BDF8, "latest"),
    TRENDING(R.string.vod_quick_trending, 0xFFF59E0B, "trending"),
    TOP_TODAY(R.string.vod_quick_top_today, 0xFFA855F7, "top_today"),
    NETFLIX(R.string.vod_quick_netflix, 0xFFE50914, "netflix", R.drawable.ic_shortcut_netflix),
    DISNEY_PLUS(R.string.vod_quick_disney_plus, 0xFF2584F4, "disney_plus", R.drawable.ic_shortcut_disney_plus),
    APPLE_TV(R.string.vod_quick_apple_tv, 0xFFE2E8F0, "apple_tv", R.drawable.ic_shortcut_apple_tv),
    PRIME_VIDEO(R.string.vod_quick_prime_video, 0xFF00A8E1, "prime_video", R.drawable.ic_shortcut_prime_video),
}

/** A resolved quick-access shortcut linked to a concrete visible Matflix Premium Stremio catalogue. */
data class QuickAccessTile(
    val type: QuickAccessTileType,
    val category: CategoryEntity,
    val providerId: Long,
    val itemCount: Int,
)

/** Parsed components of a Stremio `CategoryEntity.remoteId` (`"<addonId>/<type>/<catalogId>"`). */
internal data class ParsedStremioCatalogKey(
    val addonId: String,
    val type: String,
    val catalogId: String,
)

internal fun parseStremioCatalogKey(remoteId: String): ParsedStremioCatalogKey? {
    val parts = remoteId.split('/', limit = 3)
    if (parts.size < 3) return null
    val addonId = parts[0].trim()
    val type = parts[1].trim().lowercase(Locale.ROOT)
    val catalogId = parts[2].trim()
    if (addonId.isEmpty() || type.isEmpty() || catalogId.isEmpty()) return null
    return ParsedStremioCatalogKey(addonId, type, catalogId)
}

/** Known third-party Stremio add-on tokens that must never be misidentified as Matflix Premium. */
private val UNRELATED_THIRD_PARTY_ADDON_TOKENS = setOf(
    "cinemeta",
    "cyberflix",
    "aiometadata",
    "aiolists",
    "aiolist",
    "aiostreams",
    "trakt",
    "tmdb",
    "streamingcatalogs",
    "rpdb",
    "mdblist",
    "opensubtitles",
    "torrentio",
    "mediafusion",
    "comet",
    "jackettio",
    "knightcrawler",
    "orion",
    "annatar",
    "peerflix",
    "debridio",
)

/**
 * Resolves the available quick-access catalogue tiles (Latest, Trending, Top Today, Netflix,
 * Disney+, Apple TV, Prime Video) for [kind] strictly from locally synced **Matflix Premium**
 * Stremio catalogues.
 *
 * Performs zero network calls:
 * - Exclusively accepts add-ons reliably identified as Matflix Premium via installed manifest IDs,
 *   locally cached add-on metadata, or verified direct add-on fallback Matflix manifest URLs.
 * - Never falls back to Cinemeta, Cyberflix, AIOMetadata, Trakt, TMDB, or any other third-party add-on.
 * - Never infers Matflix Premium merely from Netflix/Disney+/Apple TV/Prime Video catalogue names or a Matflix-linked email.
 * - Excludes disabled providers, disabled content kinds, skipped (`skipLibraries`), hidden, locked,
 *   parental-locked (when [parentalOn] is active), or empty catalogues.
 * - Omits unavailable tiles individually; returns an empty list when none are available so the row hides.
 */
fun resolveQuickAccessTiles(
    kind: Kind,
    providers: List<ProviderEntity>,
    activeProviderId: Long?,
    categoriesByProvider: Map<Long, List<Pair<CategoryEntity, Int>>>,
    metaByProvider: Map<Long, StremioAccountMeta> = emptyMap(),
    parentalOn: Boolean = false,
): List<QuickAccessTile> {
    if (kind != Kind.MOVIE && kind != Kind.SERIES) return emptyList()
    val expectedStremioType = if (kind == Kind.MOVIE) "movie" else "series"

    val eligibleProviders = providers.filter { provider ->
        provider.type == ProviderType.STREMIO &&
            (provider.enabled || provider.id == activeProviderId) &&
            provider.loads(kind) &&
            !provider.password.isNullOrBlank()
    }
    if (eligibleProviders.isEmpty()) return emptyList()

    data class Candidate(
        val provider: ProviderEntity,
        val category: CategoryEntity,
        val count: Int,
        val parsed: ParsedStremioCatalogKey,
        val catalogNameClean: String,
    )

    val allCandidates = ArrayList<Candidate>()
    for (provider in eligibleProviders) {
        val skip = provider.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet()
        val meta = metaByProvider[provider.id]
        val addonById = meta?.addons.orEmpty().associateBy { it.id.lowercase(Locale.ROOT) }
        val directUrls = provider.password?.let(::addonUrls).orEmpty()
        val cats = categoriesByProvider[provider.id].orEmpty()

        for ((cat, count) in cats) {
            if (cat.kind != kind) continue
            if (cat.hidden || cat.locked || (parentalOn && cat.parentalLock)) continue
            if (count <= 0) continue
            if (cat.remoteId in skip) continue

            // Require a valid Stremio catalogue key (`<addonId>/<type>/<catalogId>`) with matching content type.
            val parsed = parseStremioCatalogKey(cat.remoteId) ?: continue
            if (parsed.type != expectedStremioType) continue

            val addonIdLow = parsed.addonId.lowercase(Locale.ROOT)
            val summary = addonById[addonIdLow]
            val rawName = cat.name.trim()
            val catalogNamePart = rawName.substringBefore(" · ").trim()
            val addonNamePart = rawName.substringAfter(" · ", "").trim()

            // Strictly restrict quick-access tiles to reliably identified Matflix Premium catalogues only.
            if (!isVerifiedMatflixPremiumAddon(
                    addonId = parsed.addonId,
                    addonName = addonNamePart,
                    summary = summary,
                    directAddonUrls = directUrls,
                )
            ) {
                continue
            }

            allCandidates += Candidate(
                provider = provider,
                category = cat,
                count = count,
                parsed = parsed,
                catalogNameClean = catalogNamePart,
            )
        }
    }

    if (allCandidates.isEmpty()) return emptyList()

    val usedCategoryIds = HashSet<Long>()
    return QuickAccessTileType.entries.mapNotNull { tileType ->
        var best: Candidate? = null
        var bestScore = Int.MIN_VALUE

        for (candidate in allCandidates) {
            if (candidate.category.id in usedCategoryIds) continue
            val matchScore = scoreQuickAccessMatch(
                tileType = tileType,
                kind = kind,
                catalogId = candidate.parsed.catalogId,
                catalogName = candidate.catalogNameClean,
                fullName = candidate.category.name,
            )
            if (matchScore <= 0) continue

            val better = best == null ||
                matchScore > bestScore ||
                (matchScore == bestScore && candidate.category.sortOrder < best.category.sortOrder) ||
                (matchScore == bestScore && candidate.category.sortOrder == best.category.sortOrder && candidate.count > best.count)
            if (better) {
                best = candidate
                bestScore = matchScore
            }
        }

        best?.let { winner ->
            usedCategoryIds += winner.category.id
            QuickAccessTile(
                type = tileType,
                category = winner.category,
                providerId = winner.provider.id,
                itemCount = winner.count,
            )
        }
    }
}

/**
 * Returns true ONLY when the specific add-on owning a catalogue is reliably identified as
 * Matflix Premium using installed manifest identifiers, locally cached add-on metadata, or
 * a verified Matflix direct add-on manifest URL.
 *
 * Explicitly rejects Cinemeta, Cyberflix, AIOMetadata, Trakt, TMDB, and other third-party add-ons,
 * and never infers Matflix Premium from generic catalogue names or the user's Stremio account email.
 */
internal fun isVerifiedMatflixPremiumAddon(
    addonId: String,
    addonName: String,
    summary: StremioAddonSummary?,
    directAddonUrls: List<String> = emptyList(),
): Boolean {
    val idLow = addonId.trim().lowercase(Locale.ROOT)
    val summaryIdLow = summary?.id?.trim()?.lowercase(Locale.ROOT).orEmpty()
    val nameLow = addonName.trim().lowercase(Locale.ROOT)
    val summaryNameLow = summary?.name?.trim()?.lowercase(Locale.ROOT).orEmpty()

    if (idLow.isEmpty() && summaryIdLow.isEmpty() && nameLow.isEmpty() && summaryNameLow.isEmpty()) {
        return false
    }

    // Cinemeta must never be misclassified as Matflix Premium under any circumstances.
    if (idLow.contains("cinemeta") || summaryIdLow.contains("cinemeta") || nameLow.contains("cinemeta") || summaryNameLow.contains("cinemeta")) {
        return false
    }

    // 1. Reliable installed manifest ID / add-on metadata explicitly identifies Matflix.
    if (containsMatflixIdentifier(idLow) || containsMatflixIdentifier(summaryIdLow)) return true
    if (containsMatflixBrandName(summaryNameLow) || containsMatflixBrandName(nameLow)) return true

    // Never classify known third-party add-ons as Matflix Premium.
    if (matchesUnrelatedThirdPartyAddon(idLow, summaryIdLow, nameLow, summaryNameLow)) {
        return false
    }

    // 2. Direct add-on fallback: match cached add-on manifest URL digest against a Matflix manifest URL.
    if (directAddonUrls.isNotEmpty()) {
        val matflixDirectUrls = directAddonUrls.filter(::isMatflixManifestUrl)
        if (matflixDirectUrls.isNotEmpty()) {
            val digest = summary?.urlDigest?.trim().orEmpty()
            if (digest.isNotEmpty() && matflixDirectUrls.any { StremioSessionManager.tokenDigest(it) == digest }) {
                return true
            }
            // When the direct fallback provider contains ONLY a single Matflix manifest URL (no ambiguity
            // with other direct add-ons), its synced catalogues belong to that Matflix add-on.
            if (directAddonUrls.size == 1) {
                return true
            }
        }
    }

    return false
}

internal fun isMatflixManifestUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    val host = trimmed.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
    return host == "matflixstreaming.co.uk" ||
        host.endsWith(".matflixstreaming.co.uk") ||
        host == "matflixtv.xyz" ||
        host.endsWith(".matflixtv.xyz") ||
        host.contains("matflix")
}

private fun containsMatflixIdentifier(normalized: String): Boolean =
    normalized.isNotEmpty() && "matflix" in normalized

private fun containsMatflixBrandName(normalized: String): Boolean =
    normalized.isNotEmpty() && "matflix" in normalized

private fun matchesUnrelatedThirdPartyAddon(vararg values: String): Boolean {
    for (v in values) {
        if (v.isEmpty()) continue
        val compact = v.replace(Regex("[^a-z0-9]+"), "")
        val words = tokenWords(normalizeCatalogToken(v))
        for (thirdParty in UNRELATED_THIRD_PARTY_ADDON_TOKENS) {
            if (thirdParty in words || compact.contains(thirdParty)) return true
        }
    }
    return false
}

internal fun scoreQuickAccessMatch(
    tileType: QuickAccessTileType,
    kind: Kind,
    catalogId: String,
    catalogName: String,
    fullName: String,
): Int {
    val idNorm = normalizeCatalogToken(catalogId)
    val nameNorm = normalizeCatalogToken(catalogName)
    val idWords = tokenWords(idNorm)
    val nameWords = tokenWords(nameNorm)
    val kindTokens = if (kind == Kind.MOVIE) setOf("movie", "movies", "film", "films") else setOf("series", "show", "shows", "tv")
    val oppositeKindTokens = if (kind == Kind.MOVIE) setOf("series", "tvshow", "tvshows") else setOf("movie", "movies", "film", "films")

    // Reject if the catalogue name explicitly belongs to the opposite content type.
    if (nameWords.any { it in oppositeKindTokens } && nameWords.none { it in kindTokens }) return 0
    if (kind == Kind.MOVIE && nameNorm.contains("tv show")) return 0

    val baseScore = when (tileType) {
        QuickAccessTileType.LATEST -> {
            // Avoid accidentally matching Netflix/Disney+/Apple TV/Prime Video/Trending/Top 25 catalogues as Latest.
            if (
                containsNetflixSignal(idNorm, nameNorm) ||
                containsDisneySignal(idNorm, nameNorm) ||
                containsAppleTvSignal(idNorm, nameNorm) ||
                containsPrimeVideoSignal(idNorm, nameNorm) ||
                containsTopTodaySignal(idNorm, nameNorm) ||
                "trending" in idWords ||
                "trending" in nameWords
            ) {
                0
            } else {
                val exactName = nameNorm == "latest" ||
                    nameNorm == (if (kind == Kind.MOVIE) "latest movies" else "latest series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "latest films" else "latest tv series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "latest releases" else "latest tv shows") ||
                    (kind == Kind.SERIES && nameNorm == "latest shows")
                val idHasLatest = "latest" in idWords || idNorm.contains("latest") || "new" in idWords || "newest" in idWords || "recent" in idWords || "newly" in idWords || "releases" in idWords
                val nameHasLatest = "latest" in nameWords ||
                    nameNorm.startsWith("new ") ||
                    nameNorm == "new" ||
                    nameNorm.contains("new releases") ||
                    nameNorm.contains("recently added") ||
                    nameNorm.contains("newly added")
                when {
                    exactName && "latest" in idWords -> 160
                    exactName -> 145
                    "latest" in idWords && "latest" in nameWords -> 140
                    "latest" in idWords -> 125
                    "latest" in nameWords -> 120
                    idHasLatest && nameHasLatest -> 100
                    nameHasLatest -> 85
                    idHasLatest -> 80
                    else -> 0
                }
            }
        }

        QuickAccessTileType.TRENDING -> {
            if (
                containsNetflixSignal(idNorm, nameNorm) ||
                containsDisneySignal(idNorm, nameNorm) ||
                containsAppleTvSignal(idNorm, nameNorm) ||
                containsPrimeVideoSignal(idNorm, nameNorm) ||
                containsTopTodaySignal(idNorm, nameNorm)
            ) {
                0
            } else {
                val exactName = nameNorm == "trending" ||
                    nameNorm == (if (kind == Kind.MOVIE) "trending movies" else "trending series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "trending films" else "trending tv series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "trending now" else "trending tv shows") ||
                    (kind == Kind.SERIES && nameNorm == "trending shows")
                val idHasTrending = "trending" in idWords || idNorm.contains("trending")
                val nameHasTrending = "trending" in nameWords || nameNorm.contains("trending")
                when {
                    exactName && idHasTrending -> 160
                    exactName -> 145
                    idHasTrending && nameHasTrending -> 140
                    idHasTrending -> 125
                    nameHasTrending -> 120
                    else -> 0
                }
            }
        }

        QuickAccessTileType.TOP_TODAY -> {
            if (
                containsNetflixSignal(idNorm, nameNorm) ||
                containsDisneySignal(idNorm, nameNorm) ||
                containsAppleTvSignal(idNorm, nameNorm) ||
                containsPrimeVideoSignal(idNorm, nameNorm) ||
                "trending" in idWords ||
                "trending" in nameWords ||
                "latest" in idWords ||
                "latest" in nameWords
            ) {
                0
            } else {
                val exactTop25Name = nameNorm == "top 25" ||
                    nameNorm == "top25" ||
                    nameNorm == (if (kind == Kind.MOVIE) "top 25 movies" else "top 25 series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "top 25 films" else "top 25 tv shows") ||
                    nameNorm == (if (kind == Kind.MOVIE) "top25 movies" else "top 25 tv series") ||
                    (kind == Kind.SERIES && (nameNorm == "top 25 shows" || nameNorm == "top25 series" || nameNorm == "top25 tv shows"))
                val exactTopTodayName = nameNorm == "top today" ||
                    nameNorm == (if (kind == Kind.MOVIE) "top movies today" else "top series today") ||
                    nameNorm == (if (kind == Kind.MOVIE) "top films today" else "top tv shows today") ||
                    nameNorm == (if (kind == Kind.MOVIE) "top today movies" else "top today series") ||
                    (kind == Kind.SERIES && nameNorm == "top shows today")
                val idHasTop25 = "top25" in idWords || idNorm.contains("top25") || idNorm.contains("top 25") || ("top" in idWords && "25" in idWords)
                val nameHasTop25 = "top25" in nameWords || nameNorm.contains("top25") || nameNorm.contains("top 25") || ("top" in nameWords && "25" in nameWords)
                val idHasTopToday = ("top" in idWords && "today" in idWords) || idNorm.contains("toptoday") || idNorm.contains("top today")
                val nameHasTopToday = ("top" in nameWords && "today" in nameWords) || nameNorm.contains("toptoday") || nameNorm.contains("top today")
                when {
                    exactTop25Name && idHasTop25 -> 170
                    exactTop25Name -> 160
                    exactTopTodayName && (idHasTopToday || idHasTop25) -> 155
                    exactTopTodayName -> 145
                    idHasTop25 && nameHasTop25 -> 150
                    idHasTop25 -> 135
                    nameHasTop25 -> 130
                    idHasTopToday && nameHasTopToday -> 130
                    idHasTopToday -> 115
                    nameHasTopToday -> 110
                    else -> 0
                }
            }
        }

        QuickAccessTileType.NETFLIX -> {
            if (
                containsDisneySignal(idNorm, nameNorm) ||
                containsAppleTvSignal(idNorm, nameNorm) ||
                containsPrimeVideoSignal(idNorm, nameNorm)
            ) {
                0
            } else {
                val exactName = nameNorm == "netflix" ||
                    nameNorm == (if (kind == Kind.MOVIE) "netflix movies" else "netflix series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "netflix films" else "netflix tv shows") ||
                    nameNorm == (if (kind == Kind.MOVIE) "netflix originals" else "netflix shows") ||
                    (kind == Kind.SERIES && (nameNorm == "netflix tv" || nameNorm == "netflix tv series"))
                val idHasNetflix = "netflix" in idWords || idNorm.contains("netflix") || "nfx" in idWords
                val nameHasNetflix = "netflix" in nameWords || nameNorm.contains("netflix")
                when {
                    exactName && idHasNetflix -> 160
                    exactName -> 145
                    idHasNetflix && nameHasNetflix -> 140
                    idHasNetflix -> 125
                    nameHasNetflix -> 120
                    else -> 0
                }
            }
        }

        QuickAccessTileType.DISNEY_PLUS -> {
            if (
                containsNetflixSignal(idNorm, nameNorm) ||
                containsAppleTvSignal(idNorm, nameNorm) ||
                containsPrimeVideoSignal(idNorm, nameNorm)
            ) {
                0
            } else {
                val exactName = nameNorm == "disney" ||
                    nameNorm == "disney plus" ||
                    nameNorm == "disneyplus" ||
                    nameNorm == (if (kind == Kind.MOVIE) "disney movies" else "disney series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "disney plus movies" else "disney plus series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "disneyplus movies" else "disneyplus series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "disney films" else "disney tv shows") ||
                    (kind == Kind.SERIES && (nameNorm == "disney shows" || nameNorm == "disney plus tv shows" || nameNorm == "disney plus shows"))
                val idHasDisney = containsDisneySignal(idNorm, "")
                val nameHasDisney = containsDisneySignal("", nameNorm)
                val explicitPlus = fullName.contains("disney+", ignoreCase = true) ||
                    idNorm.contains("disneyplus") || idNorm.contains("disney plus") || "dnp" in idWords
                when {
                    exactName && idHasDisney && explicitPlus -> 165
                    exactName && idHasDisney -> 155
                    exactName -> 145
                    idHasDisney && nameHasDisney && explicitPlus -> 145
                    idHasDisney && nameHasDisney -> 135
                    idHasDisney -> 120
                    nameHasDisney -> 115
                    else -> 0
                }
            }
        }

        QuickAccessTileType.APPLE_TV -> {
            if (
                containsNetflixSignal(idNorm, nameNorm) ||
                containsDisneySignal(idNorm, nameNorm) ||
                containsPrimeVideoSignal(idNorm, nameNorm)
            ) {
                0
            } else {
                val exactName = nameNorm == "apple tv" ||
                    nameNorm == "apple tv plus" ||
                    nameNorm == "appletv" ||
                    nameNorm == "appletv plus" ||
                    nameNorm == (if (kind == Kind.MOVIE) "apple tv movies" else "apple tv series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "apple tv plus movies" else "apple tv plus series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "appletv movies" else "appletv series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "apple tv films" else "apple tv tv shows") ||
                    (kind == Kind.SERIES && (nameNorm == "apple tv shows" || nameNorm == "apple tv plus shows" || nameNorm == "apple tv plus tv shows"))
                val idHasApple = containsAppleTvSignal(idNorm, "")
                val nameHasApple = containsAppleTvSignal("", nameNorm)
                val explicitTv = nameNorm.contains("apple tv") || nameNorm.contains("appletv") ||
                    idNorm.contains("apple tv") || idNorm.contains("appletv") || "atvp" in idWords || "atv" in idWords
                when {
                    exactName && idHasApple && explicitTv -> 165
                    exactName && idHasApple -> 155
                    exactName -> 145
                    idHasApple && nameHasApple && explicitTv -> 145
                    idHasApple && nameHasApple -> 135
                    idHasApple -> 120
                    nameHasApple -> 115
                    else -> 0
                }
            }
        }

        QuickAccessTileType.PRIME_VIDEO -> {
            if (
                containsNetflixSignal(idNorm, nameNorm) ||
                containsDisneySignal(idNorm, nameNorm) ||
                containsAppleTvSignal(idNorm, nameNorm)
            ) {
                0
            } else {
                val exactName = nameNorm == "amazon prime" ||
                    nameNorm == "prime video" ||
                    nameNorm == "amazon prime video" ||
                    nameNorm == "amazonprime" ||
                    nameNorm == "primevideo" ||
                    nameNorm == (if (kind == Kind.MOVIE) "amazon prime movies" else "amazon prime series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "amazon prime films" else "amazon prime tv shows") ||
                    nameNorm == (if (kind == Kind.MOVIE) "prime video movies" else "prime video series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "prime video films" else "prime video tv shows") ||
                    nameNorm == (if (kind == Kind.MOVIE) "amazon movies" else "amazon prime shows") ||
                    nameNorm == (if (kind == Kind.MOVIE) "prime movies" else "amazon prime tv series") ||
                    (kind == Kind.SERIES && (
                        nameNorm == "amazon prime tv" ||
                        nameNorm == "prime video shows" ||
                        nameNorm == "prime video tv" ||
                        nameNorm == "prime video tv series" ||
                        nameNorm == "amazon series" ||
                        nameNorm == "amazon tv shows" ||
                        nameNorm == "prime series" ||
                        nameNorm == "prime tv shows"
                    ))
                val idHasPrime = containsPrimeVideoSignal(idNorm, "")
                val nameHasPrime = containsPrimeVideoSignal("", nameNorm)
                val explicitAmazonOrVideo = nameNorm.contains("amazon prime") ||
                    nameNorm.contains("prime video") ||
                    nameNorm.contains("amazonprime") ||
                    nameNorm.contains("primevideo") ||
                    idNorm.contains("amazon") ||
                    idNorm.contains("prime video") ||
                    idNorm.contains("primevideo") ||
                    "amzn" in idWords ||
                    "amp" in idWords
                when {
                    exactName && idHasPrime && explicitAmazonOrVideo -> 165
                    exactName && idHasPrime -> 155
                    exactName -> 145
                    idHasPrime && nameHasPrime && explicitAmazonOrVideo -> 145
                    idHasPrime && nameHasPrime -> 135
                    idHasPrime -> 120
                    nameHasPrime -> 115
                    else -> 0
                }
            }
        }
    }

    if (baseScore <= 0) return 0
    return if (nameWords.any { it in kindTokens }) baseScore + 10 else baseScore
}

private fun containsNetflixSignal(idNorm: String, nameNorm: String): Boolean {
    val words = tokenWords(idNorm) + tokenWords(nameNorm)
    return "netflix" in words || "nfx" in words || idNorm.contains("netflix") || nameNorm.contains("netflix")
}

private fun containsDisneySignal(idNorm: String, nameNorm: String): Boolean {
    val words = tokenWords(idNorm) + tokenWords(nameNorm)
    return "disney" in words || "disneyplus" in words || "dnp" in words || idNorm.contains("disney") || nameNorm.contains("disney")
}

private fun containsAppleTvSignal(idNorm: String, nameNorm: String): Boolean {
    val words = tokenWords(idNorm) + tokenWords(nameNorm)
    return "apple" in words ||
        "appletv" in words ||
        "appletvplus" in words ||
        "atvp" in words ||
        "atv" in words ||
        idNorm.contains("apple tv") ||
        idNorm.contains("appletv") ||
        nameNorm.contains("apple tv") ||
        nameNorm.contains("appletv")
}

private fun containsPrimeVideoSignal(idNorm: String, nameNorm: String): Boolean {
    val words = tokenWords(idNorm) + tokenWords(nameNorm)
    return "amazon" in words ||
        "prime" in words ||
        "primevideo" in words ||
        "amazonprime" in words ||
        "amzn" in words ||
        "amp" in words ||
        idNorm.contains("amazon") ||
        idNorm.contains("prime video") ||
        idNorm.contains("primevideo") ||
        nameNorm.contains("amazon") ||
        nameNorm.contains("prime video") ||
        nameNorm.contains("primevideo")
}

private fun containsTopTodaySignal(idNorm: String, nameNorm: String): Boolean {
    val idWords = tokenWords(idNorm)
    val nameWords = tokenWords(nameNorm)
    return "top25" in idWords ||
        "top25" in nameWords ||
        idNorm.contains("top 25") ||
        nameNorm.contains("top 25") ||
        ("top" in idWords && "25" in idWords) ||
        ("top" in nameWords && "25" in nameWords) ||
        ("top" in idWords && "today" in idWords) ||
        ("top" in nameWords && "today" in nameWords)
}

private fun normalizeCatalogToken(raw: String): String =
    raw.lowercase(Locale.ROOT)
        .replace("disney+", "disney plus")
        .replace("apple tv+", "apple tv plus")
        .replace("appletv+", "appletv plus")
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()

private fun tokenWords(normalized: String): Set<String> =
    if (normalized.isEmpty()) emptySet() else normalized.split(' ').filterTo(HashSet()) { it.isNotEmpty() }

/**
 * Compact Celestial Glass horizontal row of quick-access catalogue tiles placed above Continue Watching
 * on both Movies and Series tabs.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun QuickAccessCatalogRow(
    tiles: List<QuickAccessTile>,
    focus: FocusRequester?,
    back: Pair<Int, FocusRequester>?,
    sideways: androidx.compose.foundation.gestures.BringIntoViewSpec,
    railLeft: (KeyEvent) -> Boolean,
    claim: @Composable () -> Unit,
    onFocused: () -> Unit,
    onSelect: (index: Int, tile: QuickAccessTile) -> Unit,
) {
    if (tiles.isEmpty()) return
    val target = (back?.first ?: 0).coerceIn(0, tiles.lastIndex)
    val req = back?.second ?: focus
    val rowState = rememberLazyListState(target)
    if (back != null) {
        LaunchedEffect(tiles.size, target) {
            rowState.scrollToItem(target)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides sideways,
    ) {
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(start = 8.dp, end = 50.dp, top = 8.dp, bottom = 14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .offset(x = (-8).dp)
                .testTag("vod_quick_access_row"),
        ) {
            itemsIndexed(tiles, key = { _, tile -> tile.type.name }) { index, tile ->
                if (index == target && req != null) claim()
                QuickAccessTileCard(
                    tile = tile,
                    modifier = Modifier
                        .then(if (index == target && req != null) Modifier.focusRequester(req) else Modifier)
                        .onPreviewKeyEvent { index == 0 && railLeft(it) },
                    onFocused = onFocused,
                    onClick = { onSelect(index, tile) },
                )
            }
        }
    }
}

@Composable
private fun QuickAccessTileCard(
    tile: QuickAccessTile,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val accent = Color(tile.type.accentHex)
    val shape = RoundedCornerShape(10.dp)
    val label = stringResource(tile.type.labelRes)
    FocusBox(
        onClick = onClick,
        onFocused = onFocused,
        modifier = modifier.testTag("vod_quick_access_${tile.type.testTagSuffix}"),
    ) { focused ->
        val glassBrush = Brush.horizontalGradient(
            colors = if (focused) {
                listOf(
                    accent.copy(alpha = 0.28f),
                    Color(0x5C1B2A48),
                    Color(0x46101B33),
                )
            } else {
                listOf(
                    accent.copy(alpha = 0.14f),
                    Color(0x36101A30),
                    Color(0x280B1222),
                )
            },
        )
        val borderColor = if (focused) Color.White else Color.White.copy(alpha = 0.18f)
        val borderWidth = if (focused) 2.dp else 1.dp

        Box(
            modifier = Modifier
                .graphicsLayer {
                    val s = if (focused) 1.05f else 1f
                    scaleX = s
                    scaleY = s
                }
                .width(184.dp)
                .height(52.dp)
                .clip(shape)
                .background(glassBrush)
                .border(borderWidth, borderColor, shape),
        ) {
            // Subtle coloured accent bar along the left edge.
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 6.dp, top = 9.dp, bottom = 9.dp)
                    .width(4.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent.copy(alpha = if (focused) 1f else 0.85f)),
            )
            // Subtle bottom accent shimmer when focused.
            if (focused) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(2.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color.Transparent, accent.copy(alpha = 0.85f), Color.Transparent),
                            ),
                        ),
                )
            }
            val logoRes = tile.type.logoRes
            if (logoRes != null) {
                Image(
                    painter = painterResource(logoRes),
                    contentDescription = label,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .height(28.dp)
                        .padding(start = 24.dp, end = 20.dp),
                )
            } else {
                Text(
                    text = label,
                    fontSize = 15.sp,
                    fontWeight = if (focused) FontWeight.Bold else FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 18.dp),
                )
            }
        }
    }
}

