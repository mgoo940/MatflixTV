package com.matflixtv.app.ui.search

import com.matflixtv.app.ui.OpenOnTap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.data.search.Section
import com.matflixtv.app.ui.ChannelLogo
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.theme.themeBackground
import com.matflixtv.app.ui.vod.Poster
import com.matflixtv.app.ui.vod.VodItem

/**
 * Universal search (search spec): field at the top with the system keyboard open on arrival, then three separate
 * sections — Channels, Movies, Series — each a row. Coming back from full screen or detail refocuses that result.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SearchScreen(
    vm: SearchViewModel, nav: @Composable () -> Unit, onChannel: (ChannelEntity) -> Unit, onOpen: (VodItem) -> Unit,
    /** Retro and Xcube: three side-by-side lists of bars in the theme's colours, no theme background (the frame draws it). */
    lists: Boolean = false,
    /** Xcube: the field is the blade card (Left/Right switch blade). */
    /** Given "is the field being typed in". */
    fieldModifier: (typing: () -> Boolean) -> Modifier = { Modifier },
    /** Headings and empty-state text in lists mode (Retro's pale sky needs its navy). */
    textColor: Color = Color.White,
    /** False where the field is reached by moving onto it (Xcube's blade card): the keyboard waits for OK there. */
    openKeyboard: Boolean = true,
    /** Long OK on a channel opens the guide's channel menu (favourites, categories, …). */
    live: com.matflixtv.app.ui.live.LiveViewModel? = null,
) {
    val colors = LocalTheme.current.colors
    val menus = live?.let { remember(it) { com.matflixtv.app.ui.live.GuideState(it, 0, androidx.compose.foundation.lazy.LazyListState(), false, previews = false) } }
    if (live != null && menus != null) com.matflixtv.app.ui.live.GuideMenus(live, menus)
    fun Modifier.channelMenu(ch: ChannelEntity) = if (menus == null) this else onLongOk { menus.menu = com.matflixtv.app.ui.live.GuideMenu.Channel(ch) }
    val query by vm.query.collectAsState()
    val channelsState by vm.channelsState.collectAsState()
    val movieDisplay by vm.movieDisplay.collectAsState()
    val seriesDisplay by vm.seriesDisplay.collectAsState()
    val guideState by vm.guideState.collectAsState()
    val pastState by vm.pastState.collectAsState()
    val playlistNames by vm.playlistNames.collectAsState()
    val manyVod by vm.manyVod.collectAsState()
    // Over: its catch-up. On now: watch it. Later: the programme menu (Remind me, and Record when recording is on).
    fun openHit(h: com.matflixtv.app.data.search.GuideHit) {
        if (h.p.stop <= System.currentTimeMillis() && live != null) live.playCatchUp(h.ch, h.p)
        else if (h.p.start > System.currentTimeMillis() && menus != null) menus.menu = com.matflixtv.app.ui.live.GuideMenu.Programme(h.ch, h.p)
        else onChannel(h.ch)
    }
    val logos by vm.logoSource.collectAsState()
    val strip by vm.strip.collectAsState()
    val field = remember { FocusRequester() }
    val back = remember { FocusRequester() }
    val firstResult = remember { FocusRequester() } // Down from the field: the first tile, not the one under the field's middle
    val returnTo = remember { vm.returnTo.also { vm.returnTo = null } }
    // The keyboard opens on arrival and on OK only: read-only otherwise, so passing the field with the D-pad doesn't pop it up.
    var editing by remember { mutableStateOf(returnTo == null && openKeyboard) }
    /** #114: each time the keyboard is opened on the box (Back only hides it, so [editing] stays on). */
    var opens by remember { mutableStateOf(0) }
    val hadFocus = remember { mutableStateOf(false) } // onFocusChanged also reports "not focused" once on first layout
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val interaction = remember { MutableInteractionSource() }
    OpenOnTap(interaction) { opens++; if (!editing) { editing = true; keyboard?.show() } }
    LaunchedEffect(Unit) { vm.warm() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        if (returnTo != null && runCatching { back.requestFocus() }.isSuccess) return@LaunchedEffect
        if (!openKeyboard) return@LaunchedEffect
        runCatching { field.requestFocus() }
        opens++ // coming back to Search with an old query opens the keyboard too, cursor at the end
        keyboard?.show()
    }

    val page = if (lists) Modifier.fillMaxSize() else Modifier.fillMaxSize().themeBackground(colors.vodBg).padding(start = 24.dp, end = 24.dp, top = 22.dp)
    val shape = RoundedCornerShape(if (lists) 4.dp else 24.dp)
    Column(page) {
        nav()
        Row(
            fieldModifier { editing }.padding(top = if (lists) 0.dp else 18.dp).fillMaxWidth().glass(shape).clip(shape)
                .background(if (lists) colors.cell else Color(0x1FFFFFFF))
                .border(2.dp, if (hadFocus.value) Color.White else Color.Transparent, shape).padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_tab_search), null, tint = Color.White, modifier = Modifier.size(20.dp))
            Box(Modifier.padding(start = 12.dp).weight(1f)) {
                // Opening the keyboard keeps the last search with the cursor after it, so it can be deleted or added to (user, 18 Dec;
                // replaces #114's empty box, which looked like text stuck before the cursor).
                var tfv by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(query, androidx.compose.ui.text.TextRange(query.length))) }
                LaunchedEffect(query) { if (query != tfv.text) tfv = androidx.compose.ui.text.input.TextFieldValue(query, androidx.compose.ui.text.TextRange(query.length)) }
                LaunchedEffect(editing, opens) { if (editing) tfv = tfv.copy(selection = androidx.compose.ui.text.TextRange(tfv.text.length)) }
                if (tfv.text.isEmpty()) Text(stringResource(R.string.vod_search_hint), fontSize = 18.sp, color = LocalTheme.current.colors.muted)
                BasicTextField(
                    tfv, { v ->
                        tfv = v; vm.query.value = v.text
                    }, singleLine = true, readOnly = !editing, interactionSource = interaction,
                    textStyle = androidx.tv.material3.LocalTextStyle.current.merge(TextStyle(color = Color.White, fontSize = 18.sp)), cursorBrush = SolidColor(Color.White),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    // Done/Search on the keyboard drops focus to the results.
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide(); runCatching { firstResult.requestFocus() } }),
                    modifier = Modifier.fillMaxWidth().focusRequester(field).onFocusChanged { if (hadFocus.value && !it.isFocused) editing = false; hadFocus.value = it.isFocused }.onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.DirectionDown -> { if (runCatching { firstResult.requestFocus() }.isFailure) focus.moveFocus(FocusDirection.Down); true }
                            Key.DirectionUp -> { focus.moveFocus(FocusDirection.Up); true }
                            Key.DirectionCenter, Key.Enter -> { opens++; if (editing) false else { editing = true; keyboard?.show(); true } }
                            else -> false
                        }
                    },
                )
            }
        }
        val hasQuery = com.matflixtv.app.data.search.queryWords(query).isNotEmpty()
        if (!hasQuery) {
            Text(stringResource(R.string.vod_search_prompt), fontSize = 15.sp, color = if (lists) textColor else colors.muted, modifier = Modifier.padding(top = 14.dp))
            return@Column
        }
        // Up out of the top results goes to the field: the wide field's far-off centre made focus search pick the nav tab.
        val resultsGroup = Modifier.focusProperties { exit = { if (it == FocusDirection.Up) field else FocusRequester.Default } }.focusGroup()
        val channelsSection = channelsState?.takeIf { it.query == query }?.data ?: Section(emptyList(), 0)
        val channelsLoading = channelsState == null || channelsState?.query != query || channelsState?.loading == true
        val g = guideState?.takeIf { it.query == query }?.data ?: GuideResults.EMPTY
        val guideLoading = guideState == null || guideState?.query != query || guideState?.loading == true
        val past = pastState?.takeIf { it.query == query && live != null }?.data ?: Section(emptyList(), 0)
        // #222: with more than one playlist in use, each result says which it's from.
        val from: (VodItem) -> String? = if (manyVod) { v -> playlistNames[v.providerId] } else { _ -> null }
        val chFrom: (ChannelEntity) -> String? = if (manyVod) { ch -> playlistNames[ch.providerId] } else { _ -> null }
        val chName = { ch: ChannelEntity -> ch.displayName(strip).let { n -> chFrom(ch)?.let { "$n  ·  $it" } ?: n } }
        val moviesMatchQuery = movieDisplay.query == query
        val seriesMatchQuery = seriesDisplay.query == query
        val moviesSection = if (moviesMatchQuery) movieDisplay.primary else Section(emptyList(), 0)
        val seriesSection = if (seriesMatchQuery) seriesDisplay.primary else Section(emptyList(), 0)
        val moviesLocalLoading = !moviesMatchQuery || movieDisplay.localLoading
        val seriesLocalLoading = !seriesMatchQuery || seriesDisplay.localLoading
        val moviesRemoteLoading = moviesMatchQuery && movieDisplay.merged && movieDisplay.stremioLoading
        val seriesRemoteLoading = seriesMatchQuery && seriesDisplay.merged && seriesDisplay.stremioLoading
        val separateStremio = (moviesMatchQuery && movieDisplay.showSeparateStremio) || (seriesMatchQuery && seriesDisplay.showSeparateStremio)
        val stremioMoviesSection = if (moviesMatchQuery) movieDisplay.stremioSeparate else Section(emptyList(), 0)
        val stremioSeriesSection = if (seriesMatchQuery) seriesDisplay.stremioSeparate else Section(emptyList(), 0)
        val stremioMoviesLoading = moviesMatchQuery && movieDisplay.stremioLoading
        val stremioSeriesLoading = seriesMatchQuery && seriesDisplay.stremioLoading
        val firstSection = listOf(
            0 to channelsSection.items,
            1 to moviesSection.items,
            2 to seriesSection.items,
            6 to (if (separateStremio) stremioMoviesSection.items else emptyList()),
            7 to (if (separateStremio) stremioSeriesSection.items else emptyList()),
            3 to g.today.items,
            4 to g.later.items,
            5 to past.items,
        ).firstOrNull { it.second.isNotEmpty() }?.first ?: -1
        if (lists) Row(resultsGroup.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.weight(1f)) {
                ResultList(
                    title = R.string.vod_search_channels,
                    s = channelsSection,
                    section = 0,
                    returnTo = returnTo,
                    back = back,
                    first = firstResult.takeIf { firstSection == 0 },
                    textColor = textColor,
                    loading = channelsLoading,
                    loadingLabel = R.string.vod_search_searching,
                    itemKey = { _, ch -> ch.id },
                ) { i, ch, m ->
                    ListBar(chName(ch), m.channelMenu(ch), vod = false) { vm.returnTo = 0 to i; onChannel(ch) }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val showStremioMovies = separateStremio && (stremioMoviesLoading || stremioMoviesSection.items.isNotEmpty())
                Column(if (showStremioMovies) Modifier.weight(1f) else Modifier) {
                    ResultList(
                        title = R.string.vod_search_movies,
                        s = moviesSection,
                        section = 1,
                        returnTo = returnTo,
                        back = back,
                        first = firstResult.takeIf { firstSection == 1 },
                        textColor = textColor,
                        loading = moviesLocalLoading || moviesRemoteLoading,
                        loadingLabel = if (moviesLocalLoading) R.string.vod_search_searching else R.string.vod_search_stremio_searching,
                        itemKey = { _, v -> v.id },
                    ) { i, v, m ->
                        val t = com.matflixtv.app.ui.displayTitleOf(v)
                        val name = from(v)?.let { "$t  ·  $it" } ?: t
                        ListBar(name, m, vod = true) { vm.returnTo = 1 to i; onOpen(v) }
                    }
                }
                if (showStremioMovies) Column(Modifier.weight(1f).testTag("search_stremio_movies_row")) {
                    ResultList(
                        title = R.string.vod_search_stremio_movies,
                        s = stremioMoviesSection,
                        section = 6,
                        returnTo = returnTo,
                        back = back,
                        first = firstResult.takeIf { firstSection == 6 },
                        textColor = textColor,
                        loading = stremioMoviesLoading,
                        loadingLabel = R.string.vod_search_stremio_searching,
                        itemKey = { _, v -> v.id },
                    ) { i, v, m ->
                        ListBar(com.matflixtv.app.ui.displayTitleOf(v), m, vod = true) { vm.returnTo = 6 to i; onOpen(v) }
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val showStremioSeries = separateStremio && (stremioSeriesLoading || stremioSeriesSection.items.isNotEmpty())
                Column(if (showStremioSeries) Modifier.weight(1f) else Modifier) {
                    ResultList(
                        title = R.string.vod_search_series,
                        s = seriesSection,
                        section = 2,
                        returnTo = returnTo,
                        back = back,
                        first = firstResult.takeIf { firstSection == 2 },
                        textColor = textColor,
                        loading = seriesLocalLoading || seriesRemoteLoading,
                        loadingLabel = if (seriesLocalLoading) R.string.vod_search_searching else R.string.vod_search_stremio_searching,
                        itemKey = { _, v -> v.id },
                    ) { i, v, m ->
                        val t = com.matflixtv.app.ui.displayTitleOf(v)
                        val name = from(v)?.let { "$t  ·  $it" } ?: t
                        ListBar(name, m, vod = true) { vm.returnTo = 2 to i; onOpen(v) }
                    }
                }
                if (showStremioSeries) Column(Modifier.weight(1f).testTag("search_stremio_series_row")) {
                    ResultList(
                        title = R.string.vod_search_stremio_series,
                        s = stremioSeriesSection,
                        section = 7,
                        returnTo = returnTo,
                        back = back,
                        first = firstResult.takeIf { firstSection == 7 },
                        textColor = textColor,
                        loading = stremioSeriesLoading,
                        loadingLabel = R.string.vod_search_stremio_searching,
                        itemKey = { _, v -> v.id },
                    ) { i, v, m ->
                        ListBar(com.matflixtv.app.ui.displayTitleOf(v), m, vod = true) { vm.returnTo = 7 to i; onOpen(v) }
                    }
                }
            }
            // The guide as a fourth list: today's first, then later ones, then catch-up.
            Column(Modifier.weight(1f)) {
                val all = Section(g.today.items + g.later.items + past.items, g.today.total + g.later.total + past.total)
                ResultList(
                    title = R.string.set_b_group_epg,
                    s = all,
                    section = 3,
                    returnTo = returnTo,
                    back = back,
                    first = firstResult.takeIf { firstSection in 3..5 },
                    textColor = textColor,
                    loading = guideLoading,
                    loadingLabel = R.string.vod_search_searching,
                    itemKey = { i, h -> "${h.ch.id}:${h.p.start}:${h.p.stop}:$i" },
                ) { i, h, m ->
                    ListBar("${hitTime(h)}  ${h.p.title}" + (chFrom(h.ch)?.let { "  ·  $it" } ?: ""), m.channelMenu(h.ch), vod = false) { vm.returnTo = 3 to i; openHit(h) }
                }
            }
        } else Column(resultsGroup.verticalScroll(rememberScrollState()).padding(top = 14.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            ResultRow(
                title = R.string.vod_search_channels,
                none = R.string.vod_search_no_channels,
                s = channelsSection,
                section = 0,
                returnTo = returnTo,
                back = back,
                first = firstResult.takeIf { firstSection == 0 },
                loading = channelsLoading,
                loadingLabel = R.string.vod_search_searching,
                rowTag = "search_channels_row",
                itemKey = { _, ch -> ch.id },
            ) { i, ch, m ->
                ChannelTile(ch, ch.displayName(strip), logos, m.channelMenu(ch), source = chFrom(ch)) { vm.returnTo = 0 to i; onChannel(ch) }
            }
            ResultRow(
                title = R.string.vod_search_movies,
                none = R.string.vod_search_no_movies,
                s = moviesSection,
                section = 1,
                returnTo = returnTo,
                back = back,
                first = firstResult.takeIf { firstSection == 1 },
                loading = moviesLocalLoading || moviesRemoteLoading,
                loadingLabel = if (moviesLocalLoading) R.string.vod_search_searching else R.string.vod_search_stremio_searching,
                rowTag = "search_movies_row",
                itemKey = { _, v -> v.id },
            ) { i, item, m -> Poster(item, m, caption = true, source = from(item), onFocused = {}) { vm.returnTo = 1 to i; onOpen(item) } }
            ResultRow(
                title = R.string.vod_search_series,
                none = R.string.vod_search_no_series,
                s = seriesSection,
                section = 2,
                returnTo = returnTo,
                back = back,
                first = firstResult.takeIf { firstSection == 2 },
                loading = seriesLocalLoading || seriesRemoteLoading,
                loadingLabel = if (seriesLocalLoading) R.string.vod_search_searching else R.string.vod_search_stremio_searching,
                rowTag = "search_series_row",
                itemKey = { _, v -> v.id },
            ) { i, item, m -> Poster(item, m, caption = true, source = from(item), onFocused = {}) { vm.returnTo = 2 to i; onOpen(item) } }
            if (separateStremio) {
                ResultRow(
                    title = R.string.vod_search_stremio_movies,
                    none = R.string.vod_search_no_stremio_movies,
                    s = stremioMoviesSection,
                    section = 6,
                    returnTo = returnTo,
                    back = back,
                    first = firstResult.takeIf { firstSection == 6 },
                    loading = stremioMoviesLoading,
                    loadingLabel = R.string.vod_search_stremio_searching,
                    rowTag = "search_stremio_movies_row",
                    itemKey = { _, v -> v.id },
                ) { i, item, m -> Poster(item, m, caption = true, source = null, onFocused = {}) { vm.returnTo = 6 to i; onOpen(item) } }
                ResultRow(
                    title = R.string.vod_search_stremio_series,
                    none = R.string.vod_search_no_stremio_series,
                    s = stremioSeriesSection,
                    section = 7,
                    returnTo = returnTo,
                    back = back,
                    first = firstResult.takeIf { firstSection == 7 },
                    loading = stremioSeriesLoading,
                    loadingLabel = R.string.vod_search_stremio_searching,
                    rowTag = "search_stremio_series_row",
                    itemKey = { _, v -> v.id },
                ) { i, item, m -> Poster(item, m, caption = true, source = null, onFocused = {}) { vm.returnTo = 7 to i; onOpen(item) } }
            }
            // TV guide: what airs today on one row, later days on the next.
            Text(stringResource(R.string.set_b_group_epg), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = 6.dp))
            ResultRow(
                title = R.string.live_today,
                none = R.string.vod_search_no_programmes,
                s = g.today,
                section = 3,
                returnTo = returnTo,
                back = back,
                first = firstResult.takeIf { firstSection == 3 },
                loading = guideLoading,
                loadingLabel = R.string.vod_search_searching,
                itemKey = { i, h -> "${h.ch.id}:${h.p.start}:${h.p.stop}:$i" },
            ) { i, h, m ->
                ProgrammeTile(h, chName(h.ch), m.channelMenu(h.ch)) { vm.returnTo = 3 to i; openHit(h) }
            }
            ResultRow(
                title = R.string.vod_search_later,
                none = R.string.vod_search_no_programmes,
                s = g.later,
                section = 4,
                returnTo = returnTo,
                back = back,
                first = firstResult.takeIf { firstSection == 4 },
                loading = guideLoading,
                loadingLabel = R.string.vod_search_searching,
                itemKey = { i, h -> "${h.ch.id}:${h.p.start}:${h.p.stop}:$i" },
            ) { i, h, m ->
                ProgrammeTile(h, chName(h.ch), m.channelMenu(h.ch)) { vm.returnTo = 4 to i; openHit(h) }
            }
            if (past.items.isNotEmpty()) ResultRow(
                title = R.string.live_menu_catchup,
                none = R.string.vod_search_no_programmes,
                s = past,
                section = 5,
                returnTo = returnTo,
                back = back,
                first = firstResult.takeIf { firstSection == 5 },
                itemKey = { i, h -> "${h.ch.id}:${h.p.start}:${h.p.stop}:$i" },
            ) { i, h, m ->
                ProgrammeTile(h, chName(h.ch), m.channelMenu(h.ch)) { vm.returnTo = 5 to i; openHit(h) }
            }
        }
    }
}

/** "Channels  12" or "Channels  50 of 312" over a row of tiles; [returnTo] in this section gets [back]. */
@Composable
private fun <T> ResultRow(
    @StringRes title: Int, @StringRes none: Int, s: Section<T>, section: Int, returnTo: Pair<Int, Int>?, back: FocusRequester, first: FocusRequester?,
    loading: Boolean = false, @StringRes loadingLabel: Int = R.string.vod_search_stremio_searching,
    rowTag: String? = null, itemKey: ((Int, T) -> Any)? = null,
    tile: @Composable (Int, T, Modifier) -> Unit,
) {
    val heading = if (loading && s.items.isEmpty()) {
        stringResource(title)
    } else {
        val count = if (s.total > s.items.size) stringResource(R.string.vod_search_count_of, s.items.size, s.total) else "${s.total}"
        stringResource(R.string.vod_search_heading, stringResource(title), count)
    }
    Column(
        modifier = if (rowTag != null) Modifier.testTag(rowTag) else Modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(heading, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            if (loading && s.items.isNotEmpty()) {
                com.matflixtv.app.ui.Spinner(size = 12.dp)
                Text(stringResource(loadingLabel), fontSize = 11.sp, color = LocalTheme.current.colors.muted)
            }
        }
        if (s.items.isEmpty()) {
            if (loading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.matflixtv.app.ui.Spinner(size = 14.dp)
                    Text(stringResource(loadingLabel), fontSize = 13.sp, color = LocalTheme.current.colors.muted)
                }
            } else {
                Text(stringResource(none), fontSize = 13.sp, color = LocalTheme.current.colors.muted)
            }
        } else {
            val start = returnTo?.takeIf { it.first == section }?.second?.coerceIn(0, s.items.size - 1)
            val state = rememberLazyListState(initialFirstVisibleItemIndex = start ?: 0)
            LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(s.items, key = itemKey) { i, item ->
                    val m = if (i == start) Modifier.focusRequester(back) else Modifier
                    tile(i, item, if (i == 0 && first != null) m.focusRequester(first) else m)
                }
            }
        }
    }
}

@Composable
private fun ChannelTile(ch: ChannelEntity, name: String, logos: List<com.matflixtv.app.data.settings.LogoKind>, modifier: Modifier, source: String? = null, onClick: () -> Unit) {
    FocusBox(onClick = onClick, modifier = modifier) { f ->
        Column(
            Modifier.width(168.dp).clip(RoundedCornerShape(10.dp)).background(if (f) Color.White else Color(0x1FFFFFFF))
                .border(2.dp, if (f) Color.White else Color.Transparent, RoundedCornerShape(10.dp)).padding(8.dp),
        ) {
            Box(Modifier.fillMaxWidth().size(width = 152.dp, height = 72.dp).clip(RoundedCornerShape(6.dp)).background(LocalTheme.current.colors.vodCard).padding(6.dp)) {
                ChannelLogo(ch, logos, Modifier.fillMaxSize())
            }
            Text(name, fontSize = 13.sp * com.matflixtv.app.ui.LocalTitleScale.current, fontWeight = FontWeight.Medium, color = if (f) Color.Black else Color.White, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
            // #222: its playlist after the number, when more than one is in use.
            Text(listOfNotNull((ch.customNumber ?: ch.number)?.toString()?.takeIf { com.matflixtv.app.ui.LocalShowNumbers.current }, source).joinToString("  ·  ").ifEmpty { " " }, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (f) Color(0xFF555555) else LocalTheme.current.colors.muted)
        }
    }
}

/** "Now", "21:00" today, else "Sat 22/11 21:00". */
@Composable
private fun hitTime(h: com.matflixtv.app.data.search.GuideHit): String {
    val now = System.currentTimeMillis()
    if (h.p.start <= now && now < h.p.stop) return stringResource(R.string.vod_search_on_now)
    val day = com.matflixtv.app.ui.dayDate(h.p.start).takeIf { it != com.matflixtv.app.ui.dayDate(now) }
    return listOfNotNull(day, com.matflixtv.app.ui.clockTime(h.p.start)).joinToString(" ")
}

/** A guide result: when, the title, the channel, and the episode (number or the description's start). */
@Composable
private fun ProgrammeTile(h: com.matflixtv.app.data.search.GuideHit, channel: String, modifier: Modifier, onClick: () -> Unit) {
    FocusBox(onClick = onClick, modifier = modifier) { f ->
        val muted = if (f) Color(0xFF555555) else LocalTheme.current.colors.muted
        Column(
            Modifier.width(240.dp).clip(RoundedCornerShape(10.dp)).background(if (f) Color.White else Color(0x1FFFFFFF))
                .border(2.dp, if (f) Color.White else Color.Transparent, RoundedCornerShape(10.dp)).padding(10.dp),
        ) {
            Text(hitTime(h), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (f) Color.Black else LocalTheme.current.colors.accent)
            Text(h.p.title, fontSize = 14.sp * com.matflixtv.app.ui.LocalTitleScale.current, fontWeight = FontWeight.Medium, color = if (f) Color.Black else Color.White,
                maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            Text(channel, fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            Text(h.p.episodeNum ?: h.p.desc.orEmpty().lineSequence().firstOrNull().orEmpty(), fontSize = 11.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Retro/Xcube: a section as a vertical list of bars under its count. */
@Composable
private fun <T> ResultList(
    @StringRes title: Int, s: Section<T>, section: Int, returnTo: Pair<Int, Int>?, back: FocusRequester, first: FocusRequester?,
    textColor: Color, loading: Boolean = false, @StringRes loadingLabel: Int = R.string.vod_search_stremio_searching,
    itemKey: ((Int, T) -> Any)? = null, bar: @Composable (Int, T, Modifier) -> Unit,
) {
    val heading = if (loading && s.items.isEmpty()) {
        stringResource(title).uppercase()
    } else {
        val count = if (s.total > s.items.size) stringResource(R.string.vod_search_count_of, s.items.size, s.total) else "${s.total}"
        stringResource(R.string.vod_search_heading, stringResource(title).uppercase(), count)
    }
    Text(heading, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = textColor, modifier = Modifier.padding(bottom = 6.dp))
    if (s.items.isEmpty()) {
        Text(
            stringResource(if (loading) loadingLabel else R.string.vod_search_none_found),
            fontSize = 13.sp,
            color = textColor,
        )
        return
    }
    val start = returnTo?.takeIf { it.first == section }?.second?.coerceIn(0, s.items.size - 1)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = start ?: 0)
    LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        itemsIndexed(s.items, key = itemKey) { i, item ->
            val m = if (i == start) Modifier.focusRequester(back) else Modifier
            bar(i, item, if (i == 0 && first != null) m.focusRequester(first) else m)
        }
    }
}

@Composable
private fun ListBar(title: String, modifier: Modifier, vod: Boolean, onClick: () -> Unit) {
    val colors = LocalTheme.current.colors
    FocusBox(onClick = onClick, modifier = modifier) { f ->
        Text(title, fontSize = 14.sp * (if (vod) com.matflixtv.app.ui.LocalVodTitleScale.current else com.matflixtv.app.ui.LocalTitleScale.current), fontWeight = FontWeight.Bold, color = if (f) colors.onFocus else Color.White, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().background(if (f) colors.focus else colors.cell, RoundedCornerShape(3.dp)).padding(horizontal = 10.dp, vertical = 6.dp))
    }
}
