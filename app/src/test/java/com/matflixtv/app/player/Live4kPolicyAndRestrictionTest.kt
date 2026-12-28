package com.matflixtv.app.player

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.R
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.search.GuideHit
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.LiveRewindSource
import com.matflixtv.app.data.source.StreamRequest
import com.matflixtv.app.recording.CaptureEnd
import com.matflixtv.app.recording.Hls
import com.matflixtv.app.recording.Prompt
import com.matflixtv.app.recording.RecStatus
import com.matflixtv.app.recording.RecordRuleEntity
import com.matflixtv.app.recording.RecordRules
import com.matflixtv.app.recording.RecordingEntity
import com.matflixtv.app.recording.RecordingRepository
import com.matflixtv.app.recording.StreamCapture
import com.matflixtv.app.recording.parseHls
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for Fix 3:
 * - Pre-play & runtime 4K live channel detection (zero false positives on SD/HD/FHD/Channel 4/4Kids)
 * - Automatic disabling of local Live Pause & Rewind on 4K live channels while preserving provider catch-up,
 *   global timeshift setting, SD/HD/FHD live pause, and 4K VOD playback
 * - Complete blocking of local recording on 4K live channels across instant, scheduled, catch-up, rules,
 *   HLS 4K master variants, and runtime 4K detection without deleting existing completed recordings
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class Live4kPolicyAndRestrictionTest {

    private lateinit var db: AppDatabase
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = PlayerManager(context)
    private val now = 1_700_000_000_000L
    private val min = 60_000L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
    }

    @After
    fun tearDown() {
        manager.release()
        db.close()
    }

    @Test
    fun detects4kNamesAndDimensionsWithoutFalsePositives() {
        // Explicit 4K / UHD / 2160p channel names
        assertTrue(is4kChannelName("Sky Sports Main Event 4K"))
        assertTrue(is4kChannelName("UK| TNT Sports Ultimate UHD"))
        assertTrue(is4kChannelName("NASA TV [2160p]"))
        assertTrue(is4kChannelName("BT Sport Ultra HD"))
        assertTrue(is4kChannelName("4K UHD Sports 1"))

        // Must NOT misclassify non-4K channels
        assertFalse(is4kChannelName("Channel 4"))
        assertFalse(is4kChannelName("Channel 4 HD"))
        assertFalse(is4kChannelName("4Kids TV"))
        assertFalse(is4kChannelName("BBC One FHD"))
        assertFalse(is4kChannelName("ITV1 1080p"))
        assertFalse(is4kChannelName("Film4 +1"))
        assertFalse(is4kChannelName("24Kitchen HD"))
        assertFalse(is4kChannelName(null))
        assertFalse(is4kChannelName("   "))

        // Channel metadata (tvgId and epgChannelId)
        val byTvgId = ChannelEntity(providerId = 1L, categoryId = 1L, remoteId = "1", name = "Sports 1", logo = null, number = 1, tvgId = "sky.sports.uhd.uk", streamUrl = "http://s/1.ts")
        val byEpgChannelId = ChannelEntity(providerId = 1L, categoryId = 1L, remoteId = "2", name = "Sports 2", logo = null, number = 2, tvgId = null, epgChannelId = "tnt-4k.uk", streamUrl = "http://s/2.ts")
        val regularHd = ChannelEntity(providerId = 1L, categoryId = 1L, remoteId = "3", name = "Channel 4 HD", logo = null, number = 3, tvgId = "channel4.hd.uk", epgChannelId = "ch4-hd", streamUrl = "http://s/3.ts")
        assertTrue(is4kChannelMetadata(byTvgId))
        assertTrue(is4kChannelMetadata(byEpgChannelId))
        assertFalse(is4kChannelMetadata(regularHd))

        // Video dimensions
        assertTrue(is4kVideoDimensions(3840, 2160))
        assertTrue(is4kVideoDimensions(4096, 2160))
        assertTrue(is4kVideoDimensions(3840, 1600))
        assertTrue(is4kVideoDimensions(null, 2160))
        assertFalse(is4kVideoDimensions(1920, 1080))
        assertFalse(is4kVideoDimensions(2560, 1440))
        assertFalse(is4kVideoDimensions(1280, 720))
        assertFalse(is4kVideoDimensions(null, null))
    }

    @Test
    fun liveRewindPolicyDisablesLocalBufferOn4kWhilePreservingCatchUpAndNon4kChannels() {
        // 4K live channel without catch-up -> OFF (no local timeshift buffer)
        assertEquals(
            LiveRewindMode.OFF,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = false,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
                is4kLiveChannel = true,
            ),
        )

        // 4K live channel WITH provider catch-up in Automatic mode -> PROVIDER_CATCHUP stays enabled
        assertEquals(
            LiveRewindMode.PROVIDER_CATCHUP,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
                is4kLiveChannel = true,
            ),
        )

        // 4K live channel where catch-up failed -> OFF (must NOT fall back to local buffer)
        assertEquals(
            LiveRewindMode.OFF,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = true,
                is4kLiveChannel = true,
            ),
        )

        // 4K live channel with LOCAL_BUFFER_ONLY setting -> OFF (no local buffer on 4K)
        assertEquals(
            LiveRewindMode.OFF,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.LOCAL_BUFFER_ONLY,
                channelSupportsCatchUp = true,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
                is4kLiveChannel = true,
            ),
        )

        // Switching to a standard HD/FHD channel restores LOCAL_BUFFER automatically
        assertEquals(
            LiveRewindMode.LOCAL_BUFFER,
            resolveLiveRewindMode(
                timeshiftMinutes = 30,
                source = LiveRewindSource.AUTOMATIC,
                channelSupportsCatchUp = false,
                catchUpEnabledGlobally = true,
                catchUpFailedForChannel = false,
                is4kLiveChannel = false,
            ),
        )
    }

    @Test
    fun playerManagerDisablesLocalTimeshiftOn4kLiveChannelWithoutMutatingGlobalSettingOrRestricting4kVod() {
        manager.timeshiftMinutes = 30
        val detectedCount = AtomicInteger(0)
        manager.onLive4kDetected = { detectedCount.incrementAndGet() }

        // Pre-play known 4K live channel -> no local buffer, live4kRestricted = true, timeshiftMinutes untouched
        manager.play(
            url = "http://example.invalid/live/uhd.ts",
            userAgent = null,
            vod = false,
            disableLocalTimeshift = true,
        )
        assertEquals(30, manager.timeshiftMinutes)
        assertFalse(manager.shifting.value)
        assertTrue(manager.live4kRestricted.value)
        assertNull(manager.shiftState())

        // Runtime 4K format on unlabelled live channel fires callback once (no loop) and marks restricted
        manager.play(
            url = "http://example.invalid/live/unlabelled.ts",
            userAgent = null,
            vod = false,
            disableLocalTimeshift = false,
        )
        assertFalse(manager.live4kRestricted.value)
        val uhdFormats = StreamFormats(height = 2160, frameRate = 50f, audioChannels = 6, width = 3840)
        manager.handleRuntime4kCheck(uhdFormats)
        manager.handleRuntime4kCheck(uhdFormats)
        assertEquals("runtime 4K detection callback must fire once per stream", 1, detectedCount.get())
        assertTrue(manager.live4kRestricted.value)
        assertEquals(30, manager.timeshiftMinutes)

        // 4K VOD (movie/series) must NEVER be restricted
        manager.play(
            url = "http://example.invalid/movie/dune-4k.mkv",
            userAgent = null,
            vod = true,
            disableLocalTimeshift = true,
        )
        manager.handleRuntime4kCheck(uhdFormats)
        assertFalse("4K VOD playback must never be restricted", manager.live4kRestricted.value)
        assertEquals("4K VOD must not trigger live 4K callback", 1, detectedCount.get())
    }

    @Test
    fun hlsPlaylistParsesResolutionAndStreamCaptureRejects4kVariants() = runTest {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160
            uhd.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
            fhd.m3u8
        """.trimIndent()
        val parsed = parseHls(master, "http://example.invalid/live/master.m3u8".toHttpUrl()) as Hls.Master
        assertEquals(2, parsed.variants.size)
        assertEquals(3840, parsed.variants[0].width)
        assertEquals(2160, parsed.variants[0].height)
        assertEquals(1920, parsed.variants[1].width)
        assertEquals(1080, parsed.variants[1].height)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/live/master.m3u8") MockResponse().setBody(master)
                else MockResponse().setResponseCode(404)
        }
        server.start()
        try {
            val out = ByteArrayOutputStream()
            val end = StreamCapture(OkHttpClient()).capture(
                StreamRequest(server.url("/live/master.m3u8").toString(), emptyMap()),
                out,
                deadline = Long.MAX_VALUE,
                freeBytes = { null },
            ) {}
            assertEquals(CaptureEnd.Unsupported4k, end)
            assertEquals(0, out.size())
        } finally {
            server.shutdown()
        }
    }

    private suspend fun insertChannels(): Pair<ChannelEntity, ChannelEntity> {
        val p = db.insertTestProvider()
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = Kind.LIVE, remoteId = "c1", name = "Sports")))
        val cat = db.categoryDao().byRemoteIds(p, Kind.LIVE).single().id
        db.channelDao().upsert(
            listOf(
                ChannelEntity(providerId = p, categoryId = cat, remoteId = "uhd", name = "Sky Sports 4K UHD", logo = null, number = 1, tvgId = null, streamUrl = "http://s/uhd.ts"),
                ChannelEntity(providerId = p, categoryId = cat, remoteId = "hd", name = "BBC One HD", logo = null, number = 2, tvgId = null, streamUrl = "http://s/hd.ts"),
            ),
        )
        val all = db.channelDao().byProvider(p)
        return all.first { it.remoteId == "uhd" } to all.first { it.remoteId == "hd" }
    }

    private fun TestScope.buildRepo(
        registry: Live4kRegistry,
        started: MutableList<Long>,
        stopped: MutableList<Long>,
        armed: MutableList<Long>,
        disarmed: MutableList<Long>,
    ) = RecordingRepository(
        db = db,
        settings = { AppSettings(recordingOn = true) },
        arm = { armed += it.id },
        disarm = { disarmed += it },
        limitOf = { null },
        storedLimit = { null },
        activeProviderId = { 1L },
        startService = { started += it },
        stopService = { stopped += it },
        stopPlayer = {},
        watching = { false },
        scope = this,
        now = { now },
        is4kChannel = { registry.is4kLiveChannel(it) },
    )

    @Test
    fun localRecordingIsBlockedAcrossAllEntryPointsOn4kAndNeverDeletesCompletedRecordings() = runTest {
        val (ch4k, chHd) = insertChannels()
        val registry = Live4kRegistry()
        val started = mutableListOf<Long>()
        val stopped = mutableListOf<Long>()
        val armed = mutableListOf<Long>()
        val disarmed = mutableListOf<Long>()
        val repo = buildRepo(registry, started, stopped, armed, disarmed)

        // Pre-existing completed recording on the HD channel (must remain untouched)
        val completedId = db.recordingDao().insert(
            RecordingEntity(
                providerId = chHd.providerId,
                channelId = chHd.id,
                channelName = chHd.name,
                channelLogo = null,
                title = "Completed Match",
                description = null,
                scheduledStart = now - 120 * min,
                scheduledEnd = now - 60 * min,
                programmeStart = null,
                status = RecStatus.DONE,
                location = "/tmp/completed.ts",
                bytes = 1_000_000L,
            ),
        )

        val upcoming = GuideProgramme("Live Match", null, null, now + 30 * min, now + 90 * min)
        val past = GuideProgramme("Earlier Match", null, null, now - 90 * min, now - 30 * min)

        // 1. Instant recording on 4K channel is blocked
        repo.recordNow(ch4k, ch4k.name, null)
        assertTrue(started.isEmpty())
        assertEquals(R.string.live_4k_recording_unavailable, (repo.prompt.value as? Prompt.Notice)?.res)

        // 2. Scheduled recording on 4K channel is blocked
        repo.prompt.value = null
        repo.schedule(ch4k, ch4k.name, upcoming)
        assertTrue(armed.isEmpty())
        assertEquals(R.string.live_4k_recording_unavailable, (repo.prompt.value as? Prompt.Notice)?.res)

        // 3. Catch-up recording on 4K channel is blocked
        repo.prompt.value = null
        repo.recordCatchUp(ch4k, ch4k.name, past)
        assertTrue(started.isEmpty())
        assertEquals(R.string.live_4k_recording_unavailable, (repo.prompt.value as? Prompt.Notice)?.res)

        // 4. Pre-scheduled row whose channel is later detected as 4K fails cleanly onStart without starting service
        val unlabelledScheduledId = db.recordingDao().insert(
            RecordingEntity(
                providerId = chHd.providerId,
                channelId = chHd.id,
                channelName = chHd.name,
                channelLogo = null,
                title = "Later Detected 4K",
                description = null,
                scheduledStart = now,
                scheduledEnd = now + 60 * min,
                programmeStart = null,
                status = RecStatus.SCHEDULED,
            ),
        )
        registry.markDetected4k(chHd.id)
        repo.prompt.value = null
        repo.onStart(unlabelledScheduledId)
        assertTrue(started.isEmpty())
        assertTrue(unlabelledScheduledId in disarmed)
        val failedRow = db.recordingDao().get(unlabelledScheduledId)!!
        assertEquals(RecStatus.FAILED, failedRow.status)
        assertEquals(REC_4K_UNAVAILABLE_REASON, failedRow.statusReason)
        assertEquals(R.string.live_4k_recording_unavailable, (repo.prompt.value as? Prompt.Notice)?.res)

        // 5. Runtime 4K detection while an active local recording is running stops that recording cleanly
        val runningRow = RecordingEntity(
            id = 555L,
            providerId = chHd.providerId,
            channelId = chHd.id,
            channelName = chHd.name,
            channelLogo = null,
            title = "Active Unlabelled 4K",
            description = null,
            scheduledStart = now,
            scheduledEnd = now + 60 * min,
            programmeStart = null,
            status = RecStatus.RECORDING,
        )
        repo.running.value = mapOf(runningRow.id to runningRow)
        repo.onChannelDetected4k(chHd.id)
        assertEquals(listOf(runningRow.id), stopped)
        assertTrue(repo.consumeStoppedFor4k(runningRow.id))

        // 6. Existing completed recording is preserved untouched
        val stillDone = db.recordingDao().get(completedId)!!
        assertEquals(RecStatus.DONE, stillDone.status)
        assertEquals("/tmp/completed.ts", stillDone.location)
    }

    @Test
    fun recordRulesBlocksSingleChannel4kAndSkips4kInMultiChannelRules() = runTest {
        val (ch4k, chHd) = insertChannels()
        val registry = Live4kRegistry()
        val started = mutableListOf<Long>()
        val stopped = mutableListOf<Long>()
        val armed = mutableListOf<Long>()
        val disarmed = mutableListOf<Long>()
        val repo = buildRepo(registry, started, stopped, armed, disarmed)

        val prog4k = GuideProgramme("Champions League", "Final", "S1 E1", now + 60 * min, now + 180 * min)
        val progHd = GuideProgramme("Champions League", "Final", "S1 E1", now + 60 * min, now + 180 * min)

        val rules = RecordRules(
            db = db,
            recordings = repo,
            recordingOn = { true },
            airings = { listOf(GuideHit(ch4k, prog4k), GuideHit(chHd, progHd)) },
            programmes = { _, _, _ -> emptyList() },
            nameOf = { it.name },
            now = { now },
            is4kChannel = { registry.is4kLiveChannel(it) },
        )

        // Single-channel series rule on 4K channel is refused with clear notice
        rules.save(
            RecordRuleEntity(
                providerId = ch4k.providerId,
                text = "Champions League",
                keyword = false,
                channelId = ch4k.id,
                anyChannel = false,
            ),
        )
        assertTrue(db.recordRuleDao().all().isEmpty())
        assertEquals(R.string.live_4k_recording_unavailable, (repo.prompt.value as? Prompt.Notice)?.res)

        // Multi-channel rule skips 4K airing and schedules the HD channel instead
        rules.save(
            RecordRuleEntity(
                providerId = ch4k.providerId,
                text = "Champions League",
                keyword = false,
                channelId = ch4k.id,
                anyChannel = true,
            ),
        )
        val scheduled = db.recordingDao().withStatus(RecStatus.SCHEDULED)
        assertEquals(1, scheduled.size)
        assertEquals(chHd.id, scheduled.single().channelId)
    }
}
