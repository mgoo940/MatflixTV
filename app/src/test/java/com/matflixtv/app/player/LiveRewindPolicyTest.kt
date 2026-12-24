package com.matflixtv.app.player

import android.content.Context
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.settings.LiveRewindSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    fun rewindPastStartPolicyRespectsMasterOffAndLocalBufferOnly() {
        assertFalse(shouldAutoSwitchToCatchUpOnRewindPastStart(0, catchUpEnabledGlobally = true, LiveRewindSource.AUTOMATIC))
        assertFalse(shouldAutoSwitchToCatchUpOnRewindPastStart(30, catchUpEnabledGlobally = true, LiveRewindSource.LOCAL_BUFFER_ONLY))
        assertFalse(shouldAutoSwitchToCatchUpOnRewindPastStart(30, catchUpEnabledGlobally = false, LiveRewindSource.AUTOMATIC))
        assertTrue(shouldAutoSwitchToCatchUpOnRewindPastStart(30, catchUpEnabledGlobally = true, LiveRewindSource.AUTOMATIC))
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
    fun xtreamSegmentRequestFloorsToMinuteNeverRequestsFutureAndRespectsRetention() {
        val baseMinute = 1_700_000_100_000L // divisible by 60_000
        val now = baseMinute + 40_000L // 40s into current minute
        val window = 24 * 3_600_000L

        // Target 2m15s ago -> starts at minute floor (baseMinute - 3m), stops at baseMinute (never future)
        val req = computeCatchUpSegmentRequest(
            nowMs = now,
            desiredTargetMs = now - 135_000L, // baseMinute - 95_000 -> minute floor is baseMinute - 120_000, offset 25s
            windowMs = window,
            granularityMs = catchUpGranularityMs(isXtreamCatchUp = true),
        )
        assertEquals(baseMinute - 120_000L, req.actualStartMs)
        assertEquals(baseMinute, req.requestStopMs)
        assertEquals(25_000L, req.initialSeekOffsetMs)
        assertTrue("stop must never exceed now", req.requestStopMs <= now)
        assertTrue("actualStart must be minute-aligned", req.actualStartMs % 60_000L == 0L)

        // Target older than retention window -> clamped UP to first retained full minute
        val expired = computeCatchUpSegmentRequest(
            nowMs = now,
            desiredTargetMs = now - window - 3_600_000L,
            windowMs = window,
            granularityMs = 60_000L,
        )
        assertTrue("clamped start must stay within retention", expired.actualStartMs >= now - window)
        assertEquals(0L, expired.actualStartMs % 60_000L)
        assertTrue("stop must never exceed now", expired.requestStopMs <= now)
    }

    @Test
    fun naturalStreamEndContinuesIntoNextArchiveSegmentAndReturnsToLiveAtEdge() {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val baseMinute = 1_700_000_100_000L // divisible by 60_000
        val clock = AtomicLong(baseMinute + 120 * 60_000L) // T + 2h
        val failedCalls = AtomicInteger(0)
        val requests = mutableListOf<Pair<Long, Long>>()

        manager.wallClockMs = { clock.get() }
        manager.timeshiftMinutes = 30
        manager.play(
            url = "http://example.invalid/live/101.ts",
            userAgent = null,
            catchUpRewind = CatchUpRewindConfig(
                channelId = 101L,
                windowMs = 24 * 3_600_000L,
                granularityMs = 60_000L,
                resolveUrls = { startMs, stopMs ->
                    requests += startMs to stopMs
                    listOf("http://example.invalid/timeshift/101-$startMs-$stopMs.ts")
                },
                onFailed = { failedCalls.incrementAndGet() },
            ),
        )

        // Rewind 90 minutes -> opens first 60-minute archive segment [T+30m, T+90m]
        manager.shiftBy(-90 * 60_000L)
        looper.idle()
        assertEquals(1, requests.size)
        assertEquals(baseMinute + 30 * 60_000L, requests[0].first)
        assertEquals(baseMinute + 90 * 60_000L, requests[0].second)
        assertEquals(baseMinute + 30 * 60_000L, manager.activeCatchUpSegmentStartMs)
        assertTrue(manager.inProviderCatchUpPlayback)

        // Natural end after playing 60 minutes (still 30m behind live) -> continues into next segment [T+90m, T+120m]
        manager.handleCatchUpStreamEnded(nowMs = clock.get(), playedPositionMs = 60 * 60_000L, everReady = true)
        looper.idle()
        assertEquals(2, requests.size)
        assertEquals(baseMinute + 90 * 60_000L, requests[1].first)
        assertEquals(baseMinute + 120 * 60_000L, requests[1].second)
        assertEquals(0, failedCalls.get())
        assertTrue("must remain in provider catch-up mode without falling back", manager.usingProviderCatchUpRewind)
        assertTrue(manager.inProviderCatchUpPlayback)

        // Natural end after playing the remaining 30 minutes (now at live edge) -> automatically returns to live
        manager.handleCatchUpStreamEnded(nowMs = clock.get(), playedPositionMs = 30 * 60_000L, everReady = true)
        looper.idle()
        assertEquals(0, failedCalls.get())
        assertTrue("provider catch-up mode stays enabled for future rewinds", manager.usingProviderCatchUpRewind)
        assertFalse("must exit catch-up playback into live", manager.inProviderCatchUpPlayback)
        assertEquals("http://example.invalid/live/101.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test
    fun pauseAndResumeHandlesShortAndExtendedPausesIncludingIdleDisconnect() {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val baseMinute = 1_700_000_100_000L
        val clock = AtomicLong(baseMinute + 20_000L) // 20s into baseMinute
        val failedCalls = AtomicInteger(0)
        val requests = mutableListOf<Pair<Long, Long>>()

        manager.wallClockMs = { clock.get() }
        manager.timeshiftMinutes = 30
        manager.play(
            url = "http://example.invalid/live/202.ts",
            userAgent = null,
            catchUpRewind = CatchUpRewindConfig(
                channelId = 202L,
                windowMs = 24 * 3_600_000L,
                granularityMs = 60_000L,
                resolveUrls = { startMs, stopMs ->
                    requests += startMs to stopMs
                    listOf("http://example.invalid/timeshift/202-$startMs.ts")
                },
                onFailed = { failedCalls.incrementAndGet() },
            ),
        )

        // Short 5s pause -> resumes live without opening catch-up
        manager.shiftPause(true)
        clock.addAndGet(5_000L)
        manager.shiftPause(false)
        looper.idle()
        assertEquals(0, requests.size)
        assertFalse(manager.inProviderCatchUpPlayback)
        assertEquals(0, failedCalls.get())

        // Extended 5-minute pause with provider idle socket disconnect while paused -> preserves paused timestamp
        val pausedAt = clock.get() // baseMinute + 25_000L
        manager.shiftPause(true)
        clock.addAndGet(60_000L)
        manager.streamError(PlaybackException("idle timeout", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        looper.idle()
        assertEquals("idle disconnect while paused must not mark catch-up failed", 0, failedCalls.get())
        assertTrue(manager.usingProviderCatchUpRewind)
        assertFalse(manager.player.playWhenReady)

        // Wait 4 more minutes, then resume -> requests catch-up starting at minute of pausedAt, never future
        clock.addAndGet(4 * 60_000L)
        val resumeNow = clock.get()
        manager.shiftPause(false)
        looper.idle()
        assertEquals(1, requests.size)
        assertEquals(baseMinute, requests[0].first)
        assertTrue(requests[0].second <= resumeNow)
        assertTrue(manager.inProviderCatchUpPlayback)
        assertEquals(0, failedCalls.get())
        assertTrue("timeline behind should reflect ~5 min pause", (manager.shiftState(resumeNow)?.first ?: 0L) >= 4 * 60_000L)
        assertTrue("pausedAt should be within the requested minute", pausedAt >= requests[0].first && pausedAt < requests[0].first + 60_000L)
    }

    @Test
    fun parentalControlsGateRewindAndReturnToLiveWithoutMarkingCatchUpFailed() {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        val baseMinute = 1_700_000_100_000L
        val clock = AtomicLong(baseMinute + 30 * 60_000L)
        val failedCalls = AtomicInteger(0)
        val deniedCallbackCalls = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val checkedTargets = mutableListOf<Long>()
        var allowNext = false

        manager.wallClockMs = { clock.get() }
        manager.timeshiftMinutes = 30
        manager.play(
            url = "http://example.invalid/live/303.ts",
            userAgent = null,
            catchUpRewind = CatchUpRewindConfig(
                channelId = 303L,
                windowMs = 24 * 3_600_000L,
                granularityMs = 60_000L,
                parentalEnabled = { true },
                allowPlayback = { targetMs ->
                    checkedTargets += targetMs
                    allowNext
                },
                onParentalDenied = { deniedCallbackCalls.incrementAndGet() },
                resolveUrls = { startMs, _ ->
                    resolveCalls.incrementAndGet()
                    listOf("http://example.invalid/timeshift/303-$startMs.ts")
                },
                onFailed = { failedCalls.incrementAndGet() },
            ),
        )

        // Rewind into a locked past programme (denied) -> does not open catch-up and does not fail catch-up
        allowNext = false
        manager.shiftBy(-10 * 60_000L)
        looper.idle()
        assertEquals(1, checkedTargets.size)
        assertEquals(0, resolveCalls.get())
        assertEquals(0, failedCalls.get())
        assertFalse(manager.inProviderCatchUpPlayback)
        assertTrue(manager.usingProviderCatchUpRewind)

        // Rewind into an allowed/PIN-verified past programme -> opens catch-up
        allowNext = true
        manager.shiftBy(-10 * 60_000L)
        looper.idle()
        assertEquals(2, checkedTargets.size)
        assertEquals(1, resolveCalls.get())
        assertTrue(manager.inProviderCatchUpPlayback)

        // Return to live while live programme is locked (denied) -> stops playback and notifies onParentalDenied
        allowNext = false
        manager.shiftToLive()
        looper.idle()
        assertEquals(3, checkedTargets.size)
        assertEquals(1, deniedCallbackCalls.get())
        assertFalse(manager.inProviderCatchUpPlayback)
        assertNull("live stream must not play when parental check denies return to live", manager.player.currentMediaItem)
    }

    @Test
    fun livePauseOffDisablesShiftControlsAndLegacyRewindPastStartCallback() {
        val rewindPastCalls = AtomicInteger(0)
        manager.timeshiftMinutes = 0
        manager.onRewindPastStart = { rewindPastCalls.incrementAndGet() }
        manager.play("http://example.invalid/live/404.ts", null)

        assertFalse(manager.shifting.value)
        assertNull(manager.shiftState())

        manager.setScan(-2)
        manager.shiftBy(-30_000L)
        manager.shiftPause(true)
        assertEquals("legacy onRewindPastStart must not fire when Live Pause is Off", 0, rewindPastCalls.get())
        assertTrue("player must remain unpaused when Live Pause is Off", manager.player.playWhenReady)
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
