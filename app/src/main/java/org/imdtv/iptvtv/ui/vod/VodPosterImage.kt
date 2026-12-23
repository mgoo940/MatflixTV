package org.imdtv.iptvtv.ui.vod

import androidx.compose.foundation.layout.Box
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
import coil.compose.AsyncImage
import org.imdtv.iptvtv.data.addons.BetterPostersRepository

/** Provides [BetterPostersRepository] to movie/series poster composables across the app. */
val LocalBetterPosters = compositionLocalOf<BetterPostersRepository?> { null }

/**
 * Renders a movie or series poster following the priority:
 * 1. BetterPosters artwork (when connected, installed, and Poster Source = BetterPosters First)
 * 2. Original IPTV playlist artwork ([VodItem.poster])
 * 3. Existing placeholder card behind this composable
 *
 * Original playlist artwork is layered underneath so it appears immediately while BetterPosters
 * resolves or downloads, and remains visible on any network, timeout, HTTP, or decode error.
 */
@Composable
fun VodPosterImage(
    item: VodItem,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val repo = LocalBetterPosters.current
    if (repo == null) {
        if (item.poster != null) {
            AsyncImage(item.poster, contentDescription, contentScale = ContentScale.Crop, modifier = modifier)
        }
        return
    }
    val bpState by repo.state.collectAsState()
    val lookupKey = remember(item.kind, item.remoteId, item.name, item.year, bpState.active, bpState.configFingerprint, bpState.generation) {
        "${item.kind.name}|${item.remoteId}|${item.name}|${item.year}|${bpState.active}|${bpState.configFingerprint}|${bpState.generation}"
    }
    var resolvedUrl by remember(lookupKey) {
        mutableStateOf(
            if (bpState.active) repo.cachedPoster(item.kind, item.remoteId, item.name, item.year) else null,
        )
    }
    var bpFailed by remember(resolvedUrl) { mutableStateOf(false) }

    LaunchedEffect(lookupKey) {
        if (!bpState.active) {
            resolvedUrl = null
            return@LaunchedEffect
        }
        if (resolvedUrl != null) return@LaunchedEffect
        resolvedUrl = repo.resolvePoster(item.kind, item.remoteId, item.name, item.year)
    }

    Box(modifier) {
        if (item.poster != null) {
            AsyncImage(
                model = item.poster,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        val bpUrl = resolvedUrl?.takeIf { !bpFailed && bpState.active && it != item.poster }
        if (bpUrl != null) {
            AsyncImage(
                model = bpUrl,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                onError = {
                    bpFailed = true
                    repo.markImageFailed(bpUrl)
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
    val repo = LocalBetterPosters.current ?: return item.poster
    if (!enabled) return item.poster
    val bpState by repo.state.collectAsState()
    val lookupKey = remember(item.kind, item.remoteId, item.name, item.year, bpState.active, bpState.configFingerprint, bpState.generation) {
        "${item.kind.name}|${item.remoteId}|${item.name}|${item.year}|${bpState.active}|${bpState.configFingerprint}|${bpState.generation}"
    }
    var resolvedUrl by remember(lookupKey) {
        mutableStateOf(
            if (bpState.active) repo.cachedPoster(item.kind, item.remoteId, item.name, item.year) else null,
        )
    }
    LaunchedEffect(lookupKey) {
        if (!bpState.active) {
            resolvedUrl = null
            return@LaunchedEffect
        }
        if (resolvedUrl != null) return@LaunchedEffect
        resolvedUrl = repo.resolvePoster(item.kind, item.remoteId, item.name, item.year)
    }
    return resolvedUrl?.takeIf { bpState.active } ?: item.poster
}
