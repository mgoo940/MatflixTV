package com.matflixtv.app.data.source

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
class DispatcharrApiTest {
    private val server = MockWebServer()
    private lateinit var api: DispatcharrApi

    @Before fun setUp() {
        server.start()
        api = DispatcharrApi(server.url("/").toString().trimEnd('/'), "k1", OkHttpClient(), Json { ignoreUnknownKeys = true })
    }
    @After fun tearDown() = server.shutdown()

    private fun ok(body: String) = server.enqueue(MockResponse().setBody(body).setHeader("Content-Type", "application/json"))

    @Test fun everyCallSendsTheKeyHeader() = runTest {
        ok("""[{"id":12,"uuid":"abc"}]"""); ok("[]"); ok("""{"id":44}"""); server.enqueue(MockResponse().setResponseCode(204))
        api.channelIds(); api.recordings(); api.record(12, 0, 60_000); api.delete(44)
        repeat(4) {
            val r = server.takeRequest()
            assertEquals("k1", r.getHeader("X-API-Key"))
            assertFalse(r.path!!.contains("k1"))
        }
    }

    @Test fun checkMaps401And403() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(DispatcharrAccess.KEY_REFUSED, api.check())
        ok("""{"id":1}"""); server.enqueue(MockResponse().setResponseCode(403))
        assertEquals(DispatcharrAccess.NO_RECORDINGS, api.check())
        ok("""{"id":1}"""); ok("[]")
        assertEquals(DispatcharrAccess.OK, api.check())
        server.shutdown()
        assertEquals(DispatcharrAccess.UNREACHABLE, api.check())
    }

    @Test fun channelIdsReadsPagedOrPlainLists() = runTest {
        ok("""{"count":2,"results":[{"id":12,"uuid":"abc","tvg_id":"t1"},{"id":13,"uuid":"def","tvg_id":null}]}""")
        assertEquals(mapOf("abc" to DispatcharrChannel(12, "t1"), "def" to DispatcharrChannel(13, null)), api.channelIds())
    }

    @Test fun recordSendsUtcTimes() = runTest {
        ok("""{"id":44}""")
        assertEquals(44, api.record(12, 1797883200000, 1797886800000))
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/api/channels/recordings/", r.path)
        val body = r.body.readUtf8()
        assertTrue(body, body.contains("\"start_time\":\"2026-12-21T20:00:00Z\""))
        assertTrue(body, body.contains("\"end_time\":\"2026-12-21T21:00:00Z\""))
        assertTrue(body, body.contains("\"channel\":12"))
    }

    @Test fun recordingsReadsStatusAndProgramme() = runTest {
        ok("""[{"id":5,"channel":12,"start_time":"2026-12-21T20:00:00Z","end_time":"2026-12-21T21:00:00+00:00",
              "custom_properties":{"status":"interrupted","program":{"title":"Match","description":"Final"}}}]""")
        val r = api.recordings().single()
        assertEquals(5, r.id); assertEquals(12, r.channelId)
        assertEquals(1797883200000, r.start); assertEquals(1797886800000, r.end)
        assertEquals("interrupted", r.status); assertEquals("Match", r.title); assertEquals("Final", r.description)
    }

    @Test fun seriesRuleThenEvaluate() = runTest {
        ok("{}"); ok("{}")
        api.seriesRule("news.uk", "Match", 12)
        val a = server.takeRequest(); val b = server.takeRequest()
        assertEquals("/api/channels/series-rules/", a.path)
        val body = a.body.readUtf8()
        assertTrue(body, body.contains("\"title_mode\":\"exact\"") && body.contains("\"mode\":\"all\"") && body.contains("\"tvg_id\":\"news.uk\""))
        assertEquals("/api/channels/series-rules/evaluate/", b.path)
    }

    @Test fun removeSeriesRuleSendsTheRuleInTheQuery() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        api.removeSeriesRule("news.uk", "Match & more")
        val r = server.takeRequest()
        assertEquals("DELETE", r.method)
        assertEquals("/api/channels/series-rules/?tvg_id=news.uk&title=Match%20%26%20more", r.path)
    }

    @Test fun keyNeverLogged() = runTest {
        ShadowLog.clear()
        ok("[]"); server.enqueue(MockResponse().setResponseCode(500))
        api.recordings()
        runCatching { api.delete(9) }
        val logs = ShadowLog.getLogs()
        assertTrue(logs.isNotEmpty())
        assertFalse(logs.any { "k1" in it.msg })
    }
}
