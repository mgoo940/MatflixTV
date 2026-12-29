package com.matflixtv.app.ui.live

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import com.matflixtv.app.data.db.ChannelEntity

/** The guide's UI state shared by every theme's layout: focus, scroll, preview, rail and menu (spec §6A.2). */
class GuideState internal constructor(
    private val vm: LiveViewModel, startRow: Int, val list: LazyListState, previewing: Boolean,
    /** False for a layout with no preview (Retro): OK goes straight to full screen and autoplay is off. */
    private val previews: Boolean,
) {
    var focusIndex by mutableStateOf(startRow)
    internal var refocusTick by mutableStateOf(0)
    // Set when an action removes the focused row; once the list updates, focus the row now at that index.
    var refocusOnChange by mutableStateOf(false)
    var previewing by mutableStateOf(previewing)
    private var railOpenState by mutableStateOf(false)
    /** When [railOpen] last became true (uptime ms): the grid tells a rail still taking focus from one that never kept it. */
    var railOpenedAt = 0L; private set
    var railOpen: Boolean
        get() = railOpenState
        // Opening drops [heldFocus]: a pick or Right out of the rail goes to the guide, not back to the menu it came from.
        set(v) { if (v && !railOpenState) { railOpenedAt = android.os.SystemClock.uptimeMillis(); heldFocus = null }; railOpenState = v }
    internal var menu by mutableStateOf<GuideMenu?>(null)
    /** Transient confirmation banner shown via InfoBar (e.g. after removing a channel from history). */
    internal var notice by mutableStateOf<String?>(null)
    internal var railMove by mutableStateOf<RailMove?>(null)
    /** A channel picked up from its long-press menu: the guide shows [RowMove.order] until OK drops it or Back cancels. */
    internal var rowMove by mutableStateOf<RowMove?>(null)
    /** Long OK › Merge channel: this channel stays gold while focus moves; OK on another merges it there, Back cancels. */
    internal var rowMerge by mutableStateOf<RowMerge?>(null)
    /** Set by GuideGrid: only a guide grid can carry a Move or show a Merge, so other menus (search, XMB, overlay) leave them out. */
    internal var hasGrid = false
    /** A rail category to focus once its menu closes (it may have moved). */
    internal var railFocusKey by mutableStateOf<String?>(null)
    internal var restored = false
    /** Set while a layout keeps focus outside the grid (Plus tabs): refocus goes there instead of to the row. */
    var heldFocus by mutableStateOf<FocusRequester?>(null)
    val rowFocus = FocusRequester()
    val railFocus = FocusRequester()

    /** Put focus back on the current row (or the rail when it is open) after the next frame. */
    fun refocus() { refocusTick++ }

    /** Down from the category tabs: the playing channel's row when [ids] holds it, else the top row. */
    suspend fun enterFromTabs(ids: List<Long>) {
        focusIndex = ids.indexOf(vm.previewingId.value).coerceAtLeast(0)
        list.scrollToItem(focusIndex)
        heldFocus = null
        refocus()
    }

    fun onOk(ch: ChannelEntity, onFullScreen: (ChannelEntity) -> Unit) {
        if (!previews) { onFullScreen(ch); return }
        when (vm.settings.value.let { okAction(it.autoplayOnScroll, vm.previewingId.value, ch.id, it.okFullScreen) }) {
            OkAction.PREVIEW -> { vm.preview(ch); previewing = true }
            OkAction.FULL_SCREEN -> onFullScreen(ch)
        }
    }
}

/** [dropped]: saved, shown until the saved order arrives (else the list jumps back for a moment). */
/** [armed]: an OK press began after picking, so its release (not the menu's) does the merge. */
internal class RowMerge(val ch: ChannelEntity) { var armed = false }
internal data class RowMove(val ch: ChannelEntity, val before: List<ChannelEntity>, val order: List<ChannelEntity> = before, val dropped: Boolean = false)

@Composable
fun rememberGuideState(vm: LiveViewModel, previews: Boolean = true): GuideState {
    val entry by vm.entry.collectAsState()
    val channels by vm.channels.collectAsState()
    val focused by vm.focused.collectAsState()
    val previewingId by vm.previewingId.collectAsState()
    val autoplay = vm.settings.collectAsState().value.autoplayOnScroll
    // Back from full screen: restore the exact scroll position, else start on the watched row. Either way the
    // first frame is already in place instead of showing the top of the list and then jumping.
    val saved = remember { vm.guidePos?.takeIf { it.channelId == focused?.id } }
    val startRow = remember { Timeline.rowFor(vm.listing.value.takeIf { it.first == entry?.key }?.second.orEmpty().map { it.id }, vm.startupChannelId.value ?: focused?.id) }
    val list = rememberLazyListState(saved?.index ?: startRow, saved?.offset ?: 0)
    // Coming back from full screen or starting in guide preview: show the playing stream straight away.
    val state = remember { GuideState(vm, startRow, list, vm.player.player.currentMediaItem != null || vm.previewingId.value != null, previews).also { it.restored = saved != null } }
    LaunchedEffect(previewingId) { if (previewingId != null) state.previewing = true }

    LaunchedEffect(channels) {
        if (!state.refocusOnChange) return@LaunchedEffect
        state.refocusOnChange = false
        if (channels.isEmpty()) {
            state.focusIndex = 0
            if (state.hasGrid) state.railOpen = true
        } else {
            state.focusIndex = state.focusIndex.coerceAtMost(channels.lastIndex)
        }
        state.refocus()
    }
    DisposableEffect(Unit) {
        // #137: Back to full screen focuses the playing channel; if the list was scrolled away from it, start on its row instead.
        onDispose {
            val row = channels.indexOfFirst { it.id == vm.focused.value?.id }
            vm.guidePos = if (list.layoutInfo.visibleItemsInfo.none { it.index == row }) null
                else GuidePos(vm.focused.value?.id, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        }
    }
    // Autoplay on: preview after focus has rested ~700ms (spec §4.1), so scrolling doesn't thrash the stream.
    LaunchedEffect(focused?.id, autoplay) {
        if (!autoplay || !previews) return@LaunchedEffect
        val ch = focused ?: return@LaunchedEffect
        if (vm.startupChannelId.value != null && ch.id != vm.startupChannelId.value) return@LaunchedEffect
        delay(700)
        vm.preview(ch, ask = false)
        state.previewing = true
    }
    // A number typed on the remote (or guide preview startup): focus that channel's row once its category's list is showing.
    LaunchedEffect(Unit) {
        vm.jumps.collectLatest { ch ->
            val listed = vm.listing.first { l -> l.first != null && l.first == vm.entry.value?.key }.second
            val idx = listed.indexOfFirst { it.id == ch.id }
            if (idx >= 0) {
                state.heldFocus = null
                state.focusIndex = idx
                list.scrollToItem(idx)
                state.refocus()
                if (vm.startupChannelId.value == ch.id) vm.startupChannelId.value = null
            } else if (vm.startupChannelId.value == ch.id) {
                vm.startupChannelId.value = null
            }
        }
    }
    // Re-entering from full screen recreates this state, so start on the channel being watched, not the top row.
    LaunchedEffect(entry?.key) {
        val ids = vm.listing.first { it.first == entry?.key }.second.map { it.id } // not the previous entry's list
        val targetId = vm.startupChannelId.value ?: vm.focused.value?.id
        state.focusIndex = Timeline.rowFor(ids, targetId)
        if (state.restored) state.restored = false else list.scrollToItem(state.focusIndex)
        state.refocus()
    }
    val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
    LaunchedEffect(state.refocusTick, channels.isNotEmpty(), state.railOpen) {
        withFrameNanos { }
        runCatching {
            val held = state.heldFocus
            when {
                // The grid ignores keys while the rail is open: if the rail can't take focus, close it rather than freeze.
                // Touch mode (a tablet's tap on "◀ category") gives clickable items no focus at all, and taps need none: keep it open.
                state.railOpen -> if (!runCatching { state.railFocus.requestFocus(androidx.compose.ui.focus.FocusDirection.Enter) }.getOrDefault(false)
                    && inputMode.inputMode != androidx.compose.ui.input.InputMode.Touch) state.railOpen = false
                held != null -> held.requestFocus()
                channels.isNotEmpty() -> state.rowFocus.requestFocus()
            }
        }
    }
    return state
}
