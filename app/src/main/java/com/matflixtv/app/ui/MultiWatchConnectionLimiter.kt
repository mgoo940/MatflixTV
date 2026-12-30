package com.matflixtv.app.ui

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.subscription.CachedSubscription
import com.matflixtv.app.data.subscription.normalizeSubscriptionServerKey
import com.matflixtv.app.player.StreamProblem
import com.matflixtv.app.recording.RecordingEntity

/**
 * UI alert payload displayed when adding or starting a Multi-Watch stream would exceed
 * (or was explicitly rejected for exceeding) the subscription's simultaneous connection limit.
 */
data class ConnectionLimitAlert(
    /** Subscription limit when locally known (> 0), or null if confirmed only by the provider at playback time. */
    val maxConnections: Int?,
    /** Simultaneous connections required for the requested combination (including existing streams + candidate). */
    val requiredConnections: Int,
    /** Normalized subscription account key for deduplication and diagnostics. */
    val accountKey: String? = null,
    /** True when triggered by an explicit provider-side connection-limit response rather than local pre-check. */
    val confirmedByProvider: Boolean = false,
)

/** Result of evaluating whether [MultiTile] can be added to Multi-Watch under cached subscription limits. */
sealed interface MultiWatchLimitDecision {
    data object Allowed : MultiWatchLimitDecision
    data class Blocked(
        val maxConnections: Int,
        val requiredConnections: Int,
        val accountKey: String,
    ) : MultiWatchLimitDecision
}

private val LOCAL_OR_EXEMPT_SCHEMES = listOf("file://", "content://", "smb://", "asset://")

private fun isExemptStreamUrl(streamUrl: String?): Boolean {
    val u = streamUrl?.trim().orEmpty()
    if (u.isEmpty()) return false
    if (u.startsWith(STREMIO_PLAY, ignoreCase = true)) return true
    return LOCAL_OR_EXEMPT_SCHEMES.any { u.startsWith(it, ignoreCase = true) }
}

/**
 * Returns the canonical subscription connection pool key for [provider] and optional [streamUrl],
 * or `null` if the stream does not consume an IPTV subscription connection (Stremio, Plex, Jellyfin,
 * Emby, SMB, trailers, local recording files).
 *
 * Duplicate Xtream playlist records pointing to the same subscriber account (same normalized server +
 * trimmed username, or same username on Matflix TV servers) resolve to the SAME key so duplicate
 * playlists cannot circumvent connection limits, while distinct IPTV accounts resolve independently.
 */
internal fun subscriptionAccountKey(
    provider: ProviderEntity?,
    streamUrl: String? = null,
): String? {
    if (isExemptStreamUrl(streamUrl)) return null
    val p = provider ?: return null
    if (p.type.mediaServer) return null
    return when (p.type) {
        ProviderType.XTREAM -> {
            val user = p.username?.trim()?.takeIf { it.isNotEmpty() }
            if (user == null) {
                "provider:${p.id}"
            } else if (MatflixConfig.isMatflixServer(p.url)) {
                "xtream:matflix:$user"
            } else {
                val server = normalizeSubscriptionServerKey(p.url) ?: p.url.trim().lowercase()
                "xtream:$server:$user"
            }
        }
        ProviderType.M3U,
        ProviderType.DISPATCHARR,
        ProviderType.STALKER,
        -> "provider:${p.id}"
        ProviderType.PLEX,
        ProviderType.JELLYFIN,
        ProviderType.STREMIO,
        ProviderType.EMBY,
        ProviderType.SMB,
        -> null
    }
}

/**
 * Resolves the effective subscription account key for a [MultiTile], inspecting the actual selected
 * playback source for merged VOD titles ([MultiTile.Vod.sourceProviderId] / [MultiTile.Vod.sourceItem])
 * and excluding Stremio/media-server/local streams.
 */
internal fun tileSubscriptionAccountKey(
    tile: MultiTile,
    providersById: Map<Long, ProviderEntity>,
): String? = when (tile) {
    is MultiTile.Live -> subscriptionAccountKey(providersById[tile.channel.providerId], tile.channel.streamUrl)
    is MultiTile.Vod -> {
        if (tile.isStremio) null
        else {
            val effectiveProviderId = tile.sourceProviderId ?: tile.sourceItem?.providerId ?: tile.item.providerId
            subscriptionAccountKey(providersById[effectiveProviderId], tile.streamUrl)
        }
    }
}

/**
 * Resolves the maximum simultaneous connections for [accountKey] strictly from locally cached data:
 * prefers the freshest positive [CachedSubscription.maxConnections] across matching provider rows,
 * then falls back to positive [ProviderEntity.maxConnections].
 *
 * Returns `null` when unknown — never assumes `1`, never assumes unlimited, and never uses
 * [CachedSubscription.activeConnections] as an authoritative live stream count.
 */
internal fun resolveAccountMaxConnections(
    accountKey: String,
    providers: List<ProviderEntity>,
    cachedSubscriptions: Map<Long, CachedSubscription>,
): Int? {
    val matchingProviders = providers.filter { subscriptionAccountKey(it) == accountKey }
    if (matchingProviders.isEmpty()) return null
    val cachedBest = matchingProviders
        .mapNotNull { p -> cachedSubscriptions[p.id]?.takeIf { (it.maxConnections ?: 0) > 0 } }
        .maxByOrNull { it.lastCheckedAtMs }
        ?.maxConnections
    if (cachedBest != null && cachedBest > 0) return cachedBest
    return matchingProviders
        .mapNotNull { it.maxConnections?.takeIf { n -> n > 0 } }
        .minOrNull()
}

/**
 * Evaluates whether adding [candidate] to [currentTiles] stays within the account's cached
 * simultaneous connection limit.
 *
 * Accounting rules:
 * - Already-present tile (`candidate.tileKey in currentTiles`) is always Allowed (no new connection).
 * - Exempt streams (Stremio, Plex, Jellyfin, Emby, SMB, local files) are always Allowed.
 * - When `currentTiles.size >= maxTiles`, the evicted tile (`currentTiles.last()`) is excluded from
 *   the active count because it is released before the replacement stream opens.
 * - Active local recordings (`serverId == null`) on the same subscription account ARE counted.
 * - Active main-player playback on the same account is counted ONLY when [willReleaseMainPlayback] is
 *   `false` (entering Multi-Watch calls `player.toBackground()`, releasing the main stream, so it is
 *   never double-counted).
 * - Unknown limits (`maxConnections == null`) are Allowed locally and never assumed to be `1`.
 */
internal fun evaluateMultiWatchAddition(
    currentTiles: List<MultiTile>,
    candidate: MultiTile,
    providers: List<ProviderEntity>,
    cachedSubscriptions: Map<Long, CachedSubscription>,
    runningRecordings: Collection<RecordingEntity> = emptyList(),
    activeMainPlaybackAccountKey: String? = null,
    willReleaseMainPlayback: Boolean = true,
    maxTiles: Int = MULTI_MAX,
): MultiWatchLimitDecision {
    if (currentTiles.any { it.tileKey == candidate.tileKey }) {
        return MultiWatchLimitDecision.Allowed
    }
    val providersById = providers.associateBy { it.id }
    val accountKey = tileSubscriptionAccountKey(candidate, providersById)
        ?: return MultiWatchLimitDecision.Allowed

    val maxConnections = resolveAccountMaxConnections(accountKey, providers, cachedSubscriptions)
        ?: return MultiWatchLimitDecision.Allowed

    val retainedTiles = if (currentTiles.size >= maxTiles) currentTiles.dropLast(1) else currentTiles
    val tileConnections = retainedTiles.count { tileSubscriptionAccountKey(it, providersById) == accountKey }
    val localRecordingConnections = runningRecordings.count { rec ->
        rec.serverId == null && subscriptionAccountKey(providersById[rec.providerId]) == accountKey
    }
    val mainPlaybackConnection = if (!willReleaseMainPlayback && activeMainPlaybackAccountKey == accountKey) 1 else 0
    val required = tileConnections + localRecordingConnections + mainPlaybackConnection + 1

    return if (required > maxConnections) {
        MultiWatchLimitDecision.Blocked(
            maxConnections = maxConnections,
            requiredConnections = required,
            accountKey = accountKey,
        )
    } else {
        MultiWatchLimitDecision.Allowed
    }
}

/**
 * Counts how many active Matflix TV connections currently target [accountKey] (across active Multi-Watch
 * tiles and active local recordings), used when reporting an explicit provider-confirmed limit error.
 */
internal fun countActiveConnectionsForAccount(
    accountKey: String,
    tiles: List<MultiTile>,
    providers: List<ProviderEntity>,
    runningRecordings: Collection<RecordingEntity> = emptyList(),
): Int {
    val providersById = providers.associateBy { it.id }
    val tileCount = tiles.count { tileSubscriptionAccountKey(it, providersById) == accountKey }
    val recCount = runningRecordings.count { rec ->
        rec.serverId == null && subscriptionAccountKey(providersById[rec.providerId]) == accountKey
    }
    return tileCount + recCount
}

private val EXPLICIT_CONNECTION_LIMIT_MARKERS = listOf(
    "max_connections",
    "max connections",
    "maximum connections",
    "connection limit",
    "connections limit",
    "too many connections",
    "concurrent connections",
    "simultaneous connections",
    "user_max_connections",
    "max_active_connections",
    "active_connections_limit",
    "connection_limit_reached",
    "limit_connections",
)

/**
 * Returns true ONLY when the IPTV provider explicitly confirms a simultaneous connection limit error
 * (HTTP 429 Too Many Requests, or explicit connection-limit error body/header/message).
 *
 * Generic HTTP 401/403/404/500/502/503 responses, expired subscriptions, invalid credentials,
 * timeouts, and DNS/socket failures strictly return `false`.
 */
@OptIn(UnstableApi::class)
internal fun isExplicitProviderConnectionLimitError(error: PlaybackException): Boolean {
    var cursor: Throwable? = error
    var depth = 0
    while (cursor != null && depth < 10) {
        when (cursor) {
            is HttpDataSource.InvalidResponseCodeException -> {
                if (cursor.responseCode == 429) return true
                val bodyText = runCatching {
                    if (cursor.responseBody.isNotEmpty()) String(cursor.responseBody, Charsets.UTF_8) else ""
                }.getOrDefault("")
                if (containsExplicitConnectionLimitMarker(bodyText)) return true
                if (containsExplicitConnectionLimitMarker(cursor.responseMessage)) return true
                val headerMatch = cursor.headerFields.entries.any { (k, values) ->
                    containsExplicitConnectionLimitMarker(k) || values.any { containsExplicitConnectionLimitMarker(it) }
                }
                if (headerMatch) return true
            }
            is StreamProblem -> {
                if (containsExplicitConnectionLimitMarker(cursor.message)) return true
            }
        }
        cursor = cursor.cause
        depth++
    }
    return false
}

internal fun containsExplicitConnectionLimitMarker(text: String?): Boolean {
    val normalized = text?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    return EXPLICIT_CONNECTION_LIMIT_MARKERS.any { marker -> normalized.contains(marker) }
}
