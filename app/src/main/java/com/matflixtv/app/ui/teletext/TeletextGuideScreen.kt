package com.matflixtv.app.ui.teletext

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.dayDate
import com.matflixtv.app.ui.live.CategoryRail
import com.matflixtv.app.ui.live.GridStyle
import com.matflixtv.app.ui.live.GuideGrid
import com.matflixtv.app.ui.live.GuideMenus
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.live.Preview
import com.matflixtv.app.ui.live.PreviewEdge
import com.matflixtv.app.ui.live.Timeline
import com.matflixtv.app.ui.live.backOpensRail
import com.matflixtv.app.ui.live.rememberGuideState
import com.matflixtv.app.ui.live.titleText

// The teletext palette.
private val YELLOW = Color(0xFFFFFF00)
private val CYAN = Color(0xFF00FFFF)
private val GREEN = Color(0xFF00FF00)
private val RED = Color(0xFFFF0000)
private val BLUE = Color(0xFF0000AA)

/** Square blue blocks, yellow focus, 2 hours across, numbers first, as a teletext TV listings page. */
val TELETEXT_GRID = GridStyle(28.dp, 200.dp, 6.dp, 120, 2.dp, androidx.compose.ui.text.font.FontWeight.Normal, focusedProgramme = YELLOW,
    focusedProgrammeText = Color.Black, boxed = true, numberFirst = true, headerColor = YELLOW)

/**
 * Teletext theme guide: a "P100" page header with a ticking clock, a blue double-height title band, the focused
 * channel's programme in teletext colours beside a square preview, the guide grid, and a Fastext row of hints.
 */
@Composable
fun TeletextGuideScreen(vm: LiveViewModel, nav: @Composable () -> Unit, onFullScreen: (ChannelEntity) -> Unit, menuFocus: androidx.compose.ui.focus.FocusRequester) {
    val state = rememberGuideState(vm)
    androidx.compose.runtime.LaunchedEffect(vm.openRail) { if (vm.openRail) { vm.openRail = false; state.railOpen = true } }
    val entry by vm.entry.collectAsState()
    var screen by remember { mutableStateOf(Size.Zero) }
    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { screen = Size(it.width.toFloat(), it.height.toFloat()) }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            PageHeader(Modifier.padding(top = 8.dp))
            Box(Modifier.padding(top = 6.dp)) { nav() }
            // The double-height title band.
            Row(Modifier.padding(top = 8.dp).fillMaxWidth().height(40.dp).background(BLUE).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.live_tab_live).uppercase(), fontSize = 30.sp, color = YELLOW, modifier = Modifier.weight(1f))
                Text(entry?.titleText().orEmpty().uppercase(), fontSize = 16.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.padding(top = 8.dp).height(160.dp)) {
                Programme(vm, Modifier.weight(1f).padding(end = 16.dp))
                Preview(vm, visible = state.previewing, screen = screen, edge = PreviewEdge.NONE, liveTop = 8.dp, liveEnd = 8.dp, modifier = Modifier.size(160.dp * 16 / 9, 160.dp))
            }
            if (com.matflixtv.app.ui.LocalShowNavHints.current) Text(stringResource(R.string.live_press_left).trim(), fontSize = 12.sp, color = CYAN, maxLines = 1, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
            GuideGrid(vm, state, TELETEXT_GRID, onFullScreen, onLeftAtStart = { state.railOpen = true }, rows = 6,
                modifier = Modifier.backOpensRail(vm, state).weight(1f))
            Fastext(Modifier.padding(top = 6.dp, bottom = 18.dp))
        }
        if (state.railOpen) CategoryRail(vm, state, menuFocus)
        GuideMenus(vm, state)
    }
}

/** "P100  MATFLIX TEXT 100  Sun 13/12  22:58:31": the line every teletext page starts with; the seconds tick. */
@Composable
private fun PageHeader(modifier: Modifier) {
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(1_000 - System.currentTimeMillis() % 1_000); value = System.currentTimeMillis() } }
    val secs = (now / 1000 % 60).toString().padStart(2, '0')
    Row(modifier.fillMaxWidth().height(22.dp), horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("P100", fontSize = 16.sp, color = Color.White)
        Text("MATFLIX TEXT 100", fontSize = 16.sp, color = CYAN, modifier = Modifier.weight(1f))
        Text(dayDate(now), fontSize = 16.sp, color = Color.White)
        Text(if (com.matflixtv.app.ui.use24Hour) "${clockTime(now)}:$secs" else clockTime(now), fontSize = 16.sp, color = YELLOW)
    }
}

/** The focused channel: name in cyan, now/next in white, its times in yellow and the description in green. */
@Composable
private fun Programme(vm: LiveViewModel, modifier: Modifier) {
    val focused by vm.focused.collectAsState()
    val programmes by vm.programmes.collectAsState()
    val now by vm.now.collectAsState()
    val strip by vm.strip.collectAsState()
    val cursor by vm.cursor.collectAsState()
    val ch = focused ?: return
    val at = Timeline.cursorAt(cursor, now, vm.inPast.collectAsState().value)
    val cur = programmes[ch.id].orEmpty().firstOrNull { it.start <= at && at < it.stop }
    Column(modifier) {
        Text(ch.displayName(strip).uppercase(), fontSize = 16.sp, color = CYAN, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(cur?.title ?: stringResource(R.string.live_no_guide_info), fontSize = 22.sp, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp))
        cur?.let { p ->
            Text("${clockTime(p.start)}-${clockTime(p.stop)}", fontSize = 15.sp, color = YELLOW, modifier = Modifier.padding(top = 4.dp))
            p.desc?.let { Text(it, fontSize = 13.sp, lineHeight = 17.sp, color = GREEN, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)) }
        }
    }
}

/** The Fastext row: the four coloured words along the bottom of a teletext page, here as the guide's key hints. */
@Composable
private fun Fastext(modifier: Modifier) {
    Row(modifier.fillMaxWidth()) {
        listOf(RED to R.string.tt_fastext_categories, GREEN to R.string.tt_fastext_watch, YELLOW to R.string.tt_fastext_options, CYAN to R.string.tt_fastext_menu).forEach { (c, s) ->
            Text(stringResource(s), fontSize = 14.sp, color = c, maxLines = 1, modifier = Modifier.weight(1f))
        }
    }
}
