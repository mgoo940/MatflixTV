package com.matflixtv.app.ui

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.ui.subscription.SubAmber
import com.matflixtv.app.ui.subscription.SubAmberTint
import com.matflixtv.app.ui.theme.LocalTheme

private val ConnectionLimitSurface = Color(0xF5101A3A)

/**
 * Compact, centralized Matflix TV notification shown when a Multi-Watch stream selection
 * exceeds the user's simultaneous subscription connection limit.
 * Styled consistently with SubscriptionDialogs and WhatsNewDialog, with OK auto-focused and
 * full D-pad OK/Back dismissal support.
 */
@Composable
fun ConnectionLimitDialog(
    alert: ConnectionLimitAlert,
    onDismiss: () -> Unit,
) {
    val okFocus = remember { FocusRequester() }
    LaunchedEffect(alert) {
        withFrameNanos { }
        runCatching { okFocus.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(ConnectionLimitSurface)
                .border(1.5.dp, SubAmber.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp)
                .testTag("connection_limit_dialog"),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(SubAmberTint)
                        .border(1.5.dp, SubAmber.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    ConnectionLimitWarningIcon(tint = SubAmber, modifier = Modifier.size(22.dp))
                }
                Text(
                    text = stringResource(R.string.multi_conn_limit_title),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier.testTag("connection_limit_title"),
                )
            }

            Spacer(Modifier.height(12.dp))

            val messageText = if (alert.maxConnections != null && alert.maxConnections > 0) {
                pluralStringResource(R.plurals.multi_conn_limit_body, alert.maxConnections, alert.maxConnections)
            } else {
                stringResource(R.string.multi_conn_limit_body_provider)
            }
            Text(
                text = messageText,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                modifier = Modifier.testTag("connection_limit_message"),
            )

            Spacer(Modifier.height(10.dp))

            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x14FFFFFF))
                    .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (alert.maxConnections != null && alert.maxConnections > 0) {
                    Text(
                        text = stringResource(R.string.multi_conn_limit_max, alert.maxConnections),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = SubAmber,
                        modifier = Modifier.testTag("connection_limit_max"),
                    )
                }
                if (alert.requiredConnections > 0) {
                    Text(
                        text = stringResource(R.string.multi_conn_limit_required, alert.requiredConnections),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        modifier = Modifier.testTag("connection_limit_required"),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = stringResource(R.string.multi_conn_limit_upgrade),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = LocalTheme.current.colors.muted,
                modifier = Modifier.testTag("connection_limit_footer"),
            )

            Spacer(Modifier.height(16.dp))

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FocusBox(
                    onClick = onDismiss,
                    modifier = Modifier
                        .focusRequester(okFocus)
                        .testTag("connection_limit_ok"),
                ) { focused ->
                    val bg = if (focused) Color.White else SubAmber.copy(alpha = 0.28f)
                    val border = if (focused) Color.White else SubAmber.copy(alpha = 0.7f)
                    val fg = if (focused) Color.Black else Color.White
                    Row(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(bg)
                            .border(1.dp, border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.sub_ok),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = fg,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionLimitWarningIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.semantics { contentDescription = "Connection limit reached warning" }) {
        val stroke = Stroke(width = size.minDimension * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(size.width * 0.5f, size.height * 0.14f)
            lineTo(size.width * 0.88f, size.height * 0.84f)
            lineTo(size.width * 0.12f, size.height * 0.84f)
            close()
        }
        drawPath(path, tint, style = stroke)
        drawLine(
            color = tint,
            start = Offset(size.width * 0.5f, size.height * 0.38f),
            end = Offset(size.width * 0.5f, size.height * 0.60f),
            strokeWidth = stroke.width,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = tint,
            radius = size.minDimension * 0.055f,
            center = Offset(size.width * 0.5f, size.height * 0.72f),
        )
    }
}
