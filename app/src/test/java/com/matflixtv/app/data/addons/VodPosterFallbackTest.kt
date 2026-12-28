package com.matflixtv.app.data.addons

import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.UnifiedSourceOption
import com.matflixtv.app.data.search.UnifiedVodGroup
import com.matflixtv.app.data.search.UnifiedVodSourceRegistry
import com.matflixtv.app.data.search.normalizePosterUrl
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAddon
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.buildPosterCandidateQueue
import com.matflixtv.app.ui.vod.detailKey
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for Fix 2: Stremio & merged IPTV/Stremio search poster resolution and fallback.
 */
class VodPosterFallbackTest {

    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun movie(
        id: Long,
        remoteId: String,
        name: String,
        poster: String? = null,
        year: Int? = 2021,
        providerId: Long = 1L,
    ) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = remoteId,
        name = name,
        poster = poster,
        year = year,
        rating = 8.0,
        categoryId = 1L,
        streamUrl = "http://example.invalid/movie/$id.mkv",
        providerId = providerId,
    )

    @Test
    fun normalizePosterUrlUpgradesProtocolRelativeAndRejectsInvalidValues() {
        assertEquals("https://images.metahub.space/poster/medium/tt1160419/img", normalizePosterUrl("  //images.metahub.space/poster/medium/tt1160419/img  "))
        assertEquals("https://img.example/poster.jpg", normalizePosterUrl("https://img.example/poster.jpg"))
        assertNull(normalizePosterUrl(null))
        assertNull(normalizePosterUrl("   "))
        assertNull(normalizePosterUrl("null"))
        assertNull(normalizePosterUrl("javascript:alert(1)"))
    }

    @Test
    fun buildPosterCandidateQueueRespectsBetterPostersPreferenceAndSkipsFailedUrls() {
        val preferred = buildPosterCandidateQueue(
            betterPostersPreferred = true,
            betterPostersUrl = "https://bp.example/dune.jpg",
            directCandidates = listOf("https://iptv.example/dune.jpg", "https://stremio.example/dune.jpg"),
            fallbackUrl = "https://tmdb.example/dune.jpg",
            failedUrls = emptySet(),
        )
        assertEquals(
            listOf(
                "https://bp.example/dune.jpg",
                "https://iptv.example/dune.jpg",
                "https://stremio.example/dune.jpg",
                "https://tmdb.example/dune.jpg",
            ),
            preferred,
        )

        // When BetterPosters is NOT preferred (PLAYLIST_FIRST), BetterPosters must not override direct posters
        val playlistFirst = buildPosterCandidateQueue(
            betterPostersPreferred = false,
            betterPostersUrl = "https://bp.example/dune.jpg",
            directCandidates = listOf("https://iptv.example/dune.jpg", "https://stremio.example/dune.jpg"),
            fallbackUrl = "https://tmdb.example/dune.jpg",
            failedUrls = emptySet(),
        )
        assertEquals(
            listOf(
                "https://iptv.example/dune.jpg",
                "https://stremio.example/dune.jpg",
                "https://tmdb.example/dune.jpg",
            ),
            playlistFirst,
        )

        // Failed URLs are removed cleanly without losing later fallbacks
        val afterFailure = buildPosterCandidateQueue(
            betterPostersPreferred = true,
            betterPostersUrl = "https://bp.example/dune.jpg",
            directCandidates = listOf("https://iptv.example/dune.jpg", "https://stremio.example/dune.jpg"),
            fallbackUrl = "https://tmdb.example/dune.jpg",
            failedUrls = setOf("https://bp.example/dune.jpg", "https://iptv.example/dune.jpg"),
        )
        assertEquals(
            listOf("https://stremio.example/dune.jpg", "https://tmdb.example/dune.jpg"),
            afterFailure,
        )
    }

    @Test
    fun directCandidatesIncludePrimaryAndMergedAlternativePostersAndSkipMarkedFailures() = runBlocking {
        val registry = UnifiedVodSourceRegistry()
        val iptv = movie(10L, "xt-10", "UK| Dune (2021) 4K", poster = "https://iptv.example/broken.jpg", providerId = 1L)
        val stremio = movie(-10L, "tt1160419", "Dune", poster = "//images.metahub.space/poster/small/tt1160419/img", providerId = 99L)
        registry.registerAll(
            mapOf(
                iptv.detailKey to UnifiedVodGroup(
                    primary = iptv,
                    iptvSources = listOf(UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, iptv, providerName = "MatflixTV")),
                    stremioSources = listOf(UnifiedSourceOption(PlaybackOrigin.STREMIO, stremio)),
                ),
            ),
        )

        val repo = VodPosterFallbackRepository(
            http = http,
            json = json,
            scope = this,
            unifiedVodSources = registry,
            cinemetaManifestUrl = server.url("/manifest.json").toString(),
        )

        // Primary IPTV poster first, then Stremio merged poster normalized to https
        assertEquals(
            listOf("https://iptv.example/broken.jpg", "https://images.metahub.space/poster/small/tt1160419/img"),
            repo.directCandidates(iptv),
        )

        // Once primary URL fails, directCandidates immediately advances to the merged Stremio poster
        repo.markImageFailed("https://iptv.example/broken.jpg")
        assertTrue(repo.isImageFailed("https://iptv.example/broken.jpg"))
        assertEquals(
            listOf("https://images.metahub.space/poster/small/tt1160419/img"),
            repo.directCandidates(iptv),
        )
    }

    @Test
    fun resolvesCinemetaMetaPosterByImdbIdWithCachingAndInFlightDeduplication() = runBlocking {
        val metaCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/meta/movie/tt1160419.json") {
                    metaCalls.incrementAndGet()
                    Thread.sleep(50)
                    return MockResponse().setBody(
                        """{"meta":{"id":"tt1160419","type":"movie","name":"Dune","poster":"https://images.metahub.space/poster/medium/tt1160419/img"}}""",
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val repo = VodPosterFallbackRepository(
            http = http,
            json = json,
            scope = this,
            unifiedVodSources = UnifiedVodSourceRegistry(),
            cinemetaManifestUrl = server.url("/manifest.json").toString(),
        )
        val item = movie(-1L, "tt1160419", "Dune", poster = null, year = 2021, providerId = 99L)

        // Concurrent calls for the same card share one in-flight network request
        val results = listOf(
            async { repo.resolveFallbackPoster(item) },
            async { repo.resolveFallbackPoster(item) },
            async { repo.resolveFallbackPoster(item) },
        ).awaitAll()

        val expected = "https://images.metahub.space/poster/medium/tt1160419/img"
        assertEquals(listOf(expected, expected, expected), results)
        assertEquals("concurrent lookups must deduplicate into one Cinemeta request", 1, metaCalls.get())
        assertEquals(expected, repo.cachedFallbackPoster(item))

        // Cached hit avoids further network requests
        assertEquals(expected, repo.resolveFallbackPoster(item))
        assertEquals(1, metaCalls.get())
    }

    @Test
    fun fallsBackToTmdbOnlyWhenEnabledAndCinemetaProvidesNoUsablePoster() = runBlocking {
        val tmdbCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/meta/") -> MockResponse().setBody("""{"meta":{"id":"tt0133093","name":"The Matrix"}}""")
                    path.startsWith("/catalog/") -> MockResponse().setBody("""{"metas":[]}""")
                    path.startsWith("/3/find/tt0133093") -> {
                        tmdbCalls.incrementAndGet()
                        MockResponse().setBody("""{"movie_results":[{"id":603,"title":"The Matrix","poster_path":"/matrix_poster.jpg"}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val tmdbClient = TmdbClient(http, base = server.url("/"))
        val item = movie(-2L, "tt0133093", "The Matrix", poster = null, year = 1999, providerId = 99L)

        // When TMDB is disabled, no TMDB call is made and null is returned (falling back to placeholder)
        val disabledRepo = VodPosterFallbackRepository(
            http = http,
            json = json,
            scope = this,
            unifiedVodSources = UnifiedVodSourceRegistry(),
            tmdbClient = tmdbClient,
            tmdbConfig = { false to "test-key" },
            cinemetaManifestUrl = server.url("/manifest.json").toString(),
        )
        assertNull(disabledRepo.resolveFallbackPoster(item))
        assertEquals(0, tmdbCalls.get())

        // When TMDB is enabled, resolves TMDB w342 poster URL cleanly
        val enabledRepo = VodPosterFallbackRepository(
            http = http,
            json = json,
            scope = this,
            unifiedVodSources = UnifiedVodSourceRegistry(),
            tmdbClient = tmdbClient,
            tmdbConfig = { true to "test-key" },
            cinemetaManifestUrl = server.url("/manifest.json").toString(),
        )
        val resolved = enabledRepo.resolveFallbackPoster(item)
        assertEquals("${TmdbClient.IMAGE_BASE_W342}/matrix_poster.jpg", resolved)
        assertEquals(1, tmdbCalls.get())
        assertFalse(enabledRepo.isImageFailed(resolved!!))
    }

    @Test
    fun searchesCinemetaByTitleAndYearAndResolvesMatchingExtraMetaAddons() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/catalog/movie/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"TT1160419","type":"movie","name":"Dune","releaseInfo":"2021","poster":"https://images.metahub.space/poster/medium/tt1160419/img"}]}""",
                    )
                    path == "/extra/meta/movie/kitsu%3A42.json" -> MockResponse().setBody(
                        """{"meta":{"id":"kitsu:42","type":"movie","name":"Akira","poster":"https://extra.example/akira.jpg"}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val customAddon = StremioAddon.of(
            server.url("/extra/manifest.json").toString(),
            json.parseToJsonElement(
                """{"id":"org.custom.meta","name":"Custom Meta","types":["movie"],"idPrefixes":["kitsu:"],"resources":["meta"],"catalogs":[]}""",
            ),
        )
        val repo = VodPosterFallbackRepository(
            http = http,
            json = json,
            scope = this,
            unifiedVodSources = UnifiedVodSourceRegistry(),
            extraMetaAddons = { listOf(customAddon) },
            cinemetaManifestUrl = server.url("/manifest.json").toString(),
        )

        // No direct IMDb ID -> resolves via Cinemeta search + TitleMatcher.pickBestMatch + case-insensitive ID map
        val iptvTitle = movie(101L, "xt-101", "UK | Dune (2021) FHD", poster = null, year = 2021, providerId = 1L)
        assertEquals(
            "https://images.metahub.space/poster/medium/tt1160419/img",
            repo.resolveFallbackPoster(iptvTitle),
        )

        // Non-IMDb Stremio metadata ID -> resolves via matching installed meta add-on using addon.serves("meta", type, id)
        val kitsuItem = movie(-42L, "kitsu:42", "Akira", poster = null, year = 1988, providerId = 99L)
            .copy(streamUrl = "${STREMIO_PLAY}movie/kitsu:42")
        assertEquals(
            "https://extra.example/akira.jpg",
            repo.resolveFallbackPoster(kitsuItem),
        )
    }
}
