package com.matflixtv.app.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailerPlayerPolicyTest {

    @Test
    fun buildYoutubeEmbedHtmlUsesOfficialIframeApiStrictReferrerAndHttpsOrigin() {
        val html = buildYoutubeEmbedHtml("dQw4w9WgXcQ")
        assertNotNull(html)
        val body = html!!
        assertTrue(body.contains("https://www.youtube.com/iframe_api"))
        assertTrue(body.contains("https://www.youtube.com/embed/dQw4w9WgXcQ?"))
        assertTrue(body.contains("referrer\" content=\"strict-origin-when-cross-origin\""))
        assertTrue(body.contains("referrerpolicy=\"strict-origin-when-cross-origin\""))
        assertTrue(body.contains("allow=\"accelerometer; autoplay;"))
        assertTrue(body.contains("origin=https%3A%2F%2Fcom.matflixtv.app"))
        assertTrue(body.contains("widget_referrer=https%3A%2F%2Fcom.matflixtv.app"))
        assertTrue(body.contains("controls=1"))
        assertTrue(body.contains("cc_load_policy=0"))
        assertTrue(body.contains("enablejsapi=1"))
        assertTrue(body.contains("playsinline=1"))
        assertTrue(body.contains("onYouTubeIframeAPIReady"))
        assertTrue(body.contains("onPlaybackConfirmed"))
    }

    @Test
    fun buildYoutubeEmbedHtmlDisablesCaptionsByDefaultOnceWithoutFightingManualToggle() {
        val html = buildYoutubeEmbedHtml("dQw4w9WgXcQ")
        assertNotNull(html)
        val body = html!!

        // Official YouTube embed parameter requests captions off by default while keeping controls enabled.
        assertTrue(body.contains("cc_load_policy=0"))
        assertTrue(body.contains("controls=1"))
        assertFalse(body.contains("cc_load_policy=1"))

        // One-time initialization guard disables auto-enabled captions via IFrame API and then stops interfering.
        assertTrue(body.contains("matflixCaptionsInitialized"))
        assertTrue(body.contains("matflixCaptionsInitClosed"))
        assertTrue(body.contains("matflixDisableInitialCaptions"))
        assertTrue(body.contains("onApiChange"))
        assertTrue(body.contains("setOption('captions', 'track', {})"))
        assertTrue(body.contains("unloadModule('captions')"))
    }

    @Test
    fun buildYoutubeEmbedHtmlRejectsMalformedOrInjectedVideoIds() {
        assertNull(buildYoutubeEmbedHtml(""))
        assertNull(buildYoutubeEmbedHtml("   "))
        assertNull(buildYoutubeEmbedHtml("short"))
        assertNull(buildYoutubeEmbedHtml("waytoolongvideoid123"))
        assertNull(buildYoutubeEmbedHtml("abc'1234567"))
        assertNull(buildYoutubeEmbedHtml("https://youtu.be/dQw4w9WgXcQ"))
        assertFalse(isValidYoutubeVideoId("<script>"))
        assertTrue(isValidYoutubeVideoId("AbC_123-xYz"))
    }

    @Test
    fun startupPhaseKeepsTimeoutAndLoaderActiveUntilPlaybackIsConfirmed() {
        // Initialising -> onReady (-1) moves to PLAYER_READY, NOT PLAYING
        val afterReady = reduceYoutubeStartupPhase(TrailerStartupPhase.INITIALIZING, playerState = -1, playbackConfirmed = false)
        assertEquals(TrailerStartupPhase.PLAYER_READY, afterReady)
        assertTrue(shouldKeepStartupTimeoutActive(afterReady))
        assertTrue(shouldShowLoadingOverlay(afterReady))

        // BUFFERING (3) must NOT cancel startup timeout or hide loading overlay
        val afterBuffering = reduceYoutubeStartupPhase(afterReady, playerState = 3, playbackConfirmed = false)
        assertEquals(TrailerStartupPhase.BUFFERING, afterBuffering)
        assertTrue(shouldKeepStartupTimeoutActive(afterBuffering))
        assertTrue(shouldShowLoadingOverlay(afterBuffering))

        // Unconfirmed PLAYING (1) stays BUFFERING until playback progress is verified
        val unconfirmedPlaying = reduceYoutubeStartupPhase(afterBuffering, playerState = 1, playbackConfirmed = false)
        assertEquals(TrailerStartupPhase.BUFFERING, unconfirmedPlaying)
        assertTrue(shouldKeepStartupTimeoutActive(unconfirmedPlaying))
        assertTrue(shouldShowLoadingOverlay(unconfirmedPlaying))

        // Confirmed playback transitions to PLAYING, dismissing loader and cancelling startup timeout
        val confirmed = reduceYoutubeStartupPhase(unconfirmedPlaying, playerState = 1, playbackConfirmed = true)
        assertEquals(TrailerStartupPhase.PLAYING, confirmed)
        assertFalse(shouldKeepStartupTimeoutActive(confirmed))
        assertFalse(shouldShowLoadingOverlay(confirmed))

        // Mid-playback pause (2) or rebuffering (3) stays in PLAYING without re-arming startup timeout
        assertEquals(TrailerStartupPhase.PLAYING, reduceYoutubeStartupPhase(confirmed, playerState = 2, playbackConfirmed = false))
        assertEquals(TrailerStartupPhase.PLAYING, reduceYoutubeStartupPhase(confirmed, playerState = 3, playbackConfirmed = false))

        // Autoplay-blocked prompt hides loader and stops startup timeout while user chooses Play / Open / Cancel
        assertFalse(shouldShowLoadingOverlay(TrailerStartupPhase.AUTOPLAY_BLOCKED))
        assertFalse(shouldKeepStartupTimeoutActive(TrailerStartupPhase.AUTOPLAY_BLOCKED))

        // FAILED state is terminal
        assertEquals(TrailerStartupPhase.FAILED, reduceYoutubeStartupPhase(TrailerStartupPhase.FAILED, playerState = 1, playbackConfirmed = true))
    }

    @Test
    fun classifyYoutubeEmbedErrorDistinguishesOwnerEmbedBlocksFromPlaybackErrors() {
        assertEquals(TrailerFallbackReason.EMBED_DISABLED, classifyYoutubeEmbedError(101))
        assertEquals(TrailerFallbackReason.EMBED_DISABLED, classifyYoutubeEmbedError(150))
        assertEquals(TrailerFallbackReason.PLAYBACK_ERROR, classifyYoutubeEmbedError(2))
        assertEquals(TrailerFallbackReason.PLAYBACK_ERROR, classifyYoutubeEmbedError(5))
        assertEquals(TrailerFallbackReason.PLAYBACK_ERROR, classifyYoutubeEmbedError(100))
        assertEquals(TrailerFallbackReason.PLAYBACK_ERROR, classifyYoutubeEmbedError(153))
        assertEquals(TrailerFallbackReason.PLAYBACK_ERROR, classifyYoutubeEmbedError(-1))
    }

    @Test
    fun mainFrameNavigationAllowsOnlyEmbedOriginAndBlocksFullWebsiteHijack() {
        assertTrue(isAllowedTrailerMainFrameNavigation("com.matflixtv.app", "/"))
        assertTrue(isAllowedTrailerMainFrameNavigation("www.youtube.com", "/embed/dQw4w9WgXcQ"))
        assertTrue(isAllowedTrailerMainFrameNavigation("www.youtube-nocookie.com", "/embed/dQw4w9WgXcQ"))

        assertFalse(isAllowedTrailerMainFrameNavigation("www.youtube.com", "/watch"))
        assertFalse(isAllowedTrailerMainFrameNavigation("www.youtube.com", "/"))
        assertFalse(isAllowedTrailerMainFrameNavigation("example.com", "/embed/abc"))
        assertFalse(isAllowedTrailerMainFrameNavigation(null, "/embed/abc"))

        assertTrue(isYoutubeEmbedFrameRequest("www.youtube.com", "/embed/dQw4w9WgXcQ"))
        assertFalse(isYoutubeEmbedFrameRequest("www.youtube.com", "/favicon.ico"))
    }

    @Test
    fun isAllowedTrailerNavigationHostAllowsYoutubeEmbedAssetsAndBlocksUnrelatedHosts() {
        assertTrue(isAllowedTrailerNavigationHost("www.youtube.com"))
        assertTrue(isAllowedTrailerNavigationHost("youtube.com"))
        assertTrue(isAllowedTrailerNavigationHost("www.youtube-nocookie.com"))
        assertTrue(isAllowedTrailerNavigationHost("i.ytimg.com"))
        assertTrue(isAllowedTrailerNavigationHost("r3---sn-abc.googlevideo.com"))
        assertTrue(isAllowedTrailerNavigationHost("youtubei.googleapis.com"))
        assertTrue(isAllowedTrailerNavigationHost("googleads.g.doubleclick.net"))
        assertTrue(isAllowedTrailerNavigationHost("com.matflixtv.app"))

        assertFalse(isAllowedTrailerNavigationHost(null))
        assertFalse(isAllowedTrailerNavigationHost(""))
        assertFalse(isAllowedTrailerNavigationHost("example.com"))
        assertFalse(isAllowedTrailerNavigationHost("notyoutube.com"))
        assertFalse(isAllowedTrailerNavigationHost("youtube.com.evil.test"))
    }

    @Test
    fun trailerPlaybackStateDefaultsToInactive() {
        assertFalse(TrailerPlaybackState.active)
    }

    @Test
    fun youtubeTrailerBridgeDeliversEachEventOnceWithoutRecursionAndRespectsDisposed() {
        val posted = ArrayDeque<Runnable>()
        val disposed = java.util.concurrent.atomic.AtomicBoolean(false)
        val readyEvents = mutableListOf<Int>()
        val stateEvents = mutableListOf<Int>()
        var confirmedCount = 0
        val errorEvents = mutableListOf<Int>()

        val bridge = YoutubeTrailerBridge(
            postToMain = { posted.addLast(it) },
            disposed = disposed,
            onReadyCallback = { readyEvents += it },
            onStateChangeCallback = { stateEvents += it },
            onPlaybackConfirmedCallback = { confirmedCount++ },
            onErrorCallback = { errorEvents += it },
        )

        // Each JS method must post exactly one runnable and invoke its callback once with zero recursion.
        bridge.onReady(-1)
        assertEquals(1, posted.size)
        posted.removeFirst().run()
        assertEquals(0, posted.size)
        assertEquals(listOf(-1), readyEvents)

        bridge.onStateChange(3)
        assertEquals(1, posted.size)
        posted.removeFirst().run()
        assertEquals(0, posted.size)
        assertEquals(listOf(3), stateEvents)

        bridge.onPlaybackConfirmed()
        assertEquals(1, posted.size)
        posted.removeFirst().run()
        assertEquals(0, posted.size)
        assertEquals(1, confirmedCount)

        bridge.onError(150)
        assertEquals(1, posted.size)
        posted.removeFirst().run()
        assertEquals(0, posted.size)
        assertEquals(listOf(150), errorEvents)

        // Queued events must not fire if disposed before running on main thread.
        bridge.onReady(5)
        bridge.onStateChange(1)
        bridge.onPlaybackConfirmed()
        bridge.onError(101)
        assertEquals(4, posted.size)
        disposed.set(true)
        while (posted.isNotEmpty()) {
            posted.removeFirst().run()
        }
        assertEquals(listOf(-1), readyEvents)
        assertEquals(listOf(3), stateEvents)
        assertEquals(1, confirmedCount)
        assertEquals(listOf(150), errorEvents)

        // New events while disposed must not even post to main thread.
        bridge.onReady(1)
        bridge.onStateChange(2)
        bridge.onPlaybackConfirmed()
        bridge.onError(2)
        assertEquals(0, posted.size)
    }
}
