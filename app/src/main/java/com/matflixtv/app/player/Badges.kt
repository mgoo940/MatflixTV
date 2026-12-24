package com.matflixtv.app.player

import kotlin.math.roundToInt

/** What the playing stream is, as far as the player knows; null = not known (yet). */
/** [measuredFrameRate]: timed from the first frames when the stream doesn't say ([frameRate] null); used by Match frame rate (#100) and the FPS badge (#127). */
data class StreamFormats(val height: Int?, val frameRate: Float?, val audioChannels: Int?, val measuredFrameRate: Float? = null, val width: Int? = null) {
    /** Sound and no picture. */
    val radio: Boolean get() = height == null && audioChannels != null
    companion object { val UNKNOWN = StreamFormats(null, null, null) }
}

/** Overlay badges (spec §4.2): resolution, frame rate, audio layout — unknowns left out. */
/** By height only, so widescreen crops count as their source (#91): 1920x800 is FULL HD, 3840x1600 is 4K; 2560x1440 stays FULL HD. */
fun resolutionLabel(height: Int): String = when { height < 720 -> "SD"; height == 720 -> "HD"; height <= 1440 -> "FULL HD"; else -> "4K" }

fun badges(f: StreamFormats): List<String> = listOfNotNull(
    f.height?.let(::resolutionLabel),
    (f.frameRate ?: f.measuredFrameRate)?.let { "${it.roundToInt()} FPS" }, // most IPTV streams don't say: the measured rate (#127)
    when (f.audioChannels) { 1 -> "MONO"; 2 -> "STEREO"; 6 -> "5.1"; 8 -> "7.1"; else -> null },
)

/**
 * Frames per second from presentation timestamps (µs) in decode order: the mean of the gaps near the median, so a skipped or
 * doubled frame doesn't count. Mean, not median: some streams round stamps to whole ms (17, 17, 16 ms at 59.94 fps), where
 * the median alone said 58.8 fps and nothing was matched (#100).
 */
fun frameRateFrom(pts: LongArray): Float? {
    val gaps = pts.sorted().zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
    val mid = gaps.getOrNull(gaps.size / 2) ?: return null
    val near = gaps.filter { it in mid / 2..mid * 3 / 2 }
    return (1_000_000.0 / near.average()).toFloat()
}

/** Gaps differ by a ms or more (stamps rounded to whole ms): more frames are needed to tell 59.94 from 60. */
fun roughStamps(pts: LongArray): Boolean {
    val gaps = pts.sorted().zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
    val mid = gaps.getOrNull(gaps.size / 2) ?: return false
    val near = gaps.filter { it in mid / 2..mid * 3 / 2 }
    return near.last() - near.first() >= 900
}
