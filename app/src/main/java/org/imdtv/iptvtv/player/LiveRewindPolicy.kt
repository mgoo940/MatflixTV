package org.imdtv.iptvtv.player

import org.imdtv.iptvtv.data.settings.LiveRewindSource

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
): LiveRewindMode {
    if (timeshiftMinutes <= 0) return LiveRewindMode.OFF
    if (source == LiveRewindSource.AUTOMATIC &&
        catchUpEnabledGlobally &&
        channelSupportsCatchUp &&
        !catchUpFailedForChannel
    ) {
        return LiveRewindMode.PROVIDER_CATCHUP
    }
    return LiveRewindMode.LOCAL_BUFFER
}

/** Provider catch-up hooks attached to a live channel by [org.imdtv.iptvtv.ui.live.LiveViewModel]. */
class CatchUpRewindConfig(
    val channelId: Long,
    val windowMs: Long,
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

/** Converts a channel's archive retention days into milliseconds, bounded safely to 1..14 days. */
internal fun computeCatchUpWindowMs(archiveDays: Int?): Long =
    (archiveDays?.takeIf { it > 0 }?.toLong() ?: 1L).coerceIn(1L, 14L) * 86_400_000L
