package com.matflixtv.app.player

import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.matflixtv.app.data.db.CatchUpProgressDao
import com.matflixtv.app.data.db.CatchUpProgressEntity
import com.matflixtv.app.data.db.ProgressDao
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind

/** Under this, a start isn't worth remembering (and doesn't overwrite what was saved before). */
const val MIN_PROGRESS_MS = 30_000L
/** Minimum watch time before a catch-up programme is recorded in Continue Watching. */
const val MIN_CATCHUP_PROGRESS_MS = 15_000L

/** Played to the end: 95 % in, or under 2 minutes (the credits) left. */
fun isWatched(positionMs: Long, durationMs: Long) =
    durationMs > 0 && (positionMs >= durationMs * 95 / 100 || durationMs - positionMs < 120_000)

/** Catch-up programme played to completion: >= 92% watched or within 60 s of the end. */
fun isCatchUpCompleted(positionMs: Long, durationMs: Long): Boolean =
    durationMs > 0L && (positionMs >= durationMs * 92 / 100 || (durationMs > 120_000L && durationMs - positionMs <= 60_000L))

/** Where a movie with [row] starts: where it was left, or the start if never played or watched. */
fun resumeAt(row: ProgressEntity?): Long = row?.takeIf { !it.completed }?.positionMs ?: 0

/** The episode a series' main button plays: [resume] true = carry on from [startMs]. */
data class NextEpisode(val episode: Episode, val startMs: Long, val resume: Boolean)

/**
 * The last episode in progress, else the one after the last watched (back to the first after the finale), else the first.
 * [rows] are this series' progress rows; rows of episodes no longer listed are ignored.
 */
fun nextEpisode(episodes: List<Episode>, rows: List<ProgressEntity>): NextEpisode? {
    val eps = episodes.sortedWith(compareBy({ it.season }, { it.number }))
    val first = eps.firstOrNull() ?: return null
    val latest = rows.filter { r -> eps.any { it.remoteId == r.episode } }.maxByOrNull { it.updatedAt }
        ?: return NextEpisode(first, 0, false)
    val i = eps.indexOfFirst { it.remoteId == latest.episode }
    return if (!latest.completed) NextEpisode(eps[i], latest.positionMs, true)
    else NextEpisode(eps.getOrNull(i + 1) ?: first, 0, false)
}

/** Legacy default window; kept for backwards compatibility with existing callers/tests. */
const val NEXT_MS = 25_000L // user, 2 Dec
/** Default estimated end-of-episode threshold when genuine credits metadata is unavailable (60 s). */
const val DEFAULT_NEXT_EPISODE_THRESHOLD_MS = 60_000L
private const val NEXT_MIN_MS = 120_000L
private const val MIN_CREDITS_MARKER_MS = 30_000L

/** Visibility and countdown progress for the in-player Play Next Episode button. */
data class NextEpisodePromptState(
    val visible: Boolean,
    val shade: Float,
    val usingCreditsMarker: Boolean,
)

/**
 * Determines when the Play Next Episode button should appear during end credits.
 *
 * Uses [creditsStartMs] when genuine credits/outro metadata is available and sensible for [durationMs].
 * Otherwise falls back to the user-configured estimated threshold ([fallbackThresholdMs] before the end).
 * [shade] runs 0..1 only when [autoplay] is enabled; when [autoplay] is false, the button remains
 * manually selectable with no countdown progress.
 */
fun evaluateNextEpisodePrompt(
    positionMs: Long,
    durationMs: Long,
    creditsStartMs: Long? = null,
    fallbackThresholdMs: Long = DEFAULT_NEXT_EPISODE_THRESHOLD_MS,
    autoplay: Boolean = true,
): NextEpisodePromptState {
    if (durationMs <= 0L || positionMs < 0L) return NextEpisodePromptState(false, 0f, false)
    val validCredits = creditsStartMs?.takeIf { it >= MIN_CREDITS_MARKER_MS && it < durationMs - 1_000L }
    val triggerStartMs: Long
    val usingMarker: Boolean
    if (validCredits != null) {
        triggerStartMs = validCredits
        usingMarker = true
    } else {
        val thresholdMs = fallbackThresholdMs.coerceIn(15_000L, 180_000L)
        val minDurationMs = maxOf(NEXT_MIN_MS, thresholdMs + 15_000L)
        if (durationMs < minDurationMs) return NextEpisodePromptState(false, 0f, false)
        triggerStartMs = durationMs - thresholdMs
        usingMarker = false
    }
    if (positionMs < triggerStartMs) return NextEpisodePromptState(false, 0f, usingMarker)
    val windowMs = (durationMs - triggerStartMs).coerceAtLeast(1_000L)
    val shade = if (autoplay) ((positionMs - triggerStartMs).toFloat() / windowMs).coerceIn(0f, 1f) else 0f
    return NextEpisodePromptState(visible = true, shade = shade, usingCreditsMarker = usingMarker)
}

/** How far across the Next episode button its shade is (0–1); null = not in the last [NEXT_MS]. Follows the position: a pause holds it, a seek back hides it. */
fun nextShade(positionMs: Long, durationMs: Long): Float? =
    if (durationMs < NEXT_MIN_MS || positionMs < durationMs - NEXT_MS) null else ((positionMs - (durationMs - NEXT_MS)).toFloat() / NEXT_MS).coerceIn(0f, 1f)

/** The episode after [remoteId], into the next season; null after the last. */
fun episodeAfter(episodes: List<Episode>, remoteId: String): Episode? =
    episodes.sortedWith(compareBy({ it.season }, { it.number })).let { eps ->
        eps.indexOfFirst { it.remoteId == remoteId }.takeIf { it >= 0 }?.let { eps.getOrNull(it + 1) }
    }

/**
 * Remembers where the movie or episode playing now is: whenever the player stops (Back, Home, a tab change) and every
 * 30 s, so a crash or power cut loses little. Writes run on [scope] (the app's), so they finish after the screen is gone.
 */
class WatchProgress(
    private val player: PlayerManager,
    private val dao: ProgressDao,
    private val scope: CoroutineScope,
    private val catchUpDao: CatchUpProgressDao? = null,
    /** Also tells a media server (after the row is saved). */
    private val report: suspend (ProgressEntity) -> Unit = {},
) {
    private data class Watching(val providerId: Long, val kind: Kind, val itemId: Long, val episode: String, val url: String)
    private data class WatchingCatchUp(
        val providerId: Long,
        val channelId: Long,
        val donorChannelId: Long,
        val programmeStart: Long,
        val programmeStop: Long,
        val title: String,
        val description: String?,
        val channelName: String,
        val channelLogo: String?,
        val programmeIcon: String?,
        val url: String,
        val fallbackUrl: String?,
    )
    private var watching: Watching? = null
    private var watchingCatchUp: WatchingCatchUp? = null
    private var ticker: Job? = null
    /** The last write, to wait for before the history is sent to the sync master. */
    var saved: Job? = null
        private set

    init { player.beforeStop = { save() } }

    /** Call right after starting [url] (main thread). [episode]: the episode's remoteId, "" for a movie. */
    fun start(providerId: Long, kind: Kind, itemId: Long, episode: String, url: String) {
        watchingCatchUp = null
        watching = Watching(providerId, kind, itemId, episode, url)
        ticker?.cancel()
        ticker = scope.launch(Dispatchers.Main) { while (true) { delay(30_000); save() } }
    }

    /** Call right after starting a catch-up stream (main thread) so playback progress is saved for Continue Watching. */
    fun startCatchUp(
        providerId: Long,
        channelId: Long,
        donorChannelId: Long,
        programmeStart: Long,
        programmeStop: Long,
        title: String,
        description: String?,
        channelName: String,
        channelLogo: String?,
        programmeIcon: String?,
        url: String,
        fallbackUrl: String? = null,
    ) {
        watching = null
        watchingCatchUp = WatchingCatchUp(
            providerId = providerId,
            channelId = channelId,
            donorChannelId = donorChannelId,
            programmeStart = programmeStart,
            programmeStop = programmeStop,
            title = title,
            description = description,
            channelName = channelName,
            channelLogo = channelLogo,
            programmeIcon = programmeIcon,
            url = url,
            fallbackUrl = fallbackUrl,
        )
        ticker?.cancel()
        ticker = scope.launch(Dispatchers.Main) { while (true) { delay(20_000); save() } }
    }

    /** Main thread (reads the player). [forceCompleted] marks the episode watched when advancing via Play Next Episode. */
    fun save(forceCompleted: Boolean = false) {
        val now = player.playingUrl.value ?: return // stopped or in the background: nothing playing to read
        val p = player.player
        val pos = p.currentPosition.coerceAtLeast(0L)
        val playerDur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L

        watching?.let { w ->
            if (now != w.url) { watching = null; ticker?.cancel(); return }
            val done = forceCompleted || p.playbackState == Player.STATE_ENDED || isWatched(pos, playerDur)
            if (!done && pos < MIN_PROGRESS_MS) return
            val row = ProgressEntity(w.providerId, w.kind, w.itemId, if (done) 0 else pos, playerDur, System.currentTimeMillis(), done, w.episode)
            saved = scope.launch { dao.upsert(row); report(row) }
            return
        }

        watchingCatchUp?.let { c ->
            val cuDao = catchUpDao ?: return
            if (now != c.url && now != c.fallbackUrl) { watchingCatchUp = null; ticker?.cancel(); return }
            val plannedDur = (c.programmeStop - c.programmeStart).coerceAtLeast(0L)
            val dur = if (playerDur > 0L) playerDur else plannedDur
            val done = forceCompleted || p.playbackState == Player.STATE_ENDED || isCatchUpCompleted(pos, dur)
            if (!done && pos < MIN_CATCHUP_PROGRESS_MS) return
            val row = CatchUpProgressEntity(
                providerId = c.providerId,
                channelId = c.channelId,
                donorChannelId = c.donorChannelId,
                programmeStart = c.programmeStart,
                programmeStop = c.programmeStop,
                title = c.title,
                description = c.description,
                channelName = c.channelName,
                channelLogo = c.channelLogo,
                programmeIcon = c.programmeIcon,
                positionMs = if (done) 0L else pos,
                durationMs = dur,
                updatedAt = System.currentTimeMillis(),
                completed = done,
                dismissedAt = null, // re-watching restores a previously dismissed item
            )
            saved = scope.launch { cuDao.upsert(row) }
        }
    }
}
