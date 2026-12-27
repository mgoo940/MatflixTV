package com.matflixtv.app.data.addons

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.matflixtv.app.data.db.ProviderDao
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.PosterSource
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.source.StremioAuth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BetterPostersTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val http = OkHttpClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private fun newPrefs(name: String) =
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.newFolder(), "$name.preferences_pb") }

    private fun stremioProvider() = ProviderEntity(
        id = 10L,
        name = "Stremio",
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = "",
        password = "AUTH_KEY",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
    )

    private fun betterPostersManifestJson() =
        """{"id":"org.betterposters","name":"BetterPosters","types":["movie","series"],"idPrefixes":["tt"],"resources":["meta"],"catalogs":[]}"""

    @Test
    fun titleMatcherStripsTagsExtractsYearAndPicksBestCinemetaMatch() {
        val parsed = TitleMatcher.parse("[UK] 4K | The Matrix (1999) HDR HEVC", explicitYear = null)
        assertEquals("the matrix", parsed.normalizedTitle)
        assertEquals(1999, parsed.year)

        val candidates = listOf(
            MetaCandidate(id = "tt0234215", type = "movie", name = "The Matrix Reloaded", year = 2003),
            MetaCandidate(id = "tt0133093", type = "movie", name = "The Matrix", year = 1999),
        )
        assertEquals("tt0133093", TitleMatcher.pickBestMatch(parsed, Kind.MOVIE, candidates))
    }

    @Test
    fun discoversBetterPostersResolvesPosterRespectsSettingAndInvalidatesBrokenUrl() = runBlocking {
        var baseUrl = ""
        val metaCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/addonCollectionGet" -> MockResponse().setBody(
                        """{"result":{"addons":[{"transportUrl":"$baseUrl/bp/manifest.json","manifest":${betterPostersManifestJson()}}]}}""",
                    )
                    path == "/bp/meta/movie/tt0133093.json" -> {
                        metaCalls.incrementAndGet()
                        MockResponse().setBody("""{"meta":{"id":"tt0133093","poster":"https://images.btttr.cc/tt0133093.jpg"}}""")
                    }
                    path.startsWith("/cinemeta/catalog/movie/top/search") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt0133093","type":"movie","name":"The Matrix","releaseInfo":"1999"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        baseUrl = server.url("").toString().trimEnd('/')

        val prefs = newPrefs("bp_core")
        val settings = SettingsRepository(prefs)
        settings.update { it.copy(posterSource = PosterSource.BETTER_POSTERS_FIRST) }
        val providerDao = FakeProviderDao(listOf(stremioProvider()))
        val stremioAuth = StremioAuth(http, json, api = baseUrl, link = baseUrl)
        val repo = BetterPostersRepository(
            cacheDir = tmp.newFolder("cache_core"),
            providerDao = providerDao,
            stremioAuth = stremioAuth,
            http = http,
            settings = settings,
            json = json,
            scope = scope,
            cinemetaManifestUrl = "$baseUrl/cinemeta/manifest.json",
            discoveryRefreshMs = 60_000L,
            discoveryRetryMs = 60_000L,
        )

        val detected = withTimeout(5_000) { repo.state.first { it.status == BetterPostersStatus.DETECTED } }
        assertTrue(detected.active)

        // Direct IMDb lookup + cache hit
        val url = repo.resolvePoster(Kind.MOVIE, "tt0133093", "The Matrix", 1999)
        assertEquals("https://images.btttr.cc/tt0133093.jpg", url)
        assertEquals(url, repo.resolvePoster(Kind.MOVIE, "tt0133093", "The Matrix", 1999))
        assertEquals(1, metaCalls.get())

        // Title-only resolution via Cinemeta search -> BetterPosters
        assertEquals(url, repo.resolvePoster(Kind.MOVIE, "xtream_42", "[4K] The Matrix (1999)", 1999))

        // Failed image URL is marked broken and bypassed
        repo.markImageFailed(url!!)
        assertNull(repo.resolvePoster(Kind.MOVIE, "tt0133093", "The Matrix", 1999))

        // Switching PosterSource to PLAYLIST_ONLY disables BetterPosters without error
        settings.update { it.copy(posterSource = PosterSource.PLAYLIST_ONLY) }
        val disabled = withTimeout(5_000) { repo.state.first { it.source == PosterSource.PLAYLIST_ONLY } }
        assertFalse(disabled.active)
    }

    @Test
    fun periodicDiscoveryDetectsBetterPostersInstalledLaterWithoutRestart() = runBlocking {
        val installBetterPosters = AtomicBoolean(false)
        var baseUrl = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/addonCollectionGet" -> {
                        val addons = if (installBetterPosters.get()) {
                            """[{"transportUrl":"$baseUrl/bp/manifest.json","manifest":${betterPostersManifestJson()}}]"""
                        } else "[]"
                        MockResponse().setBody("""{"result":{"addons":$addons}}""")
                    }
                    path == "/bp/meta/movie/tt0133093.json" ->
                        MockResponse().setBody("""{"meta":{"id":"tt0133093","poster":"https://images.btttr.cc/auto/tt0133093.jpg"}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        baseUrl = server.url("").toString().trimEnd('/')

        val prefs = newPrefs("bp_periodic")
        val settings = SettingsRepository(prefs)
        settings.update { it.copy(posterSource = PosterSource.BETTER_POSTERS_FIRST) }
        val providerDao = FakeProviderDao(listOf(stremioProvider()))
        val stremioAuth = StremioAuth(http, json, api = baseUrl, link = baseUrl)
        val repo = BetterPostersRepository(
            cacheDir = tmp.newFolder("cache_periodic"),
            providerDao = providerDao,
            stremioAuth = stremioAuth,
            http = http,
            settings = settings,
            json = json,
            scope = scope,
            cinemetaManifestUrl = "$baseUrl/cinemeta/manifest.json",
            discoveryRefreshMs = 80L,
            discoveryRetryMs = 50L,
        )

        val initial = withTimeout(5_000) { repo.state.first { it.status == BetterPostersStatus.NOT_INSTALLED } }
        assertFalse(initial.active)
        assertNull(repo.resolvePoster(Kind.MOVIE, "tt0133093", "The Matrix", 1999))

        installBetterPosters.set(true)
        val detected = withTimeout(3_000) { repo.state.first { it.status == BetterPostersStatus.DETECTED } }
        assertTrue(detected.active)
        assertTrue(detected.generation > initial.generation)
        assertEquals(
            "https://images.btttr.cc/auto/tt0133093.jpg",
            repo.resolvePoster(Kind.MOVIE, "tt0133093", "The Matrix", 1999),
        )
    }

    @Test
    fun iptvPlaylistTitlesUseLiteralSearchEqualsResolveNumericIdsAndDiscardV1NegativeCache() = runBlocking {
        var baseUrl = ""
        val seenCinemetaPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/addonCollectionGet" -> MockResponse().setBody(
                        """{"result":{"addons":[{"transportUrl":"$baseUrl/bp/manifest.json","manifest":${betterPostersManifestJson()}}]}}""",
                    )
                    path.startsWith("/cinemeta/catalog/movie/top/search=") -> {
                        seenCinemetaPaths += path
                        when {
                            path.contains("The%20Dark%20Knight") -> MockResponse().setBody(
                                """{"metas":[{"id":"tt0468569","type":"movie","name":"The Dark Knight","releaseInfo":"2008","poster":"https://cinemeta.example/do-not-use.jpg"}]}""",
                            )
                            path.contains("Dune") -> MockResponse().setBody(
                                """{"metas":[{"id":"tt0087182","type":"movie","name":"Dune","releaseInfo":"1984"},{"id":"tt1160419","type":"movie","name":"Dune","releaseInfo":"2021"}]}""",
                            )
                            else -> MockResponse().setBody("""{"metas":[]}""")
                        }
                    }
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> {
                        seenCinemetaPaths += path
                        MockResponse().setBody(
                            """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013","poster":"https://cinemeta.example/series-do-not-use.jpg"}]}""",
                        )
                    }
                    path == "/bp/meta/movie/tt0468569.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0468569","poster":"https://images.btttr.cc/tt0468569.jpg"}}""",
                    )
                    path == "/bp/meta/series/tt0903747.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0903747","poster":"https://images.btttr.cc/tt0903747.jpg"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        baseUrl = server.url("").toString().trimEnd('/')

        val cacheDir = tmp.newFolder("cache_iptv")
        // Seed a stale v1 disk cache containing a poisoned negative IMDb miss for The Dark Knight.
        File(cacheDir, "better_posters_cache.json").writeText(
            """{"version":1,"configFingerprint":"old","imdb":{"movie|the dark knight|2008":{"value":null,"updatedAt":${System.currentTimeMillis()}}},"posters":{}}""",
        )

        val prefs = newPrefs("bp_iptv")
        val settings = SettingsRepository(prefs)
        settings.update { it.copy(posterSource = PosterSource.BETTER_POSTERS_FIRST) }
        val repo = BetterPostersRepository(
            cacheDir = cacheDir,
            providerDao = FakeProviderDao(listOf(stremioProvider())),
            stremioAuth = StremioAuth(http, json, api = baseUrl, link = baseUrl),
            http = http,
            settings = settings,
            json = json,
            scope = scope,
            cinemetaManifestUrl = "$baseUrl/cinemeta/manifest.json",
            discoveryRefreshMs = 60_000L,
            discoveryRetryMs = 60_000L,
        )

        withTimeout(5_000) { repo.state.first { it.status == BetterPostersStatus.DETECTED } }

        // Numeric Xtream movie ID + dot-separated IPTV title resolves via Cinemeta (literal search=) -> BetterPosters (NOT Cinemeta poster)
        val moviePoster = repo.resolvePoster(Kind.MOVIE, "123456", "MOVIES | The.Dark.Knight.2008.1080p.BluRay", year = null)
        assertEquals("https://images.btttr.cc/tt0468569.jpg", moviePoster)

        // Numeric Xtream series ID + underscore/prefixed title resolves via Cinemeta -> BetterPosters
        val seriesPoster = repo.resolvePoster(Kind.SERIES, "98765", "UK | Breaking_Bad_(2008)_4K", year = null)
        assertEquals("https://images.btttr.cc/tt0903747.jpg", seriesPoster)

        // Ambiguous title without year returns null so original playlist poster is preserved
        assertNull(repo.resolvePoster(Kind.MOVIE, "55555", "Dune", year = null))

        assertTrue("Cinemeta requests must use literal search= path syntax", seenCinemetaPaths.isNotEmpty())
        assertTrue(seenCinemetaPaths.none { it.contains("search%3D", ignoreCase = true) })
    }

    @Test
    fun playlistArtworkDefaultAvoidsBetterPostersRequestsAndCancelsInFlightOnSwitch() = runBlocking {
        var baseUrl = ""
        val totalRequests = AtomicInteger(0)
        val slowLookupStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                totalRequests.incrementAndGet()
                val path = request.path.orEmpty()
                return when (path) {
                    "/api/addonCollectionGet" -> MockResponse().setBody(
                        """{"result":{"addons":[{"transportUrl":"$baseUrl/bp/manifest.json","manifest":${betterPostersManifestJson()}}]}}""",
                    )
                    "/bp/meta/movie/tt9999999.json" -> {
                        slowLookupStarted.complete(Unit)
                        MockResponse()
                            .setBodyDelay(3_000, java.util.concurrent.TimeUnit.MILLISECONDS)
                            .setBody("""{"meta":{"id":"tt9999999","poster":"https://images.btttr.cc/tt9999999.jpg"}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        baseUrl = server.url("").toString().trimEnd('/')

        val prefs = newPrefs("bp_default_playlist")
        val settings = SettingsRepository(prefs)
        val repo = BetterPostersRepository(
            cacheDir = tmp.newFolder("cache_default_playlist"),
            providerDao = FakeProviderDao(listOf(stremioProvider())),
            stremioAuth = StremioAuth(http, json, api = baseUrl, link = baseUrl),
            http = http,
            settings = settings,
            json = json,
            scope = scope,
            cinemetaManifestUrl = "$baseUrl/cinemeta/manifest.json",
            discoveryRefreshMs = 60_000L,
            discoveryRetryMs = 60_000L,
        )

        // With default Playlist Artwork selected, no BetterPosters discovery or lookups occur.
        kotlinx.coroutines.delay(150)
        assertEquals(PosterSource.PLAYLIST_ONLY, repo.state.value.source)
        assertFalse(repo.state.value.active)
        assertNull(repo.resolvePoster(Kind.MOVIE, "tt9999999", "Slow Movie", 2025))
        assertEquals("Expected zero network calls while Playlist Artwork is selected", 0, totalRequests.get())

        // Manually switching to BetterPosters activates discovery without needing a playlist refresh.
        val genBeforeEnable = repo.state.value.generation
        settings.update { it.copy(posterSource = PosterSource.BETTER_POSTERS_FIRST) }
        val detected = withTimeout(5_000) { repo.state.first { it.active } }
        assertTrue(detected.generation > genBeforeEnable)

        // Start a slow lookup, then switch back to Playlist Artwork: in-flight request is cancelled cleanly.
        val lookupJob = async(Dispatchers.IO) {
            repo.resolvePoster(Kind.MOVIE, "tt9999999", "Slow Movie", 2025)
        }
        withTimeout(3_000) { slowLookupStarted.await() }
        val genBeforeDisable = repo.state.value.generation
        settings.update { it.copy(posterSource = PosterSource.PLAYLIST_ONLY) }
        val disabled = withTimeout(5_000) { repo.state.first { it.source == PosterSource.PLAYLIST_ONLY } }
        assertFalse(disabled.active)
        assertTrue(disabled.generation > genBeforeDisable)
        assertNull(withTimeout(2_000) { lookupJob.await() })
        assertEquals(0, repo.inFlightCount())
    }

    private class FakeProviderDao(initial: List<ProviderEntity>) : ProviderDao() {
        private val flow = MutableStateFlow(initial)
        override suspend fun insertRaw(p: ProviderEntity): Long { flow.value = flow.value + p; return p.id }
        override suspend fun updateRaw(p: ProviderEntity) { flow.value = flow.value.map { if (it.id == p.id) p else it } }
        override suspend fun getRaw(id: Long): ProviderEntity? = flow.value.firstOrNull { it.id == id }
        override fun observeRaw(id: Long): Flow<ProviderEntity?> = MutableStateFlow(flow.value.firstOrNull { it.id == id })
        override fun observeAllRaw(): Flow<List<ProviderEntity>> = flow
        override suspend fun allRaw(): List<ProviderEntity> = flow.value
        override suspend fun delete(p: ProviderEntity) { flow.value = flow.value.filterNot { it.id == p.id } }
        override suspend fun ids(): List<Long> = flow.value.map { it.id }
        override suspend fun liveIds(): List<Long> = emptyList()
        override suspend fun setNameStrip(id: Long, s: String) = Unit
        override suspend fun setMergeOn(id: Long, on: Boolean) = Unit
        override suspend fun setCatchUpOffset(id: Long, minutes: Int) = Unit
        override suspend fun setCategoryStrip(id: Long, s: String) = Unit
        override suspend fun setContentOff(id: Long, s: String) = Unit
        override suspend fun setEnabled(id: Long, on: Boolean) = Unit
        override suspend fun setLastSync(id: Long, t: Long) = Unit
        override suspend fun setMaxConnections(id: Long, n: Int?) = Unit
        override suspend fun replaceInChannelUrls(pid: Long, from: String, to: String) = Unit
        override suspend fun replaceInMovieUrls(pid: Long, from: String, to: String) = Unit
        override suspend fun replaceInEpisodeUrls(pid: Long, from: String, to: String) = Unit
    }
}
