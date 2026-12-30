package com.matflixtv.app.data.update

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.ui.AppLogo
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.theme.LocalTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val ModalScrimColor = Color(0xBD040814)
private val ModalSectionDivider = Color(0x1CFFFFFF)
private val ModalDividerColor = Color(0x26FFFFFF)
private val ModalIntroColor = Color(0xFFD6E2F5)
private val ModalBodyColor = Color(0xFFEAF0FA)

/**
 * Pure screen and dialog overlap gate for the What's New modal.
 *
 * Never interrupts onboarding ([Screen.Setup]), initial loading ([Screen.Loading]), fullscreen
 * playback ([Screen.Player]), multi-watch ([Screen.MultiWatch]), settings ([Screen.Settings]),
 * or detail/match overlays; and never overlaps higher-priority prompts (subscription expiry or
 * renewal, Stremio session expiry, app update prompt, parental PIN, pairing, or recording prompts).
 */
internal fun canShowWhatsNewDialog(
    top: Screen,
    hasSubscriptionPrompt: Boolean = false,
    hasStremioPrompt: Boolean = false,
    hasUpdatePrompt: Boolean = false,
    hasParentalPrompt: Boolean = false,
    hasPairingPrompt: Boolean = false,
    hasRecordingPrompt: Boolean = false,
): Boolean {
    if (
        hasSubscriptionPrompt ||
        hasStremioPrompt ||
        hasUpdatePrompt ||
        hasParentalPrompt ||
        hasPairingPrompt ||
        hasRecordingPrompt
    ) {
        return false
    }
    return when (top) {
        Screen.Home,
        Screen.Live,
        Screen.Vod,
        Screen.Search,
        Screen.Recordings,
        Screen.Sports,
        -> true
        Screen.Loading,
        is Screen.Setup,
        is Screen.Settings,
        is Screen.Player,
        is Screen.MultiWatch,
        is Screen.Detail,
        is Screen.Person,
        is Screen.SportsMatch,
        -> false
    }
}

/** Vertical scroll distance in pixels for TV D-pad and page navigation keys inside scrollable modal dialogs. */
internal fun modalScrollKeyStep(key: Key): Float? = when (key) {
    Key.DirectionDown -> 140f
    Key.PageDown -> 280f
    Key.DirectionUp -> -140f
    Key.PageUp -> -280f
    else -> null
}

/**
 * Shared D-pad vertical scrolling key handler for modal dialogs whose body may exceed the viewport height.
 *
 * Smoothly scrolls [scrollState] on Up/Down/PageUp/PageDown while keeping focus anchored on the dialog's
 * footer controls. Pass [consumeHorizontal] = true for single-button dialogs (such as [WhatsNewDialog])
 * and false for multi-button dialogs so Left/Right continue moving between footer buttons.
 */
internal fun handleModalScrollKey(
    event: androidx.compose.ui.input.key.KeyEvent,
    scrollState: ScrollState,
    scope: CoroutineScope,
    consumeHorizontal: Boolean = false,
): Boolean {
    val step = modalScrollKeyStep(event.key)
    return when {
        step != null -> {
            if (event.type == KeyEventType.KeyDown && scrollState.maxValue > 0) {
                scope.launch { scrollState.animateScrollBy(step) }
            }
            true
        }
        consumeHorizontal && (event.key == Key.DirectionLeft || event.key == Key.DirectionRight) -> true
        else -> false
    }
}

/**
 * Centrally positioned TV-friendly What's New modal dialog.
 *
 * Scales cleanly across 720p, 1080p, and 4K displays (~70% width, capped at 80% height), keeps
 * the header and primary Continue button pinned while scrolling long release notes smoothly via
 * D-pad Up/Down, and restores the previously focused Android view on dismissal.
 */
@Composable
fun WhatsNewDialog(
    notes: ReleaseNotes,
    onDismiss: () -> Unit,
) {
    val theme = LocalTheme.current.colors
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val continueFocus = remember { FocusRequester() }
    val hostView = LocalView.current
    val previousFocusedView = remember(hostView) { hostView.rootView?.findFocus() }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                if (previousFocusedView != null && previousFocusedView.isAttachedToWindow) {
                    previousFocusedView.requestFocus()
                }
            }
        }
    }

    LaunchedEffect(notes.version) {
        for (i in 0 until 12) {
            withFrameNanos { }
            if (runCatching { continueFocus.requestFocus() }.isSuccess) break
        }
    }

    val surfaceTop = remember(theme.bg, theme.vodBg) {
        val base = theme.bg.firstOrNull() ?: theme.vodBg
        Color(
            red = (base.red * 0.65f + 0.05f).coerceIn(0f, 1f),
            green = (base.green * 0.65f + 0.08f).coerceIn(0f, 1f),
            blue = (base.blue * 0.72f + 0.14f).coerceIn(0f, 1f),
            alpha = 0.96f,
        )
    }
    val surfaceBottom = remember(theme.bg, theme.vodBg) {
        val base = theme.bg.lastOrNull() ?: theme.vodBg
        Color(
            red = (base.red * 0.45f + 0.03f).coerceIn(0f, 1f),
            green = (base.green * 0.45f + 0.05f).coerceIn(0f, 1f),
            blue = (base.blue * 0.55f + 0.10f).coerceIn(0f, 1f),
            alpha = 0.97f,
        )
    }

    val handleScrollKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { event ->
        handleModalScrollKey(
            event = event,
            scrollState = scrollState,
            scope = scope,
            consumeHorizontal = true,
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(ModalScrimColor)
                .onPreviewKeyEvent(handleScrollKey)
                .testTag("whats_new_modal_backdrop"),
            contentAlignment = Alignment.Center,
        ) {
            val modalMaxHeight = (maxHeight * 0.80f).coerceAtLeast(360.dp)
            val dialogShape = RoundedCornerShape(16.dp)

            Column(
                modifier = Modifier
                    .fillMaxWidth(0.70f)
                    .widthIn(min = 480.dp, max = 920.dp)
                    .heightIn(max = modalMaxHeight)
                    .clip(dialogShape)
                    .background(Brush.verticalGradient(listOf(surfaceTop, surfaceBottom)))
                    .border(1.5.dp, theme.accent.copy(alpha = 0.48f), dialogShape)
                    .testTag("whats_new_modal_dialog"),
            ) {
                // Compact fixed header with Matflix TV branding, version heading, and intro
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 22.dp, end = 22.dp, top = 14.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AppLogo(Modifier.height(28.dp))

                    Text(
                        text = notes.heading,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        modifier = Modifier.testTag("whats_new_heading"),
                    )

                    notes.intro?.takeIf { it.isNotBlank() }?.let { intro ->
                        Text(
                            text = intro,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = ModalIntroColor,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(ModalDividerColor),
                )

                // Scrollable structured release notes body using compact headings and subtle dividers
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 22.dp, vertical = 10.dp)
                        .testTag("whats_new_scroll_body"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    notes.sections.forEachIndexed { index, section ->
                        if (index > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(ModalSectionDivider),
                            )
                        }
                        ReleaseNoteSectionBlock(section = section, accent = theme.accent)
                    }

                    notes.footer?.takeIf { it.isNotBlank() }?.let { footer ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(ModalSectionDivider),
                        )
                        Text(
                            text = footer,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = ModalIntroColor,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(ModalDividerColor),
                )

                // Compact fixed bottom action bar — Continue stays always visible and focused
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (scrollState.maxValue > 0) {
                        Text(
                            text = stringResource(R.string.whats_new_scroll_hint),
                            fontSize = 11.sp,
                            color = theme.muted,
                        )
                    } else {
                        Spacer(Modifier.size(1.dp))
                    }

                    val buttonShape = RoundedCornerShape(10.dp)
                    FocusBox(
                        onClick = onDismiss,
                        modifier = Modifier
                            .focusRequester(continueFocus)
                            .onPreviewKeyEvent(handleScrollKey)
                            .testTag("whats_new_continue_button"),
                    ) { focused ->
                        Box(
                            modifier = Modifier
                                .heightIn(min = 38.dp)
                                .widthIn(min = 120.dp)
                                .clip(buttonShape)
                                .background(
                                    if (focused) theme.accent else theme.accent.copy(alpha = 0.72f),
                                )
                                .border(
                                    width = if (focused) 2.dp else 1.dp,
                                    color = if (focused) Color.White else Color.White.copy(alpha = 0.35f),
                                    shape = buttonShape,
                                )
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.whats_new_continue),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseNoteSectionBlock(
    section: ReleaseNoteSection,
    accent: Color,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.20f))
                    .border(1.dp, accent.copy(alpha = 0.50f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                ReleaseNoteSectionIcon(
                    icon = section.icon,
                    tint = Color.White,
                    modifier = Modifier.size(12.dp),
                )
            }
            Text(
                text = section.title,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
        }

        Column(
            modifier = Modifier.padding(start = 30.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            section.items.forEach { item ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .size(4.dp)
                            .clip(CircleShape)
                            .background(accent),
                    )
                    Text(
                        text = item,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = ModalBodyColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReleaseNoteSectionIcon(
    icon: ReleaseNoteIcon,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val stroke = Stroke(
            width = size.minDimension * 0.13f,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round,
        )
        val w = size.width
        val h = size.height
        when (icon) {
            ReleaseNoteIcon.MOVIES_SERIES -> {
                // Film clapper / play frame
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.18f),
                    size = Size(w * 0.76f, h * 0.64f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
                    style = stroke,
                )
                val play = Path().apply {
                    moveTo(w * 0.42f, h * 0.36f)
                    lineTo(w * 0.64f, h * 0.50f)
                    lineTo(w * 0.42f, h * 0.64f)
                    close()
                }
                drawPath(play, color = tint)
            }
            ReleaseNoteIcon.LIVE_TV -> {
                // TV screen with subtle broadcast arcs
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.24f),
                    size = Size(w * 0.76f, h * 0.54f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.34f, h * 0.88f), Offset(w * 0.66f, h * 0.88f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.36f, h * 0.12f), Offset(w * 0.50f, h * 0.24f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.64f, h * 0.12f), Offset(w * 0.50f, h * 0.24f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            ReleaseNoteIcon.LOADING -> {
                // Circular signal / refresh arc with centre dot
                drawArc(
                    color = tint,
                    startAngle = -60f,
                    sweepAngle = 285f,
                    useCenter = false,
                    topLeft = Offset(w * 0.14f, h * 0.14f),
                    size = Size(w * 0.72f, h * 0.72f),
                    style = stroke,
                )
                drawCircle(color = tint, radius = w * 0.10f, center = Offset(w * 0.50f, h * 0.50f))
            }
            ReleaseNoteIcon.SETUP -> {
                // Star / favourite setup badge
                val star = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    lineTo(w * 0.61f, h * 0.37f)
                    lineTo(w * 0.88f, h * 0.40f)
                    lineTo(w * 0.68f, h * 0.58f)
                    lineTo(w * 0.73f, h * 0.86f)
                    lineTo(w * 0.50f, h * 0.72f)
                    lineTo(w * 0.27f, h * 0.86f)
                    lineTo(w * 0.32f, h * 0.58f)
                    lineTo(w * 0.12f, h * 0.40f)
                    lineTo(w * 0.39f, h * 0.37f)
                    close()
                }
                drawPath(star, color = tint, style = stroke)
            }
            ReleaseNoteIcon.STREMIO -> {
                // Linked nodes / diamond stream emblem
                val diamond = Path().apply {
                    moveTo(w * 0.50f, h * 0.12f)
                    lineTo(w * 0.88f, h * 0.50f)
                    lineTo(w * 0.50f, h * 0.88f)
                    lineTo(w * 0.12f, h * 0.50f)
                    close()
                }
                drawPath(diamond, color = tint, style = stroke)
                drawCircle(color = tint, radius = w * 0.12f, center = Offset(w * 0.50f, h * 0.50f))
            }
            ReleaseNoteIcon.STABILITY -> {
                // Shield with checkmark
                val shield = Path().apply {
                    moveTo(w * 0.50f, h * 0.10f)
                    lineTo(w * 0.84f, h * 0.24f)
                    lineTo(w * 0.84f, h * 0.52f)
                    quadraticTo(w * 0.84f, h * 0.78f, w * 0.50f, h * 0.90f)
                    quadraticTo(w * 0.16f, h * 0.78f, w * 0.16f, h * 0.52f)
                    lineTo(w * 0.16f, h * 0.24f)
                    close()
                }
                drawPath(shield, color = tint, style = stroke)
                val check = Path().apply {
                    moveTo(w * 0.34f, h * 0.52f)
                    lineTo(w * 0.46f, h * 0.64f)
                    lineTo(w * 0.68f, h * 0.40f)
                }
                drawPath(check, color = tint, style = stroke)
            }
            ReleaseNoteIcon.GENERAL -> {
                // Sparkle diamond
                drawCircle(color = tint, radius = w * 0.34f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawCircle(color = tint, radius = w * 0.10f, center = Offset(w * 0.50f, h * 0.50f))
            }
        }
    }
}
