package com.matflixtv.app.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailerPlayerPolicyTest {

    @Test
    fun buildYoutubeEmbedHtmlUsesOfficialIframeApiAndHttpsOrigin() {
        val html = buildYoutubeEmbedHtml("dQw4w9WgXcQ")
        assertNotNull(html)
        val body = html!!
        assertTrue(body.contains("https://www.youtube.com/iframe_api"))
        assertTrue(body.contains("videoId: 'dQw4w9WgXcQ'"))
        assertTrue(body.contains("origin: '$TRAILER_EMBED_ORIGIN'"))
        assertTrue(body.contains("controls: 1"))
        assertTrue(body.contains("enablejsapi: 1"))
        assertTrue(body.contains("playsinline: 1"))
        assertTrue(body.contains("onYouTubeIframeAPIReady"))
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
    fun isAllowedTrailerNavigationHostAllowsYoutubeEmbedAssetsAndBlocksUnrelatedHosts() {
        assertTrue(isAllowedTrailerNavigationHost("www.youtube.com"))
        assertTrue(isAllowedTrailerNavigationHost("youtube.com"))
        assertTrue(isAllowedTrailerNavigationHost("www.youtube-nocookie.com"))
        assertTrue(isAllowedTrailerNavigationHost("i.ytimg.com"))
        assertTrue(isAllowedTrailerNavigationHost("r3---sn-abc.googlevideo.com"))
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
}
