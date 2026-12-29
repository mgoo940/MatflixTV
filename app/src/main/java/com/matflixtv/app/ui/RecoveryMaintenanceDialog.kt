package com.matflixtv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.ui.subscription.SubAmber
import com.matflixtv.app.ui.subscription.SubAmberTint
import com.matflixtv.app.ui.theme.LocalTheme

private val RecoveryModalScrim = Color(0xCC070B14)
private val RecoveryModalSurface = Color(0xFF131B2B)
private val RecoveryModalBorder = Color(0x4DFFB84D)
private val RecoveryModalBody = Color(0xFFDCE3F0)

/**
 * Determines whether the non-destructive corrupt-recovery-journal maintenance warning may appear on [top].
 * Never interrupts onboarding, loading, fullscreen playback, multi-watch, or competing critical modals,
 * and appears at most once per app session.
 */
internal fun canShowRecoveryMaintenanceWarning(
    top: Screen,
    corruptJournalDetected: Boolean,
    dismissedThisSession: Boolean,
    hasOtherModal: Boolean,
): Boolean {
    if (!corruptJournalDetected || dismissedThisSession || hasOtherModal) return false
    return when (top) {
        Screen.Loading,
        is Screen.Setup,
        is Screen.Player,
        Screen.MultiWatch,
        -> false
        else -> true
    }
}

/**
 * Compact central modal alerting the user when an unreadable/corrupt duplicate-playlist recovery
 * journal has been preserved untouched so automatic maintenance stays paused safely.
 */
@Composable
fun RecoveryMaintenanceDialog(onContinue: () -> Unit) {
    BackHandler(onBack = onContinue)
    val continueFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        for (i in 0 until 10) {
            withFrameNanos { }
            if (runCatching { continueFocus.requestFocus() }.isSuccess) break
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(RecoveryModalScrim)
            .padding(horizontal = 36.dp, vertical = 28.dp)
            .testTag("recovery_maintenance_dialog"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 380.dp, max = 560.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(RecoveryModalSurface)
                .border(1.dp, RecoveryModalBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.recovery_warning_title),
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = SubAmber,
                modifier = Modifier.testTag("recovery_maintenance_title"),
            )
            Text(
                text = stringResource(R.string.recovery_warning_body),
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = RecoveryModalBody,
                modifier = Modifier.testTag("recovery_maintenance_body"),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val accent = LocalTheme.current.colors.accent
                val buttonShape = RoundedCornerShape(10.dp)
                FocusBox(
                    onClick = onContinue,
                    modifier = Modifier
                        .focusRequester(continueFocus)
                        .testTag("recovery_maintenance_continue_button"),
                ) { isFocused ->
                    Box(
                        modifier = Modifier
                            .widthIn(min = 112.dp)
                            .clip(buttonShape)
                            .background(if (isFocused) accent else accent.copy(alpha = 0.72f))
                            .border(
                                width = if (isFocused) 2.dp else 1.dp,
                                color = if (isFocused) Color.White else Color.White.copy(alpha = 0.35f),
                                shape = buttonShape,
                            )
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.recovery_warning_continue),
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

/**
 * Persistent non-destructive status card displayed inside Settings › Playlists when a corrupt
 * recovery journal is present so maintenance attention remains visible after dismissing the modal.
 */
@Composable
fun RecoveryMaintenanceSettingsBanner(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SubAmberTint)
            .border(1.dp, RecoveryModalBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("recovery_maintenance_settings_banner"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.recovery_warning_title),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = SubAmber,
        )
        Text(
            text = stringResource(R.string.recovery_warning_settings_summary),
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = Color.White,
        )
    }
}
