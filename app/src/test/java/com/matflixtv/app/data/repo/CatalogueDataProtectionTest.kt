package com.matflixtv.app.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.XtreamConnectionException
import com.matflixtv.app.data.source.XtreamSource
import com.matflixtv.app.data.source.xtreamJson
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class CatalogueDataProtectionTest {
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        db = inMemoryDb()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        db.close()
        runCatching { server.shutdown() }
    }

    private fun xtream(
        maxFallbackCategories: Int = XtreamSource.DEFAULT_MAX_FALLBACK_CATEGORIES,
        maxConsecutiveFallbackFailures: Int = XtreamSource.DEFAULT_MAX_CONSECUTIVE_FALLBACK_FAILURES,
    ) = XtreamSource(
        baseUrl = server.url("/").toString().trimEnd('/'),
        username = "alice",
        password = "secret",
        streamFormat = StreamFormat.TS,
        http = OkHttpClient(),
        json = xtreamJson(),
        userAgent = null,
        maxFallbackCategories = maxFallbackCategories,
        maxConsecutiveFallbackFailures = maxConsecutiveFallbackFailures,
    )

    private suspend fun populateBaselineCatalogue(providerId: Long) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                return when (action) {
                    null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    "get_vod_categories" -> MockResponse().setBody(
                        """[{"category_id":"10","category_name":"Action"},{"category_id":"11","category_name":"Sci-Fi"}]"""
                    )
                    "get_vod_streams" -> MockResponse().setBody(
                        """[
                            {"stream_id":201,"name":"Heat","category_id":"10","container_extension":"mp4"},
                            {"stream_id":202,"name":"Die Hard","category_id":"10","container_extension":"mp4"},
                            {"stream_id":203,"name":"Dune","category_id":"11","container_extension":"mkv"}
                        ]"""
                    )
                    "get_series_categories" -> MockResponse().setBody(
                        """[{"category_id":"20","category_name":"Drama"},{"category_id":"21","category_name":"Comedy"}]"""
                    )
                    "get_series" -> MockResponse().setBody(
                        """[
                            {"series_id":301,"name":"Severance","category_id":"20"},
                            {"series_id":302,"name":"The Office","category_id":"21"}
                        ]"""
                    )
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        val res = CatalogueSync(db).sync(providerId, xtream())
        assertEquals(3, res.movies)
        assertEquals(2, res.series)

        val movies = db.movieDao().byProvider(providerId).associateBy { it.remoteId }
        val series = db.seriesDao().byProvider(providerId).associateBy { it.remoteId }
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.MOVIE, movies.getValue("202").id, addedAt = 10L))
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.MOVIE, movies.getValue("203").id, addedAt = 11L))
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.SERIES, series.getValue("302").id, addedAt = 12L))
        db.progressDao().upsert(ProgressEntity(providerId, Kind.MOVIE, movies.getValue("202").id, 500L, 1000L, 100L, false, ""))
        db.progressDao().upsert(ProgressEntity(providerId, Kind.MOVIE, movies.getValue("203").id, 750L, 1000L, 101L, false, ""))
        db.progressDao().upsert(ProgressEntity(providerId, Kind.SERIES, series.getValue("302").id, 300L, 900L, 102L, false, "ep1"))
    }

    @Test
    fun failedCategoryFallbackRetainsExistingEntriesFavouritesAndWatchHistory() = runBlocking {
        val pid = db.insertTestProvider()
        populateBaselineCatalogue(pid)

        // Refresh: full VOD/Series dumps return [], category 10 / 20 succeed, category 11 / 21 fail.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    action == "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    action == "get_vod_categories" -> MockResponse().setBody(
                        """[{"category_id":"10","category_name":"Action"},{"category_id":"11","category_name":"Sci-Fi"}]"""
                    )
                    action == "get_vod_streams" && cat == null -> MockResponse().setBody("[]")
                    action == "get_vod_streams" && cat == "10" -> MockResponse().setBody(
                        """[{"stream_id":201,"name":"Heat Remastered","category_id":"10","container_extension":"mp4"}]"""
                    )
                    action == "get_vod_streams" && cat == "11" -> MockResponse().setResponseCode(500).setBody("Internal Error")
                    action == "get_series_categories" -> MockResponse().setBody(
                        """[{"category_id":"20","category_name":"Drama"},{"category_id":"21","category_name":"Comedy"}]"""
                    )
                    action == "get_series" && cat == null -> MockResponse().setBody("[]")
                    action == "get_series" && cat == "20" -> MockResponse().setBody(
                        """[{"series_id":301,"name":"Severance S2","category_id":"20"}]"""
                    )
                    action == "get_series" && cat == "21" -> MockResponse().setBody("""[null, {"broken": true}]""")
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        val res = CatalogueSync(db).sync(pid, xtream())
        assertEquals(3, res.movies)
        assertEquals(2, res.series)

        val movies = db.movieDao().byProvider(pid).associateBy { it.remoteId }
        assertEquals(setOf("201", "202", "203"), movies.keys)
        assertEquals("Heat Remastered", movies.getValue("201").name)
        assertEquals("Dune", movies.getValue("203").name)

        val series = db.seriesDao().byProvider(pid).associateBy { it.remoteId }
        assertEquals(setOf("301", "302"), series.keys)
        assertEquals("Severance S2", series.getValue("301").name)
        assertEquals("The Office", series.getValue("302").name)

        // All favourites and watch history survive the partial fallback refresh.
        assertEquals(
            setOf(movies.getValue("202").id, movies.getValue("203").id),
            db.favouriteDao().list(pid, Kind.MOVIE).map { it.itemId }.toSet(),
        )
        assertEquals(
            setOf(series.getValue("302").id),
            db.favouriteDao().list(pid, Kind.SERIES).map { it.itemId }.toSet(),
        )
        assertEquals(3, db.progressDao().all(pid).size)
    }

    @Test
    fun allMalformedRecordsResponsesThrowErrorsAndPreservePopulatedCatalogue() = runBlocking {
        val pid = db.insertTestProvider()
        populateBaselineCatalogue(pid)

        val malformedPayloads = listOf(
            """[null, "garbage", 42]""",
            """[{"foo":"bar"},{"unexpected":true}]""",
            """{"0":{"not_a_stream":1},"1":{"still_invalid":2}}""",
        )

        for (badVodPayload in malformedPayloads) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val action = request.requestUrl?.queryParameter("action")
                    return when (action) {
                        null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                        "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                        "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                        "get_vod_categories" -> MockResponse().setBody("""[{"category_id":"10","category_name":"Action"}]""")
                        "get_vod_streams" -> MockResponse().setBody(badVodPayload)
                        else -> MockResponse().setBody("[]")
                    }
                }
            }
            try {
                CatalogueSync(db).sync(pid, xtream())
                fail("Expected XtreamConnectionException for all-malformed payload: $badVodPayload")
            } catch (_: XtreamConnectionException) {
                // expected
            }
            assertEquals(3, db.movieDao().countForProvider(pid))
            assertEquals(2, db.seriesDao().countForProvider(pid))
            assertEquals(2, db.favouriteDao().list(pid, Kind.MOVIE).size)
            assertEquals(1, db.favouriteDao().list(pid, Kind.SERIES).size)
            assertEquals(3, db.progressDao().all(pid).size)
        }

        // All-malformed categories must also fail rather than wiping existing data.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                return when (action) {
                    null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    "get_vod_categories" -> MockResponse().setBody("""[{"category_name":"Missing Id"}]""")
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        try {
            CatalogueSync(db).sync(pid, xtream())
            fail("Expected XtreamConnectionException for all-malformed vod categories")
        } catch (_: XtreamConnectionException) {
            // expected
        }
        assertEquals(3, db.movieDao().countForProvider(pid))
        assertEquals(3, db.progressDao().all(pid).size)
    }

    @Test
    fun partialMalformedResponseDoesNotDeleteExistingMoviesSeriesFavouritesOrWatchHistory() = runBlocking {
        val pid = db.insertTestProvider()
        populateBaselineCatalogue(pid)

        // Refresh returns partial valid + malformed records for both movies and series.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                return when (action) {
                    null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    "get_vod_categories" -> MockResponse().setBody(
                        """[{"category_id":"10","category_name":"Action"},{"category_id":"11","category_name":"Sci-Fi"}]"""
                    )
                    "get_vod_streams" -> MockResponse().setBody(
                        """[
                            {"stream_id":201,"name":"Heat 4K","category_id":"10","container_extension":"mp4"},
                            null,
                            {"stream_id":204,"name":"Arrival","category_id":"11","container_extension":"mkv"}
                        ]"""
                    )
                    "get_series_categories" -> MockResponse().setBody(
                        """[{"category_id":"20","category_name":"Drama"},{"category_id":"21","category_name":"Comedy"}]"""
                    )
                    "get_series" -> MockResponse().setBody(
                        """[
                            {"series_id":301,"name":"Severance Updated","category_id":"20"},
                            "corrupt-entry"
                        ]"""
                    )
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        val res = CatalogueSync(db).sync(pid, xtream())
        assertTrue("Expected malformed elements to be counted as skipped", res.skipped >= 2)

        val movies = db.movieDao().byProvider(pid).associateBy { it.remoteId }
        assertEquals(setOf("201", "202", "203", "204"), movies.keys)
        assertEquals("Heat 4K", movies.getValue("201").name)
        assertEquals("Arrival", movies.getValue("204").name)

        val series = db.seriesDao().byProvider(pid).associateBy { it.remoteId }
        assertEquals(setOf("301", "302"), series.keys)
        assertEquals("Severance Updated", series.getValue("301").name)

        assertEquals(2, db.favouriteDao().list(pid, Kind.MOVIE).size)
        assertEquals(1, db.favouriteDao().list(pid, Kind.SERIES).size)
        assertEquals(3, db.progressDao().all(pid).size)
    }

    @Test
    fun allFallbackCategoriesFailingThrowsErrorAndPreservesCatalogue() = runBlocking {
        val pid = db.insertTestProvider()
        populateBaselineCatalogue(pid)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    action == "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    action == "get_vod_categories" -> MockResponse().setBody(
                        """[{"category_id":"10","category_name":"Action"},{"category_id":"11","category_name":"Sci-Fi"}]"""
                    )
                    action == "get_vod_streams" && cat == null -> MockResponse().setBody("[]")
                    action == "get_vod_streams" && cat != null -> MockResponse().setResponseCode(503).setBody("Service Unavailable")
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        try {
            CatalogueSync(db).sync(pid, xtream())
            fail("Expected XtreamConnectionException when every fallback category fails")
        } catch (_: XtreamConnectionException) {
            // expected
        }
        assertEquals(3, db.movieDao().countForProvider(pid))
        assertEquals(2, db.favouriteDao().list(pid, Kind.MOVIE).size)
        assertEquals(3, db.progressDao().all(pid).size)
    }

    @Test
    fun cancellationExceptionPropagatesDuringFallbackWithoutWipingCatalogue() = runBlocking {
        val pid = db.insertTestProvider()
        populateBaselineCatalogue(pid)

        val enteredFirstCategory = CompletableDeferred<Unit>()
        val releaseServer = CountDownLatch(1)
        val askedCategories = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    action == "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    action == "get_vod_categories" -> MockResponse().setBody(
                        """[{"category_id":"10","category_name":"Action"},{"category_id":"11","category_name":"Sci-Fi"}]"""
                    )
                    action == "get_vod_streams" && cat == null -> MockResponse().setBody("[]")
                    action == "get_vod_streams" && cat != null -> {
                        askedCategories += cat
                        if (cat == "10") {
                            enteredFirstCategory.complete(Unit)
                            releaseServer.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse().setBody("[]")
                    }
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        val job = async(Dispatchers.Default) {
            CatalogueSync(db).sync(pid, xtream())
        }
        enteredFirstCategory.await()
        job.cancel()
        releaseServer.countDown()

        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(listOf("10"), askedCategories)
        assertEquals(3, db.movieDao().countForProvider(pid))
        assertEquals(2, db.favouriteDao().list(pid, Kind.MOVIE).size)
        assertEquals(3, db.progressDao().all(pid).size)
    }

    @Test
    fun legitimatelyEmptySuccessfullyFetchedCatalogueIsSupportedWithoutDuplicateCategoryCalls() = runBlocking {
        val pid = db.insertTestProvider()
        populateBaselineCatalogue(pid)

        val vodCatCalls = AtomicInteger(0)
        val seriesCatCalls = AtomicInteger(0)
        val seriesFallbackCalls = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                    action == "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    action == "get_vod_categories" -> {
                        vodCatCalls.incrementAndGet()
                        MockResponse().setBody("[]")
                    }
                    action == "get_vod_streams" -> MockResponse().setBody("[]")
                    action == "get_series_categories" -> {
                        seriesCatCalls.incrementAndGet()
                        MockResponse().setBody("""[{"category_id":"20","category_name":"Drama"}]""")
                    }
                    action == "get_series" && cat == null -> MockResponse().setBody("[]")
                    action == "get_series" && cat != null -> {
                        seriesFallbackCalls += cat
                        MockResponse().setBody("[]")
                    }
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        val res = CatalogueSync(db).sync(pid, xtream())
        assertEquals(0, res.movies)
        assertEquals(0, res.series)
        assertEquals(0, db.movieDao().countForProvider(pid))
        assertEquals(0, db.seriesDao().countForProvider(pid))
        assertEquals(1, vodCatCalls.get())
        assertEquals(1, seriesCatCalls.get())
        assertEquals(listOf("20"), seriesFallbackCalls)
    }

    @Test
    fun fallbackRequestsAreBoundedByCategoryCapAndConsecutiveFailureLimitAndRetainUnqueriedCategories() = runBlocking {
        val pid = db.insertTestProvider()

        // Populate 6 movie categories (1..6) with one movie each, plus favourites & progress in categories 5 & 6.
        val sixCatsJson = (1..6).joinToString(",", "[", "]") { """{"category_id":"$it","category_name":"Cat $it"}""" }
        val sixMoviesJson = (1..6).joinToString(",", "[", "]") {
            """{"stream_id":${500 + it},"name":"Movie $it","category_id":"$it","container_extension":"mp4"}"""
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.queryParameter("action")) {
                    null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    "get_live_categories" -> MockResponse().setBody("[]")
                    "get_live_streams" -> MockResponse().setBody("[]")
                    "get_vod_categories" -> MockResponse().setBody(sixCatsJson)
                    "get_vod_streams" -> MockResponse().setBody(sixMoviesJson)
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        CatalogueSync(db).sync(pid, xtream())
        val movie5 = db.movieDao().byProvider(pid).single { it.remoteId == "505" }
        val movie6 = db.movieDao().byProvider(pid).single { it.remoteId == "506" }
        db.favouriteDao().add(FavouriteEntity(pid, Kind.MOVIE, movie5.id, 1L))
        db.progressDao().upsert(ProgressEntity(pid, Kind.MOVIE, movie6.id, 400L, 1000L, 2L, false, ""))

        // Part A: Cap at 3 fallback categories (with duplicate category_id "1" in category list) -> only 3 distinct requests,
        // and movies/favourites/progress in unqueried categories 4..6 are preserved.
        val probedCats = CopyOnWriteArrayList<String>()
        val dupSixCatsJson = """[{"category_id":"1","category_name":"Cat 1"},""" +
            (1..6).joinToString(",") { """{"category_id":"$it","category_name":"Cat $it"}""" } + "]"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_vod_categories" -> MockResponse().setBody(dupSixCatsJson)
                    action == "get_vod_streams" && cat == null -> MockResponse().setBody("[]")
                    action == "get_vod_streams" && cat != null -> {
                        probedCats += cat
                        val idx = cat.toInt()
                        MockResponse().setBody(
                            """[{"stream_id":${500 + idx},"name":"Movie $idx Updated","category_id":"$cat","container_extension":"mp4"}]"""
                        )
                    }
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        CatalogueSync(db).sync(pid, xtream(maxFallbackCategories = 3))
        assertEquals(listOf("1", "2", "3"), probedCats)
        val afterCap = db.movieDao().byProvider(pid).associateBy { it.remoteId }
        assertEquals(setOf("501", "502", "503", "504", "505", "506"), afterCap.keys)
        assertEquals("Movie 1 Updated", afterCap.getValue("501").name)
        assertEquals("Movie 5", afterCap.getValue("505").name)
        assertEquals(listOf(movie5.id), db.favouriteDao().list(pid, Kind.MOVIE).map { it.itemId })
        assertEquals(listOf(movie6.id), db.progressDao().all(pid).map { it.itemId })

        // Part B: Consecutive failure circuit breaker stops probing after 3 failures out of 10 categories.
        val tenCatsJson = (1..10).joinToString(",", "[", "]") { """{"category_id":"$it","category_name":"Cat $it"}""" }
        val failedProbes = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_vod_categories" -> MockResponse().setBody(tenCatsJson)
                    action == "get_vod_streams" && cat == null -> MockResponse().setBody("[]")
                    action == "get_vod_streams" && cat != null -> {
                        failedProbes += cat
                        MockResponse().setResponseCode(500).setBody("Server Error")
                    }
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        try {
            CatalogueSync(db).sync(pid, xtream(maxFallbackCategories = 10, maxConsecutiveFallbackFailures = 3))
            fail("Expected XtreamConnectionException when consecutive fallback requests fail")
        } catch (_: XtreamConnectionException) {
            // expected
        }
        assertEquals(3, failedProbes.size)
        assertEquals(6, db.movieDao().countForProvider(pid))
    }
}
