package com.matflixtv.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import com.matflixtv.app.data.search.PlaybackQualityOption
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.theme.LocalTheme
import kotlinx.coroutines.delay

/**
 * Compact, centralised Matflix TV playback quality selection popup shown before starting playback
 * whenever multiple distinct local playlist quality variants exist for a movie or episode.
 *
 * - Auto-highlights the user's preferred quality option ([preferredIndex]).
 * - Guards against accidental OK key carry-over from the Play button press.
 * - Pressing Back or selecting Cancel dismisses cleanly without starting any stream.
 */
@Composable
internal fun PlaybackQualityDialog(
    options: List<PlaybackQualityOption>,
    preferredIndex: Int,
    subtitle: String? = null,
    onSelect: (PlaybackQualityOption) -> Unit,
    onDismiss: () -> Unit,
) {
    if (options.isEmpty()) return
    val targetIndex = preferredIndex.coerceIn(0, options.lastIndex)
    val initialFocus = remember { FocusRequester() }
    // Protect against an OK/Enter key press that opened this dialog immediately activating an option.
    var armed by remember { mutableStateOf(false) }

    LaunchedEffect(options.size, targetIndex) {
        withFrameNanos { }
        runCatching { initialFocus.requestFocus() }
        delay(180)
        armed = true
    }

    val theme = LocalTheme.current
    val modalShape = RoundedCornerShape(14.dp)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .onPreviewKeyEvent { e ->
                    if (!armed && (e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                        if (e.type == KeyEventType.KeyUp) armed = true
                        true
                    } else if (e.type == KeyEventType.KeyDown && e.key == Key.Back) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                },
        ) {
            Column(
                modifier = Modifier
                    .width(380.dp)
                    .clip(modalShape)
                    .background(Color(0xF5101A3A))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), modalShape)
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .testTag("vod_quality_dialog"),
            ) {
                Text(
                    text = stringResource(R.string.vod_quality_dialog_title),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 12.sp,
                        color = theme.colors.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    options.forEachIndexed { index, option ->
                        val isPreferred = index == targetIndex
                        FocusBox(
                            onClick = { if (armed) onSelect(option) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(if (isPreferred) Modifier.focusRequester(initialFocus) else Modifier)
                                .testTag("vod_quality_option_${option.tier.name.lowercase()}"),
                        ) { focused ->
                            val rowShape = RoundedCornerShape(9.dp)
                            val rowBg = if (focused) Color.White else Color(0x26FFFFFF)
                            val textColor = if (focused) Color(0xFF0A1753) else Color.White
                            val borderColor = if (focused) Color.White else Color.White.copy(alpha = 0.12f)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(rowBg)
                                    .border(1.dp, borderColor, rowShape)
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                            ) {
                                Text(
                                    text = option.label,
                                    fontSize = 14.sp,
                                    fontWeight = if (focused || isPreferred) FontWeight.SemiBold else FontWeight.Medium,
                                    color = textColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isPreferred) {
                                    Text(
                                        text = stringResource(R.string.vod_quality_preferred_badge),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (focused) Color(0xFF1A39A6) else Color(0xFF38BDF8),
                                        modifier = Modifier
                                            .padding(start = 10.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(
                                                if (focused) Color(0x1F1A39A6) else Color(0x2938BDF8),
                                            )
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                FocusBox(
                    onClick = { if (armed) onDismiss() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("vod_quality_cancel"),
                ) { focused ->
                    val btnShape = RoundedCornerShape(9.dp)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(btnShape)
                            .background(if (focused) Color.White else Color(0x1AFFFFFF))
                            .border(
                                1.dp,
                                if (focused) Color.White else Color.White.copy(alpha = 0.14f),
                                btnShape,
                            )
                            .padding(vertical = 9.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.vod_quality_cancel),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (focused) Color(0xFF0A1753) else Color.White.copy(alpha = 0.85f),
                        )
                    }
                }
            }
        }
    }
}
