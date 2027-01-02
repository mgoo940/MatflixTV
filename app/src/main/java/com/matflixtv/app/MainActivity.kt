package com.matflixtv.app

import com.matflixtv.app.ui.celestialq.QItem
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import com.matflixtv.app.ui.rootBack
import com.matflixtv.app.ui.RootBack
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import com.matflixtv.app.ui.autoHide
import com.matflixtv.app.ui.setContentAfterLogo
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import com.matflixtv.app.ui.sports.sportsBackground
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.glassBackdrop
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Color
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.darkColorScheme
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.ui.AppViewModel
import com.matflixtv.app.ui.PlayerScreen
import com.matflixtv.app.ui.ProviderFormScreen
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.Tab
import com.matflixtv.app.ui.TopNav
import com.matflixtv.app.ui.live.LiveGuideScreen
import com.matflixtv.app.ui.live.PlusGuideScreen
import com.matflixtv.app.ui.retro.RetroMenuScreen
import com.matflixtv.app.ui.retro.RetroGuideScreen
import com.matflixtv.app.ui.xcube.XcubeCard
import com.matflixtv.app.ui.xcube.bladeCard
import com.matflixtv.app.ui.xcube.XcubeFrame
import com.matflixtv.app.ui.xcube.XcubeLive
import com.matflixtv.app.ui.xcube.XcubeVod
import com.matflixtv.app.ui.xmb.XmbScreen
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.vod.VodDetailScreen
import com.matflixtv.app.ui.vod.VodHomeScreen
import com.matflixtv.app.ui.vod.VodViewModel
import com.matflixtv.app.ui.settings.SettingsScreen
import com.matflixtv.app.ui.settings.SettingsViewModel
import com.matflixtv.app.work.CatalogueSyncWorker

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.matflixtv.app.ui.AppLanguage.wrap(newBase))
        com.matflixtv.app.ui.namesLocale = resources.configuration.locales[0].let { if (it.language == "en") java.util.Locale.UK else it }
    }

    private val app: AppViewModel by viewModels()
    private val live: LiveViewModel by viewModels()
    private val vod: VodViewModel by viewModels()
    private val settingsVm: SettingsViewModel by viewModels()
    private val searchVm: com.matflixtv.app.ui.search.SearchViewModel by viewModels()
    private val sportsVm: com.matflixtv.app.ui.sports.SportsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive++
        if (savedInstanceState == null) AppViewModel.homeCard = intent?.takeIf { it.action == com.matflixtv.app.home.WatchNext.ACTION }?.getStringExtra(com.matflixtv.app.home.WatchNext.EXTRA)
        crashScreen = com.matflixtv.app.data.support.CrashReport.showIfPending(this) { recreate() }
        if (crashScreen) return
        // Phones and tablets (#60): Android 15 draws apps under the status bar, which sat over the top of every screen.
        // Full screen like a video app instead; a swipe from the edge shows the bars for a moment.
        // Never fatal: uncertified boxes that report themselves as phones (Ugoos) stopped opening after 0.8.x (Reddit, #69).
        if (!isTv(this)) runCatching { androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).run {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } }
        CatalogueSyncWorker.runOnLaunch(this)
        lifecycleScope.launch {
            val c = (application as IptvApp).container
            c.awaitStartupMaintenance()
            c.updater.checkWhatsNew()
        }
        // Audio decoder (spec §4.4): the player rebuilds when idle, else from the next stream.
        lifecycleScope.launch {
            (application as IptvApp).container.settings.settings.map { it.audioDecoder }.distinctUntilChanged()
                .collect { app.player.setAudioDecoder(it) }
        }
        lifecycleScope.launch {
            (application as IptvApp).container.settings.settings.map { it.audioDelayMs to it.bufferSeconds }.distinctUntilChanged()
                .collect { (delay, buffer) -> app.player.audioDelayMs = delay; app.player.setBufferSeconds(buffer) }
        }
        lifecycleScope.launch {
            (application as IptvApp).container.settings.settings.collect { s ->
                app.player.skipForwardMs = s.skipForwardS * 1000L; app.player.skipBackMs = s.skipBackS * 1000L; app.player.mediaKeysSkip = s.mediaKeysSkip
            }
        }
        lifecycleScope.launch {
            (application as IptvApp).container.settings.settings.map { Triple(it.subtitlesOn, it.subtitleLanguage, it.liveSubtitlesOn) }.distinctUntilChanged()
                .collect { (on, language, live) -> app.player.setSubtitles(on, language, live) }
        }
        lifecycleScope.launch {
            (application as IptvApp).container.settings.settings.map { Triple(it.clock24h, it.clock12Colon, it.dateFormat) }.distinctUntilChanged()
                .collect { (h24, colon, md) -> com.matflixtv.app.ui.use24Hour = h24; com.matflixtv.app.ui.clockColon = colon; com.matflixtv.app.ui.dateFormat = md }
        }
        lifecycleScope.launch {
            var prevSource: com.matflixtv.app.data.settings.LiveRewindSource? = null
            (application as IptvApp).container.settings.settings.map { it.timeshiftMinutes to it.liveRewindSource }.distinctUntilChanged()
                .collect { (mins, src) ->
                    app.player.timeshiftMinutes = mins
                    if (prevSource != null && prevSource != src) app.player.markShiftConfigChanged()
                    prevSource = src
                }
        }
        lifecycleScope.launch {
            val c = (application as IptvApp).container
            c.settings.settings.map { s -> Triple(s.shiftTo, s.recordUsbPath, c.smbSettings(s)) }.distinctUntilChanged().collect { (to, usb, smb) ->
                val place = shiftPlace(to, usb, smb)
                // A drive newly chosen: what an earlier run left there goes (not on every settings change: a channel may be saving there).
                if (place is com.matflixtv.app.player.ShiftPlace.Folder && place != app.player.shiftPlace)
                    java.io.File(place.dir, "timeshift").listFiles()?.let { old -> Thread { old.forEach { it.deleteRecursively() } }.start() }
                app.player.shiftPlace = place
            }
        }
        // Cold start only: not on coming back, a language change or the crash screen.
        opening = com.matflixtv.app.ui.Opening(play = savedInstanceState == null && !opened)
        opened = true
        // Where to start is known a moment later (settings and playlists are read from storage).
        if (opening.playing) lifecycleScope.launch {
            val start = app.stack.first { it != listOf(com.matflixtv.app.ui.Screen.Loading) }
            if (!com.matflixtv.app.ui.opensWithLogo(start)) opening.skip()
        }
        setContentAfterLogo(opening) {
            val themeId = app.settings.collectAsState().value.theme
            val themeColour = app.settings.collectAsState().value.themeColour
            val themeDark = app.settings.collectAsState().value.themeDark
            val customColours = app.settings.collectAsState().value.customColours
            val theme = remember(themeId, themeColour, themeDark, customColours) { themeOf(themeId, themeColour, themeDark, com.matflixtv.app.data.settings.CustomColours.parse(customColours)) }
            val density = androidx.compose.ui.platform.LocalDensity.current
            val conf = androidx.compose.ui.platform.LocalConfiguration.current
            val backdrop = if (themeId != ThemeId.LIQUID_GLASS) null else remember(conf.screenWidthDp, conf.screenHeightDp, theme) {
                with(density) { glassBackdrop(this, androidx.compose.ui.geometry.Size(conf.screenWidthDp.dp.toPx(), conf.screenHeightDp.dp.toPx()), theme.colors.bg, themeDark) }
            }
            // Every screen is a fixed 10-foot layout in dp: a box's larger system text size (font scale) made text overrun it
            // (guide hero over the timeline, user photo 2026-11-18), so text keeps its designed size.
            // The same goes for density: layouts are designed on a 960x540 dp canvas (1080p at 320 dpi); a box reporting a lower
            // dpi (ugoos SK4, issue #3) drew everything smaller and the guide stopped short of the right edge.
            val fit = minOf(conf.screenWidthDp / 960f, conf.screenHeightDp / 540f) * density.density
            val allProviders by settingsVm.providers.collectAsState()
            val matflixProviderIds = remember(allProviders) {
                allProviders
                    .filter { com.matflixtv.app.data.search.isMatflixIptvProvider(it) }
                    .map { it.id }
                    .toSet()
            }
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(fit, 1f),
                LocalTheme provides theme, LocalGlassBackdrop provides backdrop,
                com.matflixtv.app.ui.LocalShowNumbers provides app.settings.collectAsState().value.showChannelNumbers,
                com.matflixtv.app.ui.LocalRailHoldJump provides app.settings.collectAsState().value.railHoldJump,
                com.matflixtv.app.ui.LocalShowCategoryCounts provides app.settings.collectAsState().value.showCategoryCounts,
                com.matflixtv.app.ui.LocalShowNavHints provides app.settings.collectAsState().value.showNavHints,
                com.matflixtv.app.ui.LocalRailHoldSides provides app.settings.collectAsState().value.let { it.railHoldJump && it.railHoldSides },
                com.matflixtv.app.ui.LocalLogoScale provides app.settings.collectAsState().value.logoSize.scale,
                com.matflixtv.app.ui.LocalDescScrollMs provides app.settings.collectAsState().value.descScrollSec * 1000L,
                com.matflixtv.app.ui.LocalTitleScale provides app.settings.collectAsState().value.titleSize.scale,
                com.matflixtv.app.ui.LocalVodTitleScale provides app.settings.collectAsState().value.vodTitleSize.scale,
                com.matflixtv.app.ui.LocalRemoveVodTitlePrefixes provides app.settings.collectAsState().value.removeVodTitlePrefixes,
                com.matflixtv.app.ui.LocalMatflixProviderIds provides matflixProviderIds,
                com.matflixtv.app.ui.LocalTmdbKey provides app.settings.collectAsState().value.let { s -> s.tmdbKey.takeIf { s.tmdbOn && it.isNotBlank() } },
                com.matflixtv.app.ui.vod.LocalBetterPosters provides (application as IptvApp).container.betterPosters,
                com.matflixtv.app.ui.vod.LocalVodPosterFallback provides (application as IptvApp).container.vodPosterFallback) {
            val catchUp = app.settings.collectAsState().value.catchUpOn
            androidx.compose.runtime.SideEffect { com.matflixtv.app.ui.catchUpOn = catchUp }
            val linkedCatchUp = live.linkedCatchUpDays.collectAsState().value
            androidx.compose.runtime.SideEffect { com.matflixtv.app.ui.linkedCatchUpDays = linkedCatchUp }
            val vodTabs = app.settings.collectAsState().value.vodTabs
            androidx.compose.runtime.SideEffect { com.matflixtv.app.ui.vodTabsOn = vodTabs }
            MaterialTheme(colorScheme = darkColorScheme()) {
            // Celestial Glass and Liquid Glass: every TV Text in Inter (the website's font). Inside MaterialTheme, which
            // otherwise sets its own sans-serif text style over anything provided outside it.
            CompositionLocalProvider(androidx.tv.material3.LocalTextStyle provides androidx.tv.material3.LocalTextStyle.current.copy(
                fontFamily = com.matflixtv.app.ui.theme.themeFont(themeId) ?: androidx.tv.material3.LocalTextStyle.current.fontFamily)) {
                val stack by app.stack.collectAsState()
                val tab by app.tab.collectAsState()
                val grid by vod.gridCategory.collectAsState()
                val top = stack.last()
                // #78: live full screen stays over the guide until the guide has been laid out (two frames). Building the guide takes
                // ~200 ms on a box, and the picture froze for that long when its surface went in the same frame.
                var lastTop by remember { mutableStateOf(top) }
                var leaving by remember { mutableStateOf<Screen.Player?>(null) }
                if (lastTop != top) { leaving = (lastTop as? Screen.Player)?.takeIf { it.live && top == Screen.Live }; lastTop = top }
                LaunchedEffect(leaving) { if (leaving != null) { androidx.compose.runtime.withFrameNanos { }; androidx.compose.runtime.withFrameNanos { }; leaving = null } }
                val settings by app.settings.collectAsState()
                // #100: full screen sets the rate and leaves it for the guide's mini player; it goes back on other screens, when playback stops
                // or the switch is off (leaving Live TV only pauses the player).
                val idle = app.player.playingUrl.collectAsState().value == null || !settings.matchFrameRate || top != Screen.Live && top !is Screen.Player
                LaunchedEffect(idle) { if (idle) com.matflixtv.app.ui.releaseFrameRate(this@MainActivity) }
                // Pings run only while shown and the app is in the foreground (collection stops below STARTED).
                val lastPing by remember(settings.showPing) { if (settings.showPing) com.matflixtv.app.data.net.pings() else kotlinx.coroutines.flow.emptyFlow() }
                    .collectAsStateWithLifecycle(null)
                val pingMs = lastPing.takeIf { settings.showPing }
                val startChannel by app.startChannel.collectAsState()
                LaunchedEffect(startChannel) {
                    startChannel?.let {
                        live.startOn(it.channel, fullScreen = it.fullScreen, guideStartup = it.guideStartup)
                        app.startChannel.value = null
                    }
                }
                val menuFocus = remember { FocusRequester() }
                var menuFocused by remember { mutableStateOf(false) }
                var exitHint by remember { mutableStateOf(false) }
                LaunchedEffect(exitHint, menuFocused) {
                    if (!menuFocused) exitHint = false
                    if (exitHint) { delay(3_000); exitHint = false }
                }
                // The live guide with a channel playing (Retro: only inside its guide): where Back, hold Back and the timeout apply.
                val previewingId by live.previewingId.collectAsState()
                val inGuide = top == Screen.Live && tab == Tab.LIVE && previewingId != null &&
                    (settings.theme != ThemeId.CELESTIAL_RETRO || live.retroGuideOpen) && !(settings.theme == ThemeId.CELESTIAL_Q && live.qHome)
                val guideToFull = {
                    live.previewing?.let { playing ->
                        val key = live.playingListKey(playing)
                        live.toPlayingList(playing)
                        live.focused.value = playing; live.watched(playing, key)
                        app.playFullScreen(playing.displayName(live.strip.value), live = true, showBannerOnEntry = true)
                    }
                    Unit
                }
                val guideToMenu = { if (settings.theme == ThemeId.CELESTIAL_RETRO) live.retroGuideOpen = false else runCatching { menuFocus.requestFocus() }; Unit }
                // Uptime of the last key press, for the guide timeout; plain, so a key press doesn't recompose this screen.
                val lastKey = remember { longArrayOf(0) }
                // Hold Back: 1 = pressed, 2 = held (the other action done; its release must not also be a Back).
                val backHold = remember { IntArray(1) }
                LaunchedEffect(inGuide, settings.guideTimeoutMin) {
                    if (!inGuide || settings.guideTimeoutMin == 0) return@LaunchedEffect
                    val timeout = settings.guideTimeoutMin * 60_000L
                    lastKey[0] = android.os.SystemClock.uptimeMillis()
                    while (true) {
                        val wait = lastKey[0] + timeout - android.os.SystemClock.uptimeMillis()
                        if (wait <= 0) { guideToFull(); break }
                        delay(wait)
                    }
                }
                BackHandler {
                    when {
                        top == Screen.Live && app.cancelMultiPick() -> Unit
                        // Back in the live guide opens the playing channel (menu focused keeps the usual Back).
                        inGuide && settings.backToFullScreen && !menuFocused -> guideToFull()
                        top == Screen.Vod && grid != null && settings.theme != ThemeId.XCUBE_180 && settings.theme != ThemeId.GAMESTATION -> vod.gridCategory.value = null
                        top == Screen.Live && live.retroGuideOpen && settings.theme == ThemeId.CELESTIAL_RETRO -> live.retroGuideOpen = false
                        app.back() -> Unit
                        else -> when (rootBack(top, menuFocused, exitHint, settings.confirmExit)) {
                            RootBack.FOCUS_MENU -> runCatching { menuFocus.requestFocus() }
                            RootBack.SHOW_HINT -> exitHint = true
                            RootBack.EXIT -> { exiting = true; finishAndRemoveTask() }
                        }
                    }
                }
                val selectTab = { t: Tab ->
                    if (t == Tab.LIVE) live.onEnterGuide()
                    if (t == Tab.MOVIES) vod.setKind(Kind.MOVIE)
                    if (t == Tab.SERIES) vod.setKind(Kind.SERIES)
                    app.selectTab(t)
                }
                // TV Friend keeps its menu down the left on every tabbed page; the top line keeps only the clock and ping.
                val friendSide = settings.theme == ThemeId.TV_FRIEND && (top == Screen.Home || top == Screen.Vod || top == Screen.Search || top == Screen.Recordings || top == Screen.Sports)
                // Celestial Q: its left column (menu, clock, ping) beside every tabbed page.
                val qSide = settings.theme == ThemeId.CELESTIAL_Q && (top == Screen.Vod || top == Screen.Search || top == Screen.Recordings || top == Screen.Sports)
                val navScope = androidx.compose.runtime.rememberCoroutineScope()
                // Open Tabs on Highlight: the new page would take focus into its content; hand it back to the bar's tab for a few frames.
                val highlightOpen = { t: Tab ->
                    selectTab(t)
                    navScope.launch { repeat(8) { androidx.compose.runtime.withFrameNanos { }; runCatching { menuFocus.requestFocus() } } }
                    Unit
                }
                val glassBar = settings.theme == ThemeId.CELESTIAL_GLASS || settings.theme == ThemeId.LIQUID_GLASS
                val playlistNames by live.playlistNames.collectAsState()
                val nav = @androidx.compose.runtime.Composable {
                    if (glassBar) com.matflixtv.app.ui.GlassTopBar(tab, onSelect = selectTab,
                        // Every page's slot has its start padding; the same at the end keeps the pill centred on the screen.
                        Modifier.padding(end = when (top) { Screen.Search, Screen.Recordings -> 0.dp; else -> 24.dp })
                            .onFocusChanged { menuFocused = it.hasFocus }.autoHide(settings.autoHideMenu, menuFocused)
                            // #229: categories docked, Down from any tab (Recordings, SportsHub, Settings sit over the guide) goes into them, as #160.
                            .then(if (settings.railDocked && top == Screen.Live && tab == Tab.LIVE) Modifier.onPreviewKeyEvent { e ->
                                if (e.key != Key.DirectionDown) false else { if (e.type == KeyEventType.KeyDown) live.openRail = true; true }
                            } else Modifier), menuFocus,
                        showClock = settings.showDateTime, showDate = settings.showDate,
                        // The guide shows it on its hint line instead (LiveGuideScreen).
                        pingMs = pingMs.takeUnless { tab == Tab.LIVE },
                        tabs = com.matflixtv.app.ui.topMenuTabs(settings.topMenuOrder, settings.topMenuHidden, listOfNotNull(Tab.HOME.takeIf { settings.homeOn }) + com.matflixtv.app.ui.visibleTabs(settings.recordingOn, settings.sportsTab)),
                        names = settings.topMenuNames, style = settings.topMenuStyle, dim = settings.topMenuDim, openOnHighlight = settings.topMenuOpenOnHighlight,
                        playlist = live.playlistName.collectAsState().value.takeIf { settings.playlistInGuide && tab == Tab.LIVE }, onHighlightOpen = highlightOpen)
                    else if (!qSide) TopNav(tab, onSelect = selectTab, Modifier.onFocusChanged { menuFocused = it.hasFocus }.autoHide(settings.autoHideMenu && !friendSide, menuFocused), menuFocus,
                        // Teletext's guide has the clock in its page header.
                        showClock = settings.showDateTime && !(tab == Tab.LIVE && settings.theme == ThemeId.TELETEXT),
                        showDate = settings.showDate && !(tab == Tab.LIVE && settings.theme == ThemeId.TELETEXT),
                        // Glass themes' guide shows it on its hint line instead (LiveGuideScreen).
                        pingMs = pingMs.takeUnless { tab == Tab.LIVE && settings.theme in listOf(ThemeId.CELESTIAL_GLASS, ThemeId.LIQUID_GLASS) },
                        tabs = if (friendSide) emptyList() else com.matflixtv.app.ui.visibleTabs(settings.recordingOn, settings.sportsTab),
                        playlist = live.playlistName.collectAsState().value.takeIf { settings.playlistInGuide && tab == Tab.LIVE })
                }
                val themeId = LocalTheme.current.id
                val qRail by live.rail.collectAsState()
                val qEntry by live.entry.collectAsState()
                val qNav = run {
                    val catchUp = qRail.orEmpty().any { it.entry == com.matflixtv.app.data.repo.RailEntry.CatchUp }
                    val tabs = com.matflixtv.app.ui.visibleTabs(settings.recordingOn, settings.sportsTab)
                    val items = QItem.entries.filter { when (it) {
                        QItem.RECORDINGS -> Tab.RECORDINGS in tabs; QItem.CATCHUP -> catchUp; QItem.MOVIES -> Tab.MOVIES in tabs; QItem.SERIES -> Tab.SERIES in tabs; QItem.SPORTS -> Tab.SPORTS in tabs
                        else -> true
                    } }
                    val selected = when {
                        top == Screen.Live && live.qHome -> QItem.HOME
                        top == Screen.Live && qEntry == com.matflixtv.app.data.repo.RailEntry.CatchUp -> QItem.CATCHUP
                        tab == Tab.RECORDINGS -> QItem.RECORDINGS; tab == Tab.MOVIES -> QItem.MOVIES; tab == Tab.SERIES -> QItem.SERIES
                        tab == Tab.SEARCH -> QItem.SEARCH; tab == Tab.SPORTS -> QItem.SPORTS
                        else -> QItem.GUIDE
                    }
                    com.matflixtv.app.ui.celestialq.QNav(items, selected, onPick = { q ->
                        when (q) {
                            QItem.HOME -> { live.qHome = true; selectTab(Tab.LIVE) }
                            QItem.GUIDE -> {
                                // From Catch-Up TV, the guide goes back to a normal category.
                                if (qEntry == com.matflixtv.app.data.repo.RailEntry.CatchUp)
                                    (live.beforeCatchUp?.takeIf { b -> qRail.orEmpty().any { it.entry == b } }
                                        ?: com.matflixtv.app.ui.live.findPreferredGuideEntry(qRail.orEmpty().map { it.entry }, settings.parentalOn)
                                        ?: qRail.orEmpty().firstOrNull { it.entry != com.matflixtv.app.data.repo.RailEntry.CatchUp }?.entry)?.let { live.select(it) }
                                // Sky Q: TV Guide opens its categories in the column.
                                live.qHome = false; live.openRail = true; selectTab(Tab.LIVE)
                            }
                            QItem.CATCHUP -> { live.qHome = false; live.select(com.matflixtv.app.data.repo.RailEntry.CatchUp); selectTab(Tab.LIVE) }
                            QItem.RECORDINGS -> selectTab(Tab.RECORDINGS); QItem.MOVIES -> { live.qOpenVodRail = true; selectTab(Tab.MOVIES) }; QItem.SERIES -> { live.qOpenVodRail = true; selectTab(Tab.SERIES) }
                            QItem.SEARCH -> selectTab(Tab.SEARCH); QItem.SPORTS -> selectTab(Tab.SPORTS); QItem.SETTINGS -> selectTab(Tab.SETTINGS)
                        }
                    }, menuFocus, { menuFocused = it }, pingMs)
                }
                // A channel from search: its category becomes the guide's, so zapping and Back behave as from the guide.
                val searchChannel = { ch: com.matflixtv.app.data.db.ChannelEntity ->
                    live.startOn(ch); app.playFullScreen(ch.displayName(live.strip.value), live = true, showBannerOnEntry = true)
                }
                // Recording switched off while its tab is open: back to Live.
                LaunchedEffect(settings.recordingOn) { if (!settings.recordingOn && tab == Tab.RECORDINGS) selectTab(Tab.LIVE) }
                LaunchedEffect(settings.homeOn) { if (!settings.homeOn && tab == Tab.HOME) selectTab(Tab.LIVE) }
                LaunchedEffect(settings.sportsTab) { if (!settings.sportsTab && tab == Tab.SPORTS) selectTab(Tab.LIVE) }
                LaunchedEffect(settings.vodTabs) { if (!settings.vodTabs && (tab == Tab.MOVIES || tab == Tab.SERIES)) selectTab(Tab.LIVE) }
                val retroMenu = @androidx.compose.runtime.Composable { t: Tab ->
                    RetroMenuScreen(t, live, vod, selectTab,
                        recordings = if (settings.recordingOn) { { com.matflixtv.app.recording.RecordingsScreen(null, app::playRecording, textColor = LocalTheme.current.colors.panel) } } else null,
                        onLiveCategory = { e -> live.select(e); live.retroGuideOpen = true },
                        onVodCategory = { c -> vod.gridCategory.value = c },
                        menuFocus = menuFocus, onMenuFocused = { menuFocused = it },
                        search = { com.matflixtv.app.ui.search.SearchScreen(searchVm, {}, searchChannel, app::open, live = live, lists = true, textColor = LocalTheme.current.colors.panel) })
                }
                val remoteMap = remember(settings.remoteButtons) { com.matflixtv.app.data.settings.parseRemoteButtons(settings.remoteButtons) }
                val handleRemoteAction: (com.matflixtv.app.data.settings.RemoteAction) -> Boolean = { action ->
                    val popToRoot = { while (app.stack.value.size > 1 && app.back()) Unit }
                    when (action) {
                        com.matflixtv.app.data.settings.RemoteAction.LAST_CHANNEL -> {
                            val switched = live.toggleLastChannel()
                            if (switched != null) {
                                if ((app.stack.value.lastOrNull() as? Screen.Player)?.live == true) {
                                    app.retitlePlayer(switched.displayName(live.strip.value))
                                } else if (top != Screen.Live && top != Screen.Home) {
                                    popToRoot()
                                    if (themeId == ThemeId.CELESTIAL_Q) live.qHome = false
                                    selectTab(Tab.LIVE)
                                }
                            }
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.HOME -> {
                            app.stopNonLiveForHome()
                            popToRoot()
                            if (themeId == ThemeId.CELESTIAL_Q) {
                                live.qHome = true
                                selectTab(Tab.LIVE)
                            } else if (settings.homePage) {
                                selectTab(Tab.HOME)
                            } else {
                                selectTab(Tab.LIVE)
                            }
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.LIVE -> {
                            popToRoot()
                            if (themeId == ThemeId.CELESTIAL_Q) live.qHome = false
                            selectTab(Tab.LIVE)
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.MOVIES -> {
                            if (settings.vodTabs) { popToRoot(); selectTab(Tab.MOVIES) }
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.SERIES -> {
                            if (settings.vodTabs) { popToRoot(); selectTab(Tab.SERIES) }
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.SEARCH -> {
                            popToRoot()
                            selectTab(Tab.SEARCH)
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.RECORDINGS -> {
                            if (settings.recordingOn) { popToRoot(); selectTab(Tab.RECORDINGS) }
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.RECORD -> {
                            if (settings.recordingOn) {
                                val ch = live.previewing ?: live.focused.value?.takeIf { top == Screen.Live || (top as? Screen.Player)?.live == true }
                                if (ch != null) live.recordNow(ch)
                            }
                            true
                        }
                        com.matflixtv.app.data.settings.RemoteAction.SETTINGS -> {
                            if (top !is Screen.Settings) selectTab(Tab.SETTINGS)
                            true
                        }
                    }
                }
                val container = (application as IptvApp).container
                val activeRecordingPrompt by container.recordings.prompt.collectAsState()
                val activePairingPrompt by container.sync.pairing.collectAsState()
                val activeParentalPrompt by container.parental.request.collectAsState()
                val activeUpdatePromptOpen by container.updater.prompt.collectAsState()
                val activeUpdateAvailable by container.updater.available.collectAsState()
                val activeUpdateManual by container.updater.manualPrompt.collectAsState()
                val activeUpdateFlow by container.updater.flowState.collectAsState()
                val activeSubPrompt by app.subscriptionPrompt.collectAsState()
                val activeStremioPrompt by container.stremioSession.prompt.collectAsState()
                val activeStremioPlaybackErr by vod.stremioPlaybackError.collectAsState()
                val activePlaybackIsStremio by vod.activePlaybackIsStremio.collectAsState()
                val stremioPromptContext = com.matflixtv.app.ui.settings.resolveStremioPromptContext(
                    top = top,
                    activePlaybackIsStremio = activePlaybackIsStremio,
                    detailProviderType = (top as? Screen.Detail)?.item?.providerId?.let { pid ->
                        allProviders.firstOrNull { it.id == pid }?.type
                    },
                )
                val stremioPromptVisible = com.matflixtv.app.ui.settings.shouldShowStremioSessionPrompt(
                    prompt = activeStremioPrompt,
                    top = top,
                    isStremioContext = stremioPromptContext,
                )
                val activeWhatsNew by container.updater.whatsNewRelease.collectAsState()
                val corruptRecoveryJournal by container.duplicatePlaylistRecovery.corruptJournalDetected.collectAsState()
                val recoveryWarningDismissed by container.duplicatePlaylistRecovery.warningDismissedThisSession.collectAsState()
                val subPromptActive = activeSubPrompt != null && com.matflixtv.app.ui.subscription.isSubscriptionPromptAllowedScreen(top)
                val updateModalShowing = activeUpdatePromptOpen && activeUpdateAvailable != null &&
                    com.matflixtv.app.data.update.canShowAutomaticUpdatePrompt(
                        top = top,
                        manual = activeUpdateManual,
                        flowState = activeUpdateFlow,
                        hasSubscriptionPrompt = subPromptActive,
                        hasStremioPrompt = stremioPromptVisible,
                        hasParentalPrompt = activeParentalPrompt != null,
                        hasPairingPrompt = activePairingPrompt != null,
                        hasRecordingPrompt = activeRecordingPrompt != null,
                    )
                val showRecoveryWarning = com.matflixtv.app.ui.canShowRecoveryMaintenanceWarning(
                    top = top,
                    corruptJournalDetected = corruptRecoveryJournal,
                    dismissedThisSession = recoveryWarningDismissed,
                    hasOtherModal = subPromptActive ||
                        stremioPromptVisible ||
                        updateModalShowing ||
                        activeParentalPrompt != null ||
                        activePairingPrompt != null ||
                        activeRecordingPrompt != null ||
                        activeWhatsNew != null,
                )
                val activeConnectionLimitAlert by app.connectionLimitAlert.collectAsState()
                val criticalModalOpen = activeParentalPrompt != null ||
                    activePairingPrompt != null ||
                    activeRecordingPrompt != null ||
                    subPromptActive ||
                    updateModalShowing ||
                    stremioPromptVisible ||
                    activeStremioPlaybackErr != null ||
                    activeWhatsNew != null ||
                    showRecoveryWarning ||
                    activeConnectionLimitAlert != null
                Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { e ->
                    lastKey[0] = android.os.SystemClock.uptimeMillis()
                    if (e.key != Key.Back) {
                        val keyCode = e.nativeKeyEvent.keyCode
                        val parentalOpen = container.parental.request.value != null
                        val inSearchTyping = top == Screen.Search && (com.matflixtv.app.data.settings.isNumberKeyCode(keyCode) || e.nativeKeyEvent.unicodeChar != 0)
                        val canDispatch = com.matflixtv.app.data.settings.canDispatchRemoteShortcut(
                            isOnboardingOrLoading = top is Screen.Setup || top == Screen.Loading,
                            capturing = com.matflixtv.app.data.settings.RemoteCaptureState.capturing,
                            trailerActive = com.matflixtv.app.ui.vod.TrailerPlaybackState.active,
                            parentalOpen = parentalOpen,
                            inSearchTyping = inSearchTyping,
                            criticalModalOpen = criticalModalOpen,
                        )
                        val action = if (canDispatch) {
                            com.matflixtv.app.data.settings.resolveRemoteAction(keyCode, remoteMap, settings.numberKeysForChannels)
                        } else null
                        if (action != null) {
                            if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                                handleRemoteAction(action)
                            }
                            return@onPreviewKeyEvent true
                        }
                        return@onPreviewKeyEvent false
                    }
                    if (com.matflixtv.app.ui.vod.TrailerPlaybackState.active) return@onPreviewKeyEvent false
                    when {
                        e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0 -> { backHold[0] = 1; false }
                        e.type == KeyEventType.KeyDown -> {
                            if (backHold[0] == 1 && settings.holdBackOther && inGuide && !menuFocused) {
                                backHold[0] = 2
                                if (settings.backToFullScreen) guideToMenu() else guideToFull()
                            } else if (backHold[0] == 1 && settings.holdBackOther && top == Screen.Live && tab == Tab.LIVE && !menuFocused && app.catchUpInPreview()) {
                                backHold[0] = 2 // #231: catch-up in the preview, so no channel is previewing
                                if (settings.backToFullScreen) guideToMenu() else app.reopenCatchUp()
                            } else if (backHold[0] == 1 && settings.holdBackToPlaying && !inGuide && top !is Screen.Player && live.previewing != null) {
                                backHold[0] = 2; guideToFull() // #180
                            }
                            backHold[0] == 2
                        }
                        else -> (backHold[0] == 2).also { backHold[0] = 0 }
                    }
                }) {
                    // A catch-up programme picked in a guide menu opens with the movie controls (pause, seek).
                    androidx.compose.runtime.LaunchedEffect(live) { live.openCatchUp.collect { app.playFullScreen(it, live = false) } }
                    androidx.compose.runtime.LaunchedEffect(vod) {
                        app.player.ended.collect { url ->
                            if ((app.stack.value.last() as? Screen.Player)?.live != false) return@collect
                            vod.playNext(url)?.let { (item, ep) ->
                                val cleanTitle = com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
                                    raw = item.name,
                                    removePrefixes = app.settings.value.removeVodTitlePrefixes,
                                    removeQualityPrefixes = vod.isMatflixPlaylistItem(item),
                                )
                                app.retitlePlayer(getString(com.matflixtv.app.R.string.vod_episode_title, cleanTitle, ep.season, ep.number))
                            }
                        }
                    }
                    androidx.compose.runtime.LaunchedEffect(live) { live.multiWatch.collect(app::addToMulti) }
                    app.resumeLive = { live.focused.value?.let(live::preview) }
                    fun openFullScreen(ch: com.matflixtv.app.data.db.ChannelEntity, showBannerOnEntry: Boolean) {
                        if (!app.takeMultiPick(ch)) {
                            val alreadyPlaying = live.isActivelyPlaying(ch)
                            val key = if (alreadyPlaying) live.playingListKey(ch) else null
                            if (alreadyPlaying) live.toPlayingList(ch)
                            live.focused.value = ch // #88/#99: from SportsHub/Home the guide never focused it, so OK/banner showed the old channel's info
                            if (!alreadyPlaying) live.preview(ch)
                            if (alreadyPlaying) live.watched(ch, key) else live.watched(ch)
                            app.playFullScreen(ch.displayName(live.strip.value), live = true, showBannerOnEntry = showBannerOnEntry)
                        }
                    }
                    fun openFullScreenFromHome(ch: com.matflixtv.app.data.db.ChannelEntity, preserveExistingCategory: Boolean) {
                        if (!app.takeMultiPick(ch)) {
                            live.openChannelFromHome(ch, preserveExistingCategory = preserveExistingCategory)
                            app.playFullScreen(ch.displayName(live.strip.value), live = true, showBannerOnEntry = true)
                        }
                    }
                    val full: (com.matflixtv.app.data.db.ChannelEntity) -> Unit = { ch -> openFullScreen(ch, showBannerOnEntry = true) }
                    val fullFromHome: (com.matflixtv.app.data.db.ChannelEntity) -> Unit = { ch -> openFullScreenFromHome(ch, preserveExistingCategory = false) }
                    val nowPlayingFromHome: (com.matflixtv.app.data.db.ChannelEntity) -> Unit = { ch -> openFullScreenFromHome(ch, preserveExistingCategory = true) }
                    // #65: a tile's channel full screen, as from search: Back lands on it in its own category. The paused stream isn't played again.
                    val MultiWatchHost = @androidx.compose.runtime.Composable {
                        val multi by app.multiTiles.collectAsState()
                        com.matflixtv.app.ui.MultiWatchScreen(
                            tiles = multi,
                            live = live,
                            vod = vod,
                            pip = settings.multiPip,
                            onPip = app::setMultiPip,
                            frame = settings.multiFrame,
                            onFrame = app::setMultiFrame,
                            onMain = app::makeMultiMain,
                            onFull = { tile, posMs ->
                                app.leaveMulti()
                                when (tile) {
                                    is com.matflixtv.app.ui.MultiTile.Live -> searchChannel(tile.channel)
                                    is com.matflixtv.app.ui.MultiTile.Vod -> {
                                        live.clearHomeStartupPreview()
                                        live.player.stop()
                                        vod.play(
                                            url = tile.streamUrl,
                                            item = tile.item,
                                            episode = tile.episode?.remoteId.orEmpty(),
                                            startMs = posMs,
                                            sourceProviderId = tile.sourceProviderId,
                                            sourceItem = tile.sourceItem,
                                        )
                                        app.playFullScreen(tile.displayTitle, live = false)
                                    }
                                }
                            },
                            onRemove = app::removeFromMulti,
                            onAdd = { app.multiPickerOpen = true },
                            tilePlayer = { key -> app.tilePlayer(key, live::tilePlayer) },
                            onRegisterTileFlush = app::registerTileFlush,
                            pickerOpen = app.multiPickerOpen,
                            onPicker = { open -> app.multiPickerOpen = open; if (!open && multi.isEmpty()) app.back() },
                            onToggle = { tile -> if (multi.any { it.tileKey == tile.tileKey }) app.removeFromMulti(tile) else app.addToMulti(tile) },
                            onLeave = { close -> if (close) app.multiTiles.value = emptyList(); app.back() },
                            connectionLimitAlertOpen = activeConnectionLimitAlert != null,
                            canAddTile = app::canAddToMulti,
                            onProviderConnectionLimit = app::reportProviderConnectionLimit,
                        )
                    }
                    val screens = @androidx.compose.runtime.Composable { card: XcubeCard? ->
                    CompositionLocalProvider(com.matflixtv.app.ui.live.LocalHoldPreview provides (leaving != null)) { when (top) {
                        Screen.Loading -> {
                            val startupState by app.startupState.collectAsState()
                            com.matflixtv.app.ui.StartupLoadingScreen(
                                state = startupState,
                                onRetry = app::retryStartup,
                            )
                        }
                        is Screen.Setup -> Box(Modifier.sportsBackground()) { ProviderFormScreen(app, settingsVm, top.editId) }
                        is Screen.Settings -> SettingsScreen(settingsVm, onAddPlaylist = app::addPlaylist, onEditPlaylist = app::editPlaylist,
                            onDeletePlaylist = app::deletePlaylist, onUsePlaylist = { id -> live.resetForPlaylistSwitch(id); app.usePlaylist(id) }, initialGroup = top.group)
                        Screen.Live, Screen.Vod -> if (themeId == ThemeId.GAMESTATION) {
                            XmbScreen(live, vod, full, app::open, app::openSettings, menuFocus, { menuFocused = it }, searchVm, searchChannel, app::playRecording)
                        } else if (top == Screen.Live) when (themeId) {
                            ThemeId.CELESTIAL_PLUS -> PlusGuideScreen(live, nav, full, pingMs)
                            ThemeId.TELETEXT -> com.matflixtv.app.ui.teletext.TeletextGuideScreen(live, nav, full, menuFocus)
                            ThemeId.TV_FRIEND -> com.matflixtv.app.ui.tvfriend.TvFriendGuideScreen(live, { m ->
                                com.matflixtv.app.ui.SideNav(tab, selectTab, m.onFocusChanged { menuFocused = it.hasFocus }.autoHide(settings.autoHideMenu, menuFocused), menuFocus, listOfNotNull(Tab.HOME.takeIf { settings.homeOn }) + com.matflixtv.app.ui.visibleTabs(settings.recordingOn, settings.sportsTab))
                            }, full, menuFocus, pingMs, menuHidden = settings.autoHideMenu && !menuFocused)
                            ThemeId.CELESTIAL_Q -> com.matflixtv.app.ui.celestialq.QLiveScreen(live, vod, qNav, full, app::open, onHomeFullScreen = fullFromHome)
                            ThemeId.CELESTIAL_RETRO -> if (live.retroGuideOpen) RetroGuideScreen(live, full) else retroMenu(Tab.LIVE)
                            else -> if (card != null) XcubeLive(live, card, full) else LiveGuideScreen(live, nav, full, menuFocus, pingMs)
                        }
                        else when {
                            card != null -> XcubeVod(vod, card, app::open, onUsePlaylist = { live.usePlaylistAt(it.providerId, null) })
                            themeId == ThemeId.CELESTIAL_RETRO && grid == null -> retroMenu(tab)
                            else -> VodHomeScreen(vod, nav, onOpen = app::open, twoRows = settings.vodTwoRows, onUsePlaylist = { live.usePlaylistAt(it.providerId, null) })
                        }
                        Screen.Search -> when {
                            card != null -> com.matflixtv.app.ui.search.SearchScreen(searchVm, {}, searchChannel, app::open, live = live, lists = true,
                                fieldModifier = { typing -> Modifier.bladeCard(card, typing) }, openKeyboard = false)
                            themeId == ThemeId.CELESTIAL_RETRO -> retroMenu(Tab.SEARCH)
                            else -> com.matflixtv.app.ui.search.SearchScreen(searchVm, nav, searchChannel, app::open, live = live)
                        }
                        Screen.Recordings -> when {
                            card != null -> com.matflixtv.app.recording.RecordingsScreen(null, app::playRecording, Modifier.bladeCard(card))
                            themeId == ThemeId.CELESTIAL_RETRO -> retroMenu(Tab.RECORDINGS)
                            else -> com.matflixtv.app.recording.RecordingsScreen(nav, app::playRecording)
                        }
                        // SportsHub (#26): one Glass layout for every theme for now; full size where the theme has no top nav.
                        Screen.Sports -> com.matflixtv.app.ui.sports.SportsScreen(sportsVm, live, nav, { ch -> sportsVm.returning = true; full(ch) }, { g -> sportsVm.returning = true; app.openMatch(g) }, colPreview = qSide)
                        is Screen.SportsMatch -> com.matflixtv.app.ui.sports.MatchScreen(sportsVm, live, top.game, full, onFind = { searchVm.query.value = ""; app.openSearch() })
                        is Screen.Detail -> VodDetailScreen(vod, top.item, onPlay = { url, title, episode, startMs, sourceProviderId, sourceItem ->
                            val targetItem = vod.resolvedBrowseItem(top.item)
                            // Network shares (smb://) need the app's own player.
                            if (settings.externalPlayer && !url.startsWith("smb://")) {
                                live.clearHomeStartupPreview()
                                vod.play(url, targetItem, episode, startMs, external = title, sourceProviderId = sourceProviderId, sourceItem = sourceItem)
                            }
                            // The live preview's last picture showed until the movie loaded (Celestial Q keeps the preview playing).
                            else { live.clearHomeStartupPreview(); live.player.stop(); vod.play(url, targetItem, episode, startMs, sourceProviderId = sourceProviderId, sourceItem = sourceItem); app.playFullScreen(title, live = false) }
                        }, onOpen = app::open, onOpenPerson = app::openPerson, onBeforePlayTrailer = { live.clearHomeStartupPreview(); live.player.releaseVideoResourcesForExternalPlayer() }, onReconnectStremio = { providerId ->
                            settingsVm.stremioReconnectProviderId = providerId
                            app.openSettings(com.matflixtv.app.ui.settings.SettingsGroup.PLAYLISTS)
                        })
                        is Screen.Person -> com.matflixtv.app.ui.vod.VodPersonScreen(vod, top.person, onOpen = app::open)
                        Screen.MultiWatch -> MultiWatchHost()
                        is Screen.Player -> Unit // drawn over the screens, below
                        // A theme without a Home page, picked while on it, goes to Live.
                        Screen.Home -> if (settings.homePage) com.matflixtv.app.ui.home.HomeScreen(
                            live, vod, sportsVm, nav, fullFromHome, app::open,
                            onMultiWatch = app::openMultiWatch,
                            onOpenGuide = {
                                live.previewing?.let { playing ->
                                    live.focused.value = playing
                                    val (listedKey, listed) = live.listing.value
                                    if (listedKey != live.entry.value?.key || listed.none { it.id == playing.id }) {
                                        live.showInGuide(playing)
                                    }
                                }
                                if (themeId == ThemeId.CELESTIAL_Q) live.qHome = false
                                selectTab(Tab.LIVE)
                            },
                            onNowPlayingFullScreen = nowPlayingFromHome,
                        )
                            else androidx.compose.runtime.LaunchedEffect(Unit) { selectTab(Tab.LIVE) }
                    } }
                    }
                    // Xcube 180: Live, Movies, Series and Settings are blades inside one frame (spec §6A.7).
                    if (themeId == ThemeId.XCUBE_180 && (top == Screen.Live || top == Screen.Vod || top == Screen.Search || top == Screen.Recordings || top is Screen.Settings)) {
                        XcubeFrame(if (top is Screen.Settings) Tab.SETTINGS else tab, onBlade = selectTab, cardFocus = menuFocus,
                            onCardFocused = { menuFocused = it }, tabs = com.matflixtv.app.ui.visibleTabs(settings.recordingOn)) { card -> screens(card) }
                    } else if (qSide) com.matflixtv.app.ui.celestialq.QFrame(qNav, live) { screens(null) }
                    else if (friendSide) Box(Modifier.fillMaxSize().background(LocalTheme.current.colors.bg.first())) {
                        // Menu hidden until used: the page slides left into its space, and back when the menu is used (user, 15 Dec).
                        val friendStart by androidx.compose.animation.core.animateDpAsState(if (settings.autoHideMenu && !menuFocused) com.matflixtv.app.ui.tvfriend.HIDDEN_START else 80.dp, com.matflixtv.app.ui.tvfriend.FRIEND_SLIDE, label = "friendStart")
                        // Left with nothing further left goes to the menu: hidden, it lies under the page, where focus search can't find it.
                        val focus = androidx.compose.ui.platform.LocalFocusManager.current
                        Box(Modifier.padding(start = friendStart).onKeyEvent { e ->
                            if (e.key != Key.DirectionLeft || e.type != KeyEventType.KeyDown) false
                            else { if (!focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Left)) runCatching { menuFocus.requestFocus() }; true }
                        }) { screens(null) }
                        com.matflixtv.app.ui.tvfriend.FriendLogo(Modifier.autoHide(settings.autoHideMenu, menuFocused))
                        com.matflixtv.app.ui.SideNav(tab, selectTab, Modifier.align(Alignment.CenterStart).padding(start = 28.dp).onFocusChanged { menuFocused = it.hasFocus }.autoHide(settings.autoHideMenu, menuFocused),
                            menuFocus, listOfNotNull(Tab.HOME.takeIf { settings.homeOn }) + com.matflixtv.app.ui.visibleTabs(settings.recordingOn, settings.sportsTab))
                    } else screens(null)
                    // keyed: live → catch-up (Restart) swaps one Player for another here, and PlayerScreen's live-only state calls must not be reused
                    (top as? Screen.Player ?: leaving)?.let { p -> androidx.compose.runtime.key(p) {
                        // Read every time, never inside a ?.let: a state read only once a film's url is known shifted Compose's slots (crash on a film's start).
                        val playingUrl = app.player.playingUrl.collectAsState().value
                        val intro = vod.intro.collectAsState().value
                        val recap = vod.recap.collectAsState().value
                        val creditsStart = vod.creditsStart.collectAsState().value
                        val autoNext = vod.autoplayNext.collectAsState().value
                        val transitioningNext = vod.transitioningNext.collectAsState().value
                        val stackNow = app.stack.collectAsState().value
                        val detailsNow = vod.details.collectAsState().value
                        val after = remember(playingUrl, p.live, detailsNow) { if (p.live) null else playingUrl?.let(vod::nextAfter) }
                        PlayerScreen(app.player, p.title, live.takeIf { p.live }, onGuide = { app.back() }, matchFrameRate = settings.matchFrameRate, showClock = settings.playerClock == com.matflixtv.app.data.settings.PlayerClock.ALL ||
                            settings.playerClock == com.matflixtv.app.data.settings.PlayerClock.LIVE && p.live, aspect = settings.videoAspect,
                            intro = intro?.takeIf { !p.live && it.first == playingUrl }?.second,
                            recap = recap?.takeIf { !p.live && it.first == playingUrl }?.second,
                            next = playingUrl?.takeIf { !p.live }?.let { url ->
                                val auto = autoNext
                                if (after == null) null else com.matflixtv.app.ui.NextUp(
                                    url = url,
                                    countdown = auto,
                                    onStay = { vod.stayOn(url) },
                                    onPlay = {
                                        vod.playNext(url, pressed = true)?.let { (item, ep) ->
                                            val cleanTitle = com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
                                                raw = item.name,
                                                removePrefixes = app.settings.value.removeVodTitlePrefixes,
                                                removeQualityPrefixes = vod.isMatflixPlaylistItem(item),
                                            )
                                            app.retitlePlayer(getString(com.matflixtv.app.R.string.vod_episode_title, cleanTitle, ep.season, ep.number))
                                        }
                                    },
                                    episodeLabel = getString(com.matflixtv.app.R.string.vod_season_episode, after.season, after.number),
                                    creditsStartMs = creditsStart?.takeIf { it.first == url }?.second,
                                    fallbackThresholdMs = settings.nextEpisodeThresholdSec * 1_000L,
                                    onSkipNext = {
                                        vod.skipToNextEpisode(url)?.let { (item, ep) ->
                                            val cleanTitle = com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
                                                raw = item.name,
                                                removePrefixes = app.settings.value.removeVodTitlePrefixes,
                                                removeQualityPrefixes = vod.isMatflixPlaylistItem(item),
                                            )
                                            app.retitlePlayer(getString(com.matflixtv.app.R.string.vod_episode_title, cleanTitle, ep.season, ep.number))
                                        }
                                    },
                                    transitioning = transitioningNext,
                                )
                            },
                            // Plus, Retro and Gamestation show their categories with the guide already.
                            onCategories = { if (themeId in listOf(ThemeId.CELESTIAL_GLASS, ThemeId.LIQUID_GLASS, ThemeId.XCUBE_180, ThemeId.TELETEXT, ThemeId.TV_FRIEND, ThemeId.CELESTIAL_Q)) live.openRail = true
                                if (themeId == ThemeId.CELESTIAL_Q) live.qHome = false; app.back() },
                            onSettings = { app.openSettings(com.matflixtv.app.ui.settings.SettingsGroup.PLAYLISTS) },
                            // Movies and series, every theme: the title's year, genre, rating and playlist over the controls (from the details page it was played from).
                            glassInfo = if (p.live) null else stackNow.dropLastWhile { it is Screen.Player }.lastOrNull().let { d -> // only the page it was played from
                                val item = (d as? Screen.Detail)?.item
                                val genre = item?.let { detailsNow[it.kind to it.id]?.genre }
                                listOfNotNull(item?.year?.toString(), genre, item?.rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                                    item?.let { playlistNames[it.providerId] }).joinToString(" · ")
                            },
                            showBannerOnEntry = p.showBannerOnEntry) } }
                    // Connection questions and recording notices, over every screen.
                    com.matflixtv.app.recording.PromptHost((application as IptvApp).container.recordings) {
                        if ((app.stack.value.last() as? Screen.Player)?.live == true) app.back()
                    }
                    com.matflixtv.app.ui.live.NumberEntryBox(live)
                    // Watch from a reminder: leave any player (a recording keeps its place), then the channel as from search.
                    com.matflixtv.app.ui.live.ReminderPrompt(live) { ch ->
                        while (app.stack.value.last() is Screen.Player && app.back()) Unit
                        selectTab(Tab.LIVE); searchChannel(ch)
                    }
                    // #96: a followed team's game about to start; Watch as from the reminder above.
                    LaunchedEffect(settings.sportsReminders, settings.sportsTeams) { if (settings.sportsReminders) sportsVm.watchReminders() }
                    com.matflixtv.app.ui.sports.GameReminderPrompt(sportsVm, live, onWatch = { ch ->
                        while (app.stack.value.last() is Screen.Player && app.back()) Unit
                        selectTab(Tab.LIVE); searchChannel(ch)
                    }, onMatch = app::openMatch)
                    LaunchedEffect(activeStremioPlaybackErr, top, activePlaybackIsStremio) {
                        if (activeStremioPlaybackErr != null && (top as? Screen.Player)?.live == false && activePlaybackIsStremio) {
                            app.back()
                        }
                    }
                    com.matflixtv.app.ui.settings.PairingPrompt(container.sync)
                    com.matflixtv.app.ui.ParentalPrompt(container.parental, settings)
                    com.matflixtv.app.data.update.UpdatePrompt(
                        updater = container.updater,
                        background = container.background,
                        top = top,
                        hasSubscriptionPrompt = subPromptActive,
                        hasStremioPrompt = stremioPromptVisible,
                        hasParentalPrompt = activeParentalPrompt != null,
                        hasPairingPrompt = activePairingPrompt != null,
                        hasRecordingPrompt = activeRecordingPrompt != null,
                    )
                    val subAccounts by app.subscriptionAccounts.collectAsState()
                    val subPendingRenewals by app.subscriptionPendingRenewals.collectAsState()
                    LaunchedEffect(top, subAccounts, subPendingRenewals) {
                        app.evaluateSubscriptionPrompt(top)
                    }
                    com.matflixtv.app.ui.subscription.SubscriptionPromptHost(app, top)
                    com.matflixtv.app.ui.settings.StremioSessionPromptHost(
                        manager = container.stremioSession,
                        top = top,
                        onReconnect = { providerId ->
                            while (app.stack.value.last() is Screen.Player && app.back()) Unit
                            settingsVm.stremioReconnectProviderId = providerId
                            app.openSettings(com.matflixtv.app.ui.settings.SettingsGroup.PLAYLISTS)
                        },
                        isStremioContext = stremioPromptContext,
                    )
                    com.matflixtv.app.data.update.WhatsNewPrompt(
                        updater = container.updater,
                        top = top,
                        hasSubscriptionPrompt = subPromptActive,
                        hasStremioPrompt = stremioPromptVisible,
                        hasUpdatePrompt = updateModalShowing,
                        hasParentalPrompt = activeParentalPrompt != null,
                        hasPairingPrompt = activePairingPrompt != null,
                        hasRecordingPrompt = activeRecordingPrompt != null,
                    )
                    if (showRecoveryWarning) {
                        com.matflixtv.app.ui.RecoveryMaintenanceDialog(
                            onContinue = container.duplicatePlaylistRecovery::dismissCorruptJournalWarning,
                        )
                    }
                    activeConnectionLimitAlert?.let { alert ->
                        com.matflixtv.app.ui.ConnectionLimitDialog(
                            alert = alert,
                            onDismiss = app::dismissConnectionLimitAlert,
                        )
                    }
                    if (exitHint) com.matflixtv.app.ui.InfoBar(
                        buildAnnotatedString {
                            val hint = androidx.compose.ui.res.stringResource(com.matflixtv.app.R.string.live_exit_hint, "\u0000")
                            val at = hint.indexOf('\u0000')
                            append(hint.substring(0, at))
                            withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold)) { append("↩") }
                            append(hint.substring(at + 1))
                        },
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp),
                    )
                }
            }
            }
            }
        }
    }

    private var opening = com.matflixtv.app.ui.Opening(play = false)
    /** The key that skipped the opening logo: its release mustn't reach the screen under it. */
    private var skipKey = 0

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val down = event.action == android.view.KeyEvent.ACTION_DOWN
        // Not volume or media keys, which are system keys too.
        if (opening.playing && down && (!event.isSystem || event.keyCode == android.view.KeyEvent.KEYCODE_BACK)) {
            skipKey = event.keyCode
            opening.end()
            return true
        }
        if (skipKey != 0 && event.keyCode == skipKey) {
            if (!down) skipKey = 0
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (opening.playing) { if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) opening.end(); return true }
        return super.dispatchTouchEvent(event)
    }

    private companion object {
        /** This process has opened the app before. */ var opened = false
        /** Activities alive in this process: a quick reopen after exiting keeps the process. */ var alive = 0
    }

    /** Back on the root page closes the app for real (user, 21 Dec): out of Recents, and the process ends. */
    private var exiting = false

    override fun onDestroy() {
        super.onDestroy()
        alive--
        if (!exiting) return
        val c = (application as IptvApp).container
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        kotlinx.coroutines.GlobalScope.launch {
            c.watchProgress.saved?.join()
            delay(3_000) // the guide's sync and other saves started in onStop
            // A recording runs in this process (RecordingService): it keeps going.
            if (alive == 0 && c.recordings.running.value.isEmpty()) android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    /** The last start crashed (#69): only its report is shown, so nothing else may touch the view models. */
    private var crashScreen = false

    override fun onStop() {
        super.onStop()
        if (crashScreen) return
        // Don't keep streaming (or holding the provider's connection) after the user leaves the app.
        app.player.toBackground()
        (application as IptvApp).container.let { it.sync.onBackground(it.watchProgress.saved) }
        stoppedAt = android.os.SystemClock.elapsedRealtime()
        if (app.stack.value.last() != Screen.MultiWatch) app.dropTiles() // tiles kept while picking a channel (#138) stop too
        (application as IptvApp).container.parental.relock() // "Until the app closes"
    }

    override fun onStart() {
        super.onStart()
        if (crashScreen) return
        lifecycleScope.launch { (application as IptvApp).container.updater.check() }
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { com.matflixtv.app.data.support.LogCollector.keepRunning(applicationContext) }
        (application as IptvApp).container.sync.onForeground()
        com.matflixtv.app.work.EpgRefreshWorker.runOverdue(this)
        // shortcut: "a while" = 2 min, so a quick trip to the box's home screen keeps the guide; tune if testers want otherwise.
        if (stoppedAt > 0 && android.os.SystemClock.elapsedRealtime() - stoppedAt > 2 * 60_000) app.lastChannelAfterAway()
    }

    /** When the app last went to the background (elapsedRealtime: counts while the box sleeps); 0 = not yet. */
    private var stoppedAt = 0L

    /** Not in onStart: the "Open with" list only pauses the app, and cancelling it must bring the channel back (#77). */
    override fun onResume() {
        super.onResume()
        if (crashScreen) return
        val c = (application as IptvApp).container
        c.updater.onHostResumed(c.background)
        // Multi-Watch's tiles start again by themselves; the main player's stream waits until it closes.
        if (app.stack.value.last() != Screen.MultiWatch) app.player.toForeground()
    }
}

internal fun isTv(c: android.content.Context) =
    (c.getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

/** Live pause › Save to as the player's [com.matflixtv.app.player.ShiftPlace]; a missing drive or unset share falls back to this box. */
private fun android.app.Activity.shiftPlace(to: com.matflixtv.app.recording.RecStorage, usb: String?, smb: com.matflixtv.app.recording.SmbSettings) = when (to) {
    com.matflixtv.app.recording.RecStorage.INTERNAL -> com.matflixtv.app.player.ShiftPlace.Internal
    com.matflixtv.app.recording.RecStorage.USB -> com.matflixtv.app.recording.usbDirs(this).let { d -> d.firstOrNull { it.path == usb } ?: d.firstOrNull() }
        ?.let { com.matflixtv.app.player.ShiftPlace.Folder(it) }
        ?: com.matflixtv.app.player.ShiftPlace.Internal
    com.matflixtv.app.recording.RecStorage.SMB -> if (!smb.complete) com.matflixtv.app.player.ShiftPlace.Internal
        else com.matflixtv.app.player.ShiftPlace.Smb(smb, android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: android.os.Build.MODEL)
}

