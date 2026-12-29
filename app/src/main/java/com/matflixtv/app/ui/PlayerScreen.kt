package com.matflixtv.app.ui

import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.input.pointer.pointerInput
import com.matflixtv.app.data.settings.delta
import com.matflixtv.app.ui.hasCatchUp
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.border
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.viewinterop.AndroidView
import android.view.ViewGroup
import androidx.core.view.updateLayoutParams
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import com.matflixtv.app.data.settings.VideoAspect
import kotlinx.coroutines.delay
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.player.PlayerManager
import androidx.tv.material3.Text
import com.matflixtv.app.ui.live.LiveOverlay
import com.matflixtv.app.ui.live.LiveViewModel

private val OK = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

/** Existing duration that [com.matflixtv.app.ui.live.ZapBanner] remains visible before auto-dismissing. */
internal const val ZAP_BANNER_TIMEOUT_MS = 4_000L

/** Full-screen playback. Live ([liveVm] set) adds the info overlay (OK opens, Back closes, 5s auto-hide) and Up/Down (or Left/Right) zapping. */
@Composable
fun PlayerScreen(player: PlayerManager, title: String, liveVm: LiveViewModel? = null, onGuide: () -> Unit = {}, matchFrameRate: Boolean = false, showClock: Boolean = false,
                 aspect: VideoAspect = VideoAspect.AUTO, onCategories: () -> Unit = onGuide, onSettings: () -> Unit = {},
                 /** Where the episode's intro is, in ms: Skip intro shows while inside it (#71). */ intro: LongRange? = null,
                 /** The episode playing has one after it (#71): its button shows near the end. */ next: NextUp? = null,
                 /** 1.3 glass themes, movies and series: "2022 · Drama · ★ 7.7" for the info shown with the controls; null = none. */ glassInfo: String? = null,
                 /** Show [com.matflixtv.app.ui.live.ZapBanner] immediately when opening fullscreen live TV (e.g. from Home). */ showBannerOnEntry: Boolean = false,
                 zapBannerTimeoutMs: Long = ZAP_BANNER_TIMEOUT_MS) {
    val live = liveVm != null
    val context = androidx.compose.ui.platform.LocalContext.current
    if (matchFrameRate) MatchFrameRate(player, context as? android.app.Activity)
    val zapLeftRight = liveVm?.settings?.collectAsState()?.value?.zapLeftRight == true
    val dpadKeys = liveVm?.settings?.collectAsState()?.value?.dpadKeys.orEmpty()
    val dpad = remember(dpadKeys) { com.matflixtv.app.data.settings.parseDpadKeys(dpadKeys) }
    val focused = liveVm?.focused?.collectAsState()?.value
    val name = focused?.displayName(liveVm.strip.collectAsState().value) ?: title
    // Kept with the channel it is for: a stream that fails inside play() reports before a zap's effects run.
    var failure by remember { mutableStateOf<Pair<Long?, String>?>(null) }
    val shownName by androidx.compose.runtime.rememberUpdatedState(if (live) name else title) // the zapped-to channel, not the first
    // The view model's value, not the composed one: a zap sets it, then plays, before the next recomposition.
    LaunchedEffect(Unit) { player.errors.collect { e -> failure = e?.let { liveVm?.focused?.value?.id to context.getString(R.string.live_err_cant_play, shownName, com.matflixtv.app.player.playErrorText(context, it)) } } }
    val error = failure?.takeIf { it.first == focused?.id }?.second

    var overlay by remember { mutableStateOf(false) }
    var controlsShown by remember { mutableStateOf(false) } // Media3's controls (movies and series)
    var lastKey by remember { mutableLongStateOf(0L) }
    var menuOpen by remember { mutableStateOf(false) }
    val keys = remember { FocusRequester() }
    val leftHeld = remember { BooleanArray(1) }
    BackHandler(enabled = overlay) { overlay = false }
    LaunchedEffect(overlay, lastKey, menuOpen) {
        if (overlay) { if (!menuOpen) { delay(5_000); overlay = false } }
        else if (live) { withFrameNanos { }; runCatching { keys.requestFocus() } }
    }

    var inIntro by remember { mutableStateOf(false) }
    LaunchedEffect(intro) {
        inIntro = false
        if (intro != null) while (true) { inIntro = player.player.currentPosition.let { it >= intro.first && it < intro.last - 1_000 }; delay(500) }
    }
    // Read while drawing only: the shade moves ten times a second when autoplay countdown is active.
    var shade by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var nextShown by remember { mutableStateOf(false) }
    var stayed by remember(next?.url) { mutableStateOf(false) }
    LaunchedEffect(next?.url, next?.creditsStartMs, next?.fallbackThresholdMs, next?.countdown) {
        nextShown = false
        shade = 0f
        if (next != null) while (true) {
            val state = com.matflixtv.app.player.evaluateNextEpisodePrompt(
                positionMs = player.player.currentPosition,
                durationMs = player.player.duration,
                creditsStartMs = next.creditsStartMs,
                fallbackThresholdMs = next.fallbackThresholdMs,
                autoplay = next.countdown,
            )
            shade = state.shade
            nextShown = state.visible
            delay(if (!state.visible) 500 else if (next.countdown) 100 else 300)
        }
    }
    val offerNext = next != null && nextShown && !stayed && error == null
    BackHandler(enabled = offerNext) { stayed = true; next?.onStay?.invoke() }
    val skip = androidx.compose.runtime.rememberUpdatedState(if (inIntro && intro != null) ({ player.player.seekTo(intro.last); inIntro = false }) else if (offerNext) next!!.onPlay else null)

    // Live pause (#79): the remote's media keys; without them, the overlay's buttons.
    val shifting = player.shifting.collectAsState().value && live
    val live4kRestricted = live && !shifting && player.timeshiftMinutes > 0 && player.live4kRestricted.collectAsState().value
    val lowStorageTimeshift = live && !shifting && !live4kRestricted && player.timeshiftMinutes > 0 && player.timeshiftLowStorage.collectAsState().value
    val held = remember { ScanHold() }
    fun blockedTimeshiftMediaKey(e: androidx.compose.ui.input.key.KeyEvent, messageRes: Int): Boolean {
        val restrictedKey = e.key == Key.MediaPause || e.key == Key.MediaPlayPause ||
            e.key == Key.MediaPlay || e.key == Key.MediaRewind || e.key == Key.MediaFastForward
        if (!restrictedKey) return false
        if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
            android.widget.Toast.makeText(context, messageRes, android.widget.Toast.LENGTH_SHORT).show()
        }
        return true
    }
    fun mediaKey(e: androidx.compose.ui.input.key.KeyEvent): Boolean {
        if (e.key == Key.MediaRewind || e.key == Key.MediaFastForward) {
            val dir = if (e.key == Key.MediaRewind) -1 else 1
            if (!(shifting && player.mediaKeysSkip)) return held.key(e, dir, player)
            if (e.type == KeyEventType.KeyDown) player.shiftBy(dir * player.skipMs(dir, com.matflixtv.app.ui.live.SEEK_STEP_MS))
            return true
        }
        val act: () -> Unit = when (e.key) {
            Key.MediaPlayPause -> ({ player.shiftPause(player.player.playWhenReady) })
            Key.MediaPause -> ({ player.shiftPause(true) })
            Key.MediaPlay -> ({ player.shiftPause(false) })
            else -> return false
        }
        if (e.type == KeyEventType.KeyDown) act()
        return true
    }
    // #202: FF/RW in movies and series step by Settings' amounts once set (else Media3's own 15 s / 5 s).
    fun vodSkip(e: androidx.compose.ui.input.key.KeyEvent): Boolean {
        val dir = when (e.key) { Key.MediaFastForward -> 1; Key.MediaRewind -> -1; else -> return false }
        if (player.skipMs(dir, 0) == 0L) return false
        if (e.type == KeyEventType.KeyDown) player.player.run { seekTo((currentPosition + dir * player.skipMs(dir, 0)).coerceIn(0, duration.takeIf { it > 0 } ?: Long.MAX_VALUE)) }
        return true
    }
    // Leaving full screen: the channel plays on (behind live) in the guide's preview.
    androidx.compose.runtime.DisposableEffect(live) { onDispose { if (live) player.shiftPause(false) } }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .onPreviewKeyEvent {
                lastKey = System.nanoTime()
                (live4kRestricted && blockedTimeshiftMediaKey(it, R.string.live_4k_timeshift_unavailable)) ||
                    (lowStorageTimeshift && blockedTimeshiftMediaKey(it, R.string.live_timeshift_low_storage)) ||
                    (shifting || live && player.timeshiftMinutes > 0 && it.key == Key.MediaRewind) && mediaKey(it) ||
                    !live && vodSkip(it) ||
                    liveVm?.numberKey(it, true) == true
            },
    ) {
        // 16:9 / 4:3: the view is boxed to that shape and the picture stretched to fill it; Fill zooms and crops.
        val box = when (aspect) { VideoAspect.WIDE -> 16f / 9; VideoAspect.STANDARD -> 4f / 3; else -> null }
        val ring = com.matflixtv.app.ui.theme.LocalTheme.current.colors.focus.toArgb()
        AndroidView(
            factory = { ctx -> VodPlayerView(ctx) { skip.value }.also {
                it.useController = !live
                it.setKeepContentOnPlayerReset(false)
                if (!live) {
                    it.setControllerAnimationEnabled(false)
                    it.controllerShowTimeoutMs = 0
                    it.controllerHideOnTouch = false
                    it.controllerAutoShow = false
                    insetControls(it)
                    styleControls(it, ring)
                    it.setShowSubtitleButton(true)
                    it.configureVodControls(onControlsShown = { v -> controlsShown = v })
                } // shown beside the cog only when the file has subtitles
                player.attach(it)
                if (live) {
                    it.isFocusable = false
                } else {
                    it.requestFocus()
                    it.post { it.showControlsSmooth() }
                }
            } },
            update = {
                it.resizeMode = when (aspect) {
                    VideoAspect.AUTO -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    VideoAspect.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                }
                if (!live) {
                    it.nextEpisodeAction = next?.onSkipNext
                    it.nextEpisodeEnabled = next != null && !next.transitioning && next.onSkipNext != null
                    it.syncNextButton()
                }
            },
            onRelease = {
                it.releaseVodControls()
                player.detach(it)
            },
            modifier = if (box == null) Modifier.fillMaxSize() else Modifier.align(Alignment.Center).fillMaxHeight().aspectRatio(box, matchHeightConstraintsFirst = true),
        )
        androidx.compose.animation.AnimatedVisibility(
            visible = glassInfo != null && controlsShown,
            enter = androidx.compose.animation.fadeIn(
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = VOD_CONTROLS_SHOW_MS,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                ),
            ) + androidx.compose.animation.slideInVertically(
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = VOD_CONTROLS_SHOW_MS,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                ),
                initialOffsetY = { -it / 6 },
            ),
            exit = androidx.compose.animation.fadeOut(
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = VOD_CONTROLS_HIDE_MS,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                ),
            ) + androidx.compose.animation.slideOutVertically(
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = VOD_CONTROLS_HIDE_MS,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing,
                ),
                targetOffsetY = { -it / 6 },
            ),
        ) {
            if (glassInfo != null) GlassVodInfo(player, title, glassInfo, showClock)
        }
        if (inIntro && intro != null) Text(androidx.compose.ui.res.stringResource(com.matflixtv.app.R.string.vod_skip_intro), fontSize = 15.sp, color = Color.Black,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 48.dp, bottom = 110.dp).background(Color.White, RoundedCornerShape(8.dp))
                .onTouchTap { skip.value?.invoke() }.padding(horizontal = 18.dp, vertical = 9.dp))
        // Play Next Episode prompt near bottom-right during end credits: sweeps when Auto-Play Next Episode is on,
        // or offers a clearly visible manual button when off. OK plays next; Back dismisses to watch credits.
        else if (offerNext) {
            val nextInfo = next!!
            androidx.compose.foundation.layout.Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 48.dp, bottom = 110.dp),
            ) {
                androidx.compose.foundation.layout.Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .drawBehind {
                            drawRect(if (nextInfo.countdown) Color(0xFFBAC0CC) else Color.White)
                            if (nextInfo.countdown) {
                                drawRect(Color.White, size = androidx.compose.ui.geometry.Size(size.width * shade, size.height))
                            }
                        }
                        .onTouchTap { skip.value?.invoke() }
                        .padding(horizontal = 20.dp, vertical = 11.dp),
                ) {
                    Text(
                        text = androidx.compose.ui.res.stringResource(R.string.vod_play_next_episode),
                        fontSize = 15.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        color = Color.Black,
                    )
                    if (!nextInfo.episodeLabel.isNullOrBlank()) {
                        Text(
                            text = " · ${nextInfo.episodeLabel}",
                            fontSize = 14.sp,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                            color = Color(0xCC000000),
                        )
                    }
                }
                Text(
                    text = androidx.compose.ui.res.stringResource(R.string.vod_next_episode_dismiss_hint),
                    fontSize = 11.sp,
                    color = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x99000000))
                        .onTouchTap { stayed = true; nextInfo.onStay() }
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        if (liveVm != null) {
            // Key target while the overlay is closed. OK opens on key-up, so the same press can't also click the TV guide card.
            // An arrow's action (#21): zaps repeat while held; the others act once, on the first press.
            // #151: actions that leave the player wait for the key-up, as Back does, so the release can't land on the next page.
            // #170: keys call this on press and release; zaps act on the press (or a swipe / single-shot call with first), not the release.
            fun arrow(k: com.matflixtv.app.data.settings.Dpad, first: Boolean, up: Boolean = true) {
                when (com.matflixtv.app.data.settings.dpadAction(k, zapLeftRight, dpad)) {
                    com.matflixtv.app.data.settings.DpadAction.CHANNEL_PREV -> if (!up || first) liveVm.zapBy(-1)
                    com.matflixtv.app.data.settings.DpadAction.CHANNEL_NEXT -> if (!up || first) liveVm.zapBy(1)
                    com.matflixtv.app.data.settings.DpadAction.WATCHED_BACK -> if (!up || first) liveVm.toPreviousChannel(1)
                    com.matflixtv.app.data.settings.DpadAction.WATCHED_FORWARD -> if (!up || first) liveVm.toPreviousChannel(-1)
                    com.matflixtv.app.data.settings.DpadAction.GUIDE -> if (up) onGuide()
                    com.matflixtv.app.data.settings.DpadAction.CATEGORIES -> if (up) onCategories()
                    com.matflixtv.app.data.settings.DpadAction.INFO -> if (first && !up) overlay = true
                    com.matflixtv.app.data.settings.DpadAction.SETTINGS -> if (up) onSettings()
                    com.matflixtv.app.data.settings.DpadAction.MULTI_WATCH -> if (first && !up) focused?.let { liveVm.multiWatch.tryEmit(it) }
                    else -> Unit
                }
            }
            Box(Modifier.fillMaxSize().focusRequester(keys).focusable().pointerInput(focused, overlay) {
                // Touch (#29): tap = OK (the overlay; again closes it), swipe = that arrow's action, long press on catch-up = hold Left.
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var last = down.position
                    fun moved() = (last - down.position).getDistance() > viewConfiguration.touchSlop
                    val lifted = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        do { val e = awaitPointerEvent(); e.changes.firstOrNull()?.let { last = it.position } } while (e.changes.any { it.pressed })
                        true
                    }
                    val long = lifted == null && !moved()
                    if (lifted == null) do { val e = awaitPointerEvent(); e.changes.firstOrNull()?.let { last = it.position } } while (e.changes.any { it.pressed })
                    val d = last - down.position
                    val swipe = 48.dp.toPx()
                    when {
                        long -> if (focused?.hasCatchUp == true) liveVm.jumpBack(focused)
                        overlay -> overlay = false
                        kotlin.math.abs(d.y) > swipe && kotlin.math.abs(d.y) > kotlin.math.abs(d.x) ->
                            arrow(if (d.y < 0) com.matflixtv.app.data.settings.Dpad.UP else com.matflixtv.app.data.settings.Dpad.DOWN, first = true)
                        kotlin.math.abs(d.x) > swipe -> arrow(if (d.x < 0) com.matflixtv.app.data.settings.Dpad.LEFT else com.matflixtv.app.data.settings.Dpad.RIGHT, first = true)
                        !moved() -> liveVm.lockedChannel.value?.let { liveVm.preview(it) } ?: run { overlay = true }
                    }
                }
            }.onKeyEvent { e ->
                if (overlay) return@onKeyEvent false
                val k = when (e.key) {
                    Key.DirectionUp -> com.matflixtv.app.data.settings.Dpad.UP; Key.DirectionDown -> com.matflixtv.app.data.settings.Dpad.DOWN
                    Key.DirectionLeft -> com.matflixtv.app.data.settings.Dpad.LEFT; Key.DirectionRight -> com.matflixtv.app.data.settings.Dpad.RIGHT
                    else -> null
                }
                when {
                    // A parental-locked channel: OK asks for the PIN again instead of opening the overlay.
                    e.key in OK -> { if (e.type == KeyEventType.KeyUp) liveVm.lockedChannel.value?.let { liveVm.preview(it) } ?: run { overlay = true }; true }
                    // #202: paused, Left/Right skip through what live pause kept; playing, they keep their usual action.
                    shifting && !player.player.playWhenReady && (e.key == Key.DirectionLeft || e.key == Key.DirectionRight) -> {
                        val dir = if (e.key == Key.DirectionLeft) -1 else 1
                        if (e.type == KeyEventType.KeyDown) player.shiftBy(dir * player.skipMs(dir, com.matflixtv.app.ui.live.SEEK_STEP_MS))
                        true
                    }
                    // Catch-up channel: Left acts on key-up, and held it jumps 30 s back into catch-up of the programme on now.
                    e.key == Key.DirectionLeft && focused?.hasCatchUp == true -> {
                        if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount > 0) { if (!leftHeld[0]) { leftHeld[0] = true; liveVm.jumpBack(focused) } }
                        else if (e.type == KeyEventType.KeyUp) {
                            if (!leftHeld[0]) arrow(com.matflixtv.app.data.settings.Dpad.LEFT, first = true)
                            leftHeld[0] = false
                        }
                        true
                    }
                    // By default one pair zaps and the other steps through the channels watched before (Playback › View Previous Channel With).
                    k != null -> { if (e.type == KeyEventType.KeyDown) arrow(k, e.nativeKeyEvent.repeatCount == 0, up = false) else if (e.type == KeyEventType.KeyUp) arrow(k, first = false); true }
                    // #145: Back held stops the stream; its release still goes back to the guide.
                    e.key == Key.Back && e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 1 -> { player.stop(); false }
                    // The remote's Channel Up/Down zap whatever the arrow setting (Up = next channel).
                    e.key == Key.ChannelUp || e.key == Key.ChannelDown -> { if (e.type == KeyEventType.KeyDown) liveVm.zapBy(if (e.key == Key.ChannelUp) 1 else -1); true }
                    else -> false
                }
            })
            if (overlay) LiveOverlay(liveVm, showClock, onGuide = onGuide, onPick = { liveVm.switchTo(it); overlay = false }, onMenuOpen = { menuOpen = it })
        }
        val lockedChannel = liveVm?.lockedChannel?.collectAsState()?.value
        val liveLoadState by player.previewLoadState.collectAsState()
        val liveError = if (live && lockedChannel == null && liveLoadState.failed) liveLoadState.liveError else null
        if (live) {
            val rawLiveLoadingStage = com.matflixtv.app.ui.live.rememberLiveLoadingStage(
                state = liveLoadState,
                isFullscreen = true,
                visible = true,
                heldForFullScreen = false,
                previewingUrl = null,
                hasTerminalError = error != null || liveError != null || lockedChannel != null,
            )
            // Keep interactive LiveOverlay menus unobstructed by downgrading expanded notices to a minimal spinner while open.
            val liveLoadingStage = if (overlay && rawLiveLoadingStage != com.matflixtv.app.ui.live.LiveLoadingStage.NONE) {
                com.matflixtv.app.ui.live.LiveLoadingStage.INITIAL_SPINNER
            } else {
                rawLiveLoadingStage
            }
            if (liveError != null && !overlay) {
                com.matflixtv.app.ui.live.LiveErrorOverlay(
                    error = liveError,
                    channelLabel = name,
                    compactForPreview = false,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                com.matflixtv.app.ui.live.LiveLoadingOverlay(
                    stage = liveLoadingStage,
                    channelLabel = name,
                    compactForPreview = false,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        } else if (player.buffering.collectAsState().value && error == null) {
            Spinner(Modifier.align(Alignment.Center), size = 40.dp)
        }
        // Playing behind live, the badge shows only for a while after a key or the overlay (#79): the overlay's LIVE button still tells.
        var recent by remember { mutableStateOf(true) }
        LaunchedEffect(lastKey, overlay) { recent = true; delay(5_000); recent = false }
        if (shifting && !overlay) ShiftBadge(player, recent, Modifier.align(Alignment.TopStart).padding(top = 27.dp, start = 48.dp))
        if (player.showStats.collectAsState().value && !overlay) StatsPanel(player, Modifier.align(Alignment.TopStart).padding(top = 64.dp, start = 48.dp))
        // The info overlay has its own clock in the same place.
        if (showClock && !overlay) PlayerClock(Modifier.align(Alignment.TopEnd).padding(top = 27.dp, end = 48.dp))
        // #117: a zap (also Previous, a pick in the overlay, or opening live TV from Home) shows the channel and what's on for 4 s; keys keep zapping.
        if (liveVm != null) {
            var zapBanner by remember { mutableStateOf(false) }
            var bannerFor by remember { mutableStateOf(if (showBannerOnEntry) null else focused?.id) }
            LaunchedEffect(focused?.id) {
                val id = focused?.id
                if (id == null || id == bannerFor) return@LaunchedEffect
                bannerFor = id; zapBanner = true; delay(zapBannerTimeoutMs); zapBanner = false
            }
            if (zapBanner && !overlay) com.matflixtv.app.ui.live.ZapBanner(liveVm, Modifier.align(Alignment.BottomStart))
        }
        if (!live || liveError == null) {
            error?.let {
                Text(it, color = Color.White, modifier = Modifier.align(Alignment.Center).background(Color(0xCC000000)).padding(24.dp))
            }
        }
        if (liveVm != null && lockedChannel != null) {
            val ch = lockedChannel
            val app = liveVm.settings.collectAsState().value.unlockFor == com.matflixtv.app.data.parental.UnlockFor.APP
            Text(androidx.compose.ui.res.stringResource(com.matflixtv.app.R.string.live_parental_locked, ch.displayName(liveVm.strip.collectAsState().value)) +
                (if (app) "\n" + androidx.compose.ui.res.stringResource(com.matflixtv.app.R.string.live_parental_locked_app) else "") +
                "\n" + androidx.compose.ui.res.stringResource(com.matflixtv.app.R.string.live_parental_locked_ok),
                color = Color.White, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).background(Color(0xCC000000), androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(24.dp))
        }
    }
}

/** The next episode: [url] is the one playing. [countdown]: starts automatically at the end when Auto-Play is on. */
class NextUp(
    val url: String,
    val countdown: Boolean,
    val onPlay: () -> Unit,
    val onStay: () -> Unit,
    val episodeLabel: String? = null,
    val creditsStartMs: Long? = null,
    val fallbackThresholdMs: Long = com.matflixtv.app.player.DEFAULT_NEXT_EPISODE_THRESHOLD_MS,
    val onSkipNext: (() -> Unit)? = null,
    val transitioning: Boolean = false,
)

/** One press of rewind or fast forward on live TV. */
/**
 * Rewind / fast-forward keys (#79): held = 2x until let go; a press (acted on when let go) = 2x, 3x, 4x.
 * Repeats come while held, so the first press can't tell yet.
 */
internal class ScanHold {
    private var holding = false
    fun key(e: androidx.compose.ui.input.key.KeyEvent, dir: Int, player: PlayerManager): Boolean {
        when (e.type) {
            KeyEventType.KeyDown -> if (e.nativeKeyEvent.repeatCount > 0 && !holding) { holding = true; player.setScan(2 * dir) }
            KeyEventType.KeyUp -> if (holding) { holding = false; player.setScan(0) } else player.shiftScan(dir)
        }
        return true
    }
}

/** "◀◀ 2x" / "2x ▶▶"; null at normal speed. */
internal fun scanLabel(speed: Int): String? = when { speed < 0 -> "◀◀ ${-speed}x"; speed > 0 -> "${speed}x ▶▶"; else -> null }
/** Nearer live than this counts as live. */
internal const val SHIFT_LIVE = 10_000L

/** (paused, ms behind live), twice a second; null = no live pause on this channel. */
@Composable
internal fun shiftNow(player: PlayerManager): Pair<Boolean, Long>? = androidx.compose.runtime.produceState(shiftRead(player), player) {
    while (true) { delay(500); value = shiftRead(player) }
}.value

private fun shiftRead(player: PlayerManager) = player.shiftState()?.let { (behind, _) -> !player.player.playWhenReady to behind / 1000 * 1000 }

/** "-2:35", "-1:02:35". */
internal fun shiftLabel(ms: Long): String = (ms / 1000).let { s -> if (s >= 3600) "-%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "-%d:%02d".format(s / 60, s % 60) }

/** Paused, scanning, or behind live and [recent]. */
internal fun shiftBadgeShown(paused: Boolean, behind: Long, scanning: Boolean, recent: Boolean) = paused || scanning || recent && behind >= SHIFT_LIVE

/** Full screen while paused or scanning, and for a few seconds after a key while behind live. */
@Composable
private fun ShiftBadge(player: PlayerManager, recent: Boolean, modifier: Modifier) {
    val (paused, behind) = shiftNow(player) ?: return
    val scan = scanLabel(player.scan.collectAsState().value)
    if (!shiftBadgeShown(paused, behind, scan != null, recent)) return
    Text((scan?.let { "$it  " } ?: if (paused) androidx.compose.ui.res.stringResource(R.string.live_paused) + "  " else "") + shiftLabel(behind), fontSize = 14.sp, color = Color.White,
        modifier = modifier.background(Color(0x99000000), RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 4.dp))
}

/** #139: refreshed every second while shown. */
@Composable
private fun StatsPanel(player: PlayerManager, modifier: Modifier) {
    var lines by remember { mutableStateOf(player.stats()) }
    LaunchedEffect(player) { while (true) { delay(1_000); lines = player.stats() } }
    Text(lines.joinToString("\n"), fontSize = 11.sp, lineHeight = 15.sp, color = Color.White, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
        modifier = modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xB3000000)).padding(horizontal = 10.dp, vertical = 6.dp))
}

/** Its own composable, so the minute tick recomposes only this Text. */
@Composable
private fun PlayerClock(modifier: Modifier) {
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis()) {
        while (true) { delay(60_000 - System.currentTimeMillis() % 60_000); value = System.currentTimeMillis() }
    }
    // No backing, as the guide's ping; the shadow keeps it readable on bright pictures.
    Text(clockTime(now), fontSize = 14.sp, color = Color.White, modifier = modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        style = androidx.compose.ui.text.TextStyle(shadow = androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 6f)))
}

/** 1.3 glass themes: over Media3's controls, the title, year · genre · rating and badges top left; the clock and when it ends top right. */
@Composable
private fun GlassVodInfo(player: PlayerManager, title: String, meta: String, showClock: Boolean) {
    val formats by player.formats.collectAsState()
    val now by androidx.compose.runtime.produceState(System.currentTimeMillis()) { while (true) { delay(1_000); value = System.currentTimeMillis() } }
    val left = player.player.duration.takeIf { it > 0 }?.let { it - player.player.currentPosition }
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(0f to Color(0xB3000000), .3f to Color.Transparent))) {
        androidx.compose.foundation.layout.Column(Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = 28.dp)) {
            Text(title, fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White, maxLines = 1)
            if (meta.isNotEmpty()) Text(meta, fontSize = 13.sp, color = Color.White.copy(alpha = .8f), modifier = Modifier.padding(top = 4.dp))
            androidx.compose.foundation.layout.Row(Modifier.padding(top = 6.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                com.matflixtv.app.player.badges(formats).forEach { b ->
                    Text(b, fontSize = 10.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White,
                        modifier = Modifier.border(1.dp, Color(0xB3FFFFFF), RoundedCornerShape(3.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
                }
            }
        }
        androidx.compose.foundation.layout.Column(Modifier.align(Alignment.TopEnd).padding(end = 48.dp, top = 26.dp), horizontalAlignment = Alignment.End) {
            if (showClock) Text(clockTime(now), fontSize = 20.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color.White)
            left?.let { Text(androidx.compose.ui.res.stringResource(R.string.osd_ends_at, clockTime(now + it)), fontSize = 12.sp, color = Color.White.copy(alpha = .8f)) }
        }
    }
}

/** Moves the controller's bottom bar (cog, time) and time bar into the TV-safe area; the dark backdrop stays full-screen. */
private fun insetControls(view: PlayerView) {
    val d = view.resources.displayMetrics.density
    val side = (48 * d).toInt(); val bottom = (27 * d).toInt()
    listOf(androidx.media3.ui.R.id.exo_bottom_bar, androidx.media3.ui.R.id.exo_progress).forEach { id ->
        view.findViewById<android.view.View>(id)?.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            leftMargin += side; rightMargin += side; bottomMargin += bottom
        }
    }
}

/**
 * User, 21 Dec: the movie player's controls as Live TV's: round buttons (white when focused, the play button ringed in the
 * theme's focus colour) and the bottom bar rounded like the top menu, for every theme. Only the library's views are restyled,
 * so what they do and how focus moves between them stay the library's.
 */
private fun styleControls(view: PlayerView, ring: Int) {
    val d = view.resources.displayMetrics.density
    fun px(dp: Number) = (dp.toFloat() * d).toInt()
    val white = android.graphics.Color.WHITE
    val faint = 0 // user, 21 Dec: no fill until focused (white)
    fun oval(fill: Int, stroke: Int? = null) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(fill); stroke?.let { setStroke(px(2), it) }
    }
    fun circle(ringed: Boolean) = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), oval(white))
        addState(intArrayOf(), oval(faint, ring.takeIf { ringed }))
    }
    val tint = android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(android.graphics.Color.BLACK, white))
    fun round(v: android.view.View, size: Int, ringed: Boolean = false) {
        v.background = circle(ringed)
        (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp -> lp.width = px(size); lp.height = px(size); lp.leftMargin = px(7); lp.rightMargin = px(7); v.layoutParams = lp }
    }
    listOf(androidx.media3.ui.R.id.exo_prev to 46, androidx.media3.ui.R.id.exo_play_pause to 56, androidx.media3.ui.R.id.exo_next to 46,
        androidx.media3.ui.R.id.exo_subtitle to 38, androidx.media3.ui.R.id.exo_settings to 38).forEach { (id, size) ->
        view.findViewById<android.widget.ImageButton>(id)?.let { b ->
            round(b, size, ringed = true); b.imageTintList = tint
            b.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; b.setPadding(px(size * .26f), px(size * .26f), px(size * .26f), px(size * .26f))
        }
    }
    // Rewind / forward (layout-v23; minSdk 25): the arrow is the button's foreground and the "5" / "15" its text, both larger
    // than the library's so the number reads on a TV (user, 21 Dec), and black on the white focused circle as the icons.
    listOf(androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_ffwd_with_amount).forEach { id ->
        view.findViewById<android.widget.Button>(id)?.let { b ->
            round(b, 46, ringed = true)
            b.foreground?.let { b.foreground = android.graphics.drawable.InsetDrawable(it, px(4)) }
            b.foregroundTintList = tint; b.setTextColor(tint)
            b.textSize = 11f; b.typeface = android.graphics.Typeface.DEFAULT_BOLD
            b.gravity = android.view.Gravity.CENTER; b.setPadding(0, px(3), 0, 0); b.includeFontPadding = false
        }
    }
    view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_bottom_bar)?.background = null // user, 21 Dec: no box under the time and buttons
    // The picture stays clear: a shade at the bottom only (as Live TV's), not the whole screen dimmed; the buttons sit above the time bar.
    view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controls_background)?.background = android.graphics.drawable.GradientDrawable(
        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0, 0, 0x99000000.toInt(), 0xE6000000.toInt()))
    view.findViewById<android.view.View>(androidx.media3.ui.R.id.exo_center_controls)?.let { c ->
        (c.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL; lp.bottomMargin = px(118); c.layoutParams = lp
        }
    }
}

/** When the controls hide with focus on one of their buttons (subtitles, cog), Android drops focus and the D-pad goes
 *  nowhere; hand it back to the player view so the next key shows the controls again. */
fun keepFocusWhenControlsHide(view: PlayerView, onShown: (Boolean) -> Unit = {}) {
    view.isFocusable = true
    view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
        onShown(v == android.view.View.VISIBLE)
        if (v != android.view.View.VISIBLE && !view.isFocused) view.requestFocus()
    })
}



internal const val VOD_CONTROLS_SHOW_MS = 200
internal const val VOD_CONTROLS_HIDE_MS = 240
internal const val VOD_CONTROLS_AUTO_HIDE_MS = 5_000L
private const val VOD_CONTROLS_SLIDE_DP = 44f

/**
 * Movie & series PlayerView with:
 * - Single-stage smooth slide + fade reveal/hide (eliminating Media3's staged progress-bar pause)
 * - Safe mid-animation reversal when input arrives while hiding
 * - Functional `exo_next` transport button and `KEYCODE_MEDIA_NEXT` wired to series next-episode playback
 * - Focus preservation back to the player view when controls hide, and OK handling for Skip Intro / Play Next prompts.
 */
private class VodPlayerView(
    context: android.content.Context,
    private val skip: () -> (() -> Unit)?,
) : PlayerView(context) {
    private var swallowUp = false
    private var wokeOnDown = false
    private var backHid = false
    private var vodSmoothEnabled = false
    private var controlsTargetVisible = false
    private var isHidingControls = false
    private var onControlsShownChanged: ((Boolean) -> Unit)? = null
    private var boundPlayer: androidx.media3.common.Player? = null
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private val touchSlopPx = android.view.ViewConfiguration.get(context).scaledTouchSlop

    var nextEpisodeAction: (() -> Unit)? = null
    var nextEpisodeEnabled: Boolean = false
        set(value) {
            field = value
            syncNextButton()
        }

    private val autoHideRunnable = Runnable {
        if (controlsTargetVisible && shouldAutoHideControls()) {
            hideControlsSmooth()
        }
    }

    private val playerListener = object : androidx.media3.common.Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!vodSmoothEnabled) return
            if (isPlaying && controlsTargetVisible) {
                scheduleAutoHide()
            } else if (!isPlaying) {
                removeCallbacks(autoHideRunnable)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!vodSmoothEnabled) return
            if (playbackState == androidx.media3.common.Player.STATE_ENDED) {
                showControlsSmooth()
            }
        }

        override fun onEvents(
            player: androidx.media3.common.Player,
            events: androidx.media3.common.Player.Events,
        ) {
            if (!vodSmoothEnabled) return
            // Media3's PlayerControlView.updateNavigation() resets exo_next whenever player events fire;
            // re-apply our series next-episode state on the next frame pass.
            post { syncNextButton() }
        }
    }

    fun configureVodControls(onControlsShown: (Boolean) -> Unit) {
        vodSmoothEnabled = true
        isFocusable = true
        onControlsShownChanged = onControlsShown
        setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            if (!isHidingControls) {
                val visible = v == android.view.View.VISIBLE
                controlsTargetVisible = visible
                onControlsShown(visible)
                if (visible) {
                    syncNextButton()
                    scheduleAutoHide()
                } else {
                    removeCallbacks(autoHideRunnable)
                    if (!isFocused) requestFocus()
                }
            }
        })
        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_next)?.setOnClickListener {
            if (nextEpisodeEnabled) {
                scheduleAutoHide()
                nextEpisodeAction?.invoke()
            }
        }
        syncNextButton()
    }

    fun releaseVodControls() {
        removeCallbacks(autoHideRunnable)
        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller)?.animate()?.cancel()
        boundPlayer?.removeListener(playerListener)
        boundPlayer = null
        nextEpisodeAction = null
        onControlsShownChanged = null
    }

    override fun setPlayer(player: androidx.media3.common.Player?) {
        boundPlayer?.removeListener(playerListener)
        super.setPlayer(player)
        boundPlayer = player
        if (vodSmoothEnabled && player != null) {
            player.addListener(playerListener)
            post { syncNextButton() }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoHideRunnable)
        findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller)?.animate()?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!vodSmoothEnabled) return
        if (hasWindowFocus) {
            if (controlsTargetVisible) scheduleAutoHide()
        } else {
            // Keep controls visible while Media3 audio/subtitle/settings PopupWindow holds window focus.
            removeCallbacks(autoHideRunnable)
        }
    }

    private fun shouldAutoHideControls(): Boolean {
        val p = player ?: return false
        return vodSmoothEnabled && hasWindowFocus() && p.isPlaying && p.playbackState != androidx.media3.common.Player.STATE_ENDED
    }

    private fun scheduleAutoHide() {
        removeCallbacks(autoHideRunnable)
        if (shouldAutoHideControls()) {
            postDelayed(autoHideRunnable, VOD_CONTROLS_AUTO_HIDE_MS)
        }
    }

    fun syncNextButton() {
        if (!useController) return
        val nextBtn = findViewById<android.view.View>(androidx.media3.ui.R.id.exo_next) ?: return
        val enabled = nextEpisodeEnabled && nextEpisodeAction != null
        nextBtn.isEnabled = enabled
        nextBtn.isClickable = enabled
        nextBtn.isFocusable = enabled
        nextBtn.alpha = if (enabled) 1f else 0.33f
        if (!enabled && nextBtn.isFocused) {
            findViewById<android.view.View>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
        }
    }

    override fun showController() {
        if (vodSmoothEnabled) showControlsSmooth() else super.showController()
    }

    override fun hideController() {
        if (vodSmoothEnabled) hideControlsSmooth() else super.hideController()
    }

    fun showControlsSmooth() {
        if (!vodSmoothEnabled) {
            super.showController()
            return
        }
        removeCallbacks(autoHideRunnable)
        val ctrl = findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller)
        if (ctrl == null) {
            super.showController()
            controlsTargetVisible = true
            onControlsShownChanged?.invoke(true)
            scheduleAutoHide()
            return
        }
        val wasHiding = isHidingControls
        val wasVisible = isControllerFullyVisible || ctrl.visibility == android.view.View.VISIBLE
        isHidingControls = false
        ctrl.animate().cancel()
        if (!wasVisible) {
            val slidePx = VOD_CONTROLS_SLIDE_DP * resources.displayMetrics.density
            ctrl.alpha = 0f
            ctrl.translationY = slidePx
            super.showController()
        } else if (!wasHiding && controlsTargetVisible && ctrl.alpha >= 0.99f && kotlin.math.abs(ctrl.translationY) < 0.5f) {
            syncNextButton()
            scheduleAutoHide()
            return
        }
        controlsTargetVisible = true
        onControlsShownChanged?.invoke(true)
        syncNextButton()
        val remainingFraction = (1f - ctrl.alpha).coerceIn(0.25f, 1f)
        ctrl.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration((VOD_CONTROLS_SHOW_MS * remainingFraction).toLong())
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f))
            .withEndAction {
                ctrl.alpha = 1f
                ctrl.translationY = 0f
                syncNextButton()
            }
            .start()
        scheduleAutoHide()
    }

    fun hideControlsSmooth() {
        if (!vodSmoothEnabled) {
            super.hideController()
            return
        }
        removeCallbacks(autoHideRunnable)
        val ctrl = findViewById<android.view.View>(androidx.media3.ui.R.id.exo_controller)
        if (ctrl == null || ctrl.visibility != android.view.View.VISIBLE) {
            isHidingControls = false
            controlsTargetVisible = false
            onControlsShownChanged?.invoke(false)
            super.hideController()
            if (!isFocused) requestFocus()
            return
        }
        if (isHidingControls && !controlsTargetVisible) return
        isHidingControls = true
        controlsTargetVisible = false
        onControlsShownChanged?.invoke(false)
        ctrl.animate().cancel()
        val slidePx = VOD_CONTROLS_SLIDE_DP * resources.displayMetrics.density
        val remainingFraction = ctrl.alpha.coerceIn(0.25f, 1f)
        ctrl.animate()
            .alpha(0f)
            .translationY(slidePx)
            .setDuration((VOD_CONTROLS_HIDE_MS * remainingFraction).toLong())
            .setInterpolator(android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f))
            .withEndAction {
                if (isHidingControls) {
                    isHidingControls = false
                    super.hideController()
                    ctrl.alpha = 1f
                    ctrl.translationY = 0f
                    if (!isFocused) requestFocus()
                }
            }
            .start()
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!vodSmoothEnabled) return super.onTouchEvent(event)
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                touchMoved = false
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.hypot((event.x - touchDownX).toDouble(), (event.y - touchDownY).toDouble()) > touchSlopPx) {
                    touchMoved = true
                }
                return true
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (!touchMoved) {
                    if (controlsTargetVisible && !isHidingControls) hideControlsSmooth() else showControlsSmooth()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // Back with the controls up hides them smoothly; the next Back leaves the video.
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                backHid = useController && if (vodSmoothEnabled) controlsTargetVisible else isControllerFullyVisible
            }
            if (backHid) {
                if (event.action == android.view.KeyEvent.ACTION_UP) {
                    if (vodSmoothEnabled) hideControlsSmooth() else hideController()
                    backHid = false
                }
                return true
            }
        }
        // Hardware/remote Next media button skips directly to the next episode when available.
        if (useController && event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_NEXT && nextEpisodeEnabled) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (controlsTargetVisible) scheduleAutoHide()
                nextEpisodeAction?.invoke()
            }
            return true
        }
        val ok = event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
            event.keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
            event.keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
        if (ok && event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            swallowUp = false
            // At the end the player shows its controls by itself (focus on replay): OK still takes the Play Next / Skip Intro button.
            if (!controlsTargetVisible || player?.playbackState == androidx.media3.common.Player.STATE_ENDED) {
                skip()?.let { it(); swallowUp = true; return true }
            }
        }
        if (ok && swallowUp) {
            if (event.action == android.view.KeyEvent.ACTION_UP) swallowUp = false
            return true
        }
        if (vodSmoothEnabled) {
            val isDpad = ok ||
                event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP ||
                event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
            val isMediaTransport = event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PLAY ||
                event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_PAUSE ||
                event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                event.keyCode == android.view.KeyEvent.KEYCODE_MEDIA_REWIND
            if (!controlsTargetVisible || isHidingControls) {
                if (isDpad) {
                    if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        wokeOnDown = true
                        showControlsSmooth()
                    } else if (event.action == android.view.KeyEvent.ACTION_UP) {
                        wokeOnDown = false
                    }
                    return true
                }
                if (isMediaTransport && event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    showControlsSmooth()
                }
            } else {
                if (wokeOnDown && isDpad && event.action == android.view.KeyEvent.ACTION_UP) {
                    wokeOnDown = false
                    return true
                }
                if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                    scheduleAutoHide()
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

/** Playback › Match frame rate (#100): full screen sets the display mode to the stream's rate. It stays when full screen closes
 *  (the guide's mini player, the next channel is usually the same rate); MainActivity hands it back when playback stops. */
@Composable
private fun MatchFrameRate(player: PlayerManager, activity: android.app.Activity?) {
    val fps = player.formats.collectAsState().value.let { it.frameRate ?: it.measuredFrameRate }
    androidx.compose.runtime.LaunchedEffect(fps, activity) {
        val window = activity?.window
        val display = window?.decorView?.display
        if (fps == null || window == null || display == null) return@LaunchedEffect
        val mode = pickMode(display.supportedModes.toList(), display.mode, fps)
        android.util.Log.i("MatflixPlayer", "match frame rate: $fps fps, display ${display.mode.physicalWidth}x${display.mode.physicalHeight}@${display.mode.refreshRate}" +
            " → ${mode?.refreshRate ?: "stay"}; modes ${display.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${it.refreshRate}" }}")
        if (mode != null) window.attributes = window.attributes.apply { preferredDisplayModeId = mode.modeId }
    }
}

/** Hands the display mode back to the TV (Match frame rate off, or nothing playing). */
fun releaseFrameRate(activity: android.app.Activity) {
    val window = activity.window
    if (window.attributes.preferredDisplayModeId != 0) window.attributes = window.attributes.apply { preferredDisplayModeId = 0 }
}

/** The mode to switch to for [fps], or null to stay on [current]: same size, the rate [bestRate] picks. */
internal fun pickMode(modes: List<android.view.Display.Mode>, current: android.view.Display.Mode, fps: Float): android.view.Display.Mode? {
    val same = modes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
    val rate = bestRate(same.map { it.refreshRate }, current.refreshRate, fps) ?: return null
    return same.firstOrNull { it.refreshRate == rate }?.takeIf { it.modeId != current.modeId }
}

/** A refresh rate that is a whole multiple of [fps] (25 fps → 50 Hz, 23.976 → 23.976 or 47.95 Hz): the closest match, then the highest;
 *  null when [current] already matches or none does. */
internal fun bestRate(rates: List<Float>, current: Float, fps: Float): Float? {
    fun err(rate: Float): Float { val k = kotlin.math.round(rate / fps).coerceAtLeast(1f); return kotlin.math.abs(rate - k * fps) / rate }
    if (fps < 10f || err(current) < 0.0005f) return null
    return rates.filter { err(it) < 0.002f }.sortedWith(compareBy<Float> { kotlin.math.round(err(it) * 10_000) }.thenByDescending { it }).firstOrNull()
}
