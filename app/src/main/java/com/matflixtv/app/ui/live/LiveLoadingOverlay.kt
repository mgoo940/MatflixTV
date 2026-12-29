package com.matflixtv.app.ui.live

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.player.PreviewLoadState
import com.matflixtv.app.ui.Spinner
import kotlinx.coroutines.delay

/** Stage 1 threshold (3 s): show live loading info after normal fast channel switching. */
internal const val LIVE_LOADER_STAGE1_DELAY_MS = 3_000L

/** Stage 2 threshold (10 s total = +7 s): expand with slow-connection & VPN guidance. */
internal const val LIVE_LOADER_STAGE2_DELAY_MS = 10_000L

/** Two-stage live TV loading visual state shared by preview windows and fullscreen live playback. */
internal enum class LiveLoadingStage {
    /** Nothing shown (playback active, fast preview transition < 3 s, paused, radio, or terminal error). */
    NONE,
    /** Fullscreen immediate buffering spinner only (0–3 s). Never used in preview windows. */
    INITIAL_SPINNER,
    /** Stage 1 (3–10 s): loading spinner + "Loading channel…" + channel name. */
    LOADING_INFO,
    /** Stage 2 (10 s+): expanded notice with VPN recommendation while still attempting to connect. */
    EXTENDED_VPN_WARNING,
}

/**
 * Pure eligibility check for whether a live TV loading/buffering attempt is currently active and
 * allowed to display a loading indicator.
 *
 * Clears immediately on first frame (when not rebuffering), intentional pause, audio-only radio,
 * terminal error, stopped state, or preview URL mismatch / fullscreen handoff.
 */
internal fun isLiveLoadingEligible(
    state: PreviewLoadState,
    isFullscreen: Boolean,
    visible: Boolean = true,
    heldForFullScreen: Boolean = false,
    previewingUrl: String? = null,
    hasTerminalError: Boolean = false,
): Boolean {
    if (!visible || hasTerminalError) return false
    if (!isFullscreen && heldForFullScreen) return false
    if (!state.active || state.isRadio || state.failed || state.paused) return false
    if (!isFullscreen && previewingUrl != null && state.url != null && previewingUrl != state.url) return false
    return !state.firstFrameRendered || state.buffering
}

/**
 * Pure stage resolver shared by Home preview, TV Guide preview, and Fullscreen Live TV.
 *
 * - Preview (`isFullscreen = false`):
 *   - `0..2999 ms` -> [LiveLoadingStage.NONE]
 *   - `3000..9999 ms` -> [LiveLoadingStage.LOADING_INFO]
 *   - `>= 10000 ms` -> [LiveLoadingStage.EXTENDED_VPN_WARNING]
 * - Fullscreen (`isFullscreen = true`):
 *   - `0..2999 ms` -> [LiveLoadingStage.INITIAL_SPINNER]
 *   - `3000..9999 ms` -> [LiveLoadingStage.LOADING_INFO]
 *   - `>= 10000 ms` -> [LiveLoadingStage.EXTENDED_VPN_WARNING]
 */
internal fun computeLiveLoadingStage(
    state: PreviewLoadState,
    elapsedMs: Long,
    isFullscreen: Boolean,
    visible: Boolean = true,
    heldForFullScreen: Boolean = false,
    previewingUrl: String? = null,
    hasTerminalError: Boolean = false,
): LiveLoadingStage {
    if (!isLiveLoadingEligible(state, isFullscreen, visible, heldForFullScreen, previewingUrl, hasTerminalError)) {
        return LiveLoadingStage.NONE
    }
    val safeElapsed = elapsedMs.coerceAtLeast(0L)
    return when {
        safeElapsed >= LIVE_LOADER_STAGE2_DELAY_MS -> LiveLoadingStage.EXTENDED_VPN_WARNING
        safeElapsed >= LIVE_LOADER_STAGE1_DELAY_MS -> LiveLoadingStage.LOADING_INFO
        isFullscreen -> LiveLoadingStage.INITIAL_SPINNER
        else -> LiveLoadingStage.NONE
    }
}

/** Computes elapsed loading time in ms for [state] using [nowMs], preserving time across preview <-> fullscreen. */
internal fun elapsedLiveLoadingMs(state: PreviewLoadState, nowMs: Long): Long =
    if (state.startedAtMs > 0L) (nowMs - state.startedAtMs).coerceAtLeast(0L) else 0L

/** Remaining delay before Stage 1 (3 s); `0L` if already reached. */
internal fun remainingDelayToStage1Ms(elapsedMs: Long): Long =
    (LIVE_LOADER_STAGE1_DELAY_MS - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)

/** Remaining delay before Stage 2 (10 s total); `0L` if already reached. */
internal fun remainingDelayToStage2Ms(elapsedMs: Long): Long =
    (LIVE_LOADER_STAGE2_DELAY_MS - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)

/**
 * Tracks [LiveLoadingStage] using at most two targeted suspensions (at 3 s and 10 s total) with
 * zero polling loops. Preserves elapsed loading time automatically when transferring an actively
 * loading live stream between preview and fullscreen via [PreviewLoadState.startedAtMs], and cancels
 * immediately on channel switch, playback start/resume, intentional pause, or terminal error.
 */
@Composable
internal fun rememberLiveLoadingStage(
    state: PreviewLoadState,
    isFullscreen: Boolean,
    visible: Boolean = true,
    heldForFullScreen: Boolean = false,
    previewingUrl: String? = null,
    hasTerminalError: Boolean = false,
    clockMs: () -> Long = { SystemClock.elapsedRealtime() },
): LiveLoadingStage {
    val eligible = isLiveLoadingEligible(
        state = state,
        isFullscreen = isFullscreen,
        visible = visible,
        heldForFullScreen = heldForFullScreen,
        previewingUrl = previewingUrl,
        hasTerminalError = hasTerminalError,
    )
    var elapsedMs by remember(state.generation, state.url, state.startedAtMs, eligible) {
        mutableLongStateOf(if (eligible) elapsedLiveLoadingMs(state, clockMs()) else 0L)
    }
    LaunchedEffect(state.generation, state.url, state.startedAtMs, eligible) {
        if (!eligible) {
            elapsedMs = 0L
            return@LaunchedEffect
        }
        val originMs = state.startedAtMs.takeIf { it > 0L } ?: clockMs()
        val initial = (clockMs() - originMs).coerceAtLeast(0L)
        elapsedMs = initial
        val toStage1 = remainingDelayToStage1Ms(initial)
        if (toStage1 > 0L) {
            delay(toStage1)
            elapsedMs = (clockMs() - originMs).coerceAtLeast(LIVE_LOADER_STAGE1_DELAY_MS)
        }
        val afterStage1 = (clockMs() - originMs).coerceAtLeast(elapsedMs)
        val toStage2 = remainingDelayToStage2Ms(afterStage1)
        if (toStage2 > 0L) {
            delay(toStage2)
            elapsedMs = (clockMs() - originMs).coerceAtLeast(LIVE_LOADER_STAGE2_DELAY_MS)
        }
    }
    return computeLiveLoadingStage(
        state = state,
        elapsedMs = elapsedMs,
        isFullscreen = isFullscreen,
        visible = visible,
        heldForFullScreen = heldForFullScreen,
        previewingUrl = previewingUrl,
        hasTerminalError = hasTerminalError,
    )
}

/**
 * Shared non-focusable two-stage live TV loading indicator used in Home preview, TV Guide preview,
 * and Fullscreen Live TV. Never alters VOD or trailer playback.
 */
@Composable
internal fun LiveLoadingOverlay(
    stage: LiveLoadingStage,
    channelLabel: String?,
    compactForPreview: Boolean,
    modifier: Modifier = Modifier,
) {
    if (stage == LiveLoadingStage.NONE) return
    if (compactForPreview) {
        PreviewLiveLoadingContent(stage = stage, channelLabel = channelLabel, modifier = modifier)
    } else {
        FullscreenLiveLoadingContent(stage = stage, channelLabel = channelLabel, modifier = modifier)
    }
}

@Composable
private fun PreviewLiveLoadingContent(
    stage: LiveLoadingStage,
    channelLabel: String?,
    modifier: Modifier,
) {
    if (stage != LiveLoadingStage.LOADING_INFO && stage != LiveLoadingStage.EXTENDED_VPN_WARNING) return
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xA6000000)),
        contentAlignment = Alignment.Center,
    ) {
        when (stage) {
            LiveLoadingStage.LOADING_INFO -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 20.dp),
                ) {
                    Spinner(size = 24.dp, color = Color.White)
                    Text(
                        text = stringResource(R.string.live_preview_loading),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!channelLabel.isNullOrBlank()) {
                        Text(
                            text = channelLabel,
                            fontSize = 12.sp,
                            color = Color(0xCCFFFFFF),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            LiveLoadingStage.EXTENDED_VPN_WARNING -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .widthIn(max = 390.dp)
                        .background(Color(0xCC0D111A), RoundedCornerShape(12.dp))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Spinner(size = 18.dp, color = Color.White)
                        if (!channelLabel.isNullOrBlank()) {
                            Text(
                                text = channelLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xCCFFFFFF),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        VpnShieldIcon(size = 15.dp)
                        Text(
                            text = stringResource(R.string.live_loading_slow_title),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = stringResource(R.string.live_loading_slow_vpn_body),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Color(0xE0FFFFFF),
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(R.string.live_loading_slow_still_connecting),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xB3FFFFFF),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            else -> Unit
        }
    }
}

@Composable
private fun FullscreenLiveLoadingContent(
    stage: LiveLoadingStage,
    channelLabel: String?,
    modifier: Modifier,
) {
    when (stage) {
        LiveLoadingStage.INITIAL_SPINNER -> {
            Spinner(modifier = modifier, size = 40.dp)
        }
        LiveLoadingStage.LOADING_INFO -> {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = modifier
                    .widthIn(min = 210.dp, max = 380.dp)
                    .background(Color(0xCC0D111A), RoundedCornerShape(14.dp))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp))
                    .padding(horizontal = 24.dp, vertical = 16.dp),
            ) {
                Spinner(size = 28.dp, color = Color.White)
                Text(
                    text = stringResource(R.string.live_preview_loading),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!channelLabel.isNullOrBlank()) {
                    Text(
                        text = channelLabel,
                        fontSize = 13.sp,
                        color = Color(0xCCFFFFFF),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        LiveLoadingStage.EXTENDED_VPN_WARNING -> {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = modifier
                    .padding(horizontal = 32.dp)
                    .widthIn(max = 460.dp)
                    .background(Color(0xD90D111A), RoundedCornerShape(16.dp))
                    .border(1.dp, Color(0x38FFFFFF), RoundedCornerShape(16.dp))
                    .padding(horizontal = 28.dp, vertical = 20.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Spinner(size = 24.dp, color = Color.White)
                    if (!channelLabel.isNullOrBlank()) {
                        Text(
                            text = channelLabel,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xCCFFFFFF),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VpnShieldIcon(size = 18.dp)
                    Text(
                        text = stringResource(R.string.live_loading_slow_title),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = stringResource(R.string.live_loading_slow_vpn_body),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = Color(0xE6FFFFFF),
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.live_loading_slow_still_connecting),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xB3FFFFFF),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        LiveLoadingStage.NONE -> Unit
    }
}

/** Subtle vector shield icon drawn on Canvas to avoid adding external icon dependencies on Fire OS. */
@Composable
private fun VpnShieldIcon(
    size: Dp,
    tint: Color = Color(0xCC93C5FD),
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = (w * 0.11f).coerceAtLeast(1.5f)
        val shield = Path().apply {
            moveTo(w * 0.50f, h * 0.08f)
            lineTo(w * 0.86f, h * 0.22f)
            lineTo(w * 0.86f, h * 0.50f)
            cubicTo(w * 0.86f, h * 0.72f, w * 0.69f, h * 0.86f, w * 0.50f, h * 0.93f)
            cubicTo(w * 0.31f, h * 0.86f, w * 0.14f, h * 0.72f, w * 0.14f, h * 0.50f)
            lineTo(w * 0.14f, h * 0.22f)
            close()
        }
        drawPath(
            path = shield,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        val check = Path().apply {
            moveTo(w * 0.34f, h * 0.51f)
            lineTo(w * 0.46f, h * 0.63f)
            lineTo(w * 0.68f, h * 0.40f)
        }
        drawPath(
            path = check,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/**
 * Shared non-focusable user-friendly error overlay for live TV preview windows (Home & TV Guide)
 * and fullscreen live playback. Renders over an opaque dark surface so frozen frames from a
 * previously playing channel never remain visible underneath.
 */
@Composable
internal fun LiveErrorOverlay(
    error: com.matflixtv.app.player.LivePlaybackError,
    channelLabel: String?,
    compactForPreview: Boolean,
    modifier: Modifier = Modifier,
) {
    val titleText = when (error.category) {
        com.matflixtv.app.player.LiveErrorCategory.CHANNEL_OFFLINE -> stringResource(R.string.live_error_offline_title)
        com.matflixtv.app.player.LiveErrorCategory.AUTH_OR_SUBSCRIPTION -> stringResource(R.string.live_error_auth_title)
        com.matflixtv.app.player.LiveErrorCategory.NETWORK_CONNECTION -> stringResource(R.string.live_error_network_title)
        com.matflixtv.app.player.LiveErrorCategory.FORMAT_OR_DECODER -> stringResource(R.string.live_error_format_title)
        com.matflixtv.app.player.LiveErrorCategory.DRM -> stringResource(R.string.live_error_drm_title)
        com.matflixtv.app.player.LiveErrorCategory.GENERIC -> stringResource(R.string.live_error_generic_title)
    }
    val bodyText = error.customMessage ?: when (error.category) {
        com.matflixtv.app.player.LiveErrorCategory.CHANNEL_OFFLINE -> stringResource(R.string.live_error_offline_body)
        com.matflixtv.app.player.LiveErrorCategory.AUTH_OR_SUBSCRIPTION -> stringResource(R.string.live_error_auth_body)
        com.matflixtv.app.player.LiveErrorCategory.NETWORK_CONNECTION -> stringResource(R.string.live_error_network_body)
        com.matflixtv.app.player.LiveErrorCategory.FORMAT_OR_DECODER -> stringResource(R.string.live_error_format_body)
        com.matflixtv.app.player.LiveErrorCategory.DRM -> stringResource(R.string.live_error_drm_body)
        com.matflixtv.app.player.LiveErrorCategory.GENERIC -> stringResource(R.string.live_error_generic_body)
    }
    val showSupportHint = error.category != com.matflixtv.app.player.LiveErrorCategory.NETWORK_CONNECTION

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E17)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compactForPreview) 6.dp else 10.dp),
            modifier = Modifier
                .padding(horizontal = if (compactForPreview) 16.dp else 32.dp, vertical = if (compactForPreview) 10.dp else 16.dp)
                .widthIn(max = if (compactForPreview) 400.dp else 480.dp)
                .background(Color(0xE60D111A), RoundedCornerShape(if (compactForPreview) 12.dp else 16.dp))
                .border(1.dp, Color(0x38FFFFFF), RoundedCornerShape(if (compactForPreview) 12.dp else 16.dp))
                .padding(
                    horizontal = if (compactForPreview) 18.dp else 28.dp,
                    vertical = if (compactForPreview) 14.dp else 22.dp,
                ),
        ) {
            SignalAlertIcon(size = if (compactForPreview) 22.dp else 30.dp)
            if (!channelLabel.isNullOrBlank()) {
                Text(
                    text = channelLabel,
                    fontSize = if (compactForPreview) 11.sp else 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xB3FFFFFF),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = titleText,
                fontSize = if (compactForPreview) 14.sp else 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = bodyText,
                fontSize = if (compactForPreview) 11.5.sp else 14.sp,
                lineHeight = if (compactForPreview) 16.sp else 20.sp,
                color = Color(0xE0FFFFFF),
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (showSupportHint) {
                Text(
                    text = stringResource(R.string.live_error_support_hint),
                    fontSize = if (compactForPreview) 10.5.sp else 12.5.sp,
                    lineHeight = if (compactForPreview) 14.sp else 18.sp,
                    color = Color(0x99FFFFFF),
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Clean vector alert triangle drawn on Canvas matching [VpnShieldIcon] with zero extra dependencies. */
@Composable
private fun SignalAlertIcon(
    size: Dp,
    tint: Color = Color(0xFFFBBF24),
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = (w * 0.095f).coerceAtLeast(1.8f)
        val triangle = Path().apply {
            moveTo(w * 0.50f, h * 0.10f)
            lineTo(w * 0.90f, h * 0.86f)
            lineTo(w * 0.10f, h * 0.86f)
            close()
        }
        drawPath(
            path = triangle,
            color = tint,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        drawLine(
            color = tint,
            start = androidx.compose.ui.geometry.Offset(w * 0.50f, h * 0.38f),
            end = androidx.compose.ui.geometry.Offset(w * 0.50f, h * 0.60f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = tint,
            radius = (strokeWidth * 0.65f).coerceAtLeast(1.5f),
            center = androidx.compose.ui.geometry.Offset(w * 0.50f, h * 0.73f),
        )
    }
}
