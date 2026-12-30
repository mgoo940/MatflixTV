package com.matflixtv.app.data.source

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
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
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.OnboardingStremioScreen
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.settings.ServerStep
import com.matflixtv.app.ui.settings.StremioAddFlow
import com.matflixtv.app.ui.settings.StremioConnectionCard
import com.matflixtv.app.ui.settings.shouldShowStremioSessionPrompt
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class StremioAutoLinkAndRecoveryTest {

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
        id: Long = 0L,
    ) = ProviderEntity(
        id = id,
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
        id: Long = 0L,
    ) = ProviderEntity(
        id = id,
        name = "Stremio",
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = username,
        password = password,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
    )

    private fun sampleAddonsJson(base: String): String = """
        {
          "result": {
            "addons": [
              {
                "transportUrl": "$base/addon-cinemeta/manifest.json",
                "manifest": {
                  "id": "com.linvo.cinemeta",
                  "name": "Cinemeta",
                  "version": "3.0.0",
                  "types": ["movie", "series"],
                  "resources": ["catalog", "meta"],
                  "catalogs": [
                    {"type": "movie", "id": "top", "name": "Popular"}
                  ]
                }
              },
              {
                "transportUrl": "$base/addon-stream/manifest.json",
                "manifest": {
                  "id": "com.test.streamer",
                  "name": "Test Streamer",
                  "version": "1.0.0",
                  "types": ["movie"],
                  "resources": ["stream"],
                  "catalogs": []
                }
              }
            ]
          }
        }
    """.trimIndent()

    // 1. Username-to-email conversion & preserving original playlist credentials
    @Test
    fun buildsStremioEmailFromMatflixUsernameUsingCentralDomainAndPreservesOriginalUsername() {
        assertEquals("matflixstreaming.co.uk", MatflixConfig.STREMIO_EMAIL_DOMAIN)
        assertEquals("billy@matflixstreaming.co.uk", MatflixConfig.buildStremioEmail("billy"))
        assertEquals("billy@matflixstreaming.co.uk", MatflixConfig.buildStremioEmail("  BiLLy  "))
        assertNull(MatflixConfig.buildStremioEmail(null))
        assertNull(MatflixConfig.buildStremioEmail(""))
        assertNull(MatflixConfig.buildStremioEmail("   "))
        assertNull(MatflixConfig.buildStremioEmail("billy@other.com"))
        assertNull(MatflixConfig.buildStremioEmail("billy bob"))
        assertNull(MatflixConfig.buildStremioEmail("billy\nbob"))

        val playlist = xtreamProvider(username = "billy", password = "secret-password")
        assertEquals("billy", playlist.username)
        assertEquals("billy@matflixstreaming.co.uk", MatflixConfig.buildStremioEmail(playlist.username))
    }

    // 2. Successful automatic onboarding authentication + confirmation screen + no duplicate provider
    @Test
    fun automaticOnboardingAuthenticatesShowsConfirmationAndProceedsWithoutDuplicateProvider() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val playlistId = container.db.providerDao().insert(
            xtreamProvider(username = "billy", password = "my-secret-password"),
        )

        val base = server.url("").toString().trimEnd('/')
        val loginEmails = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                return when {
                    path.endsWith("/api/login") -> {
                        if (body.contains("billy@matflixstreaming.co.uk") && body.contains("my-secret-password")) {
                            loginEmails += "billy@matflixstreaming.co.uk"
                            MockResponse().setBody("""{"result":{"authKey":"stremio_auto_key_1"}}""")
                        } else {
                            MockResponse().setBody("""{"error":{"code":3,"message":"Wrong password"}}""")
                        }
                    }
                    path.endsWith("/api/getUser") ->
                        MockResponse().setBody("""{"result":{"user":{"_id":"u1","email":"billy@matflixstreaming.co.uk"}}}""")
                    path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody(sampleAddonsJson(base))
                    path.endsWith("/addon-cinemeta/catalog/movie/top.json") ->
                        MockResponse().setBody("""{"metas":[{"id":"tt0133093","type":"movie","name":"The Matrix","releaseInfo":"1999"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        var onboardingCompleted = false

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(
                    flow = flow,
                    onLinked = { onboardingCompleted = true },
                    onSkip = {},
                    autoLinkPlaylistId = playlistId,
                    autoLinkConsent = true,
                )
            }
        }

        composeRule.waitUntil(8_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.step.value is ServerStep.AutoConnected
        }
        composeRule.waitForIdle()

        // Green tick confirmation screen with exact required copy and auto-focused Next button.
        composeRule.onNodeWithTag("onboarding_stremio_auto_connected").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_success_tick").assertIsDisplayed()
        composeRule.onNodeWithText("Stremio connected").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_auto_connected_body_1").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_auto_connected_body_2").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_next_button").assertIsDisplayed().assertIsFocused()

        // Verify original Xtream playlist credentials were NOT modified.
        val storedPlaylist = container.db.providerDao().get(playlistId)!!
        assertEquals("billy", storedPlaylist.username)
        assertEquals("my-secret-password", storedPlaylist.password)

        // Verify Stremio provider was linked with ALL catalogues enabled (skipLibraries == "") and imported.
        val stremioProviders = container.db.providerDao().all().filter { it.type == ProviderType.STREMIO }
        assertEquals(1, stremioProviders.size)
        val stremioRow = stremioProviders.single()
        val stremioId = stremioRow.id
        assertEquals("All catalogues must be automatically enabled for new Stremio accounts", "", stremioRow.skipLibraries)
        assertEquals(1, container.db.movieDao().countForProvider(stremioId))
        val meta = container.stremioSession.metaByProvider.value[stremioId]
        assertNotNull(meta)
        assertTrue(meta!!.autoLinked)
        assertTrue(meta.autoReconnectEnabled)
        assertEquals(playlistId, meta.associatedPlaylistId)
        assertEquals("billy@matflixstreaming.co.uk", meta.verifiedIdentity)
        assertEquals(StremioAuthMethod.MATFLIX_AUTO, meta.authMethod)
        assertEquals(2, container.stremioSession.getCachedAddonUrls(stremioId).size)

        // Clicking Next completes onboarding directly — NEVER shows ServerStep.Libraries or duplicates provider.
        composeRule.onNodeWithTag("onboarding_stremio_next_button").performClick()
        composeRule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            onboardingCompleted
        }
        assertFalse("Must never show manual Stremio catalogue selection", flow.step.value is ServerStep.Libraries)
        assertEquals(1, container.db.providerDao().all().filter { it.type == ProviderType.STREMIO }.size)
        assertEquals(1, loginEmails.size)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
        container.stremioSession.clearAccountData(stremioId)
    }

    // 3. Automatic authentication failure & timeout falls back cleanly with discreet notice
    @Test
    fun automaticOnboardingFailureShowsDiscreetNoticeAndFallsBackToManualScreen() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val playlistId = container.db.providerDao().insert(
            xtreamProvider(username = "noaccount", password = "wrong-password"),
        )

        val base = server.url("").toString().trimEnd('/')
        val loginCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().endsWith("/api/login") -> {
                    loginCalls.incrementAndGet()
                    MockResponse().setBody("""{"error":{"code":3,"message":"Wrong password"}}""")
                }
                request.path.orEmpty().startsWith("/api/v2/create") ->
                    MockResponse().setBody("""{"result":{"code":"FALL","link":"https://link.stremio.com/?code=FALL"}}""")
                else -> MockResponse().setResponseCode(400).setBody("""{"error":{"code":1,"message":"pending"}}""")
            }
        }

        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(
                    flow = flow,
                    onLinked = {},
                    onSkip = {},
                    autoLinkPlaylistId = playlistId,
                    autoLinkConsent = true,
                )
            }
        }

        composeRule.waitUntil(6_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.autoLinkFailed.value && flow.step.value == null
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("onboarding_stremio_auto_failed_notice").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_link_button").assertIsDisplayed()
        composeRule.onNodeWithTag("onboarding_stremio_skip_button").assertIsDisplayed()
        assertEquals("Must attempt auto-login only once per onboarding session", 1, loginCalls.get())

        // Manual fallback: Link button launches QR + email/password sign-in flow cleanly.
        composeRule.onNodeWithTag("onboarding_stremio_link_button").performClick()
        composeRule.waitUntil(5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            flow.step.value is ServerStep.Code
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("stremio_qr_image").assertIsDisplayed()
        composeRule.onNodeWithTag("stremio_use_password_row").assertIsDisplayed()

        flow.cancel()
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
    }

    // 4. Declined consent does NOT attempt auto-login, shows NO failure notice, and Skip works cleanly
    @Test
    fun declinedConsentSkipsAutoAuthShowsNoFailureNoticeAndAllowsSkip() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val playlistId = container.db.providerDao().insert(
            xtreamProvider(username = "declineduser", password = "secret"),
        )

        val base = server.url("").toString().trimEnd('/')
        val loginCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                loginCalls.incrementAndGet()
                return MockResponse().setResponseCode(500)
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        var skipped = false

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                OnboardingStremioScreen(
                    flow = flow,
                    onLinked = {},
                    onSkip = { skipped = true },
                    autoLinkPlaylistId = playlistId,
                    autoLinkConsent = false,
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals(0, loginCalls.get())
        assertFalse(flow.autoLinkFailed.value)
        composeRule.onNodeWithTag("onboarding_stremio_auto_failed_notice").assertDoesNotExist()
        composeRule.onNodeWithTag("onboarding_stremio_skip_button").assertIsDisplayed().performClick()
        assertTrue(skipped)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
    }

    // 5. Existing manual inline login stays independent (does NOT set autoLinked)
    @Test
    fun manualLoginStaysIndependentAndDoesNotEnableAutoReconnect() = runBlocking {
        val ds = newDataStore("manual_independent")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 42L,
            email = "manual@example.com",
            authMethod = StremioAuthMethod.EMAIL_PASSWORD,
            authKey = "manual_key_1",
            addons = emptyList(),
        )
        val meta = sm.metaByProvider.value[42L]
        assertNotNull(meta)
        assertFalse(meta!!.autoLinked)
        assertFalse(meta.autoReconnectEnabled)
        assertNull(meta.associatedPlaylistId)
        assertNull(meta.associatedPlaylistCredentialDigest)
    }

    // 6. Duplicate Stremio provider prevention when auto-linking an already linked account
    @Test
    fun autoLinkUpdatesExistingSameAccountProviderInPlaceWithoutDuplicating() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val container = app.container
        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }

        val playlistId = container.db.providerDao().insert(
            xtreamProvider(username = "sameuser", password = "pw1"),
        )
        val existingStremioId = container.db.providerDao().insert(
            stremioProvider(username = "sameuser@matflixstreaming.co.uk", password = "old_key"),
        )
        container.stremioSession.recordAccountLinked(
            providerId = existingStremioId,
            email = "sameuser@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.EMAIL_PASSWORD,
            authKey = "old_key",
            addons = emptyList(),
        )

        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().endsWith("/api/login") ->
                    MockResponse().setBody("""{"result":{"authKey":"new_auto_key_2"}}""")
                request.path.orEmpty().endsWith("/api/getUser") ->
                    MockResponse().setBody("""{"result":{"user":{"email":"sameuser@matflixstreaming.co.uk"}}}""")
                request.path.orEmpty().endsWith("/api/addonCollectionGet") ->
                    MockResponse().setBody(sampleAddonsJson(base))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        val flow = StremioAddFlow(container, scope, authOverride = auth)
        flow.startAutoLink(playlistId)

        composeRule.waitUntil(6_000) {
            flow.step.value is ServerStep.AutoConnected
        }

        val stremioRows = container.db.providerDao().all().filter { it.type == ProviderType.STREMIO }
        assertEquals("Must not create duplicate Stremio provider", 1, stremioRows.size)
        assertEquals(existingStremioId, stremioRows.single().id)
        assertEquals("new_auto_key_2", stremioRows.single().password)

        container.db.providerDao().all().forEach { container.db.providerDao().delete(it) }
        container.stremioSession.clearAccountData(existingStremioId)
    }

    // 7. Secure automatic account association persists metadata in DataStore WITHOUT duplicating raw password
    @Test
    fun secureAssociationStoresDigestAndMetadataNeverRawPassword() = runBlocking {
        val ds = newDataStore("secure_assoc")
        val sm = StremioSessionManager(ds, xtreamJson())
        val rawPassword = "UltraSecretPassword!99"
        val digest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", rawPassword)!!
        assertFalse(digest.contains(rawPassword))
        assertFalse(digest.contains("billy"))
        assertTrue("Credential fingerprint must use keyed HMAC prefix", com.matflixtv.app.data.security.Secrets.isKeyedHmacDigest(digest))
        assertTrue(StremioSessionManager.verifyPlaylistCredentialDigest(digest, "https://panel.example.com", "billy", rawPassword))
        assertFalse(StremioSessionManager.verifyPlaylistCredentialDigest(digest, "https://panel.example.com", "billy", "wrong-password"))

        sm.recordAccountLinked(
            providerId = 10L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "raw_auth_token_abc",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = 1L,
                playlistCredentialDigest = digest,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val prefsSnapshot = ds.data.first()
        val allText = prefsSnapshot.asMap().values.joinToString("\n") { it.toString() }
        assertFalse("Raw password must never be stored in DataStore", allText.contains(rawPassword))
        assertFalse("Raw authKey must never be stored in DataStore", allText.contains("raw_auth_token_abc"))

        val reloaded = StremioSessionManager(ds, xtreamJson())
        reloaded.ensureLoaded()
        val meta = reloaded.metaByProvider.value[10L]
        assertNotNull(meta)
        assertTrue(meta!!.autoLinked)
        assertTrue(meta.autoReconnectEnabled)
        assertEquals(1L, meta.associatedPlaylistId)
        assertEquals(digest, meta.associatedPlaylistCredentialDigest)
        assertEquals("billy@matflixstreaming.co.uk", meta.verifiedIdentity)
    }

    // 8. Successful expired-session recovery preserves ID/favourites/progress/cache, suppresses prompt, retries operation once
    @Test
    fun silentExpiredSessionRecoveryReplacesTokenInPlacePreservesDataAndRetriesSourceOnce() = runBlocking {
        val ds = newDataStore("auto_recovery_success")
        val sm = StremioSessionManager(ds, xtreamJson())

        val playlistId = db.providerDao().insert(
            xtreamProvider(username = "billy", password = "pw-valid"),
        )
        val stremioId = db.providerDao().insert(
            stremioProvider(username = "billy@matflixstreaming.co.uk", password = "expired_token_1"),
        )
        val movieId = db.movieDao().insertOne(
            MovieEntity(
                providerId = stremioId,
                categoryId = null,
                remoteId = "tt0133093",
                name = "The Matrix",
                poster = null,
                year = 1999,
                rating = 8.7,
                streamUrl = "stremio:movie/tt0133093",
            ),
        )
        db.favouriteDao().add(FavouriteEntity(stremioId, Kind.MOVIE, movieId, addedAt = 100L, sortOrder = 0))
        db.progressDao().upsert(ProgressEntity(stremioId, Kind.MOVIE, movieId, positionMs = 123_000L, durationMs = 600_000L, updatedAt = 200L, completed = false))

        val base = server.url("").toString().trimEnd('/')
        val loginCalls = AtomicInteger(0)
        val addonCallsWithFreshKey = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                return when {
                    path.endsWith("/api/login") -> {
                        loginCalls.incrementAndGet()
                        MockResponse().setBody("""{"result":{"authKey":"fresh_token_2"}}""")
                    }
                    path.endsWith("/api/getUser") -> when {
                        body.contains("expired_token_1") ->
                            MockResponse().setBody("""{"error":{"code":1,"message":"Session does not exist"}}""")
                        body.contains("fresh_token_2") ->
                            MockResponse().setBody("""{"result":{"user":{"email":"billy@matflixstreaming.co.uk"}}}""")
                        else -> MockResponse().setBody("""{"error":{"code":1,"message":"Invalid session"}}""")
                    }
                    path.endsWith("/api/addonCollectionGet") -> when {
                        body.contains("expired_token_1") ->
                            MockResponse().setBody("""{"error":{"code":1,"message":"Session does not exist"}}""")
                        body.contains("fresh_token_2") -> {
                            addonCallsWithFreshKey.incrementAndGet()
                            MockResponse().setBody(sampleAddonsJson(base))
                        }
                        else -> MockResponse().setBody("""{"error":{"code":1,"message":"Invalid session"}}""")
                    }
                    path.contains("/stream/movie/tt0133093.json") ->
                        MockResponse().setBody("""{"streams":[{"name":"HD","url":"https://cdn.example.com/matrix.mp4"}]}""")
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
            authKey = "expired_token_1",
            addons = listOf(
                StremioAddon("$base/addon-stream", "com.test.streamer", "Test Streamer", emptyList(), emptyList(), manifestUrl = "$base/addon-stream/manifest.json"),
            ),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw-valid")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val source = StremioSource(
            authKey = "expired_token_1",
            skip = emptySet(),
            auth = auth,
            http = OkHttpClient(),
            json = xtreamJson(),
            providerId = stremioId,
            providerName = "Stremio",
            sessionManager = sm,
            allowAddonFallback = { true },
            resolveAuthKey = { db.providerDao().get(stremioId)?.password },
        )

        val result = source.streamsResult("stremio:movie/tt0133093", userInitiated = true)
        assertTrue("Stream resolution must succeed seamlessly after silent auto-recovery", result is StremioStreamResult.Success)
        val success = result as StremioStreamResult.Success
        assertFalse(success.fallbackActive)
        assertEquals(1, success.streams.size)
        assertEquals("https://cdn.example.com/matrix.mp4", success.streams.first().second)

        assertNull("Expired-session popup must stay suppressed after silent recovery", sm.prompt.value)
        assertEquals(1, loginCalls.get())
        assertTrue(addonCallsWithFreshKey.get() >= 1)
        assertEquals("fresh_token_2", db.providerDao().get(stremioId)?.password)
        assertFalse(sm.isInvalidated(stremioId, "fresh_token_2"))
        assertEquals(1, db.favouriteDao().allForProvider(stremioId).size)
        assertEquals(123_000L, db.progressDao().all(stremioId).single().positionMs)
        assertTrue(sm.getCachedAddonUrls(stremioId).isNotEmpty())
        assertFalse(sm.reconnectingProviders.value.contains(stremioId))
    }

    // 9. Failed automatic recovery falls back to direct add-on fallback and preserves linked account & data
    @Test
    fun failedAutomaticRecoveryPreservesCachedAddonsActivatesFallbackAndPrompts() = runBlocking {
        val ds = newDataStore("auto_recovery_fail_fallback")
        val sm = StremioSessionManager(ds, xtreamJson())

        val playlistId = db.providerDao().insert(
            xtreamProvider(username = "billy", password = "pw-changed-on-stremio"),
        )
        val stremioId = db.providerDao().insert(
            stremioProvider(username = "billy@matflixstreaming.co.uk", password = "expired_token_fail"),
        )

        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.endsWith("/api/login") ->
                        MockResponse().setBody("""{"error":{"code":3,"message":"Wrong password"}}""")
                    path.endsWith("/api/getUser") || path.endsWith("/api/addonCollectionGet") ->
                        MockResponse().setBody("""{"error":{"code":1,"message":"Session does not exist"}}""")
                    path.endsWith("/addon-stream/manifest.json") ->
                        MockResponse().setBody(
                            """{"id":"com.test.streamer","name":"Test Streamer","version":"1.0.0","types":["movie"],"resources":["stream"],"catalogs":[]}""",
                        )
                    path.contains("/addon-stream/stream/movie/tt0133093.json") ->
                        MockResponse().setBody("""{"streams":[{"name":"Fallback HD","url":"https://cdn.example.com/fallback.mp4"}]}""")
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
            authKey = "expired_token_fail",
            addons = listOf(
                StremioAddon("$base/addon-stream", "com.test.streamer", "Test Streamer", emptyList(), emptyList(), manifestUrl = "$base/addon-stream/manifest.json"),
            ),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw-changed-on-stremio")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val source = StremioSource(
            authKey = "expired_token_fail",
            skip = emptySet(),
            auth = auth,
            http = OkHttpClient(),
            json = xtreamJson(),
            providerId = stremioId,
            providerName = "Stremio",
            sessionManager = sm,
            allowAddonFallback = { true },
            resolveAuthKey = { db.providerDao().get(stremioId)?.password },
        )

        val result = source.streamsResult("stremio:movie/tt0133093", userInitiated = true)
        assertTrue("Direct add-on fallback should keep stream working when auto-recovery fails", result is StremioStreamResult.Success)
        assertTrue((result as StremioStreamResult.Success).fallbackActive)
        assertTrue(sm.isInvalidated(stremioId, "expired_token_fail"))
        assertNotNull("Expiry prompt should be surfaced when auto-recovery fails", sm.prompt.value)
        assertNotNull("Linked Stremio provider must NOT be deleted on failed recovery", db.providerDao().get(stremioId))
        assertEquals(1, sm.getCachedAddonUrls(stremioId).size)
        assertEquals(
            StremioConnectionStatus.FALLBACK_ACTIVE,
            sm.connectionStatus(db.providerDao().get(stremioId)!!, fallbackAllowed = true),
        )
    }

    // 10. Concurrent authentication failures deduplicate to a single confirmation & single auto-recovery attempt
    @Test
    fun concurrentFailuresDeduplicateToSingleAutoRecoveryAndAllCallersReceiveAutoReconnected() = runBlocking {
        val ds = newDataStore("concurrent_dedup")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 77L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "old_concurrent_key",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = 1L,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val confirmCalls = AtomicInteger(0)
        val recoverCalls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        sm.setAutoReconnectHandler { _, _, _, _ ->
            recoverCalls.incrementAndGet()
            gate.await()
            StremioAutoRecoveryResult.Recovered(
                newAuthKey = "recovered_concurrent_key",
                verifiedIdentity = "billy@matflixstreaming.co.uk",
            )
        }

        val session = sm.captureSession(77L, "old_concurrent_key")
        val jobs = (1..5).map {
            async(Dispatchers.Default) {
                sm.confirmAndReportError(
                    providerId = 77L,
                    providerName = "Stremio",
                    authKey = "old_concurrent_key",
                    operation = "addonCollectionGet",
                    error = StremioException(1, "Session does not exist"),
                    userInitiated = false,
                    fallbackAllowed = true,
                    expectedGeneration = session.generation,
                    confirmAuth = {
                        confirmCalls.incrementAndGet()
                        throw StremioException(1, "Session does not exist")
                    },
                )
            }
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (recoverCalls.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        gate.complete(Unit)
        val outcomes = jobs.awaitAll()

        assertEquals(1, confirmCalls.get())
        assertEquals(1, recoverCalls.get())
        assertTrue(outcomes.all { it == StremioAuthConfirmOutcome.AUTO_RECONNECTED })
        assertNull(sm.prompt.value)
    }

    // 11. Stale-token protection after recovery prevents delayed failure from invalidating new session
    @Test
    fun delayedFailureFromPreviousTokenCannotInvalidateRecoveredSession() = runBlocking {
        val ds = newDataStore("stale_token_protection")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 88L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "old_token_A",
            addons = emptyList(),
        )
        val staleSession = sm.captureSession(88L, "old_token_A")

        sm.onReconnected(88L, newAuthKey = "new_token_B")

        val outcome = sm.confirmAndReportError(
            providerId = 88L,
            providerName = "Stremio",
            authKey = "old_token_A",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = true,
            fallbackAllowed = true,
            expectedGeneration = staleSession.generation,
            confirmAuth = { throw AssertionError("Stale token must never trigger confirmation or invalidation") },
        )

        assertEquals(StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN, outcome)
        assertFalse(sm.isInvalidated(88L, "new_token_B"))
        assertNull(sm.prompt.value)
    }

    // 12. Prevention of repeated auto-recovery attempts per expired session (max 1 attempt per token)
    @Test
    fun autoRecoveryAttemptsAtMostOncePerExpiredSessionAndResetsForNewSession() = runBlocking {
        val ds = newDataStore("single_attempt_guard")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 91L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "expired_session_1",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = 1L,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val recoveryAttempts = AtomicInteger(0)
        sm.setAutoReconnectHandler { _, _, _, _ ->
            recoveryAttempts.incrementAndGet()
            StremioAutoRecoveryResult.Failed("auth_failed")
        }

        val s1 = sm.captureSession(91L, "expired_session_1")
        val firstOutcome = sm.confirmAndReportError(
            providerId = 91L,
            providerName = "Stremio",
            authKey = "expired_session_1",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = s1.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, firstOutcome)
        assertEquals(1, recoveryAttempts.get())

        val secondOutcome = sm.confirmAndReportError(
            providerId = 91L,
            providerName = "Stremio",
            authKey = "expired_session_1",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = true,
            fallbackAllowed = true,
            expectedGeneration = s1.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, secondOutcome)
        assertEquals("Must not loop automatic reauthentication for same expired token", 1, recoveryAttempts.get())

        // After manual reconnect establishes a genuinely new token, a future expiry IS allowed 1 fresh attempt.
        sm.onReconnected(91L, newAuthKey = "new_session_2")
        val s2 = sm.captureSession(91L, "new_session_2")
        sm.confirmAndReportError(
            providerId = 91L,
            providerName = "Stremio",
            authKey = "new_session_2",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = s2.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(2, recoveryAttempts.get())
    }

    // 13. Changing Matflix TV playlist credentials invalidates association and never sends new creds to Stremio
    @Test
    fun playlistCredentialChangeInvalidatesAssociationAndBlocksAutoRecovery() = runBlocking {
        val ds = newDataStore("playlist_cred_change")
        val sm = StremioSessionManager(ds, xtreamJson())

        val playlistId = db.providerDao().insert(
            xtreamProvider(username = "billy", password = "original-password"),
        )
        val stremioId = db.providerDao().insert(
            stremioProvider(username = "billy@matflixstreaming.co.uk", password = "token_before_pw_change"),
        )

        val base = server.url("").toString().trimEnd('/')
        val stremioLoginCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().endsWith("/api/login")) stremioLoginCalls.incrementAndGet()
                return MockResponse().setBody("""{"error":{"code":1,"message":"Session does not exist"}}""")
            }
        }
        val auth = StremioAuth(OkHttpClient(), xtreamJson(), api = base, link = base)
        sm.setAutoReconnectHandler(MatflixStremioAutoRecovery(db.providerDao(), auth, sm)::recover)
        sm.recordAccountLinked(
            providerId = stremioId,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "token_before_pw_change",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = playlistId,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "original-password")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )

        val currentPlaylist = db.providerDao().get(playlistId)!!
        db.providerDao().update(currentPlaylist.copy(password = "brand-new-password"))

        val session = sm.captureSession(stremioId, "token_before_pw_change")
        val outcome = sm.confirmAndReportError(
            providerId = stremioId,
            providerName = "Stremio",
            authKey = "token_before_pw_change",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = session.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )

        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, outcome)
        assertEquals("Changed playlist password must NEVER be sent to Stremio", 0, stremioLoginCalls.get())
        val updatedMeta = sm.metaByProvider.value[stremioId]!!
        assertFalse(updatedMeta.autoLinked)
        assertFalse(updatedMeta.autoReconnectEnabled)
        assertNull(updatedMeta.associatedPlaylistId)
        assertNull(updatedMeta.associatedPlaylistCredentialDigest)
    }

    // 14. Replacing Stremio account with a different account clears previous association & disables auto-reconnect
    @Test
    fun replacingStremioAccountClearsAutoAssociationAndDisablesAutoReconnect() = runBlocking {
        val ds = newDataStore("replace_account")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 55L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "old_auto_token",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = 1L,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )
        assertTrue(sm.metaByProvider.value[55L]!!.autoLinked)
        assertTrue(sm.metaByProvider.value[55L]!!.autoReconnectEnabled)

        sm.recordAccountLinked(
            providerId = 55L,
            email = "otherperson@gmail.com",
            authMethod = StremioAuthMethod.QR_CODE,
            authKey = "different_account_token",
            addons = emptyList(),
            autoAssociation = null,
            preserveExistingAutoAssociation = false,
        )

        val meta = sm.metaByProvider.value[55L]!!
        assertEquals("otherperson@gmail.com", meta.email)
        assertEquals(StremioAuthMethod.QR_CODE, meta.authMethod)
        assertFalse(meta.autoLinked)
        assertFalse(meta.autoReconnectEnabled)
        assertNull(meta.associatedPlaylistId)
        assertNull(meta.associatedPlaylistCredentialDigest)
    }

    // 15. Automatic reconnection switch persistence & connection card status display
    @Test
    fun autoReconnectSwitchPersistsAcrossReloadAndConnectionCardDisplaysStatus(): Unit = runBlocking {
        val ds = newDataStore("switch_persist")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 60L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "valid_key",
            addons = emptyList(),
            autoAssociation = StremioAutoAssociation(
                playlistProviderId = 3L,
                playlistCredentialDigest = StremioSessionManager.playlistCredentialDigest("https://panel.example.com", "billy", "pw")!!,
                verifiedIdentity = "billy@matflixstreaming.co.uk",
                autoReconnectEnabled = true,
            ),
        )
        assertTrue(sm.metaByProvider.value[60L]!!.autoReconnectEnabled)

        sm.setAutoReconnectEnabled(60L, false)
        val reloaded = StremioSessionManager(ds, xtreamJson())
        reloaded.ensureLoaded()
        assertFalse(reloaded.metaByProvider.value[60L]!!.autoReconnectEnabled)
        assertTrue(reloaded.metaByProvider.value[60L]!!.autoLinked)

        val recoveryAttempts = AtomicInteger(0)
        reloaded.setAutoReconnectHandler { _, _, _, _ ->
            recoveryAttempts.incrementAndGet()
            StremioAutoRecoveryResult.Recovered("should_not_run", "billy@matflixstreaming.co.uk")
        }
        val session = reloaded.captureSession(60L, "valid_key")
        val outcome = reloaded.confirmAndReportError(
            providerId = 60L,
            providerName = "Stremio",
            authKey = "valid_key",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = session.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, outcome)
        assertEquals(0, recoveryAttempts.get())

        val provider = stremioProvider(id = 60L, username = "billy@matflixstreaming.co.uk", password = "valid_key")
        val meta = reloaded.metaByProvider.value[60L]
        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                StremioConnectionCard(
                    provider = provider,
                    meta = meta,
                    status = StremioConnectionStatus.RECONNECTING,
                    isDirectOnly = false,
                    fallbackSettingOn = true,
                    testing = false,
                    testMessage = null,
                    onTestConnection = {},
                    onReconnect = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("stremio_status_badge_60").assertIsDisplayed()
        composeRule.onNodeWithText("Matflix TV (automatic)").assertIsDisplayed()
    }

    // 16. Isolation of Stremio authentication failures from IPTV playback
    @Test
    fun stremioAuthFailureNeverInterruptsActiveIptvPlayback() = runBlocking {
        val ds = newDataStore("iptv_isolation")
        val sm = StremioSessionManager(ds, xtreamJson())
        sm.recordAccountLinked(
            providerId = 70L,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            authKey = "expired_bg_key",
            addons = emptyList(),
        )
        val session = sm.captureSession(70L, "expired_bg_key")
        val outcome = sm.confirmAndReportError(
            providerId = 70L,
            providerName = "Stremio",
            authKey = "expired_bg_key",
            operation = "addonCollectionGet",
            error = StremioException(1, "Session does not exist"),
            userInitiated = false,
            fallbackAllowed = true,
            expectedGeneration = session.generation,
            confirmAuth = { throw StremioException(1, "Session does not exist") },
        )
        assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, outcome)
        val prompt = sm.prompt.value
        assertNotNull(prompt)
        assertFalse(prompt!!.urgent)

        assertFalse(shouldShowStremioSessionPrompt(prompt, Screen.Player("Sky Sports Main Event", live = true)))
        assertFalse(shouldShowStremioSessionPrompt(prompt, Screen.MultiWatch))
    }
}
