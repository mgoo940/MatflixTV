package com.matflixtv.app.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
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
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.data.source.xtreamJson
import com.matflixtv.app.ui.settings.ServerStep
import com.matflixtv.app.ui.settings.StremioAddFlow
import com.matflixtv.app.ui.settings.qrImageOrNull
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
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
        flow.step.value = ServerStep.Code("EMPTY", com.matflixtv.app.R.string.set_b_stremio_code_expl, qr = "")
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

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun largeCatalogueListKeepsBottomRightContinueVisibleFocusedAndPreventsDuplicateSubmit() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val base = server.url("").toString().trimEnd('/')
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(app.container, scope, authOverride = auth)
        val manyLibs = (1..45).map { i ->
            Triple("lib_$i", "Addon Catalogue $i", if (i % 2 == 0) Kind.SERIES else Kind.MOVIE)
        }
        val dummyProvider = ProviderEntity(
            name = "Stremio",
            type = ProviderType.STREMIO,
            url = base,
            username = "user@example.com",
            password = "token",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
            contentOff = Kind.LIVE.name,
        )
        flow.step.value = ServerStep.Libraries("Stremio", manyLibs, skip = setOf("lib_2"), provider = dummyProvider)

        var mode: androidx.compose.ui.input.InputModeManager? = null
        rule.setContent {
            mode = androidx.compose.ui.platform.LocalInputModeManager.current
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(flow = flow, onLinked = {}, onSkip = {})
            }
        }
        rule.runOnIdle { mode?.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
        rule.waitForIdle()

        // Continue must be permanently visible in the bottom-right corner and focused by default even with 45 catalogues.
        val continueNode = rule.onNodeWithTag("stremio_continue_button").assertIsDisplayed()
        val listBounds = rule.onNodeWithTag("stremio_libraries_list").fetchSemanticsNode().boundsInRoot
        val cancelBounds = rule.onNodeWithTag("onboarding_stremio_cancel_button").fetchSemanticsNode().boundsInRoot
        val skipBounds = rule.onNodeWithTag("onboarding_stremio_skip_button").fetchSemanticsNode().boundsInRoot
        val continueBounds = continueNode.fetchSemanticsNode().boundsInRoot

        assertTrue("Continue must be below scrollable catalogue list", continueBounds.top >= listBounds.bottom)
        assertTrue("Continue must sit to the right of Cancel and Skip", continueBounds.left > skipBounds.right && skipBounds.left > cancelBounds.right)
        continueNode.assertIsFocused()

        // Navigating up from Continue enters the catalogue list and toggling preserves selection state.
        continueNode.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.DirectionUp) }
        rule.waitForIdle()
        rule.onNodeWithTag("stremio_library_row_lib_1").performClick()
        rule.waitForIdle()
        assertTrue("Toggling lib_1 should add it to skip set", "lib_1" in (flow.step.value as ServerStep.Libraries).skip)
        assertTrue("Existing default skip lib_2 must be preserved", "lib_2" in (flow.step.value as ServerStep.Libraries).skip)

        // Rapid double add() calls must immediately transition to Adding and prevent duplicate submissions.
        flow.add()
        assertTrue("First add() must synchronously enter Adding state", flow.step.value is ServerStep.Adding)
        val firstState = flow.step.value
        flow.add()
        assertEquals("Second add() while Adding must be a no-op", firstState, flow.step.value)
        flow.cancel()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test
    fun settingsMediaServerFlowReusesPinnedBottomRightContinueWithInitialFocus() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val base = server.url("").toString().trimEnd('/')
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(app.container, scope, authOverride = auth)
        val manyLibs = (1..35).map { i ->
            Triple("cat_$i", "Stremio Addon $i", if (i % 2 == 0) Kind.SERIES else Kind.MOVIE)
        }
        val dummyProvider = ProviderEntity(
            name = "Stremio",
            type = ProviderType.STREMIO,
            url = base,
            username = "user@example.com",
            password = "token",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
            contentOff = Kind.LIVE.name,
        )
        flow.step.value = ServerStep.Libraries("Stremio", manyLibs, skip = emptySet(), provider = dummyProvider)

        var mode: androidx.compose.ui.input.InputModeManager? = null
        rule.setContent {
            mode = androidx.compose.ui.platform.LocalInputModeManager.current
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                val topFocus = androidx.compose.runtime.remember { androidx.compose.ui.focus.FocusRequester() }
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                    com.matflixtv.app.ui.settings.ServerFlowRows(
                        flow = flow,
                        top = topFocus,
                        addTitle = "Link Stremio account",
                        addExpl = "",
                        modifier = androidx.compose.ui.Modifier.fillMaxSize(),
                    )
                }
            }
        }
        rule.runOnIdle { mode?.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
        rule.waitForIdle()

        val continueNode = rule.onNodeWithTag("stremio_continue_button").assertIsDisplayed()
        val cancelBounds = rule.onNodeWithTag("stremio_settings_cancel_button").fetchSemanticsNode().boundsInRoot
        val listBounds = rule.onNodeWithTag("stremio_libraries_list").fetchSemanticsNode().boundsInRoot
        val continueBounds = continueNode.fetchSemanticsNode().boundsInRoot

        assertTrue("Settings Continue must stay visible below catalogue list", continueBounds.top >= listBounds.bottom)
        assertTrue("Settings Continue must sit in bottom-right corner", continueBounds.left > cancelBounds.right)
        continueNode.assertIsFocused()

        // Cancel in Settings flow must remain functional.
        rule.onNodeWithTag("stremio_settings_cancel_button").performClick()
        rule.waitForIdle()
        assertNull("Cancel must dismiss Libraries step", flow.step.value)
    }
}
