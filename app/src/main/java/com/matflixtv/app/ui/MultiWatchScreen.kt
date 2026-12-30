package com.matflixtv.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.vod.VodViewModel

/**
 * #65 Multi-Watch: up to four tiles (Live TV channels, Movies, or Series Episodes), each in its own player.
 * Only the focused tile has sound; OK opens a tile menu (VOD transport controls, Watch full screen, layout, Remove);
 * Back leaves. Stremio/VOD errors are strictly isolated to the failing tile only.
 */
@Composable
fun MultiWatchScreen(
    tiles: List<MultiTile>,
    live: LiveViewModel,
    vod: VodViewModel,
    /** #81: the first tile fills the screen, the others sit small in its corner. */
    pip: Boolean,
    onPip: (Boolean) -> Unit,
    /** #210: thin frame round the picture. */
    frame: Boolean,
    onFrame: (Boolean) -> Unit,
    onMain: (MultiTile) -> Unit,
    onFull: (MultiTile, Long) -> Unit,
    onRemove: (MultiTile) -> Unit,
    onAdd: () -> Unit,
    /** #138: a tile's own player, kept by the app while the picker is open. */
    tilePlayer: (String) -> com.matflixtv.app.player.PlayerManager,
    /** Registers a progress-flush callback run before a tile player is released. */
    onRegisterTileFlush: (String, (() -> Unit)?) -> Unit = { _, _ -> },
    /** 1.3: the tile picker panel ("Create your own Multi-Watch"), and what its ✓/⊕ does. */
    pickerOpen: Boolean = false,
    onPicker: (Boolean) -> Unit = {},
    onToggle: (MultiTile) -> Unit = {},
    /** Back's choice: true = close Multi-Watch (its tiles go), false = keep them for next time. */
    onLeave: ((Boolean) -> Unit)? = null,
    /** Whether the ConnectionLimitDialog modal is currently open above Multi-Watch. */
    connectionLimitAlertOpen: Boolean = false,
    /** Evaluates whether a candidate tile fits within cached subscription connection limits. */
    canAddTile: (MultiTile) -> MultiWatchLimitDecision = { MultiWatchLimitDecision.Allowed },
    /** Reports an explicit provider-confirmed connection-limit error on a playing tile. */
    onProviderConnectionLimit: (MultiTile) -> Unit = {},
) {
    val strip by live.strip.collectAsState()
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val onScreen = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    var focusedKey by remember { mutableStateOf<String?>(null) }
    var lastFocusTarget by remember { mutableStateOf<String?>(null) }
    var menuFor by remember { mutableStateOf<MultiTile?>(null) }
    val first = remember { FocusRequester() }
    val addTileFocus = remember { FocusRequester() }
    val tileRequesters = remember { HashMap<String, FocusRequester>() }
    val liveChannels = remember(tiles) { tiles.filterIsInstance<MultiTile.Live>().map { it.channel } }
    // Live tile labels: what's on, refreshed each minute.
    val progs by androidx.compose.runtime.produceState(emptyMap<Long, List<com.matflixtv.app.data.repo.GuideProgramme>>(), liveChannels) {
        if (liveChannels.isEmpty()) {
            value = emptyMap()
        } else {
            while (true) { value = live.programmesNow(liveChannels); kotlinx.coroutines.delay(60_000) }
        }
    }
    val now = System.currentTimeMillis()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // One box whatever the layout, so a tile keeps its player (and stream) when the layout changes.
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            val of = remember(tileRequesters) {
                { tile: MultiTile? -> tile?.let { tileRequesters.getOrPut(it.tileKey) { FocusRequester() } } ?: FocusRequester.Default }
            }
            val adds = addTileSlots(tiles.size, pip)
            val slots = tiles.size + adds.size
            tiles.forEachIndexed { i, tile ->
                key(tile.tileKey) {
                    val r = multiRect(i, slots, pip, maxWidth.value, maxHeight.value)
                    val pm = tilePlayer(tile.tileKey)
                    val tileMod = Modifier
                        .offset(r.x.dp, r.y.dp)
                        .size(r.w.dp, r.h.dp)
                        .focusRequester(of(tile))
                        .then(if (i == 0) Modifier.focusRequester(first) else Modifier)
                        .then(if (pip) cornerKeys(i, tiles, of) else Modifier)
                    when (tile) {
                        is MultiTile.Live -> {
                            val ch = tile.channel
                            val p = progs[ch.id]?.firstOrNull { it.start <= now && now < it.stop }
                            val label = listOfNotNull(ch.number?.toString(), ch.displayName(strip)).joinToString("  ") + (p?.let { " · " + it.title } ?: "")
                            LiveTile(
                                ch = ch,
                                pm = pm,
                                name = label,
                                live = live,
                                onScreen = onScreen,
                                sound = focusedKey == tile.tileKey,
                                modifier = tileMod,
                                onFocused = {
                                    focusedKey = tile.tileKey
                                    lastFocusTarget = tile.tileKey
                                },
                                onProviderConnectionLimit = { onProviderConnectionLimit(tile) },
                                over = pip && i > 0,
                                bare = pip && i == 0,
                                frame = frame && !pip,
                                progress = p?.let { com.matflixtv.app.ui.home.progressOf(it, now) },
                            ) { menuFor = tile }
                        }
                        is MultiTile.Vod -> {
                            VodTile(
                                tile = tile,
                                pm = pm,
                                vod = vod,
                                onScreen = onScreen,
                                sound = focusedKey == tile.tileKey,
                                modifier = tileMod,
                                onFocused = {
                                    focusedKey = tile.tileKey
                                    lastFocusTarget = tile.tileKey
                                },
                                onRegisterFlush = { flush -> onRegisterTileFlush(tile.tileKey, flush) },
                                onProviderConnectionLimit = { onProviderConnectionLimit(tile) },
                                over = pip && i > 0,
                                bare = pip && i == 0,
                                frame = frame && !pip,
                            ) { menuFor = tile }
                        }
                    }
                }
            }
            // "+ Add to Multi-Watch" in the next empty space of the grid: opens the panel.
            adds.forEach { i ->
                val r = multiRect(i, slots, false, maxWidth.value, maxHeight.value)
                FocusBox(
                    onClick = { onPicker(true) },
                    modifier = Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp).focusRequester(addTileFocus).testTag("multi_add_tile_btn"),
                    onFocused = { lastFocusTarget = "__add__" },
                ) { f ->
                    androidx.compose.foundation.layout.Column(
                        Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(if (f) Color(0xFF2A3560) else Color(0xFF1B2244))
                            .border(if (f) 3.dp else 0.dp, Color.White, RoundedCornerShape(10.dp)),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("+", fontSize = 34.sp, color = Color.White)
                        Text(stringResource(R.string.multi_add_tile), fontSize = 14.sp, color = Color.White)
                    }
                }
            }
        }
        // Shown for a few seconds when Multi-Watch opens or a tile is added or removed, then out of the way.
        var hint by remember { mutableStateOf(true) }
        LaunchedEffect(tiles.size) { hint = true; kotlinx.coroutines.delay(6_000); hint = false }
        if (hint && !pickerOpen && tiles.isNotEmpty() && tiles.size < MULTI_MAX) Text(
            stringResource(R.string.multi_hint),
            fontSize = 11.sp,
            color = Color.White,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x99000000))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
    if (pickerOpen) {
        androidx.activity.compose.BackHandler(enabled = !connectionLimitAlertOpen) { onPicker(false) }
        MultiPicker(
            chosen = tiles,
            live = live,
            vod = vod,
            tileProgs = progs,
            onToggle = onToggle,
            onWatch = { onPicker(false) },
            canAddTile = canAddTile,
            dialogOpen = connectionLimitAlertOpen,
        )
    }
    var leaving by remember { mutableStateOf(false) }
    if (onLeave != null) androidx.activity.compose.BackHandler(enabled = !pickerOpen && menuFor == null && !leaving && !connectionLimitAlertOpen) { leaving = true }
    if (leaving && onLeave != null) MenuFrame(stringResource(R.string.multi_leave_title), onDismiss = { leaving = false }) { f ->
        MenuItem(stringResource(R.string.multi_leave_close), Modifier.focusRequester(f)) { leaving = false; onLeave(true) }
        MenuItem(stringResource(R.string.multi_leave_keep), Modifier) { leaving = false; onLeave(false) }
    }
    // Restore focus cleanly when the picker or ConnectionLimitDialog closes.
    var prevDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(pickerOpen, connectionLimitAlertOpen) {
        val justDismissedDialog = prevDialogOpen && !connectionLimitAlertOpen
        prevDialogOpen = connectionLimitAlertOpen
        if (!pickerOpen && !connectionLimitAlertOpen) {
            androidx.compose.runtime.withFrameNanos { }
            val target = when {
                justDismissedDialog && lastFocusTarget == "__add__" && addTileSlots(tiles.size, pip).isNotEmpty() -> addTileFocus
                justDismissedDialog -> lastFocusTarget?.let { tileRequesters[it] } ?: first
                else -> first
            }
            runCatching { target.requestFocus() }.onFailure { runCatching { first.requestFocus() } }
        }
    }
    menuFor?.let { tile ->
        val pm = tilePlayer(tile.tileKey)
        val menuTitle = when (tile) {
            is MultiTile.Live -> tile.channel.displayName(strip)
            is MultiTile.Vod -> tile.displayTitle
        }
        val items = buildList {
            if (tile is MultiTile.Vod) {
                val paused = !pm.player.playWhenReady
                add(stringResource(if (paused) R.string.multi_resume else R.string.multi_pause) to {
                    menuFor = null
                    pm.player.playWhenReady = paused
                    if (!paused) vod.saveTileProgress(tile, pm)
                })
                add(stringResource(R.string.multi_rewind_10) to {
                    menuFor = null
                    pm.player.seekTo((pm.player.currentPosition - 10_000L).coerceAtLeast(0L))
                })
                add(stringResource(R.string.multi_forward_10) to {
                    menuFor = null
                    val dur = pm.player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                    val target = pm.player.currentPosition + 10_000L
                    pm.player.seekTo(dur?.let { target.coerceAtMost(it) } ?: target)
                })
            }
            add(stringResource(R.string.sports_watch_full) to {
                menuFor = null
                val pos = if (tile is MultiTile.Vod) {
                    vod.saveTileProgress(tile, pm)
                    pm.player.currentPosition.coerceAtLeast(0L)
                } else 0L
                onFull(tile, pos)
            })
            if (pip && tile.tileKey != tiles.firstOrNull()?.tileKey) {
                add(stringResource(R.string.multi_make_main) to { menuFor = null; onMain(tile) })
            }
            add(stringResource(if (pip) R.string.multi_layout_grid else R.string.multi_layout_pip) to { menuFor = null; onPip(!pip) })
            if (!pip) {
                add(stringResource(if (frame) R.string.multi_frame_tile else R.string.multi_frame_picture) to { menuFor = null; onFrame(!frame) })
            }
            add(stringResource(R.string.multi_remove) to { menuFor = null; onRemove(tile) })
            if (tiles.size < MULTI_MAX) {
                add(stringResource(R.string.multi_add_tile) to { menuFor = null; onAdd() })
            }
        }
        ContextMenu(menuTitle, items) { menuFor = null }
    }
}

/**
 * The corner tiles lie inside the main one, where the D-pad finds nothing by itself. Not composable: written in the loop, its
 * remembered lambda was a group that came and went with the layout, and every tile (and stream) started again.
 */
private fun cornerKeys(i: Int, tiles: List<MultiTile>, of: (MultiTile?) -> FocusRequester): Modifier = Modifier.focusProperties {
    if (i == 0) { right = of(tiles.getOrNull(1)); down = of(tiles.getOrNull(1)) }
    else { left = of(tiles[0]); up = of(tiles.getOrNull(i + 1)); down = of(tiles.getOrNull(i - 1)) }
}

/** The category arrows' next index, wrapping round; 0 when there's nothing to choose from. */
internal fun cycle(i: Int, dir: Int, n: Int) = if (n == 0) 0 else ((i + dir) % n + n) % n

/** Where the grid's "+ Add" tile goes: the next space, while there's room (none in the corner layout, none with nothing chosen yet). */
internal fun addTileSlots(n: Int, pip: Boolean): List<Int> = if (pip || n == 0 || n >= MULTI_MAX) emptyList() else listOf(n)

internal class MultiRect(val x: Float, val y: Float, val w: Float, val h: Float)

/** Where tile [i] of [n] goes on a [w] x [h] dp screen. Grid: 1 = whole screen, 2 = side by side, 3–4 = two rows of two. */
internal fun multiRect(i: Int, n: Int, pip: Boolean, w: Float, h: Float): MultiRect {
    val gap = 8f
    if (pip) return if (i == 0) MultiRect(0f, 0f, w, h) else {
        val tw = w / 4; val th = tw * 9 / 16
        MultiRect(w - tw - 24, h - 24 - th * i - gap * (i - 1), tw, th) // up from the bottom right corner
    }
    val cols = if (n == 1) 1 else 2
    val rows = if (n <= 2) 1 else 2
    val tw = (w - gap * (cols + 1)) / cols; val th = (h - gap * (rows + 1)) / rows
    return MultiRect(gap + i % cols * (tw + gap), gap + i / cols * (th + gap), tw, th)
}

@Composable
private fun LiveTile(
    ch: com.matflixtv.app.data.db.ChannelEntity,
    pm: com.matflixtv.app.player.PlayerManager,
    name: String,
    live: LiveViewModel,
    onScreen: Boolean,
    sound: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onProviderConnectionLimit: () -> Unit,
    over: Boolean,
    bare: Boolean,
    frame: Boolean,
    /** How far through its programme, for the thin line under the label. */
    progress: Float? = null,
    onClick: () -> Unit,
) {
    // The app releases the player (#138); away from the screen (picking a tile to add) it only goes quiet.
    DisposableEffect(pm) { onDispose { runCatching { pm.player.volume = 0f } } }
    var problem by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(onScreen) {
        if (!onScreen) return@LaunchedEffect pm.stop()
        problem = null
        // Already playing this tile's stream (e.g. layout or picker toggled): never restart unnecessarily.
        if (pm.playingUrl.value == null) {
            if (!live.playInTile(pm, ch)) problem = context.getString(R.string.multi_locked)
        }
    }
    LaunchedEffect(pm) {
        pm.errors.collect { e ->
            if (e != null && isExplicitProviderConnectionLimitError(e)) {
                onProviderConnectionLimit()
            }
            problem = e?.let { com.matflixtv.app.player.playErrorText(context, it) }
        }
    }
    // The player is only rebuilt for a decoder change, which tiles never get: the volume stays set.
    LaunchedEffect(sound) { pm.player.volume = if (sound) 1f else 0f }
    val buffering by pm.buffering.collectAsState()
    TileSurface(
        pm = pm,
        label = name,
        sound = sound,
        paused = false,
        buffering = buffering,
        problem = problem,
        progress = progress,
        modifier = modifier,
        onFocused = onFocused,
        over = over,
        bare = bare,
        frame = frame,
        onClick = onClick,
    )
}

@Composable
private fun VodTile(
    tile: MultiTile.Vod,
    pm: com.matflixtv.app.player.PlayerManager,
    vod: VodViewModel,
    onScreen: Boolean,
    sound: Boolean,
    modifier: Modifier,
    onFocused: () -> Unit,
    onRegisterFlush: ((() -> Unit)?) -> Unit,
    onProviderConnectionLimit: () -> Unit,
    over: Boolean,
    bare: Boolean,
    frame: Boolean,
    onClick: () -> Unit,
) {
    DisposableEffect(pm, tile.tileKey) {
        onRegisterFlush { vod.saveTileProgress(tile, pm) }
        onDispose {
            runCatching { vod.saveTileProgress(tile, pm) }
            runCatching { pm.player.volume = 0f }
            onRegisterFlush(null)
        }
    }
    var problem by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var paused by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current

    LaunchedEffect(onScreen, tile.tileKey) {
        if (!onScreen) {
            vod.saveTileProgress(tile, pm)
            pm.stop()
            return@LaunchedEffect
        }
        problem = null
        // Already playing this tile's stream (e.g. layout toggled): don't restart from scratch.
        if (pm.playingUrl.value == null) {
            when (val res = vod.playInTile(pm, tile)) {
                VodViewModel.TilePlayResult.Started -> Unit
                is VodViewModel.TilePlayResult.Error -> problem = res.message
            }
        }
    }
    // Periodic progress indicator + watch-progress persistence every 20s for this tile only.
    LaunchedEffect(pm, onScreen, tile.tileKey) {
        if (!onScreen) return@LaunchedEffect
        var ticks = 0
        while (true) {
            kotlinx.coroutines.delay(2_000L)
            val p = pm.player
            paused = !p.playWhenReady
            val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
            progress = if (dur > 0L) (p.currentPosition.toFloat() / dur).coerceIn(0f, 1f) else null
            ticks++
            if (ticks % 10 == 0) vod.saveTileProgress(tile, pm)
        }
    }
    // Strict tile error isolation: playback errors stay on this tile only and never disturb other tiles.
    LaunchedEffect(pm) {
        pm.errors.collect { e ->
            if (e != null && !tile.isStremio && isExplicitProviderConnectionLimitError(e)) {
                onProviderConnectionLimit()
            }
            problem = e?.let {
                if (tile.isStremio) context.getString(R.string.vod_stremio_err_source_failed_title)
                else com.matflixtv.app.player.playErrorText(context, it)
            }
        }
    }
    LaunchedEffect(sound) { pm.player.volume = if (sound) 1f else 0f }
    val buffering by pm.buffering.collectAsState()
    TileSurface(
        pm = pm,
        label = tile.displayTitle,
        sound = sound,
        paused = paused,
        buffering = buffering,
        problem = problem,
        progress = progress,
        modifier = modifier,
        onFocused = onFocused,
        over = over,
        bare = bare,
        frame = frame,
        onClick = onClick,
    )
}

@Composable
private fun TileSurface(
    pm: com.matflixtv.app.player.PlayerManager,
    label: String,
    sound: Boolean,
    paused: Boolean,
    buffering: Boolean,
    problem: String?,
    progress: Float?,
    modifier: Modifier,
    onFocused: () -> Unit,
    over: Boolean,
    bare: Boolean,
    frame: Boolean,
    onClick: () -> Unit,
) {
    FocusBox(onClick, modifier, onFocused) { f ->
        // #210: the tile shrinks to the picture's 16:9 so the frame hugs the picture instead of the letterboxed half.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box((if (frame) Modifier.aspectRatio(16f / 9) else Modifier.fillMaxSize()).clip(RoundedCornerShape(if (bare) 0.dp else 10.dp)).background(Color(0xFF111111))) {
                // A video surface is put above another before it is first shown: a tile that moves into or out of the corner gets a new view.
                key(over) {
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).also {
                                if (over) (it.videoSurfaceView as? android.view.SurfaceView)?.setZOrderMediaOverlay(true)
                                it.useController = false
                                it.isFocusable = false
                                it.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                pm.attach(it)
                            }
                        },
                        onRelease = { pm.detach(it) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (buffering && problem == null) Spinner(Modifier.align(Alignment.Center), 28.dp, Color.White)
                problem?.let { Text(it, fontSize = 12.sp, color = Color.White, modifier = Modifier.align(Alignment.Center).padding(12.dp)) }
                if (!bare) androidx.compose.foundation.layout.Column(
                    Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x99000000))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    val suffix = buildString {
                        if (paused) append("  ⏸")
                        if (sound) append("  🔊")
                    }
                    Text(label + suffix, fontSize = 12.sp, color = Color.White, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    progress?.let {
                        Box(Modifier.padding(top = 3.dp).size(120.dp, 2.dp).background(Color(0x40FFFFFF))) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(it).background(Color.White))
                        }
                    }
                }
                if (f && !bare) Box(Modifier.fillMaxSize().border(if (frame) 1.5.dp else 3.dp, if (frame) Color.White.copy(alpha = .7f) else Color.White, RoundedCornerShape(10.dp)))
            }
        }
    }
}
