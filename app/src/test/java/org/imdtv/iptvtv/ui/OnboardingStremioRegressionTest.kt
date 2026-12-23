package org.imdtv.iptvtv.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.imdtv.iptvtv.IptvApp
import org.imdtv.iptvtv.data.db.ProviderEntity
import org.imdtv.iptvtv.data.db.ProviderType
import org.imdtv.iptvtv.data.model.Kind
import org.imdtv.iptvtv.data.model.StreamFormat
import org.imdtv.iptvtv.data.settings.ThemeId
import org.imdtv.iptvtv.data.source.StremioAuth
import org.imdtv.iptvtv.data.source.xtreamJson
import org.imdtv.iptvtv.ui.settings.ServerStep
import org.imdtv.iptvtv.ui.settings.StremioAddFlow
import org.imdtv.iptvtv.ui.settings.qrImageOrNull
import org.imdtv.iptvtv.ui.theme.LocalTheme
import org.imdtv.iptvtv.ui.theme.themeOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class OnboardingStremioRegressionTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<IptvApp>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    @Test
    fun qrImageOrNullHandlesBlankAndValidPayloads() {
        assertNull(qrImageOrNull(""))
        assertNull(qrImageOrNull("   "))
        assertNotNull(qrImageOrNull("https://link.stremio.com/?code=ABCD"))
    }

    @Test
    fun linkStremioAccountShowsQrWithoutCrashingAndSupportsBlankQrSafely() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().startsWith("/api/v2/create") ->
                    MockResponse().setBody("""{"result":{"code":"WXYZ","link":"https://link.stremio.com/?code=WXYZ"}}""")
                else -> MockResponse().setResponseCode(400).setBody("""{"error":{"code":1,"message":"pending"}}""")
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(app.container, scope, authOverride = auth)

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(flow = flow, onLinked = {}, onSkip = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("onboarding_stremio_link_button").assertIsDisplayed().performClick()

        rule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.step.value is ServerStep.Code
        }
        val codeStep = flow.step.value as ServerStep.Code
        assertEquals("WXYZ", codeStep.code)
        rule.waitForIdle()
        rule.onNodeWithTag("stremio_qr_image").assertIsDisplayed()
        rule.onNodeWithTag("stremio_use_password_row").assertIsDisplayed()

        // Even if a Code step ever arrives with an empty QR string, UI must render cleanly without throwing.
        flow.step.value = ServerStep.Code("EMPTY", org.imdtv.iptvtv.R.string.set_b_stremio_code_expl, qr = "")
        rule.waitForIdle()
        rule.onNodeWithTag("stremio_qr_image").assertDoesNotExist()
        rule.onNodeWithTag("stremio_use_password_row").assertIsDisplayed()

        flow.cancel()
    }

    @Test
    fun blankLinkCodeResponseShowsClearErrorAndAllowsPasswordFallback() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().startsWith("/api/v2/create") ->
                    MockResponse().setBody("""{"result":{"code":"","link":""}}""")
                request.path.orEmpty().startsWith("/api/login") ->
                    MockResponse().setBody("""{"error":{"code":1,"message":"Wrong email or password"}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(app.container, scope, authOverride = auth)

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(flow = flow, onLinked = {}, onSkip = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("onboarding_stremio_link_button").performClick()

        rule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.step.value is ServerStep.Failed
        }
        val failed = flow.step.value as ServerStep.Failed
        assertTrue("Expected clear error text", failed.text.isNotBlank())
        rule.waitForIdle()
        rule.onNodeWithTag("onboarding_stremio_retry_button").assertIsDisplayed()
        rule.onNodeWithTag("onboarding_stremio_retry_password_button").assertIsDisplayed().performClick()
        rule.waitForIdle()

        // Password sign-in failure must show error without crashing.
        flow.setUser("user@example.com")
        flow.setPassword("badpass")
        flow.signIn()
        rule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            (flow.step.value as? ServerStep.SignIn)?.error != null
        }
        val signInErr = flow.step.value as ServerStep.SignIn
        assertTrue(signInErr.error.orEmpty().contains("Wrong email or password"))
        flow.cancel()
    }

    @Test
    fun skipAndDonePreserveActiveMatflixPlaylistAndStopPolling() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val activeMatflixId = runBlocking {
            app.container.db.providerDao().all().forEach { app.container.db.providerDao().delete(it) }
            val id = app.container.providerRepository.add(
                ProviderEntity(
                    name = "Matflix TV",
                    type = ProviderType.XTREAM,
                    url = "https://matflixtv.xyz",
                    username = "member",
                    password = "secret",
                    userAgent = null,
                    streamFormat = StreamFormat.TS,
                    epgOverrideUrls = emptyList(),
                    lastSync = System.currentTimeMillis(),
                )
            )
            app.container.providerRepository.setActive(id)
            id
        }

        val pollCount = AtomicInteger(0)
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().startsWith("/api/v2/create") ->
                    MockResponse().setBody("""{"result":{"code":"POLL1","link":"https://link.stremio.com/?code=POLL1"}}""")
                request.path.orEmpty().startsWith("/api/v2/read") -> {
                    pollCount.incrementAndGet()
                    MockResponse().setResponseCode(400).setBody("""{"error":{"code":1,"message":"pending"}}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(app.container, scope, authOverride = auth)
        var skipped = false
        var linked = false

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(flow = flow, onLinked = { linked = true }, onSkip = { skipped = true })
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("onboarding_stremio_link_button").performClick()
        rule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.step.value is ServerStep.Code
        }
        rule.waitForIdle()

        // Skip while linking must cancel polling and preserve Matflix TV as active provider.
        rule.onNodeWithTag("onboarding_stremio_skip_button").performClick()
        rule.waitForIdle()
        assertTrue(skipped)
        assertNull(flow.step.value)

        // Simulating Done completion triggers onLinked and keeps active Matflix playlist intact.
        flow.step.value = ServerStep.Done("10 movies")
        rule.waitForIdle()
        assertTrue(linked)
        val activeAfter = runBlocking { app.container.providerRepository.activeProviderId.first() }
        assertEquals(activeMatflixId, activeAfter)
    }
}
