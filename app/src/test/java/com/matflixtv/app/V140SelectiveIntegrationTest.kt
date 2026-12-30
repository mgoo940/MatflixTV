package com.matflixtv.app

import com.matflixtv.app.data.addons.IntroDbClient
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.epg.XmltvTime
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.settings.homeRowOrder
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.player.isCatchUpCompleted
import com.matflixtv.app.player.shouldStayPausedOnResume
import com.matflixtv.app.recording.CaptureEnd
import com.matflixtv.app.recording.RecStatus
import com.matflixtv.app.recording.RecordingEntity
import com.matflixtv.app.recording.isPermanentHttpCode
import com.matflixtv.app.recording.isTransientHttpCode
import com.matflixtv.app.recording.isTransientRecordingFailure
import com.matflixtv.app.recording.recordingDeletionKey
import com.matflixtv.app.recording.resolveRecordingFocusAfterRemoval
import com.matflixtv.app.recording.selectRecordingFailoverCandidates
import com.matflixtv.app.ui.MultiTile
import com.matflixtv.app.ui.live.isCatchUpWithinArchive
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.withMultiTile
import com.matflixtv.app.work.CatalogueSyncWorker
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Targeted regression suite covering the selective IMD TV 1.4.0 improvements across Stages 1–7.
 */
class V140SelectiveIntegrationTest {

    // --- Stage 1: XMLTV fast parser ---
    @Test
    fun xmltvTimeParsesOffsetsAndUtcDeterministically() {
        val utc = XmltvTime.parse("20260415120000 +0000")
        val plusTwo = XmltvTime.parse("20260415140000 +0200")
        val minusFive = XmltvTime.parse("20260415070000 -0500")
        assertTrue(utc != null && utc > 0L)
        assertEquals(utc, plusTwo)
        assertEquals(utc, minusFive)
        assertNull(XmltvTime.parse("not-a-timestamp"))
        assertNull(XmltvTime.parse("2026"))
    }

    // --- Stage 2: Foreground service cooldown ---
    @Test
    fun foregroundServiceCooldownSpacesBackToBackJobs() = runTest {
        CatalogueSyncWorker.resetForegroundCooldownForTests()
        try {
            assertEquals(0L, CatalogueSyncWorker.remainingForegroundCooldownMs(nowElapsedMs = 10_000L))
            CatalogueSyncWorker.markForegroundEnded(nowElapsedMs = 10_000L)
            assertEquals(1_000L, CatalogueSyncWorker.remainingForegroundCooldownMs(nowElapsedMs = 10_500L))
            var slept = 0L
            val waited = CatalogueSyncWorker.awaitForegroundCooldownIfNeeded(
                nowElapsedMs = { 10_500L },
                sleep = { slept += it },
            )
            assertEquals(1_000L, waited)
            assertEquals(1_000L, slept)
            assertEquals(0L, CatalogueSyncWorker.remainingForegroundCooldownMs(nowElapsedMs = 12_000L))
        } finally {
            CatalogueSyncWorker.resetForegroundCooldownForTests()
        }
    }

    // --- Stage 3: Preserve paused VOD state on screensaver / resume ---
    @Test
    fun screensaverResumePreservesVodPausedState() {
        assertTrue(shouldStayPausedOnResume(vod = true, playWhenReadyBeforeBackground = false))
        assertFalse(shouldStayPausedOnResume(vod = true, playWhenReadyBeforeBackground = true))
        assertFalse(shouldStayPausedOnResume(vod = false, playWhenReadyBeforeBackground = false))
    }

    // --- Stage 4: IntroDB privacy validation, parsing, caching ---
    @Test
    fun introDbValidatesImdbIdAndParsesValidatedRanges() = runTest {
        assertEquals("tt0903747", IntroDbClient.normalizeImdbId("TT0903747"))
        assertEquals("tt0903747", IntroDbClient.normalizeImdbId("https://www.imdb.com/title/tt0903747/"))
        assertNull(IntroDbClient.normalizeImdbId("not-an-imdb-id"))
        assertNull(IntroDbClient.normalizeImdbId("tt12"))

        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """{"intro":{"start_ms":12000,"end_ms":72000},"recap":{"start_sec":0,"end_sec":10}}""",
            ),
        )
        server.start()
        try {
            val client = IntroDbClient(OkHttpClient(), baseUrl = server.url("/"))
            val first = client.segments("tt0903747", season = 1, episode = 2)
            assertEquals(12_000L..72_000L, first.intro)
            assertEquals(0L..10_000L, first.recap)
            assertEquals(1, server.requestCount)
            val req = server.takeRequest()
            assertEquals("/segments?imdb_id=tt0903747&season=1&episode=2", req.path)

            // Second lookup hits bounded LRU cache without another network request.
            val second = client.segments("tt0903747", season = 1, episode = 2)
            assertEquals(first, second)
            assertEquals(1, server.requestCount)

            // Invalid inputs never trigger network calls.
            val invalid = client.segments("invalid", season = 0, episode = 1)
            assertTrue(invalid.isEmpty)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // --- Stage 5: Catch-Up Continue Watching helpers ---
    @Test
    fun catchUpCompletionArchiveWindowAndHomeRowOrderWorkCorrectly() {
        assertFalse(isCatchUpCompleted(positionMs = 300_000L, durationMs = 3_600_000L))
        assertTrue(isCatchUpCompleted(positionMs = 3_400_000L, durationMs = 3_600_000L)) // >90%
        assertTrue(isCatchUpCompleted(positionMs = 3_560_000L, durationMs = 3_600_000L)) // within 60s of end

        val now = 1_700_000_000_000L
        assertTrue(
            isCatchUpWithinArchive(
                programmeStart = now - 3 * 3_600_000L,
                programmeStop = now - 2 * 3_600_000L,
                archiveDays = 3,
                nowMs = now,
            ),
        )
        assertFalse(
            isCatchUpWithinArchive(
                programmeStart = now - 5 * 86_400_000L - 3_600_000L,
                programmeStop = now - 5 * 86_400_000L,
                archiveDays = 3,
                nowMs = now,
            ),
        )
        assertFalse(
            isCatchUpWithinArchive(
                programmeStart = now - 2 * 3_600_000L,
                programmeStop = now - 3_600_000L,
                archiveDays = 0,
                nowMs = now,
            ),
        )

        val order = homeRowOrder(emptyList())
        assertEquals("catchup", order[3])
    }

    // --- Stage 6: Recording reliability, 4K failover ban, deletion identity & focus ---
    @Test
    fun recordingClassificationFailoverAndDeletionFocusBehaveSafely() {
        assertTrue(isTransientHttpCode(503))
        assertTrue(isTransientHttpCode(429))
        assertTrue(isTransientHttpCode(null))
        assertFalse(isTransientHttpCode(403))

        assertTrue(isPermanentHttpCode(403))
        assertTrue(isPermanentHttpCode(404))
        assertFalse(isPermanentHttpCode(502))

        assertTrue(isTransientRecordingFailure(CaptureEnd.StreamLost))
        assertTrue(isTransientRecordingFailure(CaptureEnd.Refused(503)))
        assertFalse(isTransientRecordingFailure(CaptureEnd.Unsupported4k))
        assertFalse(isTransientRecordingFailure(CaptureEnd.StorageFull))

        val primary = sampleChannel(id = 1L, name = "Sky Sports Main Event FHD", url = "http://ex/1.ts")
        val sibling4k = sampleChannel(id = 2L, name = "Sky Sports Main Event 4K UHD", url = "http://ex/2.ts")
        val siblingHd = sampleChannel(id = 3L, name = "Sky Sports Main Event HD", url = "http://ex/3.ts")
        val siblingHidden = sampleChannel(id = 4L, name = "Sky Sports Main Event Backup", url = "http://ex/4.ts", hidden = true)
        val candidates = selectRecordingFailoverCandidates(
            primary = primary,
            siblings = listOf(sibling4k, siblingHd, siblingHidden),
            is4kChannel = { it.name.contains("4K", ignoreCase = true) },
        )
        assertEquals(listOf(1L, 3L), candidates.map { it.id })

        val rec = RecordingEntity(
            id = 42L,
            providerId = 1L,
            channelId = 1L,
            channelName = "BBC One",
            channelLogo = null,
            title = "News",
            description = null,
            scheduledStart = 1_000L,
            scheduledEnd = 2_000L,
            programmeStart = 1_000L,
            status = RecStatus.DONE,
            location = "/recordings/bbc_news.ts",
        )
        assertEquals("loc:/recordings/bbc_news.ts", recordingDeletionKey(rec))

        val serverRec = rec.copy(serverId = 77)
        assertEquals("server:1:77", recordingDeletionKey(serverRec))

        assertEquals(30L, resolveRecordingFocusAfterRemoval(listOf(10L, 20L, 30L), removedId = 20L))
        assertEquals(20L, resolveRecordingFocusAfterRemoval(listOf(10L, 20L, 30L), removedId = 30L))
        assertNull(resolveRecordingFocusAfterRemoval(listOf(10L), removedId = 10L))
    }

    // --- Stage 7: Movies & Series in Multi-Watch ---
    @Test
    fun multiWatchSupportsLiveMoviesAndEpisodesUpToFourTiles() {
        val ch1 = MultiTile.Live(sampleChannel(id = 1L, name = "BBC One", url = "http://ex/1.ts"))
        val ch2 = MultiTile.Live(sampleChannel(id = 2L, name = "ITV 1", url = "http://ex/2.ts"))
        val movie = MultiTile.Vod(
            item = VodItem(
                id = 100L,
                kind = Kind.MOVIE,
                remoteId = "m100",
                name = "Inception",
                poster = null,
                year = 2010,
                rating = 8.8,
                categoryId = 1L,
                streamUrl = "http://ex/m1.mp4",
                providerId = 1L,
            ),
            streamUrl = "http://ex/m1.mp4",
            displayTitle = "Inception",
        )
        val ep = MultiTile.Vod(
            item = VodItem(
                id = 200L,
                kind = Kind.SERIES,
                remoteId = "s200",
                name = "Breaking Bad",
                poster = null,
                year = 2008,
                rating = 9.5,
                categoryId = 2L,
                streamUrl = null,
                providerId = 1L,
            ),
            episode = Episode(
                remoteId = "ep1",
                season = 1,
                number = 1,
                title = "Pilot",
                plot = null,
                thumb = null,
                durationSecs = 3500,
                streamUrl = "http://ex/ep1.mp4",
            ),
            streamUrl = "http://ex/ep1.mp4",
            displayTitle = "Breaking Bad · S1 E1",
        )
        val stremioMovie = MultiTile.Vod(
            item = VodItem(
                id = 300L,
                kind = Kind.MOVIE,
                remoteId = "tt1160419",
                name = "Dune",
                poster = null,
                year = 2021,
                rating = 8.0,
                categoryId = 3L,
                streamUrl = "${STREMIO_PLAY}movie:tt1160419",
                providerId = 2L,
            ),
            streamUrl = "${STREMIO_PLAY}movie:tt1160419",
            displayTitle = "Dune",
        )
        assertTrue(stremioMovie.isStremio)
        assertFalse(movie.isStremio)

        var list = emptyList<MultiTile>()
        list = withMultiTile(list, ch1)
        list = withMultiTile(list, movie)
        list = withMultiTile(list, ep)
        list = withMultiTile(list, ch2)
        assertEquals(4, list.size)

        // Adding duplicate tile is a no-op.
        assertEquals(list, withMultiTile(list, movie))

        // Adding a 5th tile replaces the last tile and keeps cap at 4.
        val replaced = withMultiTile(list, stremioMovie)
        assertEquals(4, replaced.size)
        assertEquals(stremioMovie.tileKey, replaced.last().tileKey)
        assertTrue(replaced.none { it.tileKey == ch2.tileKey })
    }

    private fun sampleChannel(
        id: Long,
        name: String,
        url: String,
        hidden: Boolean = false,
    ) = ChannelEntity(
        id = id,
        providerId = 1L,
        categoryId = 10L,
        remoteId = id.toString(),
        name = name,
        logo = null,
        number = id.toInt(),
        tvgId = null,
        streamUrl = url,
        hidden = hidden,
    )
}
