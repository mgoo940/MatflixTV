package com.matflixtv.app.ui

import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import kotlinx.coroutines.withTimeoutOrNull
import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.LocalTheme

import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Icon
import kotlinx.coroutines.delay
import com.matflixtv.app.R
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.composed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.heightIn
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun keepOrFirst(current: com.matflixtv.app.data.db.CategoryEntity?, list: List<com.matflixtv.app.data.db.CategoryEntity>, preferId: Long? = null) =
    list.firstOrNull { it.id == current?.id } ?: list.firstOrNull { it.id == preferId } ?: list.firstOrNull()

enum class Tab(val label: String, @androidx.annotation.DrawableRes val icon: Int, @androidx.annotation.StringRes val labelRes: Int) {
    SEARCH("Search", R.drawable.ic_tab_search, R.string.live_tab_search), LIVE("TV Guide", R.drawable.ic_tab_live, R.string.live_tab_live), MOVIES("Movies", R.drawable.ic_tab_movies, R.string.live_tab_movies),
    SERIES("Series", R.drawable.ic_tab_series, R.string.live_tab_series), RECORDINGS("Recordings", R.drawable.ic_tab_recordings, R.string.live_tab_recordings),
    SPORTS("SportsHub", R.drawable.ic_tab_sports, R.string.live_tab_sports), SETTINGS("Settings", R.drawable.ic_tab_settings, R.string.live_tab_settings),
    /** 1.3: the glass themes' Home; never in the other themes' menus ([visibleTabs] leaves it out). */
    HOME("Home", R.drawable.ic_tab_home, R.string.live_tab_home),
}

/** The main menu's entries: Recordings only while recording is switched on, SportsHub unless hidden in its settings. */
/** Movies & Series › Show Movies & Series tabs (#95), kept in step with the setting by MainActivity. */
var vodTabsOn by androidx.compose.runtime.mutableStateOf(true)

fun visibleTabs(recordingOn: Boolean, sportsOn: Boolean = false): List<Tab> =
    Tab.entries.filter { it != Tab.HOME && (it != Tab.RECORDINGS || recordingOn) && (it != Tab.SPORTS || sportsOn) && (vodTabsOn || (it != Tab.MOVIES && it != Tab.SERIES)) }

/** A D-pad focusable, OK-clickable box that tells its content whether it has focus. */
@Composable
fun FocusBox(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    // Touch (#29): a tap doesn't move focus, so take it first, as OK would find it (a no-op on a TV, where OK comes from focus).
    // In touch mode Compose 1.7's clickable can't take focus at all, so a tap that left focus elsewhere still runs onFocused:
    // focus-driven lists (Settings sections) follow the tap.
    val self = remember { FocusRequester() }
    Box(
        modifier
            .focusRequester(self)
            .onFocusChanged { if (it.isFocused != focused) { focused = it.isFocused; if (focused) onFocused() } }
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = { runCatching { self.requestFocus() }; if (!focused) onFocused(); onClick() }),
    ) { content(focused) }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun TopNav(selected: Tab, onSelect: (Tab) -> Unit, modifier: Modifier = Modifier, selectedFocus: FocusRequester? = null, showClock: Boolean = true,
           showDate: Boolean = false, pingMs: Int? = null, tabs: List<Tab> = visibleTabs(false), playlist: String? = null) {
    // Entering the menu from below lands on the current tab, not the nearest one.
    Row(
        modifier.focusProperties { enter = { selectedFocus ?: FocusRequester.Default } }.focusGroup()
            // Liquid Glass: the nav sits in a glass pill (no-op in other themes).
            .glass(RoundedCornerShape(22.dp)).padding(if (LocalGlassBackdrop.current != null) 5.dp else 0.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Teletext: square blocks in the theme's yellow, as a teletext page would draw them.
        val tt = LocalTheme.current.id == com.matflixtv.app.data.settings.ThemeId.TELETEXT
        val tc = LocalTheme.current.colors
        tabs.forEach { t ->
            FocusBox(onClick = { onSelect(t) }, modifier = if (t == selected && selectedFocus != null) Modifier.focusRequester(selectedFocus) else Modifier) { f ->
                val fg = when { f -> if (tt) tc.onFocus else Color.Black; t == selected -> Color.White; else -> LocalTheme.current.colors.muted }
                Row(
                    Modifier.clip(if (tt) androidx.compose.ui.graphics.RectangleShape else RoundedCornerShape(15.dp))
                        .background(when { f -> if (tt) tc.focus else Color.White; t == selected -> if (tt) tc.cell else Color(0x1FFFFFFF); else -> Color.Transparent })
                        .padding(horizontal = 13.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(t.icon), contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
                    Text("  " + stringResource(t.labelRes), fontSize = 12.sp, fontWeight = FontWeight.Medium, color = fg)
                }
            }
        }
        playlist?.let { Text(it, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = LocalTheme.current.colors.muted, maxLines = 1,
            // Takes what's left after the clock and ping, so a long name shortens instead of pushing the ping off the screen.
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(start = 14.dp)) }
        if (showClock || showDate) NavClock(showClock, showDate)
        pingMs?.let { Text(pingLabel(it), fontSize = 12.sp, fontWeight = FontWeight.Medium, color = LocalTheme.current.colors.muted, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 14.dp)) }
    }
}

/** TV Friend: the tabs as a column of icons down the left edge; the current one is lit, the focused one in a pale circle. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun SideNav(selected: Tab, onSelect: (Tab) -> Unit, modifier: Modifier = Modifier, selectedFocus: FocusRequester? = null, tabs: List<Tab> = visibleTabs(false)) {
    androidx.compose.foundation.layout.Column(
        modifier.focusProperties { enter = { selectedFocus ?: FocusRequester.Default } }.focusGroup(),
        verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally, // 8 icons clear the logo above
    ) {
        val c = LocalTheme.current.colors
        tabs.forEachIndexed { i, t ->
            // Up/Down stop at the ends: they'd leave the column for whatever sits above or below (Movies' search bar).
            FocusBox(onClick = { onSelect(t) }, modifier = (if (t == selected && selectedFocus != null) Modifier.focusRequester(selectedFocus) else Modifier)
                .focusProperties { if (i == 0) up = FocusRequester.Cancel; if (i == tabs.lastIndex) down = FocusRequester.Cancel }) { f ->
                Box(Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).background(if (f) c.focus else Color.Transparent), contentAlignment = Alignment.Center) {
                    Icon(painterResource(t.icon), contentDescription = stringResource(t.labelRes), modifier = Modifier.size(20.dp),
                        tint = when { f -> c.onFocus; t == selected -> Color.White; else -> c.muted })
                }
            }
        }
    }
}

/** Its own composable, so the minute tick recomposes only this Text, not the nav. */
@Composable
internal fun NavClock(showClock: Boolean, showDate: Boolean) {
    val now by produceState(System.currentTimeMillis()) {
        while (true) { delay(60_000 - System.currentTimeMillis() % 60_000); value = System.currentTimeMillis() }
    }
    Text(listOfNotNull(clockTime(now).takeIf { showClock }, dayDate(now).takeIf { showDate }).joinToString(" "), fontSize = 12.sp, fontWeight = FontWeight.Medium,
        color = Color.White, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 14.dp))
}

// shortcut: global, not state; screens pick it up on their next recomposition (clock ticks each minute)
@Volatile var use24Hour = true
/** #116: 11:20pm instead of 11.20pm, and 12/13 instead of 13/12 (same shortcut as [use24Hour]). */
@Volatile var clockColon = false
@Volatile var dateFormat = com.matflixtv.app.data.settings.DateFormat.DM

private val clockDot = DateTimeFormatter.ofPattern("h.mma", Locale.UK)
private val clockColonF = DateTimeFormatter.ofPattern("h:mma", Locale.UK)
/** The 12-hour time pattern ("h.mm" or "h:mm"), for formatters that add a date. */
fun clock12Pattern() = if (clockColon) "h:mma" else "h.mma"
/** The chosen date pattern ("d/M", "d MMM yyyy", ...). */
fun shortDatePattern() = dateFormat.pattern
private val clock24 = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
fun clockTime(t: Long): String =
    (if (use24Hour) clock24 else if (clockColon) clockColonF else clockDot).format(Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault())).lowercase()

/** The weekday, then the date; a format with the whole weekday in it already has one. */
fun dayDatePattern(f: com.matflixtv.app.data.settings.DateFormat) = if (f.pattern.startsWith("EEEE")) f.pattern else "EEE " + f.pattern
private val day get() = DateTimeFormatter.ofPattern(dayDatePattern(dateFormat), Locale.UK)

/** Day and month names in the app's language (English keeps the UK forms). MainActivity sets it on every (re)start. */
var namesLocale: Locale = Locale.UK
/** "Fri 13/11", "Fri 13 Nov 2026", ... as Date format says. */
fun dayDate(t: Long): String = day.withLocale(namesLocale).format(Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault()))

/** "12 ms", or "offline" when the last check failed (-1). */
@Composable
fun pingLabel(ms: Int): String = if (ms < 0) stringResource(R.string.live_ping_offline) else stringResource(R.string.live_ping_ms, ms)

fun duration(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
}

private val OK_KEYS = setOf(android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)

/** OK held: the first auto-repeat (or a long-press flagged event) of an OK key going down. */
fun isLongOk(e: android.view.KeyEvent): Boolean =
    e.keyCode in OK_KEYS && e.action == android.view.KeyEvent.ACTION_DOWN && (e.repeatCount == 1 || e.isLongPress)

/** Long OK runs [action] and swallows the rest of that press (repeats and key-up), so the normal click doesn't fire too. */
fun Modifier.onLongOk(action: () -> Unit): Modifier = composed {
    var swallowing by remember { mutableStateOf(false) }
    val latest by androidx.compose.runtime.rememberUpdatedState(action)
    // Touch (#29): a long press is hold OK. Initial pass, so its lift is consumed before the click inside sees it.
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            // Lifted, or moved (a scroll), before the timeout: not a long press.
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var e: androidx.compose.ui.input.pointer.PointerEvent
                do { e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial) }
                while (e.changes.any { it.pressed && (it.position - down.position).getDistance() < viewConfiguration.touchSlop })
                e
            }
            if (up == null) {
                latest()
                do {
                    val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    e.changes.forEach { it.consume() }
                } while (e.changes.any { it.pressed })
            }
        }
    }.onPreviewKeyEvent { k ->
        val e = k.nativeKeyEvent
        when {
            isLongOk(e) -> { swallowing = true; action(); true }
            swallowing && e.keyCode in OK_KEYS -> { if (e.action == android.view.KeyEvent.ACTION_UP) swallowing = false; true }
            else -> false
        }
    }
}

/**
 * Computes the next D-pad focus key after removing the card at [removedIndex] in [removedRowKey]
 * from [rows] (`rowKey to orderedCardKeys` captured immediately before removal).
 *
 * - If the row still has cards after removal: selects the next card sliding into [removedIndex],
 *   or the previous card if the last item in the row was removed.
 * - If the row becomes empty: selects the first card of the next non-empty row below, else the
 *   previous non-empty row above, else [fallbackKey].
 */
fun resolveFocusKeyAfterRemoval(
    rows: List<Pair<String, List<String>>>,
    removedRowKey: String,
    removedIndex: Int,
    fallbackKey: String? = null,
): String? {
    val rowIdx = rows.indexOfFirst { it.first == removedRowKey }
    if (rowIdx < 0) return rows.firstOrNull { it.second.isNotEmpty() }?.second?.firstOrNull() ?: fallbackKey
    val keys = rows[rowIdx].second
    if (removedIndex !in keys.indices) return keys.firstOrNull() ?: fallbackKey
    val remaining = keys.filterIndexed { i, _ -> i != removedIndex }
    if (remaining.isNotEmpty()) {
        return remaining[removedIndex.coerceAtMost(remaining.lastIndex)]
    }
    for (r in (rowIdx + 1) until rows.size) {
        rows[r].second.firstOrNull()?.let { return it }
    }
    for (r in (rowIdx - 1) downTo 0) {
        rows[r].second.firstOrNull()?.let { return it }
    }
    return fallbackKey
}

/** Computes the next focus index inside a single list/grid after removing [removedIndex], or null if empty. */
fun resolveFocusIndexAfterRemoval(remainingSize: Int, removedIndex: Int): Int? =
    if (remainingSize <= 0) null else removedIndex.coerceIn(0, remainingSize - 1)

/** A touch tap (a still finger lifted), for what a remote reaches by a key with no click of its own. Not consumed. */
fun Modifier.onTouchTap(action: (Offset) -> Unit): Modifier = composed {
    val act by androidx.compose.runtime.rememberUpdatedState(action)
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            while (true) {
                val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (c.isConsumed || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                if (!c.pressed) { act(c.position); return@awaitEachGesture }
            }
        }
    }
}

/**
 * Touch stand-in for the D-pad: every 48dp of drag along an allowed axis calls [onStep] with the finger's direction
 * (dx or dy is -1/1). Once locked to an axis it consumes the touch, so it never also clicks or scrolls; a drag along
 * a disallowed axis is left alone (a list under it still scrolls).
 */
fun Modifier.onSwipe(horizontal: Boolean = true, vertical: Boolean = true, onStep: (dx: Int, dy: Int) -> Unit): Modifier = composed {
    val step by androidx.compose.runtime.rememberUpdatedState(onStep)
    pointerInput(horizontal, vertical) {
        val stepPx = 48.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var total = Offset.Zero
            var axis = 0 // 0 undecided, 1 horizontal, 2 vertical
            while (true) {
                val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (!c.pressed) return@awaitEachGesture
                total += c.positionChange()
                if (axis == 0 && total.getDistance() > viewConfiguration.touchSlop) {
                    axis = if (kotlin.math.abs(total.x) > kotlin.math.abs(total.y)) 1 else 2
                    if (if (axis == 1) !horizontal else !vertical) return@awaitEachGesture
                }
                if (axis == 0) continue
                c.consume()
                val along = if (axis == 1) total.x else total.y
                if (kotlin.math.abs(along) >= stepPx) {
                    val d = if (along > 0) 1 else -1
                    if (axis == 1) step(d, 0) else step(0, d)
                    total = if (axis == 1) total.copy(x = along - d * stepPx) else total.copy(y = along - d * stepPx)
                }
            }
        }
    }
}

/** Touch never sends OK: a tap on a read-only-until-OK text field (one using [interaction]) opens it as OK does. */
@Composable
fun OpenOnTap(interaction: androidx.compose.foundation.interaction.InteractionSource, open: () -> Unit) {
    val o by androidx.compose.runtime.rememberUpdatedState(open)
    androidx.compose.runtime.LaunchedEffect(interaction) {
        interaction.interactions.collect { if (it is androidx.compose.foundation.interaction.PressInteraction.Release) o() }
    }
}

/** The app's transparent Matflix TV logo (res/drawable-nodpi/logo.png); size it by height. */
@Composable
fun AppLogo(modifier: Modifier = Modifier, onLight: Boolean = false) =
    androidx.compose.foundation.Image(
        painter = painterResource(R.drawable.logo),
        contentDescription = stringResource(R.string.app_name),
        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
        modifier = modifier,
    )

/** The small bottom information bar ("Press ↩ to exit application", "5 channels hidden"); the caller places and times it. */
@Composable
fun InfoBar(text: AnnotatedString, modifier: Modifier = Modifier) = Text(text, fontSize = 14.sp, color = Color.White,
    modifier = modifier.background(Color(0xCC1A1C24), RoundedCornerShape(20.dp)).padding(horizontal = 20.dp, vertical = 9.dp))

@Composable
fun InfoBar(text: String, modifier: Modifier = Modifier) = InfoBar(AnnotatedString(text), modifier)

/**
 * Text cut to [maxLines] that, when it's longer, scrolls slowly down to its end and back, pausing at each end, so a long
 * programme description can be read in the guide's header without being cut off.
 */
@androidx.compose.runtime.Composable
fun ScrollingText(text: String, maxLines: Int, fontSize: androidx.compose.ui.unit.TextUnit, lineHeight: androidx.compose.ui.unit.TextUnit,
                  color: androidx.compose.ui.graphics.Color, modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    val maxHeight = with(androidx.compose.ui.platform.LocalDensity.current) { (lineHeight * maxLines).toDp() }
    val pause = LocalDescScrollMs.current
    androidx.compose.runtime.LaunchedEffect(text, scroll.maxValue, pause) {
        scroll.scrollTo(0)
        val px = scroll.maxValue
        if (px <= 0) return@LaunchedEffect
        val ms = (px * SCROLL_MS_PER_PX).toInt()
        while (true) {
            kotlinx.coroutines.delay(pause)
            scroll.animateScrollTo(px, androidx.compose.animation.core.tween(ms, easing = androidx.compose.animation.core.LinearEasing))
            kotlinx.coroutines.delay(pause)
            scroll.animateScrollTo(0, androidx.compose.animation.core.tween(600))
        }
    }
    androidx.compose.foundation.layout.Box(modifier.heightIn(max = maxHeight).clipToBounds().verticalScroll(scroll, enabled = false)) {
        androidx.tv.material3.Text(text, fontSize = fontSize, lineHeight = lineHeight, color = color)
    }
}

private const val SCROLL_MS_PER_PX = 25f

/**
 * One line that, when longer than its space, scrolls to its end and back, pausing at each end (user, 21 Dec: back and
 * forth rather than a marquee's wrap-around; a plain scroll, light on slow boxes and on every Android version).
 */
@androidx.compose.runtime.Composable
fun ScrollingLine(text: String, fontSize: androidx.compose.ui.unit.TextUnit, color: androidx.compose.ui.graphics.Color,
                  modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
                  fontWeight: androidx.compose.ui.text.font.FontWeight? = null,
                  lineHeight: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    val pause = LocalDescScrollMs.current
    androidx.compose.runtime.LaunchedEffect(text, scroll.maxValue, pause) {
        scroll.scrollTo(0)
        val px = scroll.maxValue
        if (px <= 0) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(pause)
            scroll.animateScrollTo(px, androidx.compose.animation.core.tween((px * LINE_MS_PER_PX).toInt(), easing = androidx.compose.animation.core.LinearEasing))
            kotlinx.coroutines.delay(pause)
            scroll.animateScrollTo(0, androidx.compose.animation.core.tween((px * LINE_MS_PER_PX).toInt(), easing = androidx.compose.animation.core.LinearEasing))
        }
    }
    androidx.compose.foundation.layout.Box(modifier.clipToBounds().horizontalScroll(scroll, enabled = false)) {
        androidx.tv.material3.Text(text, fontSize = fontSize, lineHeight = lineHeight, fontWeight = fontWeight, color = color, maxLines = 1, softWrap = false)
    }
}

private const val LINE_MS_PER_PX = 12f

/** Appearance › Hide the menu until it's used: faded out (still focusable, so Up/Left reaches it) until it has focus. */
@Composable
fun Modifier.autoHide(on: Boolean, shown: Boolean): Modifier {
    val a by androidx.compose.animation.core.animateFloatAsState(if (!on || shown) 1f else 0f, label = "autoHide")
    return Modifier.graphicsLayer { alpha = a }.then(this)
}
