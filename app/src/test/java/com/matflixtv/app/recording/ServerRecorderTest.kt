package com.matflixtv.app.recording

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.source.DispatcharrApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ServerRecorderTest {
    private lateinit var db: AppDatabase
    private val server = MockWebServer()
    private val now = System.currentTimeMillis()
    private val MIN = 60_000L
    private val armed = mutableListOf<Long>(); private val started = mutableListOf<Long>()

    @Before fun setUp() {
        server.start()
        db = androidx.room.Room.inMemoryDatabaseBuilder(androidx.test.core.app.ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor { it.run() }.setTransactionExecutor { it.run() }.build()
    }
    @After fun tearDown() { db.close(); server.shutdown() }

    private val base get() = server.url("/").toString().trimEnd('/')
    private fun ok(body: String) = server.enqueue(MockResponse().setBody(body))
    private fun code(c: Int) = server.enqueue(MockResponse().setResponseCode(c))
    private val recorder by lazy { ServerRecorder(db, { p -> p.password?.let { DispatcharrApi(p.url, it, OkHttpClient(), Json { ignoreUnknownKeys = true }) } },
        androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()::getString) }

    private fun TestScope.repo() = RecordingRepository(db, settings = { AppSettings(recordingOn = true) }, arm = { armed += it.id }, disarm = {},
        limitOf = { null }, storedLimit = { null }, activeProviderId = { null }, startService = { started += it }, stopService = {}, stopPlayer = {},
        watching = { false }, scope = this, now = { now }, server = recorder)

    private suspend fun channel(key: String? = "k1", uuid: String = "abc-uuid"): ChannelEntity {
        val p = db.providerDao().insert(ProviderEntity(name = "d", type = ProviderType.DISPATCHARR, url = base, username = null, password = key,
            userAgent = null, streamFormat = StreamFormat.TS, epgOverrideUrls = emptyList(), lastSync = null))
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = Kind.LIVE, remoteId = "c", name = "c")))
        val cat = db.categoryDao().byRemoteIds(p, Kind.LIVE).single().id
        db.channelDao().upsert(listOf(ChannelEntity(providerId = p, categoryId = cat, remoteId = "1", name = "News 24", logo = null,
            number = 7, tvgId = "news.uk", streamUrl = "$base/proxy/ts/stream/$uuid")))
        return db.channelDao().byProvider(p).single()
    }
    private fun prog(start: Long, stop: Long) = GuideProgramme("Match", "d", null, start, stop)
    private suspend fun rows() = db.recordingDao().withStatus(*RecStatus.entries.toTypedArray()) + db.providerDao().all().flatMap { db.recordingDao().serverRows(it.id) }

    @Test fun recordNowGoesToTheServer() = runTest {
        val r = repo(); val ch = channel()
        ok("""[{"id":12,"uuid":"abc-uuid"}]"""); ok("""{"id":44}""")
        r.recordNow(ch, "News 24", prog(now - 10 * MIN, now + 20 * MIN))
        assertEquals("/api/channels/channels/", server.takeRequest().path)
        val post = server.takeRequest()
        assertEquals("/api/channels/recordings/", post.path); assertTrue(post.body.readUtf8().contains("\"channel\":12"))
        val row = rows().single()
        assertEquals(44, row.serverId); assertEquals("$base/api/channels/recordings/44/file/", row.location)
        assertTrue(armed.isEmpty() && started.isEmpty())
    }

    @Test fun refusedKeyRecordsOnTheBox() = runTest {
        val r = repo(); val ch = channel()
        code(401)
        r.recordNow(ch, "News 24", prog(now - 10 * MIN, now + 20 * MIN))
        val row = rows().single()
        assertNull(row.serverId); assertEquals(listOf(row.id), started)
        assertEquals(false, recorder.serves(ch)) // and the next one goes straight to the box
    }

    @Test fun noKeyRecordsOnTheBox() = runTest {
        val r = repo(); val ch = channel(key = null)
        r.schedule(ch, "News 24", prog(now + 60 * MIN, now + 90 * MIN))
        assertNull(rows().single().serverId); assertEquals(1, armed.size); assertEquals(0, server.requestCount)
    }

    @Test fun unknownChannelGivesNotice() = runTest {
        val r = repo(); val ch = channel(uuid = "gone")
        ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        r.schedule(ch, "News 24", prog(now + 60 * MIN, now + 90 * MIN))
        assertTrue(rows().isEmpty()); assertTrue(armed.isEmpty())
        assertEquals(com.matflixtv.app.R.string.dis_unreachable, (r.prompt.value as Prompt.Notice).res)
    }

    @Test fun cancelDeletesOnTheServer() = runTest {
        val r = repo(); val ch = channel()
        ok("""[{"id":12,"uuid":"abc-uuid"}]"""); ok("""{"id":44}""")
        r.schedule(ch, "News 24", prog(now + 60 * MIN, now + 90 * MIN))
        code(204)
        r.cancel(rows().single().id)
        server.takeRequest(); server.takeRequest()
        val del = server.takeRequest()
        assertEquals("DELETE", del.method); assertEquals("/api/channels/recordings/44/", del.path)
        assertTrue(rows().isEmpty())
    }

    @Test fun failedDeleteKeepsTheRow() = runTest {
        val r = repo(); val ch = channel()
        ok("""[{"id":12,"uuid":"abc-uuid"}]"""); ok("""{"id":44}""")
        r.schedule(ch, "News 24", prog(now + 60 * MIN, now + 90 * MIN))
        code(500)
        r.delete(rows().single().id) { error("no file to delete here") }
        assertEquals(1, rows().size)
        assertEquals(com.matflixtv.app.R.string.dis_unreachable, (r.prompt.value as Prompt.Notice).res)
    }

    @Test fun seriesPickMakesServerRule() = runTest {
        val r = repo(); val ch = channel()
        val rules = RecordRules(db, r, recordingOn = { true }, airings = { emptyList() }, programmes = { _, _, _ -> emptyList() }, nameOf = { it.name })
        ok("""[{"id":12,"uuid":"abc-uuid","tvg_id":"t1"}]"""); ok("{}"); ok("{}"); ok("[]") // the last: the sync after the rule
        rules.save(RecordRuleEntity(providerId = ch.providerId, text = "Match", keyword = false, channelId = ch.id, anyChannel = false))
        server.takeRequest()
        val rule = server.takeRequest()
        assertEquals("/api/channels/series-rules/", rule.path)
        assertTrue(rule.body.readUtf8().contains("\"tvg_id\":\"t1\"")) // the server's guide id, not the M3U's
        assertEquals("/api/channels/series-rules/evaluate/", server.takeRequest().path)
        assertTrue(db.recordRuleDao().all().single().server)
        assertTrue(rows().isEmpty() && armed.isEmpty())
    }

    // ---- Mirror sync (Task 5) ----
    private fun rec(id: Int, channel: Int, status: String?, start: Long = now + 60 * MIN) =
        """{"id":$id,"channel":$channel,"start_time":"${java.time.Instant.ofEpochMilli(start)}","end_time":"${java.time.Instant.ofEpochMilli(start + 30 * MIN)}",
            "custom_properties":{${status?.let { "\"status\":\"$it\"," } ?: ""}"program":{"title":"Match","description":"Final"}}}"""
    private suspend fun provider() = db.providerDao().all().single()

    @Test fun statusMapping() {
        val t = 1000L
        assertEquals(RecStatus.SCHEDULED to null, serverStatus(null, t + 1, t))
        assertEquals(RecStatus.SCHEDULED to null, serverStatus("scheduled", t + 1, t))
        assertEquals(RecStatus.RECORDING to null, serverStatus("recording", t + 1, t))
        assertEquals(RecStatus.DONE to null, serverStatus("completed", t - 1, t))
        assertEquals(RecStatus.STOPPED to com.matflixtv.app.R.string.dis_stopped_server, serverStatus("interrupted", t - 1, t))
        assertEquals(RecStatus.FAILED to com.matflixtv.app.R.string.dis_failed_server, serverStatus("error", t - 1, t))
        assertEquals(RecStatus.SKIPPED to null, serverStatus("skipped", t + 1, t))
        assertEquals(RecStatus.STOPPED to null, serverStatus("stopped", t - 1, t))
        assertEquals(RecStatus.FAILED to com.matflixtv.app.R.string.dis_failed_server, serverStatus("failed", t - 1, t))
        assertNull(serverStatus("cancelled", t + 1, t))
    }

    @Test fun syncAddsServerMadeRecordings() = runTest {
        channel()
        ok("[${rec(7, 99, "completed", now - 120 * MIN)}]"); ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        recorder.sync(provider())
        val row = rows().single()
        assertEquals(7, row.serverId); assertNull(row.channelId); assertEquals(RecStatus.DONE, row.status)
        assertEquals("Match", row.title); assertEquals("$base/api/channels/recordings/7/file/", row.location)
    }

    @Test fun syncMatchesItsChannel() = runTest {
        val ch = channel()
        ok("[${rec(7, 12, "scheduled")}]"); ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        recorder.sync(provider())
        rows().single().let { assertEquals(ch.id, it.channelId); assertEquals("News 24", it.channelName); assertEquals(it.scheduledStart, it.programmeStart) }
    }

    @Test fun syncUpdatesStatus() = runTest {
        channel()
        ok("[${rec(7, 12, "scheduled")}]"); ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        recorder.sync(provider())
        ok("[${rec(7, 12, "recording")}]")
        recorder.sync(provider())
        assertEquals(RecStatus.RECORDING, rows().single().status)
    }

    @Test fun goneRecordingIsMarked() = runTest {
        channel()
        ok("[${rec(7, 12, "completed", now - 120 * MIN)}]"); ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        recorder.sync(provider())
        ok("[]")
        recorder.sync(provider())
        rows().single().let {
            assertEquals(RecStatus.STOPPED, it.status); assertNull(it.location)
            assertEquals("That recording is no longer on the server", it.statusReason)
        }
    }

    @Test fun unreachableServerKeepsMirrors() = runTest {
        channel()
        ok("[${rec(7, 12, "scheduled")}]"); ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        recorder.sync(provider())
        val before = rows()
        server.shutdown()
        recorder.sync(provider())
        assertEquals(before, rows())
    }

    @Test fun removingTheKeyDropsMirrors() = runTest {
        channel()
        ok("[${rec(7, 12, "scheduled")}]"); ok("""[{"id":12,"uuid":"abc-uuid"}]""")
        recorder.sync(provider())
        val p = provider().copy(password = null)
        db.providerDao().update(p)
        val calls = server.requestCount
        recorder.sync(p)
        assertTrue(rows().isEmpty()); assertEquals(calls, server.requestCount)
    }

    @Test fun stopKeepsThePartOnTheServer() = runTest {
        val r = repo(); val ch = channel()
        ok("""[{"id":12,"uuid":"abc-uuid"}]"""); ok("""{"id":44}""")
        r.recordNow(ch, "News 24", prog(now - 10 * MIN, now + 20 * MIN))
        ok("{}")
        r.stopOnServer(rows().single())
        server.takeRequest(); server.takeRequest()
        val stop = server.takeRequest()
        assertEquals("POST", stop.method); assertEquals("/api/channels/recordings/44/stop/", stop.path)
        rows().single().let { assertEquals(RecStatus.STOPPED, it.status); assertEquals(44, it.serverId) }
    }
}
