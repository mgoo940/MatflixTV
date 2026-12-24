package com.matflixtv.app.data.source

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.security.Login
import com.matflixtv.app.data.security.withLogin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class) // Plex logs per library (android.util.Log)
class PlexSourceTest {
    private val server = MockWebServer()
    private val pages = java.util.Collections.synchronizedList(mutableListOf<String>()) // pages are fetched in parallel
    private var showPageSize: String? = null
    private val reports = java.util.Collections.synchronizedList(mutableListOf<String>())

    // Shapes as the user's server returns them (2026-11-22), trimmed.
    private val sections = """{"MediaContainer":{"Directory":[{"key":"1","type":"movie","title":"Movies"},{"key":"28","type":"movie","title":"Adult"},
        {"key":"3","type":"show","title":"TV Shows"},{"key":"40","type":"artist","title":"Music"}]}}"""
    private fun moviePage(start: Int) = """{"MediaContainer":{"totalSize":3,"Metadata":[""" +
        (start until minOf(start + 2, 3)).joinToString(",") { i ->
            """{"ratingKey":"m$i","title":"Movie $i","year":2020,"audienceRating":7.5,"addedAt":1648596575,"thumb":"/library/metadata/m$i/thumb/1",
               "Media":[{"videoResolution":"1080","Part":[{"key":"/library/parts/$i/file.mkv","container":"mkv"}]}]}"""
        } + "]}}"
    private val shows = """{"MediaContainer":{"totalSize":1,"Metadata":[{"ratingKey":"s1","title":"Show","year":2019,"addedAt":1000}]}}"""
    private val show = """{"MediaContainer":{"Metadata":[{"ratingKey":"s1","title":"Show","summary":"Plot","art":"/art/1","Genre":[{"tag":"Drama"}]}]}}"""
    private val leaves = """{"MediaContainer":{"size":2,"Metadata":[
        {"ratingKey":"e1","title":"Pilot","parentIndex":1,"index":1,"duration":2616740,"Media":[{"Part":[{"key":"/library/parts/91/file.mkv"}]}]},
        {"ratingKey":"e2","title":"No file","parentIndex":1,"index":2}]}}"""

    private fun source(skip: Set<String> = setOf("28")) = PlexSource(server.url("/").toString(), "srvtoken", "cid", skip, OkHttpClient(), xtreamJson())

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val u = request.requestUrl!!
                if (request.getHeader("X-Plex-Token") != "srvtoken") return MockResponse().setResponseCode(401)
                if (u.encodedPath.startsWith("/:/")) { reports += u.encodedPath + "?" + u.encodedQuery; return MockResponse() }
                return MockResponse().setBody(when (u.encodedPath) {
                    "/library/sections" -> sections
                    "/library/sections/1/all" -> { pages += u.queryParameter("X-Plex-Container-Start")!!; moviePage(pages.last().toInt()) }
                    "/library/sections/3/all" -> { showPageSize = u.queryParameter("X-Plex-Container-Size"); shows }
                    "/library/metadata/s1" -> show
                    "/library/metadata/e9" -> if (u.queryParameter("includeMarkers") != "1") show else """{"MediaContainer":{"Metadata":[{"ratingKey":"e9","Marker":[
                        {"type":"credits","startTimeOffset":9000,"endTimeOffset":9900},{"type":"intro","startTimeOffset":1000,"endTimeOffset":61000}]}]}}"""
                    "/library/metadata/e10", "/library/metadata/e11", "/library/metadata/e12" -> if (u.queryParameter("includeChapters") != "1") show else {
                        val ch = when (u.encodedPath.substringAfterLast('/')) {
                            "e10" -> listOf("Part 01" to 0..339, "Intro" to 339..397, "Credits" to 3512..3568)
                            "e11" -> listOf("Chapter 01" to 0..5, "Intro" to 5..64, "Opening Credits" to 292..335)
                            else -> listOf("Chapter 01" to 0..60, "Introducing Walt" to 60..120, "Opening" to 120..900)
                        }
                        ch.joinToString(",", """{"MediaContainer":{"Metadata":[{"ratingKey":"e","Chapter":[""", "]}]}}") { (t, r) ->
                            """{"tag":"$t","startTimeOffset":${r.first * 1000},"endTimeOffset":${r.last * 1000}}""" }
                    }
                    "/library/metadata/m7" -> """{"MediaContainer":{"Metadata":[{"ratingKey":"m7","Media":[{"Part":[{"key":"/library/parts/7/f.mp4","Stream":[
                        {"streamType":1,"codec":"h264"},{"streamType":3,"codec":"srt","languageCode":"fre"},
                        {"streamType":3,"key":"/library/streams/7","codec":"srt","languageCode":"eng","displayTitle":"English (SRT External)"},
                        {"streamType":3,"key":"/library/streams/8","codec":"ass"},{"streamType":3,"key":"/library/streams/9","codec":"pgs"}]}]}]}]}}"""
                    "/library/metadata/s1/allLeaves" -> leaves
                    "/library/onDeck" -> """{"MediaContainer":{"Metadata":[
                        {"type":"episode","ratingKey":"e2","grandparentRatingKey":"s1","viewOffset":456539,"duration":3114195,"lastViewedAt":1795383579},
                        {"type":"episode","ratingKey":"e3","grandparentRatingKey":"s1","duration":437984,"lastViewedAt":1795374398},
                        {"type":"movie","ratingKey":"m1","viewOffset":1627316,"duration":5800480,"lastViewedAt":1795262856}]}}"""
                    else -> return MockResponse().setResponseCode(404)
                })
            }
        }
    }

    @After fun tearDown() = server.shutdown()

    @Test fun librariesBecomeCategoriesAndSkippedOnesAreNeverFetched() = runTest {
        val s = source()
        assertEquals(listOf("1" to "Movies"), s.vodCategories().map { it.remoteId to it.name })
        assertEquals(listOf(Kind.SERIES), s.seriesCategories().map { it.kind })
        assertTrue(s.liveChannels().isEmpty())
    }

    @Test fun moviesArePagedAndKeepTheTokenOutOfSavedLinks() = runTest {
        val src = source()
        val movies = src.movies()
        assertEquals(listOf("m0", "m1", "m2"), movies.map { it.remoteId })
        assertEquals(listOf("0", "2"), pages) // the server sent 2 per page
        val m = movies.first()
        assertEquals("1", m.categoryRemoteId); assertEquals(1648596575000L, m.added); assertEquals(7.5, m.rating!!, 0.0)
        assertFalse("srvtoken" in m.streamUrl!!); assertFalse("srvtoken" in m.poster!!)
        val played = withLogin(m.streamUrl!!, Login("cid", "srvtoken"))
        assertTrue(played.endsWith("/library/parts/0/file.mkv?X-Plex-Token=srvtoken"))
        assertTrue(withLogin(m.poster!!, Login("cid", "srvtoken")).contains("X-Plex-Token=srvtoken"))
    }

    @Test fun seriesUseSmallPages() = runTest {
        assertEquals(listOf("s1"), source().series().map { it.remoteId })
        assertEquals("500", showPageSize) // a 2000-show page passed the 60 s timeout on a busy shared server
    }

    @Test fun seriesDetailListsPlayableEpisodes() = runTest {
        val d = source().seriesDetail("s1")
        assertEquals("Plot", d.plot); assertEquals("Drama", d.genre)
        assertEquals(1, d.episodes.size) // the one without a file is left out
        assertEquals(1 to 1, d.episodes[0].season to d.episodes[0].number); assertEquals(2616, d.episodes[0].durationSecs)
    }

    @Test fun onDeckPositionsBecomeResumePoints() = runTest {
        assertEquals(listOf(ResumePoint(Kind.SERIES, "s1", "e2", 456539, 3114195, 1795383579000), // next-up e3 has no position: left out
            ResumePoint(Kind.MOVIE, "m1", "", 1627316, 5800480, 1795262856000)), source().resumePoints())
    }

    @Test fun progressGoesBackToPlex() = runTest {
        val s = source()
        fun r(pos: Long, watched: Boolean, ep: String = "") = ProgressReport(Kind.SERIES, "s1", ep, pos, 3_000_000, watched, "Show", null)
        s.reportProgress(r(456_000, false, "e2")); s.reportProgress(r(0, true, "e2")); s.reportProgress(r(0, false))
        assertEquals(listOf("/:/progress?key=e2&identifier=com.plexapp.plugins.library&time=456000&state=stopped",
            "/:/scrobble?key=e2&identifier=com.plexapp.plugins.library", "/:/unscrobble?key=s1&identifier=com.plexapp.plugins.library"), reports)
    }

    @Test fun connectionsDirectLocalHttpsFirst() {
        val c = listOf(PlexConnection("https://relay", local = false, relay = true, protocol = "https"),
            PlexConnection("http://remote:80", protocol = "http"), PlexConnection("https://remote:443", protocol = "https"),
            PlexConnection("https://lan.plex.direct", local = true, protocol = "https"))
        assertEquals(listOf("https://lan.plex.direct", "https://remote:443", "http://remote:80", "https://relay"), orderedUris(c))
    }

    @Test fun adultLibrariesStartUnticked() {
        assertTrue(plexSkipByDefault("Adult")); assertTrue(plexSkipByDefault("XXX movies")); assertFalse(plexSkipByDefault("Movies - 4K"))
    }

    @Test fun externalSubtitlesOnly() = runTest {
        val subs = source().subtitles("m7")
        assertEquals(2, subs.size) // embedded (no key) and pgs left out
        assertEquals("/library/streams/7", subs[0].url.toHttpUrl().encodedPath); assertEquals("~iptvp~", subs[0].url.toHttpUrl().queryParameter("X-Plex-Token"))
        assertEquals("utf-8", subs[0].url.toHttpUrl().queryParameter("encoding"))
        assertEquals("application/x-subrip", subs[0].mime); assertEquals("eng", subs[0].language); assertEquals("English (SRT External)", subs[0].label)
        assertEquals("text/x-ssa", subs[1].mime)
    }

    @Test fun introMarker() = runTest { // #71
        assertEquals(1_000L..61_000L, source().intro("e9"))
        assertEquals(null, source().intro("s1"))
    }

    @Test fun introFromChapters() = runTest { // #71: no markers, named chapters (MobLand)
        assertEquals(339_000L..397_000L, source().intro("e10"))
        assertEquals("the title sequence, not the cold open called Intro", 292_000L..335_000L, source().intro("e11"))
        assertEquals("other titles, and an opening too long for one", null, source().intro("e12"))
    }
}
