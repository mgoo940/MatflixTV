package com.matflixtv.app.ui.vod

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.matflixtv.app.data.addons.BetterPostersRepository
import com.matflixtv.app.data.addons.VodPosterFallbackRepository
import com.matflixtv.app.data.search.normalizePosterUrl

/** Provides [BetterPostersRepository] to movie/series poster composables across the app. */
val LocalBetterPosters = compositionLocalOf<BetterPostersRepository?> { null }

/** Provides [VodPosterFallbackRepository] for Stremio, merged source, Cinemeta, and TMDB poster fallback. */
val LocalVodPosterFallback = compositionLocalOf<VodPosterFallbackRepository?> { null }

/**
 * Pure priority ordering helper for poster artwork candidates:
 * - When [betterPostersPreferred] is true: BetterPosters → direct (primary + merged alternatives) → metadata/TMDB fallback
 * - When [betterPostersPreferred] is false: direct (primary + merged alternatives) → metadata/TMDB fallback
 */
internal fun buildPosterCandidateQueue(
    betterPostersPreferred: Boolean,
    betterPostersUrl: String?,
    directCandidates: List<String>,
    fallbackUrl: String?,
    failedUrls: Set<String> = emptySet(),
): List<String> {
    val ordered = LinkedHashSet<String>()
    fun addIfUsable(raw: String?) {
        val clean = normalizePosterUrl(raw) ?: return
        if (clean !in failedUrls) ordered += clean
    }
    if (betterPostersPreferred) addIfUsable(betterPostersUrl)
    directCandidates.forEach(::addIfUsable)
    addIfUsable(fallbackUrl)
    return ordered.toList()
}

/**
 * Renders a movie or series poster following the full fallback priority chain:
 * - When BetterPosters is active (`BETTER_POSTERS_FIRST` and detected):
 *   1. BetterPosters artwork
 *   2. Original playlist / Stremio catalogue poster ([VodItem.poster])
 *   3. Alternative merged source posters
 *   4. Cinemeta / Stremio metadata add-on poster
 *   5. TMDB poster artwork (when enabled)
 *   6. Existing title placeholder card behind this composable
 * - When BetterPosters is NOT active (`PLAYLIST_FIRST` or unavailable):
 *   1. Original playlist / Stremio catalogue poster ([VodItem.poster])
 *   2. Alternative merged source posters
 *   3. Cinemeta / Stremio metadata add-on poster
 *   4. TMDB poster artwork (when enabled)
 *   5. Existing title placeholder card behind this composable
 *
 * Decodes images at the TV card's pixel dimensions via Coil `.size(w, h)` and resolves
 * metadata/TMDB fallbacks asynchronously only for visible cards whose direct posters are
 * missing, invalid, or failed to load.
 */
@Composable
fun VodPosterImage(
    item: VodItem,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val bpRepo = LocalBetterPosters.current
    val fallbackRepo = LocalVodPosterFallback.current
    val context = LocalContext.current
    val bpState = bpRepo?.state?.collectAsState()?.value
    val bpActive = bpState?.active == true
    val lookupKey = remember(
        item.providerId,
        item.kind,
        item.remoteId,
        item.name,
        item.year,
        item.poster,
        bpActive,
        bpState?.configFingerprint,
        bpState?.generation,
    ) {
        "${item.providerId}|${item.kind.name}|${item.remoteId}|${item.name}|${item.year}|${item.poster}|$bpActive|${bpState?.configFingerprint}|${bpState?.generation}"
    }

    var failedUrls by remember(lookupKey) { mutableStateOf<Set<String>>(emptySet()) }
    var fallbackAttempts by remember(lookupKey) { mutableStateOf(0) }
    var bpUrl by remember(lookupKey) {
        mutableStateOf(
            if (bpActive) bpRepo?.cachedPoster(item.kind, item.remoteId, item.name, item.year) else null,
        )
    }
    var bpResolved by remember(lookupKey) { mutableStateOf(!bpActive || bpUrl != null) }
    var fallbackUrl by remember(lookupKey) {
        mutableStateOf(fallbackRepo?.cachedFallbackPoster(item))
    }

    val directCandidates = remember(lookupKey, failedUrls) {
        val raw = fallbackRepo?.directCandidates(item) ?: listOfNotNull(normalizePosterUrl(item.poster))
        raw.filterNot { it in failedUrls || fallbackRepo?.isImageFailed(it) == true }
    }

    LaunchedEffect(lookupKey) {
        if (!bpActive || bpRepo == null) {
            bpUrl = null
            bpResolved = true
            return@LaunchedEffect
        }
        if (bpUrl != null) {
            bpResolved = true
            return@LaunchedEffect
        }
        bpUrl = bpRepo.resolvePoster(item.kind, item.remoteId, item.name, item.year)
        bpResolved = true
    }

    val activeBpUrl = bpUrl?.takeIf { bpActive && it !in failedUrls }
    val needFallback = fallbackRepo != null &&
        fallbackAttempts < MAX_FALLBACK_ATTEMPTS &&
        directCandidates.isEmpty() &&
        (activeBpUrl == null && bpResolved) &&
        (fallbackUrl == null || fallbackUrl in failedUrls)

    LaunchedEffect(lookupKey, needFallback, failedUrls.size) {
        if (!needFallback) return@LaunchedEffect
        fallbackAttempts++
        val resolved = fallbackRepo?.resolveFallbackPoster(item)
        if (resolved != null && resolved !in failedUrls) {
            fallbackUrl = resolved
        }
    }

    val baseUrl = remember(directCandidates, fallbackUrl, failedUrls) {
        directCandidates.firstOrNull { it !in failedUrls }
            ?: fallbackUrl?.takeIf { it !in failedUrls }
    }

    BoxWithConstraints(modifier) {
        val targetW = if (constraints.hasBoundedWidth) constraints.maxWidth.coerceIn(MIN_POSTER_W_PX, MAX_POSTER_W_PX) else DEFAULT_POSTER_W_PX
        val targetH = if (constraints.hasBoundedHeight) constraints.maxHeight.coerceIn(MIN_POSTER_H_PX, MAX_POSTER_H_PX) else DEFAULT_POSTER_H_PX

        if (baseUrl != null) {
            val baseRequest = remember(baseUrl, targetW, targetH) {
                ImageRequest.Builder(context)
                    .data(baseUrl)
                    .size(targetW, targetH)
                    .build()
            }
            AsyncImage(
                model = baseRequest,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onError = {
                    failedUrls = failedUrls + baseUrl
                    fallbackRepo?.markImageFailed(baseUrl)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (activeBpUrl != null && activeBpUrl != baseUrl) {
            val bpRequest = remember(activeBpUrl, targetW, targetH) {
                ImageRequest.Builder(context)
                    .data(activeBpUrl)
                    .size(targetW, targetH)
                    .build()
            }
            AsyncImage(
                model = bpRequest,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onError = {
                    failedUrls = failedUrls + activeBpUrl
                    bpRepo?.markImageFailed(activeBpUrl)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Resolves the preferred poster URL for a movie/series when a hero or detail view has no landscape backdrop
 * ([enabled] should be false whenever a backdrop URL is already available).
 */
@Composable
fun rememberPreferredPoster(item: VodItem?, enabled: Boolean = true): String? {
    if (item == null) return null
    val bpRepo = LocalBetterPosters.current
    val fallbackRepo = LocalVodPosterFallback.current
    if (!enabled) return normalizePosterUrl(item.poster) ?: item.poster
    val bpState = bpRepo?.state?.collectAsState()?.value
    val bpActive = bpState?.active == true
    val lookupKey = remember(
        item.providerId,
        item.kind,
        item.remoteId,
        item.name,
        item.year,
        item.poster,
        bpActive,
        bpState?.configFingerprint,
        bpState?.generation,
    ) {
        "${item.providerId}|${item.kind.name}|${item.remoteId}|${item.name}|${item.year}|${item.poster}|$bpActive|${bpState?.configFingerprint}|${bpState?.generation}"
    }
    var resolvedBp by remember(lookupKey) {
        mutableStateOf(
            if (bpActive) bpRepo?.cachedPoster(item.kind, item.remoteId, item.name, item.year) else null,
        )
    }
    val direct = remember(lookupKey) {
        fallbackRepo?.directCandidates(item)?.firstOrNull() ?: normalizePosterUrl(item.poster)
    }
    var resolvedFallback by remember(lookupKey) {
        mutableStateOf(fallbackRepo?.cachedFallbackPoster(item))
    }
    LaunchedEffect(lookupKey) {
        if (bpActive && bpRepo != null && resolvedBp == null) {
            resolvedBp = bpRepo.resolvePoster(item.kind, item.remoteId, item.name, item.year)
        }
        if (direct == null && resolvedBp == null && resolvedFallback == null && fallbackRepo != null) {
            resolvedFallback = fallbackRepo.resolveFallbackPoster(item)
        }
    }
    return resolvedBp?.takeIf { bpActive } ?: direct ?: resolvedFallback
}

/**
 * Renders hero/backdrop artwork preferring [primaryUrl] (landscape backdrop or resolved BetterPosters URL)
 * layered over [fallbackUrl] (original playlist artwork) so fallback art remains visible on load error.
 * When [markBetterPostersFailure] is true, failed primary URLs are invalidated in [LocalBetterPosters].
 */
@Composable
fun VodArtImage(
    primaryUrl: String?,
    fallbackUrl: String? = null,
    contentDescription: String? = null,
    markBetterPostersFailure: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val repo = LocalBetterPosters.current
    val fallbackRepo = LocalVodPosterFallback.current
    var primaryFailed by remember(primaryUrl) { mutableStateOf(false) }
    val cleanFallback = normalizePosterUrl(fallbackUrl)
    val cleanPrimary = normalizePosterUrl(primaryUrl)?.takeIf { !primaryFailed }
    Box(modifier) {
        if (cleanFallback != null && (cleanPrimary == null || cleanFallback != cleanPrimary)) {
            AsyncImage(
                model = cleanFallback,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onError = { fallbackRepo?.markImageFailed(cleanFallback) },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (cleanPrimary != null) {
            AsyncImage(
                model = cleanPrimary,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onError = {
                    primaryFailed = true
                    if (markBetterPostersFailure) repo?.markImageFailed(cleanPrimary)
                    else fallbackRepo?.markImageFailed(cleanPrimary)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private const val MIN_POSTER_W_PX = 96
private const val MAX_POSTER_W_PX = 540
private const val DEFAULT_POSTER_W_PX = 240
private const val MIN_POSTER_H_PX = 144
private const val MAX_POSTER_H_PX = 810
private const val DEFAULT_POSTER_H_PX = 360
private const val MAX_FALLBACK_ATTEMPTS = 3
