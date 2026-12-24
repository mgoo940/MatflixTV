package com.matflixtv.app.data.addons

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.matflixtv.app.data.db.TitleRow
import com.matflixtv.app.data.model.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AutoLibraryTest {
    private val server = MockWebServer()
    private val stored = LinkedHashMap<String, TmdbTitleEntity>()
    private val dao = object : TmdbTitleDao {
        override suspend fun put(rows: List<TmdbTitleEntity>) { rows.forEach { stored[it.key] = it } }
        override suspend fun all() = stored.values.toList()
        override suspend fun keys() = stored.keys.toList()
    }
    private var library = listOf(TitleRow(1, 1, "Alien (1979)", 1979, 2), TitleRow(2, 1, "Obscure Film", null, 1))
    private val paths = ArrayList<String>()

    private fun answer(body: (String) -> String) { server.dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val p = request.requestUrl!!.encodedPath; synchronized(paths) { paths += p }
            return if (body(p) == "401") MockResponse().setResponseCode(401) else MockResponse().setBody(body(p))
        }
    } }

    private fun lib() = AutoLibrary(TmdbClient(OkHttpClient(), server.url("/")), dao, rows = { _, _ -> library }, inUse = { listOf(1L) },
        language = { "en" }, now = { 1_000_000_000L }, pause = {})

    @After fun stop() = server.shutdown()

    private fun ordinary(p: String) = when {
        p.startsWith("/3/genre/") -> """{"genres":[{"id":27,"name":"Horror"}]}"""
        p.startsWith("/3/discover/movie") -> """{"results":[{"title":"Alien","release_date":"1979-05-25","genre_ids":[27],"popularity":50.0}]}"""
        p.startsWith("/3/search/movie") -> """{"results":[{"title":"Obscure Film","genre_ids":[18],"popularity":1.0}]}"""
        else -> """{"results":[]}"""
    }

    @Test fun fillsGenreListsThenLooksUpTheRest() = runTest {
        answer(::ordinary)
        lib().runOnce("k", listOf(Kind.MOVIE), library = true, trending = false)
        assertEquals("27", stored["MOVIE|alien|1979"]?.genres)
        assertEquals("18", stored["MOVIE|obscure film|"]?.genres)
        assertEquals(1, paths.count { it.startsWith("/3/search/") }) // Alien came from the genre list
    }

    @Test fun notFoundIsStoredAndNotAskedAgain() = runTest {
        answer { p -> if (p.startsWith("/3/search/")) """{"results":[]}""" else ordinary(p) }
        val l = lib()
        l.runOnce("k", listOf(Kind.MOVIE), library = true, trending = false)
        assertEquals("", stored["MOVIE|obscure film|"]?.genres)
        paths.clear()
        l.runOnce("k", listOf(Kind.MOVIE), library = true, trending = false)
        assertEquals(0, paths.count { it.startsWith("/3/search/") })
    }

    @Test fun aTitleWithoutYearMatchesTheListByName() = runTest {
        library = listOf(TitleRow(3, 1, "Alien", null, 1))
        answer(::ordinary)
        lib().runOnce("k", listOf(Kind.MOVIE), library = true, trending = false)
        assertEquals(0, paths.count { it.startsWith("/3/search/") })
    }

    @Test fun refusedKeyStopsThePass() = runTest {
        answer { "401" }
        lib().runOnce("k", listOf(Kind.MOVIE, Kind.SERIES), library = true, trending = true)
        assertEquals(1, paths.size)
        assertTrue(stored.isEmpty())
    }

    @Test fun trendingKeepsTmdbOrder() = runTest {
        answer { p -> if (p.startsWith("/3/trending/movie/week")) """{"results":[{"title":"B","release_date":"2026-01-01"},{"title":"A","release_date":"2025-01-01"}]}""" else ordinary(p) }
        val l = lib()
        l.runOnce("k", listOf(Kind.MOVIE), library = false, trending = true)
        assertEquals(listOf("MOVIE|b|2026", "MOVIE|a|2025"), l.trending.value[Kind.MOVIE]?.take(2))
    }
}
