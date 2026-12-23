package org.imdtv.iptvtv.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.test.core.app.ApplicationProvider
import org.imdtv.iptvtv.data.settings.LiveRewindSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class LiveRewindPolicyTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = PlayerManager(context)

    @After
    fun tearDown() {
        manager.release()
    }

    @Test
    fun resolvesRewindModeAccordingToSettingCatchUpSupportAndFailureState() {
        // Automatic + catch-up channel -> Provider catch-up (no local buffer)
        assertEquals(
            LiveRewindMode.PROVIDER_CATCHUP,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
            ),
        )

        // Automatic + channel without catch-up -> Local buffer
        assertEquals(
            LiveRewindMode.LOCAL_BUFFER,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = false,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
            ),
        )

        // Local Buffer Only + catch-up channel -> Local buffer
        assertEquals(
            LiveRewindMode.LOCAL_BUFFER,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.LOCAL_BUFFER_ONLY,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
            ),
        )

        // Master Live Pause Off -> OFF
        assertEquals(
            LiveRewindMode.OFF,
            resolveLiveRewindMode(
                timeshiftMinutes = 0,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
            ),
        )

        // Channel where provider catch-up failed in this session -> falls back to Local buffer
        assertEquals(
            LiveRewindMode.LOCAL_BUFFER,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = true,
            ),
        )
    }

    @Test
    fun seekTargetClampsToArchiveWindowAndReturnsToLiveNearEdge() {
        val now = 1_700_000_000_000L
        val window = 24 * 3_600_000L

        // Rewind 60s from live
        val back = computeCatchUpSeekTarget(now, currentPlayheadMs = now, deltaMs = -60_000L, windowMs = window)
        assertTrue(back is CatchUpSeekTarget.AtTime)
        assertEquals(now - 60_000L, (back as CatchUpSeekTarget.AtTime).targetMs)
        assertEquals(60_000L, back.behindMs)

        // Rewind beyond archive window -> clamped to oldest retained moment
        val clamped = computeCatchUpSeekTarget(now, currentPlayheadMs = now, deltaMs = -(window * 3), windowMs = window)
        assertEquals(now - window, (clamped as CatchUpSeekTarget.AtTime).targetMs)

        // Fast-forward back into live margin -> returns ToLive
        val toLive = computeCatchUpSeekTarget(now, currentPlayheadMs = now - 25_000L, deltaMs = 30_000L, windowMs = window)
        assertEquals(CatchUpSeekTarget.ToLive, toLive)
    }

    @Test
    fun providerCatchUpRewindSwitchesStreamsAndFallsBackGracefullyOnFailure() {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val failedCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)

        manager.timeshiftMinutes = 30
        manager.play(
            url = "http://example.invalid/live/101.ts",
            userAgent = null,
            catchUpRewind = CatchUpRewindConfig(
                channelId = 101L,
                windowMs = 24 * 3_600_000L,
                resolveUrls = { _, _ ->
                    resolveCalls.incrementAndGet()
                    listOf("http://example.invalid/timeshift/101-cu.ts")
                },
                onFailed = { failedCalls.incrementAndGet() },
            ),
        )

        assertTrue("shifting controls should be active in provider catch-up mode", manager.shifting.value)
        assertTrue(manager.usingProviderCatchUpRewind)
        assertFalse(manager.inProviderCatchUpPlayback)
        assertNotNull(manager.shiftState())

        // Rewind 60s -> stops live stream and opens catch-up URL
        manager.shiftBy(-60_000L)
        looper.idle()
        assertEquals(1, resolveCalls.get())
        assertTrue(manager.inProviderCatchUpPlayback)
        assertEquals("http://example.invalid/timeshift/101-cu.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())

        // Return to live -> closes catch-up and resumes live URL
        manager.shiftToLive()
        looper.idle()
        assertFalse(manager.inProviderCatchUpPlayback)
        assertEquals("http://example.invalid/live/101.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())

        // Rewind again, then simulate catch-up playback failure -> single-shot fallback to live + local mode
        manager.shiftBy(-90_000L)
        looper.idle()
        assertTrue(manager.inProviderCatchUpPlayback)

        manager.streamError(PlaybackException("404", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        looper.idle()

        assertEquals("onFailed callback should fire once", 1, failedCalls.get())
        assertFalse("provider catch-up mode should be cleared after failure", manager.usingProviderCatchUpRewind)
        assertFalse(manager.inProviderCatchUpPlayback)
        assertEquals("should return to live channel URL", "http://example.invalid/live/101.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }
}
