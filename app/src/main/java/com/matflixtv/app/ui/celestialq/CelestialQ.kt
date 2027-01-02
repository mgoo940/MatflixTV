package com.matflixtv.app.ui.celestialq

import com.matflixtv.app.ui.live.heroProgrammes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.matflixtv.app.R
import kotlinx.coroutines.launch
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.settings.HeaderSize
import com.matflixtv.app.ui.AppLogo
import com.matflixtv.app.ui.ChannelLogo
import com.matflixtv.app.ui.ContextMenu
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.InfoBar
import com.matflixtv.app.ui.displayTitle
import com.matflixtv.app.ui.hasCatchUp
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.dayDate
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.ui.resolveFocusKeyAfterRemoval
import com.matflixtv.app.ui.live.CategoryRail
import com.matflixtv.app.ui.live.GridStyle
import com.matflixtv.app.ui.live.GuideGrid
import com.matflixtv.app.ui.live.GuideMenus
import com.matflixtv.app.ui.live.Hero
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.live.Preview
import com.matflixtv.app.ui.live.PreviewEdge
import com.matflixtv.app.ui.live.Timeline
import com.matflixtv.app.ui.live.backOpensRail
import com.matflixtv.app.ui.live.heroBadges
import com.matflixtv.app.ui.live.rememberGuideState
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.vod.Poster
import com.matflixtv.app.ui.vod.VodArtImage
import com.matflixtv.app.ui.vod.VodViewModel
import com.matflixtv.app.ui.vod.progressFraction
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import com.matflixtv.app.ui.vod.rememberPreferredPoster

/*
 * Celestial Q: a Sky Q-style layout (matched to private/docs/superpowers/references/themes/celestial-q-*-sky-q.*).
 * A darker left column (logo and clock, the preview, a text menu) on bright royal blue; the page to its right.
 * Our own logo and font: no Sky assets.
 */

/** The side menu's entries (Sky Q's order); the tabs reuse the other themes' names. */
enum class QItem(@StringRes val label: Int) {
    HOME(R.string.q_menu_home), GUIDE(R.string.q_menu_guide), RECORDINGS(R.string.live_tab_recordings), CATCHUP(R.string.q_menu_catchup),
    MOVIES(R.string.live_tab_movies), SERIES(R.string.live_tab_series), SEARCH(R.string.live_tab_search), SPORTS(R.string.live_tab_sports),
    SETTINGS(R.string.live_tab_settings),
}

/** What the column's menu needs from MainActivity. [selected]: the page showing. */
class QNav(val items: List<QItem>, val selected: QItem, val onPick: (QItem) -> Unit, val menuFocus: FocusRequester,
           val onMenuFocused: (Boolean) -> Unit, val pingMs: Int?)

/**
 * Movies and Series: their category list shown in the column (as the guide's), set by the page inside [QFrame].
 * [onClose]: the heading's OK, back to the menu.
 */
class QCategories(val menuFocus: FocusRequester) {
    var content by mutableStateOf<(@Composable (Modifier) -> Unit)?>(null)
    var heading by mutableStateOf("")
    var onClose: () -> Unit = {}
    /** Set by the menu's Movies/Series: the page opens its list, as TV Guide does (user, 15 Dec). */
    var openRail by mutableStateOf(false)
}
val LocalQCategories = androidx.compose.runtime.compositionLocalOf<QCategories?> { null }

/** Left column width (the reference's column is a quarter of the screen). */
val QCOL = 236.dp
private val Q_IN = 22.dp
private val Q_PREVIEW_TOP = 80.dp
private val Q_PREVIEW_W = QCOL - Q_IN - 10.dp
private val Q_PREVIEW_H = Q_PREVIEW_W * 9 / 16
private val Q_MENU_TOP = Q_PREVIEW_TOP + Q_PREVIEW_H + 36.dp
/** The menu's selected box and its light glow line (reference: "TV guide" / "Sky Store"). */
private val Q_SELECT = Color(0xFF0A2C7E)
private val Q_GLOW = Color(0xFF8FD3FF)
private val Q_DIVIDER = Color(0x669CC4FF)

/** Reference guide: name + number column, flat cells with thin lighter separators, the focused cell a lighter blue band. */
val Q_GRID = GridStyle(36.dp, 188.dp, 5.2.dp, 120, 0.dp, FontWeight.Normal, focusedProgramme = Color(0xFF0A1C6B), rowDividers = true, sky = true)

/** Bright royal blue, lighter top right. */
@Composable
fun Modifier.qBackground(): Modifier = background(Brush.linearGradient(LocalTheme.current.colors.bg, start = Offset(Float.POSITIVE_INFINITY, 0f), end = Offset(0f, Float.POSITIVE_INFINITY)))

/** Pages without a preview of their own (Movies, Series, Recordings, Search, SportsHub): the column beside [content]. */
@Composable
fun QFrame(nav: QNav, live: LiveViewModel, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().qBackground()) {
        val cats = remember(nav.menuFocus) { QCategories(nav.menuFocus) }
        Box(Modifier.padding(start = QCOL)) { androidx.compose.runtime.CompositionLocalProvider(LocalQCategories provides cats) { content() } }
        LaunchedEffect(live.qOpenVodRail) { if (live.qOpenVodRail) { live.qOpenVodRail = false; cats.openRail = true } }
        QColumn(nav, live, preview = { m -> Preview(live, visible = live.previewingId.collectAsState().value != null, screen = Size.Zero, edge = PreviewEdge.NONE, liveTop = 6.dp, liveEnd = 6.dp, modifier = m) },
            categories = cats.content, heading = cats.heading, onHeading = { cats.onClose() })
    }
}

/** Live TV: Home or the guide (Catch-Up TV is the guide on its Catch-up category). */
@Composable
fun QLiveScreen(
    live: LiveViewModel,
    vod: VodViewModel,
    nav: QNav,
    onFullScreen: (ChannelEntity) -> Unit,
    onOpen: (VodItem) -> Unit,
    onHomeFullScreen: (ChannelEntity) -> Unit = onFullScreen,
) {
    if (live.qHome) QHome(live, vod, nav, onOpen, onHomeFullScreen) else QGuide(live, nav, onFullScreen)
}

/**
 * The column: logo top left, the time (date and ping under it) top right, the preview with its channel and programme under
 * it, then the menu, or in the guide its categories under a "TV Guide" heading (Sky Q). Kept in from the edges: TVs that
 * overscan cut ~24dp off the left (user, 15 Dec: the logo and the text under the preview were cut).
 */
@Composable
private fun QColumn(nav: QNav, live: LiveViewModel, preview: @Composable (Modifier) -> Unit, menuKeys: Modifier = Modifier,
                    categories: (@Composable (Modifier) -> Unit)? = null, heading: String = "", onHeading: () -> Unit = {}) {
    val colors = LocalTheme.current.colors
    val settings by live.settings.collectAsState()
    val now by live.now.collectAsState()
    Box(Modifier.width(QCOL).fillMaxHeight().background(colors.panel).drawBehind {
        drawRect(Q_DIVIDER, Offset(size.width - 1.dp.toPx(), 0f), Size(1.dp.toPx(), size.height))
    }) {
        AppLogo(Modifier.padding(start = Q_IN, top = 12.dp).size(40.dp))
        // Own lines, right-aligned beside the logo: a long date format sat over the logo on one line with the time.
        if (settings.showDate) Text(dayDate(now), fontSize = 11.sp, color = Color.White, maxLines = 1, softWrap = false,
            modifier = Modifier.padding(start = Q_IN, top = 60.dp, end = 12.dp))
        Column(Modifier.align(Alignment.TopEnd).padding(start = Q_IN + 74.dp, top = 14.dp, end = 14.dp), horizontalAlignment = Alignment.End) {
            if (settings.showDateTime) Text(clockTime(now), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1)
            nav.pingMs?.let { Text(if (it < 0) stringResource(R.string.live_ping_offline) else stringResource(R.string.q_ping, it), fontSize = 11.sp, color = colors.muted, maxLines = 1) }
            if (settings.playlistInGuide) live.playlistName.collectAsState().value?.let {
                Text(it, fontSize = 11.sp, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        val box = Modifier.padding(start = Q_IN, top = Q_PREVIEW_TOP).size(Q_PREVIEW_W, Q_PREVIEW_H)
        Box(box.background(Color(0x40000000)), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_tab_live), null, tint = Color(0x66FFFFFF), modifier = Modifier.size(28.dp))
        }
        preview(box)
        NowPlaying(live, Modifier.padding(start = Q_IN, top = Q_PREVIEW_TOP + Q_PREVIEW_H + 4.dp, end = 12.dp))
        // In from the edge: the focus boxes' left side was cut off by overscan (user, 15 Dec).
        val below = Modifier.padding(start = Q_IN - 2.dp, end = 12.dp, top = Q_MENU_TOP)
        // The menu stays composed under the categories (unfocusable meanwhile), so closing them can focus it straight away:
        // composed only once they closed, focus fell back to the guide (user, 15 Dec).
        QMenu(nav, below.then(menuKeys), enabled = categories == null)
        if (categories != null) Column(below.fillMaxSize().background(colors.panel)) {
            // Up from the first category, OK: back to the menu (user, 15 Dec).
            FocusBox(onClick = onHeading, modifier = Modifier.fillMaxWidth().height(32.dp)) { f ->
                Box(Modifier.fillMaxSize().then(if (f) Modifier.clip(RoundedCornerShape(6.dp)).background(Brush.verticalGradient(listOf(Color.White, Color(0xFFD9E4F7)))) else Modifier)
                    .padding(start = 10.dp), contentAlignment = Alignment.CenterStart) {
                    Text(heading, fontSize = 20.sp, color = if (f) Q_SELECT else Color.White, maxLines = 1)
                }
            }
            categories(Modifier.padding(top = 4.dp))
        }
    }
}

/** The playing channel and its programme under the preview. */
@Composable
private fun NowPlaying(live: LiveViewModel, modifier: Modifier) {
    val id = live.previewingId.collectAsState().value ?: return
    val ch = live.previewing ?: return
    val strip by live.strip.collectAsState()
    val now by live.now.collectAsState()
    val prog = live.programmes.collectAsState().value[id]?.firstOrNull { it.start <= now && now < it.stop }
    Column(modifier) {
        Text(ch.displayName(strip), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
        prog?.let { Text(it.title, fontSize = 11.sp, color = LocalTheme.current.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun QMenu(nav: QNav, modifier: Modifier, enabled: Boolean = true) {
    var hasFocus by remember { mutableStateOf(false) }
    Column(modifier.onFocusChanged { hasFocus = it.hasFocus; nav.onMenuFocused(it.hasFocus) }
        .focusProperties { enter = { nav.menuFocus } }.focusGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        nav.items.forEachIndexed { i, item ->
            FocusBox(onClick = { nav.onPick(item) }, modifier = (if (item == nav.selected) Modifier.focusRequester(nav.menuFocus) else Modifier)
                .focusProperties { canFocus = enabled; if (i == 0) up = FocusRequester.Cancel; if (i == nav.items.lastIndex) down = FocusRequester.Cancel }
                .fillMaxWidth().height(30.dp)) { f ->
                // Focused: gloss white, as Celestial Glass (user, 15 Dec). The page's own item, while the menu isn't focused: Sky Q's dark box.
                val boxed = f || (!hasFocus && item == nav.selected)
                Box(Modifier.fillMaxSize().then(if (f) Modifier.clip(RoundedCornerShape(6.dp)).background(Brush.verticalGradient(listOf(Color.White, Color(0xFFD9E4F7))))
                    else if (boxed) Modifier.clip(RoundedCornerShape(4.dp)).background(Q_SELECT)
                    .border(1.dp, Color(0x334FA8FF), RoundedCornerShape(4.dp)).drawBehind {
                        val h = 2.dp.toPx()
                        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Q_GLOW, Color.Transparent)), Offset(0f, size.height - h), Size(size.width, h))
                    } else Modifier).padding(start = 10.dp), contentAlignment = Alignment.CenterStart) {
                    Text(stringResource(item.label), fontSize = if (boxed) 17.sp else 15.sp, fontWeight = if (boxed) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (f) Q_SELECT else Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Reference: celestial-q-guide-sky-q.png. Programme info top right, the grid under it; Left at the start opens the categories, Left again the menu. */
@Composable
private fun QGuide(vm: LiveViewModel, nav: QNav, onFullScreen: (ChannelEntity) -> Unit) {
    val state = rememberGuideState(vm)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(vm.openRail) { if (vm.openRail) { vm.openRail = false; state.railOpen = true } }
    // heldFocus: the guide's refocus once the list closes goes to the menu (still composed under it), not the row.
    // catsShown: the list stays in the column while focus is in the guide (user, 15 Dec: Right shouldn't fold it away); only the heading, Back or Left fold it.
    // #206: kept in the view model, so the list is still there on Back from full screen.
    var catsShown by vm::qCatsShown
    LaunchedEffect(state.railOpen) { if (state.railOpen) catsShown = true }
    val toMenu = { state.heldFocus = nav.menuFocus; catsShown = false; state.railOpen = false }
    // Back in the guide with the list showing: back into the list (its Back then folds it into the menu).
    androidx.activity.compose.BackHandler(enabled = catsShown && !state.railOpen) { state.railOpen = true }
    // The focused row may be scrolled out of the list (a new category): bring it in, then focus it (Right stuck on the menu).
    val toGrid: () -> Unit = {
        if (runCatching { state.rowFocus.requestFocus() }.isFailure) scope.launch {
            state.list.scrollToItem(state.focusIndex); androidx.compose.runtime.withFrameNanos { }; runCatching { state.rowFocus.requestFocus() }
        }
    }
    // Catch-Up TV: past programmes only (user, 15 Dec: it's catch-up), starting in the past, with focus in the guide.
    val catchUp = vm.entry.collectAsState().value == com.matflixtv.app.data.repo.RailEntry.CatchUp
    androidx.compose.runtime.SideEffect { vm.pastOnly = catchUp }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { vm.pastOnly = false } }
    val focusedCh by vm.focused.collectAsState()
    LaunchedEffect(catchUp, focusedCh?.id) {
        if (!catchUp) return@LaunchedEffect
        vm.channels.value.find { it.id == focusedCh?.id }?.takeIf { it.hasCatchUp && !vm.inPast.value }?.let { vm.enterPast(it, Q_GRID.windowMin) }
    }
    LaunchedEffect(catchUp) { if (catchUp && !state.railOpen) { androidx.compose.runtime.withFrameNanos { }; toGrid() } }
    var screen by remember { mutableStateOf(Size.Zero) }
    Box(Modifier.fillMaxSize().qBackground().onSizeChanged { screen = Size(it.width.toFloat(), it.height.toFloat()) }) {
        // Plain on the background, logo over a large title (Sky Q photos, 15 Dec).
        QHero(vm, Modifier.padding(start = QCOL + 26.dp, top = 12.dp, end = 30.dp).height(172.dp).clipToBounds())
        // The hint sits above Today and the times (user, 15 Dec).
        // Top right, in white: easy to miss on the left (user, 15 Dec).
        if (com.matflixtv.app.ui.LocalShowNavHints.current) Text(stringResource(R.string.live_press_left).trim(), fontSize = 12.sp, color = Color.White.copy(alpha = .85f), maxLines = 1,
            modifier = Modifier.align(Alignment.TopEnd).padding(end = 40.dp, top = 186.dp))
        // Left at the start: the menu; held: the categories, in the column (user, 15 Dec: Left opening the categories every time wasn't intuitive).
        GuideGrid(vm, state, Q_GRID, onFullScreen, pastOnly = catchUp, onLeftAtStart = { if (catsShown) state.railOpen = true else runCatching { nav.menuFocus.requestFocus() } }, onHoldLeft = { state.railOpen = true }, rows = 8,
            modifier = Modifier.backOpensRail(vm, state).padding(start = QCOL, top = 206.dp).fillMaxSize())
        // Right from the menu goes to the guide row (focus search would stop at the closed category list).
        QColumn(nav, vm, preview = { m -> Preview(vm, visible = state.previewing, screen = screen, edge = PreviewEdge.NONE, liveTop = 6.dp, liveEnd = 6.dp, modifier = m) },
            menuKeys = Modifier.onPreviewKeyEvent { e ->
                if (e.key != Key.DirectionRight) false
                else { if (e.type == KeyEventType.KeyDown) toGrid(); true }
            },
            categories = if (state.railOpen || catsShown) { m -> CategoryRail(vm, state, nav.menuFocus, m, onLeft = toMenu) } else null,
            heading = stringResource(if (catchUp) R.string.q_menu_catchup else R.string.q_menu_guide), onHeading = toMenu)
        GuideMenus(vm, state)
    }
}

/** The focused programme above the grid: channel logo, big title, "45m · Started at …", the description. */
@Composable
private fun QHero(vm: LiveViewModel, modifier: Modifier) {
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
        Hero(hero, hero?.displayName(strip).orEmpty(), heroProgrammes(vm, focused, programmes, channels), now, logoSource, heroBadges(focused?.id, previewingId, formats), Modifier,
            HeaderSize.LARGE, at = Timeline.cursorAt(cursor, now, vm.inPast.collectAsState().value), sky = true, descLines = 2)
    }
}

/** Reference: celestial-q-home-sky-q.jpg. The focused title's backdrop and description on top; Continue watching and recent channels below. */
@Composable
private fun QHome(live: LiveViewModel, vod: VodViewModel, nav: QNav, onOpen: (VodItem) -> Unit, onChannel: (ChannelEntity) -> Unit) {
    val movies by remember { vod.continueWatchingOf(Kind.MOVIE) }.collectAsState(null)
    val series by remember { vod.continueWatchingOf(Kind.SERIES) }.collectAsState(null)
    val recents by live.recents.collectAsState()
    val recentProgs by live.recentProgrammes.collectAsState()
    val progress by vod.progress.collectAsState()
    val details by vod.details.collectAsState()
    val strip by live.strip.collectAsState()
    val logoSource by live.logoSource.collectAsState()
    val now by live.now.collectAsState()
    val favouriteIds by live.favouriteIds.collectAsState()
    var hero by remember { mutableStateOf<Any?>(null) }
    val first = remember { FocusRequester() }
    val loaded = movies != null && series != null
    var cwMenu by remember { mutableStateOf<Triple<String, Int, VodItem>?>(null) }
    var recentMenu by remember { mutableStateOf<Pair<Int, ChannelEntity>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var pendingFocusKey by remember { mutableStateOf<String?>(null) }
    var pendingRemovedKey by remember { mutableStateOf<String?>(null) }
    val removalFocus = remember { FocusRequester() }
    // The card opened last (user, 15 Dec: Back always landed on the first card), else the first one.
    val back = remember { live.qHomeKey }
    // Something must hold focus: the first card, else (nothing watched yet) the menu.
    LaunchedEffect(loaded) {
        if (!loaded) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        if (runCatching { first.requestFocus() }.isFailure) runCatching { nav.menuFocus.requestFocus() }
    }
    (hero as? VodItem)?.let { item -> LaunchedEffect(item.detailKey) { kotlinx.coroutines.delay(500); vod.loadDetail(item) } }
    Box(Modifier.fillMaxSize().qBackground()) {
        Box(Modifier.padding(start = QCOL).fillMaxSize().clipToBounds()) {
            val h = hero
            val (title, desc) = when (h) {
                is VodItem -> h.displayTitle() to details[h.detailKey]?.plot
                is ChannelEntity -> h.displayName(strip) to recentProgs[h.id]?.firstOrNull { it.start <= now && now < it.stop }?.let { p -> p.title + (p.desc?.let { "\n$it" } ?: "") }
                else -> null to null
            }
            val vodHero = h as? VodItem
            val vodBackdrop = vodHero?.let { details[it.detailKey]?.backdrop?.takeIf { b -> b.isNotBlank() } }
            val preferredPoster = rememberPreferredPoster(vodHero, enabled = vodBackdrop == null)
            if (vodHero != null) {
                Box {
                    HomeBackdrop(
                        url = vodBackdrop ?: preferredPoster,
                        fallbackUrl = vodHero.poster,
                        markBetterPostersFailure = vodBackdrop == null && preferredPoster != null && preferredPoster != vodHero.poster,
                    )
                }
            }
            Column(Modifier.padding(start = 20.dp, top = 40.dp).width(420.dp)) {
                title?.let { Text(it, fontSize = 24.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                desc?.let { com.matflixtv.app.ui.ScrollingText(it, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White, maxLines = 4, modifier = Modifier.padding(top = 14.dp)) }
            }
            val rows = listOfNotNull(
                movies?.takeIf { it.isNotEmpty() }?.let { R.string.q_home_movies to it },
                series?.takeIf { it.isNotEmpty() }?.let { R.string.q_home_series to it },
            )
            if (loaded && rows.isEmpty() && recents.isEmpty())
                Text(stringResource(R.string.q_home_empty), fontSize = 15.sp, color = Color.White, modifier = Modifier.padding(start = 20.dp, top = 200.dp, end = 40.dp))
            // Recent channels first (user, 15 Dec: on top, so Home never opens scrolled down to an empty-looking page).
            val keyRowsWithIds = listOfNotNull(recents.takeIf { it.isNotEmpty() }?.let { "channels" to it.map { c -> "c${c.id}" } }) +
                rows.map { (label, items) -> "r$label" to items.map { "v${it.id}" } }
            val keyRows = keyRowsWithIds.map { it.second }
            val allKeys = keyRows.flatten()
            val target = back?.takeIf { k -> k in allKeys } ?: keyRows.firstOrNull()?.firstOrNull()
            val targetRow = keyRows.indexOfFirst { target in it }.coerceAtLeast(0)
            fun rowState(r: Int) = keyRows.getOrNull(r)?.indexOf(target)?.takeIf { it >= 0 } ?: 0
            val col = androidx.compose.foundation.lazy.rememberLazyListState(targetRow)

            LaunchedEffect(pendingFocusKey, pendingRemovedKey, allKeys, cwMenu, recentMenu) {
                val removedKey = pendingRemovedKey ?: return@LaunchedEffect
                if (cwMenu != null || recentMenu != null) return@LaunchedEffect
                if (removedKey in allKeys) return@LaunchedEffect
                val nextKey = pendingFocusKey
                if (nextKey != null && nextKey in allKeys) {
                    val nextRow = keyRows.indexOfFirst { nextKey in it }.coerceAtLeast(0)
                    col.scrollToItem(nextRow)
                    for (attempt in 0 until 5) {
                        androidx.compose.runtime.withFrameNanos { }
                        if (runCatching { removalFocus.requestFocus() }.isSuccess) break
                    }
                } else {
                    androidx.compose.runtime.withFrameNanos { }
                    runCatching { nav.menuFocus.requestFocus() }
                }
                pendingFocusKey = null
                pendingRemovedKey = null
            }

            val removeCwLabel = stringResource(R.string.vod_menu_remove_continue_watching)
            val removedCwNotice = stringResource(R.string.vod_removed_continue_watching)
            cwMenu?.let { (rowId, idx, item) ->
                ContextMenu(
                    title = item.displayTitle(),
                    items = listOf(
                        removeCwLabel to {
                            val nextKey = resolveFocusKeyAfterRemoval(keyRowsWithIds, rowId, idx)
                            pendingRemovedKey = "v${item.id}"
                            pendingFocusKey = nextKey
                            live.qHomeKey = nextKey
                            if (hero == item) hero = null
                            vod.removeFromContinueWatching(item)
                            notice = removedCwNotice
                            cwMenu = null
                        },
                    ),
                ) { cwMenu = null }
            }

            val removeRecentLabel = stringResource(R.string.live_menu_remove_channel_history)
            val removedRecentNotice = stringResource(R.string.live_removed_channel_history)
            val favAddLabel = stringResource(R.string.live_menu_fav_add)
            val favRemoveLabel = stringResource(R.string.live_menu_fav_remove)
            recentMenu?.let { (idx, ch) ->
                val isFav = ch.id in favouriteIds
                ContextMenu(
                    title = ch.displayName(strip),
                    items = listOf(
                        removeRecentLabel to {
                            val nextKey = resolveFocusKeyAfterRemoval(keyRowsWithIds, "channels", idx)
                            pendingRemovedKey = "c${ch.id}"
                            pendingFocusKey = nextKey
                            live.qHomeKey = nextKey
                            if (hero == ch) hero = null
                            live.removeRecent(ch)
                            notice = removedRecentNotice
                            recentMenu = null
                        },
                        (if (isFav) favRemoveLabel else favAddLabel) to {
                            live.toggleFavourite(ch)
                            recentMenu = null
                        },
                    ),
                ) { recentMenu = null }
            }

            notice?.let { msg ->
                LaunchedEffect(msg) {
                    kotlinx.coroutines.delay(2_200)
                    if (notice == msg) notice = null
                }
                androidx.compose.ui.window.Popup(alignment = Alignment.BottomCenter) {
                    InfoBar(msg, Modifier.padding(bottom = 40.dp))
                }
            }

            LazyColumn(Modifier.padding(top = 176.dp).fillMaxSize(), col, contentPadding = PaddingValues(bottom = 200.dp)) {
                if (recents.isNotEmpty()) item(key = "channels") {
                    QRowTitle(stringResource(R.string.q_home_channels))
                    val chRowState = androidx.compose.foundation.lazy.rememberLazyListState(rowState(0))
                    val pendingChIdx = pendingFocusKey?.let { pk -> recents.indexOfFirst { "c${it.id}" == pk }.takeIf { it >= 0 } }
                    LaunchedEffect(pendingChIdx) { if (pendingChIdx != null) chRowState.scrollToItem(pendingChIdx) }
                    LazyRow(state = chRowState, horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(start = 16.dp, end = 40.dp, top = 6.dp, bottom = 6.dp)) {
                        itemsIndexed(recents, key = { _, it -> it.id }) { idx, ch ->
                            val cardKey = "c${ch.id}"
                            FocusBox(
                                onClick = { live.qHomeKey = cardKey; onChannel(ch) },
                                onFocused = { hero = ch },
                                modifier = Modifier
                                    .then(if (target == cardKey) Modifier.focusRequester(first) else Modifier)
                                    .then(if (pendingFocusKey == cardKey) Modifier.focusRequester(removalFocus) else Modifier)
                                    .onLongOk { recentMenu = idx to ch },
                            ) { f ->
                                Column(Modifier.width(150.dp)) {
                                    Box(Modifier.size(150.dp, 84.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x33000000))
                                        .border(2.dp, if (f) Color.White else Color(0x339CC4FF), RoundedCornerShape(4.dp)).padding(14.dp)) {
                                        ChannelLogo(ch, logoSource, Modifier.fillMaxSize())
                                    }
                                    Text(ch.displayName(strip), fontSize = 12.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                                }
                            }
                        }
                    }
                }
                rows.forEachIndexed { r, (label, items) ->
                    item(key = label) {
                        QRowTitle(stringResource(label))
                        val kr = r + if (recents.isNotEmpty()) 1 else 0
                        val vodRowState = androidx.compose.foundation.lazy.rememberLazyListState(rowState(kr))
                        val pendingVodIdx = pendingFocusKey?.let { pk -> items.indexOfFirst { "v${it.id}" == pk }.takeIf { it >= 0 } }
                        LaunchedEffect(pendingVodIdx) { if (pendingVodIdx != null) vodRowState.scrollToItem(pendingVodIdx) }
                        LazyRow(state = vodRowState, horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(start = 16.dp, end = 40.dp, top = 6.dp, bottom = 6.dp)) {
                            itemsIndexed(items, key = { _, it -> it.id }) { idx, item ->
                                val cardKey = "v${item.id}"
                                Poster(
                                    item,
                                    Modifier
                                        .then(if (target == cardKey) Modifier.focusRequester(first) else Modifier)
                                        .then(if (pendingFocusKey == cardKey) Modifier.focusRequester(removalFocus) else Modifier)
                                        .onLongOk { cwMenu = Triple("r$label", idx, item) },
                                    progress = progressFraction(item, progress),
                                    height = 132.dp,
                                    onFocused = { hero = item },
                                    onClick = { live.qHomeKey = cardKey; onOpen(item) },
                                )
                            }
                        }
                    }
                }
            }
        }
        QColumn(nav, live, preview = { m ->
            Preview(live, visible = live.previewingId.collectAsState().value != null, screen = Size.Zero, edge = PreviewEdge.NONE, liveTop = 6.dp, liveEnd = 6.dp, modifier = m)
        })
    }
}

/** Celestial Glass's look for a panel on the flat blue: a faint white tint, a light edge and a soft highlight at the top (user, 15 Dec). */
private fun Modifier.qGlass(): Modifier {
    val shape = RoundedCornerShape(14.dp)
    return clip(shape).background(Color(0x1CFFFFFF)).background(Brush.verticalGradient(0f to Color(0x24FFFFFF), .45f to Color.Transparent))
        .border(1.dp, Color(0x45FFFFFF), shape)
}

@Composable
private fun QRowTitle(text: String) =
    Text(text, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, modifier = Modifier.padding(start = 20.dp, top = 10.dp))

/** The reference's big picture top right, fading into the blue on its left and bottom. */
@Composable
private fun HomeBackdrop(url: String?, fallbackUrl: String? = null, markBetterPostersFailure: Boolean = false) {
    val bg = LocalTheme.current.colors.bg
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
        Box(Modifier.size(520.dp, 300.dp)) {
            VodArtImage(
                primaryUrl = url,
                fallbackUrl = fallbackUrl,
                markBetterPostersFailure = markBetterPostersFailure,
                modifier = Modifier.fillMaxSize(),
            )
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to bg.first(), .45f to bg.first().copy(alpha = .5f), 1f to Color.Transparent)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.5f to Color.Transparent, 1f to bg.last())))
        }
    }
}
