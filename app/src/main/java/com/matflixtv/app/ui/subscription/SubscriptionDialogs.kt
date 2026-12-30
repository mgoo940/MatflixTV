package com.matflixtv.app.ui.subscription

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.subscription.PendingRenewalNotification
import com.matflixtv.app.data.subscription.RenewalKind
import com.matflixtv.app.data.subscription.SubscriptionPrompt
import com.matflixtv.app.ui.AppViewModel
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.Spinner
import com.matflixtv.app.ui.theme.LocalTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val SubGreen = Color(0xFF22C55E)
internal val SubGreenTint = Color(0x2622C55E)
internal val SubAmber = Color(0xFFF59E0B)
internal val SubAmberTint = Color(0x26F59E0B)
internal val SubRed = Color(0xFFEF4444)
internal val SubRedTint = Color(0x26EF4444)
internal val SubGrey = Color(0xFF94A3B8)
internal val SubGreyTint = Color(0x2694A3B8)
private val DialogSurface = Color(0xF5101A3A)

/**
 * Subscription dialogues may only appear on browsing screens, never over fullscreen video playback,
 * multi-watch, initial loading, playlist setup, or settings sub-pages.
 */
fun isSubscriptionPromptAllowedScreen(top: Screen): Boolean = when (top) {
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
    is Screen.Detail,
    is Screen.Person,
    is Screen.Player,
    is Screen.SportsMatch,
    Screen.MultiWatch,
    -> false
}

fun formatSubscriptionDate(epochMs: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.UK): String =
    DateTimeFormatter.ofPattern("d MMM yyyy", locale)
        .format(Instant.ofEpochMilli(epochMs).atZone(zone))

fun formatLastCheckedTimestamp(epochMs: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.UK): String =
    DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", locale)
        .format(Instant.ofEpochMilli(epochMs).atZone(zone))

@Composable
fun formatRemainingLabel(daysRemaining: Int?, hoursRemaining: Int?): String = when {
    hoursRemaining != null && hoursRemaining <= 0 -> stringResource(R.string.sub_remaining_less_than_hour)
    hoursRemaining != null -> pluralStringResource(R.plurals.sub_hours, hoursRemaining, hoursRemaining)
    daysRemaining != null && daysRemaining > 0 -> pluralStringResource(R.plurals.sub_days, daysRemaining, daysRemaining)
    else -> stringResource(R.string.sub_remaining_none)
}

/** Global host placed in MainActivity's overlay stack; never renders during fullscreen playback. */
@Composable
fun SubscriptionPromptHost(app: AppViewModel, top: Screen) {
    if (!isSubscriptionPromptAllowedScreen(top)) return
    val prompt by app.subscriptionPrompt.collectAsState()
    val checkingIds by app.subscriptionCheckingIds.collectAsState()
    val dialogStatus by app.subscriptionDialogStatus.collectAsState()
    when (val p = prompt) {
        null -> Unit
        is SubscriptionPrompt.ExpiringSoon -> SubscriptionExpiringDialog(
            prompt = p,
            onRemindLater = { app.dismissSubscriptionPrompt(p) },
            onOk = { app.dismissSubscriptionPrompt(p) },
        )
        is SubscriptionPrompt.Expired -> SubscriptionExpiredDialog(
            prompt = p,
            checking = p.providerId in checkingIds,
            statusMessage = dialogStatus,
            onDismiss = { app.dismissSubscriptionPrompt(p) },
            onCheckSubscription = { app.recheckExpiredSubscription(p) },
        )
        is SubscriptionPrompt.Renewed -> SubscriptionRenewedDialog(
            notification = p.notification,
            onOk = { app.dismissSubscriptionPrompt(p) },
        )
    }
}

@Composable
fun SubscriptionExpiringDialog(
    prompt: SubscriptionPrompt.ExpiringSoon,
    onRemindLater: () -> Unit,
    onOk: () -> Unit,
) {
    val remaining = formatRemainingLabel(prompt.daysRemaining, prompt.hoursRemaining)
    val expiryFormatted = remember(prompt.expiryEpochMs) { formatSubscriptionDate(prompt.expiryEpochMs) }
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { primaryFocus.requestFocus() } }

    SubscriptionDialogFrame(
        accent = SubAmber,
        onDismiss = onRemindLater,
        testTagName = "sub_expiring_dialog",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(SubAmberTint)
                    .border(1.5.dp, SubAmber.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CalendarClockIcon(tint = SubAmber, modifier = Modifier.size(22.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.sub_expiring_title),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.testTag("sub_expiring_title"),
                )
                PlaylistTag(prompt.playlistName, prompt.username)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.sub_expiring_line1, remaining),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = Color.White,
            modifier = Modifier.testTag("sub_expiring_line1"),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.sub_expiry_date_line, expiryFormatted),
            fontSize = 14.sp,
            color = SubAmber,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.testTag("sub_expiring_date"),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.sub_expiring_contact),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = LocalTheme.current.colors.muted,
        )
        Spacer(Modifier.height(16.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogActionButton(
                label = stringResource(R.string.sub_remind_later),
                accent = SubAmber,
                primary = false,
                modifier = Modifier.testTag("sub_expiring_remind_later"),
                onClick = onRemindLater,
            )
            DialogActionButton(
                label = stringResource(R.string.sub_ok),
                accent = SubAmber,
                primary = true,
                modifier = Modifier.focusRequester(primaryFocus).testTag("sub_expiring_ok"),
                onClick = onOk,
            )
        }
    }
}

@Composable
fun SubscriptionExpiredDialog(
    prompt: SubscriptionPrompt.Expired,
    checking: Boolean,
    statusMessage: String?,
    onDismiss: () -> Unit,
    onCheckSubscription: () -> Unit,
) {
    val expiryFormatted = remember(prompt.expiryEpochMs) { prompt.expiryEpochMs?.let { formatSubscriptionDate(it) } }
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { primaryFocus.requestFocus() } }

    SubscriptionDialogFrame(
        accent = SubRed,
        onDismiss = onDismiss,
        testTagName = "sub_expired_dialog",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(SubRedTint)
                    .border(1.5.dp, SubRed.copy(alpha = 0.65f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                WarningIcon(tint = SubRed, modifier = Modifier.size(22.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.sub_expired_title),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.testTag("sub_expired_title"),
                )
                PlaylistTag(prompt.playlistName, prompt.username)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.sub_expired_line1),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = Color.White,
            modifier = Modifier.testTag("sub_expired_line1"),
        )
        if (expiryFormatted != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.sub_expiry_date_line, expiryFormatted),
                fontSize = 14.sp,
                color = SubRed,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("sub_expired_date"),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.sub_expired_contact),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = LocalTheme.current.colors.muted,
        )
        if (!statusMessage.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                statusMessage,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = SubAmber,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x26F59E0B))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("sub_expired_status_message"),
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogActionButton(
                label = stringResource(R.string.sub_dismiss),
                accent = SubRed,
                primary = false,
                modifier = Modifier.testTag("sub_expired_dismiss_button"),
                onClick = onDismiss,
            )
            DialogActionButton(
                label = if (checking) stringResource(R.string.sub_rechecking) else stringResource(R.string.sub_check_subscription),
                accent = SubRed,
                primary = true,
                busy = checking,
                modifier = Modifier.focusRequester(primaryFocus).testTag("sub_expired_check_button"),
                onClick = { if (!checking) onCheckSubscription() },
            )
        }
    }
}

@Composable
fun SubscriptionRenewedDialog(
    notification: PendingRenewalNotification,
    onOk: () -> Unit,
) {
    val prevFormatted = remember(notification.previousExpiryEpochMs) {
        notification.previousExpiryEpochMs?.let { formatSubscriptionDate(it) }
    }
    val newFormatted = remember(notification.newExpiryEpochMs) {
        notification.newExpiryEpochMs?.let { formatSubscriptionDate(it) }
    }
    val okFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { okFocus.requestFocus() } }

    SubscriptionDialogFrame(
        accent = SubGreen,
        onDismiss = onOk,
        testTagName = "sub_renewed_dialog",
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(42.dp).clip(CircleShape).background(SubGreenTint)
                    .border(2.dp, SubGreen.copy(alpha = 0.8f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CheckmarkIcon(tint = SubGreen, modifier = Modifier.size(22.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.sub_renewed_title),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.testTag("sub_renewed_title"),
                )
                PlaylistTag(notification.playlistName, null)
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(
                if (notification.kind == RenewalKind.EXTENDED) R.string.sub_renewed_extended
                else R.string.sub_renewed_reactivated,
            ),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = Color.White,
            modifier = Modifier.testTag("sub_renewed_message"),
        )
        notification.extensionLabel?.takeIf { it.isNotBlank() }?.let { duration ->
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(SubGreenTint)
                    .border(1.dp, SubGreen.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                    .padding(vertical = 10.dp, horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    duration,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = SubGreen,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("sub_renewed_duration"),
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        if (notification.kind == RenewalKind.EXTENDED) {
            if (prevFormatted != null) {
                Text(
                    stringResource(R.string.sub_prev_expiry_line, prevFormatted),
                    fontSize = 13.sp,
                    color = LocalTheme.current.colors.muted,
                    modifier = Modifier.testTag("sub_renewed_prev_expiry"),
                )
                Spacer(Modifier.height(3.dp))
            }
            if (newFormatted != null) {
                Text(
                    stringResource(R.string.sub_new_expiry_line, newFormatted),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier.testTag("sub_renewed_new_expiry"),
                )
            }
        } else if (newFormatted != null) {
            Text(
                stringResource(R.string.sub_expiry_date_line, newFormatted),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                modifier = Modifier.testTag("sub_renewed_new_expiry"),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.sub_renewed_thanks),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = LocalTheme.current.colors.muted,
        )
        Spacer(Modifier.height(16.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogActionButton(
                label = stringResource(R.string.sub_ok),
                accent = SubGreen,
                primary = true,
                modifier = Modifier.focusRequester(okFocus).testTag("sub_renewed_ok"),
                onClick = onOk,
            )
        }
    }
}

@Composable
private fun PlaylistTag(playlistName: String, username: String?) {
    val label = listOfNotNull(
        playlistName.takeIf { it.isNotBlank() },
        username?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    if (label.isNotEmpty()) {
        Text(
            label,
            fontSize = 12.sp,
            color = LocalTheme.current.colors.muted,
        )
    }
}

@Composable
private fun SubscriptionDialogFrame(
    accent: Color,
    onDismiss: () -> Unit,
    testTagName: String,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .widthIn(max = 400.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(DialogSurface)
                .border(1.5.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp)
                .testTag(testTagName),
        ) {
            content()
        }
    }
}

@Composable
private fun DialogActionButton(
    label: String,
    accent: Color,
    primary: Boolean,
    modifier: Modifier = Modifier,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    FocusBox(onClick = onClick, modifier = modifier) { focused ->
        val bg = when {
            focused -> Color.White
            primary -> accent.copy(alpha = 0.28f)
            else -> Color(0x1FFFFFFF)
        }
        val borderColor = when {
            focused -> Color.White
            primary -> accent.copy(alpha = 0.7f)
            else -> Color(0x33FFFFFF)
        }
        val fg = if (focused) Color.Black else Color.White
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .border(1.dp, borderColor, RoundedCornerShape(10.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (busy) {
                Spinner(size = 16.dp, color = fg)
            }
            Text(
                label,
                fontSize = 14.sp,
                fontWeight = if (primary || focused) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
            )
        }
    }
}

@Composable
private fun CalendarClockIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.semantics { contentDescription = "Subscription expiry reminder" }) {
        val stroke = Stroke(width = size.minDimension * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val pad = size.minDimension * 0.14f
        val top = size.height * 0.24f
        drawRoundRect(
            color = tint,
            topLeft = Offset(pad, top),
            size = Size(size.width - pad * 2, size.height - top - pad),
            cornerRadius = CornerRadius(size.minDimension * 0.12f),
            style = stroke,
        )
        drawLine(tint, Offset(pad, top + size.height * 0.22f), Offset(size.width - pad, top + size.height * 0.22f), stroke.width, StrokeCap.Round)
        drawLine(tint, Offset(size.width * 0.34f, pad), Offset(size.width * 0.34f, top + size.height * 0.06f), stroke.width, StrokeCap.Round)
        drawLine(tint, Offset(size.width * 0.66f, pad), Offset(size.width * 0.66f, top + size.height * 0.06f), stroke.width, StrokeCap.Round)
        // Clock hands inside calendar body
        val cx = size.width * 0.5f
        val cy = size.height * 0.64f
        drawLine(tint, Offset(cx, cy), Offset(cx, cy - size.height * 0.12f), stroke.width, StrokeCap.Round)
        drawLine(tint, Offset(cx, cy), Offset(cx + size.width * 0.10f, cy + size.height * 0.06f), stroke.width, StrokeCap.Round)
    }
}

@Composable
private fun WarningIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.semantics { contentDescription = "Subscription expired warning" }) {
        val stroke = Stroke(width = size.minDimension * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(size.width * 0.5f, size.height * 0.14f)
            lineTo(size.width * 0.88f, size.height * 0.84f)
            lineTo(size.width * 0.12f, size.height * 0.84f)
            close()
        }
        drawPath(path, tint, style = stroke)
        drawLine(tint, Offset(size.width * 0.5f, size.height * 0.38f), Offset(size.width * 0.5f, size.height * 0.60f), stroke.width, StrokeCap.Round)
        drawCircle(tint, radius = size.minDimension * 0.055f, center = Offset(size.width * 0.5f, size.height * 0.72f))
    }
}

@Composable
private fun CheckmarkIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.semantics { contentDescription = "Subscription renewed" }) {
        val stroke = Stroke(width = size.minDimension * 0.12f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(size.width * 0.22f, size.height * 0.52f)
            lineTo(size.width * 0.42f, size.height * 0.72f)
            lineTo(size.width * 0.78f, size.height * 0.30f)
        }
        drawPath(path, tint, style = stroke)
    }
}
