package com.matflixtv.app.data.repo

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.XtreamSource
import com.matflixtv.app.data.source.xtreamJson
import com.matflixtv.app.ui.vod.VodViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VodPipelineRegressionTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun xtreamMalformedElementsDoNotDropMoviesOrSeriesAndSurviveLiveCountrySelectionAndRenderInVodViewModel() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val db = app.container.db
        db.providerDao().all().forEach { db.providerDao().delete(it) }

        // Ensure BetterPosters and TMDB are disabled so VOD works independently.
        app.container.settings.update {
            it.copy(posterSource = com.matflixtv.app.data.settings.PosterSource.PLAYLIST_ONLY, tmdbOn = false, tmdbKey = "")
        }

        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                return when (action) {
                    null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active","username":"demo"}}""")
                    "get_live_categories" -> MockResponse().setBody(
                        """[{"category_id":"1","category_name":"UK: Entertainment"},{"category_id":"2","category_name":"FR: Cinema"},{"category_id":"3","category_name":"General Live"}]"""
                    )
                    "get_live_streams" -> MockResponse().setBody(
                        """[{"stream_id":101,"name":"BBC One","category_id":"1"},{"stream_id":102,"name":"TF1","category_id":"2"},{"stream_id":103,"name":"News","category_id":"3"}]"""
                    )
                    "get_vod_categories" -> MockResponse().setBody(
                        """[{"category_id":"10","category_name":"Action Movies"},{"category_id":"11","category_name":"4K Releases"}]"""
                    )
                    // Mix valid movies with null, primitive, and malformed records to verify per-element resilience.
                    "get_vod_streams" -> MockResponse().setBody(
                        """[
                            {"stream_id":201,"name":"Dune","category_id":"10","container_extension":"mp4","year":2021},
                            null,
                            "bad-entry",
                            {"stream_id":null,"name":"Missing Id"},
                            {"stream_id":202,"name":"Arrival","category_ids":[11],"container_extension":"mkv","year":2016}
                        ]"""
                    )
                    "get_series_categories" -> MockResponse().setBody(
                        """[{"category_id":"20","category_name":"Drama Series"}]"""
                    )
                    // Mix valid series with malformed entries as well.
                    "get_series" -> MockResponse().setBody(
                        """[
                            null,
                            {"series_id":301,"name":"Severance","category_id":"20","releaseDate":"2022-02-18"},
                            12345,
                            {"series_id":302,"name":"Andor","category_ids":["20"],"release_date":"2022-09-21"}
                        ]"""
                    )
                    else -> MockResponse().setBody("[]")
                }
            }
        }

        val providerId = app.container.providerRepository.add(
            ProviderEntity(
                name = "Matflix TV",
                type = ProviderType.XTREAM,
                url = base,
                username = "demo",
                password = "secret",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
        )
        app.container.providerRepository.setActive(providerId)

        val source = XtreamSource(base, "demo", "secret", StreamFormat.TS, OkHttpClient(), xtreamJson(), null)
        val syncResult = CatalogueSync(db).sync(providerId, source)
        assertEquals(3, syncResult.channels)
        assertEquals(2, syncResult.movies)
        assertEquals(2, syncResult.series)
        assertTrue("Malformed entries should be counted as skipped", syncResult.skipped >= 4)

        // Simulate initial-setup country selection: keep only GB Live TV and hide FR + Other (country IS NULL).
        val liveCountries = db.categoryDao().liveCountryCounts(providerId)
        assertTrue(liveCountries.any { it.country == "GB" })
        assertTrue(liveCountries.any { it.country == "FR" })
        assertTrue(liveCountries.any { it.country == null })

        db.categoryDao().setHiddenForCountriesOfKind(providerId, Kind.LIVE, listOf("FR"), true)
        db.categoryDao().setHiddenForNoCountryOfKind(providerId, Kind.LIVE, true)

        // Live FR & Other are hidden, while ALL Movie & Series categories remain visible!
        assertEquals(1, db.categoryDao().observeVisible(providerId, Kind.LIVE).first().size)
        assertEquals(2, db.categoryDao().observeVisible(providerId, Kind.MOVIE).first().size)
        assertEquals(1, db.categoryDao().observeVisible(providerId, Kind.SERIES).first().size)

        // Verify VodViewModel displays Movies and Series without BetterPosters or TMDB.
        val vm = VodViewModel(app)
        fun waitMain(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out waiting for VodViewModel state")
                Thread.sleep(20)
            }
        }
        vm.setKind(Kind.MOVIE)
        waitMain { vm.categories.value.any { it.category.id >= 0 } }
        val realMovieCats = vm.categories.value.filter { it.category.id >= 0 }
        assertEquals(2, realMovieCats.size)
        val actionMovies = vm.inCategory(Kind.MOVIE, realMovieCats.first { it.category.name == "Action Movies" }.category.id)
        assertEquals(listOf("Dune"), actionMovies.map { it.name })

        vm.setKind(Kind.SERIES)
        waitMain { vm.categories.value.any { it.category.id >= 0 && it.category.kind == Kind.SERIES } }
        val realSeriesCats = vm.categories.value.filter { it.category.id >= 0 }
        assertEquals(1, realSeriesCats.size)
        val dramaSeries = vm.inCategory(Kind.SERIES, realSeriesCats.first().category.id)
        assertEquals(setOf("Severance", "Andor"), dramaSeries.map { it.name }.toSet())
    }

    @Test
    fun xtreamPerCategoryFallbackRecoversMoviesAndSeriesWhenFullListEmpty() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                val catId = request.requestUrl?.queryParameter("category_id")
                return when {
                    action == null -> MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}""")
                    action == "get_vod_categories" -> MockResponse().setBody("""[{"category_id":"50","category_name":"Sci-Fi"}]""")
                    action == "get_vod_streams" && catId == null -> MockResponse().setBody("[]")
                    action == "get_vod_streams" && catId == "50" ->
                        MockResponse().setBody("""[{"stream_id":901,"name":"Interstellar","container_extension":"mp4"}]""")
                    action == "get_series_categories" -> MockResponse().setBody("""[{"category_id":"60","category_name":"Sci-Fi TV"}]""")
                    action == "get_series" && catId == null -> MockResponse().setBody("[]")
                    action == "get_series" && catId == "60" ->
                        MockResponse().setBody("""[{"series_id":951,"name":"The Expanse"}]""")
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        val source = XtreamSource(base, "demo", "secret", StreamFormat.TS, OkHttpClient(), xtreamJson(), null)
        val movies = source.movies()
        val series = source.series()
        assertEquals(1, movies.size)
        assertEquals("Interstellar", movies.first().name)
        assertEquals("50", movies.first().categoryRemoteId)
        assertEquals(1, series.size)
        assertEquals("The Expanse", series.first().name)
        assertEquals("60", series.first().categoryRemoteId)
    }
}
