package com.matflixtv.app.ui.xmb

import com.matflixtv.app.ui.displayTitle

import com.matflixtv.app.ui.onSwipe
import com.matflixtv.app.ui.live.titleText
import androidx.activity.compose.BackHandler
import com.matflixtv.app.recording.recordingStatus
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import com.matflixtv.app.ui.search.SearchViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.ui.ChannelLogo
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.use24Hour
import java.util.Locale
import com.matflixtv.app.ui.live.GuideMenu
import com.matflixtv.app.ui.live.GuideMenus
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.live.Preview
import com.matflixtv.app.ui.live.PreviewEdge
import com.matflixtv.app.ui.live.heroBadges
import com.matflixtv.app.ui.live.rememberGuideState
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.ui.settings.SettingsGroup
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.VodPosterImage
import com.matflixtv.app.ui.vod.detailKey
import com.matflixtv.app.ui.vod.VodViewModel

private val CLOCK get() = DateTimeFormatter.ofPattern(com.matflixtv.app.ui.shortDatePattern() + " H:mm")
private val CLOCK12 get() = DateTimeFormatter.ofPattern(com.matflixtv.app.ui.shortDatePattern() + " " + com.matflixtv.app.ui.clock12Pattern(), Locale.UK)
private val ICONS = mapOf(XmbColumn.SETTINGS to R.drawable.ic_tab_settings, XmbColumn.SEARCH to R.drawable.ic_tab_search, XmbColumn.LIVE to R.drawable.ic_tab_live,
    XmbColumn.MOVIES to R.drawable.ic_tab_movies, XmbColumn.SERIES to R.drawable.ic_tab_series, XmbColumn.RECORDINGS to R.drawable.ic_tab_recordings)
private val LABELS = mapOf(XmbColumn.SETTINGS to R.string.vod_nav_settings, XmbColumn.SEARCH to R.string.vod_nav_search, XmbColumn.LIVE to R.string.vod_nav_live,
    XmbColumn.MOVIES to R.string.vod_nav_movies, XmbColumn.SERIES to R.string.vod_nav_series, XmbColumn.RECORDINGS to R.string.vod_nav_recordings)
private val ROW_Y = 150.dp      // icon row, about a third down
private val COL_X = 120.dp      // first column
private val COL_W = 150.dp
private val ITEM_H = 46.dp
private val FOCUS_Y = 250.dp    // the focused item sits just under the icon row
private val GLOW = Shadow(Color(0x9999D9FF), Offset.Zero, 24f)

/**
 * Gamestation (spec §6A.8): an icon row (Left/Right) with each column's items listed vertically (Up/Down); OK on a
 * category opens it as a folder. One focusable box takes the keys and the layout is drawn from [LiveViewModel.xmb].
 */
@Composable
fun XmbScreen(
    live: LiveViewModel, vod: VodViewModel, onFullScreen: (ChannelEntity) -> Unit, onOpen: (VodItem) -> Unit,
    onSettings: (SettingsGroup) -> Unit, focus: FocusRequester, onFocused: (Boolean) -> Unit,
    search: SearchViewModel, onSearchChannel: (ChannelEntity) -> Unit,
    onPlayRecording: (com.matflixtv.app.recording.RecordingEntity) -> Unit = {},
) {
    val recordingOn by live.recordingOn.collectAsState()
    val columns = com.matflixtv.app.ui.xmb.xmbColumns(recordingOn)
    // Six columns need a little less room each to fit the screen.
    val colW = if (columns.size > 5) 135.dp else COL_W
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext as com.matflixtv.app.IptvApp
    val recordings = com.matflixtv.app.recording.rememberRecordingRows().orEmpty()
    var recordingMenu by remember { mutableStateOf<com.matflixtv.app.recording.RecordingEntity?>(null) }
    LaunchedEffect(recordingOn) { if (!recordingOn && live.xmb.column == XmbColumn.RECORDINGS) live.xmb = XmbState(column = XmbColumn.LIVE) }
    LaunchedEffect(com.matflixtv.app.ui.vodTabsOn) { if (!com.matflixtv.app.ui.vodTabsOn && (live.xmb.column == XmbColumn.MOVIES || live.xmb.column == XmbColumn.SERIES)) live.xmb = XmbState(column = XmbColumn.LIVE) }
    val query by search.query.collectAsState()
    // Movies/Series folders: item 0 is the in-category search bar, then the matches (or the whole category).
    val vodQuery by vod.query.collectAsState()
    val vodMatches by vod.matches.collectAsState()
    val results by search.results.collectAsState()
    val searchVod by search.vodDisplay.collectAsState()
    // Search column: item 0 is the query (OK types into it with the system keyboard), items 1–3 the result folders.
    var editing by remember { mutableStateOf(false) }
    val field = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun section(i: Int): List<Any> = results?.let { listOf(it.channels.items, searchVod.movies.items, searchVod.series.items) }?.getOrNull(i).orEmpty()
    val guide = rememberGuideState(live)
    val rail by live.rail.collectAsState()
    val channels by live.channels.collectAsState()
    val programmes by live.programmes.collectAsState()
    val now by live.now.collectAsState()
    val strip by live.strip.collectAsState()
    val logoSource by live.logoSource.collectAsState()
    val previewingId by live.previewingId.collectAsState()
    val formats by live.player.formats.collectAsState()
    val cats by vod.categories.collectAsState()
    val grid by vod.grid.collectAsState()
    val details by vod.details.collectAsState()
    val x = live.xmb
    val inFolder = x.folder != null

    val uncategorised = stringResource(R.string.vod_uncategorised)
    val searchPlaceholder = stringResource(R.string.vod_xmb_search)
    val searchLabel = stringResource(R.string.vod_xmb_search_query, query)
    val searchSections = listOf(stringResource(R.string.vod_search_channels), stringResource(R.string.vod_search_movies), stringResource(R.string.vod_search_series))
    val searchCounts = results?.let { listOf(it.channels, searchVod.movies, searchVod.series) }?.map { s ->
        if (s.total > s.items.size) stringResource(R.string.vod_search_count_of, s.items.size, s.total) else "${s.total}"
    }
    val items: List<String> = when (x.column) {
        XmbColumn.SETTINGS -> com.matflixtv.app.ui.settings.settingsGroups(home = false).map { androidx.compose.ui.res.stringResource(it.labelRes) }
        XmbColumn.LIVE -> rail.orEmpty().map { it.entry.titleText() }
        XmbColumn.RECORDINGS -> recordings.map { r -> listOf(r.title, recordingStatus(app, r)).filter { it.isNotEmpty() }.joinToString(" · ") }
        XmbColumn.SEARCH -> listOf(if (query.isEmpty()) searchPlaceholder else searchLabel) + searchSections.mapIndexed { i, t ->
            val c = searchCounts?.get(i)
            if (c == null) t else stringResource(R.string.vod_xmb_search_section, t, c)
        }
        else -> cats.map { it.category.name.ifEmpty { uncategorised } }
    }
    val folderCount = when {
        !inFolder -> 0
        x.column == XmbColumn.LIVE -> channels.size
        x.column == XmbColumn.SEARCH -> section((x.folder ?: 1) - 1).size
        else -> (vodMatches ?: grid).size + 1
    }

    // Movies/Series columns show that kind's categories (setKind is a no-op when it already matches).
    LaunchedEffect(x.column) {
        when (x.column) {
            XmbColumn.MOVIES -> vod.setKind(Kind.MOVIE)
            XmbColumn.SERIES -> vod.setKind(Kind.SERIES)
            XmbColumn.SEARCH -> search.warm()
            else -> Unit
        }
        // Nothing plays unseen once the Live folder is left.
        if (x.column != XmbColumn.LIVE) live.player.stop()
    }
    // Lists that shrank (hidden channels, a sync) never leave focus on nothing; a gone folder closes.
    LaunchedEffect(items.size, folderCount) { if (items.isNotEmpty()) live.xmb = live.xmb.clamp(items.size, folderCount) }
    // App reopened (issue #8): start in the playing channel's folder on that channel, not at the top of the column.
    LaunchedEffect(rail, channels) {
        if (live.xmbRestored) return@LaunchedEffect
        if (live.xmb != XmbState()) { live.xmbRestored = true; return@LaunchedEffect }
        val ch = live.focused.value ?: return@LaunchedEffect
        val i = rail.orEmpty().indexOfFirst { it.entry.key == live.entry.value?.key }.takeIf { it >= 0 } ?: return@LaunchedEffect
        val j = channels.indexOfFirst { it.id == ch.id }.takeIf { it >= 0 } ?: return@LaunchedEffect
        live.xmb = XmbState(item = i, folder = i, folderItem = j)
        live.xmbRestored = true
    }
    // Back from full screen: the folder reopens on the channel being watched.
    LaunchedEffect(channels) {
        if (live.xmb.column == XmbColumn.LIVE && live.xmb.folder != null) {
            channels.indexOfFirst { it.id == live.focused.value?.id }.takeIf { it >= 0 }?.let { live.xmb = live.xmb.copy(folderItem = it) }
        }
    }
    val focusedChannel = if (inFolder && x.column == XmbColumn.LIVE) channels.getOrNull(x.folderItem) else null
    val focusedVod = if (inFolder && x.column != XmbColumn.LIVE && x.column != XmbColumn.SETTINGS && x.column != XmbColumn.SEARCH) (vodMatches ?: grid).getOrNull(x.folderItem - 1) else null
    val onVodBar = inFolder && (x.column == XmbColumn.MOVIES || x.column == XmbColumn.SERIES) && x.folderItem == 0
    val searchHit = if (inFolder && x.column == XmbColumn.SEARCH) section((x.folder ?: 1) - 1).getOrNull(x.folderItem) else null
    LaunchedEffect(focusedChannel?.id) { focusedChannel?.let { live.focused.value = it } }
    LaunchedEffect(focusedVod?.id) { focusedVod?.let { vod.focused.value = it; vod.loadDetail(it) } }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    guide.heldFocus = focus // after a long-press menu, focus returns here

    BackHandler(enabled = inFolder) {
        if (x.column == XmbColumn.LIVE) { live.player.stop(); guide.previewing = false }
        live.xmb = x.back() ?: x
    }

    val click = {
        when {
            !inFolder && x.column == XmbColumn.SETTINGS -> com.matflixtv.app.ui.settings.settingsGroups(home = false).getOrNull(x.item)?.let(onSettings)
            !inFolder && x.column == XmbColumn.RECORDINGS -> recordingMenu = recordings.getOrNull(x.item)
            !inFolder && x.column == XmbColumn.SEARCH && x.item == 0 -> { editing = true }
            onVodBar -> { editing = true }
            !inFolder && x.column == XmbColumn.SEARCH -> if (section(x.item - 1).isNotEmpty()) live.xmb = x.open()
            searchHit is ChannelEntity -> onSearchChannel(searchHit)
            searchHit is VodItem -> onOpen(searchHit)
            !inFolder && x.column == XmbColumn.LIVE -> rail.orEmpty().getOrNull(x.item)?.let { live.select(it.entry); live.xmb = x.open() }
            !inFolder -> cats.getOrNull(x.item)?.let { vod.gridCategory.value = it.category; live.xmb = x.open() }
            focusedChannel != null -> guide.onOk(focusedChannel, onFullScreen)
            focusedVod != null -> onOpen(focusedVod)
        }
        Unit
    }

    var screen by remember { mutableStateOf(Size.Zero) }
    val bg = com.matflixtv.app.ui.theme.LocalTheme.current.colors.bg // #86: a colour change re-rasterises the backdrop
    Box(
        Modifier.fillMaxSize().onSizeChanged { screen = Size(it.width.toFloat(), it.height.toFloat()) }
            .drawWithCache { val img = waveBitmap(this, size, bg); onDrawBehind { drawImage(img) } }
            .focusRequester(focus).onFocusChanged { onFocused(it.hasFocus) }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown || editing) return@onPreviewKeyEvent false
                val count = if (inFolder) folderCount else items.size
                when (e.key) {
                    Key.DirectionLeft -> { live.xmb = x.left(columns); true }
                    Key.DirectionRight -> { live.xmb = x.right(columns); true }
                    Key.DirectionUp -> { live.xmb = x.up(count); true }
                    Key.DirectionDown -> { live.xmb = x.down(count); true }
                    // shortcut: a fixed 8-item page (about what the XMB column shows), measure it if users ask.
                    else -> com.matflixtv.app.ui.live.pageKey(e.key)?.let { live.xmb = x.move(it * 8, count); true } ?: false
                }
            }
            // Touch: swipes move as the D-pad, content following the finger (finger left = Right, finger up = Down); a tap is OK.
            .onSwipe { dx, dy ->
                if (editing) return@onSwipe
                val count = if (inFolder) folderCount else items.size
                live.xmb = when { dx < 0 -> x.right(columns); dx > 0 -> x.left(columns); dy < 0 -> x.down(count); else -> x.up(count) }
            }
            .onLongOk { (focusedChannel ?: searchHit as? ChannelEntity)?.let { guide.menu = GuideMenu.Channel(it) } }
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = click)
            .focusable(),
    ) {
        Text((if (use24Hour) CLOCK else CLOCK12).format(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())), fontSize = 13.sp, color = Color.White,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 22.dp, end = 30.dp)
                .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(3.dp)).padding(horizontal = 18.dp, vertical = 4.dp).width(160.dp))

        // Icon row: hidden while a folder is open (its category moves left instead).
        if (!inFolder) columns.forEachIndexed { i, c ->
            val sel = c == x.column
            Column(Modifier.offset(x = COL_X + colW * i, y = ROW_Y - 30.dp).width(110.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(painterResource(ICONS.getValue(c)), null, tint = Color.White.copy(alpha = if (sel) 1f else .55f), modifier = Modifier.size(if (sel) 46.dp else 36.dp))
                if (sel) Text(stringResource(LABELS.getValue(c)), fontSize = 13.sp, color = Color.White, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
            }
        }

        val colX = COL_X + colW * columns.indexOf(x.column).coerceAtLeast(0) + 20.dp
        if (!inFolder) {
            // Items of the selected column; the focused one just under the icon row, earlier ones above it.
            items.forEachIndexed { i, title ->
                val d = i - x.item
                if (d < -2 || d > 6) return@forEachIndexed
                if (editing && x.column == XmbColumn.SEARCH && i == 0) return@forEachIndexed // the field is drawn there instead
                val y = if (d < 0) ROW_Y - 60.dp + ITEM_H * (d + 1) - 30.dp else FOCUS_Y + ITEM_H * d + if (d > 0) 14.dp else 0.dp
                XmbItem(title, d == 0, Modifier.offset(x = colX, y = y).width(500.dp),
                    folderIcon = x.column != XmbColumn.SETTINGS && x.column != XmbColumn.RECORDINGS && !(x.column == XmbColumn.SEARCH && i == 0))
            }
            if (items.isEmpty() && x.column == XmbColumn.RECORDINGS) {
                Text(stringResource(R.string.vod_xmb_no_recordings), fontSize = 15.sp, color = Color.White, modifier = Modifier.offset(x = colX - 200.dp, y = FOCUS_Y))
            }
            if (items.isEmpty() && x.column == XmbColumn.LIVE && rail != null) {
                Text(stringResource(R.string.vod_live_categories_hidden), fontSize = 15.sp,
                    color = Color.White, modifier = Modifier.offset(x = colX, y = FOCUS_Y))
            }
        } else {
            // Folder: the category on the left, its contents listed to the right.
            XmbItem(items.getOrNull(x.folder ?: 0).orEmpty(), true, Modifier.offset(x = 40.dp, y = FOCUS_Y).width(220.dp), folderIcon = true)
            val listX = 290.dp
            if (x.column == XmbColumn.LIVE) {
                channels.forEachIndexed { i, ch ->
                    val d = i - x.folderItem
                    if (d < -3 || d > 6) return@forEachIndexed
                    val y = FOCUS_Y + ITEM_H * d + if (d > 0) 26.dp else 0.dp
                    Row(Modifier.offset(x = listX, y = y).width(250.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(42.dp, 30.dp), contentAlignment = Alignment.Center) {
                            ChannelLogo(ch, logoSource, Modifier.fillMaxSize().padding(2.dp))
                        }
                        Column(Modifier.padding(start = 10.dp).weight(1f)) {
                            XmbText(ch.displayName(strip), d == 0, com.matflixtv.app.ui.LocalTitleScale.current)
                            if (d == 0) {
                                val cur = programmes[ch.id].orEmpty().firstOrNull { it.start <= now && now < it.stop }
                                val meta = listOfNotNull(live.playlistName.collectAsState().value.takeIf { live.settings.collectAsState().value.playlistInGuide },
                                    cur?.let { stringResource(R.string.vod_now_programme, it.title, clockTime(it.start), clockTime(it.stop)) })
                                    .plus(heroBadges(ch.id, previewingId, formats)).joinToString(" · ")
                                if (meta.isNotEmpty()) Text(meta, fontSize = 12.sp, color = Color.White.copy(alpha = .8f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (channels.isEmpty()) Text(stringResource(R.string.vod_no_channels), fontSize = 15.sp, color = Color.White.copy(alpha = .55f), modifier = Modifier.offset(x = listX, y = FOCUS_Y))
                Column(Modifier.align(Alignment.TopEnd).padding(top = 70.dp, end = 30.dp).width(380.dp)) {
                    Preview(live, visible = guide.previewing, screen = screen, edge = PreviewEdge.NONE,
                        modifier = Modifier.size(380.dp, 214.dp).clip(RoundedCornerShape(6.dp)).background(Color(0x40000000)))
                    val cur = focusedChannel?.let { c -> programmes[c.id].orEmpty().firstOrNull { it.start <= now && now < it.stop } }
                    com.matflixtv.app.ui.ScrollingText(cur?.desc.orEmpty(), maxLines = 5, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White, modifier = Modifier.padding(top = 8.dp))
                }
            } else if (x.column == XmbColumn.SEARCH) {
                section((x.folder ?: 1) - 1).forEachIndexed { i, hit ->
                    val d = i - x.folderItem
                    if (d < -3 || d > 6) return@forEachIndexed
                    val title = if (hit is ChannelEntity) listOfNotNull((hit.customNumber ?: hit.number)?.toString()?.takeIf { com.matflixtv.app.ui.LocalShowNumbers.current }, hit.displayName(strip)).joinToString("  ")
                        else (hit as VodItem).displayTitle()
                    XmbItem(title, d == 0, Modifier.offset(x = listX, y = FOCUS_Y + ITEM_H * d + if (d > 0) 14.dp else 0.dp).width(560.dp), folderIcon = false, scale = if (hit is ChannelEntity) com.matflixtv.app.ui.LocalTitleScale.current else com.matflixtv.app.ui.LocalVodTitleScale.current)
                }
            } else {
                val shown = vodMatches ?: grid
                val barD = -x.folderItem
                if (!editing && barD >= -3) XmbItem(if (vodQuery.isEmpty()) stringResource(R.string.vod_search_in, items.getOrNull(x.folder ?: 0).orEmpty()) else stringResource(R.string.vod_xmb_search_query, vodQuery),
                    barD == 0, Modifier.offset(x = listX, y = FOCUS_Y + ITEM_H * barD).width(330.dp), folderIcon = false)
                shown.forEachIndexed { i, v ->
                    val d = i + 1 - x.folderItem
                    if (d < -3 || d > 6) return@forEachIndexed
                    XmbItem(v.displayTitle(), d == 0, Modifier.offset(x = listX, y = FOCUS_Y + ITEM_H * d + if (d > 0) 14.dp else 0.dp).width(330.dp), folderIcon = false, scale = com.matflixtv.app.ui.LocalVodTitleScale.current)
                }
                if (shown.isEmpty()) Text(stringResource(if (vodMatches != null) R.string.vod_no_matches else R.string.vod_nothing_here), fontSize = 15.sp, color = Color.White.copy(alpha = .55f), modifier = Modifier.offset(x = listX, y = FOCUS_Y + ITEM_H + 14.dp))
                focusedVod?.let { v ->
                    Column(Modifier.align(Alignment.TopEnd).padding(top = 70.dp, end = 30.dp).width(300.dp)) {
                        Box(Modifier.size(150.dp, 225.dp).clip(RoundedCornerShape(6.dp)).background(Color(0x26FFFFFF))) {
                            VodPosterImage(v, v.displayTitle(), Modifier.fillMaxSize())
                        }
                        com.matflixtv.app.ui.ScrollingText(details[v.detailKey]?.plot.orEmpty(), maxLines = 6, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
        if (editing) {
            LaunchedEffect(Unit) { withFrameNanos { }; runCatching { field.requestFocus() }; keyboard?.show() }
            val hadFocus = remember { mutableStateOf(false) } // the first report is "not focused", before requestFocus
            fun done() { keyboard?.hide(); editing = false; runCatching { focus.requestFocus() } }
            val vodBar = inFolder && x.column != XmbColumn.SEARCH
            BasicTextField(if (vodBar) vodQuery else query, { if (vodBar) vod.query.value = it else search.query.value = it }, singleLine = true,
                textStyle = TextStyle(fontSize = 19.sp, color = Color.White, shadow = GLOW), cursorBrush = SolidColor(Color.White),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { done() }),
                modifier = Modifier.offset(x = if (vodBar) 290.dp else colX, y = FOCUS_Y).width(if (vodBar) 330.dp else 500.dp).background(Color(0x66000000), RoundedCornerShape(4.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp).focusRequester(field)
                    .onFocusChanged { if (hadFocus.value && !it.isFocused) editing = false; hadFocus.value = it.isFocused }
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.DirectionUp -> { done(); true }
                            Key.DirectionDown -> { done(); live.xmb = live.xmb.down(if (vodBar) folderCount else items.size); true }
                            else -> false
                        }
                    })
        }
        GuideMenus(live, guide)
        recordingMenu?.let { r -> com.matflixtv.app.recording.RecordingMenu(r, all = true, onPlay = onPlayRecording) { recordingMenu = null; runCatching { focus.requestFocus() } } }
    }
}

@Composable
private fun XmbItem(title: String, focused: Boolean, modifier: Modifier, folderIcon: Boolean, scale: Float = 1f) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (folderIcon) Icon(painterResource(R.drawable.ic_cat_folder), null, tint = Color.White.copy(alpha = if (focused) 1f else .55f),
            modifier = Modifier.padding(end = 10.dp).size(if (focused) 26.dp else 20.dp))
        Box(Modifier.weight(1f, fill = false)) { XmbText(title, focused, scale) } // ellipsise inside the row's width
    }
}

/** Focused: larger, bright white with a soft blue glow; others ~55%. */
@Composable
private fun XmbText(text: String, focused: Boolean, ts: Float = 1f) {
    Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = if (focused) TextStyle(fontSize = 19.sp * ts, color = Color.White, shadow = GLOW) else TextStyle(fontSize = 16.sp * ts, color = Color.White.copy(alpha = .55f)))
}
