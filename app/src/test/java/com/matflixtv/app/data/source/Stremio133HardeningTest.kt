package com.matflixtv.app.data.source

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.stringPreferencesKey
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.support.PerformanceSnapshot
import com.matflixtv.app.data.support.formatPerformanceDiagnostics
import com.matflixtv.app.data.support.scrubLog
import com.matflixtv.app.ui.settings.StremioReconnectIdentityCheck
import com.matflixtv.app.ui.settings.evaluateStremioReconnectIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Stremio133HardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        runCatching { server?.shutdown() }
    }

    private fun newPrefs(name: String, scope: CoroutineScope) =
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.newFolder(name), "prefs.preferences_pb") }

    @Test
    fun automaticReconnectIdentityVerificationDetectsMatchMismatchLegacyAndUnverified() {
        assertEquals(
            StremioReconnectIdentityCheck.MATCHED,
            evaluateStremioReconnectIdentity("User@Example.COM", "  user@example.com "),
        )
        assertEquals(
            StremioReconnectIdentityCheck.MISMATCH,
            evaluateStremioReconnectIdentity("alice@example.com", "bob@example.com"),
        )
        assertEquals(
            StremioReconnectIdentityCheck.CONFIRM_LEGACY,
            evaluateStremioReconnectIdentity(null, "alice@example.com"),
        )
        assertEquals(
            StremioReconnectIdentityCheck.CONFIRM_LEGACY,
            evaluateStremioReconnectIdentity("   ", "alice@example.com"),
        )
        assertEquals(
            StremioReconnectIdentityCheck.UNVERIFIED,
            evaluateStremioReconnectIdentity("alice@example.com", null),
        )
    }

    @Test
    fun sessionExpiryConfirmationIsBoundedDeduplicatedAndPreservesSessionOnTransientFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manager = StremioSessionManager(prefs = newPrefs("confirm_dedup", scope))
            val key = "auth_key_dedup_998877"
            manager.recordAccountLinked(
                providerId = 1L,
                email = "user@example.com",
                authMethod = StremioAuthMethod.QR_CODE,
                authKey = key,
                addons = emptyList(),
            )

            // 1. Transient failure during confirmation keeps session valid (never invalidates)
            val transientCalls = AtomicInteger(0)
            val transientOutcome = manager.confirmAndReportError(
                providerId = 1L,
                providerName = "Stremio",
                authKey = key,
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                confirmAuth = {
                    transientCalls.incrementAndGet()
                    throw IOException("temporary socket reset")
                },
            )
            assertEquals(StremioAuthConfirmOutcome.TRANSIENT_UNAVAILABLE, transientOutcome)
            assertEquals(1, transientCalls.get())
            assertFalse("Transient confirmation failure must NOT invalidate session", manager.isInvalidated(1L, key))
            assertTrue(manager.accountMeta(1L)?.temporarilyUnavailable == true)

            // 2. Concurrent callers encountering explicit invalid-session error deduplicate to ONE confirmAuth request
            val confirmCalls = AtomicInteger(0)
            val outcomes = (1..5).map {
                async {
                    manager.confirmAndReportError(
                        providerId = 1L,
                        providerName = "Stremio",
                        authKey = key,
                        operation = "addonCollectionGet",
                        error = StremioException(1, "Session does not exist"),
                        userInitiated = false,
                        fallbackAllowed = false,
                        confirmAuth = {
                            confirmCalls.incrementAndGet()
                            delay(80)
                            throw StremioException(1, "Session does not exist")
                        },
                    )
                }
            }.awaitAll()
            assertEquals("Concurrent expiry checks must deduplicate to a single confirmation call", 1, confirmCalls.get())
            assertTrue(outcomes.all { it == StremioAuthConfirmOutcome.CONFIRMED_EXPIRED })
            assertTrue(manager.isInvalidated(1L, key))

            // 3. Stale token after reconnect is ignored and cannot invalidate the newly linked token
            val freshKey = "auth_key_fresh_554433"
            manager.recordAccountLinked(
                providerId = 1L,
                email = "user@example.com",
                authMethod = StremioAuthMethod.EMAIL_PASSWORD,
                authKey = freshKey,
                addons = emptyList(),
            )
            assertTrue(manager.isStaleToken(1L, key))
            val staleOutcome = manager.confirmAndReportError(
                providerId = 1L,
                providerName = "Stremio",
                authKey = key,
                operation = "datastoreGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = true,
                fallbackAllowed = true,
                confirmAuth = { error("Must never confirm a stale token") },
            )
            assertEquals(StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN, staleOutcome)
            assertFalse("New token must remain valid", manager.isInvalidated(1L, freshKey))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun encryptedAddonFallbackActivatesOnConfirmedExpiryPausesWatchSyncAndExitsOnReconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs("fallback_enc", scope)
            val manager = StremioSessionManager(
                prefs = prefs,
                encrypt = { plain -> "enc1:" + java.util.Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8)) },
                decrypt = { cipher ->
                    if (cipher.startsWith("enc1:")) {
                        String(java.util.Base64.getDecoder().decode(cipher.removePrefix("enc1:")), Charsets.UTF_8)
                    } else cipher
                },
            )
            val privateAddonUrl = "https://torrentio.example/secret-debrid-key-abc123/manifest.json"
            val authKey = "stremio_live_auth_key_777"
            val addon = StremioAddon(
                id = "com.example.streams",
                name = "Private Streams",
                base = "https://torrentio.example/secret-debrid-key-abc123",
                manifestUrl = privateAddonUrl,
                catalogs = emptyList(),
                searchCatalogs = emptyList(),
                resources = listOf(Triple("stream", setOf("movie"), null)),
            )

            manager.recordAccountLinked(
                providerId = 10L,
                email = "viewer@example.com",
                authMethod = StremioAuthMethod.QR_CODE,
                authKey = authKey,
                addons = listOf(addon),
            )

            // Cached manifest URLs must be encrypted at rest in DataStore (plaintext URL must never appear)
            val snap = prefs.data.first()
            val rawEncrypted = snap[stringPreferencesKey("stremio_addon_urls_enc_10")]
            val rawMeta = snap[stringPreferencesKey("stremio_account_meta_v1")].orEmpty()
            assertNotNull("Expected encrypted add-on cache entry", rawEncrypted)
            assertTrue("Stored manifest cache must carry enc1: ciphertext prefix", rawEncrypted!!.startsWith("enc1:"))
            assertFalse("Plaintext private manifest URL must not be stored unencrypted", rawEncrypted.contains("secret-debrid-key-abc123"))
            assertFalse("Metadata store must never contain private manifest URL", rawMeta.contains("secret-debrid-key-abc123"))
            assertFalse("Metadata store must never contain raw authKey", rawMeta.contains(authKey))
            assertEquals(listOf(privateAddonUrl), manager.getCachedAddonUrls(10L))

            // Confirmed expiry with fallbackAllowed = true activates Direct Add-on Fallback
            val outcome = manager.confirmAndReportError(
                providerId = 10L,
                providerName = "Stremio",
                authKey = authKey,
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                confirmAuth = { throw StremioException(1, "Session does not exist") },
            )
            assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, outcome)
            assertTrue(manager.isFallbackActive(10L))
            val provider = ProviderEntity(
                id = 10L,
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "viewer@example.com",
                password = authKey,
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
            assertEquals(StremioConnectionStatus.FALLBACK_ACTIVE, manager.connectionStatus(provider, fallbackAllowed = true))
            assertEquals(StremioConnectionStatus.SESSION_EXPIRED, manager.connectionStatus(provider, fallbackAllowed = false))

            // Watch-history sync pauses while session is invalidated / fallback is active (zero network calls)
            val syncServer = MockWebServer().also { server = it }
            val syncCalls = AtomicInteger(0)
            syncServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    syncCalls.incrementAndGet()
                    return MockResponse().setBody("""{"result":[]}""")
                }
            }
            syncServer.start()
            val syncAuth = StremioAuth(http, json, api = syncServer.url("").toString().trimEnd('/'))
            val source = StremioSource(
                authKey = authKey,
                skip = emptySet(),
                auth = syncAuth,
                http = http,
                json = json,
                providerId = 10L,
                providerName = "Stremio",
                sessionManager = manager,
                allowAddonFallback = { true },
            )
            assertTrue(source.resumePoints().isEmpty())
            source.reportProgress(
                ProgressReport(
                    kind = Kind.MOVIE,
                    remoteId = "tt0133093",
                    episode = "",
                    positionMs = 5_000L,
                    durationMs = 100_000L,
                    watched = false,
                    title = "The Matrix",
                    poster = null,
                ),
            )
            assertEquals("Watch-history sync must stay paused during fallback", 0, syncCalls.get())

            // Diagnostics and log redaction never leak authKey, email, or private manifest URL
            val diagLines = manager.diagnosticsLines(listOf(provider), fallbackSettingOn = true)
            val diagText = diagLines.joinToString("\n")
            assertFalse(diagText.contains(authKey))
            assertFalse(diagText.contains("viewer@example.com"))
            assertFalse(diagText.contains("secret-debrid-key-abc123"))
            assertTrue(diagText.contains("FALLBACK_ACTIVE"))

            val formatted = formatPerformanceDiagnostics(
                PerformanceSnapshot(
                    heapUsedMb = 40,
                    heapMaxMb = 256,
                    ramAvailMb = 500,
                    ramTotalMb = 1500,
                    lowMemory = false,
                    internalFreeMb = 1024,
                    coilMemUsedMb = 8,
                    coilMemMaxMb = 32,
                    coilDiskUsedMb = 12,
                    timeshiftCacheMb = 0,
                    trimCount = 0,
                    lastTrimLevel = null,
                    searchIndexEntries = 0,
                    searchVodQueries = 0,
                    stremioAddonEntries = 1,
                    stremioResultEntries = 0,
                    unifiedVodGroups = 0,
                    betterPostersImdb = 0,
                    betterPostersUrls = 0,
                    vodPosterFallback = 0,
                    homeEpgResolutions = 0,
                    homeEpgJsonEntries = 0,
                    keptPreviewBitmaps = 0,
                    catalogueSyncBusy = false,
                    epgRefreshBusy = false,
                    invalidatedStremioAccounts = 1,
                    player = null,
                    stremioDiagnostics = diagLines,
                ),
            )
            assertTrue(formatted.contains("FALLBACK_ACTIVE"))
            val scrubbed = scrubLog(
                "Error calling $privateAddonUrl with authKey=$authKey",
                literals = manager.cachedSecretsForRedaction() + authKey,
            )
            assertFalse(scrubbed.contains("secret-debrid-key-abc123"))
            assertFalse(scrubbed.contains(authKey))

            // Reconnecting exits fallback cleanly
            manager.recordAccountLinked(
                providerId = 10L,
                email = "viewer@example.com",
                authMethod = StremioAuthMethod.QR_CODE,
                authKey = "fresh_key_999",
                addons = listOf(addon),
            )
            assertFalse(manager.isFallbackActive(10L))
            assertEquals(
                StremioConnectionStatus.CONNECTED,
                manager.connectionStatus(provider.copy(password = "fresh_key_999"), fallbackAllowed = true),
            )

            // Provider removal wipes encrypted cache and metadata (both in-memory and persisted DataStore)
            manager.clearAccountData(10L)
            assertTrue(manager.getCachedAddonUrls(10L).isEmpty())
            assertEquals(null, manager.accountMeta(10L))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun streamsResultClassifiesExpiredSessionNoPlayableStreamsAndAddonFailures() = runBlocking {
        val mock = MockWebServer().also { server = it }
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/addon-empty/manifest.json" -> MockResponse().setBody(
                    """{"id":"org.empty","name":"Empty","types":["movie"],"resources":["stream"],"catalogs":[]}""",
                )
                "/addon-empty/stream/movie/tt0133093.json" -> MockResponse().setBody("""{"streams":[]}""")
                "/addon-down/manifest.json" -> MockResponse().setBody(
                    """{"id":"org.down","name":"Down","types":["movie"],"resources":["stream"],"catalogs":[]}""",
                )
                "/addon-down/stream/movie/tt0133093.json" -> MockResponse().setResponseCode(503)
                else -> MockResponse().setResponseCode(404)
            }
        }
        mock.start()
        val auth = StremioAuth(http, json, api = mock.url("").toString().trimEnd('/'))

        // 1. Add-on responds cleanly with zero streams -> NO_PLAYABLE_STREAMS
        val emptySrc = StremioSource(
            authKey = STREMIO_ADDONS + mock.url("/addon-empty/manifest.json"),
            skip = emptySet(),
            auth = auth,
            http = http,
            json = json,
        )
        val emptyRes = emptySrc.streamsResult("stremio:movie/tt0133093")
        assertTrue(emptyRes is StremioStreamResult.Failure)
        assertEquals(StremioStreamFailureReason.NO_PLAYABLE_STREAMS, (emptyRes as StremioStreamResult.Failure).reason)

        // 2. Add-on returns HTTP 503 -> ADDON_UNAVAILABLE
        val downSrc = StremioSource(
            authKey = STREMIO_ADDONS + mock.url("/addon-down/manifest.json"),
            skip = emptySet(),
            auth = auth,
            http = http,
            json = json,
        )
        val downRes = downSrc.streamsResult("stremio:movie/tt0133093")
        assertTrue(downRes is StremioStreamResult.Failure)
        assertEquals(StremioStreamFailureReason.ADDON_UNAVAILABLE, (downRes as StremioStreamResult.Failure).reason)

        // 3. Confirmed expired account with fallback disabled -> SESSION_EXPIRED
        val manager = StremioSessionManager()
        manager.reportError(55L, "Stremio", "expired_tok", StremioException(1, "Session does not exist"), userInitiated = false)
        val expiredSrc = StremioSource(
            authKey = "expired_tok",
            skip = emptySet(),
            auth = auth,
            http = http,
            json = json,
            providerId = 55L,
            providerName = "Stremio",
            sessionManager = manager,
            allowAddonFallback = { false },
        )
        val expiredRes = expiredSrc.streamsResult("stremio:movie/tt0133093")
        assertTrue(expiredRes is StremioStreamResult.Failure)
        assertEquals(StremioStreamFailureReason.SESSION_EXPIRED, (expiredRes as StremioStreamResult.Failure).reason)
    }

    @Test
    fun backgroundSyncRoutesAuthErrorsThroughConfirmAndAvoidsRepeatConfirmOrTransientInvalidation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val manager = StremioSessionManager(prefs = newPrefs("bg_sync_confirm", scope))
            val key = "bg_sync_auth_key_123"
            val provider = ProviderEntity(
                id = 77L,
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "bg@example.com",
                password = key,
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
            manager.recordAccountLinked(
                providerId = 77L,
                email = "bg@example.com",
                authMethod = StremioAuthMethod.QR_CODE,
                authKey = key,
                addons = emptyList(),
            )
            val handle = manager.captureSession(77L, key)

            // 1. Network / timeout failure must never call confirmAuth or invalidate session
            val confirmCalls = AtomicInteger(0)
            val netOutcome = com.matflixtv.app.work.CatalogueSyncWorker.handleBackgroundStremioSyncError(
                provider = provider,
                error = IOException("socket timeout"),
                sessionManager = manager,
                fallbackAllowed = true,
                expectedGeneration = handle.generation,
                confirmAuth = { confirmCalls.incrementAndGet(); "bg@example.com" },
            )
            assertEquals(StremioAuthConfirmOutcome.NOT_AUTH_ERROR, netOutcome)
            assertEquals(0, confirmCalls.get())
            assertFalse(manager.isInvalidated(77L, key))

            // 2. Spurious auth error where Stremio confirms session is still valid -> RECOVERED_VALID
            val recoveredOutcome = com.matflixtv.app.work.CatalogueSyncWorker.handleBackgroundStremioSyncError(
                provider = provider,
                error = StremioException(1, "Session does not exist"),
                sessionManager = manager,
                fallbackAllowed = true,
                expectedGeneration = handle.generation,
                confirmAuth = { confirmCalls.incrementAndGet(); "bg@example.com" },
            )
            assertEquals(StremioAuthConfirmOutcome.RECOVERED_VALID, recoveredOutcome)
            assertEquals(1, confirmCalls.get())
            assertFalse("Recovered session must stay valid", manager.isInvalidated(77L, key))

            // 3. Transient failure during confirmation must NOT invalidate session
            val transientOutcome = com.matflixtv.app.work.CatalogueSyncWorker.handleBackgroundStremioSyncError(
                provider = provider,
                error = StremioException(1, "Session does not exist"),
                sessionManager = manager,
                fallbackAllowed = true,
                expectedGeneration = handle.generation,
                confirmAuth = { confirmCalls.incrementAndGet(); throw IOException("temporary 503") },
            )
            assertEquals(StremioAuthConfirmOutcome.TRANSIENT_UNAVAILABLE, transientOutcome)
            assertEquals(2, confirmCalls.get())
            assertFalse(manager.isInvalidated(77L, key))

            // 4. Genuine expiry confirmed by Stremio invalidates session once
            val expiredOutcome = com.matflixtv.app.work.CatalogueSyncWorker.handleBackgroundStremioSyncError(
                provider = provider,
                error = StremioException(1, "Session does not exist"),
                sessionManager = manager,
                fallbackAllowed = false,
                expectedGeneration = handle.generation,
                confirmAuth = { confirmCalls.incrementAndGet(); throw StremioException(1, "Session does not exist") },
            )
            assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, expiredOutcome)
            assertEquals(3, confirmCalls.get())
            assertTrue(manager.isInvalidated(77L, key))

            // 5. Repeat call or StremioSessionExpiredException must NOT repeat confirmAuth
            val repeat1 = com.matflixtv.app.work.CatalogueSyncWorker.handleBackgroundStremioSyncError(
                provider = provider,
                error = StremioSessionExpiredException(77L),
                sessionManager = manager,
                fallbackAllowed = false,
                expectedGeneration = handle.generation,
                confirmAuth = { confirmCalls.incrementAndGet(); throw StremioException(1, "Session does not exist") },
            )
            val repeat2 = com.matflixtv.app.work.CatalogueSyncWorker.handleBackgroundStremioSyncError(
                provider = provider,
                error = StremioException(1, "Session does not exist"),
                sessionManager = manager,
                fallbackAllowed = false,
                expectedGeneration = handle.generation,
                confirmAuth = { confirmCalls.incrementAndGet(); throw StremioException(1, "Session does not exist") },
            )
            assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, repeat1)
            assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, repeat2)
            assertEquals("Already-invalidated session must not repeat confirmation", 3, confirmCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleResponsesAfterReconnectOrRemovalCannotOverwriteNewSessionOrResurrectRemovedProvider() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs("stale_race_guard", scope)
            val manager = StremioSessionManager(
                prefs = prefs,
                encrypt = { "enc1:$it" },
                decrypt = { it.removePrefix("enc1:") },
            )
            val oldAddon = StremioAddon(
                id = "org.old",
                name = "Old Addon",
                base = "https://old.example/addon",
                manifestUrl = "https://old.example/addon/manifest.json",
                catalogs = emptyList(),
                searchCatalogs = emptyList(),
                resources = listOf(Triple("stream", setOf("movie"), null)),
            )
            val newAddon = StremioAddon(
                id = "org.new",
                name = "New Addon",
                base = "https://new.example/addon",
                manifestUrl = "https://new.example/addon/manifest.json",
                catalogs = emptyList(),
                searchCatalogs = emptyList(),
                resources = listOf(Triple("stream", setOf("movie"), null)),
            )

            val oldKey = "old_auth_token_111"
            manager.recordAccountLinked(
                providerId = 20L,
                email = "old@example.com",
                authMethod = StremioAuthMethod.EMAIL_PASSWORD,
                authKey = oldKey,
                addons = listOf(oldAddon),
            )
            val oldHandle = manager.captureSession(20L, oldKey)

            // Reconnect / replace same provider with a fresh account & token
            val newKey = "new_auth_token_222"
            manager.recordAccountLinked(
                providerId = 20L,
                email = "new@example.com",
                authMethod = StremioAuthMethod.QR_CODE,
                authKey = newKey,
                addons = listOf(newAddon),
            )
            val newHandle = manager.captureSession(20L, newKey)
            assertTrue(newHandle.generation > oldHandle.generation)

            // Delayed success & error callbacks from oldHandle must be completely ignored
            val staleSuccessAccepted = manager.recordAuthSuccess(
                providerId = 20L,
                authKey = oldKey,
                email = "old@example.com",
                addons = listOf(oldAddon),
                expectedGeneration = oldHandle.generation,
            )
            assertFalse("Stale auth success from old session must be rejected", staleSuccessAccepted)
            manager.setFallbackActive(20L, true, expectedGeneration = oldHandle.generation)
            manager.recordTransientError(20L, operation = "addonCollectionGet", isAddon = false, expectedGeneration = oldHandle.generation)
            val staleErrOutcome = manager.confirmAndReportError(
                providerId = 20L,
                providerName = "Stremio",
                authKey = oldKey,
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                expectedGeneration = oldHandle.generation,
                confirmAuth = { error("Must never confirm superseded session") },
            )
            assertEquals(StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN, staleErrOutcome)

            // New session metadata and add-ons remain intact
            val metaAfterStale = manager.accountMeta(20L)
            assertEquals("new@example.com", metaAfterStale?.email)
            assertEquals(StremioAuthMethod.QR_CODE, metaAfterStale?.authMethod)
            assertFalse(metaAfterStale?.temporarilyUnavailable == true)
            assertFalse(manager.isFallbackActive(20L))
            assertEquals(listOf(newAddon.manifestUrl), manager.getCachedAddonUrls(20L))

            // Remove/disconnect provider and verify delayed responses from newHandle cannot resurrect it
            manager.clearAccountData(20L)
            assertEquals(null, manager.accountMeta(20L))
            assertEquals(emptyList<String>(), manager.getCachedAddonUrls(20L))

            val resurrected = manager.recordAuthSuccess(
                providerId = 20L,
                authKey = newKey,
                email = "new@example.com",
                addons = listOf(newAddon),
                expectedGeneration = newHandle.generation,
            )
            assertFalse("Delayed success after provider removal must not resurrect state", resurrected)
            val errAfterRemove = manager.confirmAndReportError(
                providerId = 20L,
                providerName = "Stremio",
                authKey = newKey,
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                expectedGeneration = newHandle.generation,
                confirmAuth = { error("Must never confirm removed provider") },
            )
            assertEquals(StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN, errAfterRemove)
            assertEquals(null, manager.accountMeta(20L))
            assertEquals(emptyList<String>(), manager.getCachedAddonUrls(20L))
            val snap = prefs.data.first()
            assertEquals(null, snap[stringPreferencesKey("stremio_addon_urls_enc_20")])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun authoritativeEmptyAddonListReplacesPreviousCacheAndPreventsFalseFallbackActive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs("empty_addons_cache", scope)
            val encrypt: (String) -> String = { "enc1:$it" }
            val decrypt: (String) -> String = { it.removePrefix("enc1:") }
            val manager = StremioSessionManager(prefs = prefs, encrypt = encrypt, decrypt = decrypt)
            val changeEvents = AtomicInteger(0)
            manager.addSessionChangeListener { changeEvents.incrementAndGet() }

            val key = "stremio_key_empty_test"
            val addon = StremioAddon(
                id = "org.streams",
                name = "My Streams",
                base = "https://streams.example/u1",
                manifestUrl = "https://streams.example/u1/manifest.json",
                catalogs = emptyList(),
                searchCatalogs = emptyList(),
                resources = listOf(Triple("stream", setOf("movie"), null)),
            )
            val provider = ProviderEntity(
                id = 30L,
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "clean@example.com",
                password = key,
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )

            manager.recordAccountLinked(30L, "clean@example.com", StremioAuthMethod.QR_CODE, key, listOf(addon))
            val revBefore = manager.sessionRevision.value
            val eventsBefore = changeEvents.get()
            assertEquals(listOf(addon.manifestUrl), manager.getCachedAddonUrls(30L))
            assertNotNull(prefs.data.first()[stringPreferencesKey("stremio_addon_urls_enc_30")])

            // Transient network error preserves existing cached add-ons
            val handle = manager.captureSession(30L, key)
            manager.recordTransientError(30L, operation = "addonCollectionGet", isAddon = false, expectedGeneration = handle.generation)
            assertEquals(listOf(addon.manifestUrl), manager.getCachedAddonUrls(30L))

            // Authoritative authenticated fetch returning emptyList() MUST clear old add-on cache & bump revision
            val accepted = manager.recordAuthSuccess(
                providerId = 30L,
                authKey = key,
                addons = emptyList(),
                expectedGeneration = handle.generation,
            )
            assertTrue(accepted)
            assertEquals(emptyList<String>(), manager.getCachedAddonUrls(30L))
            assertEquals(emptyList<StremioAddonSummary>(), manager.accountMeta(30L)?.addons)
            assertEquals(null, prefs.data.first()[stringPreferencesKey("stremio_addon_urls_enc_30")])
            assertTrue("sessionRevision must increment when authoritative add-on list changes", manager.sessionRevision.value > revBefore)
            assertTrue("sessionChangeListener must fire to invalidate dependent caches", changeEvents.get() > eventsBefore)

            // Confirmed expiry with zero cached add-ons must report SESSION_EXPIRED, NEVER FALLBACK_ACTIVE
            val outcome = manager.confirmAndReportError(
                providerId = 30L,
                providerName = "Stremio",
                authKey = key,
                operation = "addonCollectionGet",
                error = StremioException(1, "Session does not exist"),
                userInitiated = false,
                fallbackAllowed = true,
                expectedGeneration = handle.generation,
                confirmAuth = { throw StremioException(1, "Session does not exist") },
            )
            assertEquals(StremioAuthConfirmOutcome.CONFIRMED_EXPIRED, outcome)
            assertFalse("Fallback must never be active without usable cached add-ons", manager.isFallbackActive(30L))
            assertEquals(StremioConnectionStatus.SESSION_EXPIRED, manager.connectionStatus(provider, fallbackAllowed = true))

            // Fresh manager reloading from DataStore must also never claim FALLBACK_ACTIVE
            val reloaded = StremioSessionManager(prefs = prefs, encrypt = encrypt, decrypt = decrypt)
            reloaded.ensureLoaded()
            assertEquals(emptyList<String>(), reloaded.getCachedAddonUrls(30L))
            assertFalse(reloaded.isFallbackActive(30L))
        } finally {
            scope.cancel()
        }
    }
}
