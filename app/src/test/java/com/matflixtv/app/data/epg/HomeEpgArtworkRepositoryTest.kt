package com.matflixtv.app.data.epg

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.addons.TmdbClient
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.ui.home.HomeArtworkBlur
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class HomeEpgArtworkRepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()
    private val recordedPaths = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        server = MockWebServer()
        scope = CoroutineScope(SupervisorJob())
        recordedPaths.clear()
    }

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private fun programme(
        title: String,
        episodeNum: String? = null,
        desc: String? = null,
        icon: String? = "https://epg.example/portrait.jpg",
    ) = GuideProgramme(
        title = title,
        desc = desc,
        episodeNum = episodeNum,
        start = 1_700_000_000_000L,
        stop = 1_700_003_600_000L,
        icon = icon,
    )

    @Test
    fun xmltvEpisodeNumberParsingHandlesXmltvNsAndOnscreenFormats() {
        assertEquals(ParsedEpgEpisode(1, 1), parseXmltvEpisodeNumber("0.0."))
        assertEquals(ParsedEpgEpisode(2, 4), parseXmltvEpisodeNumber("1.3.0/1"))
        assertEquals(ParsedEpgEpisode(2, 4), parseXmltvEpisodeNumber("S02E04"))
        assertEquals(ParsedEpgEpisode(5, 12), parseXmltvEpisodeNumber("5x12"))
        assertEquals(ParsedEpgEpisode(3, 7), parseXmltvEpisodeNumber("Series 3, Episode 7"))
        assertNull(parseXmltvEpisodeNumber(".2."))
        assertNull(parseXmltvEpisodeNumber(null))
    }

    @Test
    fun conservativeParserSkipsSportsNewsWeatherAndShortTitles() {
        assertTrue(parseEpgProgramme("Arsenal v Chelsea", null, null).skipExternal)
        assertTrue(parseEpgProgramme("Live: Formula 1 Grand Prix", null, null).skipExternal)
        assertTrue(parseEpgProgramme("Premier League Highlights", null, null).skipExternal)
        assertTrue(parseEpgProgramme("BBC News at Ten", null, null).skipExternal)
        assertTrue(parseEpgProgramme("Weather", null, null).skipExternal)
        assertTrue(parseEpgProgramme("TBA", null, null).skipExternal)
        assertTrue(parseEpgProgramme("IT", null, null).skipExternal)

        val validSeries = parseEpgProgramme("Breaking Bad (R)", "1.3.0/1", "Drama series")
        assertFalse(validSeries.skipExternal)
        assertEquals("Breaking Bad", validSeries.cleanTitle)
        assertEquals(ParsedEpgEpisode(2, 4), validSeries.episode)
        assertEquals(Kind.SERIES, validSeries.preferredKind)

        val validMovie = parseEpgProgramme("Film: Inception (2010)", null, "Sci-fi thriller")
        assertFalse(validMovie.skipExternal)
        assertEquals("Inception", validMovie.cleanTitle)
        assertEquals(2010, validMovie.year)
        assertEquals(Kind.MOVIE, validMovie.preferredKind)
    }

    @Test
    fun suitablyLandscapeOriginalArtworkIsRetainedWithZeroNetworkCalls(): Unit = runBlocking {
        assertTrue(isSuitablyLandscape(1280, 720))
        assertTrue(isSuitablyLandscape(400, 300))
        assertFalse(isSuitablyLandscape(400, 600))
        assertFalse(isSuitablyLandscape(500, 500))

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedPaths += request.path.orEmpty()
                return MockResponse().setResponseCode(500)
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> "https://bp.example/should-not-call.jpg" },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val prog = programme("Breaking Bad", "1.3.0/1", icon = "https://epg.example/landscape.jpg")
        repo.recordAspect(prog.icon, 1280, 720)

        val resolved = repo.resolveForProgramme(prog)
        assertEquals(HomeArtSource.ORIGINAL_LANDSCAPE, resolved.source)
        assertEquals("https://epg.example/landscape.jpg", resolved.url)
        assertTrue(resolved.isLandscape)
        assertTrue(recordedPaths.isEmpty())
    }

    @Test
    fun priorityChainUsesBetterPostersThenCinemetaEpisodeThenCinemetaBackdropThenTmdb(): Unit = runBlocking {
        val bpCalls = AtomicInteger(0)
        var bpReturn: String? = "https://bp.example/bg-breaking-bad.jpg"
        var cinemetaHasEpisodeThumb = true
        var cinemetaHasBackground = true

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedPaths += path
                return when {
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013"}]}""",
                    )
                    path == "/cinemeta/meta/series/tt0903747.json" -> {
                        val thumbJson = if (cinemetaHasEpisodeThumb) """"thumbnail":"https://cinemeta.example/s2e4-still.jpg",""" else ""
                        val bgJson = if (cinemetaHasBackground) """"background":"https://cinemeta.example/bb-bg.jpg",""" else ""
                        MockResponse().setBody(
                            """{"meta":{"id":"tt0903747",$bgJson"videos":[{"season":2,"episode":4,$thumbJson"title":"Down"}]}}""",
                        )
                    }
                    path.startsWith("/tmdb/3/search/tv") -> MockResponse().setBody(
                        """{"results":[{"id":1396,"name":"Breaking Bad","first_air_date":"2008-01-20","backdrop_path":"/bb-tmdb-bg.jpg"}]}""",
                    )
                    path.startsWith("/tmdb/3/tv/1396/season/2/episode/4") -> MockResponse().setBody(
                        """{"still_path":"/bb-s2e4-still.jpg"}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val prog = programme("Breaking Bad", "1.3.0/1", icon = "https://epg.example/portrait.jpg")

        // Priority 2: BetterPosters landscape background when available.
        val repoBp = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> bpCalls.incrementAndGet(); bpReturn },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { true to "TMDB_KEY" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val rBp = repoBp.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.BETTER_POSTERS, rBp.source)
        assertEquals("https://bp.example/bg-breaking-bad.jpg", rBp.url)
        assertEquals(1, bpCalls.get())

        // Priority 3a: BetterPosters absent -> Cinemeta episode thumbnail on exact (season, episode) match.
        bpReturn = null
        val repoCinEp = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { true to "TMDB_KEY" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val rCinEp = repoCinEp.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.CINEMETA_EPISODE, rCinEp.source)
        assertEquals("https://cinemeta.example/s2e4-still.jpg", rCinEp.url)

        // Priority 3b: No episode thumbnail -> Cinemeta series backdrop.
        cinemetaHasEpisodeThumb = false
        val repoCinBg = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { true to "TMDB_KEY" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val rCinBg = repoCinBg.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.CINEMETA_BACKDROP, rCinBg.source)
        assertEquals("https://cinemeta.example/bb-bg.jpg", rCinBg.url)

        // Priority 4: Cinemeta has neither -> TMDB episode still when TMDB enabled.
        cinemetaHasBackground = false
        val repoTmdb = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { true to "TMDB_KEY" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val rTmdb = repoTmdb.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.TMDB_EPISODE, rTmdb.source)
        assertEquals("https://image.tmdb.org/t/p/w500/bb-s2e4-still.jpg", rTmdb.url)

        // Priority 5: TMDB disabled -> adaptive blurred fallback preserving original portrait EPG URL.
        val repoFallback = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val rFallback = repoFallback.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.ADAPTIVE_FALLBACK, rFallback.source)
        assertEquals("https://epg.example/portrait.jpg", rFallback.url)
        assertFalse(rFallback.isLandscape)
    }

    @Test
    fun concurrentRequestsDeduplicateAndCacheResultsWithoutMutatingProgramme(): Unit = runBlocking {
        val searchHits = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/cinemeta/catalog/movie/top/search=") -> {
                        searchHits.incrementAndGet()
                        Thread.sleep(60)
                        MockResponse().setBody("""{"metas":[{"id":"tt1375666","type":"movie","name":"Inception","releaseInfo":"2010"}]}""")
                    }
                    path == "/cinemeta/meta/movie/tt1375666.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt1375666","background":"https://cinemeta.example/inception-bg.jpg"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )

        val prog = programme("Film: Inception (2010)", desc = "A mind-bending thriller", icon = "https://epg.example/p.jpg")
        val results = (1..4).map {
            async { repo.resolveForProgramme(prog, originalIsLandscape = false) }
        }.awaitAll()

        assertTrue(results.all { it.url == "https://cinemeta.example/inception-bg.jpg" })
        assertEquals(1, searchHits.get())
        // Repeat lookup hits in-memory cache with zero extra network traffic.
        val cached = repo.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals("https://cinemeta.example/inception-bg.jpg", cached.url)
        assertEquals(1, searchHits.get())
        // Programme metadata remains completely untouched.
        assertEquals("Film: Inception (2010)", prog.title)
        assertEquals("https://epg.example/p.jpg", prog.icon)
    }

    @Test
    fun homeArtworkBlurGeneratesBlurredBitmapAndGradientSafely() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val bmp = Bitmap.createBitmap(120, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 100, 180)) }
        val bmpBackdrop = HomeArtworkBlur.buildBackdrop(BitmapDrawable(app.resources, bmp))
        assertNotNull(bmpBackdrop.blurredImage)
        assertEquals(2, bmpBackdrop.gradientColors.size)

        val colorBackdrop = HomeArtworkBlur.buildBackdrop(ColorDrawable(Color.MAGENTA))
        assertNull(colorBackdrop.blurredImage)
        assertEquals(2, colorBackdrop.gradientColors.size)
    }

    @Test
    fun dimensionValidatorRejectsPortraitSquareInvalidAndFailedExternalArtAndStepsToNextSource(): Unit = runBlocking {
        val bpPortrait = "https://bp.example/portrait-400x600.jpg"
        val cinemetaEpBroken = "https://cinemeta.example/broken-ep.jpg"
        val cinemetaBgSquare = "https://cinemeta.example/square-500x500.jpg"
        val tmdbEpInvalid = "https://image.tmdb.org/t/p/w500/invalid-ep.jpg"
        val tmdbBgLandscape = "https://image.tmdb.org/t/p/w780/valid-bg.jpg"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013"}]}""",
                    )
                    path == "/cinemeta/meta/series/tt0903747.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0903747","background":"$cinemetaBgSquare","videos":[{"season":2,"episode":4,"thumbnail":"$cinemetaEpBroken"}]}}""",
                    )
                    path.startsWith("/tmdb/3/search/tv") -> MockResponse().setBody(
                        """{"results":[{"id":1396,"name":"Breaking Bad","first_air_date":"2008-01-20","backdrop_path":"/valid-bg.jpg"}]}""",
                    )
                    path.startsWith("/tmdb/3/tv/1396/season/2/episode/4") -> MockResponse().setBody(
                        """{"still_path":"/invalid-ep.jpg"}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val dimsByUrl = mapOf<String, Pair<Int, Int>?>(
            bpPortrait to (400 to 600),
            cinemetaEpBroken to null,
            cinemetaBgSquare to (500 to 500),
            tmdbEpInvalid to (0 to 720),
            tmdbBgLandscape to (1280 to 720),
        )
        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> bpPortrait },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { true to "TMDB_KEY" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
            dimensionValidator = { url -> dimsByUrl[url] },
        )

        val prog = programme("Breaking Bad", "1.3.0/1", icon = "https://epg.example/portrait.jpg")
        val resolved = repo.resolveForProgramme(prog, originalIsLandscape = false)

        assertEquals(HomeArtSource.TMDB_BACKDROP, resolved.source)
        assertEquals(tmdbBgLandscape, resolved.url)
        assertTrue(resolved.isLandscape)
        assertTrue(repo.isLandscapeRejected(bpPortrait))
        assertTrue(repo.isImageFailed(cinemetaEpBroken))
        assertTrue(repo.isLandscapeRejected(cinemetaBgSquare))
        assertTrue(repo.isLandscapeRejected(tmdbEpInvalid))
        assertEquals(true, repo.isKnownLandscape(tmdbBgLandscape))
    }

    @Test
    fun markNotLandscapeEvictsCachedPositiveEntryAndResolvesNextPrioritySource(): Unit = runBlocking {
        val bpPortrait = "https://bp.example/portrait-400x600.jpg"
        val cinemetaBg = "https://cinemeta.example/bb-landscape.jpg"
        val searchHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> {
                        searchHits.incrementAndGet()
                        MockResponse().setBody(
                            """{"metas":[{"id":"tt0903747","type":"series","name":"Breaking Bad","releaseInfo":"2008-2013"}]}""",
                        )
                    }
                    path == "/cinemeta/meta/series/tt0903747.json" -> MockResponse().setBody(
                        """{"meta":{"id":"tt0903747","background":"$cinemetaBg"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val repo = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> bpPortrait },
            tmdbClient = TmdbClient(http, server.url("/tmdb/")),
            tmdbConfig = { false to "" },
            cinemetaManifestUrl = server.url("/cinemeta/manifest.json").toString(),
        )
        val prog = programme("Breaking Bad", "1.3.0/1", icon = "https://epg.example/portrait.jpg")

        val first = repo.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.BETTER_POSTERS, first.source)
        assertEquals(bpPortrait, first.url)

        // UI dimension validation discovers BetterPosters returned portrait artwork -> reject & re-resolve.
        repo.markNotLandscape(bpPortrait)
        val second = repo.resolveForProgramme(prog, originalIsLandscape = false)
        assertEquals(HomeArtSource.CINEMETA_BACKDROP, second.source)
        assertEquals(cinemetaBg, second.url)
        // Cinemeta search JSON was memoised so stepping down the chain made no duplicate search request.
        assertEquals(1, searchHits.get())
    }
}
