package com.matflixtv.app.ui.vod

import android.content.ComponentName
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.addons.CreditRole
import com.matflixtv.app.data.addons.TmdbClient
import com.matflixtv.app.data.addons.TmdbPerson
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.parental.Pin
import com.matflixtv.app.data.settings.ThemeColour
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class TmdbFilmographyAndRecommendationsTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : TestWatcher() {
        override fun starting(description: Description) {
            val app = ApplicationProvider.getApplicationContext<IptvApp>()
            Shadows.shadowOf(app.packageManager)
                .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(composeRule)

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        runCatching { server?.shutdown() }
        server = null
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Timed out waiting for condition")
            }
            Thread.sleep(20)
        }
    }

    private fun setupAppAndVm(
        dispatcher: Dispatcher,
        tmdbKey: String = "secret_tmdb_key_123",
        timeoutMs: Long = 5_000L,
    ): Pair<IptvApp, VodViewModel> {
        val srv = MockWebServer()
        srv.dispatcher = dispatcher
        srv.start()
        server = srv

        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runBlocking {
            app.container.settings.update {
                it.copy(
                    tmdbOn = true,
                    tmdbKey = tmdbKey,
                    parentalOn = false,
                    parentalPin = null,
                    lockUnrated = false,
                )
            }
        }
        val http = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
        val vm = VodViewModel(app).apply {
            tmdbClientOverride = TmdbClient(http, srv.url("/"))
            tmdbLoadTimeoutMs = timeoutMs
        }
        return app to vm
    }

    private fun newProvider(
        name: String,
        type: ProviderType = ProviderType.XTREAM,
        enabled: Boolean = true,
    ) = ProviderEntity(
        name = name,
        type = type,
        url = "http://provider.local",
        username = "user",
        password = "pass",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = 1_000L,
        enabled = enabled,
    )

    @Test
    fun actorAndDirectorProducerFilmographyMatchesMoviesAndSeriesRespectsRestrictionsAndPrioritisesIptv() = runBlocking {
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when (path) {
                    "/3/person/206/combined_credits" -> MockResponse().setBody(
                        """
                        {
                          "cast": [
                            {"id": 37165, "media_type": "movie", "title": "The Truman Show", "release_date": "1998-06-04", "popularity": 95.0},
                            {"id": 854, "media_type": "movie", "title": "The Mask", "release_date": "1994-07-29", "popularity": 90.0},
                            {"id": 310, "media_type": "movie", "title": "Bruce Almighty", "release_date": "2003-05-23", "popularity": 85.0},
                            {"id": 79850, "media_type": "tv", "name": "Kidding", "first_air_date": "2018-09-09", "popularity": 70.0},
                            {"id": 99991, "media_type": "movie", "title": "Hidden Film", "release_date": "2010-01-01", "popularity": 60.0},
                            {"id": 99992, "media_type": "movie", "title": "Adult Locked Film", "release_date": "2011-01-01", "popularity": 55.0},
                            {"id": 99993, "media_type": "movie", "title": "Disabled Provider Film", "release_date": "2012-01-01", "popularity": 50.0},
                            {"id": 99994, "media_type": "movie", "title": "Not In Library Film", "release_date": "2015-01-01", "popularity": 45.0}
                          ],
                          "crew": [
                            {"id": 310, "media_type": "movie", "title": "Bruce Almighty", "release_date": "2003-05-23", "job": "Producer", "popularity": 85.0},
                            {"id": 79850, "media_type": "tv", "name": "Kidding", "first_air_date": "2018-09-09", "job": "Executive Producer", "popularity": 70.0},
                            {"id": 99995, "media_type": "movie", "title": "The Truman Show", "release_date": "1998-06-04", "job": "Sound Designer", "popularity": 95.0}
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (app, vm) = setupAppAndVm(dispatcher)
        val db = app.container.db

        val iptvId = db.providerDao().insert(newProvider("Matflix TV", ProviderType.XTREAM, enabled = true))
        val stremioId = db.providerDao().insert(newProvider("Stremio", ProviderType.STREMIO, enabled = true))
        val disabledId = db.providerDao().insert(newProvider("Disabled List", ProviderType.XTREAM, enabled = false))
        app.container.providerRepository.setActive(iptvId)

        val visibleCat = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "c1", name = "Movies"))
        val hiddenCat = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "c2", name = "Hidden", hidden = true))
        val parentalCat = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "c3", name = "Adult", parentalLock = true))
        val disabledCat = db.categoryDao().insertOne(CategoryEntity(providerId = disabledId, kind = Kind.MOVIE, remoteId = "c4", name = "Disabled"))

        // IPTV movies with quality tags & prefixes (plus Stremio overlap for The Truman Show)
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = visibleCat, remoteId = "1", name = "4K - The Truman Show (1998)", poster = "https://img/truman.jpg", year = null, rating = null, streamUrl = "http://s/1"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = visibleCat, remoteId = "2", name = "The Truman Show 1998 FHD", poster = null, year = null, rating = null, streamUrl = "http://s/2"))
        db.movieDao().insertOne(MovieEntity(providerId = stremioId, categoryId = null, remoteId = "tt0120382", name = "The Truman Show", poster = null, year = 1998, rating = null, streamUrl = "stremio://movie/tt0120382"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = visibleCat, remoteId = "3", name = "The Mask 1994 FHD", poster = null, year = null, rating = null, streamUrl = "http://s/3"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = visibleCat, remoteId = "4", name = "UK | Bruce Almighty", poster = null, year = null, rating = null, streamUrl = "http://s/4"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = hiddenCat, remoteId = "5", name = "Hidden Film (2010)", poster = null, year = 2010, rating = null, streamUrl = "http://s/5"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = parentalCat, remoteId = "6", name = "Adult Locked Film (2011)", poster = null, year = 2011, rating = null, streamUrl = "http://s/6"))
        db.movieDao().insertOne(MovieEntity(providerId = disabledId, categoryId = disabledCat, remoteId = "7", name = "Disabled Provider Film (2012)", poster = null, year = 2012, rating = null, streamUrl = "http://s/7"))

        // Uncategorised Stremio series (categoryId = null) must be matched via LEFT JOIN!
        db.seriesDao().insertOne(SeriesEntity(providerId = stremioId, categoryId = null, remoteId = "tt7375404", name = "Kidding", poster = null, year = 2018, rating = null))

        val jimCarrey = TmdbPerson(id = 206L, name = "Jim Carrey", role = CreditRole.CAST, subtitle = "Truman Burbank")
        vm.loadPerson(jimCarrey)

        waitUntil { vm.personState.value?.status == PersonFilmographyStatus.LOADED }
        val state = vm.personState.value!!

        // Starring: 3 IPTV movies (preserving original titles, 4K variant deduplicated & prioritised over Stremio) + 1 Stremio series
        assertEquals(
            listOf("4K - The Truman Show (1998)", "The Mask 1994 FHD", "UK | Bruce Almighty", "Kidding"),
            state.starring.map { it.name },
        )
        assertEquals(iptvId, state.starring.first().providerId)
        assertEquals(stremioId, state.starring.last().providerId)
        assertEquals(Kind.SERIES, state.starring.last().kind)

        // Directed & Produced: Producer + Executive Producer only (Sound Designer excluded)
        assertEquals(listOf("UK | Bruce Almighty", "Kidding"), state.directedProduced.map { it.name })

        // Verify parental lockUnrated excludes uncategorised Stremio series on refresh!
        app.container.settings.update {
            it.copy(parentalOn = true, parentalPin = Pin.hash("1234"), lockUnrated = true)
        }
        vm.loadPerson(jimCarrey, forceRetry = true)
        waitUntil {
            val s = vm.personState.value
            s != null && s.status == PersonFilmographyStatus.LOADED && s.starring.none { it.name == "Kidding" }
        }
        assertEquals(
            listOf("4K - The Truman Show (1998)", "The Mask 1994 FHD", "UK | Bruce Almighty"),
            vm.personState.value!!.starring.map { it.name },
        )
    }

    @Test
    fun moreLikeThisUsesRecommendationsThenSupplementsWithSimilarForMoviesAndSeries() = runBlocking {
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when (path) {
                    "/3/search/movie" -> MockResponse().setBody(
                        """{"results":[{"id":37165,"title":"The Truman Show","release_date":"1998-06-04","backdrop_path":"/b.jpg"}]}""",
                    )
                    "/3/movie/37165/credits" -> MockResponse().setBody("""{"cast":[],"crew":[]}""")
                    // /recommendations returns 2 items: only ONE is in the local library (+ self duplicate which must be excluded!)
                    "/3/movie/37165/recommendations" -> MockResponse().setBody(
                        """
                        {
                          "results": [
                            {"id": 37165, "title": "The Truman Show", "release_date": "1998-06-04", "popularity": 99.0},
                            {"id": 88801, "title": "Missing Movie A", "release_date": "2005-01-01", "popularity": 80.0},
                            {"id": 38, "title": "Eternal Sunshine of the Spotless Mind", "release_date": "2004-03-19", "popularity": 75.0}
                          ]
                        }
                        """.trimIndent(),
                    )
                    // /similar supplements with Stranger Than Fiction (2006)
                    "/3/movie/37165/similar" -> MockResponse().setBody(
                        """
                        {
                          "results": [
                            {"id": 38, "title": "Eternal Sunshine of the Spotless Mind", "release_date": "2004-03-19", "popularity": 75.0},
                            {"id": 1262, "title": "Stranger Than Fiction", "release_date": "2006-11-09", "popularity": 65.0}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/3/search/tv" -> MockResponse().setBody(
                        """{"results":[{"id":1396,"name":"Breaking Bad","first_air_date":"2008-01-20","backdrop_path":"/bb.jpg"}]}""",
                    )
                    "/3/tv/1396/aggregate_credits" -> MockResponse().setBody("""{"cast":[],"crew":[]}""")
                    // /tv/recommendations returns ONLY unmatchable titles -> MUST still query /similar!
                    "/3/tv/1396/recommendations" -> MockResponse().setBody(
                        """{"results":[{"id":77701,"name":"Nonexistent Show","first_air_date":"2020-01-01","popularity":50.0}]}""",
                    )
                    "/3/tv/1396/similar" -> MockResponse().setBody(
                        """{"results":[{"id":60059,"name":"Better Call Saul","first_air_date":"2015-02-08","popularity":88.0}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (app, vm) = setupAppAndVm(dispatcher)
        val db = app.container.db
        val iptvId = db.providerDao().insert(newProvider("Matflix TV", ProviderType.XTREAM, enabled = true))
        val stremioId = db.providerDao().insert(newProvider("Stremio", ProviderType.STREMIO, enabled = true))
        app.container.providerRepository.setActive(iptvId)

        val movieCat = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "mcat", name = "Movies"))
        val seriesCat = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.SERIES, remoteId = "scat", name = "Series"))

        val trumanId = db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = movieCat, remoteId = "1", name = "The Truman Show (1998) FHD", poster = null, year = null, rating = null, streamUrl = "http://s/1"))
        // Quality variant of current movie MUST be excluded from recommendations!
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = movieCat, remoteId = "2", name = "4K - The Truman Show (1998)", poster = null, year = null, rating = null, streamUrl = "http://s/2"))
        // Unrelated category neighbour MUST NOT appear in recommendations!
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = movieCat, remoteId = "3", name = "Unrelated Category Action (2023)", poster = null, year = 2023, rating = null, streamUrl = "http://s/3"))
        // Recommendation on BOTH IPTV and Stremio -> IPTV wins!
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = movieCat, remoteId = "4", name = "UK | Eternal Sunshine of the Spotless Mind (2004)", poster = null, year = 2004, rating = null, streamUrl = "http://s/4"))
        db.movieDao().insertOne(MovieEntity(providerId = stremioId, categoryId = null, remoteId = "tt0338013", name = "Eternal Sunshine of the Spotless Mind", poster = null, year = 2004, rating = null, streamUrl = "stremio://movie/tt0338013"))
        // Similar match on Stremio only -> supplemented after /recommendations!
        db.movieDao().insertOne(MovieEntity(providerId = stremioId, categoryId = null, remoteId = "tt0420223", name = "Stranger Than Fiction", poster = null, year = 2006, rating = null, streamUrl = "stremio://movie/tt0420223"))

        val bbId = db.seriesDao().insertOne(SeriesEntity(providerId = iptvId, categoryId = seriesCat, remoteId = "10", name = "Breaking Bad (2008)", poster = null, year = 2008, rating = null))
        db.seriesDao().insertOne(SeriesEntity(providerId = iptvId, categoryId = seriesCat, remoteId = "11", name = "Better Call Saul (2015)", poster = null, year = 2015, rating = null))

        val trumanItem = VodItem(id = trumanId, kind = Kind.MOVIE, remoteId = "1", name = "The Truman Show (1998) FHD", poster = null, year = null, rating = null, categoryId = movieCat, streamUrl = "http://s/1", providerId = iptvId)
        vm.loadExtras(trumanItem)
        waitUntil { vm.recommendations.value.containsKey(trumanItem.detailKey) }

        val movieRecs = vm.recommendations.value[trumanItem.detailKey]!!
        assertEquals(
            listOf("UK | Eternal Sunshine of the Spotless Mind (2004)", "Stranger Than Fiction"),
            movieRecs.map { it.name },
        )
        assertEquals(iptvId, movieRecs[0].providerId)
        assertEquals(stremioId, movieRecs[1].providerId)

        val bbItem = VodItem(id = bbId, kind = Kind.SERIES, remoteId = "10", name = "Breaking Bad (2008)", poster = null, year = 2008, rating = null, categoryId = seriesCat, streamUrl = null, providerId = iptvId)
        vm.loadExtras(bbItem)
        waitUntil { vm.recommendations.value.containsKey(bbItem.detailKey) }

        val seriesRecs = vm.recommendations.value[bbItem.detailKey]!!
        assertEquals(listOf("Better Call Saul (2015)"), seriesRecs.map { it.name })
    }

    @Test
    fun moreLikeThisUiIsCompletelyHiddenWhenNoGenuineTmdbRecommendationsMatchEvenWithCategoryItems() = runBlocking {
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when (path) {
                    "/3/search/movie" -> MockResponse().setBody(
                        """{"results":[{"id":37165,"title":"The Truman Show","release_date":"1998-06-04"}]}""",
                    )
                    "/3/movie/37165/credits" -> MockResponse().setBody("""{"cast":[],"crew":[]}""")
                    "/3/movie/37165/recommendations" -> MockResponse().setBody(
                        """{"results":[{"id":7771,"title":"Unmatched Recommendation","release_date":"2019-01-01"}]}""",
                    )
                    "/3/movie/37165/similar" -> MockResponse().setBody("""{"results":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (app, vm) = setupAppAndVm(dispatcher)
        val db = app.container.db
        val iptvId = db.providerDao().insert(newProvider("Matflix TV", ProviderType.XTREAM, enabled = true))
        app.container.providerRepository.setActive(iptvId)
        val catId = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "c1", name = "Movies"))
        val trumanId = db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "1", name = "The Truman Show (1998)", poster = null, year = 1998, rating = null, streamUrl = "http://s/1"))
        // Unrelated items in the same IPTV category that MUST NOT appear as More Like This!
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "2", name = "Random Category Movie Alpha", poster = null, year = 2022, rating = null, streamUrl = "http://s/2"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "3", name = "Random Category Movie Beta", poster = null, year = 2023, rating = null, streamUrl = "http://s/3"))

        val item = VodItem(id = trumanId, kind = Kind.MOVIE, remoteId = "1", name = "The Truman Show (1998)", poster = null, year = 1998, rating = null, categoryId = catId, streamUrl = "http://s/1", providerId = iptvId)

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS, ThemeColour.DEFAULT, dark = true)) {
                VodDetailScreen(
                    vm = vm,
                    item = item,
                    onPlay = { _, _, _, _, _, _ -> },
                    onOpen = {},
                )
            }
        }

        waitUntil { vm.recommendations.value.containsKey(item.detailKey) }
        composeRule.waitForIdle()

        assertTrue(vm.recommendations.value[item.detailKey]!!.isEmpty())
        assertEquals(0, composeRule.onAllNodesWithTag("vod_more_like_this_section").fetchSemanticsNodes().size)
    }

    @Test
    fun personScreenHandlesTemporaryErrorRetryTimeoutEmptyStateAndNeverLogsKey() = runBlocking {
        val creditAttempts = AtomicInteger(0)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when (path) {
                    "/3/person/206/combined_credits" -> {
                        if (creditAttempts.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse().setBody(
                                """{"cast":[{"id":37165,"media_type":"movie","title":"The Truman Show","release_date":"1998-06-04","popularity":90.0}],"crew":[]}""",
                            )
                        }
                    }
                    "/3/person/500/combined_credits" -> {
                        // Simulate hung network call exceeding timeout
                        MockResponse().setBody("""{"cast":[],"crew":[]}""").setHeadersDelay(2, TimeUnit.SECONDS)
                    }
                    "/3/person/600/combined_credits" -> {
                        // Genuine TMDB success with zero local library matches
                        MockResponse().setBody("""{"cast":[{"id":5555,"media_type":"movie","title":"Not In Library","release_date":"2020-01-01","popularity":10.0}],"crew":[]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val secretKey = "super_secret_tmdb_token_999"
        val (app, vm) = setupAppAndVm(dispatcher, tmdbKey = secretKey, timeoutMs = 400L)
        val db = app.container.db
        val iptvId = db.providerDao().insert(newProvider("Matflix TV", ProviderType.XTREAM, enabled = true))
        app.container.providerRepository.setActive(iptvId)
        val catId = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "c1", name = "Movies"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "1", name = "The Truman Show (1998)", poster = null, year = 1998, rating = null, streamUrl = "http://s/1"))

        val jim = TmdbPerson(id = 206L, name = "Jim Carrey", role = CreditRole.CAST, subtitle = "Truman")

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS, ThemeColour.DEFAULT, dark = true)) {
                VodPersonScreen(vm = vm, person = jim, onOpen = {})
            }
        }

        // First call returns 503 -> must transition to ERROR (never stuck on loading!) with Retry button.
        waitUntil { vm.personState.value?.status == PersonFilmographyStatus.ERROR }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unable to load filmography. Please try again.").assertIsDisplayed()
        composeRule.onNodeWithTag("vod_person_retry_button").assertIsDisplayed()

        // Clicking Retry recovers cleanly (temporary error was NOT cached!).
        composeRule.onNodeWithTag("vod_person_retry_button").performClick()
        waitUntil { vm.personState.value?.status == PersonFilmographyStatus.LOADED }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("vod_person_starring_row").assertIsDisplayed()
        assertEquals(listOf("The Truman Show (1998)"), vm.personState.value!!.starring.map { it.name })

        // Timeout test: hanging endpoint transitions to ERROR within timeout, never stuck on LOADING!
        val slowPerson = TmdbPerson(id = 500L, name = "Slow Person", role = CreditRole.DIRECTOR)
        vm.loadPerson(slowPerson)
        waitUntil { vm.personState.value?.person?.id == 500L && vm.personState.value?.status == PersonFilmographyStatus.ERROR }
        assertFalse(vm.personState.value!!.loading)

        // Genuine empty library match test: transitions cleanly to EMPTY (distinct from ERROR).
        val emptyPerson = TmdbPerson(id = 600L, name = "Unmatched Actor", role = CreditRole.CAST)
        vm.loadPerson(emptyPerson)
        waitUntil { vm.personState.value?.person?.id == 600L && vm.personState.value?.status == PersonFilmographyStatus.EMPTY }
        assertTrue(vm.personState.value!!.starring.isEmpty())

        // API key must never appear in logs.
        assertFalse("TMDB key must never be logged", ShadowLog.getLogs().any { secretKey in it.msg })
    }

    @Test
    fun temporaryMoreLikeThisFailureIsNotCachedAndRecoversOnReopenAndKeyChangeInvalidatesCache() = runBlocking {
        val recAttempts = AtomicInteger(0)
        val simAttempts = AtomicInteger(0)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when (path) {
                    "/3/search/movie" -> MockResponse().setBody(
                        """{"results":[{"id":37165,"title":"The Truman Show","release_date":"1998-06-04"}]}""",
                    )
                    "/3/movie/37165/credits" -> MockResponse().setBody("""{"cast":[],"crew":[]}""")
                    "/3/movie/37165/recommendations" -> {
                        if (recAttempts.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429) // Rate-limited transient failure
                        } else {
                            MockResponse().setBody(
                                """{"results":[{"id":38,"title":"Eternal Sunshine of the Spotless Mind","release_date":"2004-03-19"}]}""",
                            )
                        }
                    }
                    "/3/movie/37165/similar" -> {
                        if (simAttempts.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(500)
                        } else {
                            MockResponse().setBody("""{"results":[]}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (app, vm) = setupAppAndVm(dispatcher, tmdbKey = "key_v1")
        val db = app.container.db
        val iptvId = db.providerDao().insert(newProvider("Matflix TV", ProviderType.XTREAM, enabled = true))
        app.container.providerRepository.setActive(iptvId)
        val catId = db.categoryDao().insertOne(CategoryEntity(providerId = iptvId, kind = Kind.MOVIE, remoteId = "c1", name = "Movies"))
        val trumanId = db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "1", name = "The Truman Show (1998)", poster = null, year = 1998, rating = null, streamUrl = "http://s/1"))
        db.movieDao().insertOne(MovieEntity(providerId = iptvId, categoryId = catId, remoteId = "2", name = "Eternal Sunshine of the Spotless Mind (2004)", poster = null, year = 2004, rating = null, streamUrl = "http://s/2"))

        val item = VodItem(id = trumanId, kind = Kind.MOVIE, remoteId = "1", name = "The Truman Show (1998)", poster = null, year = 1998, rating = null, categoryId = catId, streamUrl = "http://s/1", providerId = iptvId)

        // First attempt hits 429 + 500 -> credits load, recommendations NOT permanently cached as empty!
        vm.loadExtras(item)
        waitUntil { vm.credits.value.containsKey(item.detailKey) && recAttempts.get() >= 1 && simAttempts.get() >= 1 }
        assertFalse("Transient failure must not cache empty recommendations", vm.recommendations.value.containsKey(item.detailKey))

        // Reopen recovers immediately once TMDB responds 200!
        vm.loadExtras(item)
        waitUntil { vm.recommendations.value[item.detailKey]?.isNotEmpty() == true }
        assertEquals(listOf("Eternal Sunshine of the Spotless Mind (2004)"), vm.recommendations.value[item.detailKey]!!.map { it.name })

        // Changing TMDB key invalidates cached recommendations and credits.
        app.container.settings.update { it.copy(tmdbKey = "key_v2") }
        waitUntil { vm.recommendations.value.isEmpty() && vm.credits.value.isEmpty() }
    }
}
