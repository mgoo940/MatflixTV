package com.matflixtv.app.ui.live

import androidx.compose.foundation.layout.height
import com.matflixtv.app.ui.onSwipe
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import com.matflixtv.app.ui.theme.LocalTheme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.flow.first
import com.matflixtv.app.ui.AppLogo
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.data.repo.RailEntry
import com.matflixtv.app.data.repo.RailItem
import com.matflixtv.app.ui.FocusBox

// Bounded, like the guide's names: an endless marquee kept the Thomson redrawing ~40 fps while idle.
private const val RAIL_MARQUEE_TIMES = 3

/** Rail move mode (spec §4.3): Up/Down moves, OK drops, Back puts it back. [entry] is a provider or your category. */
internal class RailMove(val entry: RailEntry, val from: Int)

@Composable
internal fun Rail(
    items: List<RailItem>, selectedKey: String?, focus: FocusRequester, move: RailMove?,
    /** Kept in view (its menu is open); [focusKey] is focused once, then [onFocusKeyDone]. */
    keepKey: String?, focusKey: String?, onFocusKeyDone: () -> Unit,
    onPick: (RailEntry) -> Unit, onLongPress: (RailEntry) -> Unit, onMove: (Int) -> Unit, onMoveEnd: (cancel: Boolean) -> Unit,
    onClose: () -> Unit,
    /** Back; by default it closes the rail as Left does. */
    onBack: () -> Unit = onClose,
    others: List<com.matflixtv.app.data.repo.OtherPlaylist> = emptyList(), expanded: Set<Long> = emptySet(),
    onToggle: (Long) -> Unit = {}, onPickOther: (com.matflixtv.app.data.db.CategoryEntity) -> Unit = {},
    /** #101: always shown beside the grid, without its header; [enterable] false while focus is in the grid. */
    docked: Boolean = false, enterable: Boolean = true,
    /** #108/#118: the active playlist's header row (null = none); closed hides its categories; OK on it calls [onActiveHeader]. */
    activeTitle: String? = null, activeOpen: Boolean = true, activeTrailing: String = "", onActiveHeader: () -> Unit = {},
    /** #146: called when a category row gains focus (Open categories as you move); null = only OK picks. */
    onFocusPick: ((RailEntry) -> Unit)? = null,
    /** #172: Up from the top row (docked under the top menu); null = Up stays in the rail. */
    onUpOut: (() -> Unit)? = null,
) {
    val head = if (activeTitle != null) 1 else 0 // LazyColumn index of items[0]
    val shownItems = if (activeOpen || move != null) items else emptyList()
    val start = if (shownItems.isEmpty()) 0 else items.indexOfFirst { it.entry.key == selectedKey }.coerceAtLeast(0) + head
    val state = rememberLazyListState(start)
    val movingKey = move?.entry?.key
    val moveFocus = remember { FocusRequester() }
    val movingIndex = shownItems.indexOfFirst { it.entry.key == (movingKey ?: keepKey) }.let { if (it < 0) it else it + head }
    val keyFocus = remember { FocusRequester() }
    LaunchedEffect(movingKey) { if (movingKey != null) { withFrameNanos { }; runCatching { moveFocus.requestFocus() } } }
    LaunchedEffect(focusKey) { if (focusKey != null) { withFrameNanos { }; runCatching { keyFocus.requestFocus() }; onFocusKeyDone() } }
    // Hold Up/Down jumps by section: this playlist's categories, then each other playlist (see railJump).
    val keys = remember(shownItems, others, expanded, head) { (if (head == 1) listOf(ACTIVE_HEADER_KEY) else emptyList()) + shownItems.map { it.entry.key } + otherPlaylistKeys(others, expanded) }
    val starts = remember(keys) { keys.indices.filter { it == 0 || keys[it].startsWith("p") && it >= head + shownItems.size } }
    // Celestial Q: the list sits in its left column, under the column's own "TV Guide" heading (Sky Q).
    val inColumn = LocalTheme.current.id == com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q && !docked
    // There hold Right jumps down too (user, 15 Dec: it picked over and over); Left and Right then act on release.
    val both = inColumn && com.matflixtv.app.ui.LocalRailHoldJump.current
    val railKeys = rememberRailKeys(state, keys, starts, both)
    val track = railKeys::track
    LaunchedEffect(movingIndex) {
        if (movingIndex >= 0 && movingIndex !in state.layoutInfo.visibleItemsInfo.map { it.index }.drop(1).dropLast(1)) {
            state.scrollToItem((movingIndex - 3).coerceAtLeast(0))
        }
    }
    // Docked: while focus is in the grid, keep the current category in view, so Left can focus it.
    if (docked) LaunchedEffect(start, enterable) {
        if (!enterable && start !in state.layoutInfo.visibleItemsInfo.map { it.index }.drop(1).dropLast(1)) state.scrollToItem((start - 3).coerceAtLeast(0))
    }
    val sides = com.matflixtv.app.ui.LocalRailHoldSides.current || both
    val leftArmed = remember { booleanArrayOf(false) }
    Column(
        Modifier.fillMaxHeight().width(if (inColumn) com.matflixtv.app.ui.celestialq.QCOL - 22.dp else 260.dp).railFocusTrap(enterable, trapUp = !inColumn, onUpOut = onUpOut)
            // Docked beside the grid it takes the grid's look (#101): Liquid's plain glass panel, or Glass's cell colour.
            // Celestial Glass and TV Friend: a little darker than the guide, so it reads as the category list.
            .then(if (inColumn) Modifier else if (docked) { if (LocalTheme.current.id == com.matflixtv.app.data.settings.ThemeId.TV_FRIEND) Modifier.background(RAIL_SHADE, RoundedCornerShape(4.dp)).border(1.dp, Color.White.copy(alpha = .16f), RoundedCornerShape(4.dp)) // the light edge the guide's cells have (user, 15 Dec)
                else if (LocalGlassBackdrop.current != null) Modifier.glass(blur = false) else Modifier.background(LocalTheme.current.colors.cellDim, RoundedCornerShape(4.dp)).background(RAIL_SHADE, RoundedCornerShape(4.dp)).border(1.dp, Color.White.copy(alpha = .16f), RoundedCornerShape(4.dp)) } // the guide cells' faint edge
                else if (LocalGlassBackdrop.current != null) Modifier.glass(RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp))
                else Modifier.shadow(30.dp).background(LocalTheme.current.colors.panel))
            .padding(horizontal = if (inColumn) 0.dp else 20.dp, vertical = if (inColumn) 0.dp else if (docked) 12.dp else 35.dp)
            .onPreviewKeyEvent { e ->
                val down = e.type == KeyEventType.KeyDown
                if (move != null) {
                    // An ancestor sees keys first: handle the whole move here so the row's click and the close never fire.
                    when (e.key) {
                        Key.DirectionUp -> if (down) onMove(-1)
                        Key.DirectionDown -> if (down) onMove(1)
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> if (!down) onMoveEnd(false)
                        Key.Back -> if (!down) onMoveEnd(true)
                        else -> Unit
                    }
                    return@onPreviewKeyEvent true
                }
                // Hold to jump Left/Right acts on key-up: only a Left pressed here counts, not the repeats and release of the hold that opened the rail.
                if (e.key == Key.DirectionLeft) {
                    if (down && e.nativeKeyEvent.repeatCount == 0) leftArmed[0] = true
                    if (!leftArmed[0]) return@onPreviewKeyEvent true
                    if (!down) leftArmed[0] = false
                }
                if (railKeys.onKey(e)) return@onPreviewKeyEvent true
                // Left only on a fresh press: the repeats of the hold that opened the rail would close it again at once.
                if (down && e.key == Key.Back) { onBack(); true }
                // Disarm: leaving on the press, its release never comes back here, and a later hold into the rail would go straight on through.
                else if (e.railSide(Key.DirectionLeft, sides)) { leftArmed[0] = false; onClose(); true } else false
            },
    ) {
        railKeys.Anchor()
        if (!docked && !inColumn) Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.live_categories_header), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = LocalTheme.current.colors.muted, letterSpacing = 2.sp,
                modifier = Modifier.weight(1f))
            AppLogo(Modifier.size(60.dp))
        }
        if (move == null && com.matflixtv.app.ui.LocalRailHoldJump.current && com.matflixtv.app.ui.LocalRailHoldSides.current && com.matflixtv.app.ui.LocalShowNavHints.current) Text(stringResource(R.string.live_rail_jump_hint_sides), fontSize = 11.sp, color = LocalTheme.current.colors.muted,
            modifier = Modifier.padding(bottom = 8.dp))
        if (move != null) Text(stringResource(R.string.live_rail_move_hint), fontSize = 11.sp, color = LocalTheme.current.colors.muted,
            modifier = Modifier.padding(bottom = 8.dp))
        LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (activeTitle != null) item(key = ACTIVE_HEADER_KEY) {
                Box((if (shownItems.isEmpty()) Modifier.focusRequester(focus) else Modifier).then(track(ACTIVE_HEADER_KEY))) {
                    SectionRowBox(activeTitle, activeTrailing, true, false, onActiveHeader, LocalTheme.current.colors.focus, LocalTheme.current.colors.onFocus, highlighted = railKeys.scrollingKey == ACTIVE_HEADER_KEY)
                }
            }
            itemsIndexed(shownItems, key = { _, c -> c.entry.key }) { j, rc ->
                val i = j + head
                val isMoving = rc.entry.key == movingKey
                FocusBox(
                    onClick = { if (move != null) onMoveEnd(false) else onPick(rc.entry) }, // touch: a tap drops a move
                    onFocused = { if (move == null && !railKeys.isScrolling) onFocusPick?.invoke(rc.entry) },
                    modifier = (if (i == start) Modifier.focusRequester(focus) else Modifier)
                        .then(if (isMoving) Modifier.focusRequester(moveFocus).onSwipe(horizontal = false) { _, dy -> onMove(dy) } else Modifier)
                        .then(if (rc.entry.key == focusKey) Modifier.focusRequester(keyFocus) else Modifier)
                        .then(track(rc.entry.key))
                        // Every entry but Recently watched has a menu.
                        .then(if (rc.entry != RailEntry.Recent && rc.entry != RailEntry.CatchUp) Modifier.onLongOk { onLongPress(rc.entry) } else Modifier)
                        .onPreviewKeyEvent { e -> if (e.railSide(Key.DirectionRight, sides)) { onPick(rc.entry); true } else false },
                ) { f ->
                    val active = f || railKeys.scrollingKey == rc.entry.key
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp))
                            .background(if (isMoving) Color(0xFFE5A00D) else if (active) LocalTheme.current.colors.focus else Color.Transparent)
                            .padding(horizontal = 11.dp, vertical = 8.dp),
                    ) {
                        val fg = if (active || isMoving) LocalTheme.current.colors.onFocus else Color.White
                        Text((if (isMoving) "↕ " else "") + rc.entry.titleText(), fontSize = 14.sp, color = fg, maxLines = 1,
                            fontWeight = if (docked && rc.entry.key == selectedKey) FontWeight.SemiBold else null,
                            overflow = if (f) TextOverflow.Clip else TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).then(if (f) Modifier.marquee(RAIL_MARQUEE_TIMES) else Modifier))
                        if (com.matflixtv.app.ui.LocalShowCategoryCounts.current) Text(rc.count.toString(), fontSize = 11.sp, color = if (active || isMoving) fg else LocalTheme.current.colors.muted)
                    }
                }
            }
            if (move == null) otherPlaylistItems(others, expanded, onToggle, onPickOther, track, railKeys.scrollingKey) { title, trailing, header, nested, highlighted, onClick ->
                SectionRowBox(title, trailing, header, nested, onClick, LocalTheme.current.colors.focus, LocalTheme.current.colors.onFocus, highlighted = highlighted)
            }
        }
    }
}

private const val ACTIVE_HEADER_KEY = "pactive"

/** Up/Down past the rail's ends stay in it: Up from the top row went to the nav bar and left the rail open (26 Nov). */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.railFocusTrap(enterable: Boolean = true, /** Celestial Q: Up from the top reaches the column's heading. */ trapUp: Boolean = true,
                                    /** Up from the top row calls this instead of staying put. */ onUpOut: (() -> Unit)? = null) = focusProperties {
    exit = {
        if (it == androidx.compose.ui.focus.FocusDirection.Up && onUpOut != null) { onUpOut(); FocusRequester.Cancel }
        else if (it == androidx.compose.ui.focus.FocusDirection.Up && trapUp || it == androidx.compose.ui.focus.FocusDirection.Down) FocusRequester.Cancel else FocusRequester.Default
    }
    // A docked rail is entered only through railOpen (Left at the grid's start), never by a focus search from the nav bar.
    if (!enterable) enter = { FocusRequester.Cancel }
}.focusGroup()

/** Ends move mode; Back (cancel) puts the category back where it started. */
internal fun endRailMove(vm: LiveViewModel, state: GuideState, rail: List<RailItem>, cancel: Boolean) {
    state.railMove?.let { m -> if (cancel) vm.moveRail(m.entry, m.from - rail.sameKindKeys(m.entry).indexOf(m.entry.key)) }
    state.railMove = null
}

/** Keys of the rail entries of [e]'s kind (provider categories, or your categories), in rail order. */
internal fun List<RailItem>.sameKindKeys(e: RailEntry) = filter { it.entry::class == e::class }.map { it.entry.key }

/** Long-press on a rail entry: the menu for a provider category or one of your categories. */
internal fun railMenu(e: RailEntry, horizontal: Boolean = false): GuideMenu? = when (e) {
    is RailEntry.Provider -> GuideMenu.Category(e.category, horizontal)
    is RailEntry.Custom -> GuideMenu.Group(e.group, horizontal)
    RailEntry.Favourites -> GuideMenu.Favourites
    else -> null
}

/** The category rail wired to the guide: pick, long-press Move up/down/Hide, move mode, close (spec §4.3). */
@Composable
fun CategoryRail(vm: LiveViewModel, state: GuideState, menu: androidx.compose.ui.focus.FocusRequester, modifier: Modifier = Modifier, docked: Boolean = false,
                 /** Left out of the rail (TV Friend: to its side menu); null = docked: stays put, pop-out: closes. */ onLeft: (() -> Unit)? = null) {
    val rail by vm.rail.collectAsState()
    val entry by vm.entry.collectAsState()
    val others by vm.otherPlaylists.collectAsState()
    val expanded by vm.expandedPlaylists.collectAsState()
    val showOthers = vm.settings.collectAsState().value.railOtherPlaylists
    val collapsed by vm.activeCollapsed.collectAsState()
    val activeName by vm.playlistName.collectAsState()
    var picking by remember { mutableStateOf(false) }
    // #118: other playlists hidden, so the header row picks one instead.
    if (picking) com.matflixtv.app.ui.ContextMenu(stringResource(R.string.live_rail_pick_playlist), others.map { o ->
        o.provider.railTitle() to { picking = false; vm.usePlaylistAt(o.provider.id, null); state.railOpen = false }
    }) { picking = false }
    Box(modifier) {
        Rail(rail.orEmpty(), entry?.key, state.railFocus, state.railMove,
            keepKey = when (val m = state.menu) { is GuideMenu.Category -> "c${m.cat.id}"; is GuideMenu.CopyTo -> "c${m.cat.id}"; is GuideMenu.CopyToNew -> "c${m.cat.id}"; is GuideMenu.RenameCategory -> "c${m.cat.id}"; is GuideMenu.Group -> "g${m.g.id}"; else -> null },
            focusKey = state.railFocusKey,
            onFocusKeyDone = { state.railFocusKey = null },
            onPick = { vm.select(it); state.railOpen = false },
            onLongPress = { e -> railMenu(e)?.let { state.menu = it } },
            onMove = { d -> state.railMove?.let { vm.moveRail(it.entry, d) } },
            onMoveEnd = { cancel -> endRailMove(vm, state, rail.orEmpty(), cancel) },
            onClose = onLeft ?: if (docked) { {} } else { { state.railOpen = false; state.refocus() } }, // docked: Left has nowhere to go
            // Back in TV guide › Go to the categories: Back here goes on to the menu, so it never loops with the grid's Back.
            // Celestial Q: Back folds the list back into the menu, as Left does (user, 15 Dec).
            onBack = if (LocalTheme.current.id == com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q && !docked && onLeft != null) onLeft else if (backOpensRail(vm)) { { state.heldFocus = menu; state.railOpen = false } } else { { state.railOpen = false; state.refocus() } },
            others = if (showOthers) others else emptyList(), expanded = expanded, onToggle = { id -> vm.expandedPlaylists.value = vm.expandedPlaylists.value.toggled(id) },
            // The playlist picked from becomes the active one, open (the active header's closed state isn't per playlist).
            onPickOther = { cat -> vm.activeCollapsed.value = false; vm.usePlaylistAt(cat.providerId, cat.id); state.railOpen = false },
            docked = docked, enterable = !docked || state.railOpen,
            // #108: with other playlists listed, this playlist gets a header too, so it can be closed like theirs.
            activeTitle = activeName.takeIf { others.isNotEmpty() }, activeOpen = !showOthers || !collapsed,
            activeTrailing = if (!showOthers) "›" else if (collapsed) "⌄" else "⌃",
            onActiveHeader = { if (showOthers) vm.activeCollapsed.value = !collapsed else picking = true },
            onFocusPick = if (vm.settings.collectAsState().value.railOpenOnFocus) { { e -> if (e.key != entry?.key) vm.select(e) } } else null,
            // #172: docked under the top menu (not TV Friend's side menu), Up from the top goes to it, as Back does.
            onUpOut = if (docked && onLeft == null) { { state.heldFocus = menu; state.railOpen = false } } else null)
    }
}

/** Back in TV guide › Go to the categories (#31); also with nothing playing (#181). */
@Composable
private fun backOpensRail(vm: LiveViewModel) = vm.settings.collectAsState().value.backToCategories

/**
 * For the guide grid of a layout with a [CategoryRail]: Back there opens the rail when the setting says so (Back in the
 * rail then focuses the menu through [GuideState.heldFocus], which focus coming back to the grid clears).
 */
@Composable
internal fun Modifier.backOpensRail(vm: LiveViewModel, state: GuideState): Modifier {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = focused && !state.railOpen && backOpensRail(vm)) { state.railOpen = true }
    return onFocusChanged { focused = it.hasFocus; if (focused) state.heldFocus = null }
}

/** A playlist header or nested category row in a rail's playlist sections; Right acts like OK, as on the other rows. */
@Composable
internal fun SectionRowBox(title: String, trailing: String, header: Boolean, nested: Boolean, onClick: () -> Unit, focusBg: Color, focusFg: Color, highlighted: Boolean = false) {
    val sides = com.matflixtv.app.ui.LocalRailHoldSides.current
    FocusBox(onClick = onClick, modifier = Modifier.padding(top = if (header) 10.dp else 0.dp)
        .onPreviewKeyEvent { e -> if (e.railSide(Key.DirectionRight, sides)) { onClick(); true } else false }) { f ->
        val active = f || highlighted
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(5.dp)).background(if (active) focusBg else Color.Transparent)
                .padding(start = if (nested) 25.dp else 11.dp, end = 11.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fg = if (active) focusFg else Color.White
            Text(title, fontSize = 14.sp, fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal, color = fg, maxLines = 1,
                overflow = if (f) TextOverflow.Clip else TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).then(if (f) Modifier.marquee(RAIL_MARQUEE_TIMES) else Modifier))
            Text(trailing, fontSize = if (header) 14.sp else 11.sp, color = if (active) fg else LocalTheme.current.colors.muted)
        }
    }
}

/** The entry's title in the current language: app-defined titles come from resources, category and group names as they are. */
@Composable
fun RailEntry.titleText(): String = if (titleRes != 0) stringResource(titleRes) else title

private val RAIL_SHADE = Color.Black.copy(alpha = .14f)
