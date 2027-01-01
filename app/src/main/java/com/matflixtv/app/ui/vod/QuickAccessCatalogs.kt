package com.matflixtv.app.ui.vod

import androidx.annotation.StringRes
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
import androidx.compose.ui.platform.testTag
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
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.StremioAccountMeta
import com.matflixtv.app.data.source.StremioAddonSummary
import com.matflixtv.app.ui.FocusBox
import java.util.Locale

/** Stable LazyColumn item key for the quick-access catalogue tiles row. */
internal const val QUICK_ACCESS_ROW_KEY = "quick_access"

/** Fixed quick-access catalogue tiles rendered above Continue Watching on Movies and Series tabs. */
enum class QuickAccessTileType(
    @StringRes val labelRes: Int,
    val accentHex: Long,
    val testTagSuffix: String,
) {
    LATEST(R.string.vod_quick_latest, 0xFF38BDF8, "latest"),
    TRENDING(R.string.vod_quick_trending, 0xFFF59E0B, "trending"),
    NETFLIX(R.string.vod_quick_netflix, 0xFFE50914, "netflix"),
    DISNEY_PLUS(R.string.vod_quick_disney_plus, 0xFF2584F4, "disney_plus"),
}

/** A resolved quick-access shortcut linked to a concrete visible Stremio catalogue. */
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

/**
 * Resolves the available quick-access catalogue tiles (Latest, Trending, Netflix, Disney+) for [kind]
 * using only locally synced Stremio providers, visible categories, counts, and cached add-on metadata.
 *
 * Performs zero network calls:
 * - Supports both authenticated Stremio accounts and direct add-on fallback configurations.
 * - Matches catalogues by add-on metadata, catalogue identifiers, content type, and display names
 *   (prioritising Matflix Premium catalogues over generic add-ons such as Cinemeta).
 * - Excludes disabled providers, disabled content kinds, skipped (`skipLibraries`), hidden, locked,
 *   or empty catalogues.
 * - Omits unavailable tiles individually; returns an empty list when none are available so the row hides.
 */
fun resolveQuickAccessTiles(
    kind: Kind,
    providers: List<ProviderEntity>,
    activeProviderId: Long?,
    categoriesByProvider: Map<Long, List<Pair<CategoryEntity, Int>>>,
    metaByProvider: Map<Long, StremioAccountMeta> = emptyMap(),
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
        val parsed: ParsedStremioCatalogKey?,
        val addonSummary: StremioAddonSummary?,
        val isMatflixPremiumAddon: Boolean,
        val catalogNameClean: String,
        val addonNameClean: String,
    )

    val allCandidates = ArrayList<Candidate>()
    for (provider in eligibleProviders) {
        val skip = provider.skipLibraries.split(',').filter { it.isNotEmpty() }.toSet()
        val meta = metaByProvider[provider.id]
        val addonById = meta?.addons.orEmpty().associateBy { it.id.lowercase(Locale.ROOT) }
        val accountIsMatflix = meta?.autoLinked == true ||
            MatflixConfig.isMatflixStremioEmail(meta?.verifiedIdentity ?: meta?.email ?: provider.username)
        val cats = categoriesByProvider[provider.id].orEmpty()

        // Detect add-ons on this provider that expose Matflix Premium streaming catalogue signatures
        // (e.g. Netflix/Disney+ catalogues) even if the add-on's display name is customised.
        val addonsWithStreamingCatalogs = HashSet<String>()
        for ((cat, _) in cats) {
            val parsed = parseStremioCatalogKey(cat.remoteId) ?: continue
            val idLow = parsed.catalogId.lowercase(Locale.ROOT)
            val nameLow = cat.name.lowercase(Locale.ROOT)
            if (containsNetflixSignal(idLow, nameLow) || containsDisneySignal(idLow, nameLow)) {
                addonsWithStreamingCatalogs += parsed.addonId.lowercase(Locale.ROOT)
            }
        }

        for ((cat, count) in cats) {
            if (cat.kind != kind) continue
            if (cat.hidden || cat.locked) continue
            if (count <= 0) continue
            if (cat.remoteId in skip) continue

            val parsed = parseStremioCatalogKey(cat.remoteId)
            // Enforce strict content-type alignment when encoded in remoteId.
            if (parsed != null && parsed.type != expectedStremioType) continue

            val addonIdLow = parsed?.addonId?.lowercase(Locale.ROOT).orEmpty()
            val summary = addonById[addonIdLow]
            val rawName = cat.name.trim()
            val catalogNamePart = rawName.substringBefore(" · ").trim()
            val addonNamePart = rawName.substringAfter(" · ", "").trim().ifEmpty { summary?.name.orEmpty() }
            val isPremium = isMatflixPremiumAddonSignal(
                addonId = addonIdLow,
                addonName = addonNamePart,
                summary = summary,
                accountIsMatflix = accountIsMatflix,
                hasStreamingCatalogs = addonIdLow in addonsWithStreamingCatalogs,
            )

            allCandidates += Candidate(
                provider = provider,
                category = cat,
                count = count,
                parsed = parsed,
                addonSummary = summary,
                isMatflixPremiumAddon = isPremium,
                catalogNameClean = catalogNamePart,
                addonNameClean = addonNamePart,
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
                catalogId = candidate.parsed?.catalogId.orEmpty(),
                catalogName = candidate.catalogNameClean,
                fullName = candidate.category.name,
                addonId = candidate.parsed?.addonId.orEmpty(),
                isMatflixPremiumAddon = candidate.isMatflixPremiumAddon,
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

internal fun isMatflixPremiumAddonSignal(
    addonId: String,
    addonName: String,
    summary: StremioAddonSummary?,
    accountIsMatflix: Boolean,
    hasStreamingCatalogs: Boolean,
): Boolean {
    val combined = listOf(addonId, addonName, summary?.id.orEmpty(), summary?.name.orEmpty())
        .joinToString(" ")
        .lowercase(Locale.ROOT)
    if (combined.contains("matflix")) return true
    if (combined.contains("premium") && !combined.contains("cinemeta")) return true
    val isGenericCinemeta = addonId.contains("cinemeta") || addonName.lowercase(Locale.ROOT).contains("cinemeta")
    if (!isGenericCinemeta && hasStreamingCatalogs) return true
    if (!isGenericCinemeta && accountIsMatflix && (combined.contains("catalog") || combined.contains("streaming") || combined.contains("aiolist") || combined.contains("trakt") || combined.contains("tmdb") || combined.contains("cyberflix"))) {
        return true
    }
    return false
}

internal fun scoreQuickAccessMatch(
    tileType: QuickAccessTileType,
    kind: Kind,
    catalogId: String,
    catalogName: String,
    fullName: String,
    addonId: String,
    isMatflixPremiumAddon: Boolean,
): Int {
    val idNorm = normalizeCatalogToken(catalogId)
    val nameNorm = normalizeCatalogToken(catalogName)
    val fullNorm = normalizeCatalogToken(fullName)
    val idWords = tokenWords(idNorm)
    val nameWords = tokenWords(nameNorm)
    val kindTokens = if (kind == Kind.MOVIE) setOf("movie", "movies", "film", "films") else setOf("series", "show", "shows", "tv")
    val oppositeKindTokens = if (kind == Kind.MOVIE) setOf("series", "tvshow", "tvshows") else setOf("movie", "movies", "film", "films")

    // Reject if the catalogue name explicitly belongs to the opposite content type.
    if (nameWords.any { it in oppositeKindTokens } && nameWords.none { it in kindTokens }) return 0

    val baseScore = when (tileType) {
        QuickAccessTileType.LATEST -> {
            // Avoid accidentally matching Netflix/Disney+/Trending catalogues as Latest.
            if (containsNetflixSignal(idNorm, nameNorm) || containsDisneySignal(idNorm, nameNorm) || "trending" in idWords || "trending" in nameWords) {
                0
            } else {
                val exactName = nameNorm == "latest" ||
                    nameNorm == (if (kind == Kind.MOVIE) "latest movies" else "latest series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "latest films" else "latest tv series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "latest tv shows" else "latest shows")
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
            if (containsNetflixSignal(idNorm, nameNorm) || containsDisneySignal(idNorm, nameNorm)) {
                0
            } else {
                val exactName = nameNorm == "trending" ||
                    nameNorm == (if (kind == Kind.MOVIE) "trending movies" else "trending series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "trending films" else "trending tv series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "trending now" else "trending shows")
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

        QuickAccessTileType.NETFLIX -> {
            if (containsDisneySignal(idNorm, nameNorm)) {
                0
            } else {
                val exactName = nameNorm == "netflix" ||
                    nameNorm == (if (kind == Kind.MOVIE) "netflix movies" else "netflix series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "netflix films" else "netflix shows") ||
                    nameNorm == (if (kind == Kind.MOVIE) "netflix originals" else "netflix tv")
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
            if (containsNetflixSignal(idNorm, nameNorm)) {
                0
            } else {
                val exactName = nameNorm == "disney" ||
                    nameNorm == "disney plus" ||
                    nameNorm == "disneyplus" ||
                    nameNorm == (if (kind == Kind.MOVIE) "disney movies" else "disney series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "disney plus movies" else "disney plus series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "disneyplus movies" else "disneyplus series") ||
                    nameNorm == (if (kind == Kind.MOVIE) "disney films" else "disney shows")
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
    }

    if (baseScore <= 0) return 0

    var total = baseScore
    // Strongly prefer Matflix Premium add-on catalogues over generic add-ons like Cinemeta.
    if (isMatflixPremiumAddon) total += 200
    if (addonId.lowercase(Locale.ROOT).contains("cinemeta")) total -= 60
    if (nameWords.any { it in kindTokens }) total += 10
    if (fullNorm.contains("matflix")) total += 40
    return total
}

private fun containsNetflixSignal(idNorm: String, nameNorm: String): Boolean {
    val words = tokenWords(idNorm) + tokenWords(nameNorm)
    return "netflix" in words || "nfx" in words || idNorm.contains("netflix") || nameNorm.contains("netflix")
}

private fun containsDisneySignal(idNorm: String, nameNorm: String): Boolean {
    val words = tokenWords(idNorm) + tokenWords(nameNorm)
    return "disney" in words || "disneyplus" in words || "dnp" in words || idNorm.contains("disney") || nameNorm.contains("disney")
}

private fun normalizeCatalogToken(raw: String): String =
    raw.lowercase(Locale.ROOT)
        .replace("disney+", "disney plus")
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
            contentPadding = PaddingValues(start = 8.dp, end = 50.dp, top = 4.dp, bottom = 14.dp),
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
                .height(50.dp)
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
            Text(
                text = stringResource(tile.type.labelRes),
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
