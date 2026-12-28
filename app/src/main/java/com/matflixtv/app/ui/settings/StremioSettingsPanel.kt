package com.matflixtv.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.source.StremioAccountMeta
import com.matflixtv.app.data.source.StremioAddonHealth
import com.matflixtv.app.data.source.StremioAddonSummary
import com.matflixtv.app.data.source.StremioAuthMethod
import com.matflixtv.app.data.source.StremioConnectionStatus
import com.matflixtv.app.data.source.addonUrls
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
import com.matflixtv.app.ui.theme.LocalTheme

/**
 * Settings › Media Servers › Stremio:
 * Displays a compact Connection Information panel matching [SubscriptionSettings],
 * the persistent Direct Add-on Fallback toggle, and an Installed Add-ons section
 * with manual per-add-on testing. Opening this panel performs zero automatic network calls.
 */
@Composable
fun StremioSettingsPanel(
    vm: SettingsViewModel,
    stremioProviders: List<ProviderEntity>,
    onReconnect: (Long) -> Unit,
) {
    LaunchedEffect(Unit) { vm.ensureStremioSessionLoaded() }
    val settings by vm.settings.collectAsState()
    val metaMap by vm.stremioMeta.collectAsState()
    val testingIds by vm.stremioTesting.collectAsState()
    val testMessages by vm.stremioTestMessage.collectAsState()
    val testingAddons by vm.stremioAddonTesting.collectAsState()

    val accountProviders = stremioProviders.filter { addonUrls(it.password.orEmpty()) == null }
    val displayProviders = if (stremioProviders.isNotEmpty()) stremioProviders else emptyList()

    SettingsHeading(R.string.stremio_info_heading)

    if (displayProviders.isEmpty()) {
        StremioNotConnectedCard(fallbackEnabled = settings.allowStremioAddonFallback)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            displayProviders.forEach { provider ->
                val meta = metaMap[provider.id]
                val status = vm.stremioConnectionStatus(provider, settings.allowStremioAddonFallback)
                val isDirectOnly = addonUrls(provider.password.orEmpty()) != null
                StremioConnectionCard(
                    provider = provider,
                    meta = meta,
                    status = status,
                    isDirectOnly = isDirectOnly,
                    fallbackSettingOn = settings.allowStremioAddonFallback,
                    testing = provider.id in testingIds,
                    testMessage = testMessages[provider.id],
                    onTestConnection = { vm.testStremioConnection(provider.id) },
                    onReconnect = { onReconnect(provider.id) },
                )
            }
        }
    }

    SwitchRow(
        title = stringResource(R.string.stremio_fallback_setting),
        explanation = stringResource(R.string.stremio_fallback_setting_expl),
        checked = settings.allowStremioAddonFallback,
        modifier = Modifier
            .padding(top = 8.dp)
            .testTag("stremio_addon_fallback_switch"),
    ) { on ->
        vm.update { it.copy(allowStremioAddonFallback = on) }
    }

    // Installed Add-ons management & manual health check section
    val primaryProvider = accountProviders.firstOrNull() ?: displayProviders.firstOrNull()
    if (primaryProvider != null) {
        val addons = metaMap[primaryProvider.id]?.addons.orEmpty()
        SettingsHeading(R.string.stremio_installed_addons_heading)
        if (addons.isEmpty()) {
            Text(
                text = stringResource(R.string.stremio_installed_addons_empty),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = LocalTheme.current.colors.muted,
                modifier = Modifier
                    .padding(start = 16.dp, bottom = 6.dp)
                    .testTag("stremio_installed_addons_empty"),
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                addons.forEachIndexed { idx, addon ->
                    val addonKey = "${primaryProvider.id}:${addon.urlDigest}"
                    StremioAddonRow(
                        addon = addon,
                        index = idx,
                        testing = addonKey in testingAddons,
                        onTest = { vm.testStremioAddon(primaryProvider.id, addon.urlDigest) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StremioNotConnectedCard(fallbackEnabled: Boolean) {
    val muted = LocalTheme.current.colors.muted
    val unavailable = stringResource(R.string.stremio_info_unavailable)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x18FFFFFF))
            .border(1.dp, SubGrey.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(18.dp)
            .testTag("stremio_info_card_not_connected"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Stremio",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            StatusPill(
                label = stringResource(R.string.stremio_status_not_connected),
                accent = SubGrey,
                bg = SubGreyTint,
                testTag = "stremio_status_badge_none",
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            InfoCell(stringResource(R.string.stremio_info_email), unavailable, Modifier.weight(1f))
            InfoCell(
                stringResource(R.string.stremio_info_fallback),
                stringResource(if (fallbackEnabled) R.string.stremio_info_standby else R.string.stremio_info_disabled),
                Modifier.weight(1f),
                valueColor = muted,
            )
        }
    }
}

@Composable
private fun StremioConnectionCard(
    provider: ProviderEntity,
    meta: StremioAccountMeta?,
    status: StremioConnectionStatus,
    isDirectOnly: Boolean,
    fallbackSettingOn: Boolean,
    testing: Boolean,
    testMessage: String?,
    onTestConnection: () -> Unit,
    onReconnect: () -> Unit,
) {
    val (accent, badgeBg) = when (status) {
        StremioConnectionStatus.CONNECTED -> SubGreen to SubGreenTint
        StremioConnectionStatus.FALLBACK_ACTIVE,
        StremioConnectionStatus.CONNECTION_UNAVAILABLE,
        -> SubAmber to SubAmberTint
        StremioConnectionStatus.SESSION_EXPIRED -> SubRed to SubRedTint
        StremioConnectionStatus.NOT_CONNECTED -> SubGrey to SubGreyTint
    }
    val statusText = when (status) {
        StremioConnectionStatus.CONNECTED -> stringResource(R.string.stremio_status_connected)
        StremioConnectionStatus.FALLBACK_ACTIVE -> stringResource(R.string.stremio_status_fallback_active)
        StremioConnectionStatus.SESSION_EXPIRED -> stringResource(R.string.stremio_status_expired)
        StremioConnectionStatus.CONNECTION_UNAVAILABLE -> stringResource(R.string.stremio_status_unavailable)
        StremioConnectionStatus.NOT_CONNECTED -> stringResource(R.string.stremio_status_not_connected)
    }
    val unavailable = stringResource(R.string.stremio_info_unavailable)
    val never = stringResource(R.string.stremio_info_never)
    val emailText = meta?.email?.takeIf { it.isNotBlank() }
        ?: provider.username?.takeIf { it.isNotBlank() }
        ?: unavailable
    val methodText = when (if (isDirectOnly) StremioAuthMethod.DIRECT_ADDONS else (meta?.authMethod ?: StremioAuthMethod.UNKNOWN)) {
        StremioAuthMethod.QR_CODE -> stringResource(R.string.stremio_auth_method_qr)
        StremioAuthMethod.EMAIL_PASSWORD -> stringResource(R.string.stremio_auth_method_password)
        StremioAuthMethod.DIRECT_ADDONS -> stringResource(R.string.stremio_auth_method_addons)
        StremioAuthMethod.UNKNOWN -> unavailable
    }
    val linkedText = meta?.linkedAtMs?.let { formatLastCheckedTimestamp(it) } ?: unavailable
    val lastAuthText = meta?.lastAuthSuccessMs?.let { formatLastCheckedTimestamp(it) } ?: unavailable
    val lastSyncMs = meta?.lastCatalogRefreshMs ?: provider.lastSync
    val lastSyncText = lastSyncMs?.let { formatLastCheckedTimestamp(it) } ?: never
    val addonCountText = (meta?.addons?.size ?: 0).toString()
    val fallbackText = when {
        status == StremioConnectionStatus.FALLBACK_ACTIVE || meta?.fallbackActive == true ->
            stringResource(R.string.stremio_info_active)
        fallbackSettingOn -> stringResource(R.string.stremio_info_standby)
        else -> stringResource(R.string.stremio_info_disabled)
    }
    val fallbackColor = when {
        status == StremioConnectionStatus.FALLBACK_ACTIVE || meta?.fallbackActive == true -> SubAmber
        fallbackSettingOn -> Color.White
        else -> LocalTheme.current.colors.muted
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x18FFFFFF))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(18.dp)
            .testTag("stremio_info_card_${provider.id}"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header: Account name + email + colour-coded status pill
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    provider.name,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    emailText,
                    fontSize = 13.sp,
                    color = LocalTheme.current.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("stremio_info_email_${provider.id}"),
                )
            }
            StatusPill(
                label = statusText,
                accent = accent,
                bg = badgeBg,
                testTag = "stremio_status_badge_${provider.id}",
            )
        }

        // Compact 2-column metadata grid (never displays passwords or auth keys)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                InfoCell(
                    label = stringResource(R.string.stremio_info_status),
                    value = statusText,
                    modifier = Modifier.weight(1f),
                    valueColor = accent,
                )
                InfoCell(
                    label = stringResource(R.string.stremio_info_auth_method),
                    value = methodText,
                    modifier = Modifier.weight(1f).testTag("stremio_info_method_${provider.id}"),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                InfoCell(
                    label = stringResource(R.string.stremio_info_linked_at),
                    value = linkedText,
                    modifier = Modifier.weight(1f),
                )
                InfoCell(
                    label = stringResource(R.string.stremio_info_last_auth),
                    value = lastAuthText,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                InfoCell(
                    label = stringResource(R.string.stremio_info_last_sync),
                    value = lastSyncText,
                    modifier = Modifier.weight(1f),
                )
                InfoCell(
                    label = stringResource(R.string.stremio_info_addon_count),
                    value = addonCountText,
                    modifier = Modifier.weight(1f).testTag("stremio_info_addon_count_${provider.id}"),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                InfoCell(
                    label = stringResource(R.string.stremio_info_fallback),
                    value = fallbackText,
                    modifier = Modifier.weight(1f).testTag("stremio_info_fallback_${provider.id}"),
                    valueColor = fallbackColor,
                )
                InfoCell(
                    label = stringResource(R.string.stremio_info_email),
                    value = emailText,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (!testMessage.isNullOrBlank()) {
            Text(
                text = testMessage,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = accent,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(badgeBg)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("stremio_test_message_${provider.id}"),
            )
        }

        // Right-aligned compact action buttons
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!isDirectOnly) {
                ActionButton(
                    label = stringResource(R.string.stremio_reconnect_account),
                    busy = false,
                    primary = status == StremioConnectionStatus.SESSION_EXPIRED || status == StremioConnectionStatus.FALLBACK_ACTIVE,
                    modifier = Modifier.testTag("stremio_panel_reconnect_${provider.id}"),
                    onClick = onReconnect,
                )
            }
            ActionButton(
                label = if (testing) stringResource(R.string.stremio_testing_connection) else stringResource(R.string.stremio_test_connection),
                busy = testing,
                primary = true,
                modifier = Modifier.testTag("stremio_panel_test_${provider.id}"),
                onClick = { if (!testing) onTestConnection() },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StremioAddonRow(
    addon: StremioAddonSummary,
    index: Int,
    testing: Boolean,
    onTest: () -> Unit,
) {
    val (statusLabel, statusColor, statusBg) = when (addon.health) {
        StremioAddonHealth.AVAILABLE -> Triple(stringResource(R.string.stremio_addon_status_ok), SubGreen, SubGreenTint)
        StremioAddonHealth.TIMEOUT -> Triple(stringResource(R.string.stremio_addon_status_timeout), SubAmber, SubAmberTint)
        StremioAddonHealth.UNAVAILABLE -> Triple(stringResource(R.string.stremio_addon_status_unavailable), SubRed, SubRedTint)
        StremioAddonHealth.UNTESTED -> Triple(stringResource(R.string.stremio_addon_status_untested), SubGrey, SubGreyTint)
    }
    val capabilities = buildList {
        if (addon.hasCatalog) add(stringResource(R.string.stremio_addon_cap_catalog))
        if (addon.hasMeta) add(stringResource(R.string.stremio_addon_cap_meta))
        if (addon.hasStream) add(stringResource(R.string.stremio_addon_cap_streams))
    }
    val typesLabel = addon.types.joinToString(" · ")

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x14FFFFFF))
            .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("stremio_addon_row_$index"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = addon.name,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusPill(
                    label = statusLabel,
                    accent = statusColor,
                    bg = statusBg,
                    compact = true,
                    testTag = "stremio_addon_status_$index",
                )
            }
            if (typesLabel.isNotEmpty() || capabilities.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (typesLabel.isNotEmpty()) {
                        Text(
                            text = typesLabel,
                            fontSize = 12.sp,
                            color = LocalTheme.current.colors.muted,
                        )
                    }
                    capabilities.forEach { cap ->
                        Text(
                            text = cap,
                            fontSize = 11.sp,
                            color = Color(0xFFD6DCE8),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x1FFFFFFF))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        ActionButton(
            label = if (testing) stringResource(R.string.stremio_addon_testing) else stringResource(R.string.stremio_addon_test),
            busy = testing,
            primary = false,
            modifier = Modifier.testTag("stremio_addon_test_$index"),
            onClick = { if (!testing) onTest() },
        )
    }
}

@Composable
private fun StatusPill(
    label: String,
    accent: Color,
    bg: Color,
    compact: Boolean = false,
    testTag: String,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
            .padding(horizontal = if (compact) 9.dp else 12.dp, vertical = if (compact) 3.dp else 6.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(if (compact) 6.dp else 8.dp).clip(CircleShape).background(accent))
        Text(
            text = label,
            fontSize = if (compact) 11.sp else 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            maxLines = 1,
        )
    }
}

@Composable
private fun InfoCell(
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
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ActionButton(
    label: String,
    busy: Boolean,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val accent = LocalTheme.current.colors.accent
    FocusBox(onClick = onClick, modifier = modifier) { focused ->
        val bg = when {
            focused -> Color.White
            primary -> accent.copy(alpha = if (busy) 0.16f else 0.25f)
            else -> Color(0x1EFFFFFF)
        }
        val border = when {
            focused -> Color.White
            primary -> accent.copy(alpha = 0.6f)
            else -> Color(0x38FFFFFF)
        }
        val fg = if (focused) Color.Black else Color.White
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .border(1.dp, border, RoundedCornerShape(10.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (busy) {
                Spinner(size = 15.dp, color = fg)
            }
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
            )
        }
    }
}
