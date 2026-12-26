package com.matflixtv.app.ui.live

import com.matflixtv.app.player.PreviewLoadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewLoaderTest {

    @Test
    fun loaderDelayMatchesThreeSecondRequirement() {
        assertEquals(3_000L, PREVIEW_LOADER_DELAY_MS)
    }

    @Test
    fun hiddenBeforeDelayShownAfterDelayAndClearedOnFirstFrameRadioErrorOrStop() {
        val loading = PreviewLoadState(
            generation = 1L,
            url = "http://live/ch1.ts",
            active = true,
            firstFrameRendered = false,
            isRadio = false,
            failed = false,
        )

        // Before 3 s delay -> hidden so fast switches feel seamless
        assertFalse(shouldShowPreviewLoader(loading, delayElapsed = false, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch1.ts"))

        // After 3 s delay while still waiting for first video frame -> shown
        assertTrue(shouldShowPreviewLoader(loading, delayElapsed = true, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch1.ts"))

        // First video frame rendered -> clears immediately
        assertFalse(shouldShowPreviewLoader(loading.copy(firstFrameRendered = true), delayElapsed = true, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch1.ts"))

        // Audio-only radio stream -> clears immediately
        assertFalse(shouldShowPreviewLoader(loading.copy(isRadio = true), delayElapsed = true, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch1.ts"))

        // Terminal playback failure -> clears immediately so error UI takes over cleanly
        assertFalse(shouldShowPreviewLoader(loading.copy(failed = true), delayElapsed = true, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch1.ts"))

        // Playback stopped -> hidden
        assertFalse(shouldShowPreviewLoader(loading.copy(active = false), delayElapsed = true, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch1.ts"))
    }

    @Test
    fun hiddenWhenPreviewNotVisibleHeldForFullscreenOrSwitchedToDifferentUrl() {
        val loading = PreviewLoadState(
            generation = 4L,
            url = "http://live/ch2.ts",
            active = true,
            firstFrameRendered = false,
            isRadio = false,
            failed = false,
        )

        // Not visible (preview scrolled off / inactive screen) -> hidden
        assertFalse(shouldShowPreviewLoader(loading, delayElapsed = true, visible = false, heldForFullScreen = false, previewingUrl = "http://live/ch2.ts"))

        // Held for fullscreen transition -> hidden so preview<->fullscreen never flashes
        assertFalse(shouldShowPreviewLoader(loading, delayElapsed = true, visible = true, heldForFullScreen = true, previewingUrl = "http://live/ch2.ts"))

        // Rapid channel switch where previewingUrl moved on before player state caught up -> hidden
        assertFalse(shouldShowPreviewLoader(loading, delayElapsed = true, visible = true, heldForFullScreen = false, previewingUrl = "http://live/ch3.ts"))
    }
}
