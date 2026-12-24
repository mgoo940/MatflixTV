package com.matflixtv.app.data.sports

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** #58: answers that can't have changed are read from the cache instead of asking ESPN again. */
class EspnClientTest {
    private val asked = mutableListOf<String>()
    private var code = 200
    private var answer: (String) -> String = { """{"events":[],"children":[]}""" }
    private val agents = mutableListOf<String?>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        asked += chain.request().url.toString(); agents += chain.request().header("User-Agent")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("OK")
            .body(answer(chain.request().url.toString()).toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val espn = EspnClient(http, Json, kotlin.io.path.createTempDirectory("espn").toFile())
    private val pl = leagueById("soccer/eng.1")!!

    @Test fun pastDaysAndStandingsAreAskedOnceTodayEveryTime() = runBlocking {
        repeat(2) { espn.day(listOf(pl), LocalDate.now().minusDays(5)) }
        repeat(2) { espn.standings(pl) }
        repeat(2) { espn.day(listOf(pl), LocalDate.now()) }
        assertEquals(4, asked.size) // past day 1, standings 1, today 2
        assertTrue(agents.all { it!!.startsWith("Matflix TV/") })
    }

    @Test fun emptyDaysAheadAreOneRequestPerSportsDbLeague() = runBlocking {
        for (d in 1L..4L) espn.day(listOf(leagueById("darts/4554")!!), LocalDate.now().plusDays(d))
        assertEquals(1, asked.size)
        assertTrue("eventsnextleague" in asked.single())
    }

    @Test fun espnIsLeftAloneOnceItRefuses() = runBlocking {
        code = 429
        repeat(3) { espn.day(listOf(pl), LocalDate.now()) }
        assertEquals(1, asked.size)
    }

    @Test fun oneEspnHostRefusingAsksTheOtherAndKeepsGoing() = runBlocking {
        val refused = "site.web.api.espn.com"
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString(); asked += url
            val no = chain.request().url.host == refused
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (no) 403 else 200).message("OK")
                .body((if (no) "<HTML>Access Denied</HTML>" else """{"events":[],"children":[]}""").toResponseBody("application/json".toMediaType())).build()
        }.build()
        val espn = EspnClient(http, Json, kotlin.io.path.createTempDirectory("espn").toFile())
        repeat(2) { assertTrue(espn.day(listOf(pl), LocalDate.now()) != null) }
        assertEquals(4, asked.size) // each day: the refused host, then the other; no pause
        assertTrue(asked.count { "://site.api.espn.com/" in it } == 2)
    }

    @Test fun aBusyBoxingDayShowsEveryCard() = runBlocking {
        val day = LocalDate.now()
        fun card(n: Int, d: LocalDate = day) = """{"idEvent":"$n","strEvent":"A$n vs B$n","intRound":"$n","strSeason":"2026","dateEvent":"$d","strTimestamp":"${d}T20:00:00","strTime":"20:00:00","strStatus":"NS"}"""
        // Cards 9 to 13 are the day's; its answer has three of them.
        answer = { url -> Regex("r=(\\d+)").find(url)?.groupValues?.get(1)?.toInt()?.let { """{"events":[${card(it, if (it in 9..13) day else day.plusDays(7))}]}""" }
            ?: """{"events":[${listOf(10, 11, 12).joinToString(",") { card(it) }}]}""" }
        val games = espn.day(listOf(leagueById("boxing/4445")!!), day)!!.value
        assertEquals((9..13).toSet(), games.map { it.id.removePrefix("sdb").toInt() }.toSet())
        assertEquals(5, asked.size) // the day, 13, 14 (another day's), 9, 8
    }

    @Test fun theDayBeforeIsNotReadAgainEveryMinute() = runBlocking {
        repeat(3) { espn.day(listOf(leagueById("basketball/nba")!!), LocalDate.now()) }
        assertEquals(4, asked.size) // today three times, yesterday once
    }

    @Test fun superLeagueIsConfiguredAlongsideNrlInRugbyLeague() = runBlocking {
        val rlLeagues = LEAGUES.filter { it.sport == Sport.RUGBY_LEAGUE }
        assertTrue("Expected NRL in RUGBY_LEAGUE", rlLeagues.any { it.name == "NRL" })
        val superLeague = rlLeagues.firstOrNull { it.name == "Super League" }
        assertTrue("Expected Super League in RUGBY_LEAGUE", superLeague != null)
        assertTrue(superLeague!!.sdb)
        assertEquals("4415", superLeague.slug)
        assertEquals("rugby-league/4415", superLeague.id)
        assertEquals(superLeague, leagueById("rugby-league/4415"))
        espn.day(listOf(superLeague), LocalDate.now())
        assertTrue("Expected TheSportsDB request for league 4415: $asked", asked.any { "4415" in it })
    }
}
