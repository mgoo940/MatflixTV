package com.matflixtv.app.data.addons

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TmdbTitlesTest {
    private val server = MockWebServer()
    private val client = TmdbClient(OkHttpClient(), server.url("/"))

    @After fun stop() = server.shutdown()

    @Test fun keyMatchesScoreKey() {
        assertEquals("MOVIE|how to rob a bank|2026", tmdbKey(false, "4K-TOP - How to Rob a Bank (2026)", null))
        assertEquals("SERIES|severance|", tmdbKey(true, "EN - Severance", null))
        assertEquals("MOVIE|alien|1979", tmdbKey(false, "Alien", 1979))
    }

    @Test fun discoverParsesGenresAndPopularity() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[{"title":"Alien","release_date":"1979-05-25","genre_ids":[27,878],"popularity":55.5}]}"""))
        assertEquals(listOf(TmdbTitle("MOVIE|alien|1979", listOf(27, 878), 55.5)), client.discover("k", false, 27, 2))
        val u = server.takeRequest().requestUrl!!
        assertEquals("/3/discover/movie", u.encodedPath)
        assertEquals("27", u.queryParameter("with_genres"))
        assertEquals("2", u.queryParameter("page"))
        assertEquals("popularity.desc", u.queryParameter("sort_by"))
    }

    @Test fun trendingSeriesUsesNameAndFirstAirDate() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[{"name":"Severance","first_air_date":"2022-02-18","genre_ids":[18],"popularity":9.0}]}"""))
        assertEquals(listOf(TmdbTitle("SERIES|severance|2022", listOf(18), 9.0)), client.trending("k", true, 1))
        assertEquals("/3/trending/tv/week", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test fun genresAreLocalised() = runTest {
        server.enqueue(MockResponse().setBody("""{"genres":[{"id":27,"name":"Horror"}]}"""))
        assertEquals(mapOf(27 to "Horror"), client.genres("k", false, "de"))
        val u = server.takeRequest().requestUrl!!
        assertEquals("/3/genre/movie/list", u.encodedPath)
        assertEquals("de", u.queryParameter("language"))
    }

    @Test fun lookupTakesTheFirstResult() = runTest {
        server.enqueue(MockResponse().setBody("""{"results":[{"title":"Obscure Film","genre_ids":[18],"popularity":1.5}]}"""))
        assertEquals(TmdbTitle("MOVIE|obscure film|", listOf(18), 1.5), client.lookup("k", false, "Obscure Film", null))
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        assertEquals(null, client.lookup("k", false, "Nothing", null))
    }
}
