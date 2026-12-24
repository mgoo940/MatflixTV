package com.matflixtv.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import com.matflixtv.app.R
import com.matflixtv.app.data.settings.TopMenuDim
import com.matflixtv.app.data.settings.TopMenuStyle
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.glass

/**
 * Celestial Glass and Liquid Glass's top bar (1.3): the app's logo on the left, the tabs in a centred pill, the clock on its own
 * on the right with the playlist and ping under it, over a top-down dim. [onHighlightOpen] opens a tab the user rests on.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun GlassTopBar(
    selected: Tab, onSelect: (Tab) -> Unit, modifier: Modifier = Modifier, selectedFocus: FocusRequester? = null,
    showClock: Boolean, showDate: Boolean, pingMs: Int?, tabs: List<Tab>, names: Map<String, String>,
    style: TopMenuStyle, dim: TopMenuDim, openOnHighlight: Boolean, playlist: String?, onHighlightOpen: (Tab) -> Unit = onSelect,
) {
    val shade = if (dim == TopMenuDim.STRONG) .6f else .35f
    Box(
        modifier.fillMaxWidth().drawWithCache {
            // Up over the slot's 22dp top padding and past both sides, so it reads as a soft wash, not a band.
            // shortcut: draws a fixed 120dp past each side (screens' start padding is at most 50dp), fine at any TV width
            val up = 22.dp.toPx(); val side = 120.dp.toPx(); val down = 36.dp.toPx()
            val brush = Brush.verticalGradient(listOf(Color.Black.copy(alpha = shade), Color.Black.copy(alpha = shade * .6f), Color.Transparent), startY = -up, endY = size.height + down)
            onDrawBehind { drawRect(brush, Offset(-side, -up), Size(size.width + 2 * side, size.height + up + down)) }
        },
    ) {
        AppLogo(Modifier.align(Alignment.CenterStart).padding(start = 12.dp).size(46.dp))

        val liquid = LocalGlassBackdrop.current != null
        var focusedTab by remember { mutableStateOf<Tab?>(null) }
        // Resting half a second opens the tab; moving on first cancels it (the effect restarts with the new tab).
        LaunchedEffect(focusedTab, openOnHighlight) {
            val t = focusedTab ?: return@LaunchedEffect
            if (!openOnHighlight || t == selected || t == Tab.SEARCH || t == Tab.SETTINGS) return@LaunchedEffect
            delay(500)
            onHighlightOpen(t)
        }
        Row(
            Modifier.align(Alignment.Center).onFocusChanged { if (!it.hasFocus) focusedTab = null }.focusProperties { enter = { selectedFocus ?: FocusRequester.Default } }.focusGroup()
                .then(if (liquid) Modifier.glass(RoundedCornerShape(22.dp)) else Modifier.background(Color(0x1AFFFFFF), RoundedCornerShape(22.dp)))
                .padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { t ->
                FocusBox(onClick = { onSelect(t) }, onFocused = { focusedTab = t },
                    modifier = (if (t == selected && selectedFocus != null) Modifier.focusRequester(selectedFocus) else Modifier)) { f ->
                    val fg = when { f -> Color.Black; t == selected -> Color.White; else -> LocalTheme.current.colors.muted }
                    val name = names[t.name] ?: stringResource(t.labelRes)
                    val iconOnly = style == TopMenuStyle.ICON || (style == TopMenuStyle.ICON_NAME && (t == Tab.SEARCH || t == Tab.SETTINGS))
                    Row(
                        Modifier.clip(RoundedCornerShape(15.dp))
                            .background(when { f -> Color.White; t == selected -> Color(0x1FFFFFFF); else -> Color.Transparent })
                            .padding(horizontal = if (iconOnly) 9.dp else 13.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (style != TopMenuStyle.NAME) Icon(painterResource(t.icon), contentDescription = if (iconOnly) name else null, tint = fg, modifier = Modifier.size(14.dp))
                        if (!iconOnly) Text(if (style == TopMenuStyle.NAME) name else "  $name", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = fg,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
                    }
                }
            }
        }

        Column(Modifier.align(Alignment.CenterEnd), horizontalAlignment = Alignment.End) {
            if (showClock || showDate) NavClock(showClock, showDate)
            val sub = listOfNotNull(playlist, pingMs?.let { pingLabel(it) }).joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, fontSize = 10.sp, color = LocalTheme.current.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 220.dp))
        }
    }
}
