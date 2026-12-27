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

    @Test
    fun twoStageThresholdsMatchThreeAndTenSecondsForPreviewAndFullscreen() {
        assertEquals(3_000L, LIVE_LOADER_STAGE1_DELAY_MS)
        assertEquals(10_000L, LIVE_LOADER_STAGE2_DELAY_MS)

        val loading = PreviewLoadState(
            generation = 7L,
            url = "http://live/ch1.ts",
            active = true,
            firstFrameRendered = false,
            isRadio = false,
            failed = false,
            startedAtMs = 1_000L,
            buffering = true,
            paused = false,
        )

        // Preview: 0..2999ms = NONE, 3000..9999ms = LOADING_INFO, >= 10000ms = EXTENDED_VPN_WARNING
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(loading, elapsedMs = 0L, isFullscreen = false))
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(loading, elapsedMs = 2_999L, isFullscreen = false))
        assertEquals(LiveLoadingStage.LOADING_INFO, computeLiveLoadingStage(loading, elapsedMs = 3_000L, isFullscreen = false))
        assertEquals(LiveLoadingStage.LOADING_INFO, computeLiveLoadingStage(loading, elapsedMs = 9_999L, isFullscreen = false))
        assertEquals(LiveLoadingStage.EXTENDED_VPN_WARNING, computeLiveLoadingStage(loading, elapsedMs = 10_000L, isFullscreen = false))
        assertEquals(LiveLoadingStage.EXTENDED_VPN_WARNING, computeLiveLoadingStage(loading, elapsedMs = 25_000L, isFullscreen = false))

        // Fullscreen: 0..2999ms = INITIAL_SPINNER, 3000..9999ms = LOADING_INFO, >= 10000ms = EXTENDED_VPN_WARNING
        assertEquals(LiveLoadingStage.INITIAL_SPINNER, computeLiveLoadingStage(loading, elapsedMs = 0L, isFullscreen = true))
        assertEquals(LiveLoadingStage.INITIAL_SPINNER, computeLiveLoadingStage(loading, elapsedMs = 2_999L, isFullscreen = true))
        assertEquals(LiveLoadingStage.LOADING_INFO, computeLiveLoadingStage(loading, elapsedMs = 3_000L, isFullscreen = true))
        assertEquals(LiveLoadingStage.LOADING_INFO, computeLiveLoadingStage(loading, elapsedMs = 9_999L, isFullscreen = true))
        assertEquals(LiveLoadingStage.EXTENDED_VPN_WARNING, computeLiveLoadingStage(loading, elapsedMs = 10_000L, isFullscreen = true))
    }

    @Test
    fun dismissesImmediatelyOnPlaybackStartResumeIntentionalPauseOrTerminalError() {
        val midStreamRebuffer = PreviewLoadState(
            generation = 9L,
            url = "http://live/ch1.ts",
            active = true,
            firstFrameRendered = true,
            isRadio = false,
            failed = false,
            startedAtMs = 5_000L,
            buffering = true,
            paused = false,
        )

        // Prolonged mid-stream live rebuffering escalates through both stages in fullscreen and preview
        assertEquals(LiveLoadingStage.INITIAL_SPINNER, computeLiveLoadingStage(midStreamRebuffer, elapsedMs = 500L, isFullscreen = true))
        assertEquals(LiveLoadingStage.LOADING_INFO, computeLiveLoadingStage(midStreamRebuffer, elapsedMs = 3_500L, isFullscreen = true))
        assertEquals(LiveLoadingStage.EXTENDED_VPN_WARNING, computeLiveLoadingStage(midStreamRebuffer, elapsedMs = 10_500L, isFullscreen = true))
        assertEquals(LiveLoadingStage.EXTENDED_VPN_WARNING, computeLiveLoadingStage(midStreamRebuffer, elapsedMs = 10_500L, isFullscreen = false))

        // Playback resumes (buffering = false, firstFrameRendered = true) -> dismisses immediately
        val resumed = midStreamRebuffer.copy(buffering = false, startedAtMs = 0L)
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(resumed, elapsedMs = 12_000L, isFullscreen = true))
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(resumed, elapsedMs = 12_000L, isFullscreen = false))

        // Intentional pause (playWhenReady = false) -> never shows loading or VPN warning
        val paused = midStreamRebuffer.copy(paused = true, buffering = false, startedAtMs = 0L)
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(paused, elapsedMs = 15_000L, isFullscreen = true))
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(paused, elapsedMs = 15_000L, isFullscreen = false))

        // Terminal error -> clears immediately so error overlay owns the UI
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(midStreamRebuffer, elapsedMs = 12_000L, isFullscreen = true, hasTerminalError = true))
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(midStreamRebuffer.copy(failed = true), elapsedMs = 12_000L, isFullscreen = true))
    }

    @Test
    fun preservesElapsedLoadingTimeAcrossPreviewToFullscreenAndResetsOnChannelSwitch() {
        val previewLoading = PreviewLoadState(
            generation = 12L,
            url = "http://live/sky1.ts",
            active = true,
            firstFrameRendered = false,
            startedAtMs = 10_000L,
            buffering = true,
            paused = false,
        )

        // After 4.5 s in preview, user enters fullscreen on the same stream without restarting playback:
        // elapsed time is preserved -> fullscreen immediately shows Stage 1 with only 5.5 s remaining to Stage 2.
        val elapsedAtFullscreenEntry = elapsedLiveLoadingMs(previewLoading, nowMs = 14_500L)
        assertEquals(4_500L, elapsedAtFullscreenEntry)
        assertEquals(0L, remainingDelayToStage1Ms(elapsedAtFullscreenEntry))
        assertEquals(5_500L, remainingDelayToStage2Ms(elapsedAtFullscreenEntry))
        assertEquals(
            LiveLoadingStage.LOADING_INFO,
            computeLiveLoadingStage(previewLoading, elapsedMs = elapsedAtFullscreenEntry, isFullscreen = true),
        )

        // After 10.2 s total, Stage 2 is active with zero remaining delay.
        val elapsedAtStage2 = elapsedLiveLoadingMs(previewLoading, nowMs = 20_200L)
        assertEquals(10_200L, elapsedAtStage2)
        assertEquals(0L, remainingDelayToStage2Ms(elapsedAtStage2))
        assertEquals(
            LiveLoadingStage.EXTENDED_VPN_WARNING,
            computeLiveLoadingStage(previewLoading, elapsedMs = elapsedAtStage2, isFullscreen = true),
        )

        // Switching to a new channel bumps generation and resets startedAtMs -> full 3 s / 10 s timers restart cleanly.
        val switchedChannel = PreviewLoadState(
            generation = 13L,
            url = "http://live/sky2.ts",
            active = true,
            firstFrameRendered = false,
            startedAtMs = 20_200L,
            buffering = true,
            paused = false,
        )
        val elapsedAfterSwitch = elapsedLiveLoadingMs(switchedChannel, nowMs = 20_200L)
        assertEquals(0L, elapsedAfterSwitch)
        assertEquals(3_000L, remainingDelayToStage1Ms(elapsedAfterSwitch))
        assertEquals(10_000L, remainingDelayToStage2Ms(elapsedAfterSwitch))
        assertEquals(LiveLoadingStage.INITIAL_SPINNER, computeLiveLoadingStage(switchedChannel, elapsedMs = elapsedAfterSwitch, isFullscreen = true))
        assertEquals(LiveLoadingStage.NONE, computeLiveLoadingStage(switchedChannel, elapsedMs = elapsedAfterSwitch, isFullscreen = false))
    }
}

