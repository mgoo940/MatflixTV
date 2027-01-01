package com.matflixtv.app.ui.vod

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.addons.TrailerKind
import com.matflixtv.app.data.addons.TrailerTarget
import com.matflixtv.app.ui.Spinner
import com.matflixtv.app.ui.theme.LocalTheme
import kotlinx.coroutines.delay
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks whether the fullscreen trailer overlay is currently active so global TV remote shortcuts
 * in [com.matflixtv.app.MainActivity] do not intercept keys during trailer playback.
 */
object TrailerPlaybackState {
    @Volatile var active: Boolean = false
}

/**
 * Reason the embedded trailer player could not play and offered the user-chosen fallback dialog.
 */
enum class TrailerFallbackReason {
    /** YouTube error 101/150: video owner does not allow embedded playback. */
    EMBED_DISABLED,
    /** Device lacks a working Android System WebView / embedded playback engine. */
    DEVICE_UNSUPPORTED,
    /** Network, HTML5, renderer, timeout, or media decoder failure during embedded playback. */
    PLAYBACK_ERROR,
}

/**
 * Explicit startup lifecycle distinguishing player initialisation, buffering, autoplay blocking,
 * and confirmed active playback so a stalled WebView or player never leaves a silent black screen.
 */
internal enum class TrailerStartupPhase {
    INITIALIZING,
    PLAYER_READY,
    BUFFERING,
    AUTOPLAY_BLOCKED,
    PLAYING,
    FAILED,
}

internal const val TRAILER_EMBED_ORIGIN = "https://com.matflixtv.app"
internal const val TRAILER_EMBED_BASE_URL = "https://com.matflixtv.app/"
private const val TRAILER_BRIDGE_NAME = "MatflixTrailer"
private const val TRAILER_SEEK_SECONDS = 10
private const val TRAILER_HUD_TIMEOUT_MS = 4_000L
private const val TRAILER_AUTOPLAY_GRACE_MS = 3_000L
private const val TRAILER_YOUTUBE_TIMEOUT_MS = 14_000L
private const val TRAILER_YOUTUBE_RETRY_TIMEOUT_MS = 12_000L
private const val TRAILER_MANUAL_PLAY_TIMEOUT_MS = 8_000L
private const val TRAILER_DIRECT_TIMEOUT_MS = 15_000L
internal const val TRAILER_MAX_RECOVERY_ATTEMPTS = 1
private const val TRAILER_LOG_TAG = "TrailerPlayer"

private val YOUTUBE_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

private val ALLOWED_TRAILER_HOST_SUFFIXES = setOf(
    "com.matflixtv.app",
    "youtube.com",
    "youtube-nocookie.com",
    "youtu.be",
    "googlevideo.com",
    "ytimg.com",
    "ggpht.com",
    "google.com",
    "googleapis.com",
    "gstatic.com",
    "googlesyndication.com",
    "doubleclick.net",
)

internal fun isValidYoutubeVideoId(videoId: String?): Boolean =
    !videoId.isNullOrBlank() && YOUTUBE_ID_REGEX.matches(videoId.trim())

/**
 * Classifies official YouTube IFrame Player API error codes into a user-facing fallback reason.
 * Never attempts to bypass embedding restrictions or age restrictions.
 */
internal fun classifyYoutubeEmbedError(errorCode: Int): TrailerFallbackReason = when (errorCode) {
    101, 150 -> TrailerFallbackReason.EMBED_DISABLED
    else -> TrailerFallbackReason.PLAYBACK_ERROR
}

/**
 * Determines whether a YouTube embedded trailer failure is a transient Fire TV / Android WebView
 * initialisation, HTML5 decoder, renderer-process eviction, or startup-stall error eligible for a
 * single bounded clean WebView retry. Never retries owner embedding blocks (101/150), unavailable
 * videos (100), invalid IDs (2), or missing WebView support.
 */
internal fun shouldAttemptTrailerRecovery(
    kind: TrailerKind,
    reason: TrailerFallbackReason,
    youtubeErrorCode: Int?,
    isRenderProcessGone: Boolean,
    isStartupTimeout: Boolean,
    attemptSoFar: Int,
): Boolean {
    if (kind != TrailerKind.YOUTUBE) return false
    if (attemptSoFar >= TRAILER_MAX_RECOVERY_ATTEMPTS) return false
    if (reason != TrailerFallbackReason.PLAYBACK_ERROR) return false
    if (isRenderProcessGone || isStartupTimeout) return true
    return when (youtubeErrorCode) {
        5, -1, -2, -3 -> true // HTML5 player/decoder init error, iframe_api load failure, or transient resource error
        else -> false
    }
}

/**
 * Pure reducer for YouTube IFrame API startup states.
 *
 * `onReady` and `BUFFERING (3)` NEVER promote the phase to [TrailerStartupPhase.PLAYING];
 * only explicit playback confirmation (`playbackConfirmed == true`) completes startup and
 * cancels the startup timeout.
 */
internal fun reduceYoutubeStartupPhase(
    current: TrailerStartupPhase,
    playerState: Int,
    playbackConfirmed: Boolean = false,
): TrailerStartupPhase {
    if (current == TrailerStartupPhase.FAILED) return current
    if (playbackConfirmed) return TrailerStartupPhase.PLAYING
    return when (playerState) {
        1, 3 -> if (current == TrailerStartupPhase.PLAYING) TrailerStartupPhase.PLAYING else TrailerStartupPhase.BUFFERING
        -1, 2, 5 -> if (current == TrailerStartupPhase.PLAYING) TrailerStartupPhase.PLAYING else TrailerStartupPhase.PLAYER_READY
        else -> current
    }
}

/** Startup timeout remains active until actual playback is confirmed or manual/fallback UI is shown. */
internal fun shouldKeepStartupTimeoutActive(phase: TrailerStartupPhase): Boolean =
    phase == TrailerStartupPhase.INITIALIZING ||
        phase == TrailerStartupPhase.PLAYER_READY ||
        phase == TrailerStartupPhase.BUFFERING

/** Loading/buffering overlay stays visible until playback starts, autoplay prompts, or fallback opens. */
internal fun shouldShowLoadingOverlay(phase: TrailerStartupPhase): Boolean =
    phase == TrailerStartupPhase.INITIALIZING ||
        phase == TrailerStartupPhase.PLAYER_READY ||
        phase == TrailerStartupPhase.BUFFERING

/**
 * Checks whether a host belongs to the official YouTube/Google embed ecosystem or our app origin.
 */
internal fun isAllowedTrailerNavigationHost(host: String?): Boolean {
    val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (h.isEmpty()) return false
    return ALLOWED_TRAILER_HOST_SUFFIXES.any { suffix ->
        h == suffix || h.endsWith(".$suffix")
    }
}

/**
 * Restricts **main-frame** WebView navigation to our local embed origin and YouTube `/embed/` URLs
 * so clicking links inside the player cannot navigate the fullscreen WebView away to the full
 * YouTube website, while subframe navigations remain unrestricted for YouTube player assets.
 */
internal fun isAllowedTrailerMainFrameNavigation(host: String?, path: String?): Boolean {
    val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (h == "com.matflixtv.app") return true
    if (h == "www.youtube.com" || h == "youtube.com" || h == "www.youtube-nocookie.com" || h == "youtube-nocookie.com") {
        val p = path?.lowercase(Locale.ROOT).orEmpty()
        return p.startsWith("/embed/")
    }
    return false
}

internal fun isYoutubeEmbedFrameRequest(host: String?, path: String?): Boolean {
    val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (h == "www.youtube.com" || h == "youtube.com" || h == "www.youtube-nocookie.com" || h == "youtube-nocookie.com") {
        return path?.lowercase(Locale.ROOT).orEmpty().startsWith("/embed/")
    }
    return false
}

/**
 * Builds the host HTML page for the official YouTube IFrame Player API.
 *
 * - Declares `<meta name="referrer" content="strict-origin-when-cross-origin" />` and
 *   `referrerpolicy="strict-origin-when-cross-origin"` on the official YouTube embed `<iframe>`
 *   so Android WebView / Fire OS 7 sends the HTTPS client `Referer` / `origin` required by YouTube.
 * - Uses the official `https://www.youtube.com/iframe_api` script attached to the existing `#player`
 *   iframe, preserving YouTube controls, branding, ads, embedding restrictions, and age restrictions.
 * - Confirms actual playback (`onPlaybackConfirmed`) only after `YT.PlayerState.PLAYING` is active
 *   with verified playback progress so `onReady` / `BUFFERING` can never dismiss the loader onto a
 *   stalled black screen.
 */
internal fun buildYoutubeEmbedHtml(
    videoId: String,
    origin: String = TRAILER_EMBED_ORIGIN,
): String? {
    val id = videoId.trim()
    if (!isValidYoutubeVideoId(id)) return null
    val safeOrigin = origin.trim().takeIf { it.startsWith("https://") } ?: TRAILER_EMBED_ORIGIN
    val encodedOrigin = URLEncoder.encode(safeOrigin, "UTF-8")
    val embedSrc =
        "https://www.youtube.com/embed/$id" +
            "?enablejsapi=1" +
            "&autoplay=1" +
            "&controls=1" +
            "&cc_load_policy=0" +
            "&rel=0" +
            "&playsinline=1" +
            "&fs=0" +
            "&origin=$encodedOrigin" +
            "&widget_referrer=$encodedOrigin"
    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="utf-8" />
            <meta name="referrer" content="strict-origin-when-cross-origin" />
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
            <style>
                html, body {
                    margin: 0;
                    padding: 0;
                    width: 100%;
                    height: 100%;
                    background: #000;
                    overflow: hidden;
                }
                #player {
                    position: fixed;
                    inset: 0;
                    width: 100vw;
                    height: 100vh;
                    border: 0;
                    background: #000;
                }
            </style>
        </head>
        <body>
            <iframe
                id="player"
                src="$embedSrc"
                allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture"
                referrerpolicy="strict-origin-when-cross-origin"
                frameborder="0"
            ></iframe>
            <script>
                var matflixPlayer = null;
                var matflixConfirmed = false;
                var matflixPlayingTicks = 0;
                var matflixPollTimer = null;
                var matflixCaptionsInitialized = false;
                var matflixCaptionsInitClosed = false;
                var matflixCaptionsCloseTimer = null;

                function matflixNotify(fn, arg) {
                    try {
                        if (window.$TRAILER_BRIDGE_NAME && typeof window.$TRAILER_BRIDGE_NAME[fn] === 'function') {
                            if (arguments.length > 1) window.$TRAILER_BRIDGE_NAME[fn](arg);
                            else window.$TRAILER_BRIDGE_NAME[fn]();
                        }
                    } catch (e) {}
                }

                function matflixStopPoll() {
                    if (matflixPollTimer !== null) {
                        clearInterval(matflixPollTimer);
                        matflixPollTimer = null;
                    }
                    if (matflixCaptionsCloseTimer !== null) {
                        clearTimeout(matflixCaptionsCloseTimer);
                        matflixCaptionsCloseTimer = null;
                    }
                }

                function matflixCloseCaptionInitWindow() {
                    if (matflixCaptionsInitClosed || matflixCaptionsCloseTimer !== null) return;
                    matflixCaptionsCloseTimer = setTimeout(function() {
                        matflixCaptionsInitClosed = true;
                        matflixCaptionsCloseTimer = null;
                    }, 2500);
                }

                function matflixDisableInitialCaptions(p) {
                    if (matflixCaptionsInitialized || matflixCaptionsInitClosed || !p) return;
                    try {
                        if (typeof p.getOptions === 'function') {
                            var opts = p.getOptions();
                            if (Array.isArray(opts)) {
                                if (opts.indexOf('captions') !== -1) {
                                    try { p.setOption('captions', 'track', {}); } catch (e) {}
                                    try { p.unloadModule('captions'); } catch (e) {}
                                    matflixCaptionsInitialized = true;
                                }
                                if (opts.indexOf('cc') !== -1) {
                                    try { p.setOption('cc', 'track', {}); } catch (e) {}
                                    try { p.unloadModule('cc'); } catch (e) {}
                                    matflixCaptionsInitialized = true;
                                }
                            }
                        }
                    } catch (e) {}
                }

                function matflixCheckPlayback() {
                    if (matflixConfirmed || !matflixPlayer) return;
                    try {
                        var st = matflixPlayer.getPlayerState();
                        if (st === 1) {
                            var cur = Number(matflixPlayer.getCurrentTime() || 0);
                            var loaded = Number(matflixPlayer.getVideoLoadedFraction() || 0);
                            if (cur > 0.05) {
                                matflixConfirmed = true;
                                matflixStopPoll();
                                matflixDisableInitialCaptions(matflixPlayer);
                                matflixCloseCaptionInitWindow();
                                matflixNotify('onPlaybackConfirmed');
                                return;
                            }
                            matflixPlayingTicks++;
                            if (matflixPlayingTicks >= 6 && loaded > 0) {
                                matflixConfirmed = true;
                                matflixStopPoll();
                                matflixDisableInitialCaptions(matflixPlayer);
                                matflixCloseCaptionInitWindow();
                                matflixNotify('onPlaybackConfirmed');
                            }
                        } else {
                            matflixPlayingTicks = 0;
                        }
                    } catch (e) {}
                }

                function matflixStartPoll() {
                    if (matflixConfirmed || matflixPollTimer !== null) return;
                    matflixPollTimer = setInterval(matflixCheckPlayback, 250);
                }

                function onYouTubeIframeAPIReady() {
                    try {
                        matflixPlayer = new YT.Player('player', {
                            events: {
                                onReady: function(event) {
                                    var st = -1;
                                    try { st = Number(event.target.getPlayerState()); } catch (e) {}
                                    matflixDisableInitialCaptions(event.target);
                                    matflixNotify('onReady', st);
                                    matflixStartPoll();
                                    if (st === 1) {
                                        matflixCloseCaptionInitWindow();
                                        matflixNotify('onStateChange', 1);
                                        matflixCheckPlayback();
                                    } else {
                                        try { event.target.playVideo(); } catch (e) {}
                                    }
                                },
                                onApiChange: function(event) {
                                    matflixDisableInitialCaptions(event.target);
                                },
                                onStateChange: function(event) {
                                    var st = Number(event.data);
                                    matflixNotify('onStateChange', st);
                                    if (st === 1) {
                                        matflixDisableInitialCaptions(event.target);
                                        matflixCloseCaptionInitWindow();
                                        matflixStartPoll();
                                        matflixCheckPlayback();
                                    } else if (st === 0) {
                                        matflixStopPoll();
                                    }
                                },
                                onError: function(event) {
                                    matflixStopPoll();
                                    matflixNotify('onError', Number(event.data));
                                }
                            }
                        });
                    } catch (e) {
                        matflixStopPoll();
                        matflixNotify('onError', -2);
                    }
                }

                window.matflixPlay = function() {
                    try {
                        if (matflixPlayer) {
                            matflixStartPoll();
                            matflixPlayer.playVideo();
                        }
                    } catch (e) {}
                };
                window.matflixPause = function() {
                    try { if (matflixPlayer) matflixPlayer.pauseVideo(); } catch (e) {}
                };
                window.matflixTogglePlay = function() {
                    try {
                        if (!matflixPlayer) return;
                        var st = matflixPlayer.getPlayerState();
                        if (st === 1 || st === 3) matflixPlayer.pauseVideo();
                        else {
                            matflixStartPoll();
                            matflixPlayer.playVideo();
                        }
                    } catch (e) {}
                };
                window.matflixSeekBy = function(deltaSeconds) {
                    try {
                        if (!matflixPlayer) return;
                        var cur = Number(matflixPlayer.getCurrentTime() || 0);
                        var dur = Number(matflixPlayer.getDuration() || 0);
                        var next = Math.max(0, cur + Number(deltaSeconds || 0));
                        if (dur > 0) next = Math.min(dur, next);
                        matflixPlayer.seekTo(next, true);
                    } catch (e) {}
                };
                window.matflixDestroy = function() {
                    matflixStopPoll();
                    try { if (matflixPlayer && typeof matflixPlayer.stopVideo === 'function') matflixPlayer.stopVideo(); } catch (e) {}
                    try { if (matflixPlayer && typeof matflixPlayer.destroy === 'function') matflixPlayer.destroy(); } catch (e) {}
                    matflixPlayer = null;
                    try {
                        var iframe = document.getElementById('player');
                        if (iframe) iframe.src = 'about:blank';
                    } catch (e) {}
                };
                window.addEventListener('unload', matflixStopPoll);
            </script>
            <script src="https://www.youtube.com/iframe_api" async onerror="matflixNotify('onError', -1)"></script>
        </body>
        </html>
    """.trimIndent()
}

private interface TrailerControls {
    fun togglePlay()
    fun play()
    fun pause()
    fun seekBy(deltaSeconds: Int)
    fun triggerManualPlay() = play()
}

/** Redacted diagnostic logger: records phase, state/error codes, and kind only (never URLs or credentials). */
private fun logTrailerInfo(event: String, detail: String = "") {
    if (detail.isEmpty()) Log.i(TRAILER_LOG_TAG, event)
    else Log.i(TRAILER_LOG_TAG, "$event ($detail)")
}

private fun logTrailerWarn(event: String, detail: String = "") {
    if (detail.isEmpty()) Log.w(TRAILER_LOG_TAG, event)
    else Log.w(TRAILER_LOG_TAG, "$event ($detail)")
}

/**
 * Fullscreen embedded trailer player rendered directly over [VodDetailScreen].
 *
 * - YouTube trailers use the official YouTube IFrame Player API inside an on-demand [WebView].
 * - Direct video URL trailers use an isolated, on-demand Media3 [ExoPlayer] instance.
 * - Intentionally isolated from main player state, watch history, Continue Watching,
 *   Play Next Episode, and preferred sources.
 * - Single Back press exits immediately and all resources are released on exit.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TrailerPlayerOverlay(
    target: TrailerTarget,
    title: String,
    onClose: () -> Unit,
    onOpenExternal: (TrailerTarget) -> Unit,
) {
    val context = LocalContext.current
    val currentOnClose by rememberUpdatedState(onClose)
    DisposableEffect(Unit) {
        TrailerPlaybackState.active = true
        val webViewVersion = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WebView.getCurrentWebViewPackage()?.versionName ?: "unknown"
            } else {
                "legacy"
            }
        }.getOrDefault("unavailable")
        logTrailerInfo(
            "overlay_open",
            "kind=${target.kind} sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} webView=$webViewVersion",
        )
        onDispose {
            TrailerPlaybackState.active = false
            logTrailerInfo("overlay_close", "kind=${target.kind}")
        }
    }

    var phase by remember(target) { mutableStateOf(TrailerStartupPhase.INITIALIZING) }
    var isPlaying by remember(target) { mutableStateOf(false) }
    var lastYoutubeState by remember(target) { mutableIntStateOf(-99) }
    var manualPlayAttempt by remember(target) { mutableIntStateOf(0) }
    var recoveryAttempt by remember(target) { mutableIntStateOf(0) }
    var fallbackReason by remember(target) { mutableStateOf<TrailerFallbackReason?>(null) }
    var hudVisible by remember(target) { mutableStateOf(false) }
    var hudPing by remember(target) { mutableIntStateOf(0) }
    val controlsRef = remember(target) { arrayOfNulls<TrailerControls>(1) }

    val overlayFocus = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }
    val manualPlayFocus = remember { FocusRequester() }
    val fallbackPrimaryFocus = remember { FocusRequester() }

    fun pingHud(show: Boolean = true) {
        if (show) hudVisible = true
        hudPing++
    }

    fun failWith(
        reason: TrailerFallbackReason,
        diagnostic: String,
        youtubeErrorCode: Int? = null,
        isRenderProcessGone: Boolean = false,
        isStartupTimeout: Boolean = false,
    ) {
        if (fallbackReason != null) return
        if (shouldAttemptTrailerRecovery(
                kind = target.kind,
                reason = reason,
                youtubeErrorCode = youtubeErrorCode,
                isRenderProcessGone = isRenderProcessGone,
                isStartupTimeout = isStartupTimeout,
                attemptSoFar = recoveryAttempt,
            )
        ) {
            recoveryAttempt++
            logTrailerWarn(
                "recovery_retry",
                "attempt=$recoveryAttempt kind=${target.kind} prevPhase=$phase lastYtState=$lastYoutubeState $diagnostic",
            )
            phase = TrailerStartupPhase.INITIALIZING
            isPlaying = false
            lastYoutubeState = -99
            manualPlayAttempt = 0
            controlsRef[0] = null
            return
        }
        logTrailerWarn(
            "fallback_triggered",
            "kind=${target.kind} reason=$reason phase=$phase attempts=$recoveryAttempt lastYtState=$lastYoutubeState $diagnostic",
        )
        phase = TrailerStartupPhase.FAILED
        fallbackReason = reason
    }

    // Single Back press immediately exits the trailer player (and also closes autoplay/fallback prompts).
    BackHandler(enabled = true) { currentOnClose() }

    // Focus routing for overlay, manual Play prompt, and fallback dialog.
    LaunchedEffect(target, phase, fallbackReason) {
        withFrameNanos { }
        when {
            fallbackReason != null -> runCatching { fallbackPrimaryFocus.requestFocus() }
            phase == TrailerStartupPhase.AUTOPLAY_BLOCKED -> runCatching { manualPlayFocus.requestFocus() }
            !hudVisible -> runCatching { overlayFocus.requestFocus() }
        }
    }

    // Focus the Play/Pause button when the top control strip opens; restore overlay focus when hidden.
    LaunchedEffect(hudVisible, phase, fallbackReason) {
        if (fallbackReason != null || phase == TrailerStartupPhase.AUTOPLAY_BLOCKED) return@LaunchedEffect
        withFrameNanos { }
        if (hudVisible) {
            runCatching { playPauseFocus.requestFocus() }
        } else {
            runCatching { overlayFocus.requestFocus() }
        }
    }

    // Auto-hide the HUD during confirmed active playback so the trailer remains unobstructed.
    LaunchedEffect(hudVisible, hudPing, isPlaying, phase, fallbackReason) {
        if (!hudVisible || fallbackReason != null) return@LaunchedEffect
        if (phase == TrailerStartupPhase.PLAYING && isPlaying) {
            delay(TRAILER_HUD_TIMEOUT_MS)
            hudVisible = false
        }
    }

    // Autoplay-blocked detection: if YT.Player fired onReady and stayed unstarted/cued/paused
    // without entering BUFFERING or PLAYING, offer an accessible manual Play prompt.
    LaunchedEffect(target, phase, manualPlayAttempt) {
        if (target.kind != TrailerKind.YOUTUBE || phase != TrailerStartupPhase.PLAYER_READY || manualPlayAttempt > 0) {
            return@LaunchedEffect
        }
        delay(TRAILER_AUTOPLAY_GRACE_MS)
        if (phase == TrailerStartupPhase.PLAYER_READY && fallbackReason == null) {
            logTrailerWarn("autoplay_blocked", "lastYtState=$lastYoutubeState")
            phase = TrailerStartupPhase.AUTOPLAY_BLOCKED
        }
    }

    // Startup timeout stays active across INITIALIZING, PLAYER_READY, and BUFFERING until actual
    // playback is confirmed — never leaving the user indefinitely on a blank black screen.
    val timeoutActive = shouldKeepStartupTimeoutActive(phase) && fallbackReason == null
    LaunchedEffect(target, timeoutActive, manualPlayAttempt, recoveryAttempt) {
        if (!timeoutActive) return@LaunchedEffect
        val timeoutMs = when {
            manualPlayAttempt > 0 -> TRAILER_MANUAL_PLAY_TIMEOUT_MS
            target.kind == TrailerKind.YOUTUBE && recoveryAttempt > 0 -> TRAILER_YOUTUBE_RETRY_TIMEOUT_MS
            target.kind == TrailerKind.YOUTUBE -> TRAILER_YOUTUBE_TIMEOUT_MS
            else -> TRAILER_DIRECT_TIMEOUT_MS
        }
        delay(timeoutMs)
        if (shouldKeepStartupTimeoutActive(phase) && fallbackReason == null) {
            failWith(
                reason = TrailerFallbackReason.PLAYBACK_ERROR,
                diagnostic = "startup_timeout=${timeoutMs}ms lastYtState=$lastYoutubeState manualAttempt=$manualPlayAttempt",
                isStartupTimeout = true,
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup()
            .testTag("trailer_player_overlay")
            .onPreviewKeyEvent { e ->
                val native = e.nativeKeyEvent
                val code = native.keyCode
                if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                    if (e.type == KeyEventType.KeyDown && native.repeatCount == 0) {
                        currentOnClose()
                    }
                    return@onPreviewKeyEvent true
                }
                if (fallbackReason != null || phase == TrailerStartupPhase.AUTOPLAY_BLOCKED) {
                    return@onPreviewKeyEvent false
                }

                when (code) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                        if (e.type == KeyEventType.KeyDown && native.repeatCount == 0) {
                            controlsRef[0]?.togglePlay()
                            pingHud(true)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        if (e.type == KeyEventType.KeyDown && native.repeatCount == 0) {
                            controlsRef[0]?.play()
                            pingHud(true)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        if (e.type == KeyEventType.KeyDown && native.repeatCount == 0) {
                            controlsRef[0]?.pause()
                            pingHud(true)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (e.type == KeyEventType.KeyDown) {
                            controlsRef[0]?.seekBy(-TRAILER_SEEK_SECONDS)
                            pingHud(true)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (e.type == KeyEventType.KeyDown) {
                            controlsRef[0]?.seekBy(TRAILER_SEEK_SECONDS)
                            pingHud(true)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!hudVisible) {
                            if (e.type == KeyEventType.KeyDown) {
                                controlsRef[0]?.seekBy(-TRAILER_SEEK_SECONDS)
                                pingHud(true)
                            }
                            true
                        } else {
                            if (e.type == KeyEventType.KeyDown) pingHud(true)
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!hudVisible) {
                            if (e.type == KeyEventType.KeyDown) {
                                controlsRef[0]?.seekBy(TRAILER_SEEK_SECONDS)
                                pingHud(true)
                            }
                            true
                        } else {
                            if (e.type == KeyEventType.KeyDown) pingHud(true)
                            false
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!hudVisible) {
                            if (e.type == KeyEventType.KeyDown && native.repeatCount == 0) {
                                pingHud(true)
                            }
                            true
                        } else {
                            if (e.type == KeyEventType.KeyDown) pingHud(true)
                            false
                        }
                    }
                    else -> false
                }
            },
    ) {
        // Hidden focus anchor for remote keys when the HUD is auto-hidden.
        Box(
            Modifier
                .size(1.dp)
                .focusRequester(overlayFocus)
                .focusable(),
        )

        // Mount the underlying player strictly while no fallback error is active so resources are
        // released immediately if playback fails, times out, or embedding is blocked.
        if (fallbackReason == null) {
            when (target.kind) {
                TrailerKind.YOUTUBE -> androidx.compose.runtime.key(target, recoveryAttempt) {
                    YoutubeTrailerSurface(
                        target = target,
                        attempt = recoveryAttempt,
                        onPlayerReady = { initialState ->
                            lastYoutubeState = initialState
                            logTrailerInfo("yt_ready", "attempt=$recoveryAttempt state=$initialState phase=$phase")
                            phase = reduceYoutubeStartupPhase(phase, initialState, playbackConfirmed = false)
                        },
                        onYoutubeStateChanged = { state ->
                            lastYoutubeState = state
                            logTrailerInfo("yt_state", "attempt=$recoveryAttempt state=$state phase=$phase")
                            when (state) {
                                0 -> currentOnClose() // YT.PlayerState.ENDED
                                1 -> {
                                    isPlaying = true
                                    phase = reduceYoutubeStartupPhase(phase, state, playbackConfirmed = false)
                                }
                                2 -> {
                                    isPlaying = false
                                    phase = reduceYoutubeStartupPhase(phase, state, playbackConfirmed = false)
                                }
                                3 -> {
                                    phase = reduceYoutubeStartupPhase(phase, state, playbackConfirmed = false)
                                }
                                -1, 5 -> {
                                    isPlaying = false
                                    phase = reduceYoutubeStartupPhase(phase, state, playbackConfirmed = false)
                                }
                            }
                        },
                        onPlaybackConfirmed = {
                            logTrailerInfo("yt_playback_confirmed", "attempt=$recoveryAttempt prevPhase=$phase")
                            isPlaying = true
                            phase = reduceYoutubeStartupPhase(phase, 1, playbackConfirmed = true)
                        },
                        onFallback = { reason, detail, ytCode, renderGone ->
                            failWith(
                                reason = reason,
                                diagnostic = detail,
                                youtubeErrorCode = ytCode,
                                isRenderProcessGone = renderGone,
                            )
                        },
                        onRegisterControls = { controlsRef[0] = it },
                        onBackKey = { currentOnClose() },
                    )
                }
                TrailerKind.DIRECT_URL -> DirectTrailerSurface(
                    url = target.url,
                    onBuffering = {
                        if (phase != TrailerStartupPhase.PLAYING && phase != TrailerStartupPhase.FAILED) {
                            phase = TrailerStartupPhase.BUFFERING
                        }
                    },
                    onPlaybackConfirmed = {
                        logTrailerInfo("direct_playback_confirmed", "prevPhase=$phase")
                        isPlaying = true
                        phase = TrailerStartupPhase.PLAYING
                    },
                    onPlayingChanged = { playing ->
                        isPlaying = playing
                        if (playing && phase != TrailerStartupPhase.FAILED) {
                            phase = TrailerStartupPhase.PLAYING
                        }
                    },
                    onEnded = { currentOnClose() },
                    onFallback = { reason, detail -> failWith(reason, detail) },
                    onRegisterControls = { controlsRef[0] = it },
                )
            }
        }

        // Loading / buffering indicator stays visible until actual playback is confirmed.
        if (shouldShowLoadingOverlay(phase) && fallbackReason == null) {
            val statusRes = if (phase == TrailerStartupPhase.BUFFERING) {
                R.string.vod_trailer_buffering
            } else {
                R.string.vod_trailer_loading
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0xCC000000))
                    .testTag("trailer_loading_indicator"),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Spinner(
                        size = 38.dp,
                        color = LocalTheme.current.colors.accent,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = stringResource(statusRes),
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (title.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = title,
                            color = LocalTheme.current.colors.muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 460.dp),
                        )
                    }
                }
            }
        }

        // Accessible manual Play prompt when WebView/device blocks autoplay after YT.Player init.
        if (phase == TrailerStartupPhase.AUTOPLAY_BLOCKED && fallbackReason == null) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 36.dp)
                    .testTag("trailer_autoplay_prompt"),
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 360.dp, max = 560.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xEB14171F))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp))
                        .padding(horizontal = 24.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.vod_trailer_autoplay_blocked),
                        color = Color.White,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Btn(
                            text = stringResource(R.string.vod_trailer_manual_play),
                            modifier = Modifier
                                .focusRequester(manualPlayFocus)
                                .testTag("trailer_manual_play_btn"),
                        ) {
                            logTrailerInfo("manual_play_clicked", "attempt=${manualPlayAttempt + 1}")
                            phase = TrailerStartupPhase.BUFFERING
                            manualPlayAttempt++
                            controlsRef[0]?.triggerManualPlay()
                        }
                        Btn(
                            text = stringResource(R.string.vod_trailer_open_youtube),
                            modifier = Modifier.testTag("trailer_manual_open_external_btn"),
                        ) {
                            onOpenExternal(target)
                        }
                        Btn(
                            text = stringResource(R.string.vod_cancel),
                            modifier = Modifier.testTag("trailer_manual_cancel_btn"),
                        ) {
                            currentOnClose()
                        }
                    }
                }
            }
        }

        // Top-anchored TV remote control strip so YouTube's bottom player controls, timeline,
        // and branding remain completely unobstructed.
        AnimatedVisibility(
            visible = hudVisible && phase == TrailerStartupPhase.PLAYING && fallbackReason == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color(0xD9000000), Color(0x80000000), Color.Transparent),
                        ),
                    )
                    .padding(horizontal = 36.dp, vertical = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f).padding(end = 24.dp)) {
                    Text(
                        text = title,
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.vod_trailer_back_hint),
                        color = LocalTheme.current.colors.muted,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Btn(
                        text = stringResource(R.string.vod_trailer_rewind),
                        modifier = Modifier.testTag("trailer_rewind_btn"),
                    ) {
                        controlsRef[0]?.seekBy(-TRAILER_SEEK_SECONDS)
                        pingHud(true)
                    }
                    Btn(
                        text = stringResource(if (isPlaying) R.string.vod_trailer_pause else R.string.vod_trailer_play),
                        modifier = Modifier
                            .focusRequester(playPauseFocus)
                            .testTag("trailer_play_pause_btn"),
                    ) {
                        controlsRef[0]?.togglePlay()
                        pingHud(true)
                    }
                    Btn(
                        text = stringResource(R.string.vod_trailer_forward),
                        modifier = Modifier.testTag("trailer_forward_btn"),
                    ) {
                        controlsRef[0]?.seekBy(TRAILER_SEEK_SECONDS)
                        pingHud(true)
                    }
                }
            }
        }

        // Compact user-chosen fallback dialog (never auto-launches an external app).
        fallbackReason?.let { reason ->
            TrailerFallbackDialog(
                target = target,
                reason = reason,
                primaryFocus = fallbackPrimaryFocus,
                onOpenExternal = { onOpenExternal(target) },
                onCancel = { currentOnClose() },
            )
        }
    }
}

@Composable
private fun YoutubeTrailerSurface(
    target: TrailerTarget,
    attempt: Int,
    onPlayerReady: (Int) -> Unit,
    onYoutubeStateChanged: (Int) -> Unit,
    onPlaybackConfirmed: () -> Unit,
    onFallback: (TrailerFallbackReason, String, Int?, Boolean) -> Unit,
    onRegisterControls: (TrailerControls?) -> Unit,
    onBackKey: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val disposed = remember(target, attempt) { AtomicBoolean(false) }
    val loaded = remember(target, attempt) { AtomicBoolean(false) }
    val posterBitmap = remember(target, attempt) {
        runCatching { Bitmap.createBitmap(1, 1, Bitmap.Config.RGB_565).apply { eraseColor(AndroidColor.BLACK) } }.getOrNull()
    }

    val currentOnPlayerReady by rememberUpdatedState(onPlayerReady)
    val currentOnStateChanged by rememberUpdatedState(onYoutubeStateChanged)
    val currentOnPlaybackConfirmed by rememberUpdatedState(onPlaybackConfirmed)
    val currentOnFallback by rememberUpdatedState(onFallback)
    val currentOnBackKey by rememberUpdatedState(onBackKey)

    val embedHtml = remember(target.youtubeId) {
        target.youtubeId?.let { buildYoutubeEmbedHtml(it) }
    }
    if (embedHtml == null) {
        LaunchedEffect(target, attempt) { currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR, "invalid_youtube_id", null, false) }
        return
    }

    val webView = remember(target, embedHtml, attempt) {
        createYoutubeTrailerWebView(
            context = context,
            posterBitmap = posterBitmap,
            mainHandler = mainHandler,
            disposed = disposed,
            onReady = { st -> currentOnPlayerReady(st) },
            onStateChange = { st -> currentOnStateChanged(st) },
            onPlaybackConfirmed = { currentOnPlaybackConfirmed() },
            onErrorCode = { code ->
                logTrailerWarn("yt_error", "attempt=$attempt code=$code")
                currentOnFallback(classifyYoutubeEmbedError(code), "yt_error=$code", code, false)
            },
            onRenderCrash = { didCrash ->
                logTrailerWarn("webview_render_gone", "attempt=$attempt didCrash=$didCrash")
                currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR, "render_gone=$didCrash", null, true)
            },
            onBackKey = { currentOnBackKey() },
        )
    }

    if (webView == null) {
        LaunchedEffect(target, attempt) {
            currentOnFallback(TrailerFallbackReason.DEVICE_UNSUPPORTED, "webview_init_failed", null, false)
        }
        return
    }

    DisposableEffect(webView) {
        // Defer loading until the WebView is attached and laid out at fullscreen dimensions so the
        // embedded YouTube iframe never initializes inside a 0x0 viewport.
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post {
                    if (!disposed.get() && loaded.compareAndSet(false, true)) {
                        logTrailerInfo(
                            "webview_load",
                            "hwAccel=${v.isHardwareAccelerated} size=${v.width}x${v.height}",
                        )
                        runCatching {
                            webView.loadDataWithBaseURL(
                                TRAILER_EMBED_BASE_URL,
                                embedHtml,
                                "text/html",
                                "utf-8",
                                null,
                            )
                        }.onFailure { err ->
                            currentOnFallback(
                                TrailerFallbackReason.DEVICE_UNSUPPORTED,
                                "load_failed=${err.javaClass.simpleName}",
                                null,
                                false,
                            )
                        }
                    }
                }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        }
        webView.addOnAttachStateChangeListener(attachListener)
        if (webView.isAttachedToWindow) attachListener.onViewAttachedToWindow(webView)

        onRegisterControls(
            object : TrailerControls {
                override fun togglePlay() {
                    if (!disposed.get()) runCatching { webView.evaluateJavascript("window.matflixTogglePlay && window.matflixTogglePlay();", null) }
                }

                override fun play() {
                    if (!disposed.get()) runCatching { webView.evaluateJavascript("window.matflixPlay && window.matflixPlay();", null) }
                }

                override fun pause() {
                    if (!disposed.get()) runCatching { webView.evaluateJavascript("window.matflixPause && window.matflixPause();", null) }
                }

                override fun seekBy(deltaSeconds: Int) {
                    if (!disposed.get()) runCatching { webView.evaluateJavascript("window.matflixSeekBy && window.matflixSeekBy($deltaSeconds);", null) }
                }

                override fun triggerManualPlay() {
                    if (disposed.get()) return
                    // User explicitly clicked the manual Play button: invoke official playVideo()
                    // and dispatch a user-initiated center tap to satisfy WebView user-gesture gates.
                    play()
                    runCatching {
                        val cx = (webView.width / 2f).coerceAtLeast(1f)
                        val cy = (webView.height / 2f).coerceAtLeast(1f)
                        val downTime = SystemClock.uptimeMillis()
                        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0)
                        val up = MotionEvent.obtain(downTime, downTime + 40L, MotionEvent.ACTION_UP, cx, cy, 0)
                        webView.dispatchTouchEvent(down)
                        webView.dispatchTouchEvent(up)
                        down.recycle()
                        up.recycle()
                    }
                }
            },
        )
        val observer = LifecycleEventObserver { _, event ->
            if (disposed.get()) return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> runCatching {
                    webView.evaluateJavascript("window.matflixPause && window.matflixPause();", null)
                    webView.onPause()
                }
                Lifecycle.Event.ON_RESUME -> runCatching {
                    webView.onResume()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            disposed.set(true)
            webView.removeOnAttachStateChangeListener(attachListener)
            lifecycle.removeObserver(observer)
            onRegisterControls(null)
            destroyTrailerWebView(webView)
            runCatching { posterBitmap?.recycle() }
        }
    }

    AndroidView(
        factory = { webView },
        modifier = Modifier
            .fillMaxSize()
            .testTag("trailer_youtube_webview"),
    )
}

@SuppressLint("SetJavaScriptEnabled")
private fun createYoutubeTrailerWebView(
    context: Context,
    posterBitmap: Bitmap?,
    mainHandler: Handler,
    disposed: AtomicBoolean,
    onReady: (Int) -> Unit,
    onStateChange: (Int) -> Unit,
    onPlaybackConfirmed: () -> Unit,
    onErrorCode: (Int) -> Unit,
    onRenderCrash: (Boolean) -> Unit,
    onBackKey: () -> Unit,
): WebView? = runCatching {
    TrailerWebView(context, onBackKey).apply {
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        // Use the Activity's native GPU hardware-accelerated path without allocating a software
        // or extra full-screen FBO layer (which causes black video frames on Fire OS 7).
        setLayerType(View.LAYER_TYPE_NONE, null)
        setBackgroundColor(AndroidColor.BLACK)
        keepScreenOn = true
        isFocusable = false
        isFocusableInTouchMode = false
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        // Ensure WebView JS/media timers are active after any prior paused/destroyed trailer WebView on Fire OS.
        runCatching {
            onResume()
            resumeTimers()
        }
        // Embedded YouTube iframe runs in a third-party origin context relative to TRAILER_EMBED_ORIGIN;
        // enabling third-party cookies avoids stalled player/consent handshakes on Android WebView.
        val trailerWebView = this
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(trailerWebView, true)
        }
        webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap? = posterBitmap?.takeIf { !it.isRecycled }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    logTrailerWarn("webview_console_error", "line=${consoleMessage.lineNumber()}")
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Never block subframe navigations needed by YouTube's embed iframe and player assets.
                if (request?.isForMainFrame == false) return false
                val uri = request?.url
                return !isAllowedTrailerMainFrameNavigation(uri?.host, uri?.path)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                val isMain = request?.isForMainFrame == true
                val isEmbed = isYoutubeEmbedFrameRequest(request?.url?.host, request?.url?.path)
                if ((isMain || isEmbed) && !disposed.get()) {
                    val code = error?.errorCode ?: -3
                    logTrailerWarn("webview_resource_error", "main=$isMain embed=$isEmbed code=$code")
                    mainHandler.post { if (!disposed.get()) onErrorCode(-3) }
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                val status = errorResponse?.statusCode ?: return
                val isMain = request?.isForMainFrame == true
                val isEmbed = isYoutubeEmbedFrameRequest(request?.url?.host, request?.url?.path)
                if ((isMain || isEmbed) && status >= 400 && !disposed.get()) {
                    logTrailerWarn("webview_http_error", "main=$isMain embed=$isEmbed status=$status")
                    mainHandler.post { if (!disposed.get()) onErrorCode(-4) }
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    detail?.didCrash() == true
                } else {
                    true
                }
                if (!disposed.get()) {
                    mainHandler.post { if (!disposed.get()) onRenderCrash(didCrash) }
                }
                return true
            }
        }
        addJavascriptInterface(
            YoutubeTrailerBridge(
                mainHandler = mainHandler,
                disposed = disposed,
                onReadyCallback = onReady,
                onStateChangeCallback = onStateChange,
                onPlaybackConfirmedCallback = onPlaybackConfirmed,
                onErrorCallback = onErrorCode,
            ),
            TRAILER_BRIDGE_NAME,
        )
    }
}.onFailure { err ->
    logTrailerWarn("webview_init_exception", "type=${err.javaClass.simpleName}")
}.getOrNull()

private fun destroyTrailerWebView(webView: WebView) {
    runCatching {
        // Explicitly stop and destroy the YouTube IFrame player & blank the iframe before tearing down
        // the WebView so Chromium releases Fire OS hardware video decoders cleanly for subsequent trailers.
        webView.evaluateJavascript("window.matflixDestroy && window.matflixDestroy();", null)
    }
    runCatching {
        webView.removeJavascriptInterface(TRAILER_BRIDGE_NAME)
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.onPause()
        webView.clearHistory()
        webView.removeAllViews()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
    }
}

private class TrailerWebView(
    context: Context,
    private val onBackKey: () -> Unit,
) : WebView(context) {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                onBackKey()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

internal class YoutubeTrailerBridge(
    private val postToMain: (Runnable) -> Unit,
    private val disposed: AtomicBoolean,
    private val onReadyCallback: (Int) -> Unit,
    private val onStateChangeCallback: (Int) -> Unit,
    private val onPlaybackConfirmedCallback: () -> Unit,
    private val onErrorCallback: (Int) -> Unit,
) {
    constructor(
        mainHandler: Handler,
        disposed: AtomicBoolean,
        onReadyCallback: (Int) -> Unit,
        onStateChangeCallback: (Int) -> Unit,
        onPlaybackConfirmedCallback: () -> Unit,
        onErrorCallback: (Int) -> Unit,
    ) : this(
        postToMain = { runnable -> mainHandler.post(runnable) },
        disposed = disposed,
        onReadyCallback = onReadyCallback,
        onStateChangeCallback = onStateChangeCallback,
        onPlaybackConfirmedCallback = onPlaybackConfirmedCallback,
        onErrorCallback = onErrorCallback,
    )

    @JavascriptInterface
    fun onReady(initialState: Int) {
        if (disposed.get()) return
        postToMain(Runnable { if (!disposed.get()) onReadyCallback(initialState) })
    }

    @JavascriptInterface
    fun onStateChange(state: Int) {
        if (disposed.get()) return
        postToMain(Runnable { if (!disposed.get()) onStateChangeCallback(state) })
    }

    @JavascriptInterface
    fun onPlaybackConfirmed() {
        if (disposed.get()) return
        postToMain(Runnable { if (!disposed.get()) onPlaybackConfirmedCallback() })
    }

    @JavascriptInterface
    fun onError(code: Int) {
        if (disposed.get()) return
        postToMain(Runnable { if (!disposed.get()) onErrorCallback(code) })
    }
}

@Composable
private fun DirectTrailerSurface(
    url: String,
    onBuffering: () -> Unit,
    onPlaybackConfirmed: () -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onEnded: () -> Unit,
    onFallback: (TrailerFallbackReason, String) -> Unit,
    onRegisterControls: (TrailerControls?) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    val currentOnBuffering by rememberUpdatedState(onBuffering)
    val currentOnPlaybackConfirmed by rememberUpdatedState(onPlaybackConfirmed)
    val currentOnPlayingChanged by rememberUpdatedState(onPlayingChanged)
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnFallback by rememberUpdatedState(onFallback)

    val player = remember(url) {
        runCatching {
            val req = com.matflixtv.app.data.source.streamRequest(url, userAgent = null, login = null)
            val http = com.matflixtv.app.player.createPlaybackHttpDataSourceFactory(
                headers = req.headers,
                allowCrossProtocolRedirects = true,
            )
            val mediaSourceFactory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                androidx.media3.datasource.DefaultDataSource.Factory(context.applicationContext, http),
            )
            ExoPlayer.Builder(context.applicationContext)
                .setMediaSourceFactory(mediaSourceFactory)
                .build()
                .apply {
                    trackSelectionParameters = trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
                        .build()
                    setMediaItem(MediaItem.fromUri(Uri.parse(req.url)))
                    playWhenReady = true
                    prepare()
                }
        }.onFailure { err ->
            logTrailerWarn("direct_init_exception", "type=${err.javaClass.simpleName}")
        }.getOrNull()
    }

    if (player == null) {
        LaunchedEffect(url) { currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR, "exo_init_failed") }
        return
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                logTrailerInfo("direct_state", "state=$playbackState")
                when (playbackState) {
                    Player.STATE_BUFFERING -> currentOnBuffering()
                    Player.STATE_READY -> if (player.isPlaying) currentOnPlaybackConfirmed()
                    Player.STATE_ENDED -> currentOnEnded()
                }
            }

            override fun onRenderedFirstFrame() {
                currentOnPlaybackConfirmed()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                currentOnPlayingChanged(isPlaying)
                if (isPlaying && player.playbackState == Player.STATE_READY) {
                    currentOnPlaybackConfirmed()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                logTrailerWarn("direct_error", "code=${error.errorCodeName}")
                currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR, "exo_error=${error.errorCodeName}")
            }
        }
        player.addListener(listener)
        onRegisterControls(
            object : TrailerControls {
                override fun togglePlay() {
                    if (player.isPlaying) player.pause() else player.play()
                }

                override fun play() {
                    player.play()
                }

                override fun pause() {
                    player.pause()
                }

                override fun seekBy(deltaSeconds: Int) {
                    val dur = player.duration.takeIf { it > 0L }
                    val targetMs = (player.currentPosition + deltaSeconds * 1_000L).coerceAtLeast(0L)
                    player.seekTo(if (dur != null) targetMs.coerceAtMost(dur) else targetMs)
                }
            },
        )
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                runCatching { player.pause() }
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            onRegisterControls(null)
            player.removeListener(listener)
            runCatching {
                player.stop()
                player.release()
            }
        }
    }

    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                keepScreenOn = true
                isFocusable = false
                isFocusableInTouchMode = false
                setBackgroundColor(AndroidColor.BLACK)
                this.player = player
            }
        },
        update = { view ->
            if (view.player !== player) view.player = player
        },
        modifier = Modifier
            .fillMaxSize()
            .testTag("trailer_direct_player"),
    )
}

@Composable
private fun TrailerFallbackDialog(
    target: TrailerTarget,
    reason: TrailerFallbackReason,
    primaryFocus: FocusRequester,
    onOpenExternal: () -> Unit,
    onCancel: () -> Unit,
) {
    val bodyRes = when (reason) {
        TrailerFallbackReason.EMBED_DISABLED -> R.string.vod_trailer_fallback_embed_blocked
        TrailerFallbackReason.DEVICE_UNSUPPORTED,
        TrailerFallbackReason.PLAYBACK_ERROR -> R.string.vod_trailer_fallback_device_error
    }
    val openLabelRes = when (target.kind) {
        TrailerKind.YOUTUBE -> R.string.vod_trailer_open_youtube
        TrailerKind.DIRECT_URL -> R.string.vod_trailer_open_external
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xD9000000))
            .testTag("trailer_fallback_dialog"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 340.dp, max = 460.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xF214171F))
                .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(14.dp))
                .padding(horizontal = 26.dp, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.vod_trailer_fallback_title),
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(bodyRes),
                color = LocalTheme.current.colors.muted,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Btn(
                    text = stringResource(openLabelRes),
                    modifier = Modifier
                        .focusRequester(primaryFocus)
                        .testTag("trailer_fallback_open_external_btn"),
                    onClick = onOpenExternal,
                )
                Btn(
                    text = stringResource(R.string.vod_cancel),
                    modifier = Modifier.testTag("trailer_fallback_cancel_btn"),
                    onClick = onCancel,
                )
            }
        }
    }
}
