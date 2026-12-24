package com.matflixtv.app.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.subscription.CachedSubscription
import com.matflixtv.app.data.subscription.ExpiryKind
import com.matflixtv.app.data.subscription.SubscriptionBadgeColor
import com.matflixtv.app.data.subscription.SubscriptionCalculator
import com.matflixtv.app.data.subscription.SubscriptionEvaluation
import com.matflixtv.app.data.subscription.SubscriptionHealth
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.Spinner
import com.matflixtv.app.ui.subscription.SubAmber
import com.matflixtv.app.ui.subscription.SubAmberTint
import com.matflixtv.app.ui.subscription.SubGreen
import com.matflixtv.app.ui.subscription.SubGreenTint
import com.matflixtv.app.ui.subscription.SubGrey
import com.matflixtv.app.ui.subscription.SubGreyTint
import com.matflixtv.app.ui.subscription.SubRed
import com.matflixtv.app.ui.subscription.SubRedTint
import com.matflixtv.app.ui.subscription.formatLastCheckedTimestamp
import com.matflixtv.app.ui.subscription.formatRemainingLabel
import com.matflixtv.app.ui.subscription.formatSubscriptionDate
import com.matflixtv.app.ui.theme.LocalTheme

/**
 * Settings › Subscription: displays cached subscription metadata for every Xtream Codes playlist
 * independently, with a manual "Force Subscription Recheck" button per playlist.
 * Opening this page makes zero automatic API requests.
 */
@Composable
fun SubscriptionGroupRows(vm: SettingsViewModel, first: Modifier) {
    val providers by vm.providers.collectAsState()
    val accounts by vm.subscriptionAccounts.collectAsState()
    val checking by vm.subscriptionChecking.collectAsState()
    val errors by vm.subscriptionErrors.collectAsState()
    val xtreamProviders = remember(providers) { providers.filter { it.type == ProviderType.XTREAM } }

    Text(
        stringResource(R.string.sub_section_subtitle),
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = LocalTheme.current.colors.muted,
        modifier = Modifier.padding(bottom = 12.dp),
    )

    if (xtreamProviders.isEmpty()) {
        FocusBox(
            onClick = {},
            modifier = first.testTag("sub_empty_state"),
        ) { focused ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (focused) Color(0x26FFFFFF) else Color(0x14FFFFFF))
                    .border(
                        width = if (focused) 2.dp else 1.dp,
                        color = if (focused) Color.White else Color(0x22FFFFFF),
                        shape = RoundedCornerShape(12.dp),
                    )
                    .padding(20.dp),
            ) {
                Text(
                    stringResource(R.string.sub_no_xtream),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = if (focused) Color.White else LocalTheme.current.colors.muted,
                )
            }
        }
        return
    }

    val nowMs = remember(accounts) { System.currentTimeMillis() }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        xtreamProviders.forEachIndexed { index, provider ->
            val cached = accounts[provider.id]
            val evaluation = remember(cached, nowMs) {
                cached?.let { SubscriptionCalculator.evaluate(it, nowMs) }
            }
            SubscriptionCard(
                provider = provider,
                cached = cached,
                evaluation = evaluation,
                checking = provider.id in checking,
                errorMessage = errors[provider.id],
                buttonModifier = if (index == 0) first else Modifier,
                onForceRecheck = { vm.recheckSubscription(provider.id) },
            )
        }
    }
}

@Composable
internal fun SubscriptionCard(
    provider: ProviderEntity,
    cached: CachedSubscription?,
    evaluation: SubscriptionEvaluation?,
    checking: Boolean,
    errorMessage: String?,
    buttonModifier: Modifier = Modifier,
    onForceRecheck: () -> Unit,
) {
    val badgeColor = evaluation?.badgeColor ?: SubscriptionBadgeColor.GREY
    val (accent, badgeBg) = when (badgeColor) {
        SubscriptionBadgeColor.GREEN -> SubGreen to SubGreenTint
        SubscriptionBadgeColor.AMBER -> SubAmber to SubAmberTint
        SubscriptionBadgeColor.RED -> SubRed to SubRedTint
        SubscriptionBadgeColor.GREY -> SubGrey to SubGreyTint
    }
    val statusText = statusLabel(cached, evaluation)
    val unknown = stringResource(R.string.sub_status_unknown)
    val expiryText = when (cached?.expiryKind) {
        ExpiryKind.TIMESTAMP -> cached.expiryEpochMs?.let { formatSubscriptionDate(it) } ?: unknown
        ExpiryKind.NO_EXPIRY -> stringResource(R.string.sub_no_expiry_date)
        ExpiryKind.UNKNOWN, null -> unknown
    }
    val remainingText = when (evaluation?.health) {
        SubscriptionHealth.ACTIVE, SubscriptionHealth.EXPIRING_SOON ->
            formatRemainingLabel(evaluation.daysRemaining, evaluation.hoursRemaining)
        SubscriptionHealth.ACTIVE_NO_EXPIRY -> stringResource(R.string.sub_no_expiry_date)
        else -> stringResource(R.string.sub_remaining_none)
    }
    val usernameText = cached?.username?.takeIf { it.isNotBlank() }
        ?: provider.username?.takeIf { it.isNotBlank() }
        ?: unknown
    val maxConnText = cached?.maxConnections?.toString() ?: unknown
    val activeConnText = cached?.activeConnections?.toString() ?: unknown
    val lastCheckedText = cached?.lastCheckedAtMs?.let { formatLastCheckedTimestamp(it) } ?: unknown

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x18FFFFFF))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(20.dp)
            .testTag("sub_card_${provider.id}"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header: Playlist name + colour-coded status pill
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    provider.name,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("sub_playlist_name_${provider.id}"),
                )
                Text(
                    usernameText,
                    fontSize = 13.sp,
                    color = LocalTheme.current.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("sub_username_${provider.id}"),
                )
            }
            Row(
                Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(badgeBg)
                    .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("sub_status_badge_${provider.id}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                Text(
                    statusText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                )
            }
        }

        if (cached == null) {
            Text(
                stringResource(R.string.sub_not_checked_yet),
                fontSize = 13.sp,
                color = LocalTheme.current.colors.muted,
            )
        }

        // Clean 2-column metadata grid (never displays passwords)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SubscriptionDetailCell(
                    label = stringResource(R.string.sub_field_status),
                    value = statusText,
                    valueColor = accent,
                    modifier = Modifier.weight(1f),
                )
                SubscriptionDetailCell(
                    label = stringResource(R.string.sub_field_expiry),
                    value = expiryText,
                    modifier = Modifier.weight(1f).testTag("sub_expiry_${provider.id}"),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SubscriptionDetailCell(
                    label = stringResource(R.string.sub_field_remaining),
                    value = remainingText,
                    modifier = Modifier.weight(1f).testTag("sub_remaining_${provider.id}"),
                )
                SubscriptionDetailCell(
                    label = stringResource(R.string.sub_field_last_checked),
                    value = lastCheckedText,
                    modifier = Modifier.weight(1f).testTag("sub_last_checked_${provider.id}"),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SubscriptionDetailCell(
                    label = stringResource(R.string.sub_field_max_connections),
                    value = maxConnText,
                    modifier = Modifier.weight(1f).testTag("sub_max_conn_${provider.id}"),
                )
                SubscriptionDetailCell(
                    label = stringResource(R.string.sub_field_active_connections),
                    value = activeConnText,
                    modifier = Modifier.weight(1f).testTag("sub_active_conn_${provider.id}"),
                )
            }
        }

        if (evaluation?.health == SubscriptionHealth.EXPIRED_UNVERIFIED) {
            Text(
                stringResource(R.string.sub_unverified_note),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = SubGrey,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SubGreyTint)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("sub_unverified_note_${provider.id}"),
            )
        }

        if (!errorMessage.isNullOrBlank()) {
            Text(
                errorMessage,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = SubAmber,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SubAmberTint)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("sub_error_${provider.id}"),
            )
        }

        // Manual Force Subscription Recheck button — compact, content-sized, bottom-right aligned
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            FocusBox(
                onClick = { if (!checking) onForceRecheck() },
                modifier = buttonModifier.testTag("sub_force_recheck_${provider.id}"),
            ) { focused ->
                val bg = when {
                    focused -> Color.White
                    checking -> LocalTheme.current.colors.accent.copy(alpha = 0.16f)
                    else -> LocalTheme.current.colors.accent.copy(alpha = 0.25f)
                }
                val fg = when {
                    focused -> Color.Black
                    checking -> Color.White.copy(alpha = 0.78f)
                    else -> Color.White
                }
                Row(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(bg)
                        .border(
                            width = 1.dp,
                            color = if (focused) Color.White else LocalTheme.current.colors.accent.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(10.dp),
                        )
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (checking) {
                        Spinner(size = 16.dp, color = fg)
                    } else {
                        RefreshIcon(color = fg, modifier = Modifier.size(16.dp))
                    }
                    Text(
                        if (checking) stringResource(R.string.sub_rechecking) else stringResource(R.string.sub_force_recheck),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RefreshIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = size.minDimension * 0.14f
        val inset = stroke * 1.15f
        val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
        drawArc(
            color = color,
            startAngle = -55f,
            sweepAngle = 295f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
        val arrowSize = size.minDimension * 0.28f
        val tipX = size.width - inset * 0.85f
        val tipY = inset + arcSize.height * 0.22f
        val arrow = Path().apply {
            moveTo(tipX, tipY)
            lineTo(tipX - arrowSize, tipY - arrowSize * 0.15f)
            lineTo(tipX - arrowSize * 0.2f, tipY - arrowSize * 0.95f)
            close()
        }
        drawPath(arrow, color = color)
    }
}

@Composable
private fun SubscriptionDetailCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Color.White,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            label,
            fontSize = 12.sp,
            color = LocalTheme.current.colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            value,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun statusLabel(cached: CachedSubscription?, evaluation: SubscriptionEvaluation?): String {
    if (cached == null || evaluation == null) return stringResource(R.string.sub_status_unknown)
    return when (evaluation.health) {
        SubscriptionHealth.ACTIVE, SubscriptionHealth.ACTIVE_NO_EXPIRY -> stringResource(R.string.sub_status_active)
        SubscriptionHealth.EXPIRING_SOON -> stringResource(R.string.sub_status_expiring_soon)
        SubscriptionHealth.EXPIRED -> stringResource(R.string.sub_status_expired)
        SubscriptionHealth.INACTIVE -> cached.rawStatus?.replaceFirstChar { it.titlecase() } ?: stringResource(R.string.sub_status_expired)
        SubscriptionHealth.EXPIRED_UNVERIFIED -> stringResource(R.string.sub_status_expired_unverified)
        SubscriptionHealth.UNKNOWN -> stringResource(R.string.sub_status_unknown)
    }
}
