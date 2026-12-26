package com.matflixtv.app.ui.settings

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.relocation.bringIntoViewRequester
import com.matflixtv.app.data.settings.encodeDpadKeys
import androidx.compose.ui.draw.alpha
import com.matflixtv.app.R
import androidx.annotation.StringRes
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.theme.themeBackground

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.clip
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.data.settings.AudioDecoder
import com.matflixtv.app.ui.AppLogo
import com.matflixtv.app.ui.FocusBox

/** The left list, in the order a new user meets them (layout agreed 15 Dec, private/SETTINGS-LAYOUT-PROPOSAL.md). */
enum class SettingsGroup(val title: String, @StringRes val labelRes: Int) {
    PLAYLISTS("Playlists & servers", R.string.set_b_group_playlists_servers),
    SUBSCRIPTION("Subscription", R.string.set_b_group_subscription),
    // User, 18 Dec: Home's rows get a group of their own (glass themes only, which have the Home tab).
    HOME("Home", R.string.set_a_page_home), LIVE("Live TV", R.string.set_b_live_tv), EPG("TV guide (EPG)", R.string.set_b_group_epg),
    CHANNELS("Channels & categories", R.string.set_b_group_channels), VOD("Movies & Series", R.string.set_b_group_vod),
    RECORDING("Recording & live pause", R.string.set_b_group_recording), PICTURE("Picture & sound", R.string.set_b_group_picture),
    APPEARANCE("Appearance", R.string.set_b_group_appearance), REMOTE("Remote control", R.string.set_b_group_remote),
    PARENTAL("Parental controls", R.string.set_b_parental), SPORTS("SportsHub", R.string.live_tab_sports),
    SYSTEM("App", R.string.set_b_group_system),
    // User, 15 Dec: Backup & sync and About back in groups of their own.
    BACKUP("Backup & sync", R.string.set_b_group_backup), ABOUT("About", R.string.set_b_group_about),
}

/** The groups listed: Home only in the themes with a Home page. */
fun settingsGroups(home: Boolean) = SettingsGroup.entries.filter { home || it != SettingsGroup.HOME }

@OptIn(ExperimentalComposeUiApi::class)
/** Left: groups. Right: the focused group's rows. Back in the rows returns to the groups; Back there pops the screen. */
@Composable
fun SettingsScreen(vm: SettingsViewModel, onAddPlaylist: () -> Unit, onEditPlaylist: (Long) -> Unit, onDeletePlaylist: (Long) -> Unit, onUsePlaylist: (Long) -> Unit,
                   initialGroup: SettingsGroup = SettingsGroup.PLAYLISTS) {
    val s by vm.settings.collectAsState()
    // Back from Edit playlist (Settings left composition meanwhile): reopen that playlist's page.
    val editedPlaylist = remember { vm.playlistToReopen.also { vm.playlistToReopen = null } }
    // Reconnect account from an expired Stremio session dialog: open Media Servers -> Stremio directly.
    val stremioReconnectId = remember { vm.stremioReconnectProviderId.also { vm.stremioReconnectProviderId = null } }
    // A media server's playlist is edited from (and reopens under) its Media servers page; it isn't listed in Playlists.
    val editedServer = remember {
        if (stremioReconnectId != null) com.matflixtv.app.data.db.ProviderType.STREMIO
        else vm.providers.value.firstOrNull { it.id == editedPlaylist }?.type?.takeIf { it in SERVER_TYPES }
    }
    LaunchedEffect(stremioReconnectId) {
        if (stremioReconnectId != null) vm.stremio.startReconnect(stremioReconnectId)
    }
    val visibleGroups = remember(s.theme.hasHome) { settingsGroups(s.theme.hasHome) }
    var group by remember { mutableStateOf(if (editedPlaylist != null || stremioReconnectId != null) SettingsGroup.PLAYLISTS else initialGroup) }
    val activeGroup = if (group in visibleGroups) group else SettingsGroup.PLAYLISTS
    LaunchedEffect(s.theme.hasHome) {
        if (!s.theme.hasHome && group == SettingsGroup.HOME) group = SettingsGroup.PLAYLISTS
    }
    // Playlists & servers › Media servers: a page of its own; a server's pages open over it.
    var mediaOpen by remember { mutableStateOf(editedServer != null) }
    // Playlists & servers › Playlists: nested too (user, 15 Dec: several playlists above Media servers looked clunky). A playlist's page opens over it.
    var playlistsOpen by remember { mutableStateOf(editedPlaylist != null && editedServer == null) }
    var reopenPlaylists by remember { mutableStateOf(false) }
    val playlistsOpener = remember { FocusRequester() }
    var reopenMedia by remember { mutableStateOf(false) }
    val mediaOpener = remember { FocusRequester() }
    var inRows by remember { mutableStateOf(false) }
    // Focus parked on the group while a page swaps: don't draw it focused (it flashed white).
    var parked by remember { mutableStateOf(false) }
    LaunchedEffect(parked) { if (parked) { repeat(15) { withFrameNanos { } }; parked = false } } // fallback if focus stays on the group
    var page by remember { mutableStateOf<ChannelPage?>(null) }
    var reopen by remember { mutableStateOf<ChannelPage?>(null) }
    val groupFocus = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val rowsFocus = remember { FocusRequester() }
    var playlist by remember { mutableStateOf(editedPlaylist) }
    var sourcesOpen by remember { mutableStateOf(false) }
    var syncOpen by remember { mutableStateOf(false) }
    var reopenSync by remember { mutableStateOf(false) }
    val syncOpener = remember { FocusRequester() }
    var backupOpen by remember { mutableStateOf(false) }
    var reopenBackup by remember { mutableStateOf(false) }
    val backupOpener = remember { FocusRequester() }
    var reopenSources by remember { mutableStateOf(false) }
    val sourcesOpener = remember { FocusRequester() }
    var reopenPlaylist by remember { mutableStateOf<Long?>(null) }
    var server by remember { mutableStateOf(editedServer) } // Media servers › Plex / Jellyfin
    var reopenServer by remember { mutableStateOf<com.matflixtv.app.data.db.ProviderType?>(null) }
    val serverOpeners = remember { SERVER_TYPES.associateWith { FocusRequester() } }
    val openers = remember { ChannelPage.entries.associateWith { FocusRequester() } }
    /** Where focus goes when it next enters the rows pane (null = its first row). Not state: read only by `enter`. */
    val enterTarget = remember { object { var value: FocusRequester? = null } }
    val playlistOpeners = remember { mutableMapOf<Long, FocusRequester>() }
    // Closing a page puts focus back on the row that opened it.
    LaunchedEffect(page) {
        val back = reopen?.takeIf { page == it.parent } ?: return@LaunchedEffect
        // The opener row may take a few frames to appear (the parent page is rebuilt); until then requestFocus throws.
        // Focus enters the pane from the group list, and the pane's `enter` rule would send it to the first row.
        val target = openers[back] ?: rowsFocus
        enterTarget.value = target
        for (i in 0 until 10) { withFrameNanos { }; if (runCatching { target.requestFocus() }.isSuccess) break }
        enterTarget.value = null
        reopen = null
    }
    LaunchedEffect(sourcesOpen) {
        if (sourcesOpen || !reopenSources) return@LaunchedEffect
        enterTarget.value = sourcesOpener
        withFrameNanos { }
        runCatching { sourcesOpener.requestFocus() }
        enterTarget.value = null
        reopenSources = false
    }
    LaunchedEffect(mediaOpen) {
        if (mediaOpen || !reopenMedia) return@LaunchedEffect
        enterTarget.value = mediaOpener
        withFrameNanos { }
        runCatching { mediaOpener.requestFocus() }
        enterTarget.value = null
        reopenMedia = false
    }
    LaunchedEffect(playlistsOpen) {
        if (playlistsOpen || !reopenPlaylists) return@LaunchedEffect
        enterTarget.value = playlistsOpener
        withFrameNanos { }
        runCatching { playlistsOpener.requestFocus() }
        enterTarget.value = null
        reopenPlaylists = false
    }
    LaunchedEffect(syncOpen) {
        if (syncOpen || !reopenSync) return@LaunchedEffect
        enterTarget.value = syncOpener
        withFrameNanos { }
        runCatching { syncOpener.requestFocus() }
        enterTarget.value = null
        reopenSync = false
    }
    LaunchedEffect(backupOpen) {
        if (backupOpen || !reopenBackup) return@LaunchedEffect
        enterTarget.value = backupOpener
        withFrameNanos { }
        runCatching { backupOpener.requestFocus() }
        enterTarget.value = null
        reopenBackup = false
    }
    LaunchedEffect(server) {
        val back = reopenServer?.takeIf { server == null } ?: return@LaunchedEffect
        val target = serverOpeners[back] ?: rowsFocus
        enterTarget.value = target
        withFrameNanos { }
        runCatching { target.requestFocus() }
        enterTarget.value = null
        reopenServer = null
    }
    LaunchedEffect(playlist) {
        val back = reopenPlaylist?.takeIf { playlist == null } ?: return@LaunchedEffect
        withFrameNanos { }
        val exists = vm.providers.value.any { it.id == back }
        val target = if (exists) (playlistOpeners[back] ?: rowsFocus) else rowsFocus // a deleted playlist has no row
        enterTarget.value = target
        runCatching { target.requestFocus() }
        enterTarget.value = null
        reopenPlaylist = null
    }
    // Opened on a group (Gamestation XMB): focus its rows; otherwise the group list.
    LaunchedEffect(Unit) {
        val initialTarget = if (initialGroup != SettingsGroup.PLAYLISTS || editedPlaylist != null) rowsFocus else groupFocus
        for (i in 0 until 8) {
            withFrameNanos { }
            if (runCatching { initialTarget.requestFocus() }.isSuccess) break
        }
    }
    BackHandler(enabled = inRows) { runCatching { groupFocus.requestFocus() } }

    Box(Modifier.fillMaxSize().themeBackground(LocalTheme.current.colors.vodBg)) {
        // Header (#112): Settings | the open group | logo. The columns start below it, so the logo never covers a row.
        Column(Modifier.fillMaxSize().padding(start = 48.dp, end = 48.dp, top = 24.dp, bottom = 48.dp)) {
        val glassy = LocalGlassBackdrop.current != null // titles line up with the text inside the glass panels
        Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.set_b_settings), fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                modifier = Modifier.width(292.dp).padding(start = if (glassy) 12.dp else 0.dp))
            Text(stringResource(activeGroup.labelRes), fontSize = 20.sp, color = Color.White, modifier = Modifier.weight(1f).padding(start = if (glassy) 16.dp else 0.dp))
            AppLogo(Modifier.size(52.dp))
        }
        Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
            var focusRowsAfterSwitch by remember { mutableStateOf<SettingsGroup?>(null) }
            LaunchedEffect(activeGroup, focusRowsAfterSwitch) {
                if (focusRowsAfterSwitch != activeGroup) return@LaunchedEffect
                focusRowsAfterSwitch = null
                for (i in 0 until 6) {
                    withFrameNanos { }
                    if (runCatching { rowsFocus.requestFocus() }.isSuccess) break
                }
            }
            // Scrolls: Xcube's short frame clipped the last group (About).
            Column(Modifier.width(260.dp).glass().padding(if (LocalGlassBackdrop.current != null) 12.dp else 0.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                visibleGroups.forEach { g ->
                    fun selectGroup() {
                        if (g != activeGroup) {
                            page = null; playlist = null; sourcesOpen = false; mediaOpen = false
                            playlistsOpen = false; syncOpen = false; backupOpen = false; server = null
                            group = g
                        }
                    }
                    FocusBox(
                        onClick = {
                            if (g != activeGroup) {
                                selectGroup()
                                focusRowsAfterSwitch = g
                            } else {
                                runCatching { rowsFocus.requestFocus() }
                            }
                        },
                        modifier = if (g == activeGroup) Modifier.focusRequester(groupFocus) else Modifier,
                        onFocused = { selectGroup() },
                    ) { f ->
                        Text(
                            stringResource(g.labelRes), fontSize = 15.sp, color = if (f && !parked) Color.Black else if (g == activeGroup) Color.White else LocalTheme.current.colors.muted,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (f && !parked) Color.White else if (g == activeGroup) Color(0x1FFFFFFF) else Color.Transparent)
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                        )
                    }
                }
            }
            val pane = Modifier.weight(1f).glass().padding(if (LocalGlassBackdrop.current != null) 16.dp else 0.dp).onFocusChanged { inRows = it.hasFocus; if (it.hasFocus) parked = false }
                    // Enter on the first row; Up/Down past the ends stay put instead of jumping into the group list.
                    .focusProperties {
                        enter = { enterTarget.value ?: rowsFocus }
                        exit = {
                            when (it) {
                                FocusDirection.Up, FocusDirection.Down -> FocusRequester.Cancel
                                FocusDirection.Left -> groupFocus
                                else -> FocusRequester.Default // Back's requestFocus must still leave
                            }
                        }
                    }
                    .focusGroup()
                    // #157: a Left nobody handled, whose search finds nothing (rows lower than the last group), still goes back to the groups
                    .onKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown || e.key != Key.DirectionLeft) return@onKeyEvent false
                        if (!focusManager.moveFocus(FocusDirection.Left)) runCatching { groupFocus.requestFocus() }
                        true
                    }
            // Removing the focused node hands focus to the first focusable (Playlists), so park it on this group first.
            fun park() { parked = true; runCatching { groupFocus.requestFocus() } }
            page?.let { p ->
                key(p) {
                    ChannelPageView(p, vm, pane, first = rowsFocus, openers, restoring = reopen?.parent == p,
                        onOpen = { park(); reopen = null; page = it }) { park(); reopen = p; page = p.parent }
                }
            }
            playlist?.let { id ->
                PlaylistPage(vm, id, pane, rowsFocus, { vm.playlistToReopen = it; onEditPlaylist(it) }, onDeletePlaylist, onUsePlaylist) { park(); reopenPlaylist = id; playlist = null }
            }
            // A server's playlist page opens over its Media servers page, which comes back on closing it.
            server?.takeIf { playlist == null }?.let { t ->
                key(t) {
                    MediaServerPage(vm, t, pane, rowsFocus, focusFirst = reopenPlaylist == null, playlistOpeners, { park(); playlist = it }) { park(); reopenServer = t; server = null }
                }
            }
            if (sourcesOpen) EpgSourcesPage(vm, pane, rowsFocus, { park() }, { enterTarget.value = it }) { park(); reopenSources = true; sourcesOpen = false }
            // Hidden while one of its servers (or a server's playlist page) is open over it.
            if (mediaOpen && server == null && playlist == null) Column(pane.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BackHandler { park(); reopenMedia = true; mediaOpen = false }
                // Back from a server puts focus on its row (LaunchedEffect(server)); otherwise the first row.
                LaunchedEffect(Unit) { if (reopenServer == null && reopenPlaylist == null) { withFrameNanos { }; runCatching { rowsFocus.requestFocus() } } }
                Text(stringResource(R.string.set_b_group_media_servers), fontSize = 20.sp, color = Color.White, modifier = Modifier.padding(top = 6.dp, bottom = 18.dp))
                MediaServerRows(vm, Modifier.focusRequester(rowsFocus), serverOpeners) { park(); server = it }
            }
            if (playlistsOpen && playlist == null) Column(pane.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BackHandler { park(); reopenPlaylists = true; playlistsOpen = false }
                LaunchedEffect(Unit) { if (reopenPlaylist == null) { withFrameNanos { }; runCatching { rowsFocus.requestFocus() } } }
                Text(stringResource(R.string.set_b_group_playlists), fontSize = 20.sp, color = Color.White, modifier = Modifier.padding(top = 6.dp, bottom = 18.dp))
                PlaylistGroupRows(vm, Modifier.focusRequester(rowsFocus), playlistOpeners, onAddPlaylist) { park(); playlist = it }
            }
            if (syncOpen) SyncPage(vm, pane, rowsFocus) { park(); reopenSync = true; syncOpen = false }
            if (backupOpen) BackupPage(vm, pane, rowsFocus) { park(); reopenBackup = true; backupOpen = false }
            if (page == null && playlist == null && server == null && !sourcesOpen && !mediaOpen && !playlistsOpen && !syncOpen && !backupOpen) Column(pane.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val syncNow by vm.sync.state.collectAsState()
                syncNow.master?.takeIf { syncNow.role == com.matflixtv.app.data.sync.SyncRole.FOLLOWER }?.let {
                    Text(stringResource(R.string.set_b_following, it.name), fontSize = 14.sp, color = LocalTheme.current.colors.muted)
                }
                // The first row of a group takes rowsFocus, so OK/Right on a group lands on it.
                val first = Modifier.focusRequester(rowsFocus)
                when (activeGroup) {
                    SettingsGroup.PLAYLISTS -> {
                        SettingRow(stringResource(R.string.set_b_group_playlists), stringResource(R.string.set_b_playlists_expl), "${vm.providers.collectAsState().value.count { it.type !in SERVER_TYPES }} ›",
                            first.focusRequester(playlistsOpener)) { park(); playlistsOpen = true }
                        SettingRow(stringResource(R.string.set_b_group_media_servers), stringResource(R.string.set_b_media_servers_expl), "›",
                            Modifier.focusRequester(mediaOpener)) { park(); mediaOpen = true }
                    }
                    SettingsGroup.SUBSCRIPTION -> SubscriptionGroupRows(vm, first)
                    SettingsGroup.LIVE -> {
                        SettingsHeading(R.string.set_h_playing, top = false)
                        SwitchRow(stringResource(R.string.set_b_autoplay_title), stringResource(R.string.set_b_autoplay_expl),
                            s.autoplayOnScroll, first) { on -> vm.update { it.copy(autoplayOnScroll = on) } }
                        SwitchRow(stringResource(R.string.set_b_ok_full), stringResource(R.string.set_b_ok_full_expl),
                            s.okFullScreen) { on -> vm.update { it.copy(okFullScreen = on) } }
                        SwitchRow(stringResource(R.string.set_b_catch_up), stringResource(R.string.set_b_catch_up_expl), s.catchUpOn) { on -> vm.update { it.copy(catchUpOn = on) } }
                        if (s.catchUpOn) SwitchRow(stringResource(R.string.set_b_left_hold_catch_up), stringResource(R.string.set_b_left_hold_catch_up_expl), s.leftHoldCatchUp) { on -> vm.update { it.copy(leftHoldCatchUp = on) } }
                        SwitchRow(stringResource(R.string.set_b_catch_up_category), stringResource(R.string.set_b_catch_up_category_expl), s.showCatchUpCategory) { on -> vm.update { it.copy(showCatchUpCategory = on) } }
                        SwitchRow(stringResource(R.string.set_b_live_badge), stringResource(R.string.set_b_live_badge_expl), s.showLiveBadge) { on -> vm.update { it.copy(showLiveBadge = on) } }
                        ChoiceRow(stringResource(R.string.set_b_last_channel), stringResource(R.string.set_b_last_channel_expl),
                            com.matflixtv.app.data.settings.LastChannelOnStart.entries, s.lastChannelOnStart,
                            { stringResource(it.labelRes) }, default = AppSettings().lastChannelOnStart) { mode ->
                            vm.update { it.copy(lastChannelOnStart = mode) }
                        }
                        SettingsHeading(R.string.set_h_tv_guide)
                        SwitchRow(stringResource(R.string.set_b_wrap_list), stringResource(R.string.set_b_wrap_list_expl), s.wrapChannelList) { on -> vm.update { it.copy(wrapChannelList = on) } }
                        SwitchRow(stringResource(R.string.set_b_reminder_switch), stringResource(R.string.set_b_reminder_switch_expl), s.reminderSwitch) { on -> vm.update { it.copy(reminderSwitch = on) } }
                        ChoiceRow(stringResource(R.string.set_b_guide_timeout), stringResource(R.string.set_b_guide_timeout_expl), listOf(0, 1, 2, 5, 10, 30), s.guideTimeoutMin,
                            { if (it == 0) stringResource(R.string.set_b_off) else stringResource(R.string.set_b_minutes, it) }, default = 0) { v -> vm.update { it.copy(guideTimeoutMin = v) } }
                    }
                    SettingsGroup.EPG -> EpgGroupRows(vm, first, Modifier.focusRequester(sourcesOpener)) { park(); sourcesOpen = true }
                    SettingsGroup.CHANNELS -> ChannelGroupRows(vm, first, openers) { park(); page = it }
                    SettingsGroup.VOD -> {
                        SettingsHeading(R.string.set_h_vod_layout, top = false)
                        SwitchRow(stringResource(R.string.set_b_vod_tabs), stringResource(R.string.set_b_vod_tabs_expl), s.vodTabs, first) { on -> vm.update { it.copy(vodTabs = on) } }
                        ChoiceRow(stringResource(R.string.set_b_vod_sort), stringResource(R.string.set_b_vod_sort_expl), com.matflixtv.app.data.settings.VodSort.entries, s.vodSort,
                            { stringResource(it.labelRes) }, default = AppSettings().vodSort) { v -> vm.update { it.copy(vodSort = v) } }
                        SwitchRow(stringResource(R.string.set_b_vod_all_one), stringResource(R.string.set_b_vod_all_one_expl), s.vodAllOneList) { on -> vm.update { it.copy(vodAllOneList = on) } }
                        SwitchRow(
                            stringResource(R.string.set_b_vod_remove_prefixes),
                            stringResource(R.string.set_b_vod_remove_prefixes_expl),
                            s.removeVodTitlePrefixes,
                            Modifier.testTag("vodRemovePrefixesSwitch"),
                        ) { on -> vm.update { it.copy(removeVodTitlePrefixes = on) } }
                        SwitchRow(
                            stringResource(R.string.set_b_vod_merge_stremio_search),
                            stringResource(R.string.set_b_vod_merge_stremio_search_expl),
                            s.mergeIptvStremioSearch,
                            Modifier.testTag("vodMergeStremioSearchSwitch"),
                        ) { on -> vm.update { it.copy(mergeIptvStremioSearch = on) } }
                        SettingsHeading(R.string.set_h_vod_categories)
                        SwitchRow(stringResource(R.string.set_b_vod_recent), stringResource(R.string.set_b_vod_recent_expl), s.vodRecentlyAdded) { on -> vm.update { it.copy(vodRecentlyAdded = on) } }
                        // Trending and the automatic library come from TMDB: without a key they say where to add one.
                        val noKey = s.tmdbKey.isBlank()
                        SwitchRow(stringResource(R.string.set_b_vod_trending), stringResource(if (noKey) R.string.set_b_needs_tmdb_key else R.string.set_b_vod_trending_expl), s.vodTrending) { on ->
                            vm.update { it.copy(vodTrending = on) }; vm.startAutoLibrary(s.copy(vodTrending = on)) }
                        SwitchRow(stringResource(R.string.set_b_auto_library), stringResource(if (noKey) R.string.set_b_needs_tmdb_key else R.string.set_b_auto_library_expl), s.vodAutoLibrary) { on ->
                            vm.update { it.copy(vodAutoLibrary = on) }; vm.startAutoLibrary(s.copy(vodAutoLibrary = on)) }
                        if (s.vodAutoLibrary) SwitchRow(stringResource(R.string.set_b_auto_library_all), stringResource(R.string.set_b_auto_library_all_expl), s.vodAutoLibraryAll) { on -> vm.update { it.copy(vodAutoLibraryAll = on) } }
                        SettingsHeading(R.string.set_h_vod_playing)
                        SwitchRow(stringResource(R.string.set_b_autoplay_next), stringResource(R.string.set_b_autoplay_next_expl), s.autoplayNext) { on -> vm.update { it.copy(autoplayNext = on) } }
                        ChoiceRow(
                            stringResource(R.string.set_b_next_episode_timing),
                            stringResource(R.string.set_b_next_episode_timing_expl),
                            com.matflixtv.app.data.settings.NEXT_EPISODE_THRESHOLDS,
                            s.nextEpisodeThresholdSec,
                            { stringResource(R.string.set_b_next_episode_timing_s, it) },
                            default = AppSettings().nextEpisodeThresholdSec,
                        ) { sec -> vm.update { it.copy(nextEpisodeThresholdSec = sec) } }
                        SwitchRow(stringResource(R.string.set_b_external_player), stringResource(R.string.set_b_external_player_expl), s.externalPlayer) { on -> vm.update { it.copy(externalPlayer = on) } }
                        // User, 21 Dec: TMDB is a page of Movies & Series, not a group of its own.
                        SettingsHeading(R.string.set_h_vod_tmdb)
                        val tmdb = ChannelPage.TMDB
                        SettingRow(stringResource(tmdb.titleRes), stringResource(tmdb.explanationRes), "›", Modifier.focusRequester(openers.getValue(tmdb))) { park(); page = tmdb }
                    }
                    SettingsGroup.RECORDING -> com.matflixtv.app.recording.RecordingGroupRows(vm, first)
                    SettingsGroup.PICTURE -> {
                        SettingsHeading(R.string.set_h_picture, top = false)
                        SwitchRow(stringResource(R.string.set_b_match_fps), stringResource(R.string.set_b_match_fps_expl),
                            s.matchFrameRate, first) { on -> vm.update { it.copy(matchFrameRate = on) } }
                        SettingsHeading(R.string.set_h_sound)
                        ChoiceRow(stringResource(R.string.set_b_audio_decoder), stringResource(R.string.set_b_audio_decoder_expl),
                            listOf(AudioDecoder.SOFTWARE, AudioDecoder.HARDWARE), s.audioDecoder,
                            { if (it == AudioDecoder.HARDWARE) stringResource(R.string.set_b_hardware) else stringResource(R.string.set_b_software) }, default = AppSettings().audioDecoder) { d -> vm.update { it.copy(audioDecoder = d) } }
                        ChoiceRow(stringResource(R.string.set_b_audio_sync), stringResource(R.string.set_b_audio_sync_expl), (-1000..1000 step 50).toList(), s.audioDelayMs,
                            { if (it == 0) stringResource(R.string.set_b_audio_sync_off) else stringResource(R.string.set_b_audio_sync_ms, (if (it > 0) "+" else "") + it) },
                            default = AppSettings().audioDelayMs) { v -> vm.update { it.copy(audioDelayMs = v) } }
                        SettingsHeading(R.string.set_h_playback)
                        ChoiceRow(stringResource(R.string.set_b_buffer), stringResource(R.string.set_b_buffer_expl), listOf(0, 5, 10, 15, 30), s.bufferSeconds,
                            { if (it == 0) stringResource(R.string.set_b_buffer_default) else stringResource(R.string.set_b_buffer_s, it) },
                            ) { v -> vm.update { it.copy(bufferSeconds = v) } } // no "(Default)" tag: the option is already called Default
                        ChoiceRow(stringResource(R.string.set_b_skip_forward), stringResource(R.string.set_b_skip_forward_expl), listOf(0, 10, 15, 30, 60), s.skipForwardS,
                            { if (it == 0) stringResource(R.string.set_b_buffer_default) else stringResource(R.string.set_b_buffer_s, it) }) { v -> vm.update { it.copy(skipForwardS = v) } }
                        ChoiceRow(stringResource(R.string.set_b_skip_back), stringResource(R.string.set_b_skip_back_expl), listOf(0, 5, 10, 15, 30), s.skipBackS,
                            { if (it == 0) stringResource(R.string.set_b_buffer_default) else stringResource(R.string.set_b_buffer_s, it) }) { v -> vm.update { it.copy(skipBackS = v) } }
                        SwitchRow(stringResource(R.string.set_b_media_keys_skip), stringResource(R.string.set_b_media_keys_skip_expl), s.mediaKeysSkip) { on -> vm.update { it.copy(mediaKeysSkip = on) } }
                        val subs = ChannelPage.SUBTITLES
                        SettingRow(stringResource(subs.titleRes), stringResource(subs.explanationRes), "›", Modifier.focusRequester(openers.getValue(subs))) { park(); page = subs }
                    }
                    SettingsGroup.HOME -> HomeRows(vm, rowsFocus)
                    SettingsGroup.APPEARANCE -> PageRows(listOf(ChannelPage.APPEARANCE_APP, ChannelPage.APPEARANCE_LIVE, ChannelPage.APPEARANCE_VOD), vm, rowsFocus, openers) { park(); page = it }
                    SettingsGroup.REMOTE -> {
                        SettingsHeading(R.string.set_h_full_screen, top = false)
                        WatchingRows(vm, rowsFocus)
                        RemoteButtonsRows(vm)
                        SettingsHeading(R.string.set_h_tv_guide)
                        ChoiceRow(stringResource(R.string.set_b_back_guide), stringResource(R.string.set_b_back_guide_expl),
                            listOf(0, 1, 2), if (s.backToFullScreen) 2 else if (s.backToCategories) 1 else 0,
                            { stringResource(when (it) { 2 -> R.string.set_b_go_fullscreen; 1 -> R.string.set_b_go_categories; else -> R.string.set_b_go_menu }) }, default = 0) { v ->
                            vm.update { it.copy(backToFullScreen = v == 2, backToCategories = v == 1) } }
                        SwitchRow(stringResource(R.string.set_b_hold_back), stringResource(R.string.set_b_hold_back_expl), s.holdBackOther) { on -> vm.update { it.copy(holdBackOther = on) } }
                        SwitchRow(stringResource(R.string.set_b_hold_back_playing), stringResource(R.string.set_b_hold_back_playing_expl), s.holdBackToPlaying) { on -> vm.update { it.copy(holdBackToPlaying = on) } }
                        SwitchRow(stringResource(R.string.set_a_rail_open_on_focus), stringResource(R.string.set_a_rail_open_on_focus_expl), s.railOpenOnFocus) { on -> vm.update { it.copy(railOpenOnFocus = on) } }
                        // #129: Off / Up and down / Left and right, kept as the two switches it was built from.
                        ChoiceRow(stringResource(R.string.set_a_rail_hold_jump), stringResource(R.string.set_a_rail_hold_jump_expl), listOf(0, 1, 2),
                            if (!s.railHoldJump) 0 else if (s.railHoldSides) 2 else 1,
                            { stringResource(when (it) { 2 -> R.string.set_a_rail_hold_sides; 1 -> R.string.set_a_rail_hold_updown; else -> R.string.set_b_off }) }, default = 1,
                        ) { v -> vm.update { it.copy(railHoldJump = v != 0, railHoldSides = v == 2) } }
                        SettingsHeading(R.string.set_h_app)
                        SwitchRow(stringResource(R.string.set_b_confirm_exit), stringResource(R.string.set_b_confirm_exit_expl), s.confirmExit) { on ->
                            vm.update { it.copy(confirmExit = on) }
                        }
                    }
                    SettingsGroup.PARENTAL -> {
                        // Once on, the page itself takes the PIN (or backup word): it can turn the controls off.
                        val parental = ChannelPage.PARENTAL
                        val scope = androidx.compose.runtime.rememberCoroutineScope()
                        SettingRow(stringResource(parental.titleRes), stringResource(parental.explanationRes),
                            if (s.parentalOn) stringResource(R.string.set_b_on_arrow) else stringResource(R.string.set_b_off_arrow), first.focusRequester(openers.getValue(parental))) {
                            scope.launch { if (!s.parentalOn || vm.parental.askPin()) { park(); page = parental } }
                        }
                    }
                    SettingsGroup.SPORTS -> com.matflixtv.app.ui.sports.SportsSettingsRows(s, vm::update, first)
                    SettingsGroup.SYSTEM -> {
                        SettingsHeading(R.string.set_h_android_tv, top = false)
                        StartOnBootRow(s.startOnBoot, first) { on -> vm.update { it.copy(startOnBoot = on) } }
                        SwitchRow(stringResource(R.string.set_b_home_live), stringResource(R.string.set_b_home_live_expl), s.homeLive) { on -> vm.update { it.copy(homeLive = on) } }
                        SwitchRow(stringResource(R.string.set_b_home_vod), stringResource(R.string.set_b_home_vod_expl), s.homeVod) { on -> vm.update { it.copy(homeVod = on) } }
                        SettingsHeading(R.string.set_h_general)
                        LanguageChoiceRow()
                        var confirmHistory by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                        val historyCleared = stringResource(R.string.set_b_clear_history)
                        val cleared = stringResource(R.string.set_b_history_cleared)
                        SettingRow(historyCleared,
                            stringResource(if (confirmHistory) R.string.set_b_clear_history_confirm else R.string.set_b_clear_history_expl), null,
                        ) { if (confirmHistory) { vm.clearWatchHistory(); confirmHistory = false; vm.notice.value = cleared } else confirmHistory = true }
                    }
                    SettingsGroup.BACKUP -> {
                        SettingRow(stringResource(R.string.set_b_backup_restore), stringResource(R.string.set_b_backup_restore_expl), "›",
                            first.focusRequester(backupOpener)) { park(); backupOpen = true }
                        SettingRow(stringResource(R.string.set_b_sync), stringResource(R.string.set_b_sync_expl),
                            syncRoleLabel(syncNow.role) + " ›", Modifier.focusRequester(syncOpener)) { park(); syncOpen = true }
                    }
                    SettingsGroup.ABOUT -> AboutRows(first)
                }
            }
        }
        }
        // In the view model: a reset can change the theme, which rebuilds this screen.
        val notice by vm.notice.collectAsState()
        LaunchedEffect(notice) { if (notice != null) { kotlinx.coroutines.delay(3_000); vm.notice.value = null } }
        // The same bar as Manage channels' "5 channels hidden"; not focusable, so it never takes focus from the rows.
        notice?.let { androidx.compose.ui.window.Popup(alignment = Alignment.BottomCenter) { com.matflixtv.app.ui.InfoBar(it, Modifier.padding(bottom = 40.dp)) } }
        val settingsRenewal by vm.settingsRenewalPrompt.collectAsState()
        settingsRenewal?.let { renewal ->
            com.matflixtv.app.ui.subscription.SubscriptionRenewedDialog(
                notification = renewal,
                onOk = { vm.dismissSettingsRenewal(renewal) },
            )
        }
    }
}

/** A sub-heading over related rows, as on the EPG sources page (user, 15 Dec). [top] false for a page's first. */
@Composable
fun SettingsHeading(@StringRes res: Int, top: Boolean = true) = SettingsHeading(stringResource(res), top)

@Composable
fun SettingsHeading(text: String, top: Boolean = true) =
    Text(text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = if (top) 16.dp else 0.dp))

/** Playback › Subtitles: movies & series (with their language) and live TV. */
@Composable
fun SubtitleRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    SwitchRow(stringResource(R.string.set_b_movies_series), stringResource(R.string.set_b_movies_series_expl), s.subtitlesOn, Modifier.focusRequester(first)) { on ->
        vm.update { it.copy(subtitlesOn = on) }
    }
    if (s.subtitlesOn) {
        val tv = java.util.Locale.getDefault().displayLanguage
        ChoiceRow(stringResource(R.string.set_b_movies_series_lang), stringResource(R.string.set_b_movies_series_lang_expl),
            listOf<String?>(null) + com.matflixtv.app.data.settings.SUBTITLE_LANGUAGES.sortedBy { java.util.Locale(it).displayLanguage },
            s.subtitleLanguage, { c -> c?.let { java.util.Locale(it).displayLanguage } ?: stringResource(R.string.set_b_tv_language, tv) }, default = AppSettings().subtitleLanguage) { l ->
            vm.update { it.copy(subtitleLanguage = l) }
        }
    }
    SwitchRow(stringResource(R.string.set_b_live_tv), stringResource(R.string.set_b_live_tv_expl), s.liveSubtitlesOn) { on ->
        vm.update { it.copy(liveSubtitlesOn = on) }
    }
    // #133: the user's own subtitle-site account; the file it finds is one more track in the player's subtitle choices.
    val online = runCatching { com.matflixtv.app.data.source.OnlineSubs.valueOf(s.onlineSubs) }.getOrDefault(com.matflixtv.app.data.source.OnlineSubs.OFF)
    ChoiceRow(stringResource(R.string.set_b_online_subs), stringResource(R.string.set_b_online_subs_expl),
        com.matflixtv.app.data.source.OnlineSubs.entries.toList(), online,
        { if (it == com.matflixtv.app.data.source.OnlineSubs.OFF) stringResource(R.string.set_b_online_subs_off) else if (it == com.matflixtv.app.data.source.OnlineSubs.SUBDL) "SubDL" else "OpenSubtitles" },
        default = com.matflixtv.app.data.source.OnlineSubs.OFF) { o -> vm.update { it.copy(onlineSubs = o.name) } }
    if (online != com.matflixtv.app.data.source.OnlineSubs.OFF) {
        EditRow(stringResource(R.string.set_b_online_subs_key), stringResource(R.string.set_b_online_subs_key_expl),
            if (s.onlineSubsKey.isEmpty()) stringResource(R.string.set_b_not_set) else "••••••", s.onlineSubsKey, secret = true) { k ->
            vm.update { it.copy(onlineSubsKey = k.trim()) }
        }
        // #199: the key is long to type with a remote; the same phone form as Add playlist sends it.
        var phone by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
        SettingRow(stringResource(R.string.set_b_use_phone), stringResource(R.string.set_b_online_subs_key_expl), null) { phone = !phone }
        if (phone) PhoneFormQr("subtitlekey", stringResource(R.string.set_b_online_subs_key), emptyList(), "",
            listOf(com.matflixtv.app.data.support.PhoneField("key", stringResource(R.string.set_b_online_subs_key), secret = true)),
            onSubmit = { form -> form["key"]?.trim()?.takeIf { it.isNotEmpty() }?.let { k -> vm.update { it.copy(onlineSubsKey = k) } } },
            Modifier.fillMaxWidth().padding(top = 6.dp), done = stringResource(R.string.set_b_phone_key_done))
    }
}

/** A setting: name, one-line grey explanation, and its current value on the right. */
/** The row being moved, in every Settings list. */
val MOVING = Color(0xFFE5A00D)

@Composable
fun SettingRow(
    title: String, explanation: String, value: String?, modifier: Modifier = Modifier, busy: Boolean = false,
    /** Non-null: a slider switch in that state instead of [value]. */
    toggle: Boolean? = null,
    /** Picked up to move: the gold row of every move in Settings (as provider categories). */
    moving: Boolean = false,
    /** False: greyed out, still focusable (so the list scrolls past it), OK does nothing. */
    enabled: Boolean = true,
    /** Text, not a button: a darker card, never drawn focused. The caller keeps focus off it (focusProperties). */
    info: Boolean = false, onClick: () -> Unit,
) {
    // Always the alpha modifier, so enabled flipping keeps the same focus node (a focused row losing it threw focus to the groups).
    FocusBox(onClick = { if (enabled && !info) onClick() }, modifier = modifier.alpha(if (enabled) 1f else .4f)) { focused ->
        val f = (focused && !info) || moving
        androidx.compose.foundation.layout.BoxWithConstraints {
        val valueMax = minOf(320.dp, maxWidth * .45f)
        // A focused row whose text changes (a "press OK again" step, Reset appearance adding rows above) is scrolled back into view.
        val bring = androidx.compose.runtime.remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
        if (f) androidx.compose.runtime.LaunchedEffect(explanation, value) { androidx.compose.runtime.withFrameNanos { }; bring.bringIntoView() }
        Row(
            Modifier.fillMaxWidth().bringIntoViewRequester(bring).clip(RoundedCornerShape(10.dp)).background(if (moving) MOVING else if (f) Color.White else if (info) Color(0x40000000) else Color(0x14FFFFFF))
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 16.sp, color = if (f) Color.Black else Color.White)
                Text(explanation, fontSize = 12.sp, lineHeight = 16.sp, color = if (f) Color(0xFF555555) else LocalTheme.current.colors.muted)
            }
            if (value != null) {
                Spacer(Modifier.width(16.dp))
                // One line, at most 45% of the row (and 320 dp): a long value (a clean-up list, a URL in narrow Xcube) must not squeeze the title to nothing.
                Text(value, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (f) Color.Black else Color.White,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = valueMax))
            }
            if (toggle != null) { Spacer(Modifier.width(16.dp)); Toggle(toggle, f) }
            if (busy) { Spacer(Modifier.width(16.dp)); com.matflixtv.app.ui.Spinner(size = 20.dp, color = if (f) Color.Black else Color.White) }
        }
        }
    }
}

@Composable
fun SwitchRow(title: String, explanation: String, checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onToggle: (Boolean) -> Unit) =
    SettingRow(title, explanation, null, modifier, toggle = checked, enabled = enabled) { onToggle(!checked) }

/** Slider switch (TiviMate style): the theme accent fills the track when on; the white knob sits at that end. */
@Composable
fun Toggle(on: Boolean, focused: Boolean) {
    val off = if (focused) Color(0xFFB0B0B0) else Color(0x40FFFFFF)
    Box(Modifier.size(44.dp, 24.dp).clip(RoundedCornerShape(12.dp)).background(if (on) LocalTheme.current.colors.accent else off).padding(3.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart) {
        Box(Modifier.size(18.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.White))
    }
}

/** On without "Display over other apps", Android drops the boot start: the row says so and OK opens that setting. */
@Composable
private fun StartOnBootRow(on: Boolean, modifier: Modifier = Modifier, onToggle: (Boolean) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var allowed by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(context)) }
    val switchFocus = remember { FocusRequester() }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val o = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e != androidx.lifecycle.Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            val now = android.provider.Settings.canDrawOverlays(context)
            // The Allow row is about to go: move focus to the switch first, or it falls to the group list.
            if (now && !allowed) runCatching { switchFocus.requestFocus() }
            allowed = now
        }
        lifecycle.addObserver(o)
        onDispose { lifecycle.removeObserver(o) }
    }
    SwitchRow(stringResource(R.string.set_b_start_boot), stringResource(R.string.set_b_start_boot_expl), on, modifier.focusRequester(switchFocus), onToggle = onToggle)
    if (on && !allowed) {
        // A row of its own, so the switch above can still be turned off.
        SettingRow(stringResource(R.string.set_b_allow_overlay), stringResource(R.string.set_b_allow_overlay_expl), null) {
            val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:${context.packageName}"))
            runCatching { context.startActivity(i) }
        }
    }
}

/** Remote control › Full screen: each arrow's own action (#21). A saved old "Change channel with" pair shows here as the arrows' actions. */
@Composable
fun WatchingRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val dpad = com.matflixtv.app.data.settings.parseDpadKeys(s.dpadKeys)
    listOf(com.matflixtv.app.data.settings.Dpad.UP to R.string.set_b_dpad_up, com.matflixtv.app.data.settings.Dpad.DOWN to R.string.set_b_dpad_down,
        com.matflixtv.app.data.settings.Dpad.LEFT to R.string.set_b_dpad_left, com.matflixtv.app.data.settings.Dpad.RIGHT to R.string.set_b_dpad_right).forEachIndexed { i, (k, title) ->
        ChoiceRow(stringResource(title), stringResource(R.string.set_b_dpad_expl), com.matflixtv.app.data.settings.DPAD_CHOICES,
            com.matflixtv.app.data.settings.dpadAction(k, s.zapLeftRight, dpad), { stringResource(it.labelRes) },
            if (i == 0) Modifier.focusRequester(first) else Modifier,
            default = com.matflixtv.app.data.settings.dpadAction(k, AppSettings().zapLeftRight, emptyMap())) { a ->
            vm.update { it.copy(dpadKeys = (com.matflixtv.app.data.settings.parseDpadKeys(it.dpadKeys) + (k to a)).encodeDpadKeys()) }
        }
    }
}

