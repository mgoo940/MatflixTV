package com.matflixtv.app.player

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoDecoderException

/**
 * Bounded video decoder recovery for live playback.
 *
 * When a hardware video decoder stalls (no first frame while audio plays, frozen frames mid-stream)
 * or fails during initialization/decoding, this tracker excludes that decoder for the current stream
 * so the rebuilt renderer selects the next available alternative decoder (including software fallback).
 * Decoders that repeatedly stall across distinct streams are deprioritized for the rest of the session.
 */
internal class VideoDecoderRecovery(
    private val maxRecoveriesPerStream: Int = MAX_VIDEO_RECOVERIES,
    private val sessionExcludeThreshold: Int = SESSION_EXCLUDE_THRESHOLD,
) {
    private val streamExcluded = LinkedHashSet<String>()
    private val countedThisStream = HashSet<String>()
    private val sessionStallCounts = HashMap<String, Int>()
    private val sessionExcluded = LinkedHashSet<String>()
    private var attempts = 0

    fun resetForNewStream() {
        streamExcluded.clear()
        countedThisStream.clear()
        attempts = 0
    }

    fun resetSession() {
        resetForNewStream()
        sessionStallCounts.clear()
        sessionExcluded.clear()
    }

    fun attemptsUsed(): Int = attempts

    fun remainingAttempts(): Int = (maxRecoveriesPerStream - attempts).coerceAtLeast(0)

    fun excludedForCurrentStream(): Set<String> = LinkedHashSet(streamExcluded + sessionExcluded)

    /**
     * Records a video decoder stall or error for the active stream.
     * Returns `true` if another bounded recovery attempt is allowed, `false` once exhausted.
     */
    fun recordStallOrError(decoderName: String?): Boolean {
        if (attempts >= maxRecoveriesPerStream) return false
        attempts++
        val name = decoderName?.takeIf { it.isNotBlank() }
        if (name != null) {
            streamExcluded += name
            if (countedThisStream.add(name)) {
                val count = (sessionStallCounts[name] ?: 0) + 1
                sessionStallCounts[name] = count
                if (count >= sessionExcludeThreshold) {
                    sessionExcluded += name
                }
            }
        }
        return true
    }

    /**
     * Filters candidate decoders, moving excluded decoders out of selection while never returning
     * an empty list when at least one candidate exists.
     */
    fun <T> filterCandidates(candidates: List<T>, nameOf: (T) -> String): List<T> {
        if (candidates.size <= 1) return candidates
        val preferred = candidates.filterNot { val n = nameOf(it); n in streamExcluded || n in sessionExcluded }
        if (preferred.isNotEmpty()) return preferred
        val withoutCurrent = candidates.filterNot { nameOf(it) in streamExcluded }
        return if (withoutCurrent.isNotEmpty()) withoutCurrent else candidates
    }

    @OptIn(UnstableApi::class)
    fun selector(delegate: MediaCodecSelector = MediaCodecSelector.DEFAULT): MediaCodecSelector =
        MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val all = delegate.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            if (mimeType.startsWith("video/", ignoreCase = true)) {
                filterCandidates(all, MediaCodecInfo::name)
            } else {
                all
            }
        }

    companion object {
        const val MAX_VIDEO_RECOVERIES = 3
        const val SESSION_EXCLUDE_THRESHOLD = 2
    }
}

internal fun isSoftwareVideoDecoder(codecName: String): Boolean {
    val n = codecName.lowercase(java.util.Locale.ROOT)
    return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw.")
}

/**
 * Hardware decoders on Amlogic, MediaTek, Nvidia, Rockchip, Allwinner and Android 9 / older Fire TV
 * devices frequently display frozen frames from the previous channel when reused across live channel
 * switches or format changes. Returning `true` forces a clean decoder instance instead of reuse.
 */
internal fun shouldAvoidCodecReuse(
    codecName: String,
    sdkInt: Int,
    oldWidth: Int,
    oldHeight: Int,
    newWidth: Int,
    newHeight: Int,
    oldMime: String?,
    newMime: String?,
): Boolean {
    if (isSoftwareVideoDecoder(codecName)) return false
    val n = codecName.lowercase(java.util.Locale.ROOT)
    // Android 9 (API 28) and older Fire TV hardware decoders commonly freeze on reuse across live zaps.
    if (sdkInt <= 28) return true
    val sizeChanged = oldWidth != newWidth || oldHeight != newHeight
    val mimeChanged = oldMime != null && newMime != null && !oldMime.equals(newMime, ignoreCase = true)
    // Amlogic and MediaTek TV chipsets can stall even on same-dimension channel switches on Android 10 or format changes.
    if (n.contains("amlogic") || n.contains("mtk") || n.contains("mediatek")) {
        return sdkInt <= 29 || sizeChanged || mimeChanged
    }
    // Nvidia Shield (#76) and other TV SoCs (Rockchip/Allwinner/Realtek/HiSilicon/Exynos/QCOM) on dimension or mime change.
    if (sizeChanged || mimeChanged) {
        return n.startsWith("omx.nvidia") || n.contains("nvidia") ||
            n.contains("rk.") || n.contains("rockchip") ||
            n.contains("allwinner") || n.contains("realtek") || n.contains("hisi")
    }
    return false
}

/**
 * Devices where `MediaCodec.setOutputSurface` drops buffers or stalls frames across preview/fullscreen
 * or channel switches (Amlogic and older Android 9 / Fire TV hardware decoders).
 */
internal fun needsOutputSurfaceWorkaround(codecName: String, sdkInt: Int): Boolean {
    if (isSoftwareVideoDecoder(codecName)) return false
    val n = codecName.lowercase(java.util.Locale.ROOT)
    return n.contains("amlogic") || sdkInt <= 28
}

/**
 * Returns true when transitioning between preview and fullscreen views without [MovableSurface]
 * requires clearing the old output surface and resetting first-frame tracking (Android 9 / older
 * Fire TV hardware decoders or Codec2 Amlogic decoders). Unaffected Android 10+ devices, software
 * decoders, and API 29+ Amlogic devices using [MovableSurface] return false to avoid unnecessary work.
 */
internal fun needsSurfaceSwitchCodecReset(
    codecName: String?,
    sdkInt: Int,
    usingMovableSurface: Boolean,
): Boolean {
    if (usingMovableSurface || codecName.isNullOrBlank() || isSoftwareVideoDecoder(codecName)) return false
    val n = codecName.lowercase(java.util.Locale.ROOT)
    return sdkInt <= 28 || (n.startsWith("c2.") && n.contains("amlogic"))
}

internal const val STARTUP_DECODER_INPUT_THRESHOLD = 10

/**
 * Detects a hardware video decoder startup stall where ExoPlayer has queued multiple encoded video
 * input buffers into the hardware decoder while zero output frames have been rendered (often leaving
 * playback stuck in `STATE_BUFFERING` before the normal first-frame `STATE_READY` check runs).
 */
internal fun isStartupVideoDecoderStall(
    decoderName: String?,
    queuedInputBuffers: Int,
    renderedOutputBuffers: Int,
    firstFrameRendered: Boolean,
    hasValidSurface: Boolean,
    hasVideoFormat: Boolean,
): Boolean {
    if (firstFrameRendered || !hasValidSurface || !hasVideoFormat) return false
    if (decoderName.isNullOrBlank() || isSoftwareVideoDecoder(decoderName)) return false
    return queuedInputBuffers >= STARTUP_DECODER_INPUT_THRESHOLD && renderedOutputBuffers == 0
}

@OptIn(UnstableApi::class)
internal fun isVideoDecoderError(error: PlaybackException): Boolean {
    val causes = generateSequence<Throwable>(error) { it.cause }
    if (causes.any { it is MediaCodecVideoDecoderException }) return true
    val isVideoInit = causes.filterIsInstance<MediaCodecRenderer.DecoderInitializationException>()
        .any { it.mimeType?.startsWith("video/", ignoreCase = true) == true }
    if (isVideoInit) return true
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> error.message?.contains("audio", ignoreCase = true) != true
        else -> false
    }
}
