package com.matflixtv.app.player

import android.content.Context
import androidx.media3.common.PlaybackException
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VideoDecoderRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = PlayerManager(context)

    @After
    fun tearDown() {
        manager.release()
    }

    @Test
    fun cyclesThroughAlternativeDecodersAndBoundsRecoveryAttempts() {
        val recovery = VideoDecoderRecovery(maxRecoveriesPerStream = 3, sessionExcludeThreshold = 2)
        val codecs = listOf("OMX.amlogic.avc.decoder.awesome", "c2.amlogic.avc.decoder", "c2.android.avc.decoder")

        assertEquals(codecs, recovery.filterCandidates(codecs) { it })

        // Attempt 1: exclude primary HW decoder -> selects alternate HW/SW decoders
        assertTrue(recovery.recordStallOrError("OMX.amlogic.avc.decoder.awesome"))
        assertEquals(listOf("c2.amlogic.avc.decoder", "c2.android.avc.decoder"), recovery.filterCandidates(codecs) { it })

        // Attempt 2: exclude second HW decoder -> selects software decoder
        assertTrue(recovery.recordStallOrError("c2.amlogic.avc.decoder"))
        assertEquals(listOf("c2.android.avc.decoder"), recovery.filterCandidates(codecs) { it })

        // Attempt 3: even if all would be excluded, filterCandidates never returns empty list
        assertTrue(recovery.recordStallOrError("c2.android.avc.decoder"))
        assertEquals(codecs, recovery.filterCandidates(codecs) { it })

        // Attempt 4: bounded!
        assertFalse(recovery.recordStallOrError("OMX.amlogic.avc.decoder.awesome"))
        assertEquals(3, recovery.attemptsUsed())
    }

    @Test
    fun resetsPerStreamExclusionsOnChannelSwitchButRemembersRepeatedSessionFailures() {
        val recovery = VideoDecoderRecovery(maxRecoveriesPerStream = 3, sessionExcludeThreshold = 2)
        val codecs = listOf("OMX.amlogic.avc.decoder.awesome", "c2.android.avc.decoder")

        // Channel 1 stalls once on Amlogic decoder
        assertTrue(recovery.recordStallOrError("OMX.amlogic.avc.decoder.awesome"))
        assertEquals(listOf("c2.android.avc.decoder"), recovery.filterCandidates(codecs) { it })

        // Switching to Channel 2 resets stream exclusions (only 1 stall so far)
        recovery.resetForNewStream()
        assertEquals(0, recovery.attemptsUsed())
        assertEquals(codecs, recovery.filterCandidates(codecs) { it })

        // Channel 2 stalls on the same Amlogic decoder -> hits session threshold (2)
        assertTrue(recovery.recordStallOrError("OMX.amlogic.avc.decoder.awesome"))

        // Switching to Channel 3 keeps the repeatedly stalling decoder deprioritized
        recovery.resetForNewStream()
        assertEquals(listOf("c2.android.avc.decoder"), recovery.filterCandidates(codecs) { it })
    }

    @Test
    fun chipsetAndAndroid9CodecReuseAndSurfaceWorkaroundsApplyCorrectly() {
        // Android 9 (API 28) & older Fire TV: avoid hardware codec reuse & enable surface workaround
        assertTrue(shouldAvoidCodecReuse("OMX.MTK.VIDEO.DECODER.AVC", sdkInt = 28, 1920, 1080, 1920, 1080, "video/avc", "video/avc"))
        assertTrue(needsOutputSurfaceWorkaround("OMX.MTK.VIDEO.DECODER.AVC", sdkInt = 28))

        // Amlogic on Android 10 (API 29): avoid reuse even on same dimensions; on Android 11+ avoid on size/mime change
        assertTrue(shouldAvoidCodecReuse("OMX.amlogic.avc.decoder.awesome", sdkInt = 29, 1920, 1080, 1920, 1080, "video/avc", "video/avc"))
        assertTrue(shouldAvoidCodecReuse("c2.amlogic.avc.decoder", sdkInt = 31, 1920, 1080, 1280, 720, "video/avc", "video/avc"))
        assertTrue(needsOutputSurfaceWorkaround("c2.amlogic.avc.decoder", sdkInt = 31))

        // Nvidia Shield on resolution change
        assertTrue(shouldAvoidCodecReuse("OMX.Nvidia.h264.decode", sdkInt = 30, 1920, 1080, 720, 576, "video/avc", "video/avc"))
        assertFalse(shouldAvoidCodecReuse("OMX.Nvidia.h264.decode", sdkInt = 30, 1920, 1080, 1920, 1080, "video/avc", "video/avc"))

        // Software decoders never need hardware workarounds
        assertFalse(shouldAvoidCodecReuse("c2.android.avc.decoder", sdkInt = 28, 1920, 1080, 1280, 720, "video/avc", "video/hevc"))
        assertFalse(needsOutputSurfaceWorkaround("c2.android.avc.decoder", sdkInt = 28))
    }

    @Test
    fun videoDecoderErrorRebuildsPlayerAndChannelSwitchResetsRecoveryState() {
        manager.play("http://example.invalid/live/1.ts", null)
        val initialPlayer = manager.player
        val decodeErr = PlaybackException("video decode failed", null, PlaybackException.ERROR_CODE_DECODING_FAILED)
        assertTrue(isVideoDecoderError(decodeErr))

        manager.streamError(decodeErr)
        assertNotSame("decoder recovery should rebuild ExoPlayer", initialPlayer, manager.player)
        assertEquals(1, manager.videoRecovery.attemptsUsed())

        // Switching to a new channel resets recovery attempts
        manager.play("http://example.invalid/live/2.ts", null)
        assertEquals(0, manager.videoRecovery.attemptsUsed())
        assertEquals("http://example.invalid/live/2.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test
    fun startupDecoderStallAndTargetedSurfaceSwitchResetBehaveAsExpected() {
        // Hardware decoder consuming >= 10 input buffers with zero rendered frames -> startup stall
        assertTrue(isStartupVideoDecoderStall("OMX.amlogic.avc.decoder.awesome", queuedInputBuffers = 12, renderedOutputBuffers = 0, firstFrameRendered = false, hasValidSurface = true, hasVideoFormat = true))
        assertFalse(isStartupVideoDecoderStall("OMX.amlogic.avc.decoder.awesome", queuedInputBuffers = 9, renderedOutputBuffers = 0, firstFrameRendered = false, hasValidSurface = true, hasVideoFormat = true))
        assertFalse(isStartupVideoDecoderStall("OMX.amlogic.avc.decoder.awesome", queuedInputBuffers = 20, renderedOutputBuffers = 1, firstFrameRendered = false, hasValidSurface = true, hasVideoFormat = true))
        assertFalse(isStartupVideoDecoderStall("OMX.amlogic.avc.decoder.awesome", queuedInputBuffers = 20, renderedOutputBuffers = 0, firstFrameRendered = true, hasValidSurface = true, hasVideoFormat = true))
        assertFalse(isStartupVideoDecoderStall("OMX.amlogic.avc.decoder.awesome", queuedInputBuffers = 20, renderedOutputBuffers = 0, firstFrameRendered = false, hasValidSurface = false, hasVideoFormat = true))
        assertFalse(isStartupVideoDecoderStall("c2.android.avc.decoder", queuedInputBuffers = 25, renderedOutputBuffers = 0, firstFrameRendered = false, hasValidSurface = true, hasVideoFormat = true))
        assertFalse(isStartupVideoDecoderStall(null, queuedInputBuffers = 25, renderedOutputBuffers = 0, firstFrameRendered = false, hasValidSurface = true, hasVideoFormat = true))

        // Surface switch codec reset: only API 28 HW or Codec2 Amlogic without MovableSurface
        assertTrue(needsSurfaceSwitchCodecReset("OMX.MTK.VIDEO.DECODER.AVC", sdkInt = 28, usingMovableSurface = false))
        assertTrue(needsSurfaceSwitchCodecReset("c2.amlogic.avc.decoder", sdkInt = 31, usingMovableSurface = false))
        assertFalse(needsSurfaceSwitchCodecReset("c2.amlogic.avc.decoder", sdkInt = 31, usingMovableSurface = true))
        assertFalse(needsSurfaceSwitchCodecReset("OMX.qcom.video.decoder.avc", sdkInt = 30, usingMovableSurface = false))
        assertFalse(needsSurfaceSwitchCodecReset("c2.android.avc.decoder", sdkInt = 28, usingMovableSurface = false))
    }
}
