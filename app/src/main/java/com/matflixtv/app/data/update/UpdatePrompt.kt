package com.matflixtv.app.data.update

import com.matflixtv.app.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem

/**
 * Gate for automatic (non-manual) update prompts so they never interrupt onboarding,
 * initial loading, active fullscreen playback, multi-watch, settings, or critical dialogs.
 * Manual checks from Settings › About › Version always bypass this gate.
 */
internal fun canShowAutomaticUpdatePrompt(
    top: com.matflixtv.app.ui.Screen,
    manual: Boolean,
    flowState: UpdateFlowState,
    hasSubscriptionPrompt: Boolean = false,
    hasStremioPrompt: Boolean = false,
    hasParentalPrompt: Boolean = false,
    hasPairingPrompt: Boolean = false,
    hasRecordingPrompt: Boolean = false,
): Boolean {
    if (manual) return true
    if (flowState is UpdateFlowState.InProgress ||
        flowState is UpdateFlowState.Handover ||
        flowState is UpdateFlowState.PermissionRequired ||
        flowState is UpdateFlowState.Error
    ) {
        return true
    }
    if (hasSubscriptionPrompt || hasStremioPrompt || hasParentalPrompt || hasPairingPrompt || hasRecordingPrompt) {
        return false
    }
    return when (top) {
        com.matflixtv.app.ui.Screen.Home,
        com.matflixtv.app.ui.Screen.Live,
        com.matflixtv.app.ui.Screen.Vod,
        com.matflixtv.app.ui.Screen.Search,
        com.matflixtv.app.ui.Screen.Recordings,
        com.matflixtv.app.ui.Screen.Sports,
        -> true
        com.matflixtv.app.ui.Screen.Loading,
        is com.matflixtv.app.ui.Screen.Setup,
        is com.matflixtv.app.ui.Screen.Settings,
        is com.matflixtv.app.ui.Screen.Player,
        is com.matflixtv.app.ui.Screen.MultiWatch,
        is com.matflixtv.app.ui.Screen.Detail,
        is com.matflixtv.app.ui.Screen.Person,
        is com.matflixtv.app.ui.Screen.SportsMatch,
        -> false
    }
}

/** Central built-in updater modal host replacing the legacy side panel. */
@Composable
fun UpdatePrompt(
    updater: Updater,
    background: CoroutineScope,
    top: com.matflixtv.app.ui.Screen = com.matflixtv.app.ui.Screen.Home,
    hasSubscriptionPrompt: Boolean = false,
    hasStremioPrompt: Boolean = false,
    hasParentalPrompt: Boolean = false,
    hasPairingPrompt: Boolean = false,
    hasRecordingPrompt: Boolean = false,
) {
    val open by updater.prompt.collectAsState()
    val manual by updater.manualPrompt.collectAsState()
    val update by updater.available.collectAsState()
    val flowState by updater.flowState.collectAsState()
    val permission by updater.installPermission.collectAsState()
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current

    if (!open) return
    val effectiveState = when (flowState) {
        UpdateFlowState.Idle -> update?.let { UpdateFlowState.Available(it, manual = manual) } ?: return
        else -> flowState
    }
    if (!canShowAutomaticUpdatePrompt(
            top = top,
            manual = manual,
            flowState = effectiveState,
            hasSubscriptionPrompt = hasSubscriptionPrompt,
            hasStremioPrompt = hasStremioPrompt,
            hasParentalPrompt = hasParentalPrompt,
            hasPairingPrompt = hasPairingPrompt,
            hasRecordingPrompt = hasRecordingPrompt,
        )
    ) {
        return
    }

    when (effectiveState) {
        is UpdateFlowState.Available -> UpdateAvailableModal(
            update = effectiveState.update,
            currentVersion = updater.installedVersionName,
            permissionStatus = permission,
            onUpdateNow = { updater.beginUpdate(effectiveState.update, background) },
            onRemindLater = { scope.launch { updater.later() } },
        )
        is UpdateFlowState.PermissionRequired -> UpdatePermissionModal(
            recheckFailed = effectiveState.recheckFailed,
            onOpenSettings = { openInstallUnknownAppsSettings(context) },
            onCheckAgain = { updater.recheckPermissionAndContinue(background) },
            onCancel = { scope.launch { updater.later() } },
        )
        is UpdateFlowState.InProgress -> UpdateProgressModal(
            state = effectiveState,
            onCancel = { updater.cancelUpdate() },
        )
        is UpdateFlowState.Handover -> UpdateHandoverModal(
            update = effectiveState.update,
            onInstallUpdate = { background.launch { updater.confirmInstallHandover() } },
            onCancel = { updater.cancelUpdate() },
        )
        is UpdateFlowState.Error -> UpdateErrorModal(
            state = effectiveState,
            onRetry = { updater.beginUpdate(effectiveState.update, background) },
            onOpenSettings = {
                openInstallUnknownAppsSettings(context)
                updater.beginUpdate(effectiveState.update, background)
            },
            onClose = { scope.launch { updater.later() } },
        )
        UpdateFlowState.Idle -> Unit
    }
}

/**
 * "What's new": centered modal showing this version's structured release notes once after a
 * genuine upgrade. Automatically defers while onboarding or other critical dialogs are active.
 */
@Composable
fun WhatsNewPrompt(
    updater: Updater,
    top: com.matflixtv.app.ui.Screen = com.matflixtv.app.ui.Screen.Home,
    hasSubscriptionPrompt: Boolean = false,
    hasStremioPrompt: Boolean = false,
    hasUpdatePrompt: Boolean = false,
    hasParentalPrompt: Boolean = false,
    hasPairingPrompt: Boolean = false,
    hasRecordingPrompt: Boolean = false,
) {
    val notes by updater.whatsNewRelease.collectAsState()
    val scope = rememberCoroutineScope()
    val release = notes ?: return
    if (
        !canShowWhatsNewDialog(
            top = top,
            hasSubscriptionPrompt = hasSubscriptionPrompt,
            hasStremioPrompt = hasStremioPrompt,
            hasUpdatePrompt = hasUpdatePrompt,
            hasParentalPrompt = hasParentalPrompt,
            hasPairingPrompt = hasPairingPrompt,
            hasRecordingPrompt = hasRecordingPrompt,
        )
    ) {
        return
    }
    WhatsNewDialog(
        notes = release,
        onDismiss = { scope.launch { updater.closeWhatsNew() } },
    )
}

/** Pop-up text that Up/Down scroll while it's focused; at either end the key moves focus on (e.g. to OK). */
@Composable
fun ScrollText(text: String, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    Text(text, fontSize = 15.sp, color = Color.White, modifier = modifier.fillMaxWidth().heightIn(max = 300.dp)
        .clip(RoundedCornerShape(8.dp)).background(if (focused) Color(0x1FFFFFFF) else Color.Transparent)
        .onFocusChanged { focused = it.isFocused }
        .onPreviewKeyEvent { e ->
            val step = when (e.key) { Key.DirectionDown -> 150f; Key.DirectionUp -> -150f; else -> return@onPreviewKeyEvent false }
            if (if (step > 0) !scroll.canScrollForward else !scroll.canScrollBackward) return@onPreviewKeyEvent false
            if (e.type == KeyEventType.KeyDown) scope.launch { scroll.animateScrollBy(step) }
            true
        }.focusable().verticalScroll(scroll).padding(8.dp))
}
