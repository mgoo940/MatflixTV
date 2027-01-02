package com.matflixtv.app.data.repo

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.search.SearchRepository
import com.matflixtv.app.data.source.LibraryPage
import com.matflixtv.app.data.source.PlaylistSource
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.data.source.StremioSource
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
class StremioCatalogMembershipRegressionTest {
    private lateinit var db: AppDatabase
    private lateinit var sync: CatalogueSync
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()

    @Before
    fun setUp() {
        db = inMemoryDb()
        sync = CatalogueSync(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertProvider(type: ProviderType, name: String): Long =
        db.providerDao().insert(
            ProviderEntity(
                name = name,
                type = type,
                url = if (type == ProviderType.STREMIO) "https://api.strem.io" else "https://iptv.example",
                username = "user",
                password = "secret",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            ),
        )

    private fun movie(remoteId: String, cat: String, name: String, year: Int = 2024) = Movie(
        remoteId = remoteId,
        categoryRemoteId = cat,
        name = name,
        poster = "https://img/$remoteId.jpg",
        year = year,
        rating = 8.0,
        streamUrl = "${STREMIO_PLAY}movie/$remoteId",
    )

    private fun series(remoteId: String, cat: String, name: String, year: Int = 2024) = Series(
        remoteId = remoteId,
        categoryRemoteId = cat,
        name = name,
        poster = "https://img/$remoteId.jpg",
        year = year,
        rating = 8.5,
    )

    private class FakeStremioSource(
        private val movieCats: List<Category> = emptyList(),
        private val seriesCats: List<Category> = emptyList(),
        private val loadMovies: suspend (String) -> LibraryPage<Movie> = { LibraryPage(emptyList(), 0, changesOnly = false) },
        private val loadSeries: suspend (String) -> LibraryPage<Series> = { LibraryPage(emptyList(), 0, changesOnly = false) },
    ) : PlaylistSource {
        override suspend fun liveCategories(): List<Category> = emptyList()
        override suspend fun liveChannels(): List<Channel> = emptyList()
        override suspend fun vodCategories(): List<Category> = movieCats
        override suspend fun movies(): List<Movie> = emptyList()
        override suspend fun movieDetail(id: String): MovieDetail = error("unused")
        override suspend fun seriesCategories(): List<Category> = seriesCats
        override suspend fun series(): List<Series> = emptyList()
        override suspend fun seriesDetail(id: String): SeriesDetail = error("unused")
        override suspend fun moviesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit): LibraryPage<Movie> = loadMovies(cat)
        override suspend fun seriesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit): LibraryPage<Series> = loadSeries(cat)
        override fun epgUrls(): List<String> = emptyList()
    }

    @Test
    fun stremioManifestParsesSkipCapabilityFromExtraAndExtraSupported() {
        val manifest = json.parseToJsonElement(
            """{
                "id":"matflix.premium",
                "name":"Matflix Premium",
                "types":["movie","series"],
                "resources":["catalog","meta","stream"],
                "catalogs":[
                    {"type":"movie","id":"latest","name":"Latest","extra":[{"name":"skip"}]},
                    {"type":"movie","id":"trending","name":"Trending","extraSupported":["skip","genre"]},
                    {"type":"movie","id":"top25","name":"Top 25 Movies","extra":[]},
                    {"type":"series","id":"top25_series","name":"Top 25 Series"}
                ]
            }""",
        )
        val addon = StremioAddon.of("https://addon.example/manifest.json", manifest)
        val byId = addon.catalogs.associateBy { it.id }
        assertTrue(byId["latest"]!!.supportsSkip)
        assertTrue(byId["trending"]!!.supportsSkip)
        assertFalse(byId["top25"]!!.supportsSkip)
        assertFalse(byId["top25_series"]!!.supportsSkip)
    }

    @Test
    fun stremioPaginationHandlesFixedLengthTop25SecondPage404RepeatedPageAndDuplicates() = runTest {
        val server = MockWebServer()
        val requestedPaths = CopyOnWriteArrayList<String>()
        val manifest = """{
            "id":"matflix.premium",
            "name":"Matflix Premium",
            "types":["movie","series"],
            "resources":["catalog"],
            "catalogs":[
                {"type":"movie","id":"fixed_top25","name":"Top 25 Movies","extra":[]},
                {"type":"movie","id":"skip_404","name":"Skip 404 Movies","extra":[{"name":"skip"}]},
                {"type":"series","id":"skip_repeat","name":"Top 25 Series","extraSupported":["skip"]},
                {"type":"movie","id":"dup_ids","name":"Duplicate IDs","extra":[]},
                {"type":"movie","id":"first_page_fail","name":"Broken Catalogue","extra":[]}
            ]
        }"""
        fun metasJson(type: String, ids: List<String>) =
            """{"metas":[""" + ids.joinToString(",") { id ->
                """{"id":"$id","type":"$type","name":"Title $id","releaseInfo":"2025"}"""
            } + "]}"

        val movieIds25 = (1..25).map { "tt1000$it" }
        val seriesIds25 = (1..25).map { "tt2000$it" }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                requestedPaths += p
                return when (p) {
                    "/api/addonCollectionGet" -> MockResponse().setBody(
                        """{"result":{"addons":[{"transportUrl":"${server.url("/mp/manifest.json")}","manifest":$manifest}]}}""",
                    )
                    "/mp/catalog/movie/fixed_top25.json" -> MockResponse().setBody(metasJson("movie", movieIds25))
                    "/mp/catalog/movie/skip_404.json" -> MockResponse().setBody(metasJson("movie", movieIds25))
                    "/mp/catalog/movie/skip_404/skip=25.json" -> MockResponse().setResponseCode(404)
                    "/mp/catalog/series/skip_repeat.json" -> MockResponse().setBody(metasJson("series", seriesIds25))
                    "/mp/catalog/series/skip_repeat/skip=25.json" -> MockResponse().setBody(metasJson("series", seriesIds25))
                    "/mp/catalog/movie/dup_ids.json" -> MockResponse().setBody(
                        metasJson("movie", listOf("tt9001", "tt9002", "tt9001", "tt9003", "tt9002")),
                    )
                    "/mp/catalog/movie/first_page_fail.json" -> MockResponse().setResponseCode(500)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val auth = StremioAuth(http, json, server.url("/").toString().trimEnd('/'), server.url("/link").toString())
            val src = StremioSource("AUTH_KEY", emptySet(), auth, http, json)

            // 1. Fixed-length Top 25 without skip: returns all 25 and never requests /skip=
            val fixed = src.moviesIn("matflix.premium/movie/fixed_top25", since = null) { _, _ -> }
            assertFalse(fixed.failed)
            assertEquals(movieIds25, fixed.items.map { it.remoteId })
            assertTrue(requestedPaths.none { "fixed_top25/skip=" in it })

            // 2. Skip-capable catalogue whose page 2 returns 404 retains all 25 items from page 1
            val skip404 = src.moviesIn("matflix.premium/movie/skip_404", since = null) { _, _ -> }
            assertFalse(skip404.failed)
            assertEquals(movieIds25, skip404.items.map { it.remoteId })
            assertTrue(requestedPaths.any { it == "/mp/catalog/movie/skip_404/skip=25.json" })

            // 3. Skip-capable catalogue whose page 2 repeats page 1 stops cleanly without duplicates or looping
            val skipRepeat = src.seriesIn("matflix.premium/series/skip_repeat", since = null) { _, _ -> }
            assertFalse(skipRepeat.failed)
            assertEquals(seriesIds25, skipRepeat.items.map { it.remoteId })
            assertEquals(1, requestedPaths.count { it == "/mp/catalog/series/skip_repeat/skip=25.json" })
            assertTrue(requestedPaths.none { "skip_repeat/skip=50" in it })

            // 4. Duplicate IDs within one catalogue are deduplicated while preserving first-seen rank order
            val dupes = src.moviesIn("matflix.premium/movie/dup_ids", since = null) { _, _ -> }
            assertFalse(dupes.failed)
            assertEquals(listOf("tt9001", "tt9002", "tt9003"), dupes.items.map { it.remoteId })

            // 5. Failure on page 1 marks the catalogue failed so cached data is preserved
            val firstFail = src.moviesIn("matflix.premium/movie/first_page_fail", since = null) { _, _ -> }
            assertTrue(firstFail.failed)
            assertTrue(firstFail.items.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun overlappingStremioCataloguesPreserveAll25TitlesRankingCountsCanonicalRowsAndSearchDedup() = runTest {
        val stremioId = insertProvider(ProviderType.STREMIO, "Matflix Premium")
        val iptvId = insertProvider(ProviderType.XTREAM, "Main IPTV")

        val movieIds = (1..25).map { "tt300$it" }
        val seriesIds = (1..25).map { "tt400$it" }
        val reversedMovieIds = movieIds.reversed()
        val reversedSeriesIds = seriesIds.reversed()

        val movieCats = listOf(
            Category("mp/movie/latest", "Latest", Kind.MOVIE),
            Category("mp/movie/trending", "Trending", Kind.MOVIE),
            Category("mp/movie/netflix", "Netflix", Kind.MOVIE),
            Category("mp/movie/top25", "Top 25 Movies", Kind.MOVIE),
        )
        val seriesCats = listOf(
            Category("mp/series/latest", "Latest", Kind.SERIES),
            Category("mp/series/trending", "Trending", Kind.SERIES),
            Category("mp/series/netflix", "Netflix", Kind.SERIES),
            Category("mp/series/top25", "Top 25 Series", Kind.SERIES),
        )

        val movieCatalogPages = mapOf(
            "mp/movie/latest" to movieIds.map { movie(it, "mp/movie/latest", "Movie $it") },
            "mp/movie/trending" to movieIds.map { movie(it, "mp/movie/trending", "Movie $it") },
            "mp/movie/netflix" to movieIds.map { movie(it, "mp/movie/netflix", "Movie $it") },
            // Distinct reversed ranking order in Top 25 Movies
            "mp/movie/top25" to reversedMovieIds.map { movie(it, "mp/movie/top25", "Movie $it") },
        )
        val seriesCatalogPages = mapOf(
            "mp/series/latest" to seriesIds.map { series(it, "mp/series/latest", "Series $it") },
            "mp/series/trending" to seriesIds.map { series(it, "mp/series/trending", "Series $it") },
            "mp/series/netflix" to seriesIds.map { series(it, "mp/series/netflix", "Series $it") },
            // Distinct reversed ranking order in Top 25 Series
            "mp/series/top25" to reversedSeriesIds.map { series(it, "mp/series/top25", "Series $it") },
        )

        val stremioSource = FakeStremioSource(
            movieCats = movieCats,
            seriesCats = seriesCats,
            loadMovies = { cat ->
                val list = movieCatalogPages[cat].orEmpty()
                LibraryPage(list, list.size, changesOnly = false)
            },
            loadSeries = { cat ->
                val list = seriesCatalogPages[cat].orEmpty()
                LibraryPage(list, list.size, changesOnly = false)
            },
        )

        sync.sync(stremioId, stremioSource)

        // Single canonical row per title (25 canonical movies, 25 canonical series — NOT 100)
        assertEquals(25, db.movieDao().countForProvider(stremioId))
        assertEquals(25, db.seriesDao().countForProvider(stremioId))

        val storedMovieCats = db.categoryDao().byRemoteIds(stremioId, Kind.MOVIE).associateBy { it.remoteId }
        val storedSeriesCats = db.categoryDao().byRemoteIds(stremioId, Kind.SERIES).associateBy { it.remoteId }
        val top25MoviesCat = storedMovieCats["mp/movie/top25"]!!
        val top25SeriesCat = storedSeriesCats["mp/series/top25"]!!
        val latestMoviesCat = storedMovieCats["mp/movie/latest"]!!

        // Every catalogue reports all 25 items via membership counts
        val movieCounts = db.movieDao().membershipCounts(stremioId).associate { it.categoryId to it.n }
        val seriesCounts = db.seriesDao().membershipCounts(stremioId).associate { it.categoryId to it.n }
        for (cat in storedMovieCats.values) {
            assertEquals("Expected 25 movies in ${cat.name}", 25, movieCounts[cat.id])
        }
        for (cat in storedSeriesCats.values) {
            assertEquals("Expected 25 series in ${cat.name}", 25, seriesCounts[cat.id])
        }

        // OtherPlaylists exposes Top 25 Movies and Top 25 Series with count = 25 (neither hidden nor truncated to 1)
        val otherMovies = otherPlaylists(db, flowOf(iptvId), flowOf(Kind.MOVIE)).first()
        val otherSeries = otherPlaylists(db, flowOf(iptvId), flowOf(Kind.SERIES)).first()
        assertEquals(25, otherMovies.single().categories.single { it.first.id == top25MoviesCat.id }.second)
        assertEquals(25, otherSeries.single().categories.single { it.first.id == top25SeriesCat.id }.second)

        // Each catalogue preserves its own distinct ranking order
        assertEquals(movieIds, db.movieDao().inCategoryByMembership(latestMoviesCat.id, 100).map { it.remoteId })
        assertEquals(reversedMovieIds, db.movieDao().inCategoryByMembership(top25MoviesCat.id, 100).map { it.remoteId })
        assertEquals(reversedSeriesIds, db.seriesDao().inCategoryByMembership(top25SeriesCat.id, 100).map { it.remoteId })

        // Global search deduplicates overlapping titles (each appears once), while category-scoped search finds Top 25 members
        val search = SearchRepository(db)
        val globalHit = search.inCategory(stremioId, Kind.MOVIE, categoryId = null, query = "Movie tt3005")
        assertEquals(1, globalHit.size)
        assertEquals("tt3005", globalHit.single().remoteId)
        val top25ScopedHit = search.inCategory(stremioId, Kind.MOVIE, categoryId = top25MoviesCat.id, query = "Movie tt3005")
        assertEquals(1, top25ScopedHit.size)
        assertEquals("tt3005", top25ScopedHit.single().remoteId)

        // Hiding Latest still leaves titles searchable because they remain visible in Trending / Netflix / Top 25
        db.categoryDao().setHidden(latestMoviesCat.id, true)
        val stillSearchable = search.inCategory(stremioId, Kind.MOVIE, categoryId = null, query = "Movie tt3005")
        assertEquals(1, stillSearchable.size)
    }

    @Test
    fun stremioSharedFavouriteProgressAndPartialCatalogueFailurePreservation() = runTest {
        val stremioId = insertProvider(ProviderType.STREMIO, "Matflix Premium")
        val cats = listOf(
            Category("mp/movie/latest", "Latest", Kind.MOVIE),
            Category("mp/movie/top25", "Top 25 Movies", Kind.MOVIE),
        )
        var latestItems = listOf(movie("tt1", "mp/movie/latest", "Alpha"), movie("tt2", "mp/movie/latest", "Beta"))
        var top25Items = listOf(movie("tt1", "mp/movie/top25", "Alpha"), movie("tt3", "mp/movie/top25", "Gamma"))
        var failTop25 = false

        val src = FakeStremioSource(
            movieCats = cats,
            loadMovies = { cat ->
                when (cat) {
                    "mp/movie/latest" -> LibraryPage(latestItems, latestItems.size, changesOnly = false)
                    "mp/movie/top25" -> if (failTop25) {
                        LibraryPage(emptyList(), 0, changesOnly = false, failed = true)
                    } else {
                        LibraryPage(top25Items, top25Items.size, changesOnly = false)
                    }
                    else -> LibraryPage(emptyList(), 0, changesOnly = false)
                }
            },
        )

        sync.sync(stremioId, src)
        val catMap = db.categoryDao().byRemoteIds(stremioId, Kind.MOVIE).associateBy { it.remoteId }
        val alphaRow = db.movieDao().byProvider(stremioId).single { it.remoteId == "tt1" }
        val gammaRow = db.movieDao().byProvider(stremioId).single { it.remoteId == "tt3" }

        // User favourites Alpha and has Continue Watching progress on Alpha
        db.favouriteDao().add(FavouriteEntity(stremioId, Kind.MOVIE, alphaRow.id, addedAt = 100L))
        db.progressDao().upsert(ProgressEntity(stremioId, Kind.MOVIE, alphaRow.id, 120_000L, 6_000_000L, 200L, false))

        // 1. Partial failure on Top 25 while Alpha is removed from Latest:
        //    Alpha and Gamma MUST survive because Top 25 failed and its memberships are preserved!
        latestItems = listOf(movie("tt2", "mp/movie/latest", "Beta"))
        failTop25 = true
        sync.sync(stremioId, src)

        assertEquals(listOf("tt1", "tt3"), db.movieDao().inCategoryByMembership(catMap["mp/movie/top25"]!!.id, 100).map { it.remoteId })
        assertEquals(listOf("tt2"), db.movieDao().inCategoryByMembership(catMap["mp/movie/latest"]!!.id, 100).map { it.remoteId })
        assertEquals(alphaRow.id, db.movieDao().byProvider(stremioId).single { it.remoteId == "tt1" }.id)
        assertEquals(gammaRow.id, db.movieDao().byProvider(stremioId).single { it.remoteId == "tt3" }.id)
        assertEquals(listOf(alphaRow.id), db.favouriteDao().observe(stremioId, Kind.MOVIE).first().map { it.itemId })
        assertEquals(120_000L, db.progressDao().all(stremioId).single { it.itemId == alphaRow.id }.positionMs)

        // 2. Top 25 recovers without Alpha: now Alpha is in NO catalogue, so canonical row is pruned
        failTop25 = false
        top25Items = listOf(movie("tt3", "mp/movie/top25", "Gamma"))
        sync.sync(stremioId, src)

        assertEquals(setOf("tt2", "tt3"), db.movieDao().byProvider(stremioId).map { it.remoteId }.toSet())
        assertEquals(listOf("tt3"), db.movieDao().inCategoryByMembership(catMap["mp/movie/top25"]!!.id, 100).map { it.remoteId })
    }

    @Test
    fun xtreamSyncDoesNotWriteStremioMembershipTables() = runTest {
        val xtreamId = insertProvider(ProviderType.XTREAM, "Main IPTV")
        val src = FakeSource(
            vodCats = listOf(Category("c1", "Action", Kind.MOVIE)),
            movieList = listOf(
                Movie("m1", "c1", "Die Hard", null, 1988, 8.2, "https://iptv.example/movie/1.mp4"),
            ),
            seriesCats = listOf(Category("s1", "Drama", Kind.SERIES)),
            seriesList = listOf(
                Series("sr1", "s1", "Breaking Bad", null, 2008, 9.5),
            ),
        )
        sync.sync(xtreamId, src)

        assertEquals(1, db.movieDao().countForProvider(xtreamId))
        assertEquals(1, db.seriesDao().countForProvider(xtreamId))
        assertTrue(db.movieDao().membershipCounts(xtreamId).isEmpty())
        assertTrue(db.seriesDao().membershipCounts(xtreamId).isEmpty())
    }
}
