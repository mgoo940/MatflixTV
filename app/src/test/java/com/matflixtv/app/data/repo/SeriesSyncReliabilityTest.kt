package com.matflixtv.app.data.repo

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.matflixtv.app.R
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.PlaylistSource
import com.matflixtv.app.data.source.XtreamAuthException
import com.matflixtv.app.data.source.XtreamConnectionException
import com.matflixtv.app.data.source.XtreamSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.time.Duration.Companion.hours

@RunWith(RobolectricTestRunner::class)
class SeriesSyncReliabilityTest {
    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private lateinit var prefsFile: File

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefsFile = File.createTempFile("series_sync_test_", ".preferences_pb")
    }

    @After
    fun tearDown() {
        db.close()
        prefsFile.delete()
    }

    private fun testProvider(id: Long = 0L, lastSync: Long? = null) = ProviderEntity(
        id = id,
        name = "Matflix TV",
        type = ProviderType.XTREAM,
        url = "https://matflixtv.xyz",
        username = "alice",
        password = "secret",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = lastSync,
    )

    private fun xtreamWithResponses(actions: Map<String, MockResponse>): Pair<MockWebServer, XtreamSource> {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action").orEmpty()
                if (action.isEmpty()) {
                    return MockResponse().setResponseCode(200).setBody(
                        """{"user_info":{"auth":1,"status":"Active","username":"alice"}}"""
                    )
                }
                return actions[action] ?: MockResponse().setResponseCode(200).setBody("[]")
            }
        }
        server.start()
        val src = XtreamSource(
            http = OkHttpClient(),
            json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true },
            baseUrl = server.url("/").toString(),
            username = "alice",
            password = "secret",
            userAgent = null,
            streamFormat = StreamFormat.TS,
        )
        return server to src
    }

    @Test
    fun xtreamSeriesSupportsCategoryIdsArrayObjectMapAndReleaseDateFallbacks() = runTest {
        val (server, src) = xtreamWithResponses(
            mapOf(
                "get_series_categories" to MockResponse().setBody(
                    """[
                      {"category_id":"10","category_name":"Drama"},
                      {"category_id":"20","category_name":"Sci-Fi"}
                    ]"""
                ),
                "get_series" to MockResponse().setBody(
                    """{
                      "0":{"series_id":101,"name":"Severance","category_id":"0","category_ids":[20],"release_date":"2022-02-18","rating":"8.7"},
                      "2":{"id":102,"name":"Slow Horses","category_id":"10","year":2022,"rating":8.1},
                      "5":{"series_id":103,"name":"Orphan Show","category_id":"","releaseDate":"2024-01-01"}
                    }"""
                ),
            ),
        )
        try {
            val cats = src.seriesCategories()
            val series = src.series()
            assertEquals(2, cats.size)
            assertEquals(3, series.size)
            assertEquals("20", series.first { it.remoteId == "101" }.categoryRemoteId)
            assertEquals(2022, series.first { it.remoteId == "101" }.year)
            assertEquals("10", series.first { it.remoteId == "102" }.categoryRemoteId)
            assertEquals(2022, series.first { it.remoteId == "102" }.year)
            assertNull(series.first { it.remoteId == "103" }.categoryRemoteId)
            val pid = db.providerDao().insert(testProvider())
            val res = CatalogueSync(db).sync(pid, src)
            assertEquals(3, res.series)
            assertEquals(3, db.seriesDao().countForProvider(pid))
            val visibleSeriesCats = db.categoryDao().observeVisible(pid, Kind.SERIES).first()
            assertEquals(3, visibleSeriesCats.size) // Drama, Sci-Fi, Uncategorised
            val scifiId = visibleSeriesCats.first { it.name == "Sci-Fi" }.id
            val scifiRows = db.seriesDao().inCategory(scifiId, 50, "PROVIDER")
            assertEquals(listOf("Severance"), scifiRows.map { it.name })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun xtreamRejectsErrorJsonAuthRejectionAndHtmlInsteadOfSilentEmptyList() = runTest {
        val (server, src) = xtreamWithResponses(
            mapOf(
                "get_series" to MockResponse().setBody("""{"error":"Too many requests"}"""),
                "get_vod_streams" to MockResponse().setBody("""{"user_info":{"auth":0,"status":"Expired"}}"""),
                "get_live_streams" to MockResponse().setBody("""<html><body>502 Bad Gateway</body></html>"""),
            ),
        )
        try {
            try {
                src.series()
                fail("Expected XtreamConnectionException for error object")
            } catch (_: XtreamConnectionException) {
            }
            try {
                src.movies()
                fail("Expected XtreamAuthException for auth=0 object")
            } catch (_: XtreamAuthException) {
            }
            try {
                src.liveChannels()
                fail("Expected XtreamConnectionException for HTML payload")
            } catch (_: XtreamConnectionException) {
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun concurrentManualAndStaleSyncCoalesceToSingleNetworkFetch() = runTest {
        val prefs = PreferenceDataStoreFactory.create { prefsFile }
        val fetchCount = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val fakeSource = object : PlaylistSource {
            override suspend fun liveCategories() = listOf(Category("l1", "News", Kind.LIVE))
            override suspend fun liveChannels() = listOf(Channel("c1", "l1", "BBC News", null, 1, null, "http://x/1.ts"))
            override suspend fun vodCategories() = listOf(Category("m1", "Action", Kind.MOVIE))
            override suspend fun movies() = listOf(Movie("mv1", "m1", "Heat", null, 1995, 8.3, "http://x/1.mp4"))
            override suspend fun seriesCategories(): List<Category> {
                fetchCount.incrementAndGet()
                started.complete(Unit)
                gate.await()
                return listOf(Category("s1", "Drama", Kind.SERIES))
            }
            override suspend fun series() = listOf(
                Series("sr1", "s1", "Andor", null, 2022, 8.4),
                Series("sr2", "s1", "Silo", null, 2023, 8.1),
            )
            override suspend fun movieDetail(id: String) = error("unused")
            override suspend fun seriesDetail(id: String) = error("unused")
            override fun epgUrls(): List<String> = emptyList()
        }
        val nowMs = 1_000_000L
        val repo = ProviderRepository(db, CatalogueSync(db), { fakeSource }, prefs, now = { nowMs })
        val pid = repo.add(testProvider())
        coroutineScope {
            val firstSync = async { repo.syncNow(pid) }
            started.await()
            assertTrue("isSyncing should be true while sync runs", repo.isSyncing(pid))
            val secondSync = async { repo.syncNow(pid) }
            val staleSync = async { repo.syncIfStale(pid, 12.hours) }
            assertNull(staleSync.await())
            gate.complete(Unit)
            val (r1, r2) = awaitAll(firstSync, secondSync)
            assertEquals(2, r1.series)
            assertEquals(r1, r2)
        }
        assertEquals(1, fetchCount.get())
        assertEquals(2, db.seriesDao().countForProvider(pid))
        assertEquals(nowMs, db.providerDao().get(pid)?.lastSync)
        assertNull(repo.syncIfStale(pid, 12.hours))
        assertEquals(1, fetchCount.get())
    }

    @Test
    fun seriesFailurePreservesCachedCatalogueWithholdsLastSyncAndManualRefreshRecovers() = runTest {
        val prefs = PreferenceDataStoreFactory.create { prefsFile }
        var failSeries = false
        val seriesPayload = listOf(Series("sr1", "s1", "Andor", null, 2022, 8.4))
        val source = object : PlaylistSource {
            override suspend fun liveCategories() = listOf(Category("l1", "News", Kind.LIVE))
            override suspend fun liveChannels() = listOf(Channel("c1", "l1", "BBC News", null, 1, null, "http://x/1.ts"))
            override suspend fun vodCategories() = listOf(Category("m1", "Action", Kind.MOVIE))
            override suspend fun movies() = listOf(Movie("mv1", "m1", "Heat", null, 1995, 8.3, "http://x/1.mp4"))
            override suspend fun seriesCategories(): List<Category> {
                if (failSeries) throw XtreamConnectionException("Series endpoint unavailable")
                return listOf(Category("s1", "Drama", Kind.SERIES))
            }
            override suspend fun series() = seriesPayload
            override suspend fun movieDetail(id: String) = error("unused")
            override suspend fun seriesDetail(id: String) = error("unused")
            override fun epgUrls(): List<String> = emptyList()
        }
        var nowMs = 5_000_000L
        val repo = ProviderRepository(db, CatalogueSync(db), { source }, prefs, now = { nowMs })
        val pid = repo.add(testProvider())
        failSeries = true
        try {
            repo.syncNow(pid)
            fail("Expected failure when series endpoint fails")
        } catch (_: XtreamConnectionException) {
        }
        assertNull("lastSync must not be updated on failed sync", db.providerDao().get(pid)?.lastSync)
        assertEquals(0, db.seriesDao().countForProvider(pid))
        failSeries = false
        val recovered = repo.syncNow(pid)
        assertEquals(1, recovered.series)
        assertEquals(1, db.seriesDao().countForProvider(pid))
        assertEquals(nowMs, db.providerDao().get(pid)?.lastSync)
        val countsAfterRecover = db.seriesDao().observeCounts(pid).first()
        assertEquals(1, countsAfterRecover.sumOf { it.n })
        nowMs = 9_000_000L
        failSeries = true
        try {
            repo.syncNow(pid)
            fail("Expected failure on second series error")
        } catch (_: XtreamConnectionException) {
        }
        assertEquals(1, db.seriesDao().countForProvider(pid))
        assertEquals(5_000_000L, db.providerDao().get(pid)?.lastSync)
    }

    @Test
    fun launcherIconsFitStrictlyWithinAdaptiveSafeZoneAndRoundMask() {
        val opts = BitmapFactory.Options().apply { inScaled = false }
        val fg = BitmapFactory.decodeResource(ctx.resources, R.drawable.ic_launcher_matflix_foreground, opts)
        assertNotNull(fg)
        val bgColor = fg.getPixel(0, 0)
        val fgCx = fg.width / 2.0
        val fgCy = fg.height / 2.0
        var maxFgRadius = 0.0
        for (y in 0 until fg.height) {
            for (x in 0 until fg.width) {
                val px = fg.getPixel(x, y)
                val diff = kotlin.math.abs(Color.red(px) - Color.red(bgColor)) +
                    kotlin.math.abs(Color.green(px) - Color.green(bgColor)) +
                    kotlin.math.abs(Color.blue(px) - Color.blue(bgColor))
                if (diff > 24) {
                    val r = hypot(x - fgCx, y - fgCy)
                    if (r > maxFgRadius) maxFgRadius = r
                }
            }
        }
        val safeRadius = fg.width * (33.0 / 108.0)
        assertTrue("Foreground artwork must not be empty", maxFgRadius > fg.width * 0.15)
        assertTrue(
            "Adaptive foreground max radius ($maxFgRadius) must fit inside 66dp safe zone ($safeRadius)",
            maxFgRadius <= safeRadius,
        )
        val roundFile = File("src/main/res/mipmap-xxxhdpi/ic_launcher_round.png")
            .takeIf { it.exists() } ?: File("app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png")
        assertTrue("Legacy round icon PNG must exist", roundFile.exists())
        val round = BitmapFactory.decodeFile(roundFile.absolutePath, opts)
        assertNotNull(round)
        val rCx = round.width / 2.0
        val rCy = round.height / 2.0
        val roundBg = round.getPixel((round.width * 0.5).toInt(), (round.height * 0.08).toInt())
        var maxRoundArtworkRadius = 0.0
        for (y in 0 until round.height) {
            for (x in 0 until round.width) {
                val px = round.getPixel(x, y)
                if (Color.alpha(px) < 200) continue
                val diff = kotlin.math.abs(Color.red(px) - Color.red(roundBg)) +
                    kotlin.math.abs(Color.green(px) - Color.green(roundBg)) +
                    kotlin.math.abs(Color.blue(px) - Color.blue(roundBg))
                if (diff > 24) {
                    val r = hypot(x - rCx, y - rCy)
                    if (r > maxRoundArtworkRadius) maxRoundArtworkRadius = r
                }
            }
        }
        assertTrue("Round icon artwork must not be empty", maxRoundArtworkRadius > round.width * 0.2)
        assertTrue(
            "Round icon artwork max radius ($maxRoundArtworkRadius) must leave padding inside circle (${round.width * 0.46})",
            maxRoundArtworkRadius <= round.width * 0.46,
        )
    }
}
