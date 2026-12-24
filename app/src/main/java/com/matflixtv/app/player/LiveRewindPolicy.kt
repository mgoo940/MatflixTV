package com.matflixtv.app.player

import com.matflixtv.app.data.settings.LiveRewindSource

/** Effective live-pause/rewind strategy for a live channel. */
enum class LiveRewindMode {
    /** Master Live Pause & Rewind is Off (timeshiftMinutes == 0). */
    OFF,
    /** Use provider catch-up streams on demand without writing a duplicate local timeshift buffer. */
    PROVIDER_CATCHUP,
    /** Use the local (internal/USB/SMB) rolling timeshift buffer. */
    LOCAL_BUFFER,
}

/**
 * Decides how live pause and rewind operates for the current channel.
 *
 * - Respects master Live Pause & Rewind Off (`timeshiftMinutes <= 0`).
 * - Under [LiveRewindSource.AUTOMATIC], prioritises provider catch-up whenever global catch-up is
 *   enabled, the channel supports catch-up, and provider catch-up has not already failed for this
 *   channel in the current session.
 * - Falls back to [LiveRewindMode.LOCAL_BUFFER] for channels without catch-up, when the user chose
 *   [LiveRewindSource.LOCAL_BUFFER_ONLY], or after a provider catch-up failure on this channel.
 */
fun resolveLiveRewindMode(
    timeshiftMinutes: Int,
    source: LiveRewindSource,
    channelSupportsCatchUp: Boolean,
    catchUpEnabledGlobally: Boolean,
    catchUpFailedForChannel: Boolean,
    is4kLiveChannel: Boolean = false,
): LiveRewindMode {
    if (timeshiftMinutes <= 0) return LiveRewindMode.OFF
    if (source == LiveRewindSource.AUTOMATIC &&
        catchUpEnabledGlobally &&
        channelSupportsCatchUp &&
        !catchUpFailedForChannel
    ) {
        return LiveRewindMode.PROVIDER_CATCHUP
    }
    if (is4kLiveChannel) return LiveRewindMode.OFF
    return LiveRewindMode.LOCAL_BUFFER
}

/**
 * Whether rewinding past the start of a local buffer (or with no local buffer available) may
 * automatically switch to provider catch-up.
 *
 * - Disabled when master Live Pause & Rewind is Off (`timeshiftMinutes <= 0`).
 * - Disabled when global catch-up is Off or the user chose [LiveRewindSource.LOCAL_BUFFER_ONLY].
 */
fun shouldAutoSwitchToCatchUpOnRewindPastStart(
    timeshiftMinutes: Int,
    catchUpEnabledGlobally: Boolean,
    source: LiveRewindSource,
): Boolean = timeshiftMinutes > 0 && catchUpEnabledGlobally && source == LiveRewindSource.AUTOMATIC

/**
 * Timestamp granularity of the provider's catch-up archive URLs:
 * - Xtream (`/timeshift/` / `timeshift.php`, including M3U `xc`) uses minute-level timestamps (`60_000L`).
 * - Other M3U catch-up formats (`flussonic`, `shift`, `append`, `default`) use second-level timestamps (`1_000L`).
 */
fun catchUpGranularityMs(isXtreamCatchUp: Boolean): Long = if (isXtreamCatchUp) 60_000L else 1_000L

/** Provider catch-up hooks attached to a live channel by [com.matflixtv.app.ui.live.LiveViewModel]. */
class CatchUpRewindConfig(
    val channelId: Long,
    val windowMs: Long,
    val granularityMs: Long = 60_000L,
    val parentalEnabled: () -> Boolean = { false },
    val allowPlayback: suspend (targetMs: Long) -> Boolean = { true },
    val onParentalDenied: () -> Unit = {},
    val resolveUrls: suspend (startMs: Long, stopMs: Long) -> List<String>,
    val onFailed: () -> Unit,
)

/** Target computed for a provider catch-up live rewind/fast-forward operation. */
sealed interface CatchUpSeekTarget {
    data object ToLive : CatchUpSeekTarget
    data class AtTime(val targetMs: Long, val behindMs: Long) : CatchUpSeekTarget
}

/**
 * Computes the clamped wall-clock timestamp for a provider catch-up rewind/FF request.
 * Seeking forward into [liveEdgeMarginMs] of [nowMs] returns [CatchUpSeekTarget.ToLive].
 * Seeking backward is clamped to `[nowMs - windowMs, nowMs - minCatchUpBehindMs]`.
 */
internal fun computeCatchUpSeekTarget(
    nowMs: Long,
    currentPlayheadMs: Long,
    deltaMs: Long,
    windowMs: Long,
    liveEdgeMarginMs: Long = 10_000L,
    minCatchUpBehindMs: Long = 15_000L,
): CatchUpSeekTarget {
    val safeWindow = windowMs.coerceAtLeast(minCatchUpBehindMs)
    val raw = currentPlayheadMs + deltaMs
    if (deltaMs >= 0L && raw >= nowMs - liveEdgeMarginMs) {
        return CatchUpSeekTarget.ToLive
    }
    val oldest = nowMs - safeWindow
    val newest = nowMs - minCatchUpBehindMs
    val target = raw.coerceIn(oldest, newest)
    return CatchUpSeekTarget.AtTime(targetMs = target, behindMs = (nowMs - target).coerceAtLeast(0L))
}

/**
 * Resolved provider catch-up segment request clamped to archive retention limits and never requesting
 * unavailable future content.
 *
 * @property actualStartMs Exact wall-clock archive start timestamp the provider will actually serve
 *   (e.g. minute-floored for Xtream URLs).
 * @property requestStopMs Stop timestamp passed to the provider URL builder (always `<= nowMs`).
 * @property initialSeekOffsetMs Optional offset inside the opened segment toward the user's desired
 *   position (e.g. seconds within an Xtream minute), capped safely inside the segment duration.
 */
data class CatchUpSegmentRequest(
    val actualStartMs: Long,
    val requestStopMs: Long,
    val initialSeekOffsetMs: Long,
) {
    /** Effective wall-clock timestamp where playback intends to begin. */
    val effectivePlayStartMs: Long get() = actualStartMs + initialSeekOffsetMs
}

/**
 * Computes the provider catch-up segment bounds for [desiredTargetMs] at [nowMs], respecting
 * [windowMs] archive retention, provider [granularityMs], and never requesting future content.
 */
internal fun computeCatchUpSegmentRequest(
    nowMs: Long,
    desiredTargetMs: Long,
    windowMs: Long,
    chunkMs: Long = 60 * 60_000L,
    granularityMs: Long = 60_000L,
    minCatchUpBehindMs: Long = 15_000L,
): CatchUpSegmentRequest {
    val gran = granularityMs.coerceAtLeast(1_000L)
    val safeChunk = chunkMs.coerceAtLeast(gran)
    val latestStopMs = Math.floorDiv(nowMs, gran) * gran
    val latestStartMs = if (gran >= 60_000L) {
        latestStopMs - gran
    } else {
        (Math.floorDiv(nowMs - minCatchUpBehindMs, gran) * gran).coerceAtMost(latestStopMs - gran)
    }
    val safeWindow = windowMs.coerceAtLeast(gran * 2L)
    val oldestRaw = nowMs - safeWindow
    val oldestStartMs = (Math.floorDiv(oldestRaw + gran - 1L, gran) * gran).coerceAtMost(latestStartMs)

    val clampedDesired = desiredTargetMs.coerceIn(oldestStartMs, nowMs - minCatchUpBehindMs)
    val flooredStart = Math.floorDiv(clampedDesired, gran) * gran
    val actualStartMs = flooredStart.coerceIn(oldestStartMs, latestStartMs)
    val requestStopMs = minOf(actualStartMs + safeChunk, latestStopMs).coerceAtLeast(actualStartMs + gran)

    val segmentDurationMs = (requestStopMs - actualStartMs).coerceAtLeast(gran)
    val rawOffset = (clampedDesired - actualStartMs).coerceAtLeast(0L)
    val maxSafeOffset = (segmentDurationMs - 10_000L).coerceAtLeast(0L)
    val initialSeekOffsetMs = rawOffset.coerceAtMost(maxSafeOffset).takeIf { it >= 2_000L } ?: 0L

    return CatchUpSegmentRequest(
        actualStartMs = actualStartMs,
        requestStopMs = requestStopMs,
        initialSeekOffsetMs = initialSeekOffsetMs,
    )
}

/** Action to take when a provider catch-up live-rewind stream naturally reaches [androidx.media3.common.Player.STATE_ENDED]. */
sealed interface CatchUpEndAction {
    /** Reached the live edge (or no newer completed archive block exists): return to live cleanly. */
    data object ReturnToLive : CatchUpEndAction
    /** More archived content is available: open the next archive segment starting at [nextStartMs]. */
    data class ContinueSegment(val nextStartMs: Long) : CatchUpEndAction
    /** Stream ended immediately without valid playback far behind live: fall back safely to live + local buffer. */
    data object FallbackToLocal : CatchUpEndAction
}

/**
 * Decides how to handle `STATE_ENDED` during provider catch-up live rewind without falsely treating
 * normal archive segment completion as a playback failure.
 */
internal fun resolveCatchUpStreamEnd(
    nowMs: Long,
    segmentStartMs: Long,
    segmentStopMs: Long,
    playedPositionMs: Long,
    everReady: Boolean,
    consecutiveShortEnds: Int,
    granularityMs: Long = 60_000L,
    liveEdgeMarginMs: Long = 15_000L,
    maxConsecutiveShortEnds: Int = 2,
): CatchUpEndAction {
    val gran = granularityMs.coerceAtLeast(1_000L)
    val latestStopMs = Math.floorDiv(nowMs, gran) * gran
    val pos = playedPositionMs.coerceAtLeast(0L)

    if (pos == 0L && !everReady) {
        return if (segmentStopMs >= latestStopMs || nowMs - segmentStopMs <= liveEdgeMarginMs) {
            CatchUpEndAction.ReturnToLive
        } else {
            CatchUpEndAction.FallbackToLocal
        }
    }

    val reachedMs = if (pos > 0L) {
        (segmentStartMs + pos).coerceAtMost(nowMs)
    } else {
        segmentStopMs.coerceAtMost(nowMs)
    }

    // Reached live edge or no newer completed archive block is available yet.
    if (nowMs - reachedMs <= liveEdgeMarginMs || (gran >= 60_000L && reachedMs >= latestStopMs)) {
        return CatchUpEndAction.ReturnToLive
    }

    // Ensure strict forward progress across provider timestamp granularity boundaries.
    val candidateNext = if (gran >= 60_000L && Math.floorDiv(reachedMs, gran) * gran <= segmentStartMs) {
        segmentStartMs + gran
    } else {
        reachedMs
    }

    if (nowMs - candidateNext <= liveEdgeMarginMs || (gran >= 60_000L && candidateNext >= latestStopMs)) {
        return CatchUpEndAction.ReturnToLive
    }

    // Guard against repeating broken stub segments far behind live.
    if (consecutiveShortEnds >= maxConsecutiveShortEnds && pos < 5_000L) {
        return CatchUpEndAction.FallbackToLocal
    }

    return CatchUpEndAction.ContinueSegment(candidateNext)
}

/** Action to take when resuming from a pause in provider catch-up live-rewind mode. */
sealed interface CatchUpResumeAction {
    /** Keep playing the currently prepared stream directly without reconnecting. */
    data object ResumeInPlace : CatchUpResumeAction
    /** Reconnect to live playback (e.g. short pause whose idle socket closed before catch-up threshold). */
    data object ReconnectLive : CatchUpResumeAction
    /** Open provider catch-up at [targetMs] (clamped to retention limits, never future). */
    data class OpenCatchUp(val targetMs: Long) : CatchUpResumeAction
}

/**
 * Resolves how to resume playback after a short or extended pause in provider catch-up mode,
 * preserving the paused position as accurately as the provider allows while respecting retention
 * limits and avoiding requests for unavailable future archive segments.
 */
internal fun computeCatchUpResumeAction(
    nowMs: Long,
    pausedAtMs: Long?,
    pendingTargetMs: Long?,
    windowMs: Long,
    inCatchUpPlayback: Boolean,
    playerReadyWithBuffer: Boolean,
    liveBufferedMs: Long,
    granularityMs: Long = 60_000L,
    minCatchUpBehindMs: Long = 15_000L,
): CatchUpResumeAction {
    val gran = granularityMs.coerceAtLeast(1_000L)
    val safeWindow = windowMs.coerceAtLeast(gran * 2L)
    val oldestAllowed = nowMs - safeWindow

    if (pendingTargetMs != null) {
        val target = pendingTargetMs.coerceIn(oldestAllowed, nowMs)
        return if (nowMs - target < minCatchUpBehindMs) {
            if (!inCatchUpPlayback && playerReadyWithBuffer) CatchUpResumeAction.ResumeInPlace
            else CatchUpResumeAction.ReconnectLive
        } else {
            CatchUpResumeAction.OpenCatchUp(target)
        }
    }

    if (inCatchUpPlayback) {
        val clamped = pausedAtMs?.coerceIn(oldestAllowed, nowMs)
        if (playerReadyWithBuffer) {
            // If paused long enough that the buffered position aged out of archive retention, clamp forward.
            if (pausedAtMs != null && pausedAtMs < oldestAllowed) {
                return CatchUpResumeAction.OpenCatchUp(oldestAllowed)
            }
            return CatchUpResumeAction.ResumeInPlace
        }
        val target = clamped ?: nowMs
        return if (nowMs - target < minCatchUpBehindMs) {
            CatchUpResumeAction.ReconnectLive
        } else {
            CatchUpResumeAction.OpenCatchUp(target)
        }
    }

    if (pausedAtMs == null) {
        return if (playerReadyWithBuffer) CatchUpResumeAction.ResumeInPlace else CatchUpResumeAction.ReconnectLive
    }

    val clampedPaused = pausedAtMs.coerceIn(oldestAllowed, nowMs)
    val behind = (nowMs - clampedPaused).coerceAtLeast(0L)
    if (behind < minCatchUpBehindMs) {
        return if (playerReadyWithBuffer) CatchUpResumeAction.ResumeInPlace else CatchUpResumeAction.ReconnectLive
    }

    // For minute-granularity providers (Xtream), if the pause started inside the current incomplete
    // minute and ExoPlayer still holds the paused frames in memory, resume directly rather than
    // requesting an unavailable future minute or jumping backward into the previous minute.
    if (gran >= 60_000L &&
        Math.floorDiv(clampedPaused, gran) >= Math.floorDiv(nowMs, gran) &&
        playerReadyWithBuffer &&
        liveBufferedMs >= 2_000L
    ) {
        return CatchUpResumeAction.ResumeInPlace
    }

    return CatchUpResumeAction.OpenCatchUp(clampedPaused)
}

/** Converts a channel's archive retention days into milliseconds, bounded safely to 1..14 days. */
internal fun computeCatchUpWindowMs(archiveDays: Int?): Long =
    (archiveDays?.takeIf { it > 0 }?.toLong() ?: 1L).coerceIn(1L, 14L) * 86_400_000L
