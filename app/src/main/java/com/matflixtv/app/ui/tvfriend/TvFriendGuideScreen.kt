package com.matflixtv.app.ui.tvfriend

import com.matflixtv.app.ui.live.heroProgrammes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.matflixtv.app.ui.autoHide
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.settings.HeaderSize
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.dayDate
import com.matflixtv.app.ui.live.CategoryRail
import com.matflixtv.app.ui.live.GLASS_GRID
import com.matflixtv.app.ui.live.GuideGrid
import com.matflixtv.app.ui.live.GuideMenus
import com.matflixtv.app.ui.live.Hero
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.live.Preview
import com.matflixtv.app.ui.live.PreviewEdge
import com.matflixtv.app.ui.live.Timeline
import com.matflixtv.app.ui.live.backOpensRail
import com.matflixtv.app.ui.live.titleText
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.ui.live.heroBadges
import com.matflixtv.app.ui.live.rememberGuideState
import com.matflixtv.app.ui.theme.LocalTheme

/** Taller rows with a soft lighter focus; the channel column is wide enough for number, logo and name. */
val TV_FRIEND_GRID = GLASS_GRID.copy(rowHeight = 36.dp, channelCol = 230.dp, gap = 6.dp, focusedProgramme = Color(0x40FFFFFF))

/**
 * TV Friend guide: a column of menu icons on the far left, the category list (with its playlist headers) beside it when
 * Keep categories on the left is on (else it pops out), the preview top-centre with the focused programme to its right,
 * the date and time over the grid. Left goes grid → categories → menu, Right the other way.
 */
@Composable
fun TvFriendGuideScreen(vm: LiveViewModel, sideNav: @Composable (Modifier) -> Unit, onFullScreen: (ChannelEntity) -> Unit, menuFocus: androidx.compose.ui.focus.FocusRequester, pingMs: Int? = null,
                        /** Hide the menu until it's used, and it's hidden: the page slides left into its space (user, 15 Dec). */ menuHidden: Boolean = false) {
    val state = rememberGuideState(vm)
    androidx.compose.runtime.LaunchedEffect(vm.openRail) { if (vm.openRail) { vm.openRail = false; state.railOpen = true } }
    var screen by remember { mutableStateOf(Size.Zero) }
    val colors = LocalTheme.current.colors
    val docked = vm.settings.collectAsState().value.railDocked
    // Preview, programme and clock stay top-left; docked, the categories sit under them beside the grid.
    val start by androidx.compose.animation.core.animateDpAsState(if (menuHidden) HIDDEN_START else NAV_W + 8.dp, FRIEND_SLIDE, label = "friendStart")
    val gridStart = if (docked) start + RAIL_W + 12.dp else start
    Box(Modifier.fillMaxSize().background(colors.bg.first()).onSizeChanged { screen = Size(it.width.toFloat(), it.height.toFloat()) }) {
        // In from the edge: TVs that overscan cut the focus circle off at 12dp.
        // Right from the menu goes to what's beside it: the docked categories, else the guide row (focus search would find the closed category list and stop).
        sideNav(Modifier.align(Alignment.CenterStart).padding(start = 28.dp).onPreviewKeyEvent { e ->
            if (e.key != Key.DirectionRight) false
            else { if (e.type == KeyEventType.KeyDown) { if (docked) state.railOpen = true else runCatching { state.rowFocus.requestFocus() } }; true }
        })
        FriendLogo(Modifier.autoHide(menuHidden, false))
        Preview(vm, visible = state.previewing, screen = screen, edge = PreviewEdge.RIM, flatBg = colors.bg.first(), liveTop = 10.dp, liveEnd = 12.dp,
            modifier = Modifier.padding(start = start, top = 14.dp).size(PREVIEW_H * 16 / 9, PREVIEW_H))
        // Fixed height and clipped: a logo, title, times and description never reach the date or the grid.
        FriendHero(vm, Modifier.padding(start = start + PREVIEW_H * 16 / 9 + 20.dp, top = 18.dp, end = 32.dp).height(HERO_H).clipToBounds())
        Clock(vm, pingMs, !docked, Modifier.padding(start = start, top = 198.dp).width(PREVIEW_H * 16 / 9 + 12.dp + // no wider than the preview: the programme sits beside it
            if (vm.settings.collectAsState().value.playlistInGuide) 60.dp else 0.dp)) // the name needs more; the programme's text ends above this line
        // The other themes' hint, top right above the times (user, 15 Dec: TV Friend had none).
        if (com.matflixtv.app.ui.LocalShowNavHints.current) Text(stringResource(com.matflixtv.app.R.string.live_press_left).trim(), fontSize = 12.sp, color = colors.muted, maxLines = 1,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 203.dp, end = 40.dp)) // in from the edge: overscan cut "top" off (user, 15 Dec)
        GuideGrid(vm, state, TV_FRIEND_GRID, onFullScreen, onLeftAtStart = { state.railOpen = true }, rows = 7,
            modifier = Modifier.backOpensRail(vm, state).padding(start = gridStart, top = 222.dp, bottom = 8.dp, end = 12.dp).fillMaxSize())
        // heldFocus: closing the list refocuses the guide row unless a layout holds focus elsewhere.
        val toMenu = { state.heldFocus = menuFocus; state.railOpen = false }
        if (docked) CategoryRail(vm, state, menuFocus, Modifier.padding(start = start, top = 222.dp, bottom = 8.dp), docked = true, onLeft = toMenu)
        else if (state.railOpen) CategoryRail(vm, state, menuFocus, Modifier.padding(start = start - 8.dp), onLeft = toMenu)
        GuideMenus(vm, state)
    }
}

/** The menu column: 28dp in, a 40dp circle, and a gap. */
/** The app's logo in the top-left corner, above the menu (Live and the side-menu pages). */
@Composable
internal fun FriendLogo(modifier: Modifier = Modifier) = com.matflixtv.app.ui.AppLogo(modifier.padding(start = 23.dp, top = 14.dp).size(48.dp)) // 23dp in: overscan crops nearer the edge

private val NAV_W = 80.dp
/** Where the page starts with the side menu hidden. */
val HIDDEN_START = 16.dp
/** The slide: eased over 350 ms (the default spring covered most of it in one frame on a Chromecast). */
val FRIEND_SLIDE = androidx.compose.animation.core.tween<androidx.compose.ui.unit.Dp>(350, easing = androidx.compose.animation.core.FastOutSlowInEasing)
private val RAIL_W = 260.dp // CategoryRail's own width
private val PREVIEW_H = 176.dp
/** Down to just above the grid's time line: logo row, times, five lines of description and the progress bar. */
private val HERO_H = 184.dp // leaves the hint line above the grid clear

@Composable
private fun Clock(vm: LiveViewModel, pingMs: Int?, showCategory: Boolean, modifier: Modifier) {
    val now by vm.now.collectAsState()
    val muted = LocalTheme.current.colors.muted
    // As the other themes' hint line: the category (when its list isn't showing), ping and the guide's update state.
    androidx.compose.foundation.layout.Row(modifier, verticalAlignment = Alignment.Bottom) {
        Text("${dayDate(now)}, ${clockTime(now)}", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color.White)
        if (showCategory) vm.entry.collectAsState().value?.let { e ->
            Text("  |  ${e.titleText()}", fontSize = 13.sp, color = muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false))
        }
        if (vm.settings.collectAsState().value.playlistInGuide) vm.playlistName.collectAsState().value?.let {
            Text("  |  $it", fontSize = 13.sp, color = muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 150.dp)) }
        pingMs?.let { Text("  |  ${com.matflixtv.app.ui.pingLabel(it)}", fontSize = 13.sp, color = muted, maxLines = 1, softWrap = false) }
        val waiting = vm.guideWaiting.collectAsState().value
        waiting?.let { Text(com.matflixtv.app.ui.live.guideWaitText(it), fontSize = 13.sp, color = muted, maxLines = 1, softWrap = false) }
        if (waiting == null && vm.guideUpdating.collectAsState().value) Text(vm.guideProgress.collectAsState().value?.let { "  " + com.matflixtv.app.ui.settings.guideProgressText(it, short = true) } ?: stringResource(com.matflixtv.app.R.string.live_updating_guide),
            fontSize = 13.sp, color = muted, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/** The focused channel's programme beside the preview (the shared hero, its large layout). */
@Composable
private fun FriendHero(vm: LiveViewModel, modifier: Modifier) {
    val channels by vm.channels.collectAsState()
    val programmes by vm.programmes.collectAsState()
    val now by vm.now.collectAsState()
    val focused by vm.focused.collectAsState()
    val strip by vm.strip.collectAsState()
    val logoSource by vm.logoSource.collectAsState()
    val previewingId by vm.previewingId.collectAsState()
    val formats by vm.player.formats.collectAsState()
    val cursor by vm.cursor.collectAsState()
    val hero = channels.find { it.id == focused?.id } ?: focused
    Box(modifier) {
        // Medium: the logo beside the title, so times and two lines of description fit beside the preview.
        Hero(hero, hero?.displayName(strip).orEmpty(), heroProgrammes(vm, focused, programmes, channels), now, logoSource, heroBadges(focused?.id, previewingId, formats), Modifier,
            HeaderSize.MEDIUM, at = Timeline.cursorAt(cursor, now, vm.inPast.collectAsState().value), sky = true, descLines = 5)
    }
}
