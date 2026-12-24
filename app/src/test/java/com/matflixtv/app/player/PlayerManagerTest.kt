package com.matflixtv.app.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import android.content.Context
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import com.matflixtv.app.data.settings.AudioDecoder
import org.junit.Test
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlayerManagerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = PlayerManager(context)

    @After fun release() = manager.player.release()

    @Test
    fun playingSameUrlTwiceDoesNotReprepare() {
        manager.play("http://x/1.ts", null)
        val item = manager.player.currentMediaItem
        manager.play("http://x/1.ts", null)
        assertSame(item, manager.player.currentMediaItem)
    }

    @Test
    fun playingAnotherUrlSwitches() {
        manager.play("http://x/1.ts", null)
        manager.play("http://x/2.ts", "UA")
        assertEquals("http://x/2.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test
    fun attachMovesTheSamePlayerBetweenViews() {
        val a = PlayerView(context)
        val b = PlayerView(context)
        manager.play("http://x/1.ts", null)
        val item = manager.player.currentMediaItem
        manager.attach(a)
        manager.attach(b)
        assertNull(a.player)
        assertSame(manager.player, b.player)
        assertSame(item, manager.player.currentMediaItem)
    }

    @Test
    fun keepsScreenOnOnlyWhilePlaying() {
        val v = PlayerView(context)
        manager.attach(v)
        manager.onPlayingChanged(true)
        assertTrue(v.keepScreenOn)
        manager.onPlayingChanged(false)
        assertFalse(v.keepScreenOn)
    }

    @Test
    fun backgroundReleasesTheStreamAndForegroundResumesIt() {
        manager.play("http://x/1.ts", "UA")
        manager.toBackground()
        assertEquals("http://x/1.ts", manager.currentUrl) // a recreated guide must find the channel it will resume
        assertEquals(androidx.media3.common.Player.STATE_IDLE, manager.player.playbackState)
        assertNull(manager.player.currentMediaItem)
        manager.toForeground()
        assertEquals("http://x/1.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test
    fun foregroundWithoutBackgroundDoesNothing() {
        manager.toForeground()
        assertNull(manager.player.currentMediaItem)
    }

    @Test
    fun decoderChangeAppliesWhenIdle() {
        val before = manager.player
        assertEquals(AudioDecoder.SOFTWARE, manager.audioDecoder)
        manager.setAudioDecoder(AudioDecoder.HARDWARE)
        assertEquals(AudioDecoder.HARDWARE, manager.audioDecoder)
        assertNotSame(before, manager.player)
    }

    @Test
    fun decoderChangeWaitsForNextStream() {
        manager.play("http://x/1.ts", null)
        val before = manager.player
        manager.setAudioDecoder(AudioDecoder.HARDWARE)
        assertEquals(AudioDecoder.SOFTWARE, manager.audioDecoder)
        assertSame(before, manager.player)
        manager.play("http://x/2.ts", null)
        assertEquals(AudioDecoder.HARDWARE, manager.audioDecoder)
        assertNotSame(before, manager.player)
        assertEquals("http://x/2.ts", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
        assertTrue(manager.player.playWhenReady) // the rebuilt player must start, not sit paused
    }

    // --- Subtitles (C7) ---
    private val base = androidx.media3.common.TrackSelectionParameters.Builder(context).build()
    private val TEXT = androidx.media3.common.C.TRACK_TYPE_TEXT

    @Test
    fun offIgnoresDefaultFlagButNotForced() {
        val p = subtitleParams(base, on = false, language = "en")
        assertTrue(p.preferredTextLanguages.isEmpty())
        assertEquals(androidx.media3.common.C.SELECTION_FLAG_DEFAULT, p.ignoredTextSelectionFlags)
        assertFalse(TEXT in p.disabledTrackTypes)
    }

    @Test
    fun onUsesOnlyTheLanguage() {
        val p = subtitleParams(base, on = true, language = "de")
        assertEquals(listOf("de"), p.preferredTextLanguages)
        assertEquals(androidx.media3.common.C.SELECTION_FLAG_DEFAULT, p.ignoredTextSelectionFlags)
        assertFalse(p.selectUndeterminedTextLanguage)
    }

    @Test
    fun liveSubtitlesTakeUndeterminedLanguage() {
        val p = liveSubtitleParams(base, language = "de")
        assertEquals(listOf("de"), p.preferredTextLanguages)
        assertTrue(p.selectUndeterminedTextLanguage)
        assertFalse(TEXT in p.disabledTrackTypes)
    }

    @Test
    fun liveOffDisablesText() {
        assertTrue(TEXT in liveOffParams(base).disabledTrackTypes)
        assertFalse(TEXT in liveSubtitleParams(liveOffParams(base), "de").disabledTrackTypes) // switching on undoes it
    }

    private fun withTextOverride(p: androidx.media3.common.TrackSelectionParameters) = p.buildUpon().addOverride(
        androidx.media3.common.TrackSelectionOverride(androidx.media3.common.TrackGroup(
            androidx.media3.common.Format.Builder().setSampleMimeType(androidx.media3.common.MimeTypes.APPLICATION_SUBRIP).setLanguage("fr").build()), 0),
    ).build()

    @Test
    fun newTitleDropsManualChoice() {
        manager.setSubtitles(true, null)
        manager.player.trackSelectionParameters = withTextOverride(manager.player.trackSelectionParameters)
        manager.play("http://x/2.mkv", null, vod = true)
        assertTrue(manager.player.trackSelectionParameters.overrides.keys.none { it.type == TEXT })
        assertTrue(manager.player.trackSelectionParameters.preferredTextLanguages.isNotEmpty())
    }

    @Test
    fun decoderSwapKeepsSetting() {
        manager.play("http://x/film.mkv", null, vod = true)
        manager.stop() // idle: the decoder change rebuilds the player now
        manager.setSubtitles(true, "es")
        manager.setAudioDecoder(AudioDecoder.HARDWARE)
        assertEquals(listOf("es"), manager.player.trackSelectionParameters.preferredTextLanguages)
    }

    @Test
    fun liveIgnoresTheSubtitlesSetting() {
        manager.setSubtitles(true, "fr")
        manager.play("http://x/live.ts", null) // live: no vod flag
        // Live TV subtitles off: no text track at all, not even forced or TV-language ones (users, 2026-11-18).
        assertTrue(TEXT in manager.player.trackSelectionParameters.disabledTrackTypes)
        manager.play("http://x/film.mkv", null, vod = true)
        assertEquals(listOf("fr"), manager.player.trackSelectionParameters.preferredTextLanguages)
        assertFalse(TEXT in manager.player.trackSelectionParameters.disabledTrackTypes)
    }

    @Test
    fun dashStreamsLoad() { // iptv-org's BBC streams are DASH (.mpd): this used to crash the app (no DASH module)
        manager.play("http://x/live.mpd", null)
        assertEquals("http://x/live.mpd", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test
    fun unsupportedStreamFormatDoesNotCrash() { // a format with no module (Smooth Streaming) must fail quietly, not crash
        manager.play("http://x/live.ism/Manifest", null)
        assertNull(manager.player.currentMediaItem)
    }

    @Test
    fun headerSuffixIsNotPartOfTheStreamAddress() {
        manager.play("http://x/live.m3u8|User-Agent=VLC", null)
        assertEquals("http://x/live.m3u8", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test
    fun guardBlocksThenRetryPlaysWithoutAskingAgain() {
        var retry: (() -> Unit)? = null
        var asks = 0
        manager.guard = { r -> asks++; retry = r; true }
        manager.play("http://x/1.ts", null)
        assertNull(manager.player.currentMediaItem)
        assertNull(manager.playingUrl.value)
        retry!!()
        assertEquals(1, asks)
        assertEquals("http://x/1.ts", manager.playingUrl.value)
    }

    @Test
    fun guardAllowingPlaysAtOnce() {
        manager.guard = { false }
        manager.play("http://x/1.ts", null)
        assertEquals("http://x/1.ts", manager.playingUrl.value)
    }

    @Test
    fun portalDownDuringRetriesKeepsRetryingThenReports() {
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        var calls = 0
        manager.resolveLink = { calls++; if (calls == 1) "http://x/1.ts" else throw java.io.IOException("portal down") }
        val got = mutableListOf<androidx.media3.common.PlaybackException>()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { manager.errors.collect { e -> e?.let { got += it } } }
        manager.play("stalker://1/itv?cmd=x", null)
        looper.idle()
        assertEquals(1, calls)
        manager.streamError(androidx.media3.common.PlaybackException("lost", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        for ((delay, expected) in listOf(1L to 2, 2L to 3)) {
            looper.idleFor(java.time.Duration.ofSeconds(delay))
            assertEquals(expected, calls)
            assertTrue("no error while retries are left", got.isEmpty())
        }
        looper.idleFor(java.time.Duration.ofSeconds(4))
        assertEquals(4, calls)
        assertEquals("portal down", got.single().message)
        looper.idleFor(java.time.Duration.ofSeconds(60))
        assertEquals("a portal that answers with a refusal isn't asked for ever", 4, calls)
        job.cancel()
    }

    private fun lost(cause: Throwable?) = androidx.media3.common.PlaybackException("lost", cause, androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)

    /** Counts the attempts to open a portal channel, and collects the errors shown; [answer] is what each attempt gets. */
    private fun retrying(answer: () -> String, test: (attempts: () -> Int, shown: List<androidx.media3.common.PlaybackException?>, wait: (Long) -> Unit) -> Unit) {
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        var calls = 0
        manager.resolveLink = { calls++; if (calls == 1) "http://x/1.ts" else answer() }
        val shown = mutableListOf<androidx.media3.common.PlaybackException?>()
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { manager.errors.collect { shown += it } }
        manager.play("stalker://1/itv?cmd=x", null)
        looper.idle()
        test({ calls }, shown) { looper.idleFor(java.time.Duration.ofSeconds(it)) }
        job.cancel()
    }

    @Test
    fun noConnectionKeepsTryingUntilTheChannelIsLeft() = retrying({ throw java.io.IOException("portal", java.net.UnknownHostException("x")) }) { attempts, shown, wait ->
        manager.streamError(lost(java.net.UnknownHostException("x")))
        wait(60)
        assertEquals("the error shows once", 1, shown.size)
        val before = attempts()
        assertTrue("$before attempts", before > 8)
        assertEquals("stalker://1/itv?cmd=x", manager.playingUrl.value)
        manager.stop()
        wait(60)
        assertEquals("no reconnecting after leaving the channel", before, attempts())
    }

    /** Media3 1.5's subtitle renderer keeps a network error for good and never lets the player start again (Blaze, 20 Dec). */
    @Test
    fun withSubtitlesOnALostLiveChannelIsTriedAgainInAFreshPlayer() {
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun afterAnError(): Boolean {
            val before = manager.player
            manager.player.volume = 0f // a silent Multi-Watch tile stays silent
            manager.streamError(lost(java.net.UnknownHostException("x")))
            looper.idleFor(java.time.Duration.ofSeconds(1))
            assertEquals(0f, manager.player.volume); assertTrue(manager.player.playWhenReady)
            assertEquals("http://x/1.m3u8", manager.player.currentMediaItem?.localConfiguration?.uri.toString())
            return manager.player !== before
        }
        manager.setSubtitles(false, null, liveOn = false)
        manager.play("http://x/1.m3u8", null)
        assertFalse(afterAnError())
        manager.stop()
        manager.setSubtitles(false, null, liveOn = true)
        manager.play("http://x/1.m3u8", null)
        assertTrue(afterAnError())
        assertFalse(TEXT in manager.player.trackSelectionParameters.disabledTrackTypes)
    }

    @Test
    fun aMergedChannelMovesOnBeforeWaitingForTheConnection() = retrying({ throw java.net.ConnectException() }) { _, shown, wait ->
        var asked = 0
        manager.giveUp = { asked++; true }
        repeat(4) { manager.streamError(lost(java.net.ConnectException())) } // the retries, then the last word
        assertEquals(1, asked)
        assertTrue(shown.isEmpty())
        wait(0)
    }

    @Test fun aQuickProvidersFirstTryIsGivenUpSooner() {
        val c = StallClock(startMs = 12_000, playingMs = 5_000)
        c.reset(4_000)
        assertFalse(c.update(0, 2_000)); assertFalse(c.update(0, 4_000)); assertTrue(c.update(0, 6_000))
        c.reset() // the reload gets the full start limit again
        assertFalse(c.update(0, 8_000)); assertFalse(c.update(0, 18_000)); assertTrue(c.update(0, 20_000))
    }

    @Test
    fun stallClockWaitsLongerForAStartThanForAFreeze() {
        val c = StallClock(startMs = 12_000, playingMs = 5_000)
        assertFalse(c.update(0, 0))
        assertFalse(c.update(0, 11_000)) // still connecting
        assertTrue(c.update(0, 12_000)) // never started
        assertFalse(c.update(500, 13_000)) // playing
        assertFalse(c.update(500, 17_000))
        assertTrue(c.update(500, 18_000)) // frozen for 5 s
        assertFalse(c.update(500, 19_000)) // counts again after firing
        assertTrue(c.update(500, 23_000))
        c.reset() // a new stream gets the start limit again
        assertFalse(c.update(500, 30_000))
        assertFalse(c.update(500, 35_000))
        assertTrue(c.update(500, 42_000))
    }

    /** 19 Dec: a live channel filling its buffer again after a stall was reloaded every ~12 s, just before it would have played. */
    @Test
    fun aBufferThatFillsIsNotAFreeze() {
        val c = StallClock(startMs = 12_000, playingMs = 5_000)
        c.update(0, 0); c.update(500, 2_000)
        for (t in 4..20 step 2) assertFalse(c.update(500, t * 1_000L, loadedMs = t * 250L))
        assertFalse(c.update(500, 24_000, loadedMs = 5_000))
        assertTrue(c.update(500, 29_000, loadedMs = 5_000)) // full and still not playing
    }

    /** 20 Dec (Dispatcharr on a Shield): one picture, then none for 12 s with the sound playing, before the reload. */
    @Test
    fun aPictureAlreadyShownGetsTheFreezeLimit() {
        val c = StallClock(startMs = 12_000, playingMs = 5_000)
        assertFalse(c.update(1, 0, started = true))
        assertFalse(c.update(1, 4_000, started = true))
        assertTrue(c.update(1, 5_000, started = true))
    }
}
