package com.matflixtv.app.ui

import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.matflixtv.app.R
import kotlin.math.roundToInt

/** The logo's animation when the app opens from cold. A key or a tap skips it. */
class Opening(play: Boolean) {
    enum class Phase { PLAYING, COVERING, GONE }
    var phase by mutableStateOf(if (play) Phase.PLAYING else Phase.GONE)
    val playing get() = phase == Phase.PLAYING
    fun end() { if (playing) phase = Phase.COVERING }
    /** Not this time: the screens start at once. */
    fun skip() { if (playing) phase = Phase.GONE }
}

/** Only where the app doesn't open straight onto the last channel: a first run, or Last channel on start off (user, 2 Dec). */
internal fun opensWithLogo(start: List<Screen>) = start.lastOrNull() !is Screen.Player

/**
 * As setContent, after the opening logo. [content] isn't built while the logo moves (building it makes a box stutter, and
 * it starts the live preview): it is built under the finished logo, which then fades.
 */
fun ComponentActivity.setContentAfterLogo(opening: Opening, content: @Composable () -> Unit) = setContent {
    Box(Modifier.fillMaxSize()) {
        if (!opening.playing) content()
        if (opening.phase != Opening.Phase.GONE) OpeningLogo(opening)
    }
}

internal const val OPENING_MS = 1_500
private val out = CubicBezierEasing(.2f, .75f, .2f, 1f)

@Composable
private fun OpeningLogo(opening: Opening) {
    val context = LocalContext.current
    var logo by remember { mutableStateOf<ImageBitmap?>(null) }
    val progress = remember { Animatable(0f) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        logo = withContext(Dispatchers.IO) {
            runCatching {
                BitmapFactory.decodeResource(
                    context.resources,
                    R.drawable.ic_launcher_matflix_foreground,
                    BitmapFactory.Options().apply { inScaled = false },
                )?.asImageBitmap()
            }.onFailure { android.util.Log.w("Opening", "no logo", it) }.getOrNull()
        }
        // Never keep anyone out of the app over a picture.
        if (logo != null) progress.animateTo(1f, tween(OPENING_MS, easing = out))
        opening.end()
    }
    LaunchedEffect(opening.phase) {
        if (opening.phase != Opening.Phase.COVERING) return@LaunchedEffect
        progress.snapTo(1f)
        withFrameNanos { }; withFrameNanos { } // the screens' first, slow frames
        fade.animateTo(0f, tween(250))
        opening.phase = Opening.Phase.GONE
    }
    Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }) {
        drawRect(Color(0xFF01041D))
        logo?.let { img ->
            val p = progress.value
            val alpha = (p / 0.45f).coerceIn(0f, 1f)
            val scale = 0.88f + 0.12f * p
            val side = minOf(size.width * 0.38f, size.height * 0.56f) * scale
            val dst = IntSize(side.roundToInt(), side.roundToInt())
            val left = ((size.width - dst.width) / 2f).roundToInt()
            val top = ((size.height - dst.height) / 2f).roundToInt()
            drawImage(img, dstOffset = IntOffset(left, top), dstSize = dst, alpha = alpha, filterQuality = FilterQuality.High)
        }
    }
}
