package org.imdtv.iptvtv.ui.sports

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import org.imdtv.iptvtv.R
import org.imdtv.iptvtv.data.catalogue.displayName
import org.imdtv.iptvtv.data.db.ChannelEntity
import org.imdtv.iptvtv.data.sports.Game
import org.imdtv.iptvtv.ui.live.LiveViewModel

/** #96: a followed team's game is about to start. Watch plays the channel showing it (when the guide has one), Match opens its page. */
@Composable
fun GameReminderPrompt(vm: SportsViewModel, live: LiveViewModel, onWatch: (ChannelEntity) -> Unit, onMatch: (Game) -> Unit) {
    val g = vm.dueGame.collectAsState().value ?: return
    val strip = live.strip.value
    // Looked up before the popup shows, so focus starts on Watch when there is a channel.
    val looked by produceState<Pair<Game?, ChannelEntity?>>(null to null, g) { value = g to vm.whereToWatch(g, strip).firstOrNull()?.ch }
    if (looked.first != g) return
    val ch = looked.second
    val title = "${g.home.name} v ${g.away.name}"
    val time = org.imdtv.iptvtv.ui.clockTime(g.start)
    fun close() { vm.dueGame.value = null }
    org.imdtv.iptvtv.ui.MenuFrame(stringResource(R.string.live_reminder_title), onDismiss = ::close) { first ->
        Text(if (ch != null) stringResource(R.string.live_reminder_body, title, time, ch.displayName(strip)) else stringResource(R.string.sports_reminder_body, title, time),
            fontSize = 15.sp, color = Color.White, modifier = Modifier.padding(bottom = 10.dp))
        if (ch != null) org.imdtv.iptvtv.ui.MenuItem(stringResource(R.string.set_b_watch), Modifier.focusRequester(first)) { close(); onWatch(ch) }
        org.imdtv.iptvtv.ui.MenuItem(stringResource(R.string.sports_reminder_match), if (ch == null) Modifier.focusRequester(first) else Modifier) { close(); onMatch(g) }
        org.imdtv.iptvtv.ui.MenuItem(stringResource(R.string.live_reminder_dismiss), Modifier) { close() }
    }
}
