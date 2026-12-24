package com.matflixtv.app.ui.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight blurred backdrop (or artwork-derived colour gradient fallback) for portrait/square
 * EPG images displayed inside 16:9 Home channel cards. Works uniformly across Android API 25–35+
 * (including older Fire TV devices where RenderEffect / Modifier.blur is unavailable).
 */
internal data class AdaptiveArtworkBackdrop(
    val blurredImage: ImageBitmap?,
    val gradientColors: List<Color>,
)

internal object HomeArtworkBlur {
    private const val BLUR_WIDTH = 48
    private const val BLUR_HEIGHT = 27
    private const val BLUR_RADIUS = 4
    private const val MAX_CACHE = 48

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, AdaptiveArtworkBackdrop>(MAX_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AdaptiveArtworkBackdrop>?): Boolean =
            size > MAX_CACHE
    }

    /** Returns an already-computed blurred backdrop from the LRU cache, if present. */
    fun cached(url: String): AdaptiveArtworkBackdrop? = synchronized(lock) { cache[url] }

    /**
     * Generates a soft, low-resolution blurred copy + complementary 2-stop gradient from [drawable]
     * off the main thread and caches it under [url]. Never throws.
     */
    suspend fun generate(url: String, drawable: Drawable): AdaptiveArtworkBackdrop {
        cached(url)?.let { return it }
        val result = withContext(Dispatchers.Default) {
            runCatching { buildBackdrop(drawable) }
                .getOrElse { AdaptiveArtworkBackdrop(null, DEFAULT_GRADIENT) }
        }
        synchronized(lock) { cache[url] = result }
        return result
    }

    internal fun buildBackdrop(drawable: Drawable): AdaptiveArtworkBackdrop {
        if (drawable is ColorDrawable) {
            val base = Color(drawable.color)
            val darker = darken(base, 0.45f)
            val deep = darken(base, 0.22f)
            return AdaptiveArtworkBackdrop(null, listOf(darker, deep))
        }

        val small = renderDownscaled(drawable, BLUR_WIDTH, BLUR_HEIGHT)
            ?: return AdaptiveArtworkBackdrop(null, DEFAULT_GRADIENT)

        val pixels = IntArray(BLUR_WIDTH * BLUR_HEIGHT)
        small.getPixels(pixels, 0, BLUR_WIDTH, 0, 0, BLUR_WIDTH, BLUR_HEIGHT)

        val topLeft = darken(Color(pixels[BLUR_WIDTH * 2 + 2]), 0.55f)
        val bottomRight = darken(Color(pixels[BLUR_WIDTH * (BLUR_HEIGHT - 3) + (BLUR_WIDTH - 3)]), 0.35f)
        val gradient = listOf(topLeft, bottomRight)

        // Two-pass separable box blur closely approximates a Gaussian blur in <1ms on 48x27 pixels.
        repeat(2) {
            boxBlurHorizontal(pixels, BLUR_WIDTH, BLUR_HEIGHT, BLUR_RADIUS)
            boxBlurVertical(pixels, BLUR_WIDTH, BLUR_HEIGHT, BLUR_RADIUS)
        }
        small.setPixels(pixels, 0, BLUR_WIDTH, 0, 0, BLUR_WIDTH, BLUR_HEIGHT)
        return AdaptiveArtworkBackdrop(small.asImageBitmap(), gradient)
    }

    private fun renderDownscaled(drawable: Drawable, width: Int, height: Int): Bitmap? {
        val srcBitmap = (drawable as? BitmapDrawable)?.bitmap
        if (srcBitmap != null && !srcBitmap.isRecycled) {
            // Software copy if hardware-backed so getPixels() is safe on API 26+.
            val readable = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                srcBitmap.config == Bitmap.Config.HARDWARE
            ) {
                srcBitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                srcBitmap
            }
            if (readable != null) {
                return try {
                    val scaled = Bitmap.createScaledBitmap(readable, width, height, true)
                    if (scaled.config == Bitmap.Config.ARGB_8888 && scaled.isMutable) {
                        scaled
                    } else {
                        scaled.copy(Bitmap.Config.ARGB_8888, true).also {
                            if (scaled !== readable && scaled !== it) scaled.recycle()
                        }
                    }
                } finally {
                    if (readable !== srcBitmap) readable.recycle()
                }
            }
        }
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val oldBounds = drawable.copyBounds()
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        drawable.bounds = oldBounds
        return out
    }

    private fun boxBlurHorizontal(pixels: IntArray, w: Int, h: Int, radius: Int) {
        val tmp = IntArray(w)
        val div = radius * 2 + 1
        for (y in 0 until h) {
            val row = y * w
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = pixels[row + i.coerceIn(0, w - 1)]
                rSum += (c shr 16) and 0xFF
                gSum += (c shr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (x in 0 until w) {
                tmp[x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val add = pixels[row + (x + radius + 1).coerceAtMost(w - 1)]
                val sub = pixels[row + (x - radius).coerceAtLeast(0)]
                rSum += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                gSum += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                bSum += (add and 0xFF) - (sub and 0xFF)
            }
            System.arraycopy(tmp, 0, pixels, row, w)
        }
    }

    private fun boxBlurVertical(pixels: IntArray, w: Int, h: Int, radius: Int) {
        val tmp = IntArray(h)
        val div = radius * 2 + 1
        for (x in 0 until w) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = pixels[i.coerceIn(0, h - 1) * w + x]
                rSum += (c shr 16) and 0xFF
                gSum += (c shr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (y in 0 until h) {
                tmp[y] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                val add = pixels[(y + radius + 1).coerceAtMost(h - 1) * w + x]
                val sub = pixels[(y - radius).coerceAtLeast(0) * w + x]
                rSum += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                gSum += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                bSum += (add and 0xFF) - (sub and 0xFF)
            }
            for (y in 0 until h) {
                pixels[y * w + x] = tmp[y]
            }
        }
    }

    private fun darken(color: Color, factor: Float): Color =
        Color(
            red = (color.red * factor).coerceIn(0f, 1f),
            green = (color.green * factor).coerceIn(0f, 1f),
            blue = (color.blue * factor).coerceIn(0f, 1f),
            alpha = 1f,
        )

    val DEFAULT_GRADIENT = listOf(Color(0xFF1D2434), Color(0xFF0E131D))
}
