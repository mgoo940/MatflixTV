package com.matflixtv.app.data.source

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.search.StremioSearchRepository
import com.matflixtv.app.data.search.StremioSearchResults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class StremioValidationAndStaleDiscardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        runCatching { server?.shutdown() }
    }

    private fun newPrefs(name: String, scope: CoroutineScope) =
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.newFolder(name), "prefs.preferences_pb") }

    @Test
    fun parseAccountAddonsResponseStrictlyValidatesStructureAndEntries() {
        // Valid populated array
        val valid = parseAccountAddonsResponse(
            json.parseToJsonElement(
                """{"addons":[{"transportUrl":"https://addon.example/manifest.json","manifest":{"id":"com.example","name":"Example","resources":["stream"],"types":["movie"]}}]}""",
            ),
        )
        assertEquals(1, valid.size)
        assertEquals("com.example", valid.single().id)

        // Genuine empty array is authoritative
        val empty = parseAccountAddonsResponse(json.parseToJsonElement("""{"addons":[]}"""))
        assertTrue(empty.isEmpty())

        // Invalid shapes must throw StremioMalformedResponseException and never classify as session expiry
        val invalidPayloads = listOf(
            """null""",
            """[]""",
            """{}""",
            """{"addons":null}""",
            """{"addons":"not-an-array"}""",
            """{"addons":{}}""",
            """{"addons":["string-entry"]}""",
            """{"addons":[{"transportUrl":"","manifest":{"id":"com.example"}}]}""",
            """{"addons":[{"transportUrl":"not-a-url","manifest":{"id":"com.example"}}]}""",
            """{"addons":[{"transportUrl":"https://addon.example/manifest.json"}]}""",
            """{"addons":[{"transportUrl":"https://addon.example/manifest.json","manifest":null}]}""",
            """{"addons":[{"transportUrl":"https://addon.example/manifest.json","manifest":{"id":""}}]}""",
            // Partially corrupted: first entry valid, second entry missing manifest id
            """{"addons":[{"transportUrl":"https://a.example/manifest.json","manifest":{"id":"com.a"}},{"transportUrl":"https://b.example/manifest.json","manifest":{}}]}""",
        )
        for (payload in invalidPayloads) {
            var caught: Throwable? = null
            try {
                parseAccountAddonsResponse(json.parseToJsonElement(payload))
            } catch (t: Throwable) {
                caught = t
            }
            assertTrue("Expected StremioMalformedResponseException for $payload, got $caught", caught is StremioMalformedResponseException)
            assertFalse("Malformed payload must never classify as session expiry: $payload", isStremioSessionExpiredError(caught))
        }
    }

    @Test
    fun malformedAddonResponsesPreserveEncryptedCacheWhileGenuineEmptyClearsIt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val responseBody = AtomicReference<String>()
        val srv = MockWebServer()
        server = srv
        val base = srv.url("").toString().trimEnd('/')
        val validManifest = """{"id":"com.test.stream","name":"Test Stream","types":["movie"],"resources":["stream"],"catalogs":[]}"""
        val addonUrl = "$base/addon/manifest.json"
        responseBody.set("""{"result":{"addons":[{"transportUrl":"$addonUrl","manifest":$validManifest}]}}""")

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/addonCollectionGet" -> MockResponse().setBody(responseBody.get())
                "/addon/manifest.json" -> MockResponse().setBody(validManifest)
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            val sm = StremioSessionManager(
                prefs = newPrefs("malformed_cache", scope),
                encrypt = { "enc:$it" },
                decrypt = { it.removePrefix("enc:") },
            )
            val auth = StremioAuth(http, json, api = base, link = base)
            val providerId = 10L
            val authKey = "valid-key-1"

            // Step 1: Valid response populates encrypted cache
            val initial = auth.addons(authKey)
            assertTrue(sm.recordAuthSuccess(providerId, authKey, addons = initial))
            assertEquals(listOf(addonUrl), sm.getCachedAddonUrls(providerId))

            // Step 2: Missing addons, null addons, non-array addons, partial corruption all preserve cache & session
            val malformedResponses = listOf(
                """{"result":{}}""",
                """{"result":{"addons":null}}""",
                """{"result":{"addons":"corrupted"}}""",
                """{"result":{"addons":[{"transportUrl":"$addonUrl","manifest":$validManifest},{"transportUrl":"","manifest":{"id":"broken"}}]}}""",
            )
            for (bad in malformedResponses) {
                responseBody.set(bad)
                val source = StremioSource(
                    authKey = authKey,
                    skip = emptySet(),
                    auth = auth,
                    http = http,
                    json = json,
                    providerId = providerId,
                    sessionManager = sm,
                )
                val streamResult = source.streamsResult("${STREMIO_PLAY}movie/tt0133093", userInitiated = false)
                assertTrue(streamResult is StremioStreamResult.Failure)
                assertEquals(
                    StremioStreamFailureReason.AUTH_UNAVAILABLE,
                    (streamResult as StremioStreamResult.Failure).reason,
                )
                assertFalse(sm.isInvalidated(providerId, authKey))
                assertEquals(listOf(addonUrl), sm.getCachedAddonUrls(providerId))
            }

            // Step 3: Genuine empty addons: [] clears encrypted cache
            responseBody.set("""{"result":{"addons":[]}}""")
            val emptyAddons = auth.addons(authKey)
            assertTrue(emptyAddons.isEmpty())
            assertTrue(sm.recordAuthSuccess(providerId, authKey, addons = emptyAddons))
            assertTrue(sm.getCachedAddonUrls(providerId).isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun outdatedRequestsAfterReconnectRemovalAndDirectAddonDeletionAreDiscardedCompletely() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val enteredOldAuth = CountDownLatch(1)
        val releaseOldAuth = CountDownLatch(1)
        val enteredDirect = CountDownLatch(1)
        val releaseDirect = CountDownLatch(1)
        val enteredStream = CountDownLatch(1)
        val releaseStream = CountDownLatch(1)

        val srv = MockWebServer()
        server = srv
        val base = srv.url("").toString().trimEnd('/')
        val oldAddonUrl = "$base/old-addon/manifest.json"
        val newAddonUrl = "$base/new-addon/manifest.json"
        val oldManifest = """{"id":"com.old","name":"Old Addon","types":["movie"],"resources":["stream"],"catalogs":[]}"""
        val newManifest = """{"id":"com.new","name":"New Addon","types":["movie"],"resources":["stream"],"catalogs":[]}"""

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/addonCollectionGet" -> {
                    val body = request.body.readUtf8()
                    if (body.contains("old-token")) {
                        enteredOldAuth.countDown()
                        releaseOldAuth.await(5, TimeUnit.SECONDS)
                        MockResponse().setBody("""{"result":{"addons":[{"transportUrl":"$oldAddonUrl","manifest":$oldManifest}]}}""")
                    } else {
                        MockResponse().setBody("""{"result":{"addons":[{"transportUrl":"$newAddonUrl","manifest":$newManifest}]}}""")
                    }
                }
                "/old-addon/manifest.json" -> {
                    enteredDirect.countDown()
                    releaseDirect.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody(oldManifest)
                }
                "/new-addon/manifest.json" -> MockResponse().setBody(newManifest)
                "/new-addon/stream/movie/tt0133093.json" -> {
                    enteredStream.countDown()
                    releaseStream.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"streams":[{"name":"Stream","url":"https://cdn.example/video.mp4"}]}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            val sm = StremioSessionManager(
                prefs = newPrefs("stale_discard", scope),
                encrypt = { "enc:$it" },
                decrypt = { it.removePrefix("enc:") },
            )
            val auth = StremioAuth(http, json, api = base, link = base)
            val providerId = 20L
            sm.recordAccountLinked(providerId, "old@example.com", StremioAuthMethod.QR_CODE, "old-token")

            // 1. In-flight authenticated request superseded by reconnect / account replacement
            val oldSource = StremioSource(
                authKey = "old-token",
                skip = emptySet(),
                auth = auth,
                http = http,
                json = json,
                providerId = providerId,
                sessionManager = sm,
            )
            val oldDeferred = async(Dispatchers.IO) {
                runCatching { oldSource.vodCategories() }
            }
            assertTrue(enteredOldAuth.await(5, TimeUnit.SECONDS))

            // Account is replaced with new-token while old request is in flight
            val newAddons = auth.addons("new-token")
            sm.recordAccountLinked(providerId, "new@example.com", StremioAuthMethod.QR_CODE, "new-token", addons = newAddons)
            releaseOldAuth.countDown()

            val oldOutcome = oldDeferred.await()
            assertTrue("Expected StremioStaleSessionException, got $oldOutcome", oldOutcome.exceptionOrNull() is StremioStaleSessionException)
            assertEquals(listOf(newAddonUrl), sm.getCachedAddonUrls(providerId))
            assertEquals("new@example.com", sm.accountMeta(providerId)?.email)

            // 2. In-flight stream resolution superseded by provider removal discards streams (throws StremioStaleSessionException, NOT failure)
            val streamSource = StremioSource(
                authKey = "new-token",
                skip = emptySet(),
                auth = auth,
                http = http,
                json = json,
                providerId = providerId,
                sessionManager = sm,
            )
            val streamDeferred = async(Dispatchers.IO) {
                runCatching { streamSource.streamsResult("${STREMIO_PLAY}movie/tt0133093") }
            }
            assertTrue(enteredStream.await(5, TimeUnit.SECONDS))
            sm.clearAccountData(providerId)
            releaseStream.countDown()

            val streamOutcome = streamDeferred.await()
            assertTrue("Expected StremioStaleSessionException, got $streamOutcome", streamOutcome.exceptionOrNull() is StremioStaleSessionException)
            assertNull(sm.accountMeta(providerId))

            // 3. In-flight standalone DIRECT_ADDONS request after provider removal cannot resurrect metadata
            val directProviderId = 21L
            assertTrue(sm.recordDirectAddons(directProviderId, emptyList(), isExplicitLink = true))
            val directSource = StremioSource(
                authKey = STREMIO_ADDONS + oldAddonUrl,
                skip = emptySet(),
                auth = auth,
                http = http,
                json = json,
                providerId = directProviderId,
                sessionManager = sm,
            )
            val directDeferred = async(Dispatchers.IO) {
                runCatching { directSource.vodCategories() }
            }
            assertTrue(enteredDirect.await(5, TimeUnit.SECONDS))
            sm.clearAccountData(directProviderId)
            releaseDirect.countDown()

            val directOutcome = directDeferred.await()
            assertTrue("Expected StremioStaleSessionException, got $directOutcome", directOutcome.exceptionOrNull() is StremioStaleSessionException)
            assertNull("Removed direct-addon provider must never be resurrected", sm.accountMeta(directProviderId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun confirmedExpiredSessionStillUsesDirectAddonFallbackWhenEnabled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val srv = MockWebServer()
        server = srv
        val base = srv.url("").toString().trimEnd('/')
        val addonUrl = "$base/fallback/manifest.json"
        val manifest = """{"id":"com.fb","name":"Fallback Stream","types":["movie"],"resources":["stream"],"catalogs":[]}"""

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/addonCollectionGet", "/api/getUser" ->
                    MockResponse().setBody("""{"error":{"code":1,"message":"Session does not exist"}}""")
                "/fallback/manifest.json" -> MockResponse().setBody(manifest)
                "/fallback/stream/movie/tt0133093.json" ->
                    MockResponse().setBody("""{"streams":[{"name":"Direct HD","url":"https://cdn.example/matrix.mp4"}]}""")
                else -> MockResponse().setResponseCode(404)
            }
        }

        try {
            val sm = StremioSessionManager(
                prefs = newPrefs("fallback_still_works", scope),
                encrypt = { "enc:$it" },
                decrypt = { it.removePrefix("enc:") },
            )
            val auth = StremioAuth(http, json, api = base, link = base)
            val providerId = 30L
            val cachedAddon = StremioAddon.of(addonUrl, json.parseToJsonElement(manifest))
            sm.recordAccountLinked(providerId, "u@example.com", StremioAuthMethod.QR_CODE, "expired-key", addons = listOf(cachedAddon))

            val source = StremioSource(
                authKey = "expired-key",
                skip = emptySet(),
                auth = auth,
                http = http,
                json = json,
                providerId = providerId,
                sessionManager = sm,
                allowAddonFallback = { true },
            )
            val res = source.streamsResult("${STREMIO_PLAY}movie/tt0133093", userInitiated = true)
            assertTrue(res is StremioStreamResult.Success)
            val ok = res as StremioStreamResult.Success
            assertTrue(ok.fallbackActive)
            assertEquals("https://cdn.example/matrix.mp4", ok.streams.single().second)
            assertTrue(sm.isFallbackActive(providerId))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stremioSearchRepositoryDiscardsInFlightResultsWhenSessionChangesMidSearch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val enteredCatalog = CountDownLatch(1)
        val releaseCatalog = CountDownLatch(1)
        val srv = MockWebServer()
        server = srv
        val base = srv.url("").toString().trimEnd('/')
        val addonUrl = "$base/cinemeta/manifest.json"
        val manifest = """{"id":"com.linvo.cinemeta","name":"Cinemeta","types":["movie"],"resources":["catalog"],"catalogs":[{"type":"movie","id":"top","name":"Top","extra":[{"name":"search","isRequired":false}]}]}"""

        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/api/addonCollectionGet" ->
                    MockResponse().setBody("""{"result":{"addons":[{"transportUrl":"$addonUrl","manifest":$manifest}]}}""")
                request.path?.startsWith("/cinemeta/catalog/movie/top/search=") == true -> {
                    enteredCatalog.countDown()
                    releaseCatalog.await(5, TimeUnit.SECONDS)
                    MockResponse().setBody("""{"metas":[{"id":"tt0133093","name":"The Matrix","year":"1999"}]}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()

        try {
            val sm = StremioSessionManager(
                prefs = newPrefs("search_stale", scope),
                encrypt = { "enc:$it" },
                decrypt = { it.removePrefix("enc:") },
            )
            val auth = StremioAuth(http, json, api = base, link = base)
            val providerId = db.providerDao().insert(
                ProviderEntity(
                    name = "Stremio",
                    type = ProviderType.STREMIO,
                    url = "https://api.strem.io",
                    username = "user@example.com",
                    password = "search-key-old",
                    userAgent = null,
                    streamFormat = StreamFormat.TS,
                    epgOverrideUrls = emptyList(),
                    lastSync = null,
                    enabled = true,
                ),
            )
            sm.recordAccountLinked(providerId, "user@example.com", StremioAuthMethod.QR_CODE, "search-key-old")

            val searchRepo = StremioSearchRepository(
                db = db,
                auth = auth,
                http = http,
                json = json,
                cinemetaManifestUrl = addonUrl,
                sessionManager = sm,
            )
            sm.addSessionChangeListener { searchRepo.clearCache() }

            val inFlight = async(Dispatchers.IO) {
                runCatching { searchRepo.search("matrix", activeProviderId = providerId) }
            }
            assertTrue(enteredCatalog.await(5, TimeUnit.SECONDS))

            // Session changes mid-search -> cache invalidated and generation bumped
            sm.onReconnected(providerId, newAuthKey = "search-key-new")
            releaseCatalog.countDown()

            val result = inFlight.await()
            val value = result.getOrNull()
            // Either cancelled or returned EMPTY; must never leak stale hits or populate resultCache
            assertTrue(result.isFailure || value == StremioSearchResults.EMPTY)
            assertEquals(0, searchRepo.cacheStats().second)
        } finally {
            db.close()
            scope.cancel()
        }
    }
}
