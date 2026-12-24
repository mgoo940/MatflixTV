package com.matflixtv.app.data.source

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.ui.XtreamServerResolution
import com.matflixtv.app.ui.resolveMatflixXtreamServerUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class MatflixServerRedundancyTest {
    private val server = MockWebServer()
    private val json = xtreamJson()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun sourceWithClient(base: String, client: OkHttpClient = OkHttpClient()) =
        XtreamSource(base, "matflixUser99", "TopSecretPass!1", StreamFormat.TS, client, json, userAgent = null)

    private fun failingClient(error: IOException): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { throw error }
            .build()

    @Test
    fun transportFailuresClassifyAsConnectionFailuresNotAuth() = runTest {
        val cases = listOf(
            UnknownHostException("Unable to resolve host matflixtv.xyz"),
            SocketTimeoutException("connect timed out"),
            ConnectException("Connection refused"),
        )
        for (err in cases) {
            val src = sourceWithClient("https://matflixtv.xyz", failingClient(err))
            val thrown = runCatching { src.liveCategories() }.exceptionOrNull()
            assertTrue("Expected XtreamConnectionException for $err, got $thrown", thrown is XtreamConnectionException)
            assertFalse("Must not classify transport error as XtreamAuthException", thrown is XtreamAuthException)
            assertTrue(isXtreamConnectionFailure(thrown!!))
        }
    }

    @Test
    fun http502_503_504ClassifyAsConnectionFailures() = runTest {
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        for (code in listOf(502, 503, 504)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("Gateway unavailable"))
            val thrown = runCatching { sourceWithClient(base).liveCategories() }.exceptionOrNull()
            assertTrue("Expected XtreamConnectionException for HTTP $code, got $thrown", thrown is XtreamConnectionException)
            assertEquals(code, (thrown as XtreamConnectionException).httpCode)
            assertTrue(isXtreamConnectionFailure(thrown))
        }
    }

    @Test
    fun invalidOrUnexpectedServerResponsesClassifyAsConnectionFailures() = runTest {
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val unexpectedBodies = listOf(
            "<html><body>Maintenance page</body></html>",
            "not valid json {{{",
            "",
            "{}",
            """{"status":"maintenance","message":"Back soon"}""",
            "[]",
        )
        for (body in unexpectedBodies) {
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            val thrown = runCatching { sourceWithClient(base).liveCategories() }.exceptionOrNull()
            assertTrue("Expected XtreamConnectionException for body='$body', got $thrown", thrown is XtreamConnectionException)
            assertFalse("Unexpected response must not be treated as wrong credentials", thrown is XtreamAuthException)
            assertTrue(isXtreamConnectionFailure(thrown!!))
        }
    }

    @Test
    fun http401And403InspectResponseContentBeforeAssumingAuthFailure() = runTest {
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val connectionCases = listOf(
            403 to MockResponse().setResponseCode(403).setHeader("Content-Type", "text/html").setBody("<!DOCTYPE html><title>Attention Required! | Cloudflare</title>"),
            403 to MockResponse().setResponseCode(403).setBody(""),
            403 to MockResponse().setResponseCode(403).setBody("403 Forbidden - nginx/1.24"),
            401 to MockResponse().setResponseCode(401).setHeader("Content-Type", "text/html").setBody("<html><body>401 Authorization Required</body></html>"),
            401 to MockResponse().setResponseCode(401).setBody(""),
        )
        for ((code, resp) in connectionCases) {
            ShadowLog.clear()
            server.enqueue(resp)
            val thrown = runCatching { sourceWithClient(base).liveCategories() }.exceptionOrNull()
            assertTrue("HTTP $code non-auth response should be XtreamConnectionException, got $thrown", thrown is XtreamConnectionException)
            assertTrue(isXtreamConnectionFailure(thrown!!))
            val logs = ShadowLog.getLogsForTag("Xtream").joinToString("\n") { it.msg }
            assertFalse("Username must never appear in logs", "matflixUser99" in logs)
            assertFalse("Password must never appear in logs", "TopSecretPass!1" in logs)
        }
        val authCases = listOf(
            MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json").setBody("""{"user_info":{"auth":0,"message":"Invalid credentials"}}"""),
            MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json").setBody("""{"error":"Invalid username or password"}"""),
            MockResponse().setResponseCode(403).setBody("Account expired"),
            MockResponse().setResponseCode(200).setBody("""{"user_info":{"auth":0,"status":"Expired"}}"""),
        )
        for (resp in authCases) {
            server.enqueue(resp)
            val thrown = runCatching { sourceWithClient(base).liveCategories() }.exceptionOrNull()
            assertTrue("Explicit auth rejection should throw XtreamAuthException, got $thrown", thrown is XtreamAuthException)
            assertFalse(isXtreamConnectionFailure(thrown!!))
        }
    }

    @Test
    fun alternativeServerUrlValidationRequiresSafeHttpsAddress() {
        assertEquals("https://backup.matflixtv.xyz", MatflixConfig.validateAlternativeServerUrl("  https://backup.matflixtv.xyz/  "))
        assertEquals("https://alt.matflixtv.xyz:8443", MatflixConfig.validateAlternativeServerUrl("https://alt.matflixtv.xyz:8443/"))
        assertNull(MatflixConfig.validateAlternativeServerUrl("http://backup.matflixtv.xyz"))
        assertNull(MatflixConfig.validateAlternativeServerUrl("https://user:pass@backup.matflixtv.xyz"))
        assertNull(MatflixConfig.validateAlternativeServerUrl("https://backup.matflixtv.xyz?foo=bar"))
        assertNull(MatflixConfig.validateAlternativeServerUrl("https://localhost"))
        assertNull(MatflixConfig.validateAlternativeServerUrl("https://127.0.0.1"))
        assertNull(MatflixConfig.validateAlternativeServerUrl("not a url"))
        assertNull(MatflixConfig.validateAlternativeServerUrl(""))
    }

    @Test
    fun serverResolutionRequiresConfirmationForNewAltServerAndPreservesSavedAltServerOnEdit() {
        assertEquals(
            XtreamServerResolution.Valid(MatflixConfig.XTREAM_SERVER_URL),
            resolveMatflixXtreamServerUrl(editing = null, requestedUrl = MatflixConfig.XTREAM_SERVER_URL, alternativeServerConfirmed = false),
        )
        assertEquals(
            XtreamServerResolution.ConfirmationRequired,
            resolveMatflixXtreamServerUrl(editing = null, requestedUrl = "https://backup.matflixtv.xyz", alternativeServerConfirmed = false),
        )
        assertEquals(
            XtreamServerResolution.InvalidHttpsUrl,
            resolveMatflixXtreamServerUrl(editing = null, requestedUrl = "http://backup.matflixtv.xyz", alternativeServerConfirmed = true),
        )
        assertEquals(
            XtreamServerResolution.Valid("https://backup.matflixtv.xyz"),
            resolveMatflixXtreamServerUrl(editing = null, requestedUrl = "https://backup.matflixtv.xyz/", alternativeServerConfirmed = true),
        )
        val existing = ProviderEntity(
            id = 42L,
            name = MatflixConfig.XTREAM_PLAYLIST_NAME,
            type = ProviderType.XTREAM,
            url = "https://backup.matflixtv.xyz",
            username = "u",
            password = "p",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
        )
        assertEquals(
            XtreamServerResolution.Valid("https://backup.matflixtv.xyz"),
            resolveMatflixXtreamServerUrl(editing = existing, requestedUrl = MatflixConfig.XTREAM_SERVER_URL, alternativeServerConfirmed = false),
        )
    }

    @Test
    fun savedAlternativeServerIsUsedForEpgAndStreamUrls() {
        val altBase = "https://backup.matflixtv.xyz"
        val src = XtreamSource(altBase, "user1", "pass1", StreamFormat.TS, OkHttpClient(), json, userAgent = null)
        assertEquals(
            listOf("$altBase/xmltv.php?username=%7Eiptvu%7E&password=%7Eiptvp%7E"),
            src.epgUrls(),
        )
    }
}
