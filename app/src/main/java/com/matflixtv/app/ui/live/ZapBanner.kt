package com.matflixtv.app.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.ui.clockTime

/** #117: after a zap or opening live TV from Home, shows the channel and what's on without taking keys (Up/Down keep zapping). */
@Composable
fun ZapBanner(vm: LiveViewModel, modifier: Modifier = Modifier) {
    val now by vm.now.collectAsState()
    val focused by vm.focused.collectAsState()
    val channels by vm.channels.collectAsState()
    val programmes by vm.programmes.collectAsState()
    val homeProgs by vm.homeProgrammes.collectAsState()
    val recentProgs by vm.recentProgrammes.collectAsState()
    val sportProgs by vm.homeSportNow.collectAsState()
    val strip by vm.strip.collectAsState()
    val logoSource by vm.logoSource.collectAsState()
    val ch = channels.find { it.id == focused?.id } ?: focused ?: return
    val progs = programmes[ch.id].orEmpty()
        .ifEmpty { homeProgs[ch.id].orEmpty() }
        .ifEmpty { recentProgs[ch.id].orEmpty() }
        .ifEmpty { sportProgs?.get(ch.id).orEmpty() }
    val cur = progs.firstOrNull { it.start <= now && now < it.stop }
    val next = progs.firstOrNull { it.start >= (cur?.stop ?: now) }
    val number = (ch.customNumber ?: ch.number)?.takeIf { com.matflixtv.app.ui.LocalShowNumbers.current }?.let { "$it  " }.orEmpty()
    Row(modifier.testTag("liveZapBanner").padding(horizontal = 48.dp, vertical = 32.dp).background(Color(0xD9000000), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        com.matflixtv.app.ui.HeaderLogo(ch, logoSource, 64.dp, 44.dp, fontSize = 14.sp)
        Spacer(Modifier.width(14.dp))
        Column {
            Text(number + ch.displayName(strip), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            cur?.let { Text("${clockTime(it.start)} – ${clockTime(it.stop)}  ${it.title}", fontSize = 14.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            next?.let { Text(stringResource(R.string.live_overlay_next, clockTime(it.start), it.title), fontSize = 13.sp, color = Color.White.copy(alpha = .7f), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}
