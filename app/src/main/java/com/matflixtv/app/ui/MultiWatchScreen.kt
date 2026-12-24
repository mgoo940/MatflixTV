package com.matflixtv.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.ui.live.LiveViewModel

/**
 * #65 Multi-Watch: up to four live channels, each in its own player. Only the focused tile has sound; OK opens a menu
 * (Watch full screen, layout, Remove); Back leaves. Tiles play only while the app is on screen, like the main player.
 */
@Composable
fun MultiWatchScreen(channels: List<ChannelEntity>, live: LiveViewModel, /** #81: the first channel fills the screen, the others sit small in its corner. */ pip: Boolean, onPip: (Boolean) -> Unit,
                     /** #210: thin frame round the picture. */ frame: Boolean, onFrame: (Boolean) -> Unit,
                     onMain: (ChannelEntity) -> Unit, onFull: (ChannelEntity) -> Unit, onRemove: (ChannelEntity) -> Unit, onAdd: () -> Unit,
                     /** #138: a channel's tile player, kept by the app while the guide is open to add one. */ tilePlayer: (Long) -> com.matflixtv.app.player.PlayerManager,
                     /** 1.3: the channel panel ("Create your own Multi-Watch"), and what its ✓/⊕ does. */ pickerOpen: Boolean = false, onPicker: (Boolean) -> Unit = {},
                     onToggle: (ChannelEntity) -> Unit = {}, /** Back's choice: true = close Multi-Watch (its channels go), false = keep them for next time. */ onLeave: ((Boolean) -> Unit)? = null) {
    val strip by live.strip.collectAsState()
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val onScreen = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    var focusedId by remember { mutableStateOf<Long?>(null) }
    var menuFor by remember { mutableStateOf<ChannelEntity?>(null) }
    val first = remember { FocusRequester() }
    // Tile labels: what's on, refreshed each minute.
    val progs by androidx.compose.runtime.produceState(emptyMap<Long, List<com.matflixtv.app.data.repo.GuideProgramme>>(), channels) {
        while (true) { value = live.programmesNow(channels); kotlinx.coroutines.delay(60_000) }
    }
    val now = System.currentTimeMillis()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // One box whatever the layout, so a tile keeps its player (and stream) when the layout changes.
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
            val of = remember { HashMap<Long, FocusRequester>().let { all -> { ch: ChannelEntity? -> ch?.let { all.getOrPut(it.id) { FocusRequester() } } ?: FocusRequester.Default } } }
            val adds = addTileSlots(channels.size, pip)
            val slots = channels.size + adds.size
            channels.forEachIndexed { i, ch ->
                key(ch.id) {
                    val r = multiRect(i, slots, pip, maxWidth.value, maxHeight.value)
                    val p = progs[ch.id]?.firstOrNull { it.start <= now && now < it.stop }
                    val label = listOfNotNull(ch.number?.toString(), ch.displayName(strip)).joinToString("  ") + (p?.let { " · " + it.title } ?: "")
                    Tile(ch, tilePlayer(ch.id), label, live, onScreen, sound = focusedId == ch.id,
                        Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp).focusRequester(of(ch)).then(if (i == 0) Modifier.focusRequester(first) else Modifier).then(if (pip) cornerKeys(i, channels, of) else Modifier),
                        onFocused = { focusedId = ch.id }, over = pip && i > 0, bare = pip && i == 0, frame = frame && !pip,
                        progress = p?.let { com.matflixtv.app.ui.home.progressOf(it, now) }) { menuFor = ch }
                }
            }
            // "+ Add a channel" in the next empty space of the grid: opens the panel.
            adds.forEach { i ->
                val r = multiRect(i, slots, false, maxWidth.value, maxHeight.value)
                FocusBox(onClick = { onPicker(true) }, modifier = Modifier.offset(r.x.dp, r.y.dp).size(r.w.dp, r.h.dp)) { f ->
                    androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(if (f) Color(0xFF2A3560) else Color(0xFF1B2244))
                        .border(if (f) 3.dp else 0.dp, Color.White, RoundedCornerShape(10.dp)),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("+", fontSize = 34.sp, color = Color.White)
                        Text(stringResource(R.string.multi_add_tile), fontSize = 14.sp, color = Color.White)
                    }
                }
            }
        }
        // Shown for a few seconds when Multi-Watch opens or a tile is added or removed, then out of the way.
        var hint by remember { mutableStateOf(true) }
        LaunchedEffect(channels.size) { hint = true; kotlinx.coroutines.delay(6_000); hint = false }
        if (hint && !pickerOpen && channels.isNotEmpty() && channels.size < com.matflixtv.app.ui.MULTI_MAX) Text(stringResource(R.string.multi_hint), fontSize = 11.sp, color = Color.White,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x99000000))
                .padding(horizontal = 12.dp, vertical = 5.dp))
    }
    if (pickerOpen) {
        androidx.activity.compose.BackHandler { onPicker(false) }
        MultiPicker(channels, live, progs, onToggle = onToggle, onWatch = { onPicker(false) })
    }
    var leaving by remember { mutableStateOf(false) }
    if (onLeave != null) androidx.activity.compose.BackHandler(enabled = !pickerOpen && menuFor == null && !leaving) { leaving = true }
    if (leaving && onLeave != null) MenuFrame(stringResource(R.string.multi_leave_title), onDismiss = { leaving = false }) { f ->
        MenuItem(stringResource(R.string.multi_leave_close), Modifier.focusRequester(f)) { leaving = false; onLeave(true) }
        MenuItem(stringResource(R.string.multi_leave_keep), Modifier) { leaving = false; onLeave(false) }
    }
    // The panel closed (or never open): focus goes back to the tiles.
    LaunchedEffect(pickerOpen) { if (!pickerOpen) { androidx.compose.runtime.withFrameNanos { }; runCatching { first.requestFocus() } } }
    menuFor?.let { ch ->
        ContextMenu(ch.displayName(strip), listOf(stringResource(R.string.sports_watch_full) to { menuFor = null; onFull(ch) }) +
            (if (pip && ch.id != channels.firstOrNull()?.id) listOf(stringResource(R.string.multi_make_main) to { menuFor = null; onMain(ch) }) else emptyList()) + listOf(
            stringResource(if (pip) R.string.multi_layout_grid else R.string.multi_layout_pip) to { menuFor = null; onPip(!pip) },
        ) + (if (!pip) listOf(stringResource(if (frame) R.string.multi_frame_tile else R.string.multi_frame_picture) to { menuFor = null; onFrame(!frame) }) else emptyList()) + listOf(
            stringResource(R.string.multi_remove) to { menuFor = null; onRemove(ch) },
        ) + (if (channels.size < com.matflixtv.app.ui.MULTI_MAX) listOf(stringResource(R.string.multi_add_channel) to { menuFor = null; onAdd() }) else emptyList())) { menuFor = null }
    }
}

/**
 * The corner tiles lie inside the main one, where the D-pad finds nothing by itself. Not composable: written in the loop, its
 * remembered lambda was a group that came and went with the layout, and every tile (and stream) started again.
 */
private fun cornerKeys(i: Int, channels: List<ChannelEntity>, of: (ChannelEntity?) -> FocusRequester): Modifier = Modifier.focusProperties {
    if (i == 0) { right = of(channels.getOrNull(1)); down = of(channels.getOrNull(1)) }
    else { left = of(channels[0]); up = of(channels.getOrNull(i + 1)); down = of(channels.getOrNull(i - 1)) }
}

/** The category arrows' next index, wrapping round; 0 when there's nothing to choose from. */
internal fun cycle(i: Int, dir: Int, n: Int) = if (n == 0) 0 else ((i + dir) % n + n) % n

/** Where the grid's "+ Add a channel" tile goes: the next space, while there's room (none in the corner layout, none with nothing chosen yet). */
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
private fun Tile(ch: ChannelEntity, pm: com.matflixtv.app.player.PlayerManager, name: String, live: LiveViewModel, onScreen: Boolean, sound: Boolean, modifier: Modifier, onFocused: () -> Unit, over: Boolean, bare: Boolean, frame: Boolean,
                 /** How far through its programme, for the thin line under the label. */ progress: Float? = null, onClick: () -> Unit) {
    // The app releases the player (#138); away from the screen (picking a channel to add) it only goes quiet.
    DisposableEffect(pm) { onDispose { runCatching { pm.player.volume = 0f } } }
    var problem by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(onScreen) {
        if (!onScreen) return@LaunchedEffect pm.stop()
        problem = null
        if (!live.playInTile(pm, ch)) problem = context.getString(R.string.multi_locked)
    }
    LaunchedEffect(pm) { pm.errors.collect { e -> problem = e?.let { com.matflixtv.app.player.playErrorText(context, it) } } }
    // The player is only rebuilt for a decoder change, which tiles never get: the volume stays set.
    LaunchedEffect(sound) { pm.player.volume = if (sound) 1f else 0f }
    val buffering by pm.buffering.collectAsState()
    FocusBox(onClick, modifier, onFocused) { f ->
        // #210: the tile shrinks to the picture's 16:9 so the frame hugs the picture instead of the letterboxed half.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box((if (frame) Modifier.aspectRatio(16f / 9) else Modifier.fillMaxSize()).clip(RoundedCornerShape(if (bare) 0.dp else 10.dp)).background(Color(0xFF111111))) {
            // A video surface is put above another before it is first shown: a tile that moves into or out of the corner gets a new view.
            key(over) { AndroidView(factory = { ctx -> PlayerView(ctx).also {
                    if (over) (it.videoSurfaceView as? android.view.SurfaceView)?.setZOrderMediaOverlay(true)
                    it.useController = false
                    it.isFocusable = false
                    it.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    pm.attach(it)
                } }, onRelease = { pm.detach(it) }, modifier = Modifier.fillMaxSize()) }
            if (buffering && problem == null) Spinner(Modifier.align(Alignment.Center), 28.dp, Color.White)
            problem?.let { Text(it, fontSize = 12.sp, color = Color.White, modifier = Modifier.align(Alignment.Center).padding(12.dp)) }
            if (!bare) androidx.compose.foundation.layout.Column(Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x99000000))
                .padding(horizontal = 8.dp, vertical = 3.dp)) {
                Text(name + if (sound) "  🔊" else "", fontSize = 12.sp, color = Color.White, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                progress?.let { Box(Modifier.padding(top = 3.dp).size(120.dp, 2.dp).background(Color(0x40FFFFFF))) { Box(Modifier.fillMaxHeight().fillMaxWidth(it).background(Color.White)) } }
            }
            if (f && !bare) Box(Modifier.fillMaxSize().border(if (frame) 1.5.dp else 3.dp, if (frame) Color.White.copy(alpha = .7f) else Color.White, RoundedCornerShape(10.dp)))
        }
        }
    }
}
