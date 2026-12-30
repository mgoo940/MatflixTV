package com.matflixtv.app.data.source

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.CatalogueSync
import com.matflixtv.app.data.security.Secrets
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.FormState
import com.matflixtv.app.ui.OnboardingStage
import com.matflixtv.app.ui.OnboardingStremioScreen
import com.matflixtv.app.ui.PHONE_AUTO_LINK_STREMIO_KEY
import com.matflixtv.app.ui.SetupPage
import com.matflixtv.app.ui.parseExplicitPhoneConsent
import com.matflixtv.app.ui.resolveOnboardingStage
import com.matflixtv.app.ui.resolvePhoneOnboardingConsent
import com.matflixtv.app.ui.settings.ServerFlowRows
import com.matflixtv.app.ui.settings.ServerStep
import com.matflixtv.app.ui.settings.StremioAddFlow
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class StremioQrAndHardeningRegressionTest {

    private val composeRule = createComposeRule()
    private val tempFolder = TemporaryFolder()

    @get:Rule
    val chain: RuleChain = RuleChain
        .outerRule(tempFolder)
        .around(object : ExternalResource() {
            override fun before() {
                val app = ApplicationProvider.getApplicationContext<IptvApp>()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app, ComponentActivity::class.java),
                )
            }
        })
        .around(composeRule)

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { db.close() }
        runCatching { server.shutdown() }
    }

    private fun newDataStore(name: String) = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { File(tempFolder.root, "$name.preferences_pb") },
    )

    private fun xtreamProvider(
        username: String,
        password: String,
        url: String = "https://panel.example.com",
    ) = ProviderEntity(
        name = "Matflix TV",
        type = ProviderType.XTREAM,
        url = url,
        username = username,
        password = password,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
    )

    private fun stremioProvider(
        username: String,
        password: String,
        skipLibraries: String = "",
    ) = ProviderEntity(
        name = "Stremio",
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = username,
        password = password,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        skipLibraries = skipLibraries,
        contentOff = Kind.LIVE.name,
    )

    // 1. Phone QR consent parsing: explicit "1"/"0", never inferred when missing, works on Welcome & Manual pages
    @Test
    fun phoneConsentParsingRequiresExplicitParameterAndWorksOnBothWelcomeAndManualPages() {
        assertTrue(parseExplicitPhoneConsent("1"))
        assertTrue(parseExplicitPhoneConsent(" 1 "))
        assertTrue(parseExplicitPhoneConsent("true"))
        assertFalse(parseExplicitPhoneConsent("0"))
        assertFalse(parseExplicitPhoneConsent("false"))
        assertFalse(parseExplicitPhoneConsent(null))
        assertFalse(parseExplicitPhoneConsent(""))
        assertFalse(parseExplicitPhoneConsent("yes"))
        assertFalse(parseExplicitPhoneConsent("on"))

        // Works for first-run submissions regardless of Welcome vs Manual setup page.
        assertTrue(
            resolvePhoneOnboardingConsent(
                firstRun = true,
                submittedForm = mapOf("user" to "billy", "pass" to "pw", PHONE_AUTO_LINK_STREMIO_KEY to "1"),
            ),
        )
        assertFalse(
            resolvePhoneOnboardingConsent(
                firstRun = true,
                submittedForm = mapOf("user" to "billy", "pass" to "pw", PHONE_AUTO_LINK_STREMIO_KEY to "0"),
            ),
        )
        assertFalse(
            "Missing checkbox parameter must never infer consent",
            resolvePhoneOnboardingConsent(
                firstRun = true,
                submittedForm = mapOf("user" to "billy", "pass" to "pw"),
            ),
        )
        assertFalse(
            "Non-first-run submissions must not trigger initial onboarding auto-link",
            resolvePhoneOnboardingConsent(
                firstRun = false,
                submittedForm = mapOf("user" to "billy", "pass" to "pw", PHONE_AUTO_LINK_STREMIO_KEY to "1"),
            ),
        )

        // Onboarding stage progression preserves consent & playlist ID from Welcome/Form -> Loading -> Countries -> Favourites -> Stremio.
        val initialWelcome = FormState(busy = true, providerId = 12L, stremioAutoLinkConsent = true)
        assertEquals(OnboardingStage.LOADING, resolveOnboardingStage(true, SetupPage.WELCOME, initialWelcome))
        val atCountries = initialWelcome.copy(busy = false, countries = emptyList())
        assertEquals(OnboardingStage.COUNTRIES, resolveOnboardingStage(true, SetupPage.WELCOME, atCountries))
        assertTrue(atCountries.stremioAutoLinkConsent)
        assertEquals(12L, atCountries.providerId)
        val atFavourites = atCountries.copy(countries = null, popular = emptyList())
        assertEquals(OnboardingStage.FAVOURITES, resolveOnboardingStage(true, SetupPage.WELCOME, atFavourites))
        assertTrue(atFavourites.stremioAutoLinkConsent)
        val atStremio = atFavourites.copy(popular = null, stremioOffer = true)
        assertEquals(OnboardingStage.STREMIO, resolveOnboardingStage(true, SetupPage.WELCOME, atStremio))
        assertTrue(atStremio.stremioAutoLinkConsent)
        assertEquals(12L, atStremio.providerId)
    }

    // 2. Manual Email/Password & Manual QR new Stremio linking auto-enables ALL catalogues (including previously default-skipped),
    //    skips ServerStep.Libraries, shows unified AutoConnected confirmation, and Next completes cleanly in both Onboarding & Settings.
    @Test
    fun manualEmailAndQrLinkingAutoEnableAllCataloguesSkipCheckboxScreenAndShowUnifiedConfirmation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val base = server.url("").toString().trimEnd('/')
        val multiCatalogAddons = """
            {
              "result": {
                "addons": [
                  {
                    "transportUrl": "$base/addon-all/manifest.json",
                    "manifest": {
                      "id": "com.test.all",
                      "name": "All Catalogues",
                      "version": "1.0.0",
                      "types": ["movie", "series"],
                      "resources": ["catalog", "meta", "stream"],
                      "catalogs": [
                        {"type": "movie", "id": "popular", "name": "Popular Movies"},
                        {"type": "movie", "id": "adult_cat", "name": "Adult Late Night"},
                        {"type": "series", "id": "top_series", "name": "Top Series"}
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/api/login") ->
                        MockResponse().setBody("""{"result":{"authKey":"manual_pw_key_1"}}""")
                    path.endsWith("/api/getUser") ->
                        MockResponse().setBody("""{"result":{"user":{"email":"manual@example.com"}}}""")
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody(multiCatalogAddons)
                    path.endsWith("/addon-all/catalog/movie/popular.json") ->
                        MockResponse().setBody("""{"metas":[{"id":"tt1001","type":"movie","name":"Popular Film"}]}""")
                    path.endsWith("/addon-all/catalog/movie/adult_cat.json") ->
                        MockResponse().setBody("""{"metas":[{"id":"tt1002","type":"movie","name":"Late Night Film"}]}""")
                    path.endsWith("/addon-all/catalog/series/top_series.json") ->
                        MockResponse().setBody("""{"metas":[{"id":"tt2001","type":"series","name":"Great Show"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        var linkedCallbackFired = false

        // Manual Email/Password link during onboarding
        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(
                    flow = flow,
                    onLinked = { linkedCallbackFired = true },
                    onSkip = {},
                )
            }
        }
        flow.usePassword()
        composeRule.waitUntil(5_000) { flow.step.value is ServerStep.SignIn }
        flow.setUser("manual@example.com")
        flow.setPassword("secret-pass")
        flow.signIn()

        composeRule.waitUntil(8_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.step.value is ServerStep.AutoConnected
        }
        composeRule.waitForIdle()

        val stremioRow = container.db.providerDao().all().single { it.type == ProviderType.STREMIO }
        assertEquals("New manual Stremio account must enable ALL catalogues", "", stremioRow.skipLibraries)
        assertEquals("Both popular and previously default-skipped movie catalogues must import", 2, container.db.movieDao().countForProvider(stremioRow.id))
        assertEquals("Series catalogue must import", 1, container.db.seriesDao().countForProvider(stremioRow.id))
        composeRule.onNodeWithTag("onboarding_stremio_auto_connected").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_next_button").assertIsDisplayed().assertIsFocused().performClick()
        composeRule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            linkedCallbackFired
        }
        assertFalse(flow.step.value is ServerStep.Libraries)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
        container.stremioSession.clearAccountData(stremioRow.id)
    }

    // 2b. Manual QR linking in Settings auto-enables ALL catalogues, skips Libraries, and Next returns cleanly to Settings
    @Test
    fun manualQrLinkingInSettingsAutoEnablesAllCataloguesAndNextReturnsToSettings() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val base = server.url("").toString().trimEnd('/')
        val multiCatalogAddons = """
            {
              "result": {
                "addons": [
                  {
                    "transportUrl": "$base/addon-all/manifest.json",
                    "manifest": {
                      "id": "com.test.all",
                      "name": "All Catalogues",
                      "version": "1.0.0",
                      "types": ["movie", "series"],
                      "resources": ["catalog", "meta", "stream"],
                      "catalogs": [
                        {"type": "movie", "id": "popular", "name": "Popular Movies"},
                        {"type": "movie", "id": "adult_cat", "name": "Adult Late Night"}
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v2/create") ->
                        MockResponse().setBody("""{"result":{"code":"QR77","link":"https://link.stremio.com/?code=QR77"}}""")
                    path.startsWith("/api/v2/read") ->
                        MockResponse().setBody("""{"result":{"authKey":"manual_qr_key_2"}}""")
                    path.endsWith("/api/getUser") ->
                        MockResponse().setBody("""{"result":{"user":{"email":"qruser@example.com"}}}""")
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody(multiCatalogAddons)
                    path.endsWith("/addon-all/catalog/movie/popular.json") ->
                        MockResponse().setBody("""{"metas":[{"id":"tt1001","type":"movie","name":"Popular Film"}]}""")
                    path.endsWith("/addon-all/catalog/movie/adult_cat.json") ->
                        MockResponse().setBody("""{"metas":[{"id":"tt1002","type":"movie","name":"Late Night Film"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val settingsFlow = StremioAddFlow(container, scope, authOverride = auth)
        settingsFlow.start()
        composeRule.waitUntil(8_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            settingsFlow.step.value is ServerStep.AutoConnected
        }
        val qrProvider = container.db.providerDao().all().single { it.type == ProviderType.STREMIO }
        assertEquals("", qrProvider.skipLibraries)
        assertEquals(2, container.db.movieDao().countForProvider(qrProvider.id))

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                val top = remember { FocusRequester() }
                Box(Modifier.fillMaxSize()) {
                    ServerFlowRows(
                        flow = settingsFlow,
                        top = top,
                        addTitle = "Link Stremio account",
                        addExpl = "",
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("onboarding_stremio_auto_connected").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_next_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertNull("Settings Next must close the linking card and return to Stremio Settings", settingsFlow.step.value)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
        container.stremioSession.clearAccountData(qrProvider.id)
    }

    // 3. Authenticated Stremio account with 0 catalogues still links cleanly without failing
    @Test
    fun stremioAccountWithZeroCataloguesLinksCleanlyAndReachesConfirmation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().endsWith("/api/login") ->
                    MockResponse().setBody("""{"result":{"authKey":"zero_cat_key"}}""")
                request.path.orEmpty().endsWith("/api/getUser") ->
                    MockResponse().setBody("""{"result":{"user":{"email":"empty@example.com"}}}""")
                request.path.orEmpty().endsWith("/api/addonCollectionGet") ->
                    MockResponse().setBody("""{"result":{"addons":[]}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        flow.usePassword()
        composeRule.waitUntil(5_000) { flow.step.value is ServerStep.SignIn }
        flow.setUser("empty@example.com")
        flow.setPassword("secret")
        flow.signIn()

        composeRule.waitUntil(8_000) {
            flow.step.value is ServerStep.AutoConnected
        }
        val row = container.db.providerDao().all().single { it.type == ProviderType.STREMIO }
        assertEquals("", row.skipLibraries)
        assertNull((flow.step.value as ServerStep.AutoConnected).partialNotice)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
        container.stremioSession.clearAccountData(row.id)
    }

    // 4. Existing skipLibraries preferences are preserved during manual reconnect AND automatic recovery
    @Test
    fun existingSkipLibrariesPreferencesSurviveReconnectAndAutoRecovery() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val customSkip = "movie|com.linvo.cinemeta|top"
        val playlistId = container.db.providerDao().insert(xtreamProvider("billy", "pw-keep"))
        val stremioId = container.db.providerDao().insert(
            stremioProvider("billy@matflixstreaming.co.uk", "expired_keep_key", skipLibraries = customSkip),
        )

        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                return when {
                    path.endsWith("/api/login") ->
                        MockResponse().setBody("""{"result":{"authKey":"recovered_keep_key"}}""")
                    path.endsWith("/api/getUser") -> when {
                        body.contains("expired_keep_key") ->
                            MockResponse().setBody("""{"error":{"code":1,"message":"Session does not exist"}}""")
                        else ->
                            MockResponse().setBody("""{"result":{"user":{"email":"billy@matflixstreaming.co.uk"}}}""")
                    }
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody("""{"result":{"addons":[]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val ds = newDataStore("preserve_skip_libs")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.setAutoReconnectHandler(MatflixStremioAutoRecovery(container.db.providerDao(), auth, sm)::recover)
        sm.recordAccountLinked(
            providerId = stremioId,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "expired_keep_key",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw-keep")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        // Automatic session recovery preserves custom skipLibraries.
        val session = sm.captureSession(stremioId, "expired_keep_key")
        val outcome = sm.confirmAndReportError(
            providerId = stremioId,
            providerName = "Stremio",
            authKey = "expired_keep_key",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = session.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(StremioAuthConfirmOutcome.AUTO_RECONNECTED, outcome)
        assertEquals(customSkip, container.db.providerDao().get(stremioId)?.skipLibraries)

        // Manual reconnect via StremioAddFlow also preserves custom skipLibraries.
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        flow.startReconnect(stremioId)
        flow.usePassword()
        composeRule.waitUntil(5_000) { flow.step.value is ServerStep.SignIn }
        flow.setUser("billy@matflixstreaming.co.uk")
        flow.setPassword("pw-keep")
        flow.signIn()
        composeRule.waitUntil(8_000) {
            flow.step.value is ServerStep.Done
        }
        assertEquals(customSkip, container.db.providerDao().get(stremioId)?.skipLibraries)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
    }

    // 5. Partial catalogue failure preserves linked account, imports working catalogues, retains cached working items
    //    on refresh, surfaces discreet notice, and NEVER misclassifies as Stremio auth expiry.
    @Test
    fun partialCatalogueFailurePreservesAccountAndCachedItemsWithoutAuthInvalidation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val base = server.url("").toString().trimEnd('/')
        val secondCatalogShouldFail = AtomicBoolean(true)
        val firstCatalogShouldFail = AtomicBoolean(false)

        val twoCatalogAddons = """
            {
              "result": {
                "addons": [
                  {
                    "transportUrl": "$base/addon-good/manifest.json",
                    "manifest": {
                      "id": "com.test.good",
                      "name": "Working Addon",
                      "version": "1.0.0",
                      "types": ["movie"],
                      "resources": ["catalog", "meta"],
                      "catalogs": [
                        {"type": "movie", "id": "good_top", "name": "Working Movies"}
                      ]
                    }
                  },
                  {
                    "transportUrl": "$base/addon-flaky/manifest.json",
                    "manifest": {
                      "id": "com.test.flaky",
                      "name": "Flaky Addon",
                      "version": "1.0.0",
                      "types": ["movie"],
                      "resources": ["catalog", "meta"],
                      "catalogs": [
                        {"type": "movie", "id": "flaky_top", "name": "Flaky Movies"}
                      ]
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/api/login") ->
                        MockResponse().setBody("""{"result":{"authKey":"partial_valid_key"}}""")
                    path.endsWith("/api/getUser") ->
                        MockResponse().setBody("""{"result":{"user":{"email":"partial@example.com"}}}""")
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody(twoCatalogAddons)
                    path.endsWith("/addon-good/catalog/movie/good_top.json") ->
                        if (firstCatalogShouldFail.get()) MockResponse().setResponseCode(503)
                        else MockResponse().setBody("""{"metas":[{"id":"tt9001","type":"movie","name":"Cached Working Movie"}]}""")
                    path.endsWith("/addon-flaky/catalog/movie/flaky_top.json") ->
                        if (secondCatalogShouldFail.get()) MockResponse().setResponseCode(500)
                        else MockResponse().setBody("""{"metas":[{"id":"tt9002","type":"movie","name":"Recovered Flaky Movie"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        flow.usePassword()
        composeRule.waitUntil(5_000) { flow.step.value is ServerStep.SignIn }
        flow.setUser("partial@example.com")
        flow.setPassword("secret")
        flow.signIn()

        composeRule.waitUntil(8_000) {
            flow.step.value is ServerStep.AutoConnected
        }
        val step = flow.step.value as ServerStep.AutoConnected
        assertNotNull("Discreet partial-failure notice must be displayed", step.partialNotice)

        val stremioRow = container.db.providerDao().all().single { it.type == ProviderType.STREMIO }
        assertEquals("Working catalogue movie must be imported", 1, container.db.movieDao().countForProvider(stremioRow.id))
        assertFalse("Add-on catalogue failure must NOT invalidate Stremio auth", container.stremioSession.isInvalidated(stremioRow.id, "partial_valid_key"))
        assertNull("Add-on catalogue failure must NOT emit expired-session prompt", container.stremioSession.prompt.value)
        assertEquals(
            StremioAuthErrorClass.ADDON_ERROR,
            container.stremioSession.accountMeta(stremioRow.id)?.lastErrorClass,
        )

        // Render confirmation card and verify discreet partial notice is displayed.
        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(flow = flow, onLinked = {}, onSkip = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("onboarding_stremio_partial_notice").assertIsDisplayed()

        // Now flip: previously working catalogue temporarily fails (503) while flaky catalogue recovers (200).
        // Previously cached movie from addon-good MUST be retained in Room, NOT wiped!
        firstCatalogShouldFail.set(true)
        secondCatalogShouldFail.set(false)
        val sync = CatalogueSync(container.db)
        val src = StremioSource(
            authKey = "partial_valid_key",
            skip = emptySet(),
            auth = auth,
            http = OkHttpClient(),
            json = xtreamJson(),
            providerId = stremioRow.id,
            providerName = stremioRow.name,
            sessionManager = container.stremioSession,
        )
        val refreshResult = sync.sync(stremioRow.id, src)
        assertTrue("Skipped count must report failed catalogue", refreshResult.skipped >= 1)
        assertEquals(
            "Both previously cached working movie and newly recovered movie must exist in Room",
            2,
            container.db.movieDao().countForProvider(stremioRow.id),
        )
        assertFalse(container.stremioSession.isInvalidated(stremioRow.id, "partial_valid_key"))

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
        container.stremioSession.clearAccountData(stremioRow.id)
    }

    // 6. Keystore/HMAC credential fingerprint differs from raw unkeyed SHA-256 and upgrades legacy digests on recovery
    @Test
    fun keyedHmacCredentialFingerprintDiffersFromUnkeyedSha256AndUpgradesLegacyDigests() = runBlocking {
        val keyed = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw-123")!!
        val unkeyed = StremioSessionManager.tokenDigest("matflix-xtream-cred|https://panel.example.com|billy|pw-123")
        assertTrue(Secrets.isKeyedHmacDigest(keyed))
        assertNotEquals("Keyed HMAC must not equal unkeyed SHA-256", unkeyed, keyed)
        assertTrue(StremioSessionManager.verifyPlaylistCredentialDigest(keyed, "https://panel.example.com", "billy", "pw-123"))
        assertFalse(StremioSessionManager.verifyPlaylistCredentialDigest(keyed, "https://panel.example.com", "billy", "pw-tampered"))
        // Legacy unkeyed 64-hex digest is still verified for seamless upgrade.
        assertTrue(StremioSessionManager.verifyPlaylistCredentialDigest(unkeyed, "https://panel.example.com", "billy", "pw-123"))
        assertFalse(StremioSessionManager.verifyPlaylistCredentialDigest(unkeyed, "https://panel.example.com", "billy", "pw-wrong"))

        // Verify legacy digest upgrades to keyed HMAC upon successful recovery.
        val ds = newDataStore("legacy_upgrade")
        val sm = StremioSessionManager(ds, xtreamJson())
        val playlistId = db.providerDao().insert(xtreamProvider("billy", "pw-123"))
        val stremioId = db.providerDao().insert(stremioProvider("billy@matflixstreaming.co.uk", "old_legacy_key"))
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().endsWith("/api/login") ->
                    MockResponse().setBody("""{"result":{"authKey":"upgraded_fresh_key"}}""")
                request.path.orEmpty().endsWith("/api/getUser") ->
                    MockResponse().setBody("""{"result":{"user":{"email":"billy@matflixstreaming.co.uk"}}}""")
                request.path.orEmpty().endsWith("/api/addonCollectionGet") ->
                    MockResponse().setBody("""{"result":{"addons":[]}}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        sm.setAutoReconnectHandler(MatflixStremioAutoRecovery(db.providerDao(), auth, sm)::recover)
        sm.recordAccountLinked(
            providerId = stremioId,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "old_legacy_key",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = unkeyed,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )
        val session = sm.captureSession(stremioId, "old_legacy_key")
        val outcome = sm.confirmAndReportError(
            providerId = stremioId,
            providerName = "Stremio",
            authKey = "old_legacy_key",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = session.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(StremioAuthConfirmOutcome.AUTO_RECONNECTED, outcome)
        val upgraded = sm.accountMeta(stremioId)?.associatedPlaylistCredentialDigest
        assertTrue("Legacy unkeyed digest should be upgraded to keyed HMAC", Secrets.isKeyedHmacDigest(upgraded))
    }

    // 7. In-flight recovery race #1: replacing the Stremio account while recovery is in flight NEVER overwrites the new account
    @Test
    fun inFlightRecoveryNeverOverwritesAccountReplacedBeforeCommit() = runBlocking {
        val ds = newDataStore("inflight_replace_race")
        val sm = StremioSessionManager(ds, xtreamJson())
        val playlistId = db.providerDao().insert(xtreamProvider("billy", "pw-race"))
        val stremioId = db.providerDao().insert(stremioProvider("billy@matflixstreaming.co.uk", "expired_race_key"))

        val loginEntered = CompletableDeferred<Unit>()
        val releaseLogin = CompletableDeferred<Unit>()
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/api/login") -> {
                        loginEntered.complete(Unit)
                        runBlocking { releaseLogin.await() }
                        MockResponse().setBody("""{"result":{"authKey":"stale_recovered_key_must_not_win"}}""")
                    }
                    path.endsWith("/api/getUser") ->
                        MockResponse().setBody("""{"result":{"user":{"email":"billy@matflixstreaming.co.uk"}}}""")
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody("""{"result":{"addons":[]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        sm.setAutoReconnectHandler(MatflixStremioAutoRecovery(db.providerDao(), auth, sm)::recover)
        sm.recordAccountLinked(
            providerId = stremioId,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "expired_race_key",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw-race")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val session = sm.captureSession(stremioId, "expired_race_key")
        val recoveryJob = async(Dispatchers.IO) {
            sm.confirmAndReportError(
                providerId = stremioId,
                providerName = "Stremio",
                authKey = "expired_race_key",
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                expectedGeneration = session.generation,
                confirmAuth = { throw StremioException(1, "Session does not exist") },
            )
        }

        // Wait until automatic recovery is mid-flight inside /api/login, then replace the Stremio account!
        loginEntered.await()
        val curRow = db.providerDao().get(stremioId)!!
        db.providerDao().update(curRow.copy(username = "otheruser@gmail.com", password = "new_manual_account_key"))
        sm.recordAccountLinked(
            providerId = stremioId,
            email = "otheruser@gmail.com",
            authMethod = StremioAuthMethod.QR_CODE,
            authKey = "new_manual_account_key",
            addons = emptyList(),
            autoAssociation = null,
            preserveExistingAutoAssociation = false,
        )
        releaseLogin.complete(Unit)

        val outcome = recoveryJob.await()
        assertEquals(StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN, outcome)
        val afterRow = db.providerDao().get(stremioId)!!
        assertEquals("otheruser@gmail.com", afterRow.username)
        assertEquals("new_manual_account_key", afterRow.password)
        val afterMeta = sm.accountMeta(stremioId)!!
        assertEquals("otheruser@gmail.com", afterMeta.email)
        assertFalse(afterMeta.autoLinked)
    }

    // 8. In-flight recovery race #2: playlist credential edit / auto-reconnect disable in flight aborts pre-commit
    @Test
    fun inFlightRecoveryAbortsBeforeCommitWhenPlaylistCredentialsOrConsentChangeInFlight() = runBlocking {
        val ds = newDataStore("inflight_cred_race")
        val sm = StremioSessionManager(ds, xtreamJson())
        val playlistId = db.providerDao().insert(xtreamProvider("billy", "pw-initial"))
        val stremioId = db.providerDao().insert(stremioProvider("billy@matflixstreaming.co.uk", "expired_cred_race"))

        val loginEntered = CompletableDeferred<Unit>()
        val releaseLogin = CompletableDeferred<Unit>()
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/api/login") -> {
                        loginEntered.complete(Unit)
                        runBlocking { releaseLogin.await() }
                        MockResponse().setBody("""{"result":{"authKey":"late_recovered_token"}}""")
                    }
                    path.endsWith("/api/getUser") ->
                        MockResponse().setBody("""{"result":{"user":{"email":"billy@matflixstreaming.co.uk"}}}""")
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody("""{"result":{"addons":[]}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        sm.setAutoReconnectHandler(MatflixStremioAutoRecovery(db.providerDao(), auth, sm)::recover)
        sm.recordAccountLinked(
            providerId = stremioId,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "expired_cred_race",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw-initial")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val session = sm.captureSession(stremioId, "expired_cred_race")
        val recoveryJob = async(Dispatchers.IO) {
            sm.confirmAndReportError(
                providerId = stremioId,
                providerName = "Stremio",
                authKey = "expired_cred_race",
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                expectedGeneration = session.generation,
                confirmAuth = { throw StremioException(1, "Session does not exist") },
            )
        }

        // While /api/login is in flight, mutate the associated playlist password in Room!
        loginEntered.await()
        val pl = db.providerDao().get(playlistId)!!
        db.providerDao().update(pl.copy(password = "pw-edited-midflight"))
        releaseLogin.complete(Unit)

        val outcome = recoveryJob.await()
        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, outcome)
        assertEquals(
            "Pre-commit check must block Room token overwrite after mid-flight credential change",
            "expired_cred_race",
            db.providerDao().get(stremioId)?.password,
        )
    }
}
