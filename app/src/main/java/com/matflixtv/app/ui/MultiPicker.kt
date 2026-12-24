package com.matflixtv.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.flow.flowOf
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.repo.RailEntry
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.glass

/**
 * 1.3 "Create your own Multi-Watch": the chosen channels (✓) and a category's channels to add (⊕), up to [MULTI_MAX],
 * over the dimmed tiles. ◀ ▶ on the category line steps through the guide's category list.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun MultiPicker(chosen: List<ChannelEntity>, live: LiveViewModel, tileProgs: Map<Long, List<GuideProgramme>>, onToggle: (ChannelEntity) -> Unit, onWatch: () -> Unit) {
    val strip by live.strip.collectAsState()
    val rail by live.rail.collectAsState()
    // Catch-up is a list of programmes, not channels to watch together.
    val entries = rail.orEmpty().map { it.entry }.filter { it !is RailEntry.CatchUp }
    var at by remember { mutableIntStateOf(0) }
    val entry = entries.getOrNull(at.coerceAtMost(entries.lastIndex.coerceAtLeast(0)))
    val list by remember(entry?.key) { entry?.let { live.railChannels(it) } ?: flowOf(emptyList()) }.collectAsState(emptyList())
    val progs by produceState(emptyMap<Long, List<GuideProgramme>>(), list) { value = live.programmesNow(list.take(200)) }
    val now = System.currentTimeMillis()
    val full = chosen.size >= MULTI_MAX
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; runCatching { first.requestFocus() } }

    Box(Modifier.fillMaxSize().background(Color(0x99000000))) {
        val glassy = LocalGlassBackdrop.current != null
        val panel = RoundedCornerShape(18.dp)
        Column(
            Modifier.align(Alignment.CenterEnd).padding(end = 28.dp, top = 24.dp, bottom = 24.dp).width(330.dp).fillMaxHeight()
                .clip(panel).then(if (glassy) Modifier.glass(panel) else Modifier.background(LocalTheme.current.colors.cell.copy(alpha = .96f)))
                .border(1.dp, Color(0x40FFFFFF), panel).padding(18.dp)
                // The tiles behind wait until the panel closes (Back, or Watch).
                .focusProperties { exit = { FocusRequester.Cancel } }.focusGroup(),
        ) {
            Text(stringResource(R.string.multi_create_title), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(stringResource(R.string.multi_create_sub, MULTI_MAX), fontSize = 12.sp, color = Color.White.copy(alpha = .75f))
            LazyColumn(Modifier.padding(top = 12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chosen.isNotEmpty()) item("watch") {
                    FocusBox(onClick = onWatch, modifier = Modifier.focusRequester(first)) { f ->
                        Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (f) Color.White else Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.multi_watch_n, chosen.size), fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (f) Color.Black else Color.White)
                        }
                    }
                }
                if (chosen.isNotEmpty()) item("selected") { Text(stringResource(R.string.multi_selected), fontSize = 12.sp, color = Color.White.copy(alpha = .75f), modifier = Modifier.padding(top = 4.dp)) }
                items(chosen, key = { "c${it.id}" }) { ch ->
                    PickRow(ch, ch.displayName(strip), tileProgs.now(ch, now), now, chosen = true, enabled = true) { onToggle(ch) }
                }
                if (entry != null) item("cats") {
                    // Left/Right on this line steps through the categories.
                    FocusBox(onClick = {}, modifier = (if (chosen.isEmpty()) Modifier.focusRequester(first) else Modifier).onPreviewKeyEvent { e ->
                        val dir = when (e.key) { Key.DirectionLeft -> -1; Key.DirectionRight -> 1; else -> 0 }
                        if (dir != 0 && e.type == KeyEventType.KeyDown) at = cycle(at, dir, entries.size)
                        dir != 0
                    }) { f ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (f) Color(0x33FFFFFF) else Color.Transparent).padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                            Text("◀   " + (if (entry.titleRes != 0) stringResource(entry.titleRes) else entry.title) + "   ▶", fontSize = 15.sp, fontWeight = FontWeight.Medium,
                                color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                items(list, key = { "l${it.id}" }) { ch ->
                    val isChosen = chosen.any { it.id == ch.id }
                    PickRow(ch, ch.displayName(strip), progs.now(ch, now), now, chosen = isChosen, enabled = isChosen || !full) { onToggle(ch) }
                }
            }
        }
    }
}

private fun Map<Long, List<GuideProgramme>>.now(ch: ChannelEntity, t: Long) = this[ch.id]?.firstOrNull { it.start <= t && t < it.stop }

/** A channel in the panel: name, programme, minutes left, and ✓ (chosen) or ⊕ (add; greyed when four are chosen). */
@Composable
private fun PickRow(ch: ChannelEntity, name: String, p: GuideProgramme?, now: Long, chosen: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FocusBox(onClick = { if (enabled) onClick() }) { f ->
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (f) Color.White else Color(0x1FFFFFFF)).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val fg = if (f) Color.Black else Color.White
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 11.sp, color = fg.copy(alpha = .7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(p?.title ?: name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                p?.let { Text(stringResource(R.string.live_overlay_min_left, ((it.stop - now) / 60_000).toInt().coerceAtLeast(0)), fontSize = 11.sp, color = fg.copy(alpha = .7f)) }
            }
            Box(Modifier.size(26.dp).clip(androidx.compose.foundation.shape.CircleShape).background(if (chosen) fg else Color.Transparent)
                .border(1.5.dp, fg.copy(alpha = if (enabled) 1f else .3f), androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                Text(if (chosen) "✓" else "+", fontSize = 14.sp, color = if (chosen) (if (f) Color.White else Color.Black) else fg.copy(alpha = if (enabled) 1f else .3f))
            }
        }
    }
}
