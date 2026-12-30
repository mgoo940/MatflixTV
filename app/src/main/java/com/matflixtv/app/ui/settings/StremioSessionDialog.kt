package com.matflixtv.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.data.source.StremioSessionManager
import com.matflixtv.app.data.source.StremioSessionPrompt
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.theme.LocalTheme

private val StremioDialogSurface = Color(0xF5101A3A)

/**
 * Determines whether the current screen is actively targeting a Stremio source (`true`),
 * a non-Stremio source such as Matflix TV IPTV or Plex (`false`), or a general browsing screen (`null`).
 */
internal fun resolveStremioPromptContext(
    top: Screen,
    activePlaybackIsStremio: Boolean,
    detailProviderType: com.matflixtv.app.data.db.ProviderType?,
): Boolean? = when (top) {
    is Screen.Player -> !top.live && activePlaybackIsStremio
    is Screen.Detail -> top.item.streamUrl?.startsWith(com.matflixtv.app.data.source.STREMIO_PLAY) == true ||
        detailProviderType == com.matflixtv.app.data.db.ProviderType.STREMIO
    else -> null
}

/**
 * Determines whether a [StremioSessionPrompt] may display on [top].
 * - Live TV and non-Stremio VOD playback/detail screens (`isStremioContext == false`) are NEVER
 *   interrupted by Stremio session prompts, even if a stale urgent prompt is pending.
 * - User-initiated (`urgent == true`, e.g. trying to play a Stremio title) displays immediately
 *   when the active context is Stremio or neutral.
 * - Background-detected (`urgent == false`) waits until the user is on a browsing screen rather than
 *   interrupting active fullscreen video, multi-watch, or settings flows.
 */
internal fun shouldShowStremioSessionPrompt(
    prompt: StremioSessionPrompt?,
    top: Screen,
    isStremioContext: Boolean? = null,
): Boolean {
    if (prompt == null) return false
    if (top == Screen.MultiWatch) return false
    if (top is Screen.Player && top.live) return false
    if (top is Screen.Player && isStremioContext == false) return false
    if (top is Screen.Detail && isStremioContext == false) return false
    if (prompt.urgent) return true
    return when (top) {
        Screen.Home,
        Screen.Live,
        Screen.Vod,
        Screen.Search,
        Screen.Recordings,
        Screen.Sports,
        is Screen.Detail,
        -> true
        Screen.Loading,
        is Screen.Setup,
        is Screen.Settings,
        is Screen.Player,
        is Screen.SportsMatch,
        is Screen.Person,
        Screen.MultiWatch,
        -> false
    }
}

/** Global host placed in MainActivity's overlay stack for expired Stremio account sessions. */
@Composable
fun StremioSessionPromptHost(
    manager: StremioSessionManager,
    top: Screen,
    onReconnect: (providerId: Long) -> Unit,
    isStremioContext: Boolean? = null,
) {
    val prompt by manager.prompt.collectAsState()
    if (!shouldShowStremioSessionPrompt(prompt, top, isStremioContext)) return
    val active = prompt ?: return
    StremioSessionExpiredDialog(
        fallbackActive = active.fallbackActive,
        onReconnect = {
            manager.acknowledgeForReconnect(active.providerId)
            onReconnect(active.providerId)
        },
        onLater = { manager.dismissPrompt(active.providerId) },
    )
}

/** Compact, Fire-TV-remote-accessible dialog shown when Stremio explicitly reports an expired session. */
@Composable
fun StremioSessionExpiredDialog(
    fallbackActive: Boolean = false,
    onReconnect: () -> Unit,
    onLater: () -> Unit,
) {
    val primaryFocus = remember { FocusRequester() }
    val colors = LocalTheme.current.colors
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { primaryFocus.requestFocus() }
    }
    Dialog(
        onDismissRequest = onLater,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .widthIn(min = 380.dp, max = 520.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(StremioDialogSurface)
                .border(1.5.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                .padding(horizontal = 28.dp, vertical = 24.dp)
                .testTag("stremio_session_expired_dialog"),
        ) {
            Text(
                text = stringResource(R.string.stremio_session_expired_title),
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(
                    if (fallbackActive) R.string.stremio_session_expired_fallback_body
                    else R.string.stremio_session_expired_body,
                ),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = Color(0xFFD6DCE8),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(22.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FocusBox(
                    onClick = onReconnect,
                    modifier = Modifier
                        .focusRequester(primaryFocus)
                        .testTag("stremio_reconnect_button"),
                ) { focused ->
                    Text(
                        text = stringResource(R.string.stremio_session_reconnect),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (focused) Color.Black else Color.White,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (focused) Color.White else colors.accent.copy(alpha = 0.28f))
                            .border(
                                width = 1.5.dp,
                                color = if (focused) Color.White else colors.accent.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(10.dp),
                            )
                            .padding(horizontal = 20.dp, vertical = 11.dp),
                    )
                }
                FocusBox(
                    onClick = onLater,
                    modifier = Modifier.testTag("stremio_later_button"),
                ) { focused ->
                    Text(
                        text = stringResource(R.string.set_b_later),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (focused) Color.Black else Color(0xFFD6DCE8),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (focused) Color.White else Color(0x26FFFFFF))
                            .border(
                                width = 1.5.dp,
                                color = if (focused) Color.White else Color(0x40FFFFFF),
                                shape = RoundedCornerShape(10.dp),
                            )
                            .padding(horizontal = 20.dp, vertical = 11.dp),
                    )
                }
            }
        }
    }
}
