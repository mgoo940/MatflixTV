package com.matflixtv.app.ui.live

import com.matflixtv.app.ui.onTouchTap
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import com.matflixtv.app.ui.theme.LocalTheme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.drawWithCache
import androidx.tv.material3.Text
import com.matflixtv.app.ui.Spinner
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.settings.HeaderSize
import androidx.compose.foundation.border
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

@Composable
fun LiveGuideScreen(vm: LiveViewModel, nav: @Composable () -> Unit, onFullScreen: (ChannelEntity) -> Unit, menuFocus: androidx.compose.ui.focus.FocusRequester, pingMs: Int? = null) {
    val state = rememberGuideState(vm)
    androidx.compose.runtime.LaunchedEffect(vm.openRail) { if (vm.openRail) { vm.openRail = false; state.railOpen = true } }
    val rail by vm.rail.collectAsState()
    val entry by vm.entry.collectAsState()
    val updating by vm.guideUpdating.collectAsState()
    val waiting by vm.guideWaiting.collectAsState()
    val settings = vm.settings.collectAsState().value
    // Header size: everything below the nav moves up by [shift]; the grid gains rows of about the same height.
    val shift = com.matflixtv.app.data.settings.headerShiftDp(settings.headerSize).dp

    var screen by remember { mutableStateOf(Size.Zero) }
    val colors = LocalTheme.current.colors // read here so a theme change re-rasterises the cached background
    val backdrop = LocalGlassBackdrop.current // Liquid Glass: same layout, glass panels over its backdrop
    val inset = if (backdrop != null) 12.dp else 0.dp
    // Liquid's fixed hero panel ends at 312dp - shift (plus its 6dp shadow): the "◀ category" line sits below that.
    val gridTop = (if (backdrop != null) 334.dp else 306.dp) - shift
    val rows = settings.guideRows // already counts the header size (AppSettings.withHeader)
    // Liquid's framed preview, also Glass's when Preview fade is off: 16:9, as tall as the hero panel.
    val boxed = backdrop != null || !settings.previewFade
    val boxH = 232.dp - shift
    // #101: the category list docked on the left of the grid, which moves right to make room.
    val docked = settings.railDocked
    val gridStart = if (docked) 24.dp + 260.dp + 8.dp else 24.dp
    Box(Modifier.fillMaxSize().onSizeChanged { screen = Size(it.width.toFloat(), it.height.toFloat()) }.drawWithCache {
        // The Chromecast GPU is the bottleneck: rasterise the full-screen gradients once, then just blit them.
        val img = backdrop?.sharp ?: backgroundBitmap(colors, this, size, Offset.Zero, size)
        onDrawBehind { drawImage(img) }
    }) {
        Preview(vm, visible = state.previewing, screen = screen,
            edge = if (boxed) PreviewEdge.RIM else PreviewEdge.FADE, // rounded like the rest of the glass themes
            // Boxed: a smaller framed preview clear of the description panel; top and height match the hero panel,
            // so the nav pill never overlaps it. Fade: full corner preview, shrunk with the header.
            modifier = Modifier.align(Alignment.TopEnd).then(
                if (boxed) Modifier.padding(top = 80.dp, end = 30.dp).size(boxH * 16 / 9, boxH)
                else Modifier.size((300.dp - shift) * 53 / 30, 300.dp - shift)))
        // #160: categories docked, Down from the top menu goes into them (menu → categories → guide, as TV Friend's Left/Right).
        Box(Modifier.padding(start = 24.dp, top = 22.dp).then(if (docked) Modifier.onPreviewKeyEvent { e ->
            if (e.key != androidx.compose.ui.input.key.Key.DirectionDown) false
            else { if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) state.railOpen = true; true }
        } else Modifier)) { nav() }
        // Medium/Small: the hero runs up to the preview, so the description fits beside the title.
        val previewW = if (boxed) boxH * 16 / 9 + 30.dp else (300.dp - shift) * 53 / 30
        // Celestial Glass with the faded preview: Sky Glass style, text across ~60% of the screen over the faded video.
        val sky = backdrop == null && !boxed
        GuideHero(vm, Modifier.padding(start = 24.dp, top = 80.dp)
            .then(if (sky) Modifier.width(575.dp) else if (settings.headerSize == HeaderSize.LARGE) Modifier.width(450.dp) else Modifier.padding(end = previewW + 24.dp).fillMaxWidth())
            // Liquid Glass: a fixed-size panel, so moving focus doesn't re-rasterise it for each description length.
            .then(if (backdrop != null) Modifier.height(232.dp - shift) else Modifier).glass().padding(inset), settings.headerSize, sky)

        if (rail?.isEmpty() == true) {
            Text(stringResource(if (vm.hasChannels.collectAsState().value) R.string.live_all_hidden else R.string.live_no_channels), fontSize = 16.sp,
                color = Color.White, modifier = Modifier.padding(start = 24.dp, top = 380.dp))
        }
        // Touch: a tap on the "◀ category" line opens the rail (a remote presses Left).
        Row(Modifier.padding(start = gridStart, top = gridTop - 18.dp).onTouchTap { state.railOpen = true }, verticalAlignment = Alignment.CenterVertically) {
            Text(
                "◀ ${entry?.titleText().orEmpty()}", fontSize = 11.sp, color = Color.White, maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(colors.cellDim).padding(horizontal = 7.dp, vertical = 2.dp),
            )
            val hints = com.matflixtv.app.ui.LocalShowNavHints.current
            if (hints) Text(stringResource(R.string.live_press_left), fontSize = 11.sp, color = colors.muted)
            pingMs?.let { Text((if (hints) "  |  " else "  ") + com.matflixtv.app.ui.pingLabel(it), fontSize = 11.sp, color = colors.muted) }
            waiting?.let { Text(guideWaitText(it), fontSize = 11.sp, color = colors.muted) }
            if (waiting == null && updating) {
                Spacer(Modifier.width(16.dp)); Spinner(size = 11.dp, color = colors.muted)
                Text(vm.guideProgress.collectAsState().value?.let { "  " + com.matflixtv.app.ui.settings.guideProgressText(it, short = true) } ?: stringResource(R.string.live_updating_guide),
                    fontSize = 11.sp, color = colors.muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }

        // Glass and Liquid: the grid runs off the right edge and stops 12dp above the bottom, so the last row's border shows; GuideGrid splits it into 5–9 whole rows.
        // #187: docked, the list takes ~290dp, so a 1½-hour window (scrolling an hour on) keeps the highlighted programme on screen.
        val grid = (if (backdrop != null) LIQUID_GRID else GLASS_GRID).copy(gap = if (rows > 5) 2.dp else 4.dp).let { if (docked) it.copy(windowMin = 90) else it }
        GuideGrid(vm, state, grid, onFullScreen, onLeftAtStart = { state.railOpen = true }, rows = rows,
            modifier = Modifier.backOpensRail(vm, state).padding(start = gridStart, top = gridTop, bottom = 12.dp).fillMaxSize().glass(blur = false).padding(inset)) // no backdrop patch on the grid: the performance gate (ledger)
        if (docked) CategoryRail(vm, state, menuFocus, Modifier.padding(start = 24.dp, top = gridTop - 18.dp, bottom = 12.dp), docked = true)
        else if (state.railOpen) CategoryRail(vm, state, menuFocus)
        GuideMenus(vm, state)
    }
}

/** The hero reads focus, guide and stream format itself, so a key press recomposes only it and the rows, not the screen. */
@Composable
private fun GuideHero(vm: LiveViewModel, modifier: Modifier, size: HeaderSize, sky: Boolean) {
    val channels by vm.channels.collectAsState()
    val programmes by vm.programmes.collectAsState()
    val now by vm.now.collectAsState()
    val focused by vm.focused.collectAsState()
    val strip by vm.strip.collectAsState()
    val logoSource by vm.logoSource.collectAsState()
    val previewingId by vm.previewingId.collectAsState()
    val formats by vm.player.formats.collectAsState()
    val cursor by vm.cursor.collectAsState()
    val hero = channels.find { it.id == focused?.id } ?: focused // the list has the renamed copy
    Hero(hero, hero?.displayName(strip).orEmpty(), heroProgrammes(vm, focused, programmes, channels), now, logoSource, heroBadges(focused?.id, previewingId, formats), modifier, size,
        at = Timeline.cursorAt(cursor, now, vm.inPast.collectAsState().value), sky = sky,
        showName = vm.settings.collectAsState().value.channelWidth.scale > 1f)
}

/** The guide status line for [EpgRefreshWorker.waiting]. */
@Composable
fun guideWaitText(waiting: Long): String =
    if (waiting == com.matflixtv.app.work.EpgRefreshWorker.WAITING_FOR_NETWORK) stringResource(R.string.live_guide_waiting)
    else stringResource(R.string.live_guide_retry, android.text.format.DateFormat.getTimeFormat(androidx.compose.ui.platform.LocalContext.current).format(java.util.Date(waiting)))
