package com.matflixtv.app.data.addons

import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.UnifiedSourceOption
import com.matflixtv.app.data.search.UnifiedVodGroup
import com.matflixtv.app.data.search.UnifiedVodSourceRegistry
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class VodTrailerRepositoryTest {

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun movieItem(
        id: Long = 1L,
        remoteId: String = "5001",
        name: String = "Inception (2010)",
        year: Int? = 2010,
        streamUrl: String? = "http://iptv.local/movie/5001.mp4",
    ) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = remoteId,
        name = name,
        poster = null,
        year = year,
        rating = 8.8,
        categoryId = 10L,
        streamUrl = streamUrl,
        providerId = 1L,
    )

    @Test
    fun parseTrailerSpecNormalisesYoutubeIdsUrlsDirectLinksAndRejectsInvalidInputs() {
        val fromId = VodTrailerRepository.parseTrailerSpec("YoHD9XEInc0", TrailerSource.IPTV_PROVIDER)
        assertEquals(TrailerKind.YOUTUBE, fromId?.kind)
        assertEquals("YoHD9XEInc0", fromId?.youtubeId)
        assertEquals("https://www.youtube.com/watch?v=YoHD9XEInc0", fromId?.url)

        val fromShortUrl = VodTrailerRepository.parseTrailerSpec("https://youtu.be/YoHD9XEInc0?t=12", TrailerSource.IPTV_PROVIDER)
        assertEquals("YoHD9XEInc0", fromShortUrl?.youtubeId)

        val fromWatchUrl = VodTrailerRepository.parseTrailerSpec("https://www.youtube.com/watch?v=YoHD9XEInc0&feature=share", TrailerSource.STREMIO_CINEMETA)
        assertEquals("YoHD9XEInc0", fromWatchUrl?.youtubeId)

        val fromEmbed = VodTrailerRepository.parseTrailerSpec("https://www.youtube.com/embed/YoHD9XEInc0", TrailerSource.TMDB)
        assertEquals("YoHD9XEInc0", fromEmbed?.youtubeId)

        val fromDirect = VodTrailerRepository.parseTrailerSpec("https://cdn.example.com/trailers/inception.mp4", TrailerSource.IPTV_PROVIDER)
        assertEquals(TrailerKind.DIRECT_URL, fromDirect?.kind)
        assertNull(fromDirect?.youtubeId)
        assertEquals("https://cdn.example.com/trailers/inception.mp4", fromDirect?.url)

        assertNull(VodTrailerRepository.parseTrailerSpec("", TrailerSource.IPTV_PROVIDER))
        assertNull(VodTrailerRepository.parseTrailerSpec("not-a-valid-id", TrailerSource.IPTV_PROVIDER))
        assertNull(VodTrailerRepository.parseTrailerSpec("javascript:alert(1)", TrailerSource.IPTV_PROVIDER))
    }

    @Test
    fun pickBestTmdbVideoPrioritisesOfficialTrailerInPreferredLanguageWithEnglishFallback() {
        val candidates = listOf(
            TmdbVideo("aaaaaaaaaaa", "YouTube", "Clip", official = true, language = "fr", name = "Official Clip", size = 1080),
            TmdbVideo("bbbbbbbbbbb", "YouTube", "Teaser", official = true, language = "fr", name = "Official Teaser", size = 1080),
            TmdbVideo("ccccccccccc", "YouTube", "Trailer", official = false, language = "fr", name = "Fan Trailer", size = 1080),
            TmdbVideo("ddddddddddd", "YouTube", "Trailer", official = true, language = "en", name = "Official Trailer", size = 1080),
            TmdbVideo("eeeeeeeeeee", "YouTube", "Trailer", official = true, language = "fr", name = "Official Trailer FR", size = 1080),
        )

        // Preferred language = French -> picks official French Trailer
        val fr = VodTrailerRepository.pickBestTmdbVideo(candidates, preferredLanguage = "fr")
        assertEquals("eeeeeeeeeee", fr?.youtubeId)
        assertEquals(TrailerSource.TMDB, fr?.source)

        // Preferred language = German (missing) -> falls back to official English Trailer
        val de = VodTrailerRepository.pickBestTmdbVideo(candidates, preferredLanguage = "de")
        assertEquals("ddddddddddd", de?.youtubeId)

        // Ignores non-trailer Clips / Featurettes / non-YouTube entries
        val onlyClips = listOf(
            TmdbVideo("fffffffffff", "YouTube", "Behind the Scenes", official = true, language = "en", name = "Making Of", size = 1080),
            TmdbVideo("ggggggggggg", "Vimeo", "Trailer", official = true, language = "en", name = "Official Trailer", size = 1080),
        )
        assertNull(VodTrailerRepository.pickBestTmdbVideo(onlyClips, preferredLanguage = "en"))
    }

    @Test
    fun prioritisesCinemetaOverTmdbAndIptvProvider() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/catalog/movie/top/search=") -> MockResponse().setResponseCode(200).setBody(
                        """{"metas":[{"id":"tt1375666","type":"movie","name":"Inception","releaseInfo":"2010"}]}""",
                    )
                    path == "/meta/movie/tt1375666.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"meta":{"id":"tt1375666","name":"Inception","trailers":[{"source":"YoHD9XEInc0","type":"Trailer"}]}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val tmdbClient = TmdbClient(http, server.url("/"))
        val repo = VodTrailerRepository(
            http = http,
            json = json,
            tmdbClient = tmdbClient,
            tmdbConfig = { true to "test-key" },
            cinemetaBase = server.url("/").toString().trimEnd('/'),
        )

        val result = repo.resolve(
            item = movieItem(),
            detailTrailer = "ProviderID1",
            isStremioItem = false,
            preferredLanguage = "en",
        )
        assertEquals(TrailerSource.STREMIO_CINEMETA, result?.source)
        assertEquals("YoHD9XEInc0", result?.youtubeId)

        // Second lookup hits in-memory cache without additional network requests
        val beforeCount = server.requestCount
        val cached = repo.resolve(movieItem(), detailTrailer = "ProviderID1", isStremioItem = false, preferredLanguage = "en")
        assertEquals(result, cached)
        assertEquals(beforeCount, server.requestCount)
    }

    @Test
    fun fallsBackToTmdbWhenCinemetaHasNoTrailerAndThenToIptvProvider() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/catalog/movie/top/search=") -> MockResponse().setResponseCode(200).setBody(
                        """{"metas":[{"id":"tt1375666","type":"movie","name":"Inception","releaseInfo":"2010"}]}""",
                    )
                    path == "/meta/movie/tt1375666.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"meta":{"id":"tt1375666","name":"Inception"}}""",
                    )
                    path.startsWith("/3/find/tt1375666") -> MockResponse().setResponseCode(200).setBody(
                        """{"movie_results":[{"id":27205}]}""",
                    )
                    path.startsWith("/3/movie/27205/videos") -> MockResponse().setResponseCode(200).setBody(
                        """{"results":[{"key":"8hP9D6kZseM","site":"YouTube","type":"Trailer","official":true,"iso_639_1":"en","name":"Official Trailer","size":1080}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val tmdbClient = TmdbClient(http, server.url("/"))
        val repoWithTmdb = VodTrailerRepository(
            http = http,
            json = json,
            tmdbClient = tmdbClient,
            tmdbConfig = { true to "test-key" },
            cinemetaBase = server.url("/").toString().trimEnd('/'),
        )
        val tmdbHit = repoWithTmdb.resolve(movieItem(), detailTrailer = "ProviderID1", isStremioItem = false, preferredLanguage = "en")
        assertEquals(TrailerSource.TMDB, tmdbHit?.source)
        assertEquals("8hP9D6kZseM", tmdbHit?.youtubeId)

        // When TMDB is disabled and Cinemeta has no trailer, gracefully fall back to IPTV provider trailer.
        val repoNoTmdb = VodTrailerRepository(
            http = http,
            json = json,
            tmdbClient = tmdbClient,
            tmdbConfig = { false to "" },
            cinemetaBase = server.url("/").toString().trimEnd('/'),
        )
        val iptvHit = repoNoTmdb.resolve(movieItem(), detailTrailer = "ProviderID1", isStremioItem = false, preferredLanguage = "en")
        assertEquals(TrailerSource.IPTV_PROVIDER, iptvHit?.source)
        assertEquals("ProviderID1", iptvHit?.youtubeId)

        // When no source has a trailer, returns null cleanly.
        assertNull(repoNoTmdb.resolve(movieItem(), detailTrailer = null, isStremioItem = false, preferredLanguage = "en"))
    }

    @Test
    fun unifiedTitleReusesLinkedStremioImdbIdDirectlyWithoutCatalogSearch() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/meta/series/tt0903747.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"meta":{"id":"tt0903747","name":"Breaking Bad","trailerStreams":[{"title":"Official Trailer","ytId":"HhesaQXLuRY"}]}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val iptvSeries = VodItem(
            id = 42L,
            kind = Kind.SERIES,
            remoteId = "xt_42",
            name = "UK: Breaking Bad (2008) FHD",
            poster = null,
            year = 2008,
            rating = 9.5,
            categoryId = 20L,
            streamUrl = null,
            providerId = 1L,
        )
        val stremioSeries = iptvSeries.copy(id = -42L, remoteId = "tt0903747", providerId = 2L)
        val registry = UnifiedVodSourceRegistry()
        registry.registerAll(
            mapOf(
                iptvSeries.detailKey to UnifiedVodGroup(
                    primary = iptvSeries,
                    iptvSources = listOf(UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, iptvSeries)),
                    stremioSources = listOf(UnifiedSourceOption(PlaybackOrigin.STREMIO, stremioSeries)),
                ),
            ),
        )

        val repo = VodTrailerRepository(
            http = http,
            json = json,
            unifiedVodSources = registry,
            cinemetaBase = server.url("/").toString().trimEnd('/'),
        )
        val resolved = repo.resolve(iptvSeries, detailTrailer = null, isStremioItem = false, preferredLanguage = "en")
        assertEquals(TrailerSource.STREMIO_CINEMETA, resolved?.source)
        assertEquals("HhesaQXLuRY", resolved?.youtubeId)
        assertEquals(1, server.requestCount)

        repo.trimMemory(aggressive = true)
        assertEquals(0, repo.cacheStats())
    }
}
