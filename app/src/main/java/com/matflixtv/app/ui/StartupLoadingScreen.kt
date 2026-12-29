package com.matflixtv.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.ui.theme.LocalTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Discrete phases of startup maintenance so the loading screen can reflect genuine progress. */
enum class StartupMaintenancePhase {
    STARTING,
    UPDATING_SETTINGS,
    SECURING_PLAYLISTS,
    CONSOLIDATING_PLAYLISTS,
    VERIFYING_PLAYLISTS,
    OPENING,
    READY,
    FAILED,
}

/** Observable startup maintenance status rendered while [Screen.Loading] is active. */
data class StartupMaintenanceState(
    val phase: StartupMaintenancePhase = StartupMaintenancePhase.STARTING,
    val isPostUpdate: Boolean = false,
    val errorDetail: String? = null,
    val canRetry: Boolean = false,
)

/**
 * Distinguishes a genuine package update from a fresh install while tolerating tiny (< 5 s)
 * package installer timestamp jitter between [firstInstallTime] and [lastUpdateTime].
 */
internal fun isPackageUpdatedSinceInstall(
    firstInstallTime: Long,
    lastUpdateTime: Long,
    toleranceMs: Long = 5_000L,
): Boolean = firstInstallTime > 0L && lastUpdateTime > firstInstallTime + toleranceMs

/**
 * Determines whether startup maintenance represents a genuine post-update migration/recovery pass
 * so the branded loading screen displays the update preparation messaging instead of generic loading.
 */
internal fun detectPostUpdateMaintenance(
    currentVersionName: String,
    currentVersionCode: Int,
    storedVersionName: String?,
    storedVersionCode: Int?,
    packageUpdated: Boolean,
    hasPendingRecoveryJournal: Boolean,
    hasExistingData: Boolean,
    recoveryDone: Boolean,
): Boolean {
    if (hasPendingRecoveryJournal) return true
    if (storedVersionCode != null && storedVersionCode < currentVersionCode) return true
    if (!storedVersionName.isNullOrBlank() && storedVersionName != currentVersionName && hasExistingData) return true
    if (packageUpdated && hasExistingData && !recoveryDone) return true
    return false
}

private val StartupBgTop = Color(0xFF01041D)
private val StartupBgBottom = Color(0xFF08112B)
private val StartupCardBg = Color(0xCC0D162D)
private val StartupCardBorder = Color(0x33FFFFFF)
private val StartupSubtitle = Color(0xFFB8C4DC)

/**
 * Branded Matflix TV loading screen displayed whenever [Screen.Loading] is visible (such as when
 * post-update playlist maintenance outlasts the opening logo animation, or if startup needs retry).
 */
@Composable
fun StartupLoadingScreen(
    state: StartupMaintenanceState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val accent = LocalTheme.current.colors.accent
    var logo by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(Unit) {
        logo = withContext(Dispatchers.IO) {
            runCatching {
                BitmapFactory.decodeResource(
                    context.resources,
                    R.drawable.ic_launcher_matflix_foreground,
                    BitmapFactory.Options().apply { inScaled = false },
                )?.asImageBitmap()
            }.getOrNull()
        }
    }

    val stageRes = when (state.phase) {
        StartupMaintenancePhase.STARTING -> R.string.startup_loading_subtitle
        StartupMaintenancePhase.UPDATING_SETTINGS -> R.string.startup_stage_settings
        StartupMaintenancePhase.SECURING_PLAYLISTS -> R.string.startup_stage_securing
        StartupMaintenancePhase.CONSOLIDATING_PLAYLISTS -> R.string.startup_stage_consolidating
        StartupMaintenancePhase.VERIFYING_PLAYLISTS -> R.string.startup_stage_verifying
        StartupMaintenancePhase.OPENING, StartupMaintenancePhase.READY -> R.string.startup_stage_opening
        StartupMaintenancePhase.FAILED -> R.string.startup_error_title
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(StartupBgTop, StartupBgBottom)))
            .padding(horizontal = 48.dp, vertical = 32.dp)
            .testTag("startup_loading_screen"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 360.dp, max = 540.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(StartupCardBg)
                .border(1.dp, StartupCardBorder, RoundedCornerShape(20.dp))
                .padding(horizontal = 36.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            logo?.let { img ->
                Image(
                    bitmap = img,
                    contentDescription = stringResource(R.string.startup_loading_title),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .size(96.dp)
                        .testTag("startup_loading_logo"),
                )
            }

            if (state.phase == StartupMaintenancePhase.FAILED) {
                Text(
                    text = stringResource(R.string.startup_error_title),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("startup_error_title"),
                )
                Text(
                    text = stringResource(R.string.startup_error_message),
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = StartupSubtitle,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("startup_error_message"),
                )
                Spacer(Modifier.height(4.dp))
                val retryFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) {
                    repeat(8) {
                        withFrameNanos { }
                        if (runCatching { retryFocus.requestFocus() }.isSuccess) return@LaunchedEffect
                    }
                }
                val shape = RoundedCornerShape(10.dp)
                FocusBox(
                    onClick = onRetry,
                    modifier = Modifier
                        .focusRequester(retryFocus)
                        .testTag("startup_retry_button"),
                ) { isFocused ->
                    Box(
                        modifier = Modifier
                            .widthIn(min = 140.dp)
                            .clip(shape)
                            .background(if (isFocused) accent else accent.copy(alpha = 0.78f))
                            .border(
                                width = if (isFocused) 2.dp else 1.dp,
                                color = if (isFocused) Color.White else Color.White.copy(alpha = 0.35f),
                                shape = shape,
                            )
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.startup_retry_button),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                        )
                    }
                }
            } else {
                val heading = if (state.isPostUpdate) {
                    stringResource(R.string.startup_updating_title)
                } else {
                    stringResource(R.string.startup_loading_title)
                }
                Text(
                    text = heading,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("startup_loading_heading"),
                )
                if (state.isPostUpdate) {
                    Text(
                        text = stringResource(R.string.startup_updating_message),
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = StartupSubtitle,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("startup_updating_message"),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Spinner(
                    size = 28.dp,
                    color = accent,
                    modifier = Modifier.testTag("startup_loading_spinner"),
                )
                Text(
                    text = stringResource(stageRes),
                    fontSize = 12.sp,
                    color = StartupSubtitle.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("startup_loading_stage"),
                )
            }
        }
    }
}
