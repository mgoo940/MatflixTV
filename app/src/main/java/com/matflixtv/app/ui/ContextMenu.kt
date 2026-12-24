package com.matflixtv.app.ui

import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import com.matflixtv.app.ui.theme.LocalTheme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Text

/** A small D-pad menu in a dialog; Back dismisses it. Picking an item does not dismiss by itself. */
@Composable
fun ContextMenu(title: String, items: List<Pair<String, () -> Unit>>, onDismiss: () -> Unit) = ContextMenu(title, items, 0, onDismiss)

/** As above, with focus starting on item [focusIndex]. */
@Composable
fun ContextMenu(title: String, items: List<Pair<String, () -> Unit>>, focusIndex: Int, onDismiss: () -> Unit) = ContextMenu(title, items, focusIndex, emptySet(), onDismiss)

/** [more]: labels of items that open another menu (drawn with a ›). */
@Composable
fun ContextMenu(title: String, items: List<Pair<String, () -> Unit>>, focusIndex: Int, more: Set<String>, onDismiss: () -> Unit) {
    MenuFrame(title, onDismiss) { first ->
        items.forEachIndexed { i, (label, action) ->
            MenuItem(label, if (i == focusIndex) Modifier.focusRequester(first) else Modifier, more = label in more, onClick = action)
        }
    }
}

/**
 * Where menus open: null = a centred dialog; else a popup whose bottom-left corner is this far from the screen's
 * (the live overlay's settings button, #28). Prompts stay dialogs: a text field's keyboard belongs to a dialog window.
 */
val LocalMenuAnchor = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.ui.unit.IntOffset?> { null }

/** A one-field prompt (rename, new category). Save passes the trimmed text, which may be empty. */
@Composable
fun TextPrompt(title: String, initial: String, hint: String, onSave: (String) -> Unit, keyboard: androidx.compose.ui.text.input.KeyboardType = androidx.compose.ui.text.input.KeyboardType.Text, secret: Boolean = false, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    androidx.compose.runtime.CompositionLocalProvider(LocalMenuAnchor provides null) { MenuFrame(title, onDismiss) { first ->
        Field(hint, text, keyboard, secret, modifier = Modifier.focusRequester(first)) { text = it }
        MenuItem(stringResource(R.string.live_save), Modifier) { onSave(text.trim()) }
        MenuItem(stringResource(R.string.live_cancel), Modifier, onClick = onDismiss)
    } }
}

/** Drawn left of the title in the side panel, e.g. the channel's logo in its menu (user, 21 Dec). */
val LocalMenuIcon = androidx.compose.runtime.compositionLocalOf<(@Composable () -> Unit)?> { null }

private val OK_KEYS = setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

@Composable
internal fun MenuFrame(title: String, onDismiss: () -> Unit, /** Beside the list, e.g. a picture of the highlighted choice. */ side: (@Composable () -> Unit)? = null, content: @Composable (FocusRequester) -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    // A long OK opens this menu while the button is still down: its repeats and release must not pick an item.
    // OK counts only from the first fresh press after opening.
    var armed by remember { mutableStateOf(false) }
    val anchor = LocalMenuAnchor.current
    val body = @Composable {
        Column(
            Modifier.onPreviewKeyEvent { e ->
                if (armed || e.key !in OK_KEYS) return@onPreviewKeyEvent false
                if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) { armed = true; false } else true
            }.width(420.dp)
                // A popup isn't kept on screen as a dialog is: a long list (catch-up) scrolls below the screen's top.
                .then(if (anchor != null) Modifier.heightIn(max = 540.dp - with(androidx.compose.ui.platform.LocalDensity.current) { (-anchor.y).toDp() } - 24.dp)
                    // A dialog taller than the screen (Guide time offset) ran to its edges: kept inside, title fixed, only the items scroll.
                    else Modifier.heightIn(max = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp - 64).dp))
                .clip(RoundedCornerShape(12.dp)).background(Color(0xF2101A3A)).padding(20.dp),
        ) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = LocalTheme.current.colors.muted, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 10.dp))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)) { content(first) } // compact: the channel menu's 13 items fit a 1080p screen unscrolled
        }
    }
    val withSide = @Composable {
        if (side == null) body()
        else androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) { body(); androidx.compose.foundation.layout.Spacer(Modifier.width(20.dp)); side() }
    }
    val glass = LocalTheme.current.id.let { it in setOf(com.matflixtv.app.data.settings.ThemeId.CELESTIAL_GLASS, com.matflixtv.app.data.settings.ThemeId.LIQUID_GLASS, com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q) }
    if (glass) SidePanel(onDismiss, side, okGuard = { e ->
        if (armed || e.key !in OK_KEYS) false
        else if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) { armed = true; false } else true
    }) {
        Row(Modifier.padding(start = 14.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            LocalMenuIcon.current?.let { androidx.compose.foundation.layout.Box(Modifier.padding(end = 12.dp).width(56.dp).then(Modifier.height(34.dp)), contentAlignment = Alignment.Center) { it() } }
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = LocalTheme.current.colors.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) { content(first) }
    }
    // With a side panel the dialog is wider than the platform's default width allows.
    else if (anchor == null) Dialog(onDismissRequest = onDismiss, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = side == null)) { withSide() }
    else Popup(Alignment.BottomStart, anchor, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) { withSide() }
}

/** User, 21 Dec (Celestial Glass, Liquid Glass, Celestial Q only): menus slide in as a full-height panel on the right; the picture stays visible on the left. */
@Composable
private fun SidePanel(onDismiss: () -> Unit, side: (@Composable () -> Unit)?, okGuard: (androidx.compose.ui.input.key.KeyEvent) -> Boolean,
                      body: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val slide = remember { androidx.compose.animation.core.Animatable(1f) } // 1 = off to the right, 0 = in place
    LaunchedEffect(Unit) { slide.animateTo(0f, androidx.compose.animation.core.tween(220)) }
    Dialog(onDismissRequest = onDismiss, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Row(Modifier.fillMaxSize()) {
            // Touch: a tap beside the panel closes it (not focusable, so the D-pad can't land here).
            androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxHeight()
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }, contentAlignment = Alignment.CenterEnd) {
                if (side != null) androidx.compose.foundation.layout.Box(Modifier.padding(end = 24.dp)) { side() }
            }
            Column(Modifier.layout { m, c -> val pl = m.measure(c); layout(pl.width, pl.height) { pl.place((pl.width * slide.value).toInt(), 0) } }
                .onPreviewKeyEvent(okGuard).width(460.dp).fillMaxHeight().background(Color(0xF7101A3A))
                .padding(horizontal = 28.dp, vertical = 36.dp), content = body)
        }
    }
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun MenuItem(label: String, modifier: Modifier, enabled: Boolean = true, more: Boolean = false, /** A second, smaller line. */ note: String? = null,
                      /** A highlighted tag after the label, e.g. NEW! */ badge: String? = null, onFocused: () -> Unit = {}, onClick: () -> Unit) {
    // Disabled: still focusable so it reads as unavailable, greyed, OK does nothing.
    FocusBox(onClick = { if (enabled) onClick() }, modifier = modifier, onFocused = onFocused) { f ->
        val fg = if (!enabled) Color(0x80FFFFFF).let { if (f) Color(0x99000000) else it } else if (f) Color.Black else Color.White
        // The menu's first focus lands before the dialog has its size, so a current choice far down a long list (Audio sync)
        // stayed below the edge: scroll to it once laid out.
        val bring = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
        if (f) LaunchedEffect(Unit) { withFrameNanos { }; bring.bringIntoView() }
        Row(Modifier.fillMaxWidth().bringIntoViewRequester(bring).clip(RoundedCornerShape(8.dp)).background(if (f) Color.White else Color.Transparent)
            .padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                Text(label, fontSize = 15.sp, color = fg)
                if (note != null) Text(note, fontSize = 12.sp, color = fg.copy(alpha = .7f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            if (badge != null) Text(badge, fontSize = 11.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = Color.Black,
                modifier = Modifier.padding(start = 12.dp).background(Color(0xFFFFC83D), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
            if (more) Text("›", fontSize = 18.sp, color = fg, modifier = Modifier.padding(start = 12.dp))
        }
    }
}
