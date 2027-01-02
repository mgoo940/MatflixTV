package com.matflixtv.app.ui.vod

import com.matflixtv.app.ui.displayTitle

import com.matflixtv.app.ui.live.marquee
import com.matflixtv.app.ui.live.railSide

import com.matflixtv.app.ui.onTouchTap
import com.matflixtv.app.ui.live.railFocusTrap
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.R
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.ui.theme.themeBackground

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.player.nextEpisode
import com.matflixtv.app.player.resumeAt
import com.matflixtv.app.ui.ContextMenu
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.duration
import com.matflixtv.app.ui.live.RailCategory
import com.matflixtv.app.ui.live.SectionRowBox
import com.matflixtv.app.ui.live.otherPlaylistItems
import com.matflixtv.app.ui.live.railTitle
import com.matflixtv.app.ui.live.toggled

private val leftKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { it.type == KeyEventType.KeyDown && it.key == Key.DirectionLeft }

/**
 * Left on a row's first poster: opens the categories. Celestial Q: a tap goes to its menu and a hold opens the categories,
 * as in its guide (user, 15 Dec).
 */
@Composable
private fun rememberRailLeft(openRail: () -> Unit): (androidx.compose.ui.input.key.KeyEvent) -> Boolean {
    val q = com.matflixtv.app.ui.theme.LocalTheme.current.id == com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val held = remember { booleanArrayOf(false) }
    return { e ->
        if (!q) { if (leftKey(e)) { openRail(); true } else false }
        else if (e.key != Key.DirectionLeft) false
        else {
            when {
                e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0 -> held[0] = false
                e.type == KeyEventType.KeyDown -> if (!held[0]) { held[0] = true; openRail() }
                else -> if (!held[0]) focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Left)
            }
            true
        }
    }
}

/** Movies/Series home (mockup 02 screen 1): backdrop + hero for the focused item, rows per category, ← opens the rail. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
/** [twoRows]: Appearance › Movies & Series rows = 2 rows (smaller posters). [onUsePlaylist]: a category of another
 *  playlist was picked in the rail; switch to that playlist. */
fun VodHomeScreen(vm: VodViewModel, nav: @Composable () -> Unit, onOpen: (VodItem) -> Unit, twoRows: Boolean = false,
                  onUsePlaylist: (CategoryEntity) -> Unit = {}) {
    val kind by vm.kind.collectAsState()
    val cats by vm.categories.collectAsState()
    val favs by vm.favourites.collectAsState()
    val gridCat by vm.gridCategory.collectAsState()
    val grid by vm.grid.collectAsState()
    val allOneList by vm.allOneList.collectAsState()
    val focused by vm.focused.collectAsState()
    val details by vm.details.collectAsState()
    val query by vm.query.collectAsState()
    val searchDisplay by vm.searchDisplay.collectAsState()
    val others by vm.otherPlaylists.collectAsState()
    val updating by vm.updating.collectAsState()
    val vodSort by vm.vodSort.collectAsState()
    val randomiseCatalogues by vm.randomisePlaylistCatalogues.collectAsState()
    val quickAccessTiles by vm.quickAccessTiles.collectAsState()
    var railOpen by remember { mutableStateOf(false) }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val firstItem = remember { FocusRequester() }
    val railFocus = remember { FocusRequester() }
    var refocus by remember { mutableStateOf(0) }
    // Rows load asynchronously, so the first poster or shortcut grabs focus itself once it exists (per tab / grid).
    val wantFirst = remember(kind, gridCat?.id) { mutableStateOf(true) }
    var userNavigated by remember(kind, gridCat?.id) { mutableStateOf(false) }
    // Back from a title or a quick-access catalogue grid: restore the exact row/tile and scroll position (#55).
    var back by remember(kind, gridCat?.id) {
        val savedReopen = vm.reopen?.takeIf { it.kind == kind && it.gridId == gridCat?.id }
        val quickReturn = if (savedReopen == null && gridCat == null) {
            vm.quickAccessReturnTile?.takeIf { it.first == kind }?.second?.let { tileType ->
                val idx = vm.quickAccessTiles.value.indexOfFirst { it.type == tileType }
                if (idx >= 0) VodViewModel.Reopen(kind, null, QUICK_ACCESS_ROW_KEY, idx, 0, 0) else null
            }
        } else null
        mutableStateOf(savedReopen ?: quickReturn)
    }
    // Fresh per tab / category (grid ↔ rows starts at the top, as before); only Back from a title restores a position.
    val rowsState = remember(kind, gridCat?.id) { androidx.compose.foundation.lazy.LazyListState(back?.listIndex ?: 0, back?.listOffset ?: 0) }
    val gridState = remember(kind, gridCat?.id) { androidx.compose.foundation.lazy.grid.LazyGridState(back?.listIndex ?: 0, back?.listOffset ?: 0) }
    fun opened(row: Any?, index: Int, rows: Boolean) {
        vm.reopen = if (rows) VodViewModel.Reopen(kind, null, row, index, rowsState.firstVisibleItemIndex, rowsState.firstVisibleItemScrollOffset)
            else VodViewModel.Reopen(kind, gridCat?.id, null, index, gridState.firstVisibleItemIndex, gridState.firstVisibleItemScrollOffset)
    }

    LaunchedEffect(focused?.detailKey) { val f = focused ?: return@LaunchedEffect; delay(500); vm.loadDetail(f) }
    // Celestial Q: its column shows the categories; closing them with Left/Back goes to its menu.
    val qCats = com.matflixtv.app.ui.celestialq.LocalQCategories.current
    var toMenu by remember { mutableStateOf(false) }
    LaunchedEffect(qCats?.openRail) { if (qCats?.openRail == true) { qCats.openRail = false; railOpen = true } }
    LaunchedEffect(refocus, railOpen, gridCat?.id, kind) {
        // A few frames: in Celestial Q the list (or the menu again) is drawn by the column, a frame or two later.
        for (i in 0 until 5) {
            withFrameNanos { }
            if (runCatching { if (railOpen) railFocus.requestFocus() else if (toMenu && qCats != null) qCats.menuFocus.requestFocus() else firstItem.requestFocus() }.isSuccess) break
        }
        toMenu = false
    }
    // Ensure quick-access shortcuts remain visible at the very top with initial focus if they resolve
    // a frame after entry, while never overriding intentional user navigation or Back restoration.
    LaunchedEffect(kind, gridCat?.id, quickAccessTiles.isNotEmpty()) {
        if (gridCat == null && back == null && !userNavigated && !railOpen && query.isEmpty() && quickAccessTiles.isNotEmpty()) {
            rowsState.scrollToItem(0)
            for (attempt in 0 until 5) {
                withFrameNanos { }
                if (userNavigated || railOpen) break
                if (runCatching { firstItem.requestFocus() }.isSuccess) {
                    wantFirst.value = false
                    break
                }
            }
        }
    }
    // Rows can move while away (Continue watching appears after playing), so the opened row is found by its key.
    LaunchedEffect(back, quickAccessTiles.isNotEmpty()) {
        val b = back?.takeIf { it.row != null && wantFirst.value } ?: return@LaunchedEffect
        val keys = buildList<Any> {
            if (quickAccessTiles.isNotEmpty()) add(QUICK_ACCESS_ROW_KEY)
            if (favs.isNotEmpty()) add("fav")
            cats.forEach { add(it.category.id) }
            others.forEach { o -> o.categories.forEach { add("o${it.first.id}") } }
        }
        val at = keys.indexOf(b.row)
        if (at < 0) { back = null; vm.reopen = null; vm.quickAccessReturnTile = null; withFrameNanos { }; runCatching { firstItem.requestFocus() } } else rowsState.scrollToItem(at)
    }
    val claim: @Composable () -> Unit = {
        LaunchedEffect(Unit) { if (wantFirst.value) { withFrameNanos { }; runCatching { firstItem.requestFocus(); wantFirst.value = false; vm.reopen = null; if (gridCat == null) vm.quickAccessReturnTile = null } } }
    }

    val continueItems by vm.continueWatching.collectAsState()
    var cwMenu by remember { mutableStateOf<Pair<Int, VodItem>?>(null) }
    var cwNotice by remember { mutableStateOf<String?>(null) }
    var pendingCwFocusIndex by remember { mutableStateOf<Int?>(null) }
    var pendingCwRemovedId by remember { mutableStateOf<Long?>(null) }
    var pendingCwEmptyRefocus by remember { mutableStateOf(false) }
    val cwRemovalFocus = remember { FocusRequester() }
    LaunchedEffect(pendingCwFocusIndex, pendingCwEmptyRefocus, pendingCwRemovedId, continueItems, grid, gridCat?.id, cwMenu) {
        val removedId = pendingCwRemovedId ?: return@LaunchedEffect
        if (cwMenu != null) return@LaunchedEffect
        val activeList = if (gridCat?.id == VodViewModel.CONTINUE_ID) grid else continueItems
        if (activeList.any { it.id == removedId }) return@LaunchedEffect
        if (pendingCwEmptyRefocus) {
            pendingCwEmptyRefocus = false
            pendingCwFocusIndex = null
            pendingCwRemovedId = null
            refocus++
            return@LaunchedEffect
        }
        val targetIdx = pendingCwFocusIndex
        if (targetIdx != null) {
            for (attempt in 0 until 5) {
                withFrameNanos { }
                if (runCatching { cwRemovalFocus.requestFocus() }.isSuccess) break
            }
        }
        pendingCwFocusIndex = null
        pendingCwRemovedId = null
    }

    val focusedBackdrop = focused?.let { details[it.detailKey]?.backdrop?.takeIf { b -> b.isNotBlank() } }
    val focusedPoster = rememberPreferredPoster(focused, enabled = focusedBackdrop == null)
    Box(Modifier.fillMaxSize().themeBackground(LocalTheme.current.colors.vodBg)) {
        Backdrop(
            url = focusedBackdrop ?: focusedPoster,
            fallbackUrl = focused?.poster,
            markBetterPostersFailure = focusedBackdrop == null && focusedPoster != null && focusedPoster != focused?.poster,
        )
        // In-category search sits cleanly below the measured top navigation bar; it searches what the rows/grid show.
        LaunchedEffect(kind) { vm.warmSearch(); vm.refreshResume() }
        val openRail = { railOpen = true }
        val railLeft = rememberRailLeft(openRail)
        val rowToTop = with(androidx.compose.ui.platform.LocalDensity.current) { remember { rowToTop(6.dp.toPx()) } }
        VodHomeLayout(
            nav = nav,
            searchBar = {
                com.matflixtv.app.ui.search.SearchBar(
                    query, { vm.setQuery(it) },
                    stringResource(R.string.vod_search_in, gridCat?.name ?: stringResource(if (kind == Kind.MOVIE) R.string.vod_all_movies else R.string.vod_all_series)),
                    Modifier.width(410.dp).testTag("vod_search_bar"),
                    // Right opens the category rail (#44): nothing to the bar's right takes focus, so Right went nowhere.
                    onSide = { if (it > 0) railOpen = true else focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Left) },
                )
            },
            categoryStatus = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (updating) {
                        com.matflixtv.app.ui.Spinner(size = 14.dp)
                        Text(stringResource(if (kind == Kind.MOVIE) R.string.vod_updating_movies else R.string.vod_updating_series), fontSize = 11.sp, color = Color.White,
                            modifier = Modifier.padding(start = 6.dp, end = 16.dp))
                    }
                    Text(stringResource(R.string.vod_category), fontSize = 11.sp, color = LocalTheme.current.colors.muted)
                    Text(stringResource(R.string.vod_category_pill, gridCat?.name ?: stringResource(if (kind == Kind.MOVIE) R.string.vod_all_movies else R.string.vod_all_series)), fontSize = 11.sp, color = Color.White,
                        fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 4.dp).onTouchTap { railOpen = true }.clip(RoundedCornerShape(10.dp))
                            .background(Color(0x1AFFFFFF)).padding(horizontal = 8.dp, vertical = 3.dp))
                }
            },
            hero = { focused?.let { Hero(it, details[it.detailKey], Modifier.width(410.dp)) } },
        ) {
            val display = searchDisplay
            if (display != null) {
                val found = display.primary
                val separateStremio = display.stremioSeparate
                val showSeparateStremio = !display.merged && display.stremioActive
                val showMergedLoading = display.merged && display.stremioActive && display.stremioLoading
                if (display.localLoading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(top = 6.dp).testTag("vod_local_searching"),
                    ) {
                        com.matflixtv.app.ui.Spinner(size = 14.dp)
                        Text(
                            stringResource(R.string.vod_search_searching),
                            fontSize = 14.sp,
                            color = LocalTheme.current.colors.muted,
                        )
                    }
                } else if (found.isEmpty() && !showSeparateStremio && !showMergedLoading) {
                    Text(stringResource(R.string.vod_no_matches), fontSize = 15.sp, color = LocalTheme.current.colors.muted)
                } else {
                    val searchGridState = remember(kind, gridCat?.id, display.query) {
                        androidx.compose.foundation.lazy.grid.LazyGridState()
                    }
                    LaunchedEffect(searchGridState, display.hasMoreLocal, display.loadingMore, found.size) {
                        if (!display.hasMoreLocal || display.loadingMore) return@LaunchedEffect
                        androidx.compose.runtime.snapshotFlow {
                            searchGridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                        }.collect { lastVisible ->
                            if (found.isNotEmpty() && lastVisible >= (found.size - 14).coerceAtLeast(0)) {
                                vm.loadMoreSearchResults()
                            }
                        }
                    }
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowToTop) {
                        LazyVerticalGrid(
                            GridCells.Fixed(7),
                            state = searchGridState,
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 8.dp, top = 6.dp, end = 42.dp, bottom = 20.dp),
                            modifier = Modifier.fillMaxSize().offset(x = (-8).dp).testTag("vod_search_results_grid"),
                        ) {
                            if (showMergedLoading) {
                                item(key = "stremio_merged_loading", span = { GridItemSpan(maxLineSpan) }) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(bottom = 2.dp).testTag("vod_stremio_searching"),
                                    ) {
                                        com.matflixtv.app.ui.Spinner(size = 13.dp)
                                        Text(stringResource(R.string.vod_search_stremio_searching), fontSize = 12.sp, color = LocalTheme.current.colors.muted)
                                    }
                                }
                            }
                            if (showSeparateStremio && found.isNotEmpty()) {
                                item(key = "iptv_header", span = { GridItemSpan(maxLineSpan) }) {
                                    Text(
                                        stringResource(if (kind == Kind.MOVIE) R.string.vod_search_movies else R.string.vod_search_series),
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                        modifier = Modifier.padding(bottom = 2.dp),
                                    )
                                }
                            }
                            // Back from detail refocuses the opened match (the screen's first-item focus lands here).
                            val home = found.indexOfFirst { it.id == focused?.id }.coerceAtLeast(0)
                            itemsIndexed(found, key = { _, it -> "p_${it.id}" }) { i, item ->
                                Poster(
                                    item,
                                    Modifier.then(if (i == home) Modifier.focusRequester(firstItem) else Modifier).onPreviewKeyEvent { i % 7 == 0 && railLeft(it) },
                                    onFocused = {
                                        vm.focused.value = item
                                        if (display.hasMoreLocal && !display.loadingMore && i >= (found.size - 14).coerceAtLeast(0)) {
                                            vm.loadMoreSearchResults()
                                        }
                                    },
                                    onClick = { onOpen(item) },
                                )
                            }
                            if (display.loadingMore) {
                                item(key = "vod_loading_more", span = { GridItemSpan(maxLineSpan) }) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(top = 4.dp).testTag("vod_search_loading_more"),
                                    ) {
                                        com.matflixtv.app.ui.Spinner(size = 13.dp)
                                        Text(stringResource(R.string.vod_search_loading_more), fontSize = 12.sp, color = LocalTheme.current.colors.muted)
                                    }
                                }
                            }
                            if (showSeparateStremio) {
                                item(key = "stremio_header", span = { GridItemSpan(maxLineSpan) }) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier
                                            .padding(top = if (found.isNotEmpty()) 10.dp else 0.dp, bottom = 2.dp)
                                            .testTag(if (kind == Kind.MOVIE) "vod_stremio_movies_section" else "vod_stremio_series_section"),
                                    ) {
                                        Text(
                                            stringResource(if (kind == Kind.MOVIE) R.string.vod_search_stremio_movies else R.string.vod_search_stremio_series),
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color.White,
                                        )
                                        if (display.stremioLoading) {
                                            com.matflixtv.app.ui.Spinner(size = 13.dp)
                                            Text(stringResource(R.string.vod_search_stremio_searching), fontSize = 12.sp, color = LocalTheme.current.colors.muted)
                                        }
                                    }
                                }
                                if (separateStremio.isEmpty() && !display.stremioLoading) {
                                    item(key = "stremio_empty", span = { GridItemSpan(maxLineSpan) }) {
                                        Text(
                                            stringResource(if (kind == Kind.MOVIE) R.string.vod_search_no_stremio_movies else R.string.vod_search_no_stremio_series),
                                            fontSize = 13.sp,
                                            color = LocalTheme.current.colors.muted,
                                        )
                                    }
                                } else {
                                    val stremioHome = if (found.isEmpty()) separateStremio.indexOfFirst { it.id == focused?.id }.coerceAtLeast(0) else -1
                                    itemsIndexed(separateStremio, key = { _, it -> "s_${it.id}" }) { i, item ->
                                        Poster(
                                            item,
                                            Modifier.then(if (i == stremioHome) Modifier.focusRequester(firstItem) else Modifier).onPreviewKeyEvent { i % 7 == 0 && railLeft(it) },
                                            onFocused = { vm.focused.value = item },
                                            onClick = { onOpen(item) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (gridCat != null || allOneList) Column {
                // The category's name, styled like a row title, stays above the grid while it scrolls.
                Text(gridCat?.name ?: stringResource(if (kind == Kind.MOVIE) R.string.vod_all_movies else R.string.vod_all_series), fontSize = 14.sp, lineHeight = 18.sp,
                    maxLines = 1, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.height(ROW_TITLE))
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowToTop) { LazyVerticalGrid(GridCells.Fixed(7), verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 8.dp, top = 6.dp, end = 42.dp, bottom = 20.dp),
                    state = gridState, modifier = Modifier.fillMaxSize().offset(x = (-8).dp)) {
                    val home = back?.index?.takeIf { it < grid.size } ?: 0
                    val isContinueGrid = gridCat?.id == VodViewModel.CONTINUE_ID
                    itemsIndexed(grid, key = { _, it -> it.id }) { i, item ->
                        if (i == home) claim()
                        Poster(
                            item,
                            Modifier
                                .then(if (i == home) Modifier.focusRequester(firstItem) else Modifier)
                                .then(if (isContinueGrid && i == pendingCwFocusIndex) Modifier.focusRequester(cwRemovalFocus) else Modifier)
                                .then(if (isContinueGrid) Modifier.onLongOk { cwMenu = i to item } else Modifier)
                                .onPreviewKeyEvent { i % 7 == 0 && railLeft(it) },
                            onFocused = { vm.focused.value = item },
                            onClick = { opened(null, i, rows = false); onOpen(item) },
                        )
                    }
                } }
            } else {
                // The focused row scrolls to the top, whole: the TV pivot left the row above half showing under the hero.
                // Bottom padding lets the last row reach the top too. Rows keep the TV scroll sideways ([sideways]).
                val sideways = androidx.compose.foundation.gestures.LocalBringIntoViewSpec.current
                val poster = if (twoRows) 90.dp else 165.dp
                val gap = if (twoRows) 8.dp else 18.dp
                val density = androidx.compose.ui.platform.LocalDensity.current
                val rowSpec = remember(density) { with(density) { rowToTop((ROW_TITLE + 12.dp).toPx()) } }
                BoxWithConstraints(
                    Modifier
                        .fillMaxSize()
                        .onPreviewKeyEvent { e ->
                            if (e.type == KeyEventType.KeyDown && (
                                    e.key == Key.DirectionDown ||
                                        e.key == Key.DirectionUp ||
                                        e.key == Key.DirectionLeft ||
                                        e.key == Key.DirectionRight ||
                                        e.key == Key.DirectionCenter ||
                                        e.key == Key.Enter
                                )
                            ) {
                                userNavigated = true
                            }
                            false
                        },
                ) { androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides rowSpec) {
                LazyColumn(Modifier.fillMaxSize(), state = rowsState, contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    bottom = (maxHeight - rowHeight(poster, gap)).coerceAtLeast(0.dp))) {
                    if (quickAccessTiles.isNotEmpty()) item(key = QUICK_ACCESS_ROW_KEY) {
                        QuickAccessCatalogRow(
                            tiles = quickAccessTiles,
                            focus = firstItem.takeIf { back == null },
                            back = back?.takeIf { it.row == QUICK_ACCESS_ROW_KEY }?.index?.let { it to firstItem },
                            sideways = sideways,
                            railLeft = railLeft,
                            claim = claim,
                            onFocused = { vm.focused.value = null },
                            onSelect = { idx, tile ->
                                opened(QUICK_ACCESS_ROW_KEY, idx, rows = true)
                                vm.openQuickAccess(tile)
                            },
                        )
                    }
                    if (favs.isNotEmpty()) item(key = "fav") {
                        PosterRow(stringResource(R.string.vod_favourites_row), favs, firstItem.takeIf { back == null && quickAccessTiles.isEmpty() }, vm, onOpen, openRail, claim, poster = poster, gap = gap, sideways = sideways,
                            back = back?.takeIf { it.row == "fav" }?.index?.let { it to firstItem }, onOpened = { opened("fav", it, rows = true) })
                    }
                    itemsIndexed(cats, key = { _, c -> c.category.id }) { i, rc ->
                        val cont = rc.category.id == VodViewModel.CONTINUE_ID
                        val items by if (cont) vm.continueWatching.collectAsState()
                            else produceState<List<VodItem>?>(null, rc.category.kind, rc.category.id, rc.count, updating, vodSort, randomiseCatalogues) {
                                value = vm.inCategory(rc.category.kind, rc.category.id, ROW_SHOWN + 1)
                            }
                        val rows by vm.progress.collectAsState()
                        PosterRow(rc.category.name.ifEmpty { stringResource(R.string.vod_uncategorised) }, items, firstItem.takeIf { back == null && quickAccessTiles.isEmpty() && i == 0 && favs.isEmpty() }, vm, onOpen, openRail, claim,
                            progress = { if (cont) progressFraction(it, rows) else null }, poster = poster, gap = gap, sideways = sideways,
                            back = back?.takeIf { it.row == rc.category.id }?.index?.let { it to firstItem }, onOpened = { opened(rc.category.id, it, rows = true) },
                            onMore = { vm.quickAccessReturnTile = null; vm.gridCategory.value = rc.category },
                            onLongClick = if (cont) { idx, item -> cwMenu = idx to item } else null,
                            removalFocus = if (cont) pendingCwFocusIndex?.let { it to cwRemovalFocus } else null)
                    }
                    // All covers every playlist in use: the other playlists' categories follow, "Plex (Home) › Films".
                    others.forEach { o ->
                        items(o.categories, key = { "o${it.first.id}" }) { (cat, count) ->
                            val items by produceState<List<VodItem>?>(null, cat.kind, cat.id, count, updating, vodSort, randomiseCatalogues) {
                                value = vm.inCategory(cat.kind, cat.id, ROW_SHOWN + 1)
                            }
                            PosterRow("${o.provider.railTitle()} › ${cat.name.ifEmpty { stringResource(R.string.vod_uncategorised) }}", items, firstItem.takeIf { back == null && quickAccessTiles.isEmpty() && favs.isEmpty() && cats.isEmpty() && o === others.first() && cat == o.categories.first().first },
                                vm, onOpen, openRail, claim, poster = poster, gap = gap, sideways = sideways,
                                back = back?.takeIf { it.row == "o${cat.id}" }?.index?.let { it to firstItem }, onOpened = { opened("o${cat.id}", it, rows = true) },
                                onMore = { vm.quickAccessReturnTile = null; if (vm.openOther(cat)) onUsePlaylist(cat) })
                        }
                    }
                } } }
            }
        }
        val removeCwLabel = stringResource(R.string.vod_menu_remove_continue_watching)
        val removedCwNotice = stringResource(R.string.vod_removed_continue_watching)
        cwMenu?.let { (idx, item) ->
            ContextMenu(
                title = item.displayTitle(),
                items = listOf(
                    removeCwLabel to {
                        val inGrid = gridCat?.id == VodViewModel.CONTINUE_ID
                        val remainingCount = if (inGrid) {
                            (grid.size - 1).coerceAtLeast(0)
                        } else {
                            minOf((continueItems.size - 1).coerceAtLeast(0), ROW_SHOWN)
                        }
                        val nextIdx = com.matflixtv.app.ui.resolveFocusIndexAfterRemoval(remainingCount, idx)
                        pendingCwRemovedId = item.id
                        if (nextIdx != null) {
                            pendingCwFocusIndex = nextIdx
                            pendingCwEmptyRefocus = false
                        } else {
                            pendingCwFocusIndex = null
                            pendingCwEmptyRefocus = true
                            if (inGrid) vm.gridCategory.value = null
                            back = null
                            vm.reopen = null
                        }
                        if (focused?.id == item.id) vm.focused.value = null
                        vm.removeFromContinueWatching(item)
                        cwNotice = removedCwNotice
                        cwMenu = null
                    },
                ),
            ) { cwMenu = null }
        }
        cwNotice?.let { notice ->
            LaunchedEffect(notice) {
                delay(2_200)
                if (cwNotice == notice) cwNotice = null
            }
            androidx.compose.ui.window.Popup(alignment = Alignment.BottomCenter) {
                com.matflixtv.app.ui.InfoBar(notice, Modifier.padding(bottom = 40.dp))
            }
        }
        var catMenu by remember { mutableStateOf<CategoryEntity?>(null) }
        var renaming by remember { mutableStateOf<CategoryEntity?>(null) }
        val parentalOn by vm.parentalOn.collectAsState()
        catMenu?.let { cat -> com.matflixtv.app.ui.ContextMenu(cat.name, listOfNotNull(
            stringResource(R.string.live_menu_rename) to { renaming = cat; catMenu = null },
            if (!parentalOn) null else
                stringResource(if (cat.parentalLock) R.string.live_menu_parental_off else R.string.live_menu_parental_on) to { vm.setParentalLock(cat, !cat.parentalLock); catMenu = null })) { catMenu = null } }
        renaming?.let { cat -> com.matflixtv.app.ui.TextPrompt(stringResource(R.string.set_a_rename_title, cat.name), cat.name, stringResource(R.string.live_menu_rename_hint),
            onSave = { vm.renameCategory(cat, it); renaming = null }) { renaming = null } }
        val expanded by vm.expandedPlaylists.collectAsState()
        val activeTitle = vm.activeProvider.collectAsState().value?.railTitle()
        val rail = @Composable { inColumn: Boolean ->
            VodRail(cats, gridCat?.id, railFocus, onLongPress = { c -> catMenu = c },
                onPick = { vm.gridCategory.value = it; railOpen = false },
                // Celestial Q: Left/Back fold the list back into the menu, as in its guide.
                onClose = { if (inColumn) toMenu = true; railOpen = false; refocus++ },
                others = others, expanded = expanded,
                onToggle = { id -> vm.expandedPlaylists.value = vm.expandedPlaylists.value.toggled(id) },
                onPickOther = { cat -> if (vm.openOther(cat)) onUsePlaylist(cat); railOpen = false },
                activeTitle = activeTitle, inColumn = inColumn)
        }
        if (qCats != null) {
            val heading = stringResource(if (kind == com.matflixtv.app.data.model.Kind.SERIES) R.string.live_tab_series else R.string.live_tab_movies)
            androidx.compose.runtime.SideEffect {
                qCats.content = if (railOpen) { _ -> rail(true) } else null
                qCats.heading = heading
                qCats.onClose = { toMenu = true; railOpen = false; refocus++ }
            }
            androidx.compose.runtime.DisposableEffect(qCats) { onDispose { qCats.content = null } }
        } else if (railOpen) rail(false)
    }
}

/**
 * Structured vertical layout for Movies and Series screens. Placing [nav], [searchBar]/[categoryStatus],
 * [hero], and [content] in a [Column] guarantees the search bar always sits below the measured top
 * navigation bar with clean spacing across all themes, resolutions, focus states, and font scales.
 */
@Composable
internal fun VodHomeLayout(
    nav: @Composable () -> Unit,
    searchBar: @Composable () -> Unit,
    categoryStatus: @Composable () -> Unit,
    hero: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().padding(start = 24.dp, top = 22.dp).testTag("vod_top_nav")) {
            nav()
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 50.dp, end = 50.dp, top = 12.dp)
                .testTag("vod_search_row"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            searchBar()
            categoryStatus()
        }
        Box(Modifier.fillMaxWidth().padding(start = 50.dp, top = 10.dp).height(140.dp).testTag("vod_hero_slot")) {
            hero()
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(start = 50.dp, top = 10.dp).testTag("vod_content_area")) {
            content()
        }
    }
}

private const val PLACEHOLDERS = 6

/** Poster grids put the focused row at the top, whole; Android TV's default pivot left half a row above it. [padPx]: room for the focus scale. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun rowToTop(padPx: Float) = object : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = offset - padPx
}

private val ROW_TITLE = 18.dp
/** Title + gap + the LazyRow's 6dp focus padding top and bottom + poster with its 3dp frame + [gap] below. */
private fun rowHeight(poster: androidx.compose.ui.unit.Dp, gap: androidx.compose.ui.unit.Dp) = ROW_TITLE + 6.dp + 12.dp + poster + 6.dp + gap

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PosterRow(title: String, items: List<VodItem>?, focus: FocusRequester?, vm: VodViewModel, onOpen: (VodItem) -> Unit, openRail: () -> Unit, claim: @Composable () -> Unit,
                      progress: (VodItem) -> Float? = { null }, poster: androidx.compose.ui.unit.Dp = 165.dp, gap: androidx.compose.ui.unit.Dp = 18.dp,
                      sideways: androidx.compose.foundation.gestures.BringIntoViewSpec,
                      back: Pair<Int, FocusRequester>? = null, onOpened: (Int) -> Unit = {}, onMore: (() -> Unit)? = null,
                      onLongClick: ((Int, VodItem) -> Unit)? = null, removalFocus: Pair<Int, FocusRequester>? = null) {
    val railLeft = rememberRailLeft(openRail)
    // [back]: the poster opened before (#55) takes the screen's first focus, with the row scrolled to it.
    val target = (back?.first ?: 0).let { if (items != null) it.coerceAtMost(items.lastIndex.coerceAtLeast(0)) else it }
    val req = back?.second ?: focus
    val rowState = androidx.compose.foundation.lazy.rememberLazyListState(target)
    // A row still loading has only placeholders: scroll to the opened poster once its titles are in.
    if (back != null) LaunchedEffect(items != null) { if (items != null) rowState.scrollToItem(target) }
    Column(Modifier.padding(bottom = gap)) {
        // Fixed line height: the column's scroll-to-top offset counts on it ([ROW_TITLE]).
        Text(title, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 1, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.height(ROW_TITLE))
        Spacer(Modifier.height(6.dp))
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides sideways) {
        // Padding leaves room for the focused poster's 1.06× scale and outline, which a LazyRow would clip.
        LazyRow(horizontalArrangement = Arrangement.spacedBy(11.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 8.dp, end = 50.dp, top = 6.dp, bottom = 6.dp),
            state = rowState, modifier = Modifier.padding(start = 0.dp).offset(x = (-8).dp)) {
            // While loading (null) the row shows focusable placeholders: an empty row has nothing to focus, so a fast
            // Down made the focus search lay out every remaining row in one key event (ANR). Keyed by position so the
            // placeholder that has focus becomes the real poster in the same slot and keeps it.
            itemsIndexed((if (onMore != null) items?.take(ROW_SHOWN) else items) ?: List(PLACEHOLDERS) { null }, key = { i, _ -> i }) { i, item ->
                if (i == target && req != null) claim()
                Poster(
                    item,
                    Modifier
                        .then(if (i == target && req != null) Modifier.focusRequester(req) else Modifier)
                        .then(if (removalFocus != null && i == removalFocus.first) Modifier.focusRequester(removalFocus.second) else Modifier)
                        .then(if (onLongClick != null && item != null) Modifier.onLongOk { onLongClick(i, item) } else Modifier)
                        .onPreviewKeyEvent { i == 0 && railLeft(it) },
                    progress = item?.let(progress),
                    height = poster,
                    onFocused = { item?.let { vm.focused.value = it } },
                    onClick = { item?.let { onOpened(i); onOpen(it) } },
                )
            }
            // User, 21 Dec: a row stops at six posters and a See More card opens the whole category (less to lay out per row).
            if (onMore != null && items != null && items.size > ROW_SHOWN) item(key = "more") { SeeMore(poster, onMore) }
        }
        }
    }
}

/** Posters a row shows before its See More card. */
private const val ROW_SHOWN = 6

/** The see-through card after a row's sixth poster: an arrow and See More, the size of a poster. */
@Composable
private fun SeeMore(height: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val width = height * 2 / 3
    FocusBox(onClick = onClick) { f -> Column(Modifier.width(width + 6.dp)) {
        Box(Modifier.graphicsLayer { val s = if (f) 1.06f else 1f; scaleX = s; scaleY = s }
            .border(2.dp, if (f) Color.White else Color.White.copy(alpha = .3f), RoundedCornerShape(8.dp)).padding(3.dp)
            .size(width, height).clip(RoundedCornerShape(6.dp)).background(Color.White.copy(alpha = if (f) .16f else .06f)),
            contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("→", fontSize = 30.sp, color = Color.White)
                Text(stringResource(R.string.vod_see_more), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            }
        }
    } }
}

/** [item] null = a placeholder card while its row loads. */
@Composable
/** [progress] 0–1 draws a watched-so-far bar along the bottom. */
fun Poster(item: VodItem?, modifier: Modifier = Modifier, caption: Boolean = false, progress: Float? = null, source: String? = null,
           height: androidx.compose.ui.unit.Dp = 165.dp, onFocused: () -> Unit, onClick: () -> Unit) {
    val width = height * 2 / 3
    FocusBox(onClick = onClick, onFocused = onFocused, modifier = modifier) { f -> Column(Modifier.width(width + 6.dp)) {
        // A placeholder that already has focus becomes this item without a focus change: report it now.
        if (f && item != null) LaunchedEffect(item.detailKey) { onFocused() }
        Box(
            Modifier.graphicsLayer { val s = if (f) 1.06f else 1f; scaleX = s; scaleY = s }
                .border(2.dp, if (f) Color.White else Color.Transparent, RoundedCornerShape(8.dp)).padding(3.dp)
                .size(width, height).clip(RoundedCornerShape(6.dp)).background(LocalTheme.current.colors.vodCard),
            contentAlignment = Alignment.BottomStart,
        ) {
            if (item != null) {
                val shownTitle = item.displayTitle()
                Text(shownTitle, fontSize = 11.sp * com.matflixtv.app.ui.LocalVodTitleScale.current, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 3, modifier = Modifier.padding(7.dp))
                VodPosterImage(item, shownTitle, Modifier.fillMaxSize())
                // User, 21 Dec: the TMDB score as a small tag in the top-right corner (Plex posters can carry a 4K badge top left).
                com.matflixtv.app.ui.LocalTmdbKey.current?.let { key ->
                    val ratings = (androidx.compose.ui.platform.LocalContext.current.applicationContext as com.matflixtv.app.IptvApp).container.tmdb
                    val score by produceState<Double?>(null, item.detailKey, key) { value = ratings.score(key, item.kind == Kind.SERIES, item.name, item.year) }
                    score?.let { Text(androidx.compose.ui.text.buildAnnotatedString {
                            pushStyle(androidx.compose.ui.text.SpanStyle(color = Color(0xFFFFC107))); append("★ "); pop(); append("TMDB ${"%.1f".format(it)}")
                        }, fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1,
                        modifier = Modifier.align(Alignment.TopEnd).background(Color(0xCC000000), RoundedCornerShape(bottomStart = 6.dp)).padding(horizontal = 5.dp, vertical = 1.dp)) }
                }
                if (progress != null) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0x66FFFFFF))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(LocalTheme.current.colors.accent))
                }
            }
        }
        if (caption && item != null) Text(item.displayTitle(), fontSize = 12.sp * com.matflixtv.app.ui.LocalVodTitleScale.current, lineHeight = 15.sp * com.matflixtv.app.ui.LocalVodTitleScale.current, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 3.dp, top = 6.dp))
        if (caption && source != null) Text(source, fontSize = 11.sp * com.matflixtv.app.ui.LocalVodTitleScale.current, color = LocalTheme.current.colors.muted, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(start = 3.dp, top = 2.dp)) // #222: its playlist
    } }
}

@Composable
fun Backdrop(url: String?, fallbackUrl: String? = null, markBetterPostersFailure: Boolean = false) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        Box(Modifier.size(700.dp, 410.dp)) {
            VodArtImage(
                primaryUrl = url,
                fallbackUrl = fallbackUrl,
                markBetterPostersFailure = markBetterPostersFailure,
                modifier = Modifier.fillMaxSize(),
            )
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(0f to LocalTheme.current.colors.vodBg, .22f to LocalTheme.current.colors.vodBg.copy(alpha = .85f), .6f to LocalTheme.current.colors.vodBg.copy(alpha = .2f), 1f to Color.Transparent)))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.45f to Color.Transparent, .75f to LocalTheme.current.colors.vodBg.copy(alpha = .6f), 1f to LocalTheme.current.colors.vodBg)))
        }
    }
}

@Composable
private fun Meta(item: VodItem, d: VodDetail?, extra: String? = null, resolution: String? = null, tmdb: Double? = null, modifier: Modifier = Modifier) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = modifier.padding(top = 11.dp)) {
        item.year?.let { Text(it.toString(), fontSize = 12.sp, color = Color(0xFFDDDDDD)) }
        extra?.let { Text(it, fontSize = 12.sp, color = Color(0xFFDDDDDD)) }
        resolution?.let { Text(it, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
            modifier = Modifier.border(1.dp, Color(0xB3FFFFFF), RoundedCornerShape(3.dp)).padding(horizontal = 4.dp, vertical = 1.dp)) }
        d?.durationSecs?.takeIf { it > 0 }?.let { Text(duration(it * 1000L), fontSize = 12.sp, color = Color(0xFFDDDDDD)) }
        item.rating?.takeIf { it > 0 }?.let { Text("★ ${"%.1f".format(it)}", fontSize = 12.sp, color = LocalTheme.current.colors.accent) }
        tmdb?.let { Text("TMDB ${"%.1f".format(it)}", fontSize = 12.sp, color = LocalTheme.current.colors.accent) }
        d?.genre?.let { com.matflixtv.app.ui.ScrollingLine(it.replace(", ", " · "), fontSize = 12.sp, color = Color(0xFFDDDDDD), modifier = Modifier.weight(1f, fill = false)) }
    }
}

private val HERO_WIDE = 560.dp

@Composable
private fun Hero(item: VodItem, d: VodDetail?, modifier: Modifier, extra: String? = null, resolution: String? = null, tmdb: Double? = null) {
    // User, 21 Dec: the title and the genres run wider than the plot, on one line, and scroll when longer still.
    val wide = Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(HERO_WIDE)
    Column(modifier) {
        com.matflixtv.app.ui.ScrollingLine(item.displayTitle(), fontSize = 40.sp * com.matflixtv.app.ui.LocalVodTitleScale.current, lineHeight = 42.sp * com.matflixtv.app.ui.LocalVodTitleScale.current,
            fontWeight = FontWeight.ExtraBold, color = Color.White, modifier = wide)
        Meta(item, d, extra, resolution, tmdb, wide)
        d?.plot?.let {
            // User, 21 Dec: a long plot scrolls, as Live TV's description does.
            com.matflixtv.app.ui.ScrollingText(it, maxLines = 3, fontSize = 12.5.sp, lineHeight = 18.sp, color = Color(0xFFD6D6D6), modifier = Modifier.padding(top = 10.dp))
        }
    }
}

/**
 * All and Continue watching (every playlist's) on top; then this playlist as a section header ([activeTitle], OK opens
 * or closes it) with its categories under it, then the other playlists' sections.
 */
@Composable
private fun VodRail(cats: List<RailCategory>, selectedId: Long?, focus: FocusRequester, onLongPress: (CategoryEntity) -> Unit, onPick: (CategoryEntity?) -> Unit, onClose: () -> Unit,
                    others: List<com.matflixtv.app.data.repo.OtherPlaylist>, expanded: Set<Long>, onToggle: (Long) -> Unit, onPickOther: (CategoryEntity) -> Unit,
                    activeTitle: String?, /** Celestial Q: in its left column, under the column's own heading. */ inColumn: Boolean = false) {
    var open by remember { mutableStateOf(true) }
    val (lead, own) = (listOf<RailCategory?>(null) + cats).partition { it == null || it.category.id < 0 } // Continue watching, Recently added, Trending, genres
    fun key(rc: RailCategory?) = "v${rc?.category?.id ?: -1L}"
    val shownOwn = if (open || activeTitle == null) own else emptyList()
    // Hold Up/Down jumps by section: the top rows, this playlist, then each other playlist, as on the Live rail.
    val keys = remember(cats, others, expanded, open, activeTitle) {
        lead.map(::key) + listOfNotNull(activeTitle?.let { "pa" }) + shownOwn.map(::key) + com.matflixtv.app.ui.live.otherPlaylistKeys(others, expanded)
    }
    val starts = remember(keys) { keys.indices.filter { it == 0 || keys[it].startsWith("p") } }
    val selectedKey = "v${selectedId ?: -1L}".takeIf { it in keys } ?: "v-1"
    val state = rememberLazyListState(keys.indexOf(selectedKey).coerceAtLeast(0))
    // Celestial Q's column: hold Right jumps down as well (as the guide's list there).
    val both = inColumn && com.matflixtv.app.ui.LocalRailHoldJump.current
    val railKeys = com.matflixtv.app.ui.live.rememberRailKeys(state, keys, starts, both)
    val sides = com.matflixtv.app.ui.LocalRailHoldSides.current || both
    Column(
        Modifier.fillMaxHeight().width(if (inColumn) com.matflixtv.app.ui.celestialq.QCOL - 22.dp else 260.dp).railFocusTrap(trapUp = !inColumn)
            .then(if (inColumn) Modifier else Modifier.shadow(30.dp).background(Color(0xF515171D)).padding(horizontal = 20.dp, vertical = 35.dp))
            .onPreviewKeyEvent { e -> if (railKeys.onKey(e)) true else if (e.type == KeyEventType.KeyDown && e.key == Key.Back || e.railSide(Key.DirectionLeft, sides)) { onClose(); true } else false },
    ) {
        railKeys.Anchor()
        if (!inColumn) Text(stringResource(R.string.vod_categories_header), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = LocalTheme.current.colors.muted, letterSpacing = 2.sp, modifier = Modifier.padding(bottom = 12.dp))
        if (others.isNotEmpty() && com.matflixtv.app.ui.LocalRailHoldJump.current && com.matflixtv.app.ui.LocalRailHoldSides.current && com.matflixtv.app.ui.LocalShowNavHints.current) Text(stringResource(R.string.live_rail_jump_hint_sides), fontSize = 11.sp, color = LocalTheme.current.colors.muted, modifier = Modifier.padding(bottom = 8.dp))
        @Composable
        fun CatRow(rc: RailCategory?, nested: Boolean) {
            val rowKey = key(rc)
            // Right picks, as on the Live rail; unhandled it moved focus behind the rail and left the rail open.
            FocusBox(onClick = { onPick(rc?.category) }, modifier = (if (rowKey == selectedKey) Modifier.focusRequester(focus) else Modifier).then(railKeys.track(rowKey))
                .then(rc?.category?.takeIf { it.id >= 0 }?.let { c -> Modifier.onLongOk { onLongPress(c) } } ?: Modifier)
                .onPreviewKeyEvent { e -> if (e.railSide(Key.DirectionRight, sides)) { onPick(rc?.category); true } else false }) { f ->
                val active = f || railKeys.scrollingKey == rowKey
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)).background(if (active) Color.White else Color.Transparent)
                    .padding(start = if (nested) 25.dp else 11.dp, end = 11.dp, top = 8.dp, bottom = 8.dp)) {
                    val fg = if (active) Color.Black else Color.White
                    Text(rc?.category?.name?.ifEmpty { stringResource(R.string.vod_uncategorised) } ?: stringResource(R.string.vod_all), fontSize = 14.sp, color = fg, maxLines = 1,
                        overflow = if (f) TextOverflow.Clip else TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).then(if (f) Modifier.marquee(3) else Modifier)) // bounded, as the Live rail (#36)
                    rc?.takeIf { com.matflixtv.app.ui.LocalShowCategoryCounts.current }?.let { Text(it.count.toString(), fontSize = 11.sp, color = if (active) fg else LocalTheme.current.colors.muted) }
                }
            }
        }
        LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(lead, key = ::key) { CatRow(it, nested = false) }
            if (activeTitle != null) item(key = "pa") {
                Box(railKeys.track("pa")) { SectionRowBox(activeTitle, if (open) "⌃" else "⌄", true, false, { open = !open }, Color.White, Color.Black, highlighted = railKeys.scrollingKey == "pa") }
            }
            items(shownOwn, key = ::key) { CatRow(it, nested = activeTitle != null) }
            otherPlaylistItems(others, expanded, onToggle, onPickOther, railKeys::track, railKeys.scrollingKey) { title, trailing, header, nested, highlighted, onClick ->
                SectionRowBox(title, trailing, header, nested, onClick, Color.White, Color.Black, highlighted = highlighted)
            }
        }
    }
}

/** Play / Resume is one button whose label changes: swapping it for another once the details load drops its focus onto Favourite. */
@Composable
internal fun PlayButtons(label: String, focus: FocusRequester, onFromStart: (() -> Unit)?, onPlay: () -> Unit) {
    Btn(label, Modifier.focusRequester(focus), onPlay)
    if (onFromStart != null) Btn(stringResource(R.string.vod_btn_from_start), onClick = onFromStart)
}

@Composable
internal fun Btn(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FocusBox(onClick = onClick, modifier = modifier) { f ->
        Text(
            text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (f) Color.Black else Color.White,
            modifier = Modifier.graphicsLayer { val s = if (f) 1.05f else 1f; scaleX = s; scaleY = s }
                .clip(RoundedCornerShape(6.dp)).background(if (f) Color.White else Color(0x1FFFFFFF))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** Movie detail (mockup 02 screen 3) and series detail with season tabs and episode cards (screen 2). */
@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
fun VodDetailScreen(
    vm: VodViewModel,
    navItem: VodItem,
    onPlay: (url: String, title: String, episode: String, startMs: Long, sourceProviderId: Long?, sourceItem: VodItem?) -> Unit,
    onOpen: (VodItem) -> Unit,
    onOpenPerson: (com.matflixtv.app.data.addons.TmdbPerson) -> Unit = {},
    onBeforePlayTrailer: () -> Unit = {},
    onReconnectStremio: ((Long) -> Unit)? = null,
) {
    val mergeSearch by vm.mergeSearch.collectAsState()
    val resolvedBrowseMap by vm.resolvedBrowseGroups.collectAsState()
    val item = if (mergeSearch) resolvedBrowseMap[navItem.detailKey]?.primary ?: navItem else navItem
    val details by vm.details.collectAsState()
    val detailLoadStates by vm.detailLoadStates.collectAsState()
    val episodeSourcesMap by vm.episodeSources.collectAsState()
    val unifiedVersion by vm.unifiedSourceVersion.collectAsState()
    val sourceInvalidationVersion by vm.sourceInvalidationVersion.collectAsState()
    val favs by vm.favourites.collectAsState()
    val rows by vm.progress.collectAsState()
    val resolvedIds by vm.resolvedIds.collectAsState()
    val creditsMap by vm.credits.collectAsState()
    val recsMap by vm.recommendations.collectAsState()
    val effectiveId = resolvedIds[item.detailKey] ?: item.id
    val d = details[item.detailKey]
    val people = creditsMap[item.detailKey]?.people.orEmpty()
    val tmdbRecs = recsMap[item.detailKey].orEmpty()
    val shownTitle = item.displayTitle()
    val removeTitlePrefixes = com.matflixtv.app.ui.LocalRemoveVodTitlePrefixes.current
    val matflixProviderIds = com.matflixtv.app.ui.LocalMatflixProviderIds.current
    val context = androidx.compose.ui.platform.LocalContext.current
    fun episodeTitle(ep: Episode) = context.getString(R.string.vod_episode_title, shownTitle, ep.season, ep.number)
    fun cleanTitleFor(target: VodItem, fallback: String): String =
        com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
            raw = target.name,
            removePrefixes = removeTitlePrefixes,
            removeQualityPrefixes = target.providerId in matflixProviderIds,
        ).ifBlank { fallback }
    val play = remember { FocusRequester() }
    val trailerBtnFocus = remember { FocusRequester() }
    var stremioStreamJob by remember(navItem.detailKey) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var pendingPlayJob by remember(navItem.detailKey) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var checkingQualities by remember(navItem.detailKey) { mutableStateOf(false) }
    var checkingLabelRes by remember(navItem.detailKey) { mutableStateOf(R.string.vod_quality_checking) }
    var playbackNotice by remember(navItem.detailKey) { mutableStateOf<PlaybackNotice?>(null) }
    androidx.activity.compose.BackHandler(enabled = checkingQualities) {
        pendingPlayJob?.cancel()
        pendingPlayJob = null
        checkingQualities = false
    }
    androidx.compose.runtime.DisposableEffect(navItem.detailKey) {
        onDispose {
            pendingPlayJob?.cancel()
            pendingPlayJob = null
            checkingQualities = false
            stremioStreamJob?.cancel()
            stremioStreamJob = null
            vm.cancelStremioBrowseResolution()
            vm.cancelLocalVariantResolution()
        }
    }
    LaunchedEffect(navItem.detailKey) {
        withFrameNanos { }
        runCatching { play.requestFocus() }
    }
    LaunchedEffect(navItem.detailKey, mergeSearch) {
        pendingPlayJob?.cancel()
        pendingPlayJob = null
        checkingQualities = false
        playbackNotice = null
        stremioStreamJob?.cancel()
        vm.dismissStremioPlaybackError()
        val matched = if (mergeSearch && vm.isStremioCatalogItem(navItem)) {
            vm.resolveStremioBrowseItem(navItem)
        } else {
            null
        }
        val effective = matched?.primary ?: navItem
        // Start primary episode/detail loading immediately so it runs concurrently with variant lookup.
        vm.loadDetail(effective)
        if (!vm.isStremioCatalogItem(effective)) {
            vm.resolveLocalQualityVariants(
                item = effective,
                stremioOriginKey = navItem.detailKey.takeIf { matched != null && it != effective.detailKey },
            )
        }
        vm.loadDetail(effective)
        vm.loadTmdb(effective)
        vm.loadExtras(effective)
    }
    // Reload clean detail if unified merged series details were evicted on settings/provider invalidation.
    LaunchedEffect(item.detailKey, unifiedVersion) { vm.loadDetail(item) }
    var trailer by remember(item.detailKey) { mutableStateOf<com.matflixtv.app.data.addons.TrailerTarget?>(null) }
    var activeTrailer by remember(item.detailKey) { mutableStateOf<com.matflixtv.app.data.addons.TrailerTarget?>(null) }
    var restoreTrailerFocus by remember(item.detailKey) { mutableStateOf(false) }
    LaunchedEffect(item.detailKey, d?.trailer, d?.trailerFromStremio, unifiedVersion) {
        trailer = vm.resolveTrailer(item, d)
    }
    LaunchedEffect(restoreTrailerFocus, activeTrailer) {
        if (restoreTrailerFocus && activeTrailer == null) {
            withFrameNanos { }
            runCatching { trailerBtnFocus.requestFocus() }
            restoreTrailerFocus = false
        }
    }
    val tmdb = vm.tmdb.collectAsState().value[item.detailKey]
    // #41 Stremio + unified Choose Source menu & playback quality selector; dismissed only on genuine structural invalidation.
    var sources by remember(navItem.detailKey) { mutableStateOf<SourcePick?>(null) }
    var qualityPick by remember(navItem.detailKey) { mutableStateOf<QualityPick?>(null) }
    var lastSourceInvalidation by remember(navItem.detailKey) { mutableStateOf(sourceInvalidationVersion) }
    LaunchedEffect(sourceInvalidationVersion) {
        if (sourceInvalidationVersion == lastSourceInvalidation) return@LaunchedEffect
        lastSourceInvalidation = sourceInvalidationVersion
        pendingPlayJob?.cancel()
        pendingPlayJob = null
        checkingQualities = false
        sources = null
        qualityPick = null
        playbackNotice = null
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun startPlay(
        url: String,
        title: String,
        episode: String,
        startMs: Long,
        sourceProviderId: Long?,
        sourceItem: VodItem?,
    ) {
        if (!url.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)) {
            stremioStreamJob?.cancel()
            stremioStreamJob = null
        }
        onPlay(url, title, episode, startMs, sourceProviderId, sourceItem)
    }
    fun showPlaybackUnavailable(
        reason: com.matflixtv.app.data.search.PlaybackUnavailableReason,
        isSeries: Boolean,
        onRetry: () -> Unit,
    ) {
        val messageRes = when {
            reason == com.matflixtv.app.data.search.PlaybackUnavailableReason.EPISODES_UNAVAILABLE ->
                R.string.vod_playback_episodes_load_failed
            isSeries -> R.string.vod_playback_episode_no_stream
            else -> R.string.vod_playback_no_stream
        }
        playbackNotice = PlaybackNotice(
            title = context.getString(R.string.vod_playback_unavailable_title),
            message = context.getString(messageRes),
            onRetry = onRetry,
        )
    }
    fun launchQualityAwarePlay(
        labelRes: Int = R.string.vod_quality_checking,
        block: suspend () -> Unit,
    ) {
        if (pendingPlayJob?.isActive == true) return
        playbackNotice = null
        checkingLabelRes = labelRes
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val self = coroutineContext[kotlinx.coroutines.Job]
            val indicatorJob = launch {
                delay(150L)
                if (pendingPlayJob === self) checkingQualities = true
            }
            try {
                block()
            } finally {
                indicatorJob.cancel()
                if (pendingPlayJob === self) {
                    checkingQualities = false
                    pendingPlayJob = null
                }
            }
        }
        pendingPlayJob = job
        job.start()
    }
    fun playMovieWithQuality(title: String, startMs: Long, providerIdFilter: Long? = null) {
        launchQualityAwarePlay(labelRes = R.string.vod_quality_checking) {
            val resolvedItem = vm.awaitMovieQualityDiscovery(navItem, item)
            val resolvedTitle = cleanTitleFor(resolvedItem, title)
            val (options, preferredIdx) = vm.movieQualityOptions(resolvedItem, providerIdFilter = providerIdFilter)
            when (
                val decision = com.matflixtv.app.data.search.resolveMoviePlayDecision(
                    resolvedItem = resolvedItem,
                    qualityOptions = options,
                    preferredIndex = preferredIdx,
                    group = vm.unifiedGroupFor(resolvedItem),
                    providerIdFilter = providerIdFilter,
                )
            ) {
                is com.matflixtv.app.data.search.PlaybackActionDecision.ShowQualitySelector -> {
                    qualityPick = QualityPick(
                        title = resolvedTitle,
                        episode = "",
                        startMs = startMs,
                        options = decision.options,
                        preferredIndex = decision.preferredIndex,
                        subtitle = resolvedTitle,
                    )
                }
                is com.matflixtv.app.data.search.PlaybackActionDecision.PlayDirect -> {
                    startPlay(decision.url, resolvedTitle, "", startMs, decision.sourceProviderId, decision.sourceItem)
                }
                is com.matflixtv.app.data.search.PlaybackActionDecision.Unavailable -> {
                    showPlaybackUnavailable(decision.reason, isSeries = false) {
                        playMovieWithQuality(title, startMs, providerIdFilter)
                    }
                }
            }
        }
    }
    fun executeEpisodePlay(
        resolvedItem: VodItem,
        targetEp: Episode?,
        startMs: Long,
        providerIdFilter: Long?,
        retryAction: () -> Unit,
    ) {
        if (targetEp == null) {
            showPlaybackUnavailable(
                reason = com.matflixtv.app.data.search.PlaybackUnavailableReason.EPISODES_UNAVAILABLE,
                isSeries = true,
                onRetry = retryAction,
            )
            return
        }
        val resolvedTitle = context.getString(
            R.string.vod_episode_title,
            cleanTitleFor(resolvedItem, shownTitle),
            targetEp.season,
            targetEp.number,
        )
        val (options, preferredIdx) = vm.episodeQualityOptions(resolvedItem, targetEp, providerIdFilter = providerIdFilter)
        val epSrc = vm.episodeSources.value[resolvedItem.detailKey]?.get(targetEp.season to targetEp.number)
        when (
            val decision = com.matflixtv.app.data.search.resolveEpisodePlayDecision(
                episode = targetEp,
                qualityOptions = options,
                preferredIndex = preferredIdx,
                episodeSources = epSrc,
                fallbackSourceItem = resolvedItem,
                providerIdFilter = providerIdFilter,
            )
        ) {
            is com.matflixtv.app.data.search.PlaybackActionDecision.ShowQualitySelector -> {
                qualityPick = QualityPick(
                    title = resolvedTitle,
                    episode = targetEp.remoteId,
                    startMs = startMs,
                    options = decision.options,
                    preferredIndex = decision.preferredIndex,
                    subtitle = context.getString(R.string.vod_season_episode, targetEp.season, targetEp.number),
                )
            }
            is com.matflixtv.app.data.search.PlaybackActionDecision.PlayDirect -> {
                startPlay(decision.url, resolvedTitle, decision.episodeRemoteId, startMs, decision.sourceProviderId, decision.sourceItem)
            }
            is com.matflixtv.app.data.search.PlaybackActionDecision.Unavailable -> {
                showPlaybackUnavailable(decision.reason, isSeries = true, onRetry = retryAction)
            }
        }
    }
    fun playEpisodeWithQuality(ep: Episode, title: String, startMs: Long, providerIdFilter: Long? = null) {
        launchQualityAwarePlay(labelRes = R.string.vod_quality_checking) {
            val resolvedItem = vm.awaitEpisodeQualityDiscovery(navItem, item)
            val canonicalEp = vm.details.value[resolvedItem.detailKey]
                ?.episodes
                ?.firstOrNull { it.season == ep.season && it.number == ep.number }
                ?: ep
            executeEpisodePlay(
                resolvedItem = resolvedItem,
                targetEp = canonicalEp,
                startMs = startMs,
                providerIdFilter = providerIdFilter,
                retryAction = { playEpisodeWithQuality(ep, title, startMs, providerIdFilter) },
            )
        }
    }
    fun playPrimarySeriesEpisode(forceFromStart: Boolean = false) {
        launchQualityAwarePlay(labelRes = R.string.vod_loading_episodes) {
            val resolvedItem = vm.awaitEpisodeQualityDiscovery(navItem, item, forceRetryDetail = true)
            val loadedEps = vm.details.value[resolvedItem.detailKey]?.episodes.orEmpty()
            val resolvedEffectiveId = vm.resolvedIds.value[resolvedItem.detailKey] ?: resolvedItem.id
            val currentSeriesRows = vm.progress.value.filter { it.kind == resolvedItem.kind && it.itemId == resolvedEffectiveId }
            val resolvedNext = nextEpisode(loadedEps, currentSeriesRows)
            val targetEp = resolvedNext?.episode ?: loadedEps.firstOrNull()
            val startMs = if (!forceFromStart && resolvedNext != null && resolvedNext.resume) resolvedNext.startMs else 0L
            executeEpisodePlay(
                resolvedItem = resolvedItem,
                targetEp = targetEp,
                startMs = startMs,
                providerIdFilter = null,
                retryAction = { playPrimarySeriesEpisode(forceFromStart = forceFromStart) },
            )
        }
    }
    fun openStremioStreams(
        url: String,
        title: String,
        episode: String,
        startMs: Long,
        sourceProviderId: Long?,
        sourceItem: VodItem?,
        menuTitle: String? = null,
    ) {
        stremioStreamJob?.cancel()
        val requestGen = vm.currentPlayGen()
        stremioStreamJob = scope.launch {
            when (val result = vm.sourceChoicesResult(url, item, sourceProviderId)) {
                is com.matflixtv.app.data.source.StremioStreamResult.Success -> {
                    if (vm.currentPlayGen() != requestGen) return@launch
                    val links = result.streams
                    if (links.isEmpty()) {
                        vm.reportStremioPlaybackError(
                            StremioPlaybackError(
                                reason = com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS,
                                providerId = sourceProviderId ?: sourceItem?.providerId ?: item.providerId,
                                url = url,
                                item = item,
                                episode = episode,
                                startMs = startMs,
                                external = null,
                                sourceProviderId = sourceProviderId,
                                sourceItem = sourceItem,
                                hasOtherSources = vm.hasUnifiedSourcesForMovie(item) ||
                                    (episode.isNotEmpty() && d?.episodes?.firstOrNull { it.remoteId == episode }?.let { vm.hasUnifiedSourcesForEpisode(item, it) } == true),
                            ),
                            expectedPlayGen = requestGen,
                        )
                    } else {
                        sources = SourcePick(
                            title = title,
                            episode = episode,
                            startMs = startMs,
                            options = links.map { (label, link) ->
                                VodViewModel.UnifiedPlayOption(
                                    label = context.getString(R.string.vod_source_stremio_stream, label),
                                    url = link,
                                    sourceProviderId = sourceProviderId ?: sourceItem?.providerId ?: item.providerId,
                                    isStremioBrowser = false,
                                    sourceItem = sourceItem ?: item,
                                )
                            },
                            menuTitle = menuTitle,
                        )
                    }
                }
                is com.matflixtv.app.data.source.StremioStreamResult.Failure -> {
                    vm.reportStremioPlaybackError(
                        StremioPlaybackError(
                            reason = result.reason,
                            providerId = sourceProviderId ?: sourceItem?.providerId ?: item.providerId,
                            url = url,
                            item = item,
                            episode = episode,
                            startMs = startMs,
                            external = null,
                            sourceProviderId = sourceProviderId,
                            sourceItem = sourceItem,
                            hasOtherSources = vm.hasUnifiedSourcesForMovie(item) ||
                                (episode.isNotEmpty() && d?.episodes?.firstOrNull { it.remoteId == episode }?.let { vm.hasUnifiedSourcesForEpisode(item, it) } == true),
                        ),
                        expectedPlayGen = requestGen,
                    )
                }
            }
        }
    }
    fun chooseMovieSource(title: String, startMs: Long) {
        launchQualityAwarePlay(labelRes = R.string.vod_source_loading) {
            val resolvedItem = vm.awaitMovieQualityDiscovery(navItem, item)
            val resolvedTitle = cleanTitleFor(resolvedItem, title)
            val unified = vm.unifiedMovieOptions(resolvedItem)
            val (qualityOpts, preferredIdx) = vm.movieQualityOptions(resolvedItem)
            when (
                val decision = com.matflixtv.app.data.search.resolveMovieChooseSourceDecision(
                    resolvedItem = resolvedItem,
                    unifiedOptions = unified,
                    qualityOptions = qualityOpts,
                    preferredIndex = preferredIdx,
                    group = vm.unifiedGroupFor(resolvedItem),
                )
            ) {
                is com.matflixtv.app.data.search.ChooseSourceDecision.ShowSourceMenu -> {
                    sources = SourcePick(resolvedTitle, "", startMs, decision.options)
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.ShowQualitySelector -> {
                    qualityPick = QualityPick(
                        title = resolvedTitle,
                        episode = "",
                        startMs = startMs,
                        options = decision.options,
                        preferredIndex = decision.preferredIndex,
                        subtitle = resolvedTitle,
                    )
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.OpenStremioStreams -> {
                    openStremioStreams(decision.url, resolvedTitle, "", startMs, decision.sourceProviderId, decision.sourceItem)
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.PlayDirect -> {
                    startPlay(decision.url, resolvedTitle, "", startMs, decision.sourceProviderId, decision.sourceItem)
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.Unavailable -> {
                    showPlaybackUnavailable(decision.reason, isSeries = false) {
                        chooseMovieSource(title, startMs)
                    }
                }
            }
        }
    }
    fun chooseEpisodeSource(ep: Episode, title: String, startMs: Long) {
        launchQualityAwarePlay(labelRes = R.string.vod_source_loading) {
            val resolvedItem = vm.awaitEpisodeQualityDiscovery(navItem, item)
            val canonicalEp = vm.details.value[resolvedItem.detailKey]
                ?.episodes
                ?.firstOrNull { it.season == ep.season && it.number == ep.number }
                ?: ep
            val resolvedTitle = context.getString(
                R.string.vod_episode_title,
                cleanTitleFor(resolvedItem, shownTitle),
                canonicalEp.season,
                canonicalEp.number,
            )
            val epMenuTitle = context.getString(R.string.vod_choose_source_episode_title, canonicalEp.season, canonicalEp.number)
            val unified = vm.unifiedEpisodeOptions(resolvedItem, canonicalEp)
            val (qualityOpts, preferredIdx) = vm.episodeQualityOptions(resolvedItem, canonicalEp)
            val epSrc = vm.episodeSources.value[resolvedItem.detailKey]?.get(canonicalEp.season to canonicalEp.number)
            when (
                val decision = com.matflixtv.app.data.search.resolveEpisodeChooseSourceDecision(
                    episode = canonicalEp,
                    unifiedOptions = unified,
                    qualityOptions = qualityOpts,
                    preferredIndex = preferredIdx,
                    episodeSources = epSrc,
                    fallbackSourceItem = resolvedItem,
                )
            ) {
                is com.matflixtv.app.data.search.ChooseSourceDecision.ShowSourceMenu -> {
                    sources = SourcePick(
                        title = resolvedTitle,
                        episode = canonicalEp.remoteId,
                        startMs = startMs,
                        options = decision.options,
                        menuTitle = epMenuTitle,
                        season = canonicalEp.season,
                        number = canonicalEp.number,
                    )
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.ShowQualitySelector -> {
                    qualityPick = QualityPick(
                        title = resolvedTitle,
                        episode = canonicalEp.remoteId,
                        startMs = startMs,
                        options = decision.options,
                        preferredIndex = decision.preferredIndex,
                        subtitle = context.getString(R.string.vod_season_episode, canonicalEp.season, canonicalEp.number),
                    )
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.OpenStremioStreams -> {
                    openStremioStreams(
                        url = decision.url,
                        title = resolvedTitle,
                        episode = canonicalEp.remoteId,
                        startMs = startMs,
                        sourceProviderId = decision.sourceProviderId,
                        sourceItem = decision.sourceItem,
                        menuTitle = epMenuTitle,
                    )
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.PlayDirect -> {
                    startPlay(decision.url, resolvedTitle, decision.episodeRemoteId, startMs, decision.sourceProviderId, decision.sourceItem)
                }
                is com.matflixtv.app.data.search.ChooseSourceDecision.Unavailable -> {
                    showPlaybackUnavailable(decision.reason, isSeries = true) {
                        chooseEpisodeSource(ep, title, startMs)
                    }
                }
            }
        }
    }
    val stremio = item.streamUrl?.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY) == true || item.kind == Kind.SERIES && d?.episodes?.firstOrNull()?.streamUrl?.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY) == true
    val hasUnifiedMovieSources = remember(item.detailKey, unifiedVersion) { item.kind == Kind.MOVIE && vm.hasUnifiedSourcesForMovie(item) }
    val fav = favs.any { it.id == effectiveId }
    vm.learnedHeights.collectAsState().value // recompose when a height is learned
    val resolution = (d?.height ?: vm.learnedHeight(item))?.let { com.matflixtv.app.player.resolutionLabel(it) }

    val detailBackdrop = d?.backdrop?.takeIf { it.isNotBlank() }
    val detailPoster = rememberPreferredPoster(item, enabled = detailBackdrop == null)
    Box(Modifier.fillMaxSize().themeBackground(LocalTheme.current.colors.vodBg)) {
        Backdrop(
            url = detailBackdrop ?: detailPoster,
            fallbackUrl = item.poster,
            markBetterPostersFailure = detailBackdrop == null && detailPoster != null && detailPoster != item.poster,
        )
        if (item.kind == Kind.MOVIE) {
            val categoryFallback by produceState(emptyList<VodItem>(), item.kind, item.categoryId) {
                value = item.categoryId?.let { catId -> vm.inCategory(item.kind, catId).filter { it.id != item.id } }.orEmpty()
            }
            val moreLikeThis = tmdbRecs.ifEmpty { categoryFallback }
            LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 55.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(26.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "movie_hero") {
                    Column(Modifier.padding(horizontal = 50.dp)) {
                        Hero(item, d, Modifier.width(430.dp), resolution = resolution, tmdb = tmdb)
                        listOfNotNull(d?.director?.let { stringResource(R.string.vod_director, it) }, d?.cast?.let { stringResource(R.string.vod_cast, it) }).takeIf { it.isNotEmpty() }?.let {
                            Text(it.joinToString("  ·  "), fontSize = 10.5.sp, color = LocalTheme.current.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(430.dp).padding(top = 9.dp))
                        }
                        androidx.compose.foundation.layout.FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 16.dp),
                        ) {
                            val row = rows.find { it.kind == item.kind && it.itemId == effectiveId && it.episode == "" }
                            val at = resumeAt(row)
                            PlayButtons(if (at > 0) stringResource(R.string.vod_btn_resume_from, duration(at)) else stringResource(R.string.vod_btn_play), play,
                                onFromStart = if (at > 0) ({ playMovieWithQuality(shownTitle, 0L) }) else null) { playMovieWithQuality(shownTitle, at) }
                            if (hasUnifiedMovieSources || stremio) {
                                Btn(stringResource(R.string.vod_btn_choose_source), Modifier.testTag("vod_choose_source_btn")) { chooseMovieSource(shownTitle, at) }
                            }
                            trailer?.let { target ->
                                Btn(
                                    stringResource(R.string.vod_btn_watch_trailer),
                                    Modifier.focusRequester(trailerBtnFocus).testTag("vod_watch_trailer_btn"),
                                ) {
                                    onBeforePlayTrailer()
                                    activeTrailer = target
                                }
                            }
                            Btn(stringResource(if (fav) R.string.vod_btn_favourited else R.string.vod_btn_favourite)) { vm.toggleFavourite(item) }
                            Btn(stringResource(if (row?.completed == true) R.string.vod_btn_watched else R.string.vod_btn_mark_watched)) { vm.setWatched(item, row?.completed != true) }
                        }
                    }
                }
                if (people.isNotEmpty()) {
                    item(key = "cast_and_crew") {
                        Column {
                            Text(
                                stringResource(R.string.vod_cast_and_crew),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(start = 50.dp, bottom = 6.dp),
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 6.dp, bottom = 6.dp),
                            ) {
                                items(people, key = { it.id }) { person ->
                                    PersonCreditCard(person = person, onClick = { onOpenPerson(person) })
                                }
                            }
                        }
                    }
                }
                if (moreLikeThis.isNotEmpty()) {
                    item(key = "more_like_this") {
                        Column {
                            Text(
                                stringResource(R.string.vod_more_like_this),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(start = 50.dp, bottom = 4.dp),
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(11.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 6.dp, bottom = 6.dp),
                            ) {
                                items(moreLikeThis, key = { "${it.kind}:${it.providerId}:${it.id}" }) { m ->
                                    Poster(m, onFocused = {}, onClick = { onOpen(m) })
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val eps = d?.episodes.orEmpty()
            val seasons = eps.map { it.season }.distinct().sorted()
            var season by remember(item.detailKey) { mutableStateOf<Int?>(null) }
            var focusedEpisode by remember(item.detailKey) { mutableStateOf<Episode?>(null) }
            val seriesRows = rows.filter { it.kind == item.kind && it.itemId == effectiveId }
            val next = nextEpisode(eps, seriesRows)
            val sel = season ?: next?.episode?.season ?: seasons.firstOrNull()
            var menuFor by remember(item.detailKey) { mutableStateOf<Episode?>(null) }
            val activeSourceEp = resolveActiveSourceEpisode(eps, sel, focusedEpisode, next?.episode)
            val activeSourceRow = activeSourceEp?.let { ep -> seriesRows.find { it.episode == ep.remoteId } }
            val canChooseActiveSource = activeSourceEp != null &&
                (
                    vm.hasUnifiedSourcesForEpisode(item, activeSourceEp) ||
                        vm.hasPotentialUnifiedSourcesForSeries(item) ||
                        activeSourceEp.streamUrl.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)
                    )
            val seriesLoadState = detailLoadStates[item.detailKey]
            LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 55.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "series_hero") {
                    Column(Modifier.padding(horizontal = 50.dp)) {
                        Hero(item, d, Modifier.width(430.dp), extra = seasons.size.takeIf { it > 0 }?.let { androidx.compose.ui.res.pluralStringResource(R.plurals.vod_seasons, it, it) }, resolution = resolution, tmdb = tmdb)
                        androidx.compose.foundation.layout.FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 16.dp),
                        ) {
                            val ne = next?.episode
                            val ntitle = ne?.let { episodeTitle(it) }
                            val neStart = if (ne != null && next.resume) next.startMs else 0L
                            PlayButtons(when {
                                ne == null -> stringResource(R.string.vod_btn_play)
                                next.resume -> stringResource(R.string.vod_btn_resume_episode, ne.season, ne.number)
                                else -> stringResource(R.string.vod_btn_play_episode, ne.season, ne.number)
                            }, play, onFromStart = if (ne != null && next.resume) ({
                                playEpisodeWithQuality(ne, ntitle!!, 0L)
                            }) else null) {
                                if (ne != null) {
                                    playEpisodeWithQuality(ne, ntitle!!, neStart)
                                } else {
                                    playPrimarySeriesEpisode()
                                }
                            }
                            if (canChooseActiveSource && activeSourceEp != null) {
                                Btn(
                                    stringResource(R.string.vod_btn_choose_source_episode, activeSourceEp.season, activeSourceEp.number),
                                    Modifier.testTag("vod_choose_source_btn"),
                                ) {
                                    chooseEpisodeSource(activeSourceEp, episodeTitle(activeSourceEp), resumeAt(activeSourceRow))
                                }
                            }
                            trailer?.let { target ->
                                Btn(
                                    stringResource(R.string.vod_btn_watch_trailer),
                                    Modifier.focusRequester(trailerBtnFocus).testTag("vod_watch_trailer_btn"),
                                ) {
                                    onBeforePlayTrailer()
                                    activeTrailer = target
                                }
                            }
                            Btn(stringResource(if (fav) R.string.vod_btn_favourited else R.string.vod_btn_favourite)) { vm.toggleFavourite(item) }
                            if (ne != null) Btn(stringResource(R.string.vod_btn_mark_episode_watched, ne.number)) { vm.setWatched(item, true, ne.remoteId) }
                        }
                    }
                }
                item(key = "series_episodes") {
                    Column {
                        when {
                            d == null && seriesLoadState == VodViewModel.DetailLoadState.FAILED -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.padding(start = 50.dp, bottom = 8.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.vod_episodes_load_failed),
                                        fontSize = 12.sp,
                                        color = LocalTheme.current.colors.muted,
                                    )
                                    Btn(
                                        stringResource(R.string.vod_stremio_action_retry),
                                        Modifier.testTag("vod_episodes_retry_btn"),
                                    ) { vm.loadDetail(item, forceRetry = true) }
                                }
                            }
                            d == null -> {
                                Text(
                                    stringResource(R.string.vod_loading_episodes),
                                    fontSize = 12.sp,
                                    color = LocalTheme.current.colors.muted,
                                    modifier = Modifier.padding(start = 50.dp),
                                )
                            }
                            eps.isEmpty() -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.padding(start = 50.dp, bottom = 8.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.vod_episodes_unavailable),
                                        fontSize = 12.sp,
                                        color = LocalTheme.current.colors.muted,
                                    )
                                    Btn(
                                        stringResource(R.string.vod_stremio_action_retry),
                                        Modifier.testTag("vod_episodes_retry_btn"),
                                    ) { vm.loadDetail(item, forceRetry = true) }
                                }
                            }
                        }
                        // Scrolls (#73): in a plain Row the chips past the edge were squeezed to a sliver, whose tall wrapped text pushed the episodes off the screen.
                        val seasonState = androidx.compose.foundation.lazy.rememberLazyListState()
                        val selFocus = remember { FocusRequester() }
                        // Up from an episode and Down from Play land on the season shown, not the nearest chip (focusing one picks it).
                        LaunchedEffect(seasons, season == null, next?.episode?.season) { if (season == null && sel != null) seasonState.scrollToItem(seasons.indexOf(sel).coerceAtLeast(0)) }
                        LazyRow(state = seasonState, horizontalArrangement = Arrangement.spacedBy(6.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 2.dp, bottom = 2.dp),
                            modifier = Modifier.padding(bottom = 7.dp).focusProperties { enter = { selFocus } }.focusGroup()) {
                            items(seasons, key = { it }) { s ->
                                FocusBox(onClick = { season = s }, onFocused = { season = s }, modifier = (if (s == sel) Modifier.focusRequester(selFocus) else Modifier).testTag("vod_season_tab_$s")) { f ->
                                    Text(stringResource(R.string.vod_season_tab, s), fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                                        color = if (s == sel) Color.Black else LocalTheme.current.colors.muted,
                                        modifier = Modifier.border(1.5.dp, if (f) Color.White else Color.Transparent, RoundedCornerShape(17.dp)).padding(2.dp)
                                            .clip(RoundedCornerShape(15.dp)).background(if (s == sel) Color.White else Color(0x14FFFFFF))
                                            .padding(horizontal = 13.dp, vertical = 5.dp))
                                }
                            }
                        }
                        // Keep 50dp horizontal and 6dp vertical contentPadding so the 1.06x focused episode outline is never clipped at the viewport edge (720p/1080p).
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(13.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 6.dp, bottom = 6.dp)) {
                            items(eps.filter { it.season == sel }, key = { "${it.season}:${it.number}:${it.remoteId}" }) { ep ->
                                val r = seriesRows.find { it.episode == ep.remoteId }
                                FocusBox(onClick = {
                                    focusedEpisode = ep
                                    playEpisodeWithQuality(ep, episodeTitle(ep), resumeAt(r))
                                },
                                    onFocused = { focusedEpisode = ep },
                                    modifier = Modifier.width(216.dp).testTag("vod_episode_card_${ep.season}_${ep.number}").onLongOk { focusedEpisode = ep; menuFor = ep }) { f ->
                                    Column {
                                        Box(
                                            Modifier.graphicsLayer { val s = if (f) 1.06f else 1f; scaleX = s; scaleY = s }
                                                .border(2.dp, if (f) Color.White else Color.Transparent, RoundedCornerShape(8.dp)).padding(3.dp)
                                                .size(210.dp, 118.dp).clip(RoundedCornerShape(6.dp)).background(LocalTheme.current.colors.vodCard),
                                        ) {
                                            (ep.thumb ?: d?.backdrop)?.let { AsyncImage(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                                            Chip(stringResource(R.string.vod_episode_short, ep.number), Modifier.align(Alignment.BottomStart))
                                            ep.durationSecs?.takeIf { it > 0 }?.let { Chip(duration(it * 1000L), Modifier.align(Alignment.BottomEnd)) }
                                            if (r != null && !r.completed && r.durationMs > 0) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(Color(0x66FFFFFF))) {
                                                Box(Modifier.fillMaxHeight().fillMaxWidth((r.positionMs.toFloat() / r.durationMs).coerceIn(0f, 1f)).background(LocalTheme.current.colors.accent))
                                            }
                                            if (r?.completed == true) Chip("✓", Modifier.align(Alignment.TopEnd))
                                        }
                                        val epDisplayTitle = com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
                                            raw = ep.title,
                                            removePrefixes = false,
                                            removeQualityPrefixes = item.providerId in matflixProviderIds,
                                        )
                                        Text(epDisplayTitle, fontSize = 12.sp * com.matflixtv.app.ui.LocalVodTitleScale.current, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp, bottom = 3.dp))
                                        ep.plot?.let { Text(it, fontSize = 9.5.sp, lineHeight = 13.sp, color = LocalTheme.current.colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                    }
                                }
                            }
                        }
                    }
                }
                if (people.isNotEmpty()) {
                    item(key = "series_cast_and_crew") {
                        Column {
                            Text(
                                stringResource(R.string.vod_cast_and_crew),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(start = 50.dp, bottom = 6.dp),
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 6.dp, bottom = 6.dp),
                            ) {
                                items(people, key = { it.id }) { person ->
                                    PersonCreditCard(person = person, onClick = { onOpenPerson(person) })
                                }
                            }
                        }
                    }
                }
                if (tmdbRecs.isNotEmpty()) {
                    item(key = "series_more_like_this") {
                        Column {
                            Text(
                                stringResource(R.string.vod_more_like_this),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(start = 50.dp, bottom = 4.dp),
                            )
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(11.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 50.dp, end = 50.dp, top = 6.dp, bottom = 6.dp),
                            ) {
                                items(tmdbRecs, key = { "${it.kind}:${it.providerId}:${it.id}" }) { m ->
                                    Poster(m, onFocused = {}, onClick = { onOpen(m) })
                                }
                            }
                        }
                    }
                }
            }
            menuFor?.let { ep ->
                val r = seriesRows.find { it.episode == ep.remoteId }
                val canChooseEpSource = vm.hasUnifiedSourcesForEpisode(item, ep) ||
                    vm.hasPotentialUnifiedSourcesForSeries(item) ||
                    ep.streamUrl.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY)
                val items = listOfNotNull<Pair<String, () -> Unit>>(
                    if (r != null && !r.completed && r.positionMs > 0) stringResource(R.string.vod_menu_play_from_start) to {
                        menuFor = null
                        playEpisodeWithQuality(ep, episodeTitle(ep), 0L)
                    } else null,
                    if (canChooseEpSource) stringResource(R.string.vod_btn_choose_source) to { menuFor = null; chooseEpisodeSource(ep, episodeTitle(ep), resumeAt(r)) } else null,
                    if (r?.completed == true) stringResource(R.string.vod_menu_mark_unwatched) to { menuFor = null; vm.setWatched(item, false, ep.remoteId) }
                    else stringResource(R.string.vod_btn_mark_watched) to { menuFor = null; vm.setWatched(item, true, ep.remoteId) },
                )
                ContextMenu(stringResource(R.string.vod_season_episode, ep.season, ep.number), items) { menuFor = null }
            }
        }
        sources?.let { pick ->
            ContextMenu(
                pick.menuTitle ?: stringResource(R.string.vod_btn_choose_source),
                pick.options.map { opt ->
                    opt.label to {
                        sources = null
                        when {
                            opt.isStremioBrowser -> openStremioStreams(opt.url, pick.title, pick.episode, pick.startMs, opt.sourceProviderId, opt.sourceItem, menuTitle = pick.menuTitle)
                            opt.opensQualityPicker -> {
                                if (pick.episode.isEmpty() && pick.season == null) {
                                    playMovieWithQuality(pick.title, pick.startMs, providerIdFilter = opt.sourceProviderId)
                                } else {
                                    val targetEp = d?.episodes?.firstOrNull { ep ->
                                        (pick.season != null && pick.number != null && ep.season == pick.season && ep.number == pick.number) ||
                                            (pick.episode.isNotEmpty() && ep.remoteId == pick.episode)
                                    }
                                    if (targetEp != null) {
                                        playEpisodeWithQuality(targetEp, pick.title, pick.startMs, providerIdFilter = opt.sourceProviderId)
                                    } else {
                                        startPlay(opt.url, pick.title, pick.episode, pick.startMs, opt.sourceProviderId, opt.sourceItem)
                                    }
                                }
                            }
                            else -> startPlay(opt.url, pick.title, pick.episode, pick.startMs, opt.sourceProviderId, opt.sourceItem)
                        }
                    }
                },
            ) { sources = null }
        }
        qualityPick?.let { pick ->
            PlaybackQualityDialog(
                options = pick.options,
                preferredIndex = pick.preferredIndex,
                subtitle = pick.subtitle,
                onSelect = { opt ->
                    qualityPick = null
                    startPlay(opt.url, pick.title, pick.episode, pick.startMs, opt.sourceProviderId, opt.sourceItem)
                },
                onDismiss = { qualityPick = null },
            )
        }
        val stremioError by vm.stremioPlaybackError.collectAsState()
        stremioError?.let { err ->
            StremioPlaybackErrorDialog(
                error = err,
                onRetry = { vm.retryStremioPlaybackError() },
                onReconnect = if (err.reason == com.matflixtv.app.data.source.StremioStreamFailureReason.SESSION_EXPIRED && onReconnectStremio != null && err.providerId != null) {
                    {
                        vm.dismissStremioPlaybackError()
                        onReconnectStremio(err.providerId)
                    }
                } else null,
                onChooseAnotherSource = if (err.hasOtherSources) {
                    {
                        vm.dismissStremioPlaybackError()
                        if (item.kind == Kind.MOVIE) {
                            chooseMovieSource(shownTitle, err.startMs)
                        } else {
                            val ep = d?.episodes?.firstOrNull { it.remoteId == err.episode } ?: d?.episodes?.firstOrNull()
                            if (ep != null) {
                                chooseEpisodeSource(ep, episodeTitle(ep), err.startMs)
                            }
                        }
                    }
                } else null,
                onDismiss = { vm.dismissStremioPlaybackError() },
            )
        }
        activeTrailer?.let { target ->
            TrailerPlayerOverlay(
                target = target,
                title = shownTitle,
                onClose = {
                    activeTrailer = null
                    restoreTrailerFocus = true
                },
                onOpenExternal = { externalTarget ->
                    activeTrailer = null
                    restoreTrailerFocus = true
                    if (!com.matflixtv.app.player.TrailerLauncher.launch(context, externalTarget)) {
                        android.widget.Toast.makeText(context, R.string.vod_trailer_no_app, android.widget.Toast.LENGTH_LONG).show()
                    }
                },
            )
        }
        playbackNotice?.let { notice ->
            ContextMenu(
                title = "${notice.title}\n${notice.message}",
                items = listOf(
                    stringResource(R.string.vod_stremio_action_retry) to {
                        playbackNotice = null
                        notice.onRetry()
                    },
                    stringResource(R.string.set_b_close) to { playbackNotice = null },
                ),
                onDismiss = { playbackNotice = null },
            )
        }
        if (checkingQualities) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 26.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xD90E1420))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(20.dp))
                    .padding(horizontal = 16.dp, vertical = 9.dp)
                    .testTag("vod_checking_qualities_indicator"),
            ) {
                com.matflixtv.app.ui.Spinner(size = 14.dp, color = LocalTheme.current.colors.accent)
                Text(
                    stringResource(checkingLabelRes),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
internal fun StremioPlaybackErrorDialog(
    error: StremioPlaybackError,
    onRetry: () -> Unit,
    onReconnect: (() -> Unit)?,
    onChooseAnotherSource: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val (titleRes, bodyRes) = when (error.reason) {
        com.matflixtv.app.data.source.StremioStreamFailureReason.SESSION_EXPIRED ->
            R.string.vod_stremio_err_session_expired_title to R.string.vod_stremio_err_session_expired
        com.matflixtv.app.data.source.StremioStreamFailureReason.AUTH_UNAVAILABLE ->
            R.string.vod_stremio_err_auth_unavailable_title to R.string.vod_stremio_err_auth_unavailable
        com.matflixtv.app.data.source.StremioStreamFailureReason.ADDON_UNAVAILABLE ->
            R.string.vod_stremio_err_addon_unavailable_title to R.string.vod_stremio_err_addon_unavailable
        com.matflixtv.app.data.source.StremioStreamFailureReason.ADDON_TIMEOUT ->
            R.string.vod_stremio_err_addon_timeout_title to R.string.vod_stremio_err_addon_timeout
        com.matflixtv.app.data.source.StremioStreamFailureReason.NO_PLAYABLE_STREAMS ->
            R.string.vod_stremio_err_no_streams_title to R.string.vod_stremio_err_no_streams
        com.matflixtv.app.data.source.StremioStreamFailureReason.SOURCE_PLAYBACK_FAILED ->
            R.string.vod_stremio_err_source_failed_title to R.string.vod_stremio_err_source_failed
    }
    val actions = buildList<Pair<String, () -> Unit>> {
        if (onReconnect != null) {
            add(stringResource(R.string.stremio_reconnect_account) to onReconnect)
        }
        if (error.reason != com.matflixtv.app.data.source.StremioStreamFailureReason.SESSION_EXPIRED) {
            add(stringResource(R.string.vod_stremio_action_retry) to onRetry)
        }
        if (onChooseAnotherSource != null) {
            add(stringResource(R.string.vod_stremio_action_other_source) to onChooseAnotherSource)
        }
        add(stringResource(R.string.set_b_close) to onDismiss)
    }
    ContextMenu(
        title = "${stringResource(titleRes)}\n${stringResource(bodyRes)}",
        items = actions,
        onDismiss = onDismiss,
    )
}

/**
 * Resolves which episode the main Choose Source button should target on [VodDetailScreen]:
 * prefers the currently focused/browsed episode in [selectedSeason] (refreshing from [episodes]
 * after unified merging), otherwise falls back to [nextEpisode] in [selectedSeason], then the
 * first episode in [selectedSeason], and finally [nextEpisode] or the first available episode.
 */
internal fun resolveActiveSourceEpisode(
    episodes: List<Episode>,
    selectedSeason: Int?,
    focusedEpisode: Episode?,
    nextEpisode: Episode?,
): Episode? {
    if (episodes.isEmpty()) return nextEpisode
    if (focusedEpisode != null && (selectedSeason == null || focusedEpisode.season == selectedSeason)) {
        episodes.firstOrNull { it.season == focusedEpisode.season && it.number == focusedEpisode.number }?.let { return it }
    }
    if (nextEpisode != null && (selectedSeason == null || nextEpisode.season == selectedSeason)) {
        return episodes.firstOrNull { it.season == nextEpisode.season && it.number == nextEpisode.number } ?: nextEpisode
    }
    if (selectedSeason != null) {
        episodes.firstOrNull { it.season == selectedSeason }?.let { return it }
    }
    return nextEpisode ?: episodes.firstOrNull()
}

private class SourcePick(
    val title: String,
    val episode: String,
    val startMs: Long,
    val options: List<VodViewModel.UnifiedPlayOption>,
    val menuTitle: String? = null,
    val season: Int? = null,
    val number: Int? = null,
)

private class QualityPick(
    val title: String,
    val episode: String,
    val startMs: Long,
    val options: List<com.matflixtv.app.data.search.PlaybackQualityOption>,
    val preferredIndex: Int,
    val subtitle: String? = null,
)

private class PlaybackNotice(
    val title: String,
    val message: String,
    val onRetry: () -> Unit,
)

@Composable
private fun Chip(text: String, modifier: Modifier) {
    Text(text, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.White,
        modifier = modifier.padding(7.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x99000000)).padding(horizontal = 5.dp, vertical = 1.5.dp))
}
