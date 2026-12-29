package com.matflixtv.app.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.ui.vod.TRAILER_MAX_RECOVERY_ATTEMPTS
import com.matflixtv.app.ui.vod.TrailerFallbackReason
import com.matflixtv.app.ui.vod.buildYoutubeEmbedHtml
import com.matflixtv.app.ui.vod.shouldAttemptTrailerRecovery
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class LiveOfflineErrorAndTrailerRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = PlayerManager(context)

    @After
    fun tearDown() {
        manager.player.release()
    }

    private fun httpStatusException(code: Int): PlaybackException {
        val spec = DataSpec(Uri.parse("http://stream.example.invalid/live/123.ts"))
        val cause = HttpDataSource.InvalidResponseCodeException(
            code,
            "HTTP $code",
            IOException("HTTP $code"),
            emptyMap(),
            spec,
            ByteArray(0),
        )
        return PlaybackException("HTTP $code", cause, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
    }

    @Test
    fun classifyLivePlaybackErrorMapsOfflineAuthNetworkDecoderAndDrmWithoutRawCodes() {
        assertEquals(LiveErrorCategory.CHANNEL_OFFLINE, classifyLivePlaybackError(httpStatusException(404)).category)
        assertEquals(LiveErrorCategory.CHANNEL_OFFLINE, classifyLivePlaybackError(httpStatusException(410)).category)
        assertEquals(LiveErrorCategory.CHANNEL_OFFLINE, classifyLivePlaybackError(httpStatusException(503)).category)

        assertEquals(LiveErrorCategory.AUTH_OR_SUBSCRIPTION, classifyLivePlaybackError(httpStatusException(401)).category)
        assertEquals(LiveErrorCategory.AUTH_OR_SUBSCRIPTION, classifyLivePlaybackError(httpStatusException(403)).category)

        val dnsErr = PlaybackException("dns", UnknownHostException("offline"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        assertEquals(LiveErrorCategory.NETWORK_CONNECTION, classifyLivePlaybackError(dnsErr).category)

        val timeoutErr = PlaybackException("timeout", SocketTimeoutException("timed out"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        assertEquals(LiveErrorCategory.NETWORK_CONNECTION, classifyLivePlaybackError(timeoutErr).category)

        val drmErr = PlaybackException("drm", null, PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED)
        assertEquals(LiveErrorCategory.DRM, classifyLivePlaybackError(drmErr).category)

        val decoderErr = PlaybackException("decode", null, PlaybackException.ERROR_CODE_DECODING_FAILED)
        assertEquals(LiveErrorCategory.FORMAT_OR_DECODER, classifyLivePlaybackError(decoderErr).category)

        // playErrorText must never leak raw Media3 ERROR_CODE_* constants
        listOf(httpStatusException(404), httpStatusException(403), dnsErr, drmErr, decoderErr).forEach { ex ->
            val msg = playErrorText(context, ex)
            assertFalse("Raw error code leaked in: $msg", msg.contains("ERROR_CODE_"))
            assertTrue("Message should be non-blank", msg.isNotBlank())
        }
    }

    @Test
    fun liveTerminalStreamErrorPopulatesUserFriendlyStateAndClearsOnNextChannel() {
        manager.play("http://stream.example.invalid/offline.ts", null)
        repeat(4) { manager.streamError(httpStatusException(404)) }

        val failedState = manager.previewLoadState.value
        assertTrue(failedState.failed)
        assertNotNull(failedState.liveError)
        assertEquals(LiveErrorCategory.CHANNEL_OFFLINE, failedState.liveError!!.category)
        assertNull("Media items must be cleared so frozen frames cannot linger", manager.player.currentMediaItem)

        // Switching to another channel immediately clears the previous live error state
        manager.play("http://stream.example.invalid/working.ts", null)
        val nextState = manager.previewLoadState.value
        assertFalse(nextState.failed)
        assertNull(nextState.liveError)
    }

    @Test
    fun releaseVideoResourcesForExternalPlayerStopsPlaybackAndClearsState() {
        manager.play("http://stream.example.invalid/live.ts", null)
        assertEquals("http://stream.example.invalid/live.ts", manager.playingUrl.value)

        manager.releaseVideoResourcesForExternalPlayer()
        assertNull(manager.playingUrl.value)
        assertNull(manager.player.currentMediaItem)
    }

    @Test
    fun trailerRecoveryRetriesOnceForTransientFireTvErrorsAndNeverForPermanentBlocks() {
        assertEquals(1, TRAILER_MAX_RECOVERY_ATTEMPTS)
        // Transient errors recover once
        assertTrue(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = 5, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertTrue(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = null, isRenderProcessGone = true, isStartupTimeout = false, attemptSoFar = 0))
        assertTrue(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = null, isRenderProcessGone = false, isStartupTimeout = true, attemptSoFar = 0))
        assertTrue(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = -1, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertTrue(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = -2, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertTrue(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = -3, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))

        // Bounded to 1 retry (no infinite loops)
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = 5, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 1))
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = null, isRenderProcessGone = false, isStartupTimeout = true, attemptSoFar = 1))

        // Permanent owner/video/device blocks fail immediately without retry
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.EMBED_DISABLED, youtubeErrorCode = 101, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.EMBED_DISABLED, youtubeErrorCode = 150, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = 100, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.PLAYBACK_ERROR, youtubeErrorCode = 2, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))
        assertFalse(shouldAttemptTrailerRecovery(com.matflixtv.app.data.addons.TrailerKind.YOUTUBE, TrailerFallbackReason.DEVICE_UNSUPPORTED, youtubeErrorCode = null, isRenderProcessGone = false, isStartupTimeout = false, attemptSoFar = 0))

        // Embed HTML includes clean teardown hook and preserves disabled default captions
        val html = buildYoutubeEmbedHtml("dQw4w9WgXcQ")!!
        assertTrue(html.contains("window.matflixDestroy"))
        assertTrue(html.contains("cc_load_policy=0"))
        assertTrue(html.contains("matflixDisableInitialCaptions"))
    }
}
