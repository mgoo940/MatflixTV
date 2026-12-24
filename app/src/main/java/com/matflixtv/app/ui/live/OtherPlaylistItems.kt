package com.matflixtv.app.ui.live

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.matflixtv.app.R
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.repo.OtherPlaylist

/** How a rail draws one row of the playlist sections; [header] rows carry the chevron, [nested] rows are indented. */
typealias SectionRow = @Composable (title: String, trailing: String, header: Boolean, nested: Boolean, highlighted: Boolean, onClick: () -> Unit) -> Unit

/**
 * After the active playlist's categories: each other playlist as a header row (name + chevron, OK/Right opens or
 * closes it) with its categories nested under it. Picking one of those switches to that playlist ([onPick]).
 */
fun LazyListScope.otherPlaylistItems(
    others: List<OtherPlaylist>, expanded: Set<Long>, onToggle: (Long) -> Unit, onPick: (CategoryEntity) -> Unit,
    /** Wraps each row (by its item key), e.g. to track or request focus on it. */
    wrap: (String) -> Modifier = { Modifier },
    /** Key currently highlighted during continuous hold-scroll, keeping the highlight visible while scrolling. */
    scrollingKey: String? = null,
    row: SectionRow,
) = others.forEach { o ->
    val open = o.provider.id in expanded
    val headerKey = "p${o.provider.id}"
    item(key = headerKey) {
        Box(wrap(headerKey)) { row(o.provider.railTitle(), if (open) "⌃" else "⌄", true, false, scrollingKey == headerKey) { onToggle(o.provider.id) } }
    }
    if (open) items(o.categories, key = { "o${it.first.id}" }) { (cat, n) ->
        val catKey = "o${cat.id}"
        Box(wrap(catKey)) {
            row(
                cat.name.ifEmpty { stringResource(R.string.live_uncategorised) },
                if (com.matflixtv.app.ui.LocalShowCategoryCounts.current) n.toString() else "",
                false,
                true,
                scrollingKey == catKey,
            ) { onPick(cat) }
        }
    }
}

/** A playlist's section header: media servers say which kind, "Plex (Home)", "Jellyfin (Home)". */
fun com.matflixtv.app.data.db.ProviderEntity.railTitle() = when (type) {
    com.matflixtv.app.data.db.ProviderType.PLEX -> "Plex ($name)"
    com.matflixtv.app.data.db.ProviderType.JELLYFIN -> "Jellyfin ($name)"
    com.matflixtv.app.data.db.ProviderType.EMBY -> "Emby ($name)"
    com.matflixtv.app.data.db.ProviderType.STREMIO -> "Stremio ($name)"
    else -> name
}

/** The item keys [otherPlaylistItems] lays out, in order. */
fun otherPlaylistKeys(others: List<OtherPlaylist>, expanded: Set<Long>): List<String> = others.flatMap { o ->
    listOf("p${o.provider.id}") + if (o.provider.id in expanded) o.categories.map { "o${it.first.id}" } else emptyList()
}

/**
 * Hold Left/Right section jump in a rail of sections starting at [starts] (ascending, first is 0): from [from], Up/Left
 * goes to the top of its section, or the previous section's top when already there; Down/Right to the next section's top,
 * or the last row.
 */
fun railJump(starts: List<Int>, size: Int, from: Int, up: Boolean): Int =
    if (up) starts.lastOrNull { it < from } ?: 0
    else starts.firstOrNull { it > from } ?: (size - 1).coerceAtLeast(0)

/** Interval between continuous scroll steps while Up/Down is held: starts measured and accelerates smoothly. */
fun railScrollDelayMs(heldMs: Long): Long = when {
    heldMs < 400L -> 95L
    heldMs < 900L -> 60L
    heldMs < 1_600L -> 38L
    else -> 24L
}

/** Rows moved per step during continuous hold-scroll: 1 at first, scaling up for long category lists. */
fun railScrollStep(heldMs: Long): Int = when {
    heldMs < 1_400L -> 1
    heldMs < 2_600L -> 2
    else -> 3
}

/** Next index during continuous rail scrolling: moves by [step] in [dir] (-1 up, +1 down), clamped to 0..size-1 (never wraps). */
fun railScrollNext(size: Int, from: Int, dir: Int, step: Int = 1): Int {
    if (size <= 0) return 0
    return (from + dir * step.coerceAtLeast(1)).coerceIn(0, size - 1)
}

/** [set] with [id] added, or removed if it was there. */
fun Set<Long>.toggled(id: Long) = if (id in this) this - id else this + id

/**
 * A rail's keys over [keys] (its rows, in order, as laid out in [state]): Channel/Page Up/Down move a screen; holding
 * Up/Down scrolls continuously with smooth acceleration and stops immediately on release without triggering loads;
 * optional hold Left/Right jumps by section (see [railJump]).
 */
class RailKeys internal constructor(private val state: LazyListState, private val scope: CoroutineScope) {
    internal var keys: List<String> = emptyList()
    internal var starts: List<Int> = emptyList()
    internal var holdJump = true
    internal var holdSides = false
    /** Celestial Q's column: hold Left/Right jumps by section too. */
    internal var holdBoth = false
    private var focused: String? = null
    /** Left/Right mode: the side key pressed in this rail (a hold that opened the rail isn't one) and whether it jumped. */
    private var sidePress: Key? = null
    private var sideJumped = false
    private var holdFrom = -1
    internal var jumpKey by mutableStateOf<String?>(null)
    internal val jumpFocus = FocusRequester()
    /** Highlighted row key while Up/Down is held for continuous scrolling; null when idle. */
    var scrollingKey by mutableStateOf<String?>(null)
        private set
    val isScrolling: Boolean get() = scrollingKey != null
    private val anchorFocus = FocusRequester()
    private var scrollJob: Job? = null
    private var scrollDir: Int = 0
    private var scrollIndex: Int = -1

    /**
     * Unrecycled focus holder mounted inside the rail Column so rapid LazyColumn scrolling never drops focus out of the
     * rail. Stays focusable until [jumpKey] hands focus cleanly back to the target row.
     */
    @Composable
    fun Anchor() {
        Box(
            Modifier.size(0.dp)
                .focusRequester(anchorFocus)
                .focusProperties { canFocus = isScrolling || jumpKey != null }
                .focusable(),
        )
    }

    fun track(key: String): Modifier = Modifier.onFocusChanged { if (it.hasFocus) focused = key }
        .then(if (key == jumpKey) Modifier.focusRequester(jumpFocus) else Modifier)

    fun onKey(e: KeyEvent): Boolean {
        val down = e.type == KeyEventType.KeyDown
        pageKey(e.key)?.let { d -> // a screen of entries at a time (issue #10)
            if (scrollJob != null) stopScroll(focusTarget = false)
            val at = keys.indexOf(focused)
            if (down && at >= 0) jumpKey = keys[(at + d * (state.layoutInfo.visibleItemsInfo.size - 1).coerceAtLeast(1)).coerceIn(0, keys.lastIndex)]
            return true
        }
        if (holdSides && (e.key == Key.DirectionLeft || e.key == Key.DirectionRight)) {
            if (scrollJob != null && down) stopScroll(focusTarget = false)
            return sideKey(e, down)
        }
        if (e.key == Key.DirectionUp || e.key == Key.DirectionDown) {
            val dir = if (e.key == Key.DirectionUp) -1 else 1
            if (!down) {
                if (scrollJob != null && scrollDir == dir) {
                    stopScroll(focusTarget = true)
                    return true
                }
                return false
            }
            if (keys.isEmpty()) return false
            val r = e.nativeKeyEvent.repeatCount
            if (r == 0) {
                if (scrollJob != null) stopScroll(focusTarget = false)
                return false
            }
            if (scrollJob == null || scrollDir != dir) startScroll(dir)
            return true
        }
        if (scrollJob != null && down) stopScroll(focusTarget = false)
        return false
    }

    private fun startScroll(dir: Int) {
        scrollJob?.cancel()
        if (keys.isEmpty()) return
        val startIdx = scrollingKey?.let { keys.indexOf(it) }?.takeIf { it >= 0 }
            ?: focused?.let { keys.indexOf(it) }?.takeIf { it >= 0 }
            ?: 0
        scrollDir = dir
        scrollIndex = railScrollNext(keys.size, startIdx, dir, 1)
        scrollingKey = keys[scrollIndex]
        runCatching { anchorFocus.requestFocus() }
        scrollJob = scope.launch {
            ensureVisible(scrollIndex, dir)
            val startedAt = android.os.SystemClock.uptimeMillis()
            while (true) {
                val heldMs = (android.os.SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L)
                delay(railScrollDelayMs(heldMs))
                val curKeys = keys
                if (curKeys.isEmpty()) break
                val next = railScrollNext(curKeys.size, scrollIndex, dir, railScrollStep(heldMs))
                if (next == scrollIndex) {
                    ensureVisible(scrollIndex, dir)
                    continue
                }
                scrollIndex = next
                scrollingKey = curKeys[next]
                ensureVisible(next, dir)
            }
        }
    }

    private suspend fun ensureVisible(index: Int, dir: Int) {
        val visible = state.layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) {
            state.scrollToItem(index)
            return
        }
        val first = visible.first().index
        val last = visible.last().index
        if (index <= first + 1 || index >= last - 1) {
            val span = (last - first).coerceAtLeast(4)
            val targetFirst = if (dir > 0) (index - span + 2).coerceAtLeast(0) else (index - 1).coerceAtLeast(0)
            state.scrollToItem(targetFirst)
        }
    }

    private fun stopScroll(focusTarget: Boolean) {
        scrollJob?.cancel()
        scrollJob = null
        scrollDir = 0
        val target = scrollingKey
        // Set jumpKey before clearing scrollingKey so Anchor keeps focus across the 1-frame handoff.
        if (focusTarget && target != null && target in keys) {
            focused = target
            jumpKey = target
        }
        scrollingKey = null
    }

    fun cancelScroll() {
        scrollJob?.cancel()
        scrollJob = null
        scrollDir = 0
        scrollingKey = null
    }

    /**
     * #129, hold Left/Right: Left as Up (top / previous playlist), Right as Down. A short press passes its key-up on (rows
     * and the rail then act on release, see [LocalRailHoldSides]); key-ups after a jump, or of a hold begun outside, stop here.
     */
    private fun sideKey(e: KeyEvent, down: Boolean): Boolean {
        val r = e.nativeKeyEvent.repeatCount
        if (down && r == 0) { sidePress = e.key; sideJumped = false; holdFrom = keys.indexOf(focused); return true }
        if (sidePress != e.key) return true
        if (down) {
            if (r == 1 && holdFrom >= 0) { jumpKey = keys[railJump(starts, keys.size, holdFrom, e.key == Key.DirectionLeft)]; sideJumped = true }
            return true
        }
        sidePress = null
        return sideJumped
    }
}

/** A rail row's Right (acts like OK) or the rail's Left (closes): on press, or on release when [sides] (#129, see RailKeys). */
fun KeyEvent.railSide(key: Key, sides: Boolean): Boolean =
    this.key == key && type == (if (sides) KeyEventType.KeyUp else KeyEventType.KeyDown) && (sides || nativeKeyEvent.repeatCount == 0 || key == Key.DirectionRight)

/** [keys] and [starts] as in [RailKeys]; scrolls the target into view if needed, then focuses it cleanly. */
@Composable
fun rememberRailKeys(state: LazyListState, keys: List<String>, starts: List<Int>, both: Boolean = false): RailKeys {
    val scope = rememberCoroutineScope()
    val k = remember(state, scope) { RailKeys(state, scope) }
    k.keys = keys; k.starts = starts; k.holdJump = com.matflixtv.app.ui.LocalRailHoldJump.current; k.holdSides = com.matflixtv.app.ui.LocalRailHoldSides.current || both; k.holdBoth = both
    DisposableEffect(k) { onDispose { k.cancelScroll() } }
    LaunchedEffect(k.jumpKey) {
        val target = k.jumpKey ?: return@LaunchedEffect
        val idx = k.keys.indexOf(target)
        if (idx >= 0 && state.layoutInfo.visibleItemsInfo.none { it.index == idx }) {
            state.scrollToItem((idx - 3).coerceAtLeast(0))
        }
        withFrameNanos { }
        runCatching { k.jumpFocus.requestFocus() }
        k.jumpKey = null
    }
    return k
}
