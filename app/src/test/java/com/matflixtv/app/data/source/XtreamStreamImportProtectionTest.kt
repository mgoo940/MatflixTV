package com.matflixtv.app.data.source

import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.CatalogueSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Exhaustive data-protection suite covering all 14 streamed Xtream import & batched DB write scenarios.
 */
@RunWith(RobolectricTestRunner::class)
class XtreamStreamImportProtectionTest {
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
        readTimeoutMs: Long = 2_000L,
    ) = XtreamSource(
        baseUrl = server.url("/").toString().trimEnd('/'),
        username = "alice",
        password = "secret",
        streamFormat = StreamFormat.TS,
        http = OkHttpClient.Builder()
            .connectTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .build(),
        json = xtreamJson(),
        userAgent = null,
        maxFallbackCategories = maxFallbackCategories,
        maxConsecutiveFallbackFailures = maxConsecutiveFallbackFailures,
    )

    private suspend fun seedBaselineWithUserData(providerId: Long): Triple<Long, Long, Long> {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.queryParameter("action")) {
                    null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]""")
                    "get_live_streams" -> MockResponse().setBody(
                        """[
                            {"stream_id":101,"name":"BBC News","category_id":"1"},
                            {"stream_id":102,"name":"Sky Sports","category_id":"2"}
                        ]"""
                    )
                    "get_vod_categories" -> MockResponse().setBody("""[{"category_id":"10","category_name":"Action"}]""")
                    "get_vod_streams" -> MockResponse().setBody(
                        """[
                            {"stream_id":201,"name":"Heat","category_id":"10","container_extension":"mp4"},
                            {"stream_id":202,"name":"Collateral","category_id":"10","container_extension":"mp4"}
                        ]"""
                    )
                    "get_series_categories" -> MockResponse().setBody("""[{"category_id":"20","category_name":"Drama"}]""")
                    "get_series" -> MockResponse().setBody("""[{"series_id":301,"name":"Severance","category_id":"20"}]""")
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        CatalogueSync(db).sync(providerId, xtream())
        val ch1 = db.channelDao().byProvider(providerId).single { it.remoteId == "101" }
        db.channelDao().upsert(listOf(ch1.copy(customName = "My Custom BBC", customNumber = 777)))
        val mov1 = db.movieDao().byProvider(providerId).single { it.remoteId == "201" }
        val ser1 = db.seriesDao().byProvider(providerId).single { it.remoteId == "301" }
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.LIVE, ch1.id, 100L))
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.MOVIE, mov1.id, 200L))
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.SERIES, ser1.id, 300L))
        db.progressDao().upsert(ProgressEntity(providerId, Kind.MOVIE, mov1.id, 45_000L, 120_000L, 400L, false, ""))
        db.progressDao().upsert(ProgressEntity(providerId, Kind.SERIES, ser1.id, 30_000L, 60_000L, 500L, false, "ep1"))
        return Triple(ch1.id, mov1.id, ser1.id)
    }

    private suspend fun assertBaselineIntact(providerId: Long, ids: Triple<Long, Long, Long>) {
        val (chId, movId, serId) = ids
        val ch = db.channelDao().byProvider(providerId).single { it.id == chId }
        assertEquals("My Custom BBC", ch.customName)
        assertEquals(777, ch.customNumber)
        assertEquals(2, db.channelDao().byProvider(providerId).size)
        assertEquals(2, db.movieDao().byProvider(providerId).size)
        assertEquals(1, db.seriesDao().byProvider(providerId).size)
        assertEquals(listOf(chId), db.favouriteDao().list(providerId, Kind.LIVE).map { it.itemId })
        assertEquals(listOf(movId), db.favouriteDao().list(providerId, Kind.MOVIE).map { it.itemId })
        assertEquals(listOf(serId), db.favouriteDao().list(providerId, Kind.SERIES).map { it.itemId })
        assertEquals(2, db.progressDao().all(providerId).size)
    }

    @Test
    fun completeValidResponseAndGenuinelyEmptyCatalogueWorkAsExpected() = runBlocking {
        val p = db.insertTestProvider()
        seedBaselineWithUserData(p)

        // Genuinely empty catalogue (`[]` with 0 categories & 0 malformed) is accepted cleanly
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                else -> MockResponse().setBody("[]")
            }
        }
        val res = CatalogueSync(db).sync(p, xtream())
        assertEquals(0, res.channels)
        assertEquals(0, res.movies)
        assertEquals(0, res.series)
        assertEquals(0, res.skipped)
    }

    @Test
    fun truncatedBodyTruncatedJsonArrayAndTrailingGarbageNeverWipeExistingData() = runBlocking {
        val p = db.insertTestProvider()
        val ids = seedBaselineWithUserData(p)

        // 1) Trailing garbage after valid JSON array
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC","category_id":"1"}] TRAILING_GARBAGE""")
                else -> MockResponse().setBody("[]")
            }
        }
        try {
            CatalogueSync(db).sync(p, xtream())
            fail("Expected XtreamConnectionException for trailing garbage")
        } catch (_: XtreamConnectionException) {
            // Expected
        }
        assertBaselineIntact(p, ids)

        // 2) Truncated JSON array missing closing bracket / mid-object EOF
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"},{"stream_id":102,"na""")
                else -> MockResponse().setBody("[]")
            }
        }
        try {
            CatalogueSync(db).sync(p, xtream())
            fail("Expected XtreamConnectionException for truncated JSON array")
        } catch (_: XtreamConnectionException) {
            // Expected
        }
        assertBaselineIntact(p, ids)

        // 3) Partial HTTP download / premature disconnect mid-body
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                "get_live_streams" -> MockResponse()
                    .setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"},{"stream_id":102,"name":"Sky Sports","category_id":"2"}]""")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                else -> MockResponse().setBody("[]")
            }
        }
        try {
            CatalogueSync(db).sync(p, xtream())
            fail("Expected failure on mid-body disconnect")
        } catch (_: Exception) {
            // Expected
        }
        assertBaselineIntact(p, ids)
    }

    @Test
    fun malformedEntriesAndInvalidRecordIdsProtectExistingData() = runBlocking {
        val p = db.insertTestProvider()
        val ids = seedBaselineWithUserData(p)

        // All invalid record IDs ("", "null", "NULL", "0", "-5", "1/2", object id) -> rejected outright
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                "get_live_streams" -> MockResponse().setBody(
                    """[
                        {"stream_id":"","name":"Empty"},
                        {"stream_id":"null","name":"NullLower"},
                        {"stream_id":"NULL","name":"NullUpper"},
                        {"stream_id":"0","name":"Zero"},
                        {"stream_id":"-5","name":"Negative"},
                        {"stream_id":"1/2","name":"Slash"},
                        {"stream_id":{"bad":true},"name":"Obj"}
                    ]"""
                )
                else -> MockResponse().setBody("[]")
            }
        }
        try {
            CatalogueSync(db).sync(p, xtream())
            fail("Expected XtreamConnectionException when all record IDs are invalid")
        } catch (_: XtreamConnectionException) {
            // Expected
        }
        assertBaselineIntact(p, ids)

        // Mixed valid + invalid/non-object entries -> valid applied, partial=true, existing rows/favourites/progress preserved!
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"}]""")
                "get_live_streams" -> MockResponse().setBody(
                    """[
                        null,
                        12345,
                        {"stream_id":"0","name":"Bad Zero"},
                        {"stream_id":101,"name":"BBC News HD","category_id":"1"}
                    ]"""
                )
                "get_vod_categories" -> MockResponse().setBody("""[{"category_id":"10","category_name":"Action"}]""")
                "get_vod_streams" -> MockResponse().setBody(
                    """[
                        {"stream_id":"-1","name":"Bad Movie"},
                        {"stream_id":201,"name":"Heat Director Cut","category_id":"10","container_extension":"mp4"}
                    ]"""
                )
                "get_series_categories" -> MockResponse().setBody("""[{"category_id":"20","category_name":"Drama"}]""")
                "get_series" -> MockResponse().setBody("""[{"series_id":301,"name":"Severance","category_id":"20"}]""")
                else -> MockResponse().setBody("[]")
            }
        }
        val res = CatalogueSync(db).sync(p, xtream())
        assertTrue(res.skipped > 0)
        // Channel 102 and Movie 202 were NOT deleted because the responses had skipped invalid elements
        assertEquals(2, db.channelDao().byProvider(p).size)
        assertEquals(2, db.movieDao().byProvider(p).size)
        assertEquals("BBC News HD", db.channelDao().byProvider(p).single { it.remoteId == "101" }.name)
        assertEquals("My Custom BBC", db.channelDao().byProvider(p).single { it.remoteId == "101" }.customName)
        assertEquals(2, db.progressDao().all(p).size)
    }

    @Test
    fun phpAssociativeObjectResponsesDecodeCleanly() = runBlocking {
        val p = db.insertTestProvider()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""{"0":{"category_id":"1","category_name":"News"}}""")
                "get_live_streams" -> MockResponse().setBody("""{"0":{"stream_id":101,"name":"BBC","category_id":"1"},"3":{"stream_id":102,"name":"ITV","category_id":"1"}}""")
                "get_vod_categories" -> MockResponse().setBody("""{"0":{"category_id":"10","category_name":"Action"}}""")
                "get_vod_streams" -> MockResponse().setBody("""{"2":{"stream_id":201,"name":"Heat","category_id":"10","container_extension":"mp4"}}""")
                "get_series_categories" -> MockResponse().setBody("""{"0":{"category_id":"20","category_name":"Drama"}}""")
                "get_series" -> MockResponse().setBody("""{"5":{"series_id":301,"name":"Severance","category_id":"20"}}""")
                else -> MockResponse().setBody("[]")
            }
        }
        val res = CatalogueSync(db).sync(p, xtream())
        assertEquals(2, res.channels)
        assertEquals(1, res.movies)
        assertEquals(1, res.series)
        assertEquals(0, res.skipped)
    }

    @Test
    fun httpErrorsAuthFailuresAndTimeoutsNeverWipeExistingData() = runBlocking {
        val p = db.insertTestProvider()
        val ids = seedBaselineWithUserData(p)

        // HTTP 500
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(500).setBody("Server error")
        }
        try {
            CatalogueSync(db).sync(p, xtream())
            fail("Expected failure on HTTP 500")
        } catch (_: Exception) {
            // Expected
        }
        assertBaselineIntact(p, ids)

        // Auth failure (user_info.auth = 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"user_info":{"auth":0,"status":"Expired","message":"Account expired"}}""")
        }
        try {
            CatalogueSync(db).sync(p, xtream())
            fail("Expected XtreamAuthException")
        } catch (_: XtreamAuthException) {
            // Expected
        }
        assertBaselineIntact(p, ids)

        // Timeout / no response
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        try {
            CatalogueSync(db).sync(p, xtream(readTimeoutMs = 250L))
            fail("Expected timeout exception")
        } catch (_: Exception) {
            // Expected
        }
        assertBaselineIntact(p, ids)
    }

    @Test
    fun coroutineCancellationDuringBatchedWritesPreservesExistingCategoriesAndUserData() = runBlocking {
        val p = db.insertTestProvider()
        val ids = seedBaselineWithUserData(p)

        // Serve 4,500 new movies in a new category (so old category "10" and old movies 201/202 would be pruned if sync completed)
        val largeMoviesJson = buildString(256_000) {
            append('[')
            for (i in 1..4_500) {
                if (i > 1) append(',')
                append("""{"stream_id":${10_000 + i},"name":"Bulk Movie $i","category_id":"99","container_extension":"mp4"}""")
            }
            append(']')
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]""")
                "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"},{"stream_id":102,"name":"Sky Sports","category_id":"2"}]""")
                "get_vod_categories" -> MockResponse().setBody("""[{"category_id":"99","category_name":"New Bulk"}]""")
                "get_vod_streams" -> MockResponse().setBody(largeMoviesJson)
                "get_series_categories" -> MockResponse().setBody("""[{"category_id":"20","category_name":"Drama"}]""")
                "get_series" -> MockResponse().setBody("""[{"series_id":301,"name":"Severance","category_id":"20"}]""")
                else -> MockResponse().setBody("[]")
            }
        }

        val hitBatch = CountDownLatch(1)
        val job = async(Dispatchers.IO) {
            CatalogueSync(db).sync(p, xtream(), onStage = { stage ->
                if (stage is com.matflixtv.app.data.repo.SyncStage.Loading && stage.kind == Kind.MOVIE && stage.done != null) {
                    hitBatch.countDown()
                }
            })
        }
        // Cancel mid-way through batched writes
        assertTrue(hitBatch.await(5, TimeUnit.SECONDS))
        job.cancel()
        try {
            job.await()
        } catch (_: CancellationException) {
            // Expected
        }

        // Because category & item pruning runs ONLY after all batched writes succeed and ensureActive() passes,
        // old category "10", movies 201 & 202, favourites, and watch progress MUST still be intact!
        val movieCats = db.categoryDao().byRemoteIds(p, Kind.MOVIE).map { it.remoteId }
        assertTrue("Original movie category 10 must survive mid-write cancellation", "10" in movieCats)
        val moviesByRemote = db.movieDao().byProvider(p).associateBy { it.remoteId }
        assertTrue("201" in moviesByRemote)
        assertTrue("202" in moviesByRemote)
        assertEquals(listOf(ids.second), db.favouriteDao().list(p, Kind.MOVIE).map { it.itemId })
        assertTrue(db.progressDao().all(p).any { it.kind == Kind.MOVIE && it.itemId == ids.second })
    }

    @Test
    fun largeStreamedCatalogueImportsInBatchesAndPreservesCustomisations() = runBlocking {
        val p = db.insertTestProvider()
        val ids = seedBaselineWithUserData(p)

        val largeMoviesJson = buildString(256_000) {
            append('[')
            append("""{"stream_id":201,"name":"Heat 4K","category_id":"10","container_extension":"mp4"}""")
            for (i in 1..4_200) {
                append(""","{"stream_id":${20_000 + i},"name":"Film $i","category_id":"10","container_extension":"mp4"}""".replaceFirst("\"{\"stream_id\"", "{\"stream_id\""))
            }
            append(']')
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.queryParameter("action")) {
                null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]""")
                "get_live_streams" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"},{"stream_id":102,"name":"Sky Sports","category_id":"2"}]""")
                "get_vod_categories" -> MockResponse().setBody("""[{"category_id":"10","category_name":"Action"}]""")
                "get_vod_streams" -> MockResponse().setBody(largeMoviesJson)
                "get_series_categories" -> MockResponse().setBody("""[{"category_id":"20","category_name":"Drama"}]""")
                "get_series" -> MockResponse().setBody("""[{"series_id":301,"name":"Severance","category_id":"20"}]""")
                else -> MockResponse().setBody("[]")
            }
        }
        val res = CatalogueSync(db).sync(p, xtream())
        assertEquals(0, res.skipped)
        assertEquals(4_201, res.movies)
        assertEquals("My Custom BBC", db.channelDao().byProvider(p).single { it.id == ids.first }.customName)
        assertEquals(listOf(ids.second), db.favouriteDao().list(p, Kind.MOVIE).map { it.itemId })
        assertTrue(db.progressDao().all(p).any { it.kind == Kind.MOVIE && it.itemId == ids.second && it.positionMs == 45_000L })
    }

    @Test
    fun liveLeftOutFallbackCapProtectsUnqueriedCategoriesFromPruning() = runBlocking {
        val p = db.insertTestProvider()
        seedBaselineWithUserData(p)

        // Category 1 & 2 are omitted from full get_live_streams; cap=1 so category 2 is unqueried.
        // Category 2 MUST be placed in keepCategories and partial=true so existing Sky Sports (102) is preserved!
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val cat = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_live_categories" -> MockResponse().setBody("""[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]""")
                    action == "get_live_streams" && cat == null -> MockResponse().setBody("[]")
                    action == "get_live_streams" && cat == "1" -> MockResponse().setBody("""[{"stream_id":101,"name":"BBC News","category_id":"1"}]""")
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        val fetch = xtream(maxFallbackCategories = 1).fetchLiveChannels(
            listOf(
                com.matflixtv.app.data.model.Category("1", "News", Kind.LIVE),
                com.matflixtv.app.data.model.Category("2", "Sports", Kind.LIVE),
            )
        )
        assertTrue("Unqueried live category must mark fetch partial", fetch.partial)
        assertTrue("Category 2 must be protected in keepCategories", "2" in fetch.keepCategories)
        CatalogueSync(db).sync(p, xtream(maxFallbackCategories = 1))
        val channels = db.channelDao().byProvider(p).map { it.remoteId }.toSet()
        assertEquals(setOf("101", "102"), channels)
    }
}
