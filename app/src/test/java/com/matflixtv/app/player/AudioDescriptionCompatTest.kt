package com.matflixtv.app.player

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDescriptionCompatTest {
    @Test fun detectsAudioDescriptionByRoleLanguageAndLabel() {
        assertTrue(isAudioDescriptionFormat("eng", null, C.ROLE_FLAG_DESCRIBES_VIDEO))
        assertTrue(isAudioDescriptionFormat("nar", null, 0))
        assertTrue(isAudioDescriptionFormat("qad", null, 0))
        assertTrue(isAudioDescriptionFormat("eng", "English (Audio Description)", 0))
        assertTrue(isAudioDescriptionFormat("eng", "English AD", 0))
        assertTrue(isAudioDescriptionFormat("eng", "Visually Impaired", 0))

        assertFalse(isAudioDescriptionFormat("eng", "English Stereo", C.ROLE_FLAG_MAIN))
        assertFalse(isAudioDescriptionFormat("en", "Broadcast Audio", 0))
        assertFalse(isAudioDescriptionFormat("deu", "Deutsch", 0))
    }

    @Test fun autoSwitchesAwayFromUnintentionallySelectedAdTrackToMatchingNonAdTrack() {
        val candidates = listOf(
            AudioTrackCandidate(0, 0, "nar", "English AD", C.ROLE_FLAG_DESCRIBES_VIDEO, 0, supported = true, selected = true),
            AudioTrackCandidate(1, 0, "fre", "French", C.ROLE_FLAG_MAIN, 0, supported = true, selected = false),
            AudioTrackCandidate(2, 0, "eng", "English", C.ROLE_FLAG_MAIN, C.SELECTION_FLAG_DEFAULT, supported = true, selected = false),
        )

        val fallback = selectNonAdAudioFallback(
            candidates = candidates,
            preferredLanguages = listOf("en"),
            userPickedAudio = false,
            accessibilityPrefersAd = false,
            forceOnStall = false,
        )
        assertNotNull(fallback)
        assertEquals(2, fallback!!.groupIndex)
        assertEquals("eng", fallback.language)
    }

    @Test fun respectsExplicitUserChoiceAndAccessibilityUnlessAdTrackIsEmptyAndStalled() {
        val candidates = listOf(
            AudioTrackCandidate(0, 0, "nar", "English AD", C.ROLE_FLAG_DESCRIBES_VIDEO, 0, supported = true, selected = true),
            AudioTrackCandidate(1, 0, "eng", "English", C.ROLE_FLAG_MAIN, 0, supported = true, selected = false),
        )

        // Working AD track chosen explicitly by user -> preserved
        assertNull(selectNonAdAudioFallback(candidates, listOf("en"), userPickedAudio = true, accessibilityPrefersAd = false, forceOnStall = false))
        // Working AD track requested by system accessibility -> preserved
        assertNull(selectNonAdAudioFallback(candidates, listOf("en"), userPickedAudio = false, accessibilityPrefersAd = true, forceOnStall = false))

        // Empty stalled AD track (0 audio input/output while video is flowing) -> forces fallback
        assertTrue(
            isStalledEmptyAudioDescriptionTrack(
                selectedAudioIsAd = true,
                audioQueuedInputBuffers = 0,
                audioRenderedOutputBuffers = 0,
                videoQueuedInputBuffers = 15,
                videoRenderedOutputBuffers = 5,
                totalBufferedMs = 1_500L,
            ),
        )
        assertFalse(
            isStalledEmptyAudioDescriptionTrack(
                selectedAudioIsAd = true,
                audioQueuedInputBuffers = 10,
                audioRenderedOutputBuffers = 10,
                videoQueuedInputBuffers = 15,
                videoRenderedOutputBuffers = 10,
                totalBufferedMs = 1_500L,
            ),
        )
        val stallFallback = selectNonAdAudioFallback(candidates, listOf("en"), userPickedAudio = true, accessibilityPrefersAd = true, forceOnStall = true)
        assertNotNull(stallFallback)
        assertEquals("eng", stallFallback!!.language)
    }
}
