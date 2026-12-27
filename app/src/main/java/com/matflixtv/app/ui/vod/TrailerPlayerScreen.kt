package com.matflixtv.app.ui.vod

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.tv.material3.Text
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
import androidx.compose.foundation.focusGroup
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
import com.matflixtv.app.R
import com.matflixtv.app.data.addons.TrailerKind
import com.matflixtv.app.data.addons.TrailerTarget
import com.matflixtv.app.ui.Spinner
import com.matflixtv.app.ui.theme.LocalTheme
import kotlinx.coroutines.delay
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
    /** Network, HTML5, or media decoder failure during embedded playback. */
    PLAYBACK_ERROR,
}

internal const val TRAILER_EMBED_ORIGIN = "https://com.matflixtv.app"
private const val TRAILER_BRIDGE_NAME = "MatflixTrailer"
private const val TRAILER_SEEK_SECONDS = 10
private const val TRAILER_HUD_TIMEOUT_MS = 4_000L
private const val TRAILER_YOUTUBE_TIMEOUT_MS = 12_000L
private const val TRAILER_DIRECT_TIMEOUT_MS = 15_000L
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
    "gstatic.com",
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
 * Restricts embedded trailer WebView navigation to official YouTube/Google embed assets and the
 * local app origin so links inside the player cannot hijack the WebView to arbitrary pages.
 */
internal fun isAllowedTrailerNavigationHost(host: String?): Boolean {
    val h = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (h.isEmpty()) return false
    return ALLOWED_TRAILER_HOST_SUFFIXES.any { suffix ->
        h == suffix || h.endsWith(".$suffix")
    }
}

/**
 * Builds the minimal HTML host page for the official YouTube IFrame Player API.
 * Loaded via [WebView.loadDataWithBaseURL] with [TRAILER_EMBED_ORIGIN] so YouTube receives an
 * HTTPS Referer/origin header and preserves official controls, branding, ads, and restrictions.
 */
internal fun buildYoutubeEmbedHtml(
    videoId: String,
    origin: String = TRAILER_EMBED_ORIGIN,
): String? {
    val id = videoId.trim()
    if (!isValidYoutubeVideoId(id)) return null
    val safeOrigin = origin.trim().takeIf { it.startsWith("https://") } ?: TRAILER_EMBED_ORIGIN
    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="utf-8" />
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
                    width: 100%;
                    height: 100%;
                }
            </style>
        </head>
        <body>
            <div id="player"></div>
            <script>
                var matflixPlayer = null;
                function matflixNotify(fn, arg) {
                    try {
                        if (window.$TRAILER_BRIDGE_NAME && typeof window.$TRAILER_BRIDGE_NAME[fn] === 'function') {
                            if (arguments.length > 1) window.$TRAILER_BRIDGE_NAME[fn](arg);
                            else window.$TRAILER_BRIDGE_NAME[fn]();
                        }
                    } catch (e) {}
                }
                function onYouTubeIframeAPIReady() {
                    try {
                        matflixPlayer = new YT.Player('player', {
                            width: '100%',
                            height: '100%',
                            videoId: '$id',
                            playerVars: {
                                autoplay: 1,
                                controls: 1,
                                rel: 0,
                                playsinline: 1,
                                fs: 0,
                                enablejsapi: 1,
                                origin: '$safeOrigin'
                            },
                            events: {
                                onReady: function(event) {
                                    matflixNotify('onReady');
                                    try { event.target.playVideo(); } catch (e) {}
                                },
                                onStateChange: function(event) {
                                    matflixNotify('onStateChange', event.data);
                                },
                                onError: function(event) {
                                    matflixNotify('onError', event.data);
                                }
                            }
                        });
                    } catch (e) {
                        matflixNotify('onError', -2);
                    }
                }
                window.matflixPlay = function() {
                    try { if (matflixPlayer) matflixPlayer.playVideo(); } catch (e) {}
                };
                window.matflixPause = function() {
                    try { if (matflixPlayer) matflixPlayer.pauseVideo(); } catch (e) {}
                };
                window.matflixTogglePlay = function() {
                    try {
                        if (!matflixPlayer) return;
                        var st = matflixPlayer.getPlayerState();
                        if (st === 1 || st === 3) matflixPlayer.pauseVideo();
                        else matflixPlayer.playVideo();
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
}

/**
 * Fullscreen embedded trailer player rendered directly over [VodDetailScreen].
 *
 * - YouTube trailers use the official YouTube IFrame Player API inside an on-demand [WebView].
 * - Direct video URL trailers use an isolated, on-demand Media3 [ExoPlayer] instance.
 * - Intentionally isolated from [com.matflixtv.app.player.PlayerManager], WatchProgress,
 *   Continue Watching, Play Next Episode, and preferred sources.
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
    val currentOnClose by rememberUpdatedState(onClose)
    DisposableEffect(Unit) {
        TrailerPlaybackState.active = true
        onDispose { TrailerPlaybackState.active = false }
    }

    var ready by remember(target) { mutableStateOf(false) }
    var isPlaying by remember(target) { mutableStateOf(true) }
    var fallbackReason by remember(target) { mutableStateOf<TrailerFallbackReason?>(null) }
    var hudVisible by remember(target) { mutableStateOf(false) }
    var hudPing by remember(target) { mutableIntStateOf(0) }
    val controlsRef = remember(target) { arrayOfNulls<TrailerControls>(1) }

    val overlayFocus = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }
    val fallbackPrimaryFocus = remember { FocusRequester() }

    fun pingHud(show: Boolean = true) {
        if (show) hudVisible = true
        hudPing++
    }

    // Single Back press immediately exits the trailer player (and also closes the fallback dialog).
    BackHandler(enabled = true) { currentOnClose() }

    // Initial focus capture so remote keys route directly to the trailer overlay.
    LaunchedEffect(target, fallbackReason) {
        withFrameNanos { }
        if (fallbackReason != null) {
            runCatching { fallbackPrimaryFocus.requestFocus() }
        } else {
            runCatching { overlayFocus.requestFocus() }
        }
    }

    // Focus the Play/Pause button when the top control strip opens; restore overlay focus when hidden.
    LaunchedEffect(hudVisible, fallbackReason) {
        if (fallbackReason != null) return@LaunchedEffect
        withFrameNanos { }
        if (hudVisible) {
            runCatching { playPauseFocus.requestFocus() }
        } else {
            runCatching { overlayFocus.requestFocus() }
        }
    }

    // Auto-hide the HUD during active playback so the trailer remains unobstructed.
    LaunchedEffect(hudVisible, hudPing, isPlaying, ready, fallbackReason) {
        if (!hudVisible || fallbackReason != null) return@LaunchedEffect
        if (ready && isPlaying) {
            delay(TRAILER_HUD_TIMEOUT_MS)
            hudVisible = false
        }
    }

    // Startup timeout prevents an indefinite loading spinner on unreachable streams or broken WebViews.
    LaunchedEffect(target, ready, fallbackReason) {
        if (ready || fallbackReason != null) return@LaunchedEffect
        val timeoutMs = if (target.kind == TrailerKind.YOUTUBE) TRAILER_YOUTUBE_TIMEOUT_MS else TRAILER_DIRECT_TIMEOUT_MS
        delay(timeoutMs)
        if (!ready && fallbackReason == null) {
            fallbackReason = TrailerFallbackReason.PLAYBACK_ERROR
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
                if (fallbackReason != null) return@onPreviewKeyEvent false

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
        // released immediately if playback fails or embedding is blocked.
        if (fallbackReason == null) {
            when (target.kind) {
                TrailerKind.YOUTUBE -> YoutubeTrailerSurface(
                    target = target,
                    onReady = { ready = true },
                    onPlayingChanged = { playing ->
                        ready = true
                        isPlaying = playing
                    },
                    onEnded = { currentOnClose() },
                    onFallback = { reason -> fallbackReason = reason },
                    onRegisterControls = { controlsRef[0] = it },
                    onBackKey = { currentOnClose() },
                )
                TrailerKind.DIRECT_URL -> DirectTrailerSurface(
                    url = target.url,
                    onReady = { ready = true },
                    onPlayingChanged = { playing -> isPlaying = playing },
                    onEnded = { currentOnClose() },
                    onFallback = { reason -> fallbackReason = reason },
                    onRegisterControls = { controlsRef[0] = it },
                )
            }
        }

        // Loading indicator while the embedded trailer buffers its first frame.
        if (!ready && fallbackReason == null) {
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
                        text = stringResource(R.string.vod_trailer_loading),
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

        // Top-anchored TV remote control strip so YouTube's bottom player controls, timeline,
        // and branding remain completely unobstructed.
        AnimatedVisibility(
            visible = hudVisible && fallbackReason == null,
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
    onReady: () -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onEnded: () -> Unit,
    onFallback: (TrailerFallbackReason) -> Unit,
    onRegisterControls: (TrailerControls?) -> Unit,
    onBackKey: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val disposed = remember(target) { AtomicBoolean(false) }

    val currentOnReady by rememberUpdatedState(onReady)
    val currentOnPlayingChanged by rememberUpdatedState(onPlayingChanged)
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnFallback by rememberUpdatedState(onFallback)
    val currentOnBackKey by rememberUpdatedState(onBackKey)

    val embedHtml = remember(target.youtubeId) {
        target.youtubeId?.let { buildYoutubeEmbedHtml(it) }
    }
    if (embedHtml == null) {
        LaunchedEffect(target) { currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR) }
        return
    }

    val webView = remember(target, embedHtml) {
        createYoutubeTrailerWebView(
            context = context,
            embedHtml = embedHtml,
            mainHandler = mainHandler,
            disposed = disposed,
            onReady = { currentOnReady() },
            onPlayingChanged = { currentOnPlayingChanged(it) },
            onEnded = { currentOnEnded() },
            onErrorCode = { code -> currentOnFallback(classifyYoutubeEmbedError(code)) },
            onBackKey = { currentOnBackKey() },
        )
    }

    if (webView == null) {
        LaunchedEffect(target) { currentOnFallback(TrailerFallbackReason.DEVICE_UNSUPPORTED) }
        return
    }

    DisposableEffect(webView) {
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
            lifecycle.removeObserver(observer)
            onRegisterControls(null)
            destroyTrailerWebView(webView)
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
    embedHtml: String,
    mainHandler: Handler,
    disposed: AtomicBoolean,
    onReady: () -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onEnded: () -> Unit,
    onErrorCode: (Int) -> Unit,
    onBackKey: () -> Unit,
): WebView? = runCatching {
    TrailerWebView(context, onBackKey).apply {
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
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val host = request?.url?.host
                // Prevent embedded links from navigating away from the trailer player.
                return !isAllowedTrailerNavigationHost(host)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true && !disposed.get()) {
                    mainHandler.post { if (!disposed.get()) onErrorCode(-3) }
                }
            }
        }
        addJavascriptInterface(
            YoutubeTrailerBridge(
                mainHandler = mainHandler,
                disposed = disposed,
                onReady = onReady,
                onPlayingChanged = onPlayingChanged,
                onEnded = onEnded,
                onErrorCode = onErrorCode,
            ),
            TRAILER_BRIDGE_NAME,
        )
        loadDataWithBaseURL(TRAILER_EMBED_ORIGIN, embedHtml, "text/html", "utf-8", null)
    }
}.onFailure { err ->
    Log.w(TRAILER_LOG_TAG, "Unable to initialize embedded YouTube WebView: ${err.javaClass.simpleName}")
}.getOrNull()

private fun destroyTrailerWebView(webView: WebView) {
    runCatching {
        webView.onPause()
        webView.removeJavascriptInterface(TRAILER_BRIDGE_NAME)
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        webView.stopLoading()
        webView.loadUrl("about:blank")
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

private class YoutubeTrailerBridge(
    private val mainHandler: Handler,
    private val disposed: AtomicBoolean,
    private val onReady: () -> Unit,
    private val onPlayingChanged: (Boolean) -> Unit,
    private val onEnded: () -> Unit,
    private val onErrorCode: (Int) -> Unit,
) {
    @JavascriptInterface
    fun onReady() {
        if (disposed.get()) return
        mainHandler.post { if (!disposed.get()) onReady() }
    }

    @JavascriptInterface
    fun onStateChange(state: Int) {
        if (disposed.get()) return
        mainHandler.post {
            if (disposed.get()) return@post
            when (state) {
                0 -> onEnded() // YT.PlayerState.ENDED
                1 -> onPlayingChanged(true) // YT.PlayerState.PLAYING
                2 -> onPlayingChanged(false) // YT.PlayerState.PAUSED
                3 -> onReady() // YT.PlayerState.BUFFERING
            }
        }
    }

    @JavascriptInterface
    fun onError(code: Int) {
        if (disposed.get()) return
        mainHandler.post { if (!disposed.get()) onErrorCode(code) }
    }
}

@Composable
private fun DirectTrailerSurface(
    url: String,
    onReady: () -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    onEnded: () -> Unit,
    onFallback: (TrailerFallbackReason) -> Unit,
    onRegisterControls: (TrailerControls?) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    val currentOnReady by rememberUpdatedState(onReady)
    val currentOnPlayingChanged by rememberUpdatedState(onPlayingChanged)
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnFallback by rememberUpdatedState(onFallback)

    val player = remember(url) {
        runCatching {
            ExoPlayer.Builder(context.applicationContext).build().apply {
                setMediaItem(MediaItem.fromUri(Uri.parse(url)))
                playWhenReady = true
                prepare()
            }
        }.onFailure { err ->
            Log.w(TRAILER_LOG_TAG, "Unable to initialize direct trailer player: ${err.javaClass.simpleName}")
        }.getOrNull()
    }

    if (player == null) {
        LaunchedEffect(url) { currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR) }
        return
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> currentOnReady()
                    Player.STATE_ENDED -> currentOnEnded()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                currentOnPlayingChanged(isPlaying)
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TRAILER_LOG_TAG, "Direct trailer playback failed: ${error.errorCodeName}")
                currentOnFallback(TrailerFallbackReason.PLAYBACK_ERROR)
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
