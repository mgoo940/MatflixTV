package com.matflixtv.app.player

import com.matflixtv.app.data.source.uiText
import com.matflixtv.app.R
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import com.matflixtv.app.data.security.Login
import com.matflixtv.app.data.source.Drm
import com.matflixtv.app.data.source.DrmException
import com.matflixtv.app.data.source.DrmScheme
import com.matflixtv.app.data.source.DrmSpec
import com.matflixtv.app.data.source.drmSpec
import com.matflixtv.app.data.source.isStalkerLink
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import com.matflixtv.app.data.security.withLogin
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import com.matflixtv.app.data.settings.AudioDecoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** #52 Audio sync: the audio clock reported [delayMs] ahead, so video keeps that far in front of the sound. */
internal fun delayedPositionUs(positionUs: Long, delayMs: Int): Long =
    if (positionUs == androidx.media3.exoplayer.audio.AudioSink.CURRENT_POSITION_NOT_SET) positionUs else positionUs + delayMs * 1000L

/** VOD/catch-up paused before screensaver or backgrounding must remain paused when returning to foreground. */
internal fun shouldStayPausedOnResume(vod: Boolean, playWhenReadyBeforeBackground: Boolean): Boolean =
    vod && !playWhenReadyBeforeBackground

/**
 * Live preview loading state keyed by playback [generation] so delayed loading overlays in
 * Home and TV Guide preview windows clear instantaneously on first video frame, audio-only radio
 * detection, terminal stream error, stop, or rapid channel switches without flashing during
 * preview-to-fullscreen transitions.
 */
data class PreviewLoadState(
    val generation: Long = 0L,
    val url: String? = null,
    val active: Boolean = false,
    val firstFrameRendered: Boolean = false,
    val isRadio: Boolean = false,
    val failed: Boolean = false,
    val startedAtMs: Long = 0L,
    val buffering: Boolean = false,
    val paused: Boolean = false,
    val liveError: LivePlaybackError? = null,
)

/** Redacted runtime diagnostics snapshot for the shared player (never contains URLs or credentials). */
data class PlayerDiagnostics(
    val active: Boolean,
    val vod: Boolean,
    val playbackState: String,
    val videoDecoder: String?,
    val audioDecoder: String?,
    val movableSurface: Boolean,
    val shifting: Boolean,
    val timeshiftMinutes: Int,
    val timeshiftLowStorage: Boolean,
    val live4kRestricted: Boolean,
    val bufferSeconds: Int,
    val shiftDirBytes: Long,
)

/**
 * #53 Buffer before playing, in seconds: (start, after a stall) in ms. Default (0): 1 s before the first picture, as newer
 * Media3 has it (its old 2.5 s made every zap and guide preview wait about a second more), and 2 s after a stall: live TV takes
 * as long as that to send it, and full screen's fresh decoder (#169) counts as a stall, so the old 5 s kept the picture still.
 */
internal fun bufferMs(seconds: Int): Pair<Int, Int> = if (seconds <= 0) 1000 to 2000 else
    maxOf(seconds * 1000, androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS) to
        maxOf(seconds * 1000, androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS)

/** #50: closed captions assumed in a live .ts that declares none: CEA-608 CC1 first (picked on a tie), then CEA-708 service 1. */
@OptIn(UnstableApi::class)
private val LIVE_CAPTIONS = listOf(
    Format.Builder().setSampleMimeType(androidx.media3.common.MimeTypes.APPLICATION_CEA608).setAccessibilityChannel(1).build(),
    Format.Builder().setSampleMimeType(androidx.media3.common.MimeTypes.APPLICATION_CEA708).setAccessibilityChannel(1)
        .setInitializationData(androidx.media3.common.util.CodecSpecificDataUtil.buildCea708InitializationData(false)).build(),
)

/**
 * Plex/Jellyfin read-ahead (#32): a quarter of the RAM free now, 16–256 MiB, leaving 256 MiB of the heap for Media3's own
 * buffer (~125 MiB of video) and the app (~60 MiB with a 4K movie open; 192 left only ~15 MiB free on the Chromecast). ART keeps direct buffers on the Java heap: ~200 MiB on a 256 MB heap crashed 4K
 * movies ~40 s in (OOM, 26 Nov).
 */
internal fun readAheadFor(availRam: Long, maxHeap: Long): Long = minOf(availRam / 4, maxHeap - (256L shl 20)).coerceIn(16L shl 20, 256L shl 20)

/** The app's single ExoPlayer. Create and use on the main thread. */
@OptIn(UnstableApi::class)
class PlayerManager(private val context: Context) {
    /** The mode [player] was built with. A change waits until the player is idle (spec §4.4). */
    var audioDecoder: AudioDecoder = AudioDecoder.SOFTWARE
        private set
    private var wantedDecoder = audioDecoder
    /** #53 Buffer before playing (s, 0 = default): like the decoder, a change rebuilds the player at the next stream. */
    private var bufferSeconds = 0
    private var wantedBufferSeconds = 0
    /** #52 Audio sync (ms); read by the audio sink on the playback thread when a stream starts or seeks. */
    @Volatile var audioDelayMs = 0
    /** The live channel's own audio sync (Player menu), overriding [audioDelayMs] for the stream passed to [play]. */
    @Volatile private var channelDelayMs: Int? = null
    private val effectiveDelayMs get() = channelDelayMs ?: audioDelayMs

    /** Tracks stalled/failed hardware video decoders per stream and session so recovery cycles to alternatives. */
    @androidx.annotation.VisibleForTesting
    internal val videoRecovery = VideoDecoderRecovery()

    /** Monotonic generation counter to ignore stale async callbacks during rapid channel switching. */
    private var loadGen = 0L

    /** Injectable monotonic clock for live loading/buffering elapsed-time tracking across preview and fullscreen. */
    @androidx.annotation.VisibleForTesting
    internal var monotonicClockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    /** Rebuilt when the audio decoder changes: read it at use time, don't keep a reference. */
    var player: ExoPlayer = build(audioDecoder, bufferSeconds)
        private set

    private fun build(d: AudioDecoder, bufferS: Int): ExoPlayer = ExoPlayer.Builder(
        context,
        // SOFTWARE (PREFER): the FFmpeg audio renderer handles AC3/E-AC3/DTS that many TV boxes can't decode.
        // HARDWARE (ON): the platform decoders or passthrough to the TV/receiver first; FFmpeg only for audio the box can't
        // play (with OFF, Dolby channels were silent or failed on boxes/TVs without Dolby; Reddit, 2026-11-19).
        // Video stays on the hardware decoders either way: the FFmpeg artifact also ships a software video renderer.
        object : DefaultRenderersFactory(context) {
            override fun buildVideoRenderers(
                context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
            ) { out += StreamAspectVideoRenderer(context, codecAdapterFactory, videoRecovery.selector(mediaCodecSelector), allowedVideoJoiningTimeMs,
                enableDecoderFallback, eventHandler, eventListener) }
            // One delay per stream (taken at flush, i.e. start or seek): changed mid-stream, the renderer won't let the clock go back.
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean) =
                super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)?.let { sink ->
                    object : androidx.media3.exoplayer.audio.ForwardingAudioSink(sink) {
                        private var delay = effectiveDelayMs
                        override fun flush() { delay = effectiveDelayMs; super.flush() }
                        override fun getCurrentPositionUs(sourceEnded: Boolean) = delayedPositionUs(super.getCurrentPositionUs(sourceEnded), delay)
                    }
                }
        }.setExtensionRendererMode(
            if (d == AudioDecoder.SOFTWARE) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
        ),
    ).apply {
        bufferMs(bufferS).let { (start, stall) ->
            setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder().setBufferDurationsMs(
                maxOf(androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, start), maxOf(androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, start), start, stall).build())
        }
    }.build()

    fun setAudioDecoder(d: AudioDecoder) { wantedDecoder = d; rebuildIfIdle() }
    fun setBufferSeconds(s: Int) { wantedBufferSeconds = s; rebuildIfIdle() }

    private fun rebuildIfIdle() {
        if (player.playbackState != Player.STATE_IDLE || wantedDecoder == audioDecoder && wantedBufferSeconds == bufferSeconds) return
        // Idle with a stream (a failed one waiting to retry): the new player must load it again, or it stays empty.
        val u = url
        if (u != null) { this.url = null; reload(u, userAgent, login, vod, drm, null, disableLocalTimeshift = localTimeshiftDisabled) } else applyDecoder()
    }

    /** Media3 1.5's subtitle renderer never forgets a network error, and from then on can keep the player buffering for good,
     *  on every channel: after an error or a stall with subtitles on, the next stream or live retry gets a new player.
     *  shortcut: a film's own retries keep the old one (it would lose its place), drop all this once Media3 clears TextRenderer.streamError. */
    private var stale = false
    private fun markStale() { stale = C.TRACK_TYPE_TEXT !in player.trackSelectionParameters.disabledTrackTypes }

    /** Swaps in a player built for [wantedDecoder], keeping the listener and the attached view. */
    private fun applyDecoder() {
        if (!stale && wantedDecoder == audioDecoder && wantedBufferSeconds == bufferSeconds) return
        stale = false
        val old = player
        old.removeListener(listener)
        player = build(wantedDecoder, wantedBufferSeconds).also { it.addListener(listener); it.addAnalyticsListener(diagnostics); it.setVideoFrameMetadataListener(fpsMeter)
            it.trackSelectionParameters = old.trackSelectionParameters; it.volume = old.volume; it.playWhenReady = old.playWhenReady }
        audioDecoder = wantedDecoder
        bufferSeconds = wantedBufferSeconds
        view?.let { show(null, it) }
        old.release()
        Log.i(TAG, "audio decoder $audioDecoder, buffer ${bufferSeconds}s")
    }

    private var subtitlesOn = false
    private var liveSubtitlesOn = false
    private var subtitleLanguage = java.util.Locale.getDefault().language

    /** The Subtitles setting; [language] null = the TV's language. Applies now and to every title played after. */
    fun setSubtitles(on: Boolean, language: String?, liveOn: Boolean = false) {
        subtitlesOn = on
        liveSubtitlesOn = liveOn
        subtitleLanguage = language ?: java.util.Locale.getDefault().language
        applySubtitles(player)
    }

    /** Movies and series follow the Subtitles setting, live channels "Subtitles › Live TV". */
    private fun applySubtitles(p: ExoPlayer) {
        p.trackSelectionParameters = if (vod) subtitleParams(p.trackSelectionParameters, subtitlesOn, subtitleLanguage)
            else if (liveSubtitlesOn) liveSubtitleParams(p.trackSelectionParameters, subtitleLanguage)
            else liveOffParams(p.trackSelectionParameters)
    }
    /** The stream loaded now is a movie/episode (else live). */
    private var vod = false

    private val _errors = MutableSharedFlow<PlaybackException?>(extraBufferCapacity = 8)
    /** Errors to show; null = it plays (again), so a shown error goes. */
    val errors: SharedFlow<PlaybackException?> = _errors

    private val handler = Handler(Looper.getMainLooper())
    private var url: String? = null
        set(v) { field = v; _playingUrl.value = v }
    private val _playingUrl = MutableStateFlow<String?>(null)
    /** The stream loaded now; null once stopped (including while the app is in the background). */
    val playingUrl: StateFlow<String?> = _playingUrl

    /** True when the live stream (or an active local timeshift / provider catch-up session for it) can transfer to full screen without reloading. */
    fun canTransferLiveSessionWithoutReload(streamUrl: String?): Boolean =
        !vod && streamUrl != null && streamUrl == url &&
            (player.playbackState != Player.STATE_IDLE || catchUpActive || catchUpJob?.isActive == true)

    private val _buffering = MutableStateFlow(false)
    /** Loading (a new stream starting or a rebuffer): full screen shows a spinner instead of a bare black screen. */
    val buffering: StateFlow<Boolean> = _buffering

    private val _previewLoadState = MutableStateFlow(PreviewLoadState())
    /** Live preview load lifecycle keyed by [loadGen]; untouched across preview <-> fullscreen surface moves. */
    val previewLoadState: StateFlow<PreviewLoadState> = _previewLoadState

    private val _formats = MutableStateFlow(StreamFormats.UNKNOWN)
    /** The selected video/audio formats of the stream playing now; all-null after [play] of a new URL and [stop]. */
    val formats: StateFlow<StreamFormats> = _formats

    private fun readFormats() {
        fun selected(type: Int): Format? = player.currentTracks.groups.firstOrNull { it.type == type && it.isSelected }
            ?.let { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it) } }
        val v = selected(C.TRACK_TYPE_VIDEO)
        val a = selected(C.TRACK_TYPE_AUDIO)
        val hasAnyVideoTrack = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO }
        val sizeH = player.videoSize.height.takeIf { it > 0 && v != null } // the old stream's size lingers until the new one decodes
        val sizeW = player.videoSize.width.takeIf { it > 0 && v != null }
        val f = StreamFormats(
            height = sizeH ?: v?.height?.takeIf { it != Format.NO_VALUE },
            frameRate = v?.frameRate?.takeIf { it > 0f },
            audioChannels = a?.channelCount?.takeIf { it != Format.NO_VALUE },
            measuredFrameRate = measuredFps.takeIf { v != null },
            width = sizeW ?: v?.width?.takeIf { it != Format.NO_VALUE },
        )
        // Only treat a stream as audio-only radio when it declares no video track at all and has audio;
        // video channels whose audio starts before the first video frame must keep waiting for onRenderedFirstFrame().
        if (!vod && !hasAnyVideoTrack && a != null) {
            val cur = _previewLoadState.value
            if (cur.active && cur.generation == loadGen && (!cur.isRadio || cur.startedAtMs != 0L || cur.buffering)) {
                _previewLoadState.value = cur.copy(isRadio = true, buffering = false, startedAtMs = 0L)
            }
        }
        // Every track the stream offers and whether this box can decode it: shows why a stream starts audio-only.
        if (f != _formats.value) Log.i(TAG, "formats $f ${a?.sampleMimeType} stream par ${v?.pixelWidthHeightRatio} ${tail(url)} tracks " +
            player.currentTracks.groups.filter { it.type != C.TRACK_TYPE_TEXT }.joinToString { g -> g.getTrackFormat(0).let {
                "${it.sampleMimeType}/${it.codecs}${if (g.isTrackSupported(0)) "" else "(unsupported)"}${if (g.isSelected) "*" else ""}" } } +
            " text " + player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.joinToString { g ->
                g.getTrackFormat(0).let { "${it.sampleMimeType}/${it.language}${if (g.isSelected) "*" else ""}" } })
        _formats.value = f
        handleRuntime4kCheck(f)
    }

    /**
     * Runtime fallback for unlabelled 4K live channels: once decoded video dimensions reach 4K/UHD,
     * caches the channel as 4K for the session and tears down any active local timeshift buffer once
     * so playback switches cleanly to direct live streaming without restart loops.
     * Never restricts VOD playback or provider catch-up streams.
     */
    @androidx.annotation.VisibleForTesting
    internal fun handleRuntime4kCheck(f: StreamFormats) {
        if (vod || url == null || !is4kVideoDimensions(f.width, f.height)) return
        _live4kRestricted.value = true
        if (!live4kNotified) {
            live4kNotified = true
            onLive4kDetected?.invoke(url)
        }
        if (!localTimeshiftDisabled) {
            localTimeshiftDisabled = true
            if (shift != null) {
                Log.i(TAG, "4K live stream detected (${f.width}x${f.height}) for ${tail(url)}; disabling local timeshift and switching to direct playback")
                closeShift()
                player.stop()
                player.clearMediaItems()
                closeLive()
                player.playWhenReady = true
                start()
            }
        }
    }
    private var userAgent: String? = null
    private var retries = 0
    // A portal link is usually good for one connection: a retry asks the portal again.
    private val retry = Runnable { if (stale && !vod || shift != null || url?.let(::isStalkerLink) == true) start() else player.prepare() } // preparing again would replay the buffer

    /** Turns a saved `stalker://` link into a playable one (set by the app container); may throw with a message for the user. */
    var resolveLink: suspend (String) -> String = { it }
    private val scope = kotlinx.coroutines.MainScope()
    private var resolving: kotlinx.coroutines.Job? = null
    private var view: PlayerView? = null

    private val _ended = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** A movie, episode or recording played to its end: its link. */
    val ended: kotlinx.coroutines.flow.SharedFlow<String> = _ended

    private val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                Log.i(TAG, "state ${arrayOf("?", "IDLE", "BUFFERING", "READY", "ENDED")[state]} ${tail(url)}")
                if (state == Player.STATE_READY) {
                    retries = 0; waiting = false; _errors.tryEmit(null); hlsPlayed = hlsForm != HlsForm.NONE
                    if (catchUpActive) {
                        catchUpEverReady = true
                        if (player.currentPosition >= 5_000L) catchUpConsecutiveShortEnds = 0
                    }
                    if (!vod && startedAt > 0 && android.os.SystemClock.elapsedRealtime() - startedAt < QUICK_MS) quickHost = host(url)
                    startedAt = 0
                }
                _buffering.value = state == Player.STATE_BUFFERING
                if (!vod) {
                    val cur = _previewLoadState.value
                    if (cur.active && cur.generation == loadGen) {
                        when (state) {
                            Player.STATE_BUFFERING -> if (player.playWhenReady && !cur.isRadio) {
                                if (!waiting) {
                                    val startMs = if (cur.startedAtMs > 0L) cur.startedAtMs else monotonicClockMs()
                                    _previewLoadState.value = cur.copy(
                                        buffering = true,
                                        paused = false,
                                        failed = false,
                                        liveError = null,
                                        startedAtMs = startMs,
                                    )
                                }
                            } else if (!player.playWhenReady && (cur.buffering || cur.startedAtMs != 0L || !cur.paused)) {
                                _previewLoadState.value = cur.copy(buffering = false, paused = true, startedAtMs = 0L)
                            }
                            Player.STATE_READY -> {
                                val clearStart = cur.firstFrameRendered || cur.isRadio || !player.playWhenReady
                                _previewLoadState.value = cur.copy(
                                    buffering = false,
                                    failed = false,
                                    liveError = null,
                                    paused = !player.playWhenReady,
                                    startedAtMs = if (clearStart) 0L else cur.startedAtMs,
                                )
                            }
                            Player.STATE_ENDED -> {
                                _previewLoadState.value = cur.copy(buffering = false, startedAtMs = 0L)
                            }
                        }
                    }
                }
                holdGuide(state == Player.STATE_BUFFERING || state == Player.STATE_READY)
                if (state == Player.STATE_ENDED) {
                    if (vod) url?.let { _ended.tryEmit(it) }
                    else if (catchUpActive) handleCatchUpStreamEnded()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (vod) return
                val cur = _previewLoadState.value
                if (!cur.active || cur.generation != loadGen) return
                if (!playWhenReady) {
                    if (!cur.paused || cur.buffering || cur.startedAtMs != 0L) {
                        _previewLoadState.value = cur.copy(paused = true, buffering = false, startedAtMs = 0L)
                    }
                } else {
                    val bufferingNow = player.playbackState == Player.STATE_BUFFERING && !cur.isRadio
                    val waitingFirstFrame = !cur.firstFrameRendered && !cur.isRadio && player.playbackState != Player.STATE_ENDED
                    val nextStart = when {
                        bufferingNow || waitingFirstFrame -> if (cur.startedAtMs > 0L) cur.startedAtMs else monotonicClockMs()
                        else -> 0L
                    }
                    _previewLoadState.value = cur.copy(
                        paused = false,
                        buffering = bufferingNow,
                        startedAtMs = nextStart,
                    )
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) = onPlayingChanged(isPlaying)

            override fun onTracksChanged(tracks: Tracks) {
                if (!vod) maybeSwitchFromAudioDescription(tracks, forceOnStall = false)
                readFormats() // Rich (Dispatcharr): a TS stream starting with a sound-only table is handled in VideoPmtWait
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0) Log.i(TAG, "video ${videoSize.width}x${videoSize.height} par ${videoSize.pixelWidthHeightRatio} ${tail(url)}")
                readFormats()
            }

            override fun onPlayerError(error: PlaybackException) = streamError(error)

            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                firstFrameClock.reset()
                startupDecoderClock.reset()
                val cur = _previewLoadState.value
                if (cur.active && cur.generation == loadGen) {
                    val stillBuffering = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
                    _previewLoadState.value = cur.copy(
                        firstFrameRendered = true,
                        failed = false,
                        liveError = null,
                        buffering = stillBuffering,
                        paused = !player.playWhenReady,
                        startedAtMs = if (stillBuffering) cur.startedAtMs else 0L,
                    )
                }
                if (attachedAt > 0) Log.i(TAG, "first frame ${android.os.SystemClock.elapsedRealtime() - attachedAt} ms after attach")
                attachedAt = 0
            }
        }
    private var attachedAt = 0L
    @Volatile private var firstFrameRendered = false
    private val firstFrameClock = StallClock(FIRST_FRAME_STALL_MS, FIRST_FRAME_STALL_MS)
    private val startupDecoderClock = StallClock(STARTUP_DECODER_STALL_MS, STARTUP_DECODER_STALL_MS)
    private val adAudioClock = StallClock(AD_AUDIO_STALL_MS, AD_AUDIO_STALL_MS)
    private var userPickedAudioTrack = false
    private var adFallbackApplied = false

    private fun maybeSwitchFromAudioDescription(tracks: Tracks, forceOnStall: Boolean): Boolean {
        if (adFallbackApplied) return false
        val candidates = extractAudioTrackCandidates(tracks)
        val params = player.trackSelectionParameters
        val preferred = params.preferredAudioLanguages.ifEmpty { listOf(java.util.Locale.getDefault().language) }
        val fallback = selectNonAdAudioFallback(
            candidates = candidates,
            preferredLanguages = preferred,
            userPickedAudio = userPickedAudioTrack,
            accessibilityPrefersAd = accessibilityPrefersAudioDescription(params),
            forceOnStall = forceOnStall,
        ) ?: return false
        val override = buildAudioTrackOverride(tracks, fallback) ?: return false
        adFallbackApplied = true
        adAudioClock.reset()
        Log.i(TAG, "audio description track fallback (stall=$forceOnStall): switching to track ${fallback.groupIndex}:${fallback.trackIndex} lang=${fallback.language} for ${tail(url)}")
        player.trackSelectionParameters = params.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(override)
            .build()
        return true
    }

    private fun hasValidVideoSurface(): Boolean {
        if (moving?.surface?.isValid == true) return true
        return when (val sv = view?.videoSurfaceView) {
            is android.view.SurfaceView -> sv.holder?.surface?.isValid == true
            is android.view.TextureView -> sv.isAvailable
            else -> false
        }
    }

    /**
     * Rebuilds the video renderer/player with the stalled or failed decoder excluded, and recreates
     * [MovableSurface] so stale frame buffers from the previous channel cannot remain pinned.
     */
    @androidx.annotation.VisibleForTesting
    internal fun recoverVideoDecoder(reason: String): Boolean {
        if (url == null || vod) return false
        val failedDecoder = videoDecoderName
        if (!videoRecovery.recordStallOrError(failedDecoder)) {
            Log.w(TAG, "video recovery exhausted (${videoRecovery.attemptsUsed()} attempts) for ${tail(url)}: $reason")
            return false
        }
        Log.w(TAG, "video recovery attempt ${videoRecovery.attemptsUsed()} ($reason), excluding decoder=$failedDecoder for ${tail(url)}")
        stale = true
        moving?.let { m ->
            player.clearVideoSurface()
            m.release()
            moving = null
        }
        videoDecoderName = null
        firstFrameRendered = false
        lastFrame = null
        firstFrameClock.reset()
        startupDecoderClock.reset()
        adAudioClock.reset()
        frames.reset()
        stall.reset()
        if (catchUpActive) {
            val activeUri = player.currentMediaItem?.localConfiguration?.uri?.toString()
            if (activeUri != null) {
                val resumePos = player.currentPosition.coerceAtLeast(0L).takeIf { it > 0L } ?: catchUpInitialSeekOffsetMs
                openCatchUpStream(activeUri, loadGen, initialSeekOffsetMs = resumePos)
                return true
            }
        }
        start()
        return true
    }

    @androidx.annotation.VisibleForTesting
    internal fun streamError(error: PlaybackException) {
        // Provider idle socket timeout while paused in catch-up live-rewind mode: preserve the paused
        // timestamp and close the dead connection cleanly instead of showing an error or falling back.
        if (usingProviderCatchUpRewind && !player.playWhenReady) {
            val now = wallClockMs()
            if (catchUpPausedAtMs == null) catchUpPausedAtMs = currentCatchUpPlayhead(now) ?: now
            catchUpNeedsResumeReload = true
            Log.i(TAG, "catch-up live rewind: paused stream closed (${error.errorCodeName}), preserving paused position for resume")
            player.stop()
            player.clearMediaItems()
            closeLive()
            player.playWhenReady = false
            return
        }
        if (catchUpActive) {
            val fb = catchUpFallbackUrl
            if (fb != null) {
                catchUpFallbackUrl = null
                Log.i(TAG, "catch-up live rewind: trying alternate link form")
                openCatchUpStream(fb, loadGen, initialSeekOffsetMs = catchUpInitialSeekOffsetMs)
                return
            }
            fallbackCatchUpToLocalLive("playback error ${error.errorCodeName}")
            return
        }
        if (!vod && isVideoDecoderError(error) && recoverVideoDecoder("decoder error ${error.errorCodeName}")) {
            return
        }
        markStale()
        Log.w(TAG, "error ${error.errorCodeName} ${tail(url)} (retry ${minOf(retries + 1, MAX_RETRIES)}/$MAX_RETRIES)", error)
        fallback?.let { f -> fallback = null; Log.i(TAG, "trying the other link form"); return play(f, userAgent, login, vod, drm, guarded = false) }
        // A .ts address that sends text instead of video: a playlist plays as HLS, else the link's .m3u8 form is tried, once.
        val causes = generateSequence<Throwable>(error) { it.cause }
        if (hlsForm != HlsForm.NONE && !hlsPlayed) { hlsForm = HlsForm.NONE; return start() } // no better: the first address's own answer is what's reported
        causes.filterIsInstance<NotTsException>().firstOrNull()?.takeIf { !hlsTried }?.let { e ->
            hlsTried = true
            hlsForm = if (e.isPlaylist) HlsForm.SAME_LINK else if (url?.let { isStalkerLink(it) } == false) HlsForm.M3U8_LINK else HlsForm.NONE
            if (hlsForm != HlsForm.NONE) { Log.i(TAG, "trying HLS ($hlsForm)"); return start() }
        }
        if (waiting) { if (waitForConnection(error)) return; waiting = false } // connected again but refused: the usual retries
        // #234: a dead source won't come back on a retry; a merged channel moves on at once.
        if (causes.any { it is RepeatingStreamException } && giveUp?.invoke() == true) { retries = 0; return }
        if (!scheduleRetry() && giveUp?.invoke() != true && !waitForConnection(error)) {
            if (!vod) {
                val classified = classifyLivePlaybackError(error)
                Log.w(TAG, "live playback failed category=${classified.category} code=${classified.technicalCode} http=${classified.httpStatusCode ?: "-"} ${tail(url)}")
                val cur = _previewLoadState.value
                if (cur.generation == loadGen) {
                    _previewLoadState.value = cur.copy(
                        failed = true,
                        buffering = false,
                        startedAtMs = 0L,
                        liveError = classified,
                    )
                }
                player.stop()
                player.clearMediaItems()
            } else {
                val cur = _previewLoadState.value
                if (cur.active && cur.generation == loadGen) {
                    _previewLoadState.value = cur.copy(failed = true, buffering = false, startedAtMs = 0L)
                }
            }
            _errors.tryEmit(error)
        }
    }

    /** How a .ts link whose server sends no TS is played instead. */
    private enum class HlsForm { NONE, SAME_LINK, M3U8_LINK }
    private var hlsForm = HlsForm.NONE
    private var hlsTried = false
    private var hlsPlayed = false

    /** Asked when the retries are used up; true = handled (another source plays), so no error is shown. */
    var giveUp: (() -> Boolean)? = null

    /** Queues the next retry (1s, 2s, 4s); false once they are used up. */
    private fun scheduleRetry(): Boolean {
        if (retries >= MAX_RETRIES) { retries = 0; return false }
        handler.postDelayed(retry, 1000L shl retries++)
        return true
    }

    /** The retries ran out with no connection to the server: its error shows, and the channel is tried again until it plays or is left. */
    private var waiting = false
    private fun waitForConnection(error: PlaybackException): Boolean {
        if (vod || generateSequence<Throwable>(error) { it.cause }.none { it is java.net.UnknownHostException || it is java.net.ConnectException ||
                it is java.net.NoRouteToHostException || it is java.net.SocketTimeoutException }) return false
        if (!waiting) {
            waiting = true
            val classified = classifyLivePlaybackError(error)
            Log.i(TAG, "no connection (category=${classified.category}, code=${classified.technicalCode}), trying again every ${WAIT_MS / 1000} s ${tail(url)}")
            val cur = _previewLoadState.value
            if (cur.generation == loadGen) {
                _previewLoadState.value = cur.copy(
                    failed = true,
                    buffering = false,
                    startedAtMs = 0L,
                    liveError = classified,
                )
            }
            _errors.tryEmit(error)
        }
        handler.postDelayed(retry, WAIT_MS)
        return true
    }

    init { player.addListener(listener) }

    // Silent hiccups (users' "jumps back a second", 2026-11-18): a dropped connection that Media3 retries by itself.
    private val diagnostics = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onLoadError(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, l: androidx.media3.exoplayer.source.LoadEventInfo,
            m: androidx.media3.exoplayer.source.MediaLoadData, e: java.io.IOException, wasCanceled: Boolean) =
            Log.w(TAG, "load error (retried by the player) ${tail(url)}: $e").let { }
        override fun onAudioUnderrun(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) =
            Log.w(TAG, "audio underrun ${elapsedSinceLastFeedMs} ms since last feed ${tail(url)}").let { }
        override fun onDroppedVideoFrames(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) =
            Log.w(TAG, "dropped $droppedFrames video frames ${tail(url)}").let { }
        override fun onAudioDecoderInitialized(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long) {
            audioDecoderName = decoderName
            Log.i(TAG, "audio decoder $decoderName ($audioDecoder setting)")
        }
        override fun onVideoDecoderInitialized(t: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String,
            initializedTimestampMs: Long, initializationDurationMs: Long) { videoDecoderName = decoderName }
    }
    init { player.addAnalyticsListener(diagnostics) }
    private var audioDecoderName: String? = null
    private var videoDecoderName: String? = null

    /** #139 Stats for geeks (the live player's menu): shown over full screen until the app closes or it's turned off. */
    val showStats = MutableStateFlow(false)

    /** #139: what the stats panel shows, read every second. Technical terms, so English like other players' panels. */
    fun stats(): List<String> {
        val p = player
        val v = p.videoFormat
        val a = p.audioFormat
        fun mime(f: Format) = f.sampleMimeType?.substringAfter('/').orEmpty() + (f.codecs?.let { " ($it)" } ?: "")
        fun mbit(bps: Long) = "%.1f Mbit/s".format(java.util.Locale.ROOT, bps / 1_000_000.0)
        return listOfNotNull(
            v?.let { "Video ${it.width}x${it.height} ${mime(it)}" + (it.frameRate.takeIf { r -> r > 0 } ?: measuredFps)?.let { r -> " %.2f fps".format(java.util.Locale.ROOT, r) }.orEmpty() },
            v?.bitrate?.takeIf { it > 0 }?.let { "Video bitrate ${mbit(it.toLong())}" } ?: v?.let { measuredRate()?.takeIf { it > 0 }?.let { "Stream bitrate ${mbit(it)} (measured)" } },
            videoDecoderName?.takeIf { v != null }?.let { "Video decoder $it" },
            p.videoDecoderCounters?.takeIf { v != null }?.let { "Frames shown ${it.renderedOutputBufferCount}, dropped ${it.droppedBufferCount}" },
            a?.let { "Audio ${mime(it)} ${it.channelCount} ch ${it.sampleRate} Hz" },
            audioDecoderName?.takeIf { a != null }?.let { "Audio decoder $it" },
            "Buffer %.1f s".format(java.util.Locale.ROOT, p.totalBufferedDuration / 1000.0),
            "Connection ${mbit(androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context).bitrateEstimate)}",
        )
    }

    // #198: live TS rarely states its bitrate: the bytes the player read over the last 10 s (video and sound together).
    private val readBytes = java.util.concurrent.atomic.AtomicLong()
    private val readCounter = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytes: Int) { readBytes.addAndGet(bytes.toLong()) }
        override fun onTransferEnd(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) = Unit
    }
    private val readSamples = ArrayDeque<Pair<Long, Long>>() // (elapsed ms, bytes read), one per stats() call
    private fun measuredRate(): Long? {
        val now = android.os.SystemClock.elapsedRealtime()
        readSamples.addLast(now to readBytes.get())
        while (readSamples.size > 2 && now - readSamples.first().first > 10_000) readSamples.removeFirst()
        val (t0, b0) = readSamples.first()
        return if (now - t0 < 3_000) null else (readSamples.last().second - b0) * 8_000 / (now - t0)
    }

    /** #198: one of the playing stream's audio or subtitle tracks, for the live player menu. */
    class TrackChoice(val label: String, val selected: Boolean, val pick: () -> Unit)
    fun trackChoices(type: Int): List<TrackChoice> = player.currentTracks.groups.filter { it.type == type }.flatMap { g ->
        (0 until g.length).filter { g.isTrackSupported(it) }.map { i ->
            val f = g.getTrackFormat(i)
            val lang = f.language?.takeIf { it != "und" }?.let { java.util.Locale.forLanguageTag(it).displayLanguage.takeIf(String::isNotBlank) ?: it }
            val ch = f.channelCount.takeIf { type == C.TRACK_TYPE_AUDIO && it > 0 }?.let { n -> when (n) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n ch" } }
            TrackChoice(listOfNotNull(f.label, lang, ch).distinct().joinToString(" · ").ifEmpty { "${i + 1}" }, g.isTrackSelected(i)) {
                if (type == C.TRACK_TYPE_AUDIO) {
                    userPickedAudioTrack = true
                    adFallbackApplied = false
                    adAudioClock.reset()
                }
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false)
                    .setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, i)).build()
            }
        }
    }

    // #100: live .ts rarely states its frame rate; the median gap between the first frames' timestamps gives it.
    // 48 frames usually; ms-rounded stamps wait for 120 (2 s at 60 fps), so the rate isn't switched twice.
    private val frameTimes = LongArray(120)
    @Volatile private var frameCount = 0
    @Volatile private var measuredFps: Float? = null
    @Volatile private var lastFrame: Pair<Long, Long>? = null // (its time in the stream in µs, when it was shown in ns)
    private var loggedLag: Long? = null
    /** For Send logs ("the sound is ahead"): how far the picture is behind the player's clock, which follows the sound. On each start and each change. */
    private fun logSync() {
        val (pts, shown) = lastFrame ?: return
        val t = player.currentTimeline
        if (t.isEmpty || !player.isPlaying) return
        val inStream = player.currentPosition - t.getPeriod(player.currentPeriodIndex, androidx.media3.common.Timeline.Period()).positionInWindowMs
        val lag = inStream - (pts / 1000 + (System.nanoTime() - shown) / 1_000_000)
        if (loggedLag?.let { kotlin.math.abs(it - lag) < 500 } == true) return
        loggedLag = lag
        Log.i(TAG, "sync: picture $lag ms behind the sound, sound at $inStream ms ${tail(url)}")
    }
    private val fpsMeter = androidx.media3.exoplayer.video.VideoFrameMetadataListener { pts, release, _, _ ->
        lastFrame = pts to release
        val n = frameCount
        if (n >= frameTimes.size) return@VideoFrameMetadataListener
        frameTimes[n] = pts; frameCount = n + 1
        val seen = frameTimes.copyOf(n + 1)
        if (n + 1 == 48 && !roughStamps(seen) || n + 1 == frameTimes.size && measuredFps == null)
            frameRateFrom(seen)?.let { fps -> handler.post { measuredFps = fps; readFormats() } }
    }
    private fun resetFormats() { frameCount = 0; measuredFps = null; _formats.value = StreamFormats.UNKNOWN }
    init { player.setVideoFrameMetadataListener(fpsMeter) }

    /** [login] fills the Xtream placeholders in [url] (saved links hold no login); [url] itself stays the key for comparisons. */
    /** [startMs]: a movie/episode starts there (resume), applied when the stream loads, also after the guard or a portal link. */
    /** [fallbackUrl]: played instead when [url] fails (catch-up's second link form), without the usual retries first. */
    /** [parallel]: a Plex/Jellyfin/Emby file, fetched over several connections (ParallelDataSource); never an IPTV provider. */
    /** [lengthMs]: catch-up's programme length; the item is cut there (a server's .ts can claim ~25 h, and the bar showed it). */
    fun play(url: String, userAgent: String?, login: Login? = null, vod: Boolean = false, drm: Drm? = null, startMs: Long = 0,
             fallbackUrl: String? = null, parallel: Boolean = false, lengthMs: Long = 0,
             subtitles: List<com.matflixtv.app.data.source.SideSubtitle> = emptyList(), channelAudioDelayMs: Int? = null,
             catchUpRewind: CatchUpRewindConfig? = null, disableLocalTimeshift: Boolean = false,
             autoPlay: Boolean = true, restoreTracks: TrackSelectionParameters? = null) {
        sideSubs = subtitles
        channelDelayMs = channelAudioDelayMs
        fallback = fallbackUrl
        clipMs = lengthMs
        this.parallel = parallel
        val nextDisableLocal = !vod && disableLocalTimeshift
        if (nextDisableLocal != this.localTimeshiftDisabled && url == this.url && !vod) {
            shiftChanged = true
        }
        this.localTimeshiftDisabled = nextDisableLocal
        _live4kRestricted.value = nextDisableLocal
        val nextCatchUp = if (vod) null else catchUpRewind
        if (nextCatchUp?.channelId != this.catchUpRewind?.channelId || (nextCatchUp == null) != (this.catchUpRewind == null)) {
            if (url == this.url && !vod) shiftChanged = true
        }
        this.catchUpRewind = nextCatchUp
        play(url, userAgent, login, vod, drm, guarded = true, startMs, autoPlay = autoPlay, restoreTracks = restoreTracks)
    }
    private var fallback: String? = null
    /** #47: a media server's external subtitle files for the title passed to [play]. */
    private var sideSubs: List<com.matflixtv.app.data.source.SideSubtitle> = emptyList()
    private var clipMs = 0L
    private var parallel = false
    private val readAheadBytes: Long get() {
        val m = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(m)
        return readAheadFor(m.availMem, Runtime.getRuntime().maxMemory())
    }

    /** The playing channel's audio sync changed in the Player menu: applies now (the sink takes it when flushed). */
    fun setChannelAudioDelay(ms: Int?) {
        channelDelayMs = ms
        if (player.isCurrentMediaItemSeekable) player.seekTo(player.currentPosition) else start()
    }

        /** Asked before a provider stream starts (a recording may hold the login's only connection); true = not now. It
     *  gets a retry that plays without asking again. */
    var guard: ((retry: () -> Unit) -> Boolean)? = null

    private fun play(url: String, userAgent: String?, login: Login?, vod: Boolean, drm: Drm?, guarded: Boolean, startMs: Long = 0,
                     autoPlay: Boolean = true, restoreTracks: TrackSelectionParameters? = null) {
        val urlChanged = url != this.url
        if (!urlChanged && player.playbackState != Player.STATE_IDLE && !shiftChanged && !catchUpActive) { player.playWhenReady = autoPlay; return }
        shiftChanged = false
        if (guarded && guard?.invoke { play(url, userAgent, login, vod, drm, guarded = false, startMs, autoPlay = autoPlay, restoreTracks = restoreTracks) } == true) return
        loadGen++
        live4kNotified = false
        _timeshiftLowStorage.value = false
        val loadStartMs = monotonicClockMs()
        _previewLoadState.value = if (!vod) {
            PreviewLoadState(
                generation = loadGen,
                url = url,
                active = true,
                firstFrameRendered = false,
                isRadio = false,
                failed = false,
                startedAtMs = loadStartMs,
                buffering = true,
                paused = false,
            )
        } else {
            PreviewLoadState(generation = loadGen, url = null, active = false)
        }
        resetCatchUpSession(clearConfig = vod)
        startAt = startMs
        handler.removeCallbacks(retry)
        retries = 0; waiting = false
        shiftBroken = false
        hlsForm = HlsForm.NONE; hlsTried = false; hlsPlayed = false
        if (urlChanged) {
            videoRecovery.resetForNewStream()
            videoDecoderName = null
        }
        userPickedAudioTrack = restoreTracks?.overrides?.values?.any { it.type == C.TRACK_TYPE_AUDIO } == true
        adFallbackApplied = false
        adAudioClock.reset()
        firstFrameRendered = false
        firstFrameClock.reset()
        startupDecoderClock.reset()
        // Release the previous live channel cleanly before switching so stale frames and old sockets don't linger.
        if (urlChanged && !vod && this.url != null) {
            player.stop()
            player.clearMediaItems()
        }
        applyDecoder() // a new stream: a pending decoder change takes effect now, before playWhenReady is set on it
        player.playWhenReady = autoPlay
        this.vod = vod
        if (restoreTracks != null) {
            player.trackSelectionParameters = restoreTracks
        } else {
            if (player.trackSelectionParameters.overrides.values.any { it.type == C.TRACK_TYPE_AUDIO }) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
            }
            applySubtitles(player) // a new title follows the setting again, not the last title's subtitles-button choice
        }
        this.url = url
        this.userAgent = userAgent
        this.login = login
        this.drm = drm
        resetFormats()
        Log.i(TAG, "play ${tail(url)}${if (vod) " (vod)" else ""}${drm?.let { " drm=${it.type}" }.orEmpty()}" +
            if (vod && sideSubs.isNotEmpty()) " + ${sideSubs.size} subtitle files ${sideSubs.joinToString { "${it.language}/${it.mime}" }}" else "")
        start()
        stall.reset(if (quickHost != null && host(url) == quickHost) QUICK_STALL_MS else START_STALL_MS)
        frames.reset()
        handler.removeCallbacks(watchdog)
        if (!vod) handler.postDelayed(watchdog, WATCH_MS)
    }

    private val stall = StallClock(START_STALL_MS, STALL_MS)
    /** The provider that last started a channel within [QUICK_MS]. One that does sometimes leaves a request unanswered, and
     *  asking again plays at once (20 Dec: 15 s lost): it gets [QUICK_STALL_MS] for a new channel's first try. */
    private var quickHost: String? = null
    private var startedAt = 0L // of the load under way; 0 once it plays
    private fun host(u: String?) = u?.let { android.net.Uri.parse(it).host }
    // A live stream can freeze with no error (picture and sound stop); loading it again is what fixed it by hand.
    private val watchdog = object : Runnable {
        override fun run() {
            if (url == null || vod) return
            handler.postDelayed(this, WATCH_MS)
            // Paused for as long as is kept: goes on from there, before the picture's place is dropped.
            if (shift != null && !player.playWhenReady) shiftState()?.let { (behind, most) -> if (behind >= most - 5_000 && most > 60_000) { if (shift is Timeshift) shiftTo(0); player.playWhenReady = true } }
            // IDLE = a retry is pending; ENDED = natural archive completion; not playing = paused on purpose; catchUpJob active = awaiting parental PIN or catch-up URL.
            if (catchUpActive && player.playbackState == Player.STATE_ENDED) {
                handleCatchUpStreamEnded()
                frames.reset(); firstFrameClock.reset(); return stall.reset()
            }
            if (catchUpActive && player.currentPosition >= 5_000L) catchUpConsecutiveShortEnds = 0
            if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED || !player.playWhenReady || catchUpJob?.isActive == true) {
                frames.reset(); firstFrameClock.reset(); startupDecoderClock.reset(); adAudioClock.reset(); return stall.reset()
            }
            // Only up to what playing again waits for: a full buffer that doesn't play is a freeze.
            val loaded = if (player.playbackState == Player.STATE_BUFFERING) player.totalBufferedDuration.coerceAtMost(bufferMs(bufferSeconds).second.toLong()) else 0
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val surface = hasValidVideoSurface()
            val vCounters = player.videoDecoderCounters
            val aCounters = player.audioDecoderCounters
            val videoQueued = vCounters?.queuedInputBufferCount ?: 0
            val videoShown = vCounters?.renderedOutputBufferCount ?: 0
            val audioQueued = aCounters?.queuedInputBufferCount ?: 0
            val audioShown = aCounters?.renderedOutputBufferCount ?: 0

            // Empty MPEG-TS audio description track detection: if an AD track produces zero audio packets while
            // video/stream data is flowing, switch to a supported non-AD track instead of stalling in BUFFERING.
            val selectedAudioFormat = player.audioFormat
            val stalledAd = !adFallbackApplied && isStalledEmptyAudioDescriptionTrack(
                selectedAudioIsAd = selectedAudioFormat != null && isAudioDescriptionFormat(selectedAudioFormat),
                audioQueuedInputBuffers = audioQueued,
                audioRenderedOutputBuffers = audioShown,
                videoQueuedInputBuffers = videoQueued,
                videoRenderedOutputBuffers = videoShown,
                totalBufferedMs = player.totalBufferedDuration.coerceAtLeast(0L),
            )
            if (stalledAd) {
                if (adAudioClock.update(0L, nowMs) && maybeSwitchFromAudioDescription(player.currentTracks, forceOnStall = true)) {
                    stall.reset()
                    return
                }
            } else {
                adAudioClock.reset()
            }

            // Hardware video decoder startup stall: decoder accepted input buffers but rendered 0 output frames
            // (often leaving ExoPlayer stuck in STATE_BUFFERING before STATE_READY is ever reached).
            val startupStalled = (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY) &&
                isStartupVideoDecoderStall(
                    decoderName = videoDecoderName,
                    queuedInputBuffers = videoQueued,
                    renderedOutputBuffers = videoShown,
                    firstFrameRendered = firstFrameRendered,
                    hasValidSurface = surface,
                    hasVideoFormat = player.videoFormat != null,
                )
            if (startupStalled) {
                if (startupDecoderClock.update(0L, nowMs)) {
                    if (recoverVideoDecoder("hardware video decoder startup stall (queued=$videoQueued, rendered=0, decoder=$videoDecoderName)")) {
                        return
                    }
                    startupDecoderClock.reset()
                }
            } else {
                startupDecoderClock.reset()
            }

            if (stall.update(player.currentPosition, nowMs, loaded)) {
                Log.w(TAG, "stalled in ${arrayOf("?", "IDLE", "BUFFERING", "READY", "ENDED")[player.playbackState]}, reloading ${tail(url)}: at ${player.currentPosition} ms, ${player.totalBufferedDuration} ms loaded, " +
                    "${player.currentLiveOffset} ms behind live, loading ${player.isLoading}, sound in ${player.audioDecoderCounters?.queuedInputBufferCount} out ${player.audioDecoderCounters?.renderedOutputBufferCount}, " +
                    "pictures in ${player.videoDecoderCounters?.queuedInputBufferCount} out ${player.videoDecoderCounters?.renderedOutputBufferCount}, not ready: " +
                    (0 until player.rendererCount).map(player::getRenderer).filter { it.state != Renderer.STATE_DISABLED && runCatching { !it.isReady }.getOrDefault(true) }.joinToString { it.name })
                if (catchUpActive) {
                    fallbackCatchUpToLocalLive("catch-up stream stalled")
                    return
                }
                if (startupStalled && recoverVideoDecoder("startup stall in BUFFERING with hardware decoder $videoDecoderName")) {
                    return
                }
                markStale()
                if (startedAt > 0) quickHost = null // not so quick after all, until it starts a channel quickly again
                stall.reset() // the reconnect gets the start limit, or a slow provider would be reloaded in a loop
                start()
                return
            }
            logSync()
            // A decoder can stop giving pictures while the sound (and so the position) goes on: black or still for good.
            // Check MovableSurface, SurfaceView, and TextureView so Amlogic and older TV boxes are monitored properly.
            val shown = vCounters?.renderedOutputBufferCount
            if (shown == null || player.videoFormat == null || !surface || player.playbackState != Player.STATE_READY) {
                firstFrameClock.reset()
                return frames.reset()
            }
            val audioRendered = audioShown > 0
            if (!firstFrameRendered && shown == 0) {
                frames.reset()
                if (audioRendered && firstFrameClock.update(0L, nowMs)) {
                    if (!recoverVideoDecoder("no first video frame for ${FIRST_FRAME_STALL_MS / 1000} s while audio plays")) {
                        if (catchUpActive) fallbackCatchUpToLocalLive("catch-up video stalled")
                        else { firstFrameClock.reset(); stall.reset(); start() }
                    }
                }
                return
            }
            firstFrameClock.reset()
            // Once this load has shown a picture it has started: a still picture then gets the freeze limit, not the start one.
            if (frames.update(shown.toLong(), nowMs, started = firstFrameRendered || lastFrame != null)) {
                if (!recoverVideoDecoder("no new picture for ${STALL_MS / 1000} s with sound playing")) {
                    Log.w(TAG, "no new picture for ${STALL_MS / 1000} s with sound playing, reloading ${tail(url)}")
                    frames.reset(); stall.reset()
                    if (catchUpActive) fallbackCatchUpToLocalLive("catch-up frames frozen") else start()
                }
            }
        }
    }
    private val frames = StallClock(START_STALL_MS, STALL_MS)

    /** Loads the current [url]; a portal link is resolved first, and dropped if another stream was asked for meanwhile. */
    private fun start() {
        val url = url ?: return
        val gen = loadGen
        startedAt = android.os.SystemClock.elapsedRealtime()
        resolving?.cancel()
        if (!isStalkerLink(url)) return load(url)
        closeShift()
        player.stop() // the last stream mustn't keep playing (or hold the connection) while the portal answers
        resolving = scope.launch {
            val real = try { resolveLink(url) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                Log.w(TAG, "link not resolved ${tail(url)}: $e")
                if (this@PlayerManager.url != url || gen != loadGen) return@launch
                val message = e.message ?: context.getString(R.string.live_err_no_stream_link)
                val error = PlaybackException(message, StreamProblem(message, e), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                if (waiting) { if (waitForConnection(error)) return@launch; waiting = false; scheduleRetry(); return@launch }
                // In a retry the portal may be down with the stream: keep retrying (asking it again) like any lost stream.
                if ((retries == 0 || !scheduleRetry()) && !waitForConnection(error)) fail(message, e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                return@launch
            }
            if (this@PlayerManager.url == url && gen == loadGen) load(real)
        }
    }

    /** [address]: the saved link, or what a portal link resolved to. */
    private fun load(address: String) {
        val gen = loadGen
        lastFrame = null; loggedLag = null; firstFrameRendered = false; firstFrameClock.reset()
        // Headers on the link (M3U #EXTVLCOPT or Kodi "url|User-Agent=…") win over the playlist's user agent.
        val req = com.matflixtv.app.data.source.streamRequest(if (hlsForm == HlsForm.M3U8_LINK) m3u8Link(address) else address, userAgent, login)
        val asHls = hlsForm != HlsForm.NONE
        // Some providers send live streams in bursts ~10 s apart: Media3's 8 s default dropped the connection in each gap.
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000).setReadTimeoutMs(READ_TIMEOUT_MS)
        req.headers["User-Agent"]?.let { http.setUserAgent(it) }
        (req.headers - "User-Agent").takeIf { it.isNotEmpty() }?.let { http.setDefaultRequestProperties(it) }
        val spec = try { drm?.let(::drmSpec) } catch (e: DrmException) {
            return fail((e.uiText(context) ?: e.message!!), e, PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED)
        }
        // A live .ts stream reconnects by itself when the provider ends or stalls the connection (LiveTsDataSource).
        val liveTs = !asHls && !vod && spec == null && android.net.Uri.parse(req.url).lastPathSegment?.endsWith(".ts", ignoreCase = true) == true
        closeShift()
        closeLive()
        if (!vod) applyDecoder()
        val last = closing
        fun afterLast(f: androidx.media3.datasource.DataSource.Factory) = if (last == null) f else androidx.media3.datasource.DataSource.Factory { AfterClose(f.createDataSource(), last) }
        // Stalker portals' usual link (live.php?…&extension=ts) is one too, for live pause only.
        val shiftTs = liveTs || !asHls && !vod && spec == null && android.net.Uri.parse(req.url).let { it.isHierarchical && it.getQueryParameter("extension").equals("ts", ignoreCase = true) }
        // Live pause (#79) keeps HLS channels too, through a playlist of its own.
        val liveHls = !vod && spec == null && (asHls || androidx.media3.common.util.Util.inferContentType(android.net.Uri.parse(req.url)) == C.CONTENT_TYPE_HLS)
        // When provider catch-up live rewind is active, or local timeshift is disabled (4K live channel),
        // play the original live stream directly without allocating a local timeshift buffer.
        val providerCatchUpMode = !vod && catchUpRewind != null && timeshiftMinutes > 0
        val allowLocalTimeshift = !vod && !localTimeshiftDisabled && !providerCatchUpMode && (shiftTs || liveHls) && timeshiftMinutes > 0 && !shiftBroken
        val keepBytes = if (allowLocalTimeshift) shiftRoom() else 0L
        if (!vod && localTimeshiftDisabled && !providerCatchUpMode && timeshiftMinutes > 0) Log.i(TAG, "live pause: disabled on 4K live channel ${tail(url)}")
        if (allowLocalTimeshift && keepBytes == 0L) {
            Log.i(TAG, "live pause: not enough free storage")
            _timeshiftLowStorage.value = true
        } else if (keepBytes > 0L) {
            _timeshiftLowStorage.value = false
        }
        val upstream = when {
            keepBytes > 0 && liveHls -> {
                val meter = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(context)
                http.setTransferListener(meter)
                lateinit var hls: HlsShift
                hls = HlsShift(newShiftFiles(), afterLast(http), android.net.Uri.parse(req.url), timeshiftMinutes * 60_000L, keepBytes,
                    { meter.bitrateEstimate }, { handler.post { if (shift === hls && gen == loadGen) { Log.i(TAG, "live pause: not on this stream"); start() } } })
                shift = hls.start()
                androidx.media3.datasource.DataSource.Factory { hls.source() }
            }
            keepBytes > 0 -> {
                // #198: the player reads live pause's file, so Stats measures the recording instead.
                // shortcut: HLS live pause isn't counted (Stats leaves the line out), count HlsShift's reads if asked.
                val ts = Timeshift(newShiftFiles(), afterLast { LiveTsDataSource(http.createDataSource().apply { addTransferListener(readCounter) }, retries = 8) }.createDataSource(),
                    androidx.media3.datasource.DataSpec(android.net.Uri.parse(req.url)), timeshiftMinutes * 60_000L, keepBytes).start()
                shift = ts
                shiftBase = null
                androidx.media3.datasource.DataSource.Factory { TimeshiftDataSource(ts, shiftFrom) }
            }
            liveTs -> afterLast { LiveTsDataSource(http.createDataSource()).also { live = it } }
            // A file on a network share playlist (#27), read with that playlist's login.
            req.url.startsWith("smb://") -> { val l = login
                androidx.media3.datasource.DataSource.Factory { com.matflixtv.app.recording.SmbDataSource { com.matflixtv.app.recording.SmbSettings("", "", "", l?.username.orEmpty(), l?.password.orEmpty()) } } }
            parallel && vod && spec == null && req.url.startsWith("http") -> androidx.media3.datasource.DataSource.Factory { ParallelDataSource(http, aheadBytes = readAheadBytes) }
            else -> afterLast(http)
        }
        // #50: a live .ts whose PMT declares no captions (IPTV restreams drop it) got no caption track; HLS already gets CC1.
        val factory = if (vod) DefaultMediaSourceFactory(DefaultDataSource.Factory(context, upstream).setTransferListener(readCounter))
            else DefaultMediaSourceFactory(DefaultDataSource.Factory(context, upstream).setTransferListener(readCounter),
                GuardedExtractors(LIVE_CAPTIONS))
        spec?.let { factory.setDrmSessionManagerProvider(drmSessions(it, http)) }
        // Its own retry only reads the ended buffer's error again (3 s lost on each refused channel): scheduleRetry() opens a new one.
        if (shift is Timeshift) factory.setLoadErrorHandlingPolicy(object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(info: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
        })
        // A stream format with no module in the app (e.g. Smooth Streaming) throws here: report it, don't crash.
        val source = try {
            factory.createMediaSource(mediaItem(if (shift is HlsShift) "${HlsShift.ROOT}/index.m3u8" else req.url, spec, asHls))
        } catch (e: IllegalStateException) {
            Log.w(TAG, "unsupported stream format ${tail(url)}", e)
            return fail(context.getString(R.string.live_err_unsupported_format), e, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
        }
        if (shift is Timeshift) shiftSource = { factory.createMediaSource(mediaItem(req.url, spec)) }
        _shifting.value = shift != null || providerCatchUpMode
        val at = startAt; startAt = 0 // once: a later reload of this stream (retry) is not a resume
        if (at > 0) player.setMediaSource(source, at) else player.setMediaSource(source)
        player.prepare()
    }
    private var startAt = 0L

    /** #79 Live pause: minutes of the channel kept on disk, 0 = off. Applied from settings before live playback starts. */
    var timeshiftMinutes = 0
        // Switched on or off with a channel playing: going back to that channel starts it again, with or without live pause (user, 2 Dec).
        set(v) {
            if (v != field && url != null && !vod) shiftChanged = true
            field = v
            if (v <= 0) {
                stopScan()
                _shifting.value = false
            }
        }
    fun markShiftConfigChanged() { if (url != null && !vod) shiftChanged = true }
    private var shiftChanged = false
    private val shiftDir = java.io.File(context.cacheDir, "timeshift")
    private var shift: LiveBuffer? = null
        set(v) { field = v; _shifting.value = v != null || (!vod && catchUpRewind != null && timeshiftMinutes > 0) }
    private val _shifting = MutableStateFlow(false)
    /** The channel playing can be paused and rewound (either via local buffer or provider catch-up). */
    val shifting: StateFlow<Boolean> = _shifting
    /** Injectable wall clock for deterministic unit/Robolectric testing of live pause and catch-up timing. */
    @androidx.annotation.VisibleForTesting
    internal var wallClockMs: () -> Long = System::currentTimeMillis
    /** True when provider catch-up live rewind is configured for the active live channel (zero local buffer). */
    internal val usingProviderCatchUpRewind: Boolean get() = !vod && catchUpRewind != null && timeshiftMinutes > 0
    /** True when currently playing a provider catch-up stream initiated by live pause/rewind. */
    internal val inProviderCatchUpPlayback: Boolean get() = catchUpActive
    /** Storage failed while saving this stream: it plays without a buffer until another one is asked for. */
    private var shiftBroken = false
    private val _timeshiftLowStorage = MutableStateFlow(false)
    /** True when live pause is enabled for this non-4K channel but low free storage prevented local timeshift buffering. */
    val timeshiftLowStorage: StateFlow<Boolean> = _timeshiftLowStorage
    /** Local timeshift is disabled for the current 4K live channel without mutating [timeshiftMinutes]. */
    private var localTimeshiftDisabled = false
    private var live4kNotified = false
    private val _live4kRestricted = MutableStateFlow(false)
    /** True while the active live channel is identified as 4K/UHD (pre-play metadata or runtime video size). */
    val live4kRestricted: StateFlow<Boolean> = _live4kRestricted
    /** Invoked once per live stream load when decoded video dimensions identify an unlabelled 4K live channel. */
    var onLive4kDetected: ((String?) -> Unit)? = null
    private var catchUpRewind: CatchUpRewindConfig? = null
    private var catchUpActive = false
    private var catchUpStartMs = 0L
    private var catchUpStopMs = 0L
    private var catchUpInitialSeekOffsetMs = 0L
    private var catchUpEverReady = false
    private var catchUpNeedsResumeReload = false
    private var catchUpConsecutiveShortEnds = 0
    private var catchUpLiveLagMs = 0L
    private var catchUpPausedAtMs: Long? = null
    private var catchUpPendingTargetMs: Long? = null
    private var catchUpFallbackUrl: String? = null
    private var catchUpJob: kotlinx.coroutines.Job? = null
    private var shiftFrom = 0L // the byte the player's source starts at, and when that arrived
    private var shiftBase: Long? = null
    private var shiftSource: (() -> androidx.media3.exoplayer.source.MediaSource)? = null

    /** Settings › Playback › Live pause › Save to (#131). Applies from the next stream. */
    var shiftPlace: ShiftPlace = ShiftPlace.Internal
    private fun localShiftDir() = (shiftPlace as? ShiftPlace.Folder)?.let { java.io.File(it.dir, "timeshift") } ?: shiftDir

    /** The last channel's files are still being deleted after a zap: they count as free. */
    private fun shiftRoom(): Long {
        // shortcut: a share's free space isn't asked (a network call, and this runs on the main thread); the minutes are the limit
        // and a full share stops live pause like full storage does. Ask it from the saving thread if shares fill up.
        if (shiftPlace is ShiftPlace.Smb) return 1L shl 40
        val dir = localShiftDir()
        val free = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() }?.usableSpace ?: 0L
        return shiftRoom(free + dir.walkBottomUp().sumOf { it.takeIf(java.io.File::isFile)?.length() ?: 0L })
    }

    private var activeLocalShiftPath: String? = null

    private fun newShiftFiles(): ShiftFiles = when (val p = shiftPlace) {
        is ShiftPlace.Smb -> SmbShiftFiles(p.settings, p.box, "${System.nanoTime()}")
        else -> {
            val base = localShiftDir()
            val dir = java.io.File(base, "${System.nanoTime()}")
            val canonical = canonicalDirKey(dir)
            activeShiftDirs.add(canonical)
            activeLocalShiftPath = canonical
            pruneStaleTimeshiftDirsAsync(base)
            LocalShiftFiles(dir) {
                activeShiftDirs.remove(canonical)
            }
        }
    }

    /** Deletes only confirmed orphaned numeric session directories inside `timeshift/` off the main thread; never touches active players, Multi-Watch tiles, or recordings. */
    private fun pruneStaleTimeshiftDirsAsync(base: java.io.File) {
        if (!pruningShiftDirs.compareAndSet(false, true)) return
        val activeSnapshot = activeShiftDirs.toSet()
        Thread({
            try {
                val orphans = findOrphanedTimeshiftDirs(
                    base = base,
                    activeCanonicalPaths = activeSnapshot,
                    nowMs = System.currentTimeMillis(),
                    minOrphanAgeMs = STALE_TIMESHIFT_DIR_AGE_MS,
                )
                orphans.forEach { orphan ->
                    // Re-check live registry immediately before deletion in case another player started concurrently.
                    if (canonicalDirKey(orphan) !in activeShiftDirs) {
                        runCatching { orphan.deleteRecursively() }
                    }
                }
            } finally {
                pruningShiftDirs.set(false)
            }
        }, "timeshift-prune").apply { isDaemon = true; start() }
    }

    /** Redacted player diagnostics snapshot (safe to call from diagnostics builder on IO thread). */
    fun diagnosticsSummary(): PlayerDiagnostics {
        val dirBytes = runCatching {
            localShiftDir().takeIf { it.exists() }?.walkBottomUp()?.sumOf { it.takeIf(java.io.File::isFile)?.length() ?: 0L } ?: 0L
        }.getOrDefault(0L)
        val stateName = runCatching {
            arrayOf("?", "IDLE", "BUFFERING", "READY", "ENDED").getOrElse(player.playbackState) { "?" }
        }.getOrDefault("?")
        return PlayerDiagnostics(
            active = url != null,
            vod = vod,
            playbackState = stateName,
            videoDecoder = videoDecoderName,
            audioDecoder = audioDecoderName,
            movableSurface = moving != null,
            shifting = _shifting.value,
            timeshiftMinutes = timeshiftMinutes,
            timeshiftLowStorage = _timeshiftLowStorage.value,
            live4kRestricted = _live4kRestricted.value,
            bufferSeconds = bufferSeconds,
            shiftDirBytes = dirBytes,
        )
    }

    /** The live .ts connection the player reads without live pause. */
    @Volatile private var live: LiveTsDataSource? = null
    /** Closes the last stream's connection; the next stream opens after it ([AfterClose]). */
    private var closing: Thread? = null
    /** The player only interrupts its loader, which doesn't end a read blocked in the socket. */
    private fun closeLive() { live?.let { l -> closing = Thread({ runCatching { l.close() } }, "live-close").apply { isDaemon = true; start() } }; live = null }

    private fun closeShift() {
        stopScan()
        val hadShift = shift != null
        shift?.let {
            if (it.broken) {
                Log.w(TAG, "live pause: can't be kept, playing without it")
                shiftBroken = true
                _timeshiftLowStorage.value = true
            }
            closing = it.close()
        }
        if (!hadShift) {
            activeLocalShiftPath?.let { activeShiftDirs.remove(it) }
        }
        activeLocalShiftPath = null
        shift = null; shiftSource = null; shiftBase = null; shiftFrom = 0
    }

    private fun resetCatchUpSession(clearConfig: Boolean) {
        catchUpJob?.cancel(); catchUpJob = null
        catchUpActive = false
        catchUpStartMs = 0L
        catchUpStopMs = 0L
        catchUpInitialSeekOffsetMs = 0L
        catchUpEverReady = false
        catchUpNeedsResumeReload = false
        catchUpConsecutiveShortEnds = 0
        catchUpLiveLagMs = 0L
        catchUpPausedAtMs = null
        catchUpPendingTargetMs = null
        catchUpFallbackUrl = null
        if (clearConfig) catchUpRewind = null
    }

    private fun currentCatchUpPlayhead(now: Long): Long? {
        val cu = catchUpRewind ?: return null
        if (!usingProviderCatchUpRewind) return null
        val oldest = now - cu.windowMs
        catchUpPendingTargetMs?.let { return it.coerceIn(oldest, now) }
        if (catchUpActive) {
            val raw = if (!player.playWhenReady && catchUpPausedAtMs != null) {
                catchUpPausedAtMs!!
            } else {
                catchUpStartMs + player.currentPosition.coerceAtLeast(0L)
            }
            return raw.coerceIn(oldest, now)
        }
        val liveAt = catchUpPausedAtMs ?: (now - catchUpLiveLagMs)
        return liveAt.coerceIn(oldest, now)
    }

    /** Current wall-clock archive playhead while playing a provider catch-up live-rewind stream, or null when live. */
    internal fun currentCatchUpPlayheadMs(now: Long = wallClockMs()): Long? =
        if (catchUpActive) currentCatchUpPlayhead(now) else null

    /** Actual provider archive start timestamp of the active catch-up segment (0 when live). */
    @androidx.annotation.VisibleForTesting
    internal val activeCatchUpSegmentStartMs: Long get() = if (catchUpActive) catchUpStartMs else 0L

    /** Requested stop timestamp of the active catch-up segment (0 when live). */
    @androidx.annotation.VisibleForTesting
    internal val activeCatchUpSegmentStopMs: Long get() = if (catchUpActive) catchUpStopMs else 0L

    /** When what is on screen arrived. */
    private fun shiftPlayhead(): Long? = (shiftBase ?: (shift as? Timeshift)?.began)?.plus(player.currentPosition)

    /** How far behind live the picture is, and how far back it can go (both ms behind now); null = no live pause here. */
    fun shiftState(now: Long = wallClockMs()): Pair<Long, Long>? {
        if (timeshiftMinutes <= 0) return null
        val cu = catchUpRewind
        if (usingProviderCatchUpRewind && cu != null) {
            val at = currentCatchUpPlayhead(now) ?: return null
            return (now - at).coerceAtLeast(0L) to cu.windowMs
        }
        (shift as? HlsShift)?.let { s ->
            val w = hlsWindow() ?: return null
            // The player's normal place is three segments from the end, and the end is up to one old.
            val most = w.durationMs + (now - s.edgeAt) - 4 * s.targetMs
            return (most - player.currentPosition).coerceAtLeast(0) to most.coerceAtLeast(0)
        }
        val at = shiftPlayhead() ?: return null
        return (now - at).coerceAtLeast(0) to (now - ((shift as? Timeshift)?.oldest ?: return null))
    }

    fun shiftPause(on: Boolean) {
        if (timeshiftMinutes <= 0) return
        val cu = catchUpRewind
        if (usingProviderCatchUpRewind && cu != null) {
            val now = wallClockMs()
            stopScan()
            if (on) {
                if (catchUpPausedAtMs == null) catchUpPausedAtMs = currentCatchUpPlayhead(now) ?: now
                player.playWhenReady = false
                view?.keepScreenOn = true
                return
            }
            val pending = catchUpPendingTargetMs
            val pausedAt = catchUpPausedAtMs
            val readyWithBuffer = !catchUpNeedsResumeReload && player.playbackState == Player.STATE_READY
            val action = computeCatchUpResumeAction(
                nowMs = now,
                pausedAtMs = pausedAt,
                pendingTargetMs = pending,
                windowMs = cu.windowMs,
                inCatchUpPlayback = catchUpActive,
                playerReadyWithBuffer = readyWithBuffer,
                liveBufferedMs = player.totalBufferedDuration.coerceAtLeast(0L),
                granularityMs = cu.granularityMs,
                minCatchUpBehindMs = CATCHUP_MIN_BEHIND_MS,
            )
            catchUpPendingTargetMs = null
            catchUpPausedAtMs = null
            catchUpNeedsResumeReload = false
            when (action) {
                CatchUpResumeAction.ResumeInPlace -> {
                    if (!catchUpActive && pausedAt != null) {
                        val buffered = player.totalBufferedDuration.coerceAtLeast(0L)
                        val elapsed = (now - pausedAt).coerceAtLeast(0L)
                        catchUpLiveLagMs = if (buffered > 0L) minOf(elapsed, buffered) else elapsed
                    }
                    player.playWhenReady = true
                }
                CatchUpResumeAction.ReconnectLive -> shiftToLive()
                is CatchUpResumeAction.OpenCatchUp -> seekCatchUpToTime(action.targetMs, nowMs = now)
            }
            return
        }
        if (shift == null) return
        stopScan()
        player.playWhenReady = !on
        view?.keepScreenOn = true // the screensaver would stop the app, and the buffer with it
    }

    /** Moves the picture by [ms] (- = back), within what is kept; forward at most to live. */
    /** #202 Settings › Playback skip steps, ms (0 = the place's own default), and FF/RW stepping in live pause. */
    var skipForwardMs = 0L
    var skipBackMs = 0L
    var mediaKeysSkip = false
    fun skipMs(dir: Int, default: Long) = (if (dir > 0) skipForwardMs else skipBackMs).takeIf { it > 0 } ?: default

    fun shiftBy(ms: Long) {
        if (timeshiftMinutes <= 0) return
        stopScan()
        moveBy(ms)
    }
    private fun moveBy(ms: Long) {
        val cu = catchUpRewind
        if (usingProviderCatchUpRewind && cu != null) {
            val now = wallClockMs()
            val cur = currentCatchUpPlayhead(now) ?: now
            val target = computeCatchUpSeekTarget(now, cur, ms, cu.windowMs, minCatchUpBehindMs = CATCHUP_MIN_BEHIND_MS)
            // While paused, step the target timestamp locally and open a single catch-up stream on resume.
            if (!player.playWhenReady) {
                when (target) {
                    CatchUpSeekTarget.ToLive -> {
                        catchUpPendingTargetMs = null
                        catchUpPausedAtMs = now
                    }
                    is CatchUpSeekTarget.AtTime -> {
                        catchUpPendingTargetMs = target.targetMs
                        catchUpPausedAtMs = target.targetMs
                    }
                }
                return
            }
            catchUpPendingTargetMs = null
            catchUpPausedAtMs = null
            when (target) {
                CatchUpSeekTarget.ToLive -> shiftToLive()
                is CatchUpSeekTarget.AtTime -> {
                    // If already inside an open catch-up stream and the target is within its seekable range, seek locally first.
                    val dur = player.duration.takeIf { it > 0 && it != C.TIME_UNSET }
                    val localPos = target.targetMs - catchUpStartMs
                    val canSeekLocally = catchUpActive && !catchUpNeedsResumeReload && player.isCurrentMediaItemSeekable &&
                        localPos >= 0L && (dur == null || localPos < dur - 2_000L)
                    if (canSeekLocally) {
                        if (!cu.parentalEnabled()) {
                            player.seekTo(localPos)
                            stall.reset(); frames.reset()
                        } else {
                            val gen = loadGen
                            catchUpJob?.cancel()
                            catchUpJob = scope.launch {
                                val allowed = try {
                                    cu.allowPlayback(target.targetMs)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Log.w(TAG, "catch-up parental check failed: $e")
                                    false
                                }
                                if (gen != loadGen || catchUpRewind !== cu || !catchUpActive) return@launch
                                if (allowed) {
                                    player.seekTo(localPos)
                                    stall.reset(); frames.reset()
                                }
                            }
                        }
                    } else {
                        seekCatchUpToTime(target.targetMs, nowMs = now)
                    }
                }
            }
            return
        }
        if (shift is HlsShift) return hlsSeek(player.currentPosition + ms)
        shiftPlayhead()?.let { shiftTo(it + ms) }
    }
    fun shiftToLive() {
        if (timeshiftMinutes <= 0) return
        stopScan()
        val cu = catchUpRewind
        if (usingProviderCatchUpRewind && cu != null) {
            val wasCatchUp = catchUpActive
            val needReload = catchUpActive || catchUpJob != null || catchUpNeedsResumeReload ||
                catchUpLiveLagMs > 0L || player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED
            resetCatchUpSession(clearConfig = false)
            if (needReload) {
                if (wasCatchUp && cu.parentalEnabled()) {
                    val gen = loadGen
                    val now = wallClockMs()
                    player.stop()
                    player.clearMediaItems()
                    closeLive()
                    catchUpJob = scope.launch {
                        val allowed = try {
                            cu.allowPlayback(now)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "catch-up live return parental check failed: $e")
                            false
                        }
                        if (gen != loadGen || catchUpRewind !== cu) return@launch
                        if (allowed) {
                            player.playWhenReady = true
                            start()
                        } else {
                            cu.onParentalDenied()
                        }
                    }
                    return
                }
                player.stop()
                player.clearMediaItems()
                closeLive()
                player.playWhenReady = true
                start()
            } else {
                player.playWhenReady = true
            }
            return
        }
        if (shift is HlsShift) hlsSeek(Long.MAX_VALUE) else shiftTo(Long.MAX_VALUE)
        player.playWhenReady = true
    }

    /**
     * Handles natural `STATE_ENDED` of a provider catch-up live-rewind stream: continues seamlessly
     * into the next archive segment while behind live, or returns automatically to live playback at
     * the live edge without falsely marking catch-up as failed.
     */
    @androidx.annotation.VisibleForTesting
    internal fun handleCatchUpStreamEnded(
        nowMs: Long = wallClockMs(),
        playedPositionMs: Long = player.currentPosition.coerceAtLeast(0L),
        everReady: Boolean = catchUpEverReady,
    ) {
        if (!catchUpActive || vod) return
        val cu = catchUpRewind ?: return
        if (!player.playWhenReady) {
            if (catchUpPausedAtMs == null) catchUpPausedAtMs = currentCatchUpPlayhead(nowMs) ?: nowMs
            catchUpNeedsResumeReload = true
            return
        }
        val posMs = playedPositionMs.coerceAtLeast(0L)
        val action = resolveCatchUpStreamEnd(
            nowMs = nowMs,
            segmentStartMs = catchUpStartMs,
            segmentStopMs = catchUpStopMs,
            playedPositionMs = posMs,
            everReady = everReady,
            consecutiveShortEnds = catchUpConsecutiveShortEnds,
            granularityMs = cu.granularityMs,
            liveEdgeMarginMs = CATCHUP_LIVE_EDGE_MARGIN_MS,
        )
        when (action) {
            CatchUpEndAction.ReturnToLive -> {
                Log.i(TAG, "catch-up live rewind reached live edge, returning to live ${tail(url)}")
                catchUpConsecutiveShortEnds = 0
                shiftToLive()
            }
            is CatchUpEndAction.ContinueSegment -> {
                val advancedMs = action.nextStartMs - catchUpStartMs
                if (posMs < 5_000L && !everReady) catchUpConsecutiveShortEnds++
                else if (posMs in 1L..4_999L && advancedMs < 15_000L) catchUpConsecutiveShortEnds++
                else catchUpConsecutiveShortEnds = 0
                Log.i(TAG, "catch-up live rewind segment completed, continuing at ${(nowMs - action.nextStartMs) / 1000} s behind ${tail(url)}")
                seekCatchUpToTime(action.nextStartMs, nowMs = nowMs, fromSegmentEnd = true)
            }
            CatchUpEndAction.FallbackToLocal -> {
                fallbackCatchUpToLocalLive("catch-up segment ended prematurely without playback")
            }
        }
    }

    private fun seekCatchUpToTime(targetMs: Long, nowMs: Long = wallClockMs(), fromSegmentEnd: Boolean = false) {
        val cu = catchUpRewind ?: return
        val gen = loadGen
        val request = computeCatchUpSegmentRequest(
            nowMs = nowMs,
            desiredTargetMs = targetMs,
            windowMs = cu.windowMs,
            chunkMs = CATCHUP_CHUNK_MS,
            granularityMs = cu.granularityMs,
            minCatchUpBehindMs = CATCHUP_MIN_BEHIND_MS,
        )
        val checkParental = cu.parentalEnabled()
        val wasPlaying = player.playWhenReady
        catchUpJob?.cancel()
        catchUpPausedAtMs = null
        catchUpNeedsResumeReload = false
        catchUpLiveLagMs = 0L
        catchUpPendingTargetMs = request.effectivePlayStartMs
        catchUpFallbackUrl = null
        if (checkParental) {
            // Pause while awaiting parental verification so locked content cannot play, without tearing down
            // the current unlocked stream prematurely if the user cancels the PIN prompt.
            player.playWhenReady = false
        } else {
            // Stop live or previous catch-up stream BEFORE opening the new catch-up stream (single provider connection).
            player.stop()
            player.clearMediaItems()
            closeLive()
        }
        Log.i(TAG, "catch-up live rewind: seeking to ${(nowMs - request.effectivePlayStartMs) / 1000} s behind (archive start ${(nowMs - request.actualStartMs) / 1000} s, offset ${request.initialSeekOffsetMs / 1000} s) ${tail(url)}")
        catchUpJob = scope.launch {
            if (checkParental) {
                val allowed = try {
                    cu.allowPlayback(request.effectivePlayStartMs)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "catch-up live rewind parental check failed: $e")
                    false
                }
                if (gen != loadGen || catchUpRewind !== cu) return@launch
                if (!allowed) {
                    // Parental denial is not a provider error: do not mark catch-up failed or fall back to local buffer.
                    catchUpPendingTargetMs = null
                    if (fromSegmentEnd) {
                        resetCatchUpSession(clearConfig = false)
                        player.stop()
                        player.clearMediaItems()
                        closeLive()
                        cu.onParentalDenied()
                    } else {
                        player.playWhenReady = wasPlaying
                    }
                    return@launch
                }
                // Approved: now stop live or previous catch-up stream BEFORE opening the new catch-up stream.
                player.stop()
                player.clearMediaItems()
                closeLive()
            }
            val links = try {
                kotlinx.coroutines.withTimeoutOrNull(CATCHUP_RESOLVE_TIMEOUT_MS) {
                    cu.resolveUrls(request.actualStartMs, request.requestStopMs)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "catch-up live rewind link build failed: $e")
                null
            }
            if (gen != loadGen || catchUpRewind !== cu) return@launch
            if (links.isNullOrEmpty()) {
                fallbackCatchUpToLocalLive("no catch-up URLs returned")
                return@launch
            }
            catchUpStartMs = request.actualStartMs
            catchUpStopMs = request.requestStopMs
            catchUpInitialSeekOffsetMs = request.initialSeekOffsetMs
            catchUpEverReady = false
            catchUpPendingTargetMs = null
            catchUpActive = true
            catchUpFallbackUrl = links.getOrNull(1)
            openCatchUpStream(links.first(), gen, initialSeekOffsetMs = request.initialSeekOffsetMs)
        }
    }

    private fun openCatchUpStream(address: String, gen: Long, initialSeekOffsetMs: Long = 0L) {
        if (gen != loadGen) return
        lastFrame = null; loggedLag = null; firstFrameRendered = false; firstFrameClock.reset()
        val req = com.matflixtv.app.data.source.streamRequest(address, userAgent, login)
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000).setReadTimeoutMs(READ_TIMEOUT_MS)
        req.headers["User-Agent"]?.let { http.setUserAgent(it) }
        (req.headers - "User-Agent").takeIf { it.isNotEmpty() }?.let { http.setDefaultRequestProperties(it) }
        val spec = try { drm?.let(::drmSpec) } catch (_: DrmException) { null }
        closeLive()
        applyDecoder()
        val last = closing
        val upstream = if (last == null) http else androidx.media3.datasource.DataSource.Factory { AfterClose(http.createDataSource(), last) }
        val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, upstream).setTransferListener(readCounter), GuardedExtractors(LIVE_CAPTIONS))
        spec?.let { factory.setDrmSessionManagerProvider(drmSessions(it, http)) }
        val source = try {
            factory.createMediaSource(mediaItem(req.url, spec))
        } catch (e: IllegalStateException) {
            Log.w(TAG, "catch-up live rewind unsupported format", e)
            fallbackCatchUpToLocalLive("unsupported catch-up format")
            return
        }
        player.playWhenReady = true
        if (initialSeekOffsetMs > 0L) player.setMediaSource(source, initialSeekOffsetMs)
        else player.setMediaSource(source)
        player.prepare()
        stall.reset(START_STALL_MS)
        frames.reset()
    }

    /**
     * Bounded, single-shot fallback when provider catch-up fails: marks the channel as failed for
     * catch-up in this session, clears catch-up mode, and resumes live playback with local timeshift
     * buffering enabled going forward (never loops or leaves a broken error screen).
     */
    private fun fallbackCatchUpToLocalLive(reason: String) {
        val cu = catchUpRewind
        val targetMode = if (localTimeshiftDisabled) "direct live playback (4K)" else "live + local buffer"
        Log.w(TAG, "catch-up live rewind failed ($reason) for ${tail(url)}; falling back to $targetMode")
        resetCatchUpSession(clearConfig = true)
        cu?.onFailed?.invoke()
        if (url == null) return
        retries = 0
        waiting = false
        _errors.tryEmit(null)
        player.stop()
        player.clearMediaItems()
        closeLive()
        player.playWhenReady = true
        start()
    }

    private val _scan = MutableStateFlow(0)
    /** Rewind (-) or fast-forward (+) speed, 0 = none (user, 2 Dec: instead of 30 s jumps). */
    val scan: StateFlow<Int> = _scan

    /** A press of rewind ([dir] -1) or fast-forward (+1): 2x, then 3x, 4x. */
    fun shiftScan(dir: Int) = setScan(nextScan(_scan.value, dir))

    /** Held: [speed] (signed) until let go, then plays on from there. */
    /** #140: rewinding live reached the oldest moment kept ([behindMs] behind live; 0 = no live pause): the guide's catch-up takes over. */
    var onRewindPastStart: ((behindMs: Long) -> Unit)? = null

    fun setScan(speed: Int) {
        if (timeshiftMinutes <= 0) {
            stopScan()
            return
        }
        if (usingProviderCatchUpRewind) {
            handler.removeCallbacks(scanTick)
            val prevSpeed = _scan.value
            _scan.value = speed
            if (speed == 0) {
                player.setPlaybackSpeed(1f)
                val pending = catchUpPendingTargetMs
                if (pending != null && prevSpeed < 0) {
                    catchUpPendingTargetMs = null
                    seekCatchUpToTime(pending)
                } else {
                    player.playWhenReady = true
                }
                return
            }
            if (speed > 0) {
                if (!catchUpActive) {
                    _scan.value = 0
                    shiftToLive()
                    return
                }
                player.setPlaybackSpeed(speed.toFloat())
                player.playWhenReady = true
                handler.postDelayed(scanTick, SCAN_TICK_MS)
                return
            }
            // speed < 0: visually scrub wall-clock timestamp smoothly while paused, then commit once when released/stopped.
            player.setPlaybackSpeed(1f)
            player.playWhenReady = false
            val now = wallClockMs()
            val cur = currentCatchUpPlayhead(now) ?: now
            scanAt = cur
            catchUpPendingTargetMs = cur
            handler.postDelayed(scanTick, SCAN_TICK_MS)
            return
        }
        if (shift == null) { if (speed < 0 && !vod && !localTimeshiftDisabled) onRewindPastStart?.invoke(0); return }
        handler.removeCallbacks(scanTick)
        _scan.value = speed
        // Forward plays faster; back can't be played, so it steps back each tick while paused.
        player.setPlaybackSpeed(if (speed > 0) speed.toFloat() else 1f)
        player.playWhenReady = speed >= 0
        // Each step aims from here: one from where the last landed would add up the cut points it lands on (5x for 2x).
        scanAt = if (speed < 0) (if (shift is HlsShift) player.currentPosition else shiftPlayhead()) else null
        if (speed != 0) handler.postDelayed(scanTick, SCAN_TICK_MS)
    }

    private var scanAt: Long? = null

    private fun stopScan() {
        if (_scan.value == 0) return
        handler.removeCallbacks(scanTick); _scan.value = 0; player.setPlaybackSpeed(1f)
    }

    private val scanTick = object : Runnable {
        override fun run() {
            if (timeshiftMinutes <= 0) return stopScan()
            val speed = _scan.value
            val (behind, most) = shiftState() ?: return setScan(0)
            if (usingProviderCatchUpRewind) {
                if (speed > 0 && behind <= LIVE_MS + SCAN_TICK_MS * speed) { shiftToLive(); return }
                if (speed < 0) {
                    val cu = catchUpRewind ?: return setScan(0)
                    val now = wallClockMs()
                    val stepMs = speed * SCAN_TICK_MS * 4L // smooth scrubbing through catch-up archive
                    val next = ((scanAt ?: now) + stepMs).coerceAtLeast(now - cu.windowMs)
                    scanAt = next
                    catchUpPendingTargetMs = next
                    if (now - next >= cu.windowMs) { setScan(0); return }
                }
                handler.postDelayed(this, SCAN_TICK_MS)
                return
            }
            // At live, or at the oldest kept: plays on normally from there.
            if (speed < 0 && behind >= most - 5_000) { setScan(0); onRewindPastStart?.invoke(behind); return }
            if (speed > 0 && behind <= LIVE_MS + SCAN_TICK_MS * speed) return setScan(0)
            if (speed < 0) scanAt?.let { at -> (at + speed * SCAN_TICK_MS).also { scanAt = it; if (shift is HlsShift) hlsSeek(it) else shiftTo(it) } }
            handler.postDelayed(this, SCAN_TICK_MS)
        }
    }

    /** The live window the player has of an HLS channel: everything kept. */
    private fun hlsWindow(): androidx.media3.common.Timeline.Window? =
        player.currentTimeline.takeIf { !it.isEmpty }?.getWindow(0, androidx.media3.common.Timeline.Window())?.takeIf { it.isLive && it.durationMs != C.TIME_UNSET }

    private fun hlsSeek(to: Long) {
        val w = hlsWindow() ?: return
        // Not the very oldest segment: it may be dropped before it is read.
        val oldest = (shift as HlsShift).targetMs
        if (to >= w.defaultPositionMs) player.seekToDefaultPosition() else player.seekTo(to.coerceAtLeast(minOf(oldest, w.defaultPositionMs)))
        stall.reset(); frames.reset()
        Log.i(TAG, "live pause: ${(shiftState()?.first ?: 0) / 1000} s behind ${tail(url)}")
    }

    private fun shiftTo(time: Long) {
        val s = shift as? Timeshift ?: return
        val live = System.currentTimeMillis() - LIVE_MS // enough data to start at once
        val (offset, at) = s.at(time.coerceAtMost(live)) ?: return
        shiftFrom = offset; shiftBase = at
        Log.i(TAG, "live pause: ${(System.currentTimeMillis() - at) / 1000} s behind ${tail(url)}")
        player.setMediaSource((shiftSource ?: return)())
        player.prepare()
        stall.reset(); frames.reset()
    }

    /** Ends the start of the current stream with [message] shown to the user (see [StreamProblem]). */
    private fun fail(message: String, cause: Throwable?, code: Int) {
        val err = PlaybackException(message, StreamProblem(message, cause), code)
        val classified = if (!vod) classifyLivePlaybackError(err) else null
        url = null
        _previewLoadState.value = PreviewLoadState(
            generation = loadGen,
            url = null,
            active = false,
            failed = true,
            liveError = classified,
        )
        resetCatchUpSession(clearConfig = true)
        closeShift()
        player.stop(); player.clearMediaItems()
        _errors.tryEmit(err)
    }

    private fun mediaItem(uri: String, spec: DrmSpec?, asHls: Boolean = false): MediaItem = MediaItem.Builder().setUri(uri).apply {
        if (asHls) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        if (vod && sideSubs.isNotEmpty()) setSubtitleConfigurations(sideSubs.map {
            MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(withLogin(it.url, login))).setMimeType(it.mime)
                .setLanguage(it.language).setLabel(it.label).build()
        })
        if (clipMs > 0) setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setEndPositionMs(clipMs).build())
        spec ?: return@apply
        setDrmConfiguration(MediaItem.DrmConfiguration.Builder(if (spec.scheme == DrmScheme.WIDEVINE) C.WIDEVINE_UUID else C.CLEARKEY_UUID).apply {
            // The playlist's licence server wins over one named in the manifest, as in Kodi.
            spec.licenseUrl?.let { setLicenseUri(it); setForceDefaultLicenseUri(true) }
            setLicenseRequestHeaders(spec.headers)
        }.build())
    }.build()

    /** ClearKey keys from the playlist are answered locally; a licence server is asked with the stream's headers. */
    private fun drmSessions(spec: DrmSpec, http: DefaultHttpDataSource.Factory): DrmSessionManagerProvider =
        spec.keysJson?.let { keys ->
            DrmSessionManagerProvider {
                DefaultDrmSessionManager.Builder().setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .build(LocalMediaDrmCallback(keys.toByteArray()))
            }
        } ?: DefaultDrmSessionManagerProvider().apply { setDrmHttpDataSourceFactory(http) }

    /** Network-share login for smb:// recordings (set by the app container). */
    var smbSettings: () -> com.matflixtv.app.recording.SmbSettings = { com.matflixtv.app.recording.SmbSettings("", "", "", "", "") }

    /** A recording (file path or smb://) from [startMs]; no guard: it uses no provider connection. */
    /** The server recording playing ([url], its headers), so a reload sends them again. */
    private var serverRecording: Pair<String, Map<String, String>>? = null

    /** A recording: a file here, on the SMB share, or (with [headers]) a Dispatcharr server's http(s) file. */
    fun playRecording(
        location: String,
        startMs: Long,
        headers: Map<String, String> = emptyMap(),
        autoPlay: Boolean = true,
        restoreTracks: TrackSelectionParameters? = null,
    ) {
        loadGen++
        _previewLoadState.value = PreviewLoadState(generation = loadGen, url = null, active = false)
        _timeshiftLowStorage.value = false
        fallback = null; clipMs = 0; channelDelayMs = null
        localTimeshiftDisabled = false; live4kNotified = false; _live4kRestricted.value = false
        handler.removeCallbacks(retry)
        resolving?.cancel()
        retries = 0; waiting = false
        applyDecoder()
        player.playWhenReady = autoPlay
        this.vod = true
        if (restoreTracks != null) {
            player.trackSelectionParameters = restoreTracks
        } else {
            applySubtitles(player)
        }
        this.url = location
        this.userAgent = null
        this.login = null
        this.drm = null
        closeShift()
        resetFormats()
        val smb = location.startsWith("smb://")
        val web = location.startsWith("http://") || location.startsWith("https://")
        serverRecording = if (web) location to headers else null
        val factory: androidx.media3.datasource.DataSource.Factory = when {
            smb -> androidx.media3.datasource.DataSource.Factory { com.matflixtv.app.recording.SmbDataSource(smbSettings) }
            // No redirects across http/https; the key header is never put in the URL.
            // shortcut: a same-protocol redirect to another host would still carry the key (Dispatcharr serves the file itself); upgrade to an OkHttp data source with redirects off if it ever redirects.
            web -> androidx.media3.datasource.DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers).setAllowCrossProtocolRedirects(false)
            else -> DefaultDataSource.Factory(context)
        }
        val uri = if (smb || web) android.net.Uri.parse(location) else android.net.Uri.fromFile(java.io.File(location))
        player.setMediaSource(androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri)))
        player.prepare()
        if (startMs > 0) player.seekTo(startMs)
    }

    private fun reload(
        u: String,
        userAgent: String?,
        login: Login?,
        vod: Boolean,
        drm: Drm?,
        positionMs: Long?,
        disableLocalTimeshift: Boolean = false,
        autoPlay: Boolean = true,
        restoreTracks: TrackSelectionParameters? = null,
        fallbackUrl: String? = null,
        parallel: Boolean = false,
        lengthMs: Long = 0,
        subtitles: List<com.matflixtv.app.data.source.SideSubtitle> = emptyList(),
        channelAudioDelayMs: Int? = null,
    ) {
        val server = serverRecording?.takeIf { it.first == u }
        if (server != null) playRecording(u, positionMs ?: 0, server.second, autoPlay = autoPlay, restoreTracks = restoreTracks)
        else if (com.matflixtv.app.recording.isRecordingLocation(u)) playRecording(u, positionMs ?: 0, autoPlay = autoPlay, restoreTracks = restoreTracks)
        else play(
            u, userAgent, login, vod, drm,
            startMs = positionMs ?: 0,
            fallbackUrl = fallbackUrl,
            parallel = parallel,
            lengthMs = lengthMs,
            subtitles = subtitles,
            channelAudioDelayMs = channelAudioDelayMs,
            disableLocalTimeshift = disableLocalTimeshift,
            autoPlay = autoPlay,
            restoreTracks = restoreTracks,
        )
    }

    private var layoutSurface: android.view.View? = null
    private val surfaceLayoutListener = android.view.View.OnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
        if (r - l != or - ol || b - t != ob - ot) v.post(v::invalidate)
    }

    private fun detachSurfaceLayoutListener() {
        layoutSurface?.removeOnLayoutChangeListener(surfaceLayoutListener)
        layoutSurface = null
    }

    /** Moves the player to [view] without re-preparing, so playback continues uninterrupted. */
    fun attach(view: PlayerView) {
        Log.i(TAG, "attach ${view.hashCode()} (was ${this.view?.hashCode()}, window ${view.isAttachedToWindow})")
        if (this.view === view) return
        // Compose sizes the view while drawing, after the pre-draw where a SurfaceView makes its surface: on a still screen no next
        // frame came, and full screen stayed black until a key (2 Dec). A size change asks for that frame.
        detachSurfaceLayoutListener()
        view.videoSurfaceView?.let { sv ->
            sv.addOnLayoutChangeListener(surfaceLayoutListener)
            layoutSurface = sv
        }
        attachedAt = android.os.SystemClock.elapsedRealtime()
        show(this.view, view)
        this.view?.keepScreenOn = false
        this.view = view
        view.keepScreenOn = player.isPlaying
    }

    private var moving: MovableSurface? = null
    private fun show(old: PlayerView?, new: PlayerView) {
        val target = new.videoSurfaceView as? android.view.SurfaceView
        if (!MovableSurface.needed || target == null) {
            if (old != null && needsSurfaceSwitchCodecReset(videoDecoderName, android.os.Build.VERSION.SDK_INT, usingMovableSurface = false)) {
                (old.videoSurfaceView as? android.view.SurfaceView)?.let { player.clearVideoSurfaceView(it) }
                firstFrameRendered = false
                firstFrameClock.reset()
                startupDecoderClock.reset()
            }
            return PlayerView.switchTargetView(player, old, new)
        }
        val m = moving ?: MovableSurface().also { moving = it }
        new.player = KeepsSurface(player)
        old?.player = null
        m.moveTo(target)
        player.setVideoSurface(m.surface) // also when it's the same one: the new view then hears of the picture and opens
    }

    fun detach(view: PlayerView) {
        Log.i(TAG, "detach ${view.hashCode()} (current ${this.view?.hashCode()})")
        if (this.view !== view) return
        detachSurfaceLayoutListener()
        view.player = null
        if (moving != null) player.clearVideoSurface()
        view.keepScreenOn = false
        this.view = null
    }

    /** Stops the TV screensaver (which would also stop playback via onStop) only while video plays. */
    fun onPlayingChanged(isPlaying: Boolean) { view?.keepScreenOn = isPlaying || (shift != null || usingProviderCatchUpRewind) && !player.playWhenReady }

    /** The stream playing now, or the one [toForeground] will resume. */
    val currentUrl: String? get() = url ?: resume?.url

    /** True while a seekable non-live stream (movie, series episode, recording, or historical catch-up) is loaded. */
    val isVodPlaying: Boolean get() = url != null && vod

    private data class Resume(
        val url: String,
        val userAgent: String?,
        val login: Login?,
        val positionMs: Long?,
        val vod: Boolean,
        val drm: Drm?,
        val catchUpRewind: CatchUpRewindConfig? = null,
        val disableLocalTimeshift: Boolean = false,
        val playWhenReady: Boolean = true,
        val trackSelection: TrackSelectionParameters? = null,
        val fallbackUrl: String? = null,
        val parallel: Boolean = false,
        val lengthMs: Long = 0,
        val subtitles: List<com.matflixtv.app.data.source.SideSubtitle> = emptyList(),
        val channelAudioDelayMs: Int? = null,
    )
    private var login: Login? = null
    private var drm: Drm? = null
    private var resume: Resume? = null

    /** Releases the provider connection (accounts allow only 1–2) when the app leaves the screen or screensaver activates. */
    fun toBackground() {
        val u = url ?: return
        val vodPos = if (this.vod) {
            val pos = player.currentPosition.coerceAtLeast(0L)
            if (pos > 0L || (player.isCurrentMediaItemSeekable && player.duration != C.TIME_UNSET)) pos else null
        } else null
        val wasPlayWhenReady = if (this.vod) player.playWhenReady else true
        val savedTracks = if (this.vod) player.trackSelectionParameters else null
        resume = Resume(
            url = u,
            userAgent = userAgent,
            login = login,
            positionMs = vodPos,
            vod = this.vod,
            drm = drm,
            catchUpRewind = catchUpRewind,
            disableLocalTimeshift = localTimeshiftDisabled,
            playWhenReady = wasPlayWhenReady,
            trackSelection = savedTracks,
            fallbackUrl = fallback,
            parallel = parallel,
            lengthMs = clipMs,
            subtitles = sideSubs,
            channelAudioDelayMs = channelDelayMs,
        )
        stop()
    }

    /** Live restarts at the live edge; VOD restores its exact position, tracks, and paused/playing state (never auto-resuming if paused before screensaver). */
    fun toForeground() {
        val r = resume ?: return
        resume = null
        if (r.catchUpRewind != null && !r.vod) {
            play(r.url, r.userAgent, r.login, vod = false, drm = r.drm, catchUpRewind = r.catchUpRewind, disableLocalTimeshift = r.disableLocalTimeshift)
        } else {
            val autoPlay = !shouldStayPausedOnResume(r.vod, r.playWhenReady)
            reload(
                u = r.url,
                userAgent = r.userAgent,
                login = r.login,
                vod = r.vod,
                drm = r.drm,
                positionMs = r.positionMs,
                disableLocalTimeshift = r.disableLocalTimeshift,
                autoPlay = autoPlay,
                restoreTracks = r.trackSelection,
                fallbackUrl = r.fallbackUrl,
                parallel = r.parallel,
                lengthMs = r.lengthMs,
                subtitles = r.subtitles,
                channelAudioDelayMs = r.channelAudioDelayMs,
            )
            if (!autoPlay) {
                showPausedControls()
            }
        }
    }

    private fun showPausedControls() {
        val attached = view ?: return
        if (!attached.useController) return
        attached.post {
            if (view === attached && !player.playWhenReady) {
                attached.showController()
                attached.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
            }
        }
    }

    /** Called before every stop (Back, the app leaving the screen, a tab change) while the stream is still loaded. */
    var beforeStop: () -> Unit = {}

    /** #65: a Multi-Watch tile's player goes with its tile. */
    fun release() { detachSurfaceLayoutListener(); stop(); scope.cancel(); player.release(); moving?.release(); moving = null; holdGuide(false) }
    private var holdsGuide = false
    private fun holdGuide(on: Boolean) { if (on != holdsGuide) { holdsGuide = on; com.matflixtv.app.data.epg.guidePlayer(if (on) 1 else -1) } }

    /** #65: the stream [toBackground] saved isn't wanted back (Multi-Watch closed by picking another channel). */
    fun forgetResume() { resume = null }

    fun stop() {
        loadGen++
        _previewLoadState.value = PreviewLoadState(generation = loadGen, url = null, active = false)
        _timeshiftLowStorage.value = false
        fallback = null; clipMs = 0
        localTimeshiftDisabled = false
        live4kNotified = false
        _live4kRestricted.value = false
        beforeStop()
        resetCatchUpSession(clearConfig = true)
        closeShift()
        handler.removeCallbacks(retry)
        handler.removeCallbacks(watchdog)
        resolving?.cancel()
        retries = 0; waiting = false
        firstFrameRendered = false
        firstFrameClock.reset()
        url = null
        resetFormats()
        player.stop()
        player.clearMediaItems()
        closeLive()
        applyDecoder()
    }

    /**
     * Stops playback and explicitly detaches video surfaces and [MovableSurface] so Fire TV and
     * low-RAM Android TV hardware video decoders are completely freed before launching the embedded
     * WebView trailer player. Subsequent live/VOD attach calls recreate the surface automatically.
     */
    fun releaseVideoResourcesForExternalPlayer() {
        stop()
        runCatching { player.clearVideoSurface() }
        moving?.let { m ->
            runCatching { m.release() }
            moving = null
        }
        view?.let { attached ->
            runCatching { attached.player = null }
            attached.keepScreenOn = false
            view = null
        }
        detachSurfaceLayoutListener()
        Log.i(TAG, "released video surface and decoder resources for embedded trailer playback")
    }

    private companion object {
        /** Conservative orphan age (10 min with zero writes to dir or child segments) before deleting unowned timeshift dirs. */
        const val STALE_TIMESHIFT_DIR_AGE_MS = 10 * 60_000L
        /** Process-wide registry of local timeshift directories owned by any live PlayerManager (including Multi-Watch tiles). */
        val activeShiftDirs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val pruningShiftDirs = java.util.concurrent.atomic.AtomicBoolean(false)
        const val MAX_RETRIES = 3
        const val WAIT_MS = 5_000L
        /** Longer than the gaps of providers that send in bursts, short enough that a dead stream is retried within the buffer. */
        const val READ_TIMEOUT_MS = 20_000
        const val LIVE_MS = 4_000L
        const val SCAN_TICK_MS = 500L
        const val WATCH_MS = 2_000L
        /** A stream that played and froze; longer than a normal live rebuffer. */
        const val STALL_MS = 5_000L
        /** A stream whose audio plays while video never produces a first frame. */
        const val FIRST_FRAME_STALL_MS = 4_000L
        /** A hardware video decoder accepting input buffers with zero rendered output frames during startup. */
        const val STARTUP_DECODER_STALL_MS = 3_500L
        /** An MPEG-TS audio description track producing zero audio packets while stream data is flowing. */
        const val AD_AUDIO_STALL_MS = 3_000L
        /** A stream that never started: longer than a slow provider's connect. */
        const val START_STALL_MS = 12_000L
        const val QUICK_MS = 3_000L
        /** Longer than live pause's own retries of a refused channel. */
        const val QUICK_STALL_MS = 4_000L
        /** Minimum pause/rewind distance behind live before requesting a provider catch-up stream. */
        const val CATCHUP_MIN_BEHIND_MS = 15_000L
        /** Distance from live edge at which a completed catch-up segment automatically returns to live. */
        const val CATCHUP_LIVE_EDGE_MARGIN_MS = 15_000L
        /** Duration requested per provider catch-up live rewind stream segment. */
        const val CATCHUP_CHUNK_MS = 60 * 60_000L
        const val CATCHUP_RESOLVE_TIMEOUT_MS = 8_000L
        const val TAG = "MatflixPlayer"
        /** Last path segment only (query string stripped): Xtream/portal URLs can carry credentials or tokens. */
        fun tail(url: String?) = url?.substringBefore('|')?.substringBefore('?')?.substringAfterLast('/')
    }
}

/**
 * Subtitle track selection for the Subtitles setting: on → only a track in [language]; off → none. Either way a track
 * the file flags default is not picked by itself (it may be any language), forced tracks still are, and the last
 * title's subtitles-button choice is dropped.
 */
fun subtitleParams(base: TrackSelectionParameters, on: Boolean, language: String): TrackSelectionParameters =
    base.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        .setSelectUndeterminedTextLanguage(false)
        .setPreferredTextLanguage(if (on) language else null)
        .build()

/** Live with "Subtitles on live TV": the subtitle language, also taking tracks with no language (live CEA-608 is often "und"). */
fun liveSubtitleParams(base: TrackSelectionParameters, language: String): TrackSelectionParameters =
    subtitleParams(base, true, language).buildUpon().setSelectUndeterminedTextLanguage(true).build()

/** Live with "Subtitles on live TV" off: no text track at all. Media3's defaults still picked TV-language, forced and
 *  caption-setting tracks (users saw subtitles with the setting off, 2026-11-18). */
fun liveOffParams(base: TrackSelectionParameters): TrackSelectionParameters =
    base.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()

/** True once the playback position hasn't moved for [startMs] (before it first moves) or [playingMs] (after); then it
 *  starts counting again. More loaded (loadedMs) since the last look counts as moving: it's filling its buffer. */
class StallClock(private val startMs: Long, private val playingMs: Long) {
    private var pos = Long.MIN_VALUE
    private var since = 0L
    private var played = false
    private var loaded = 0L
    private var startLimit = startMs
    fun reset(startMs: Long = this.startMs) { pos = Long.MIN_VALUE; played = false; loaded = 0; startLimit = startMs }
    fun update(positionMs: Long, nowMs: Long, loadedMs: Long = 0, started: Boolean = false): Boolean {
        val filling = loadedMs > loaded
        loaded = loadedMs
        if (positionMs != pos) { played = pos != Long.MIN_VALUE; pos = positionMs; since = nowMs; return false }
        if (filling) { since = nowMs; return false }
        if (nowMs - since < if (played || started) playingMs else startLimit) return false
        since = nowMs
        return true
    }
}

/** A start failure with a message meant for the user (bad DRM data, a portal link that couldn't be fetched). */
class StreamProblem(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The user-friendly text the player shows for [e] without exposing raw technical ExoPlayer codes. */
fun playErrorText(context: Context, e: PlaybackException): String {
    val classified = classifyLivePlaybackError(e)
    return classified.customMessage ?: when (classified.category) {
        LiveErrorCategory.CHANNEL_OFFLINE -> context.getString(R.string.live_error_offline_title)
        LiveErrorCategory.AUTH_OR_SUBSCRIPTION -> context.getString(R.string.live_error_auth_title)
        LiveErrorCategory.NETWORK_CONNECTION -> context.getString(R.string.live_error_network_title)
        LiveErrorCategory.FORMAT_OR_DECODER -> context.getString(R.string.live_error_format_title)
        LiveErrorCategory.DRM -> context.getString(R.string.live_error_drm_title)
        LiveErrorCategory.GENERIC -> context.getString(R.string.live_error_generic_title)
    }
}

/** An Xtream live link's HLS form: "…/123.ts" → "…/123.m3u8", keeping a query or "|headers". */
internal fun m3u8Link(link: String) = link.replace(Regex("""\.ts(?=$|[?|])""", RegexOption.IGNORE_CASE), ".m3u8")

/**
 * Media3's video renderer with the stream's pixel aspect ratio kept. On Android 11+ Media3 takes the decoder's
 * sar-width/sar-height over the stream's; decoders on some boxes (Thomson 140, Kickpi KP1, issue #1) report 1:1 for
 * anamorphic SD, so 16:9 SD at 720x576 showed as ~5:4 with bars.
 */
@OptIn(UnstableApi::class)
private class StreamAspectVideoRenderer(
    context: Context, adapters: androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory, selector: MediaCodecSelector,
    joiningMs: Long, fallback: Boolean, handler: Handler, listener: VideoRendererEventListener,
) : androidx.media3.exoplayer.video.MediaCodecVideoRenderer(context, adapters, selector, joiningMs, fallback, handler, listener,
    DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY) {
    override fun onOutputFormatChanged(format: Format, mediaFormat: android.media.MediaFormat?) {
        if (mediaFormat != null && android.os.Build.VERSION.SDK_INT >= 29 && decoderSarIsSquare(mediaFormat) && format.pixelWidthHeightRatio != 1f) {
            mediaFormat.removeKey(SAR_W); mediaFormat.removeKey(SAR_H)
        }
        super.onOutputFormatChanged(format, mediaFormat)
    }
    // Hardware decoders on Nvidia, Amlogic, MediaTek, and older Fire TV / Android 9 devices frequently show frozen
    // or corrupted frames from the previous channel when reused across live channel switches or format changes.
    override fun canReuseCodec(codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo, oldFormat: Format, newFormat: Format): androidx.media3.exoplayer.DecoderReuseEvaluation =
        if (shouldAvoidCodecReuse(codecInfo.name, android.os.Build.VERSION.SDK_INT, oldFormat.width, oldFormat.height,
                newFormat.width, newFormat.height, oldFormat.sampleMimeType, newFormat.sampleMimeType))
            androidx.media3.exoplayer.DecoderReuseEvaluation(codecInfo.name, oldFormat, newFormat, androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_NO,
                androidx.media3.exoplayer.DecoderReuseEvaluation.DISCARD_REASON_WORKAROUND)
        else super.canReuseCodec(codecInfo, oldFormat, newFormat)
    // Amlogic (#169) and older Fire TV / Android 9 hardware decoders drop picture buffers on output surface switches.
    override fun codecNeedsSetOutputSurfaceWorkaround(name: String) =
        needsOutputSurfaceWorkaround(name, android.os.Build.VERSION.SDK_INT) || super.codecNeedsSetOutputSurfaceWorkaround(name)
    private fun decoderSarIsSquare(m: android.media.MediaFormat) =
        m.containsKey(SAR_W) && m.containsKey(SAR_H) && m.getInteger(SAR_W) == m.getInteger(SAR_H)
    private companion object { const val SAR_W = "sar-width"; const val SAR_H = "sar-height" }
}

/** Live pause (#79): half the [free] space (250 MB always left: an 8 GB Chromecast has 500–640 MB), 0 when that is too little to be worth it. */
internal fun shiftRoom(free: Long): Long = minOf(free / 2, free - (250L shl 20)).takeIf { it >= 128L shl 20 } ?: 0L

/** The next rewind/fast-forward speed after a press towards [dir]: 2x, 3x, 4x (then stays); the other way starts at 2x. */
internal fun nextScan(speed: Int, dir: Int): Int = if (speed * dir > 0) minOf(kotlin.math.abs(speed) + 1, 4) * dir else 2 * dir

/** Where live pause keeps its files (#131): the app's cache, a USB drive's app folder, or the Recording network share. */
sealed interface ShiftPlace {
    data object Internal : ShiftPlace
    data class Folder(val dir: java.io.File) : ShiftPlace
    /** [box]: this box's own folder there, so two boxes on one share never delete each other's files. */
    data class Smb(val settings: com.matflixtv.app.recording.SmbSettings, val box: String) : ShiftPlace
}

private val TIMESHIFT_SESSION_DIR_RX = Regex("""^\d+$""")

internal fun canonicalDirKey(dir: java.io.File): String =
    runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }

/**
 * Identifies confirmed orphaned local timeshift session directories inside [base]:
 * - Must be a direct numeric subdirectory matching our nanoTime session naming (`^\d+$`).
 * - Must NOT be in [activeCanonicalPaths] (protects main player and all Multi-Watch tiles).
 * - Must have NO recent activity on the directory itself or any contained file within [minOrphanAgeMs].
 */
internal fun findOrphanedTimeshiftDirs(
    base: java.io.File,
    activeCanonicalPaths: Set<String>,
    nowMs: Long,
    minOrphanAgeMs: Long = 10 * 60_000L,
): List<java.io.File> {
    if (!base.isDirectory) return emptyList()
    val cutoff = nowMs - minOrphanAgeMs
    return base.listFiles().orEmpty().filter { entry ->
        if (!entry.isDirectory) return@filter false
        if (!TIMESHIFT_SESSION_DIR_RX.matches(entry.name)) return@filter false
        if (canonicalDirKey(entry) in activeCanonicalPaths) return@filter false
        val newestMtime = maxOf(
            entry.lastModified(),
            entry.listFiles().orEmpty().maxOfOrNull { it.lastModified() } ?: 0L,
        )
        newestMtime < cutoff
    }
}


