package com.matflixtv.app.data.search

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.CatalogueSync
import com.matflixtv.app.data.source.PlaylistSource
import com.matflixtv.app.data.source.STREMIO_ADDONS
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.data.source.StremioSource
import com.matflixtv.app.ui.search.StremioSearchState
import com.matflixtv.app.ui.search.stremioSearchFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StremioSearchRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()
    private val recordedPaths = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        server = MockWebServer()
        recordedPaths.clear()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        db.close()
    }

    private fun auth() = StremioAuth(
        http = http,
        json = json,
        api = server.url("/").toString().trimEnd('/'),
        link = server.url("/link").toString(),
    )

    private suspend fun insertStremioProvider(
        password: String? = "KEY",
        enabled: Boolean = true,
        contentOff: String = "",
    ): Long = db.providerDao().insert(
        ProviderEntity(
            name = "Stremio",
            type = ProviderType.STREMIO,
            url = "https://api.strem.io",
            username = "user@example.com",
            password = password,
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
            enabled = enabled,
            contentOff = contentOff,
        ),
    )

    private suspend fun insertIptvProvider(): Long = db.providerDao().insert(
        ProviderEntity(
            name = "Matflix TV",
            type = ProviderType.XTREAM,
            url = "https://iptv.example.com",
            username = "u",
            password = "p",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = System.currentTimeMillis(),
            enabled = true,
        ),
    )

    @Test
    fun searchesCinemetaAndCompatibleAddonsDeduplicatesByImdbAndDoesNotPersistHits() = runTest {
        val cinemetaManifest = """{
            "id":"com.linvo.cinemeta","name":"Cinemeta","types":["movie","series"],"idPrefixes":["tt"],
            "resources":["catalog","meta"],
            "catalogs":[
                {"type":"movie","id":"top","name":"Popular","extra":[{"name":"search"},{"name":"skip"}]},
                {"type":"series","id":"top","name":"Popular","extraSupported":["search"]}
            ]
        }"""
        val tmdbManifest = """{
            "id":"org.community.tmdb","name":"TMDB Addon","types":["movie","series"],
            "resources":["catalog"],
            "catalogs":[
                {"type":"movie","id":"tmdb.search","name":"TMDB Search","extraRequired":["search"]},
                {"type":"series","id":"tmdb.series","name":"TMDB Series","extra":[{"name":"search","isRequired":true}]}
            ]
        }"""
        val brokenManifest = """{
            "id":"org.broken.addon","name":"Broken Addon","types":["movie"],
            "resources":["catalog"],
            "catalogs":[{"type":"movie","id":"broken","name":"Broken","extra":[{"name":"search"}]}]
        }"""

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                recordedPaths += p
                return when (p) {
                    "/api/addonCollectionGet" -> MockResponse().setBody(
                        """{"result":{"addons":[
                            {"transportUrl":"${server.url("/cm/manifest.json")}","manifest":$cinemetaManifest},
                            {"transportUrl":"${server.url("/tmdb/manifest.json")}","manifest":$tmdbManifest},
                            {"transportUrl":"${server.url("/broken/manifest.json")}","manifest":$brokenManifest}
                        ]}}""",
                    )
                    "/cm/catalog/movie/top/search=the%20matrix.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt0133093","type":"movie","name":"The Matrix","releaseInfo":"1999","imdbRating":"8.7","poster":"https://img/matrix.jpg"},
                            {"id":"tt0234215","type":"movie","name":"The Matrix Reloaded","releaseInfo":"2003","poster":""}
                        ]}""",
                    )
                    "/tmdb/catalog/movie/tmdb.search/search=the%20matrix.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tmdb:603","imdb_id":"tt0133093","type":"movie","name":"The Matrix","releaseInfo":"1999","poster":"https://tmdb/matrix.jpg"},
                            {"id":"tmdb:604","imdb_id":"TT0234215","type":"movie","name":"The Matrix Reloaded","releaseInfo":"2003","imdbRating":"7.2","poster":"https://tmdb/reloaded.jpg"},
                            {"id":"tt0242653","type":"movie","name":"The Matrix Revolutions","releaseInfo":"2003","imdbRating":"6.7","poster":"https://tmdb/rev.jpg"}
                        ]}""",
                    )
                    "/broken/catalog/movie/broken/search=the%20matrix.json" -> MockResponse().setResponseCode(500)
                    "/cm/catalog/series/top/search=the%20matrix.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt0328832","type":"series","name":"The Animatrix","releaseInfo":"2003","imdbRating":"7.4","poster":"https://img/animatrix.jpg"}
                        ]}""",
                    )
                    "/tmdb/catalog/series/tmdb.series/search=the%20matrix.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tmdb:55931","imdb_id":"tt0328832","type":"series","name":"The Animatrix","releaseInfo":"2003"}
                        ]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val iptvId = insertIptvProvider()
        val stremioId = insertStremioProvider(password = "KEY", enabled = true)
        // Import only ONE title into Room (tt0133093) to verify already-imported hits reuse real Room IDs while unimported hits stay transient.
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = stremioId, kind = Kind.MOVIE, remoteId = "cm", name = "Popular")))
        val catId = db.categoryDao().byRemoteIds(stremioId, Kind.MOVIE).single().id
        db.movieDao().upsert(
            listOf(
                MovieEntity(
                    providerId = stremioId,
                    categoryId = catId,
                    remoteId = "tt0133093",
                    name = "The Matrix",
                    poster = "https://img/matrix.jpg",
                    year = 1999,
                    rating = 8.7,
                    streamUrl = "${STREMIO_PLAY}movie/tt0133093",
                ),
            ),
        )
        val importedId = db.movieDao().idsFor(stremioId, listOf("tt0133093")).single().id

        val repo = StremioSearchRepository(
            db = db,
            auth = auth(),
            http = http,
            json = json,
            cinemetaManifestUrl = server.url("/cm/manifest.json").toString(),
        )
        val res = repo.search("the matrix", activeProviderId = iptvId)

        // Broken add-on failure was isolated; Cinemeta + TMDB results merged and deduplicated by IMDb ID.
        assertEquals(3, res.movies.total)
        assertEquals(listOf("tt0133093", "tt0234215", "tt0242653"), res.movies.items.map { it.remoteId })
        // Missing poster & rating on Cinemeta's Reloaded hit were filled from duplicate TMDB hit.
        assertEquals("https://tmdb/reloaded.jpg", res.movies.items[1].poster)
        assertEquals(7.2, res.movies.items[1].rating!!, 0.001)
        // Already-imported hit reuses real Room ID; unimported hits use negative transient IDs and stremio:// play URLs.
        assertEquals(importedId, res.movies.items[0].id)
        assertTrue(res.movies.items[1].id < 0L)
        assertEquals("${STREMIO_PLAY}movie/tt0234215", res.movies.items[1].streamUrl)

        assertEquals(1, res.series.total)
        assertEquals(listOf("tt0328832"), res.series.items.map { it.remoteId })
        assertTrue(res.series.items[0].id < 0L)

        // Room was NOT polluted with unimported search hits and no full catalog browse (non-search) URL was requested.
        assertEquals(1, db.movieDao().countForProvider(stremioId))
        assertEquals(0, db.seriesDao().countForProvider(stremioId))
        assertTrue(recordedPaths.none { it.endsWith("/top.json") || "skip=" in it })

        // Repeated identical query hits the short-lived cache without additional HTTP requests.
        val countBeforeCacheHit = recordedPaths.size
        val cached = repo.search("  THE MATRIX  ", activeProviderId = iptvId)
        assertEquals(res, cached)
        assertEquals(countBeforeCacheHit, recordedPaths.size)
    }

    @Test
    fun disabledOrDisconnectedStremioReturnsEmptyWithoutNetworkCalls() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedPaths += request.path.orEmpty()
                return MockResponse().setResponseCode(500)
            }
        }
        server.start()

        val iptvId = insertIptvProvider()
        insertStremioProvider(password = "KEY", enabled = false)
        insertStremioProvider(password = "", enabled = true)

        val repo = StremioSearchRepository(
            db = db,
            auth = auth(),
            http = http,
            json = json,
            cinemetaManifestUrl = server.url("/cm/manifest.json").toString(),
        )
        assertEquals(StremioSearchResults.EMPTY, repo.search("inception", activeProviderId = iptvId))
        assertTrue(recordedPaths.isEmpty())
    }

    @Test
    fun localIptvSearchPreservesQualityVariantsWhileStremioFailsGracefully() = runTest {
        val iptvId = insertIptvProvider()
        insertStremioProvider(password = "KEY", enabled = true)
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "m", name = "Movies")))
        val catId = db.categoryDao().byRemoteIds(iptvId, Kind.MOVIE).single().id
        db.movieDao().upsert(
            listOf(
                MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "1", name = "Dune HD", poster = null, year = 2021, rating = null, streamUrl = "http://x/1"),
                MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "2", name = "Dune FHD", poster = null, year = 2021, rating = null, streamUrl = "http://x/2"),
                MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "3", name = "Dune 4K", poster = null, year = 2021, rating = null, streamUrl = "http://x/3"),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(503)
        }
        server.start()

        val localRepo = SearchRepository(db)
        val local = localRepo.universal(iptvId, emptyList(), "dune")
        assertEquals(listOf("Dune 4K", "Dune FHD", "Dune HD"), local.movies.items.map { it.name })

        val stremioRepo = StremioSearchRepository(
            db = db,
            auth = auth(),
            http = http,
            json = json,
            cinemetaManifestUrl = server.url("/cm/manifest.json").toString(),
        )
        // Complete Stremio outage returns empty cleanly without throwing or affecting local results.
        assertEquals(StremioSearchResults.EMPTY, stremioRepo.search("dune", activeProviderId = iptvId))
    }

    @Test
    fun stremioAddonRecognizesExtraRequiredSearchCatalogs() {
        val manifest = json.parseToJsonElement(
            """{
                "id":"org.search.only","name":"SearchOnly","types":["movie","series"],
                "resources":["catalog"],
                "catalogs":[
                    {"type":"movie","id":"s1","name":"ReqSearch","extraRequired":["search"]},
                    {"type":"series","id":"s2","name":"SupSearch","extraSupported":["search"]},
                    {"type":"movie","id":"s3","name":"NoSearch","extra":[{"name":"genre"}]}
                ]
            }""",
        )
        val addon = StremioAddon.of("https://addon.example/manifest.json", manifest)
        assertEquals(listOf("s1", "s2"), addon.searchCatalogs.map { it.id })
    }

    @Test
    fun stremioSourceMetaFallsBackToCinemetaForRemoteImdbSearchHits() = runTest {
        val streamOnlyManifest = """{"id":"direct","name":"Direct","types":["movie","series"],"resources":["stream"],"catalogs":[]}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/dir/manifest.json" -> MockResponse().setBody(streamOnlyManifest)
                "/cm/meta/series/tt0903747.json" -> MockResponse().setBody(
                    """{"meta":{"id":"tt0903747","name":"Breaking Bad","description":"Chemistry teacher","genres":["Drama"],"videos":[
                        {"id":"tt0903747:1:1","name":"Pilot","season":1,"episode":1}
                    ]}}""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()

        val key = STREMIO_ADDONS + server.url("/dir/manifest.json").toString()
        val src = StremioSource(
            authKey = key,
            skip = emptySet(),
            auth = auth(),
            http = http,
            json = json,
            cinemetaBase = server.url("/cm").toString().trimEnd('/'),
        )
        val detail = src.seriesDetail("tt0903747")
        assertEquals("Chemistry teacher", detail.plot)
        assertEquals(listOf("Pilot"), detail.episodes.map { it.title })
    }

    @Test
    fun stremioSearchFlowEnforcesMinCharsDebounceCancellationAndDisable() = runTest {
        val query = MutableStateFlow("")
        val providerKey = MutableStateFlow<String?>("stremio:1")
        val calls = mutableListOf<String>()
        val cancelled = AtomicInteger(0)
        val states = mutableListOf<StremioSearchState>()

        val job = launch {
            stremioSearchFlow(
                query = query,
                providerKey = providerKey,
                debounceMs = 500L,
                minChars = 3,
            ) { q ->
                calls += q
                try {
                    delay(250L)
                } catch (e: CancellationException) {
                    cancelled.incrementAndGet()
                    throw e
                }
                StremioSearchResults(
                    movies = Section(emptyList(), q.length),
                    series = Section(emptyList(), 0),
                )
            }.collect { states += it }
        }
        runCurrent()

        // Fewer than 3 trimmed characters never trigger remote search.
        query.value = "  ab  "
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(calls.isEmpty())
        assertFalse(states.last().active)

        // Rapid typing within 500 ms debounce only fires the latest query.
        query.value = "bat"
        advanceTimeBy(200L)
        query.value = "batman"
        advanceTimeBy(499L)
        runCurrent()
        assertTrue(calls.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf("batman"), calls)
        assertTrue(states.last().active && states.last().loading)

        // Changing query while request is in flight cancels the older request.
        query.value = "batman begins"
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, cancelled.get())
        assertEquals(listOf("batman", "batman begins"), calls)

        advanceTimeBy(250L)
        runCurrent()
        assertTrue(states.last().active && !states.last().loading)
        assertEquals("batman begins".length, states.last().movies.total)

        // Disconnecting / disabling Stremio immediately hides Stremio search state.
        providerKey.value = null
        runCurrent()
        assertEquals(StremioSearchState.INACTIVE, states.last())

        job.cancel()
    }

    @Test
    fun catalogueSyncPreservesOnDemandPersistedFavouritedAndWatchedRemoteTitles() = runTest {
        val stremioId = insertStremioProvider(password = "KEY", enabled = true)
        db.movieDao().upsert(
            listOf(
                MovieEntity(
                    providerId = stremioId,
                    categoryId = null,
                    remoteId = "tt_fav",
                    name = "Favourited Remote Film",
                    poster = null,
                    year = 2024,
                    rating = null,
                    streamUrl = "${STREMIO_PLAY}movie/tt_fav",
                ),
                MovieEntity(
                    providerId = stremioId,
                    categoryId = null,
                    remoteId = "tt_orphan",
                    name = "Unreferenced Remote Film",
                    poster = null,
                    year = 2024,
                    rating = null,
                    streamUrl = "${STREMIO_PLAY}movie/tt_orphan",
                ),
            ),
        )
        val favMovieId = db.movieDao().idsFor(stremioId, listOf("tt_fav")).single().id
        db.favouriteDao().add(FavouriteEntity(stremioId, Kind.MOVIE, favMovieId, addedAt = 1000L))

        db.seriesDao().upsert(
            listOf(
                SeriesEntity(
                    providerId = stremioId,
                    categoryId = null,
                    remoteId = "tt_prog_series",
                    name = "Watched Remote Series",
                    poster = null,
                    year = 2023,
                    rating = null,
                ),
            ),
        )
        val progSeriesId = db.seriesDao().idsFor(stremioId, listOf("tt_prog_series")).single().id
        db.progressDao().upsert(
            ProgressEntity(stremioId, Kind.SERIES, progSeriesId, positionMs = 120_000L, durationMs = 2_400_000L, updatedAt = 2000L, completed = false, episode = "tt_prog_series:1:1"),
        )

        val sync = CatalogueSync(db)
        val fakeSource = object : PlaylistSource {
            override suspend fun liveCategories(): List<Category> = emptyList()
            override suspend fun liveChannels(): List<Channel> = emptyList()
            override suspend fun vodCategories(): List<Category> = listOf(Category("top", "Popular", Kind.MOVIE))
            override suspend fun movies(): List<Movie> = listOf(Movie("tt_imported", "top", "Imported Film", null, 2025, 8.0, "${STREMIO_PLAY}movie/tt_imported"))
            override suspend fun movieDetail(id: String): MovieDetail = throw UnsupportedOperationException()
            override suspend fun seriesCategories(): List<Category> = listOf(Category("top", "Popular", Kind.SERIES))
            override suspend fun series(): List<Series> = listOf(Series("tt_imported_s", "top", "Imported Show", null, 2025, 8.2))
            override suspend fun seriesDetail(id: String): SeriesDetail = throw UnsupportedOperationException()
            override fun epgUrls(): List<String> = emptyList()
        }

        sync.sync(stremioId, fakeSource)

        // Favourited remote movie and in-progress remote series survive sync; unreferenced uncategorised row is pruned.
        assertEquals(setOf("tt_fav", "tt_imported"), db.movieDao().byProvider(stremioId).map { it.remoteId }.toSet())
        assertEquals(setOf("tt_prog_series", "tt_imported_s"), db.seriesDao().byProvider(stremioId).map { it.remoteId }.toSet())
        assertNotEquals(0, db.favouriteDao().list(stremioId, Kind.MOVIE).size)
        assertNotEquals(0, db.progressDao().all(stremioId).size)

        // Explicit clear (e.g. user disables Movies/Series) removes everything cleanly.
        sync.clear(stremioId, Kind.MOVIE)
        sync.clear(stremioId, Kind.SERIES)
        assertEquals(0, db.movieDao().countForProvider(stremioId))
        assertEquals(0, db.seriesDao().countForProvider(stremioId))
    }
}
