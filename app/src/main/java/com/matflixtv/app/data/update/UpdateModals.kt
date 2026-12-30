package com.matflixtv.app.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.ui.AppLogo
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
import com.matflixtv.app.ui.theme.LocalTheme

private val UpdModalScrim = Color(0xBD040814)
private val UpdModalDivider = Color(0x26FFFFFF)
private val UpdModalBody = Color(0xFFEAF0FA)
private val UpdModalSubtle = Color(0xFFD6E2F5)

/** Launches Android / Fire OS settings so the user can enable "Install unknown apps" for Matflix TV. */
fun openInstallUnknownAppsSettings(context: Context): Boolean {
    val candidates = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            add(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
        add(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        add(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    for (intent in candidates) {
        if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
            return true
        }
    }
    return false
}

@Composable
internal fun UpdateModalFrame(
    title: String,
    subtitle: String? = null,
    testTag: String,
    dismissOnBack: Boolean = true,
    onDismiss: () -> Unit,
    footer: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val theme = LocalTheme.current.colors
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
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    Dialog(
        onDismissRequest = { if (dismissOnBack) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = dismissOnBack,
            dismissOnClickOutside = false,
        ),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(UpdModalScrim)
                .onPreviewKeyEvent { event ->
                    handleModalScrollKey(
                        event = event,
                        scrollState = scrollState,
                        scope = scope,
                        consumeHorizontal = false,
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            val modalMaxHeight = (maxHeight * 0.80f).coerceAtLeast(340.dp)
            val shape = RoundedCornerShape(16.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.66f)
                    .widthIn(min = 460.dp, max = 820.dp)
                    .heightIn(max = modalMaxHeight)
                    .clip(shape)
                    .background(Brush.verticalGradient(listOf(surfaceTop, surfaceBottom)))
                    .border(1.5.dp, theme.accent.copy(alpha = 0.48f), shape)
                    .testTag(testTag),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 22.dp, end = 22.dp, top = 14.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AppLogo(Modifier.height(26.dp))
                    Text(
                        text = title,
                        fontSize = 18.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = UpdModalSubtle,
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(UpdModalDivider))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 22.dp, vertical = 12.dp)
                        .testTag("update_modal_scroll_body"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(UpdModalDivider))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (scrollState.maxValue > 0) {
                        Text(
                            text = stringResource(R.string.whats_new_scroll_hint),
                            fontSize = 11.sp,
                            color = theme.muted,
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .testTag("update_modal_scroll_hint"),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                        content = footer,
                    )
                }
            }
        }
    }
}

@Composable
internal fun UpdateModalButton(
    label: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val accent = LocalTheme.current.colors.accent
    val shape = RoundedCornerShape(10.dp)
    FocusBox(
        onClick = { if (enabled) onClick() },
        modifier = modifier,
    ) { focused ->
        val bg = when {
            !enabled -> Color(0x14FFFFFF)
            focused && primary -> accent
            focused -> Color.White
            primary -> accent.copy(alpha = 0.72f)
            else -> Color(0x1EFFFFFF)
        }
        val fg = when {
            !enabled -> Color(0x66FFFFFF)
            focused && !primary -> Color.Black
            else -> Color.White
        }
        val border = when {
            !enabled -> Color(0x22FFFFFF)
            focused -> Color.White
            primary -> Color.White.copy(alpha = 0.35f)
            else -> Color(0x38FFFFFF)
        }
        Box(
            modifier = Modifier
                .heightIn(min = 40.dp)
                .widthIn(min = 112.dp)
                .clip(shape)
                .background(bg)
                .border(if (focused) 2.dp else 1.dp, border, shape)
                .padding(horizontal = 18.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                fontWeight = if (primary) FontWeight.Bold else FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
            )
        }
    }
}

/** A. Compact central Update Available modal dialog. */
@Composable
internal fun UpdateAvailableModal(
    update: Update,
    currentVersion: String,
    permissionStatus: InstallPermissionStatus,
    onUpdateNow: () -> Unit,
    onRemindLater: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(update.version) {
        for (i in 0 until 10) {
            withFrameNanos { }
            if (runCatching { primaryFocus.requestFocus() }.isSuccess) break
        }
    }
    val sizeText = formatUpdateSizeMb(update.apkSizeBytes)
    val (permLabel, permColor, permBg) = when (permissionStatus) {
        InstallPermissionStatus.GRANTED -> Triple(stringResource(R.string.upd_perm_granted), SubGreen, SubGreenTint)
        InstallPermissionStatus.DENIED -> Triple(stringResource(R.string.upd_perm_required), SubAmber, SubAmberTint)
        InstallPermissionStatus.UNSUPPORTED_OR_UNKNOWN -> Triple(stringResource(R.string.upd_perm_unknown), SubGrey, SubGreyTint)
    }

    UpdateModalFrame(
        title = stringResource(R.string.upd_modal_title),
        subtitle = stringResource(R.string.set_b_update_available, update.version),
        testTag = "update_available_modal",
        dismissOnBack = true,
        onDismiss = onRemindLater,
        footer = {
            UpdateModalButton(
                label = stringResource(R.string.upd_remind_later),
                primary = false,
                modifier = Modifier.testTag("update_remind_later_button"),
                onClick = onRemindLater,
            )
            UpdateModalButton(
                label = stringResource(R.string.set_b_update_now),
                primary = true,
                modifier = Modifier
                    .focusRequester(primaryFocus)
                    .testTag("update_now_button"),
                onClick = onUpdateNow,
            )
        },
    ) {
        // Compact 2-column version / size / permission summary
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x16FFFFFF))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                UpdMetaCell(stringResource(R.string.upd_current_version), currentVersion, Modifier.weight(1f))
                UpdMetaCell(stringResource(R.string.upd_available_version), update.version, Modifier.weight(1f), Color.White)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (sizeText != null) {
                    UpdMetaCell(
                        label = stringResource(R.string.upd_download_size),
                        value = sizeText,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("update_download_size_cell"),
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(R.string.upd_install_permission),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = LocalTheme.current.colors.muted,
                    )
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(permBg)
                            .border(1.dp, permColor.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("update_permission_badge"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(permColor))
                        Text(
                            permLabel,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = permColor,
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0x14FFFFFF))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.upd_retention_note),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = UpdModalBody,
                modifier = Modifier.testTag("update_retention_note"),
            )
            Text(
                text = stringResource(R.string.upd_whats_new_after_note),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = UpdModalSubtle,
                modifier = Modifier.testTag("update_whats_new_after_note"),
            )
        }
    }
}

/** B. Compact central Installation Permission Guidance modal (Fire TV & Android TV). */
@Composable
internal fun UpdatePermissionModal(
    recheckFailed: Boolean,
    onOpenSettings: () -> Unit,
    onCheckAgain: () -> Unit,
    onCancel: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        for (i in 0 until 10) {
            withFrameNanos { }
            if (runCatching { primaryFocus.requestFocus() }.isSuccess) break
        }
    }
    UpdateModalFrame(
        title = stringResource(R.string.upd_perm_title),
        testTag = "update_permission_modal",
        dismissOnBack = true,
        onDismiss = onCancel,
        footer = {
            UpdateModalButton(
                label = stringResource(R.string.live_cancel),
                primary = false,
                modifier = Modifier.testTag("update_perm_cancel_button"),
                onClick = onCancel,
            )
            UpdateModalButton(
                label = stringResource(R.string.upd_check_again),
                primary = false,
                modifier = Modifier.testTag("update_perm_check_button"),
                onClick = onCheckAgain,
            )
            UpdateModalButton(
                label = stringResource(R.string.upd_open_settings),
                primary = true,
                modifier = Modifier
                    .focusRequester(primaryFocus)
                    .testTag("update_perm_settings_button"),
                onClick = onOpenSettings,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.upd_perm_body),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = UpdModalBody,
        )
        Text(
            text = stringResource(R.string.upd_perm_dev_hint),
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = UpdModalSubtle,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0x16FFFFFF))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
        if (recheckFailed) {
            Text(
                text = stringResource(R.string.upd_error_permission),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = SubAmber,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SubAmberTint)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("update_perm_still_denied"),
            )
        }
    }
}

/** C. Compact central 5-Stage Update Progress modal. */
@Composable
internal fun UpdateProgressModal(
    state: UpdateFlowState.InProgress,
    onCancel: () -> Unit,
) {
    val cancelFocus = remember { FocusRequester() }
    val accent = LocalTheme.current.colors.accent
    LaunchedEffect(state.cancellable) {
        if (state.cancellable) {
            withFrameNanos { }
            runCatching { cancelFocus.requestFocus() }
        }
    }
    val stages = listOf(
        UpdateStage.BACKUP to R.string.upd_stage_backup,
        UpdateStage.DOWNLOAD to R.string.upd_stage_download,
        UpdateStage.VERIFY to R.string.upd_stage_verify,
        UpdateStage.READY to R.string.upd_stage_ready,
        UpdateStage.INSTALL to R.string.upd_stage_install,
    )
    UpdateModalFrame(
        title = stringResource(R.string.upd_progress_title),
        subtitle = stringResource(R.string.set_b_update_available, state.update.version),
        testTag = "update_progress_modal",
        dismissOnBack = state.cancellable,
        onDismiss = { if (state.cancellable) onCancel() },
        footer = {
            if (state.cancellable) {
                UpdateModalButton(
                    label = stringResource(R.string.live_cancel),
                    primary = false,
                    modifier = Modifier
                        .focusRequester(cancelFocus)
                        .testTag("update_progress_cancel_button"),
                    onClick = onCancel,
                )
            } else {
                Spacer(Modifier.height(40.dp))
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            stages.forEachIndexed { idx, (stage, labelRes) ->
                val done = stage.ordinal < state.stage.ordinal
                val active = stage == state.stage
                val dotColor = when {
                    done -> SubGreen
                    active -> accent
                    else -> Color(0x44FFFFFF)
                }
                val textColor = when {
                    done -> SubGreen
                    active -> Color.White
                    else -> LocalTheme.current.colors.muted
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("update_stage_${stage.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (active) {
                        Spinner(size = 14.dp, color = accent)
                    } else {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(dotColor))
                    }
                    Text(
                        text = "${idx + 1}. ${stringResource(labelRes)}",
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = textColor,
                    )
                }
            }
        }

        if (state.stage == UpdateStage.DOWNLOAD) {
            val pct = state.percent
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0x28FFFFFF)),
                ) {
                    val fraction = ((pct ?: 0) / 100f).coerceIn(0f, 1f)
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction)
                            .clip(RoundedCornerShape(4.dp))
                            .background(accent),
                    )
                }
                val dlMb = formatUpdateSizeMb(state.downloadedBytes)
                val totalMb = formatUpdateSizeMb(state.totalBytes)
                val detail = if (dlMb != null && totalMb != null && pct != null) {
                    stringResource(R.string.upd_bytes_progress, dlMb, totalMb, pct)
                } else {
                    state.statusMessage
                }
                Text(
                    text = detail,
                    fontSize = 12.sp,
                    color = UpdModalSubtle,
                    modifier = Modifier.testTag("update_download_progress_text"),
                )
            }
        } else if (state.statusMessage.isNotBlank()) {
            Text(
                text = state.statusMessage,
                fontSize = 12.sp,
                color = UpdModalSubtle,
            )
        }

        Text(
            text = stringResource(R.string.upd_do_not_switch_off),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = SubAmber,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(SubAmberTint)
                .padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

/** D. Compact central Installation Handover modal ("Ready to install"). */
@Composable
internal fun UpdateHandoverModal(
    update: Update,
    onInstallUpdate: () -> Unit,
    onCancel: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        for (i in 0 until 10) {
            withFrameNanos { }
            if (runCatching { primaryFocus.requestFocus() }.isSuccess) break
        }
    }
    UpdateModalFrame(
        title = stringResource(R.string.upd_handover_title),
        subtitle = "Matflix TV ${update.version}",
        testTag = "update_handover_modal",
        dismissOnBack = true,
        onDismiss = onCancel,
        footer = {
            UpdateModalButton(
                label = stringResource(R.string.live_cancel),
                primary = false,
                modifier = Modifier.testTag("update_handover_cancel_button"),
                onClick = onCancel,
            )
            UpdateModalButton(
                label = stringResource(R.string.upd_install_update),
                primary = true,
                modifier = Modifier
                    .focusRequester(primaryFocus)
                    .testTag("update_handover_install_button"),
                onClick = onInstallUpdate,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.upd_handover_body),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = UpdModalBody,
            modifier = Modifier.testTag("update_handover_body_text"),
        )
        Text(
            text = stringResource(R.string.upd_handover_do_not_switch_off),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = SubAmber,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(SubAmberTint)
                .padding(horizontal = 12.dp, vertical = 7.dp)
                .testTag("update_handover_warning_text"),
        )
    }
}

/** E. Compact central Update Error modal for all 9 classified update failure scenarios. */
@Composable
internal fun UpdateErrorModal(
    state: UpdateFlowState.Error,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(state.kind, state.message) {
        for (i in 0 until 10) {
            withFrameNanos { }
            if (runCatching { primaryFocus.requestFocus() }.isSuccess) break
        }
    }
    val canRetry = state.kind != UpdateErrorKind.SIGNATURE_MISMATCH &&
        state.kind != UpdateErrorKind.WRONG_PACKAGE &&
        state.kind != UpdateErrorKind.WRONG_CHANNEL
    val needsSettings = state.kind == UpdateErrorKind.PERMISSION_MISSING

    UpdateModalFrame(
        title = stringResource(R.string.upd_error_title),
        subtitle = "Matflix TV ${state.update.version}",
        testTag = "update_error_modal_${state.kind.name.lowercase()}",
        dismissOnBack = true,
        onDismiss = onClose,
        footer = {
            UpdateModalButton(
                label = stringResource(R.string.set_b_close),
                primary = !canRetry && !needsSettings,
                modifier = (if (!canRetry && !needsSettings) Modifier.focusRequester(primaryFocus) else Modifier)
                    .testTag("update_error_close_button"),
                onClick = onClose,
            )
            if (needsSettings) {
                UpdateModalButton(
                    label = stringResource(R.string.upd_open_settings),
                    primary = true,
                    modifier = Modifier
                        .focusRequester(primaryFocus)
                        .testTag("update_error_settings_button"),
                    onClick = onOpenSettings,
                )
            } else if (canRetry) {
                UpdateModalButton(
                    label = stringResource(R.string.set_b_try_again),
                    primary = true,
                    modifier = Modifier
                        .focusRequester(primaryFocus)
                        .testTag("update_error_retry_button"),
                    onClick = onRetry,
                )
            }
        },
    ) {
        Text(
            text = state.message,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = SubRed,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(SubRedTint)
                .border(1.dp, SubRed.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                .padding(14.dp)
                .testTag("update_error_message"),
        )
    }
}

@Composable
private fun UpdMetaCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = UpdModalBody,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = LocalTheme.current.colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            fontSize = 14.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
