package com.matflixtv.app.data.sports

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EspnTest {
    private fun fx(name: String) = Json.parseToJsonElement(javaClass.getResource("/espn/$name")!!.readText())
    private val ucl = leagueById("soccer/uefa.champions")!!
    private val eng2 = leagueById("soccer/eng.2")!!

    @Test fun scoreboardEverySport() {
        val games = parseScoreboard(fx("scoreboard-soccer-ucl-20261124.json"), ucl)
        val villa = games.single { it.id == "401915300" }
        assertEquals("Aston Villa", villa.away.name)
        assertEquals("Galatasaray", villa.home.name)
        assertEquals(java.time.Instant.parse("2026-11-24T17:45:00Z").toEpochMilli(), villa.start)
        assertEquals(GameState.PRE, villa.state)
        assertEquals("UEFA Champions League", villa.leagueName)
        assertEquals(8, parseScoreboard(fx("scoreboard-soccer-eng2-20261124.json"), eng2).size)
        for ((f, l) in listOf("scoreboard-nfl.json" to "football/nfl", "scoreboard-nba.json" to "basketball/nba", "scoreboard-nhl.json" to "hockey/nhl", "scoreboard-rugby-urc.json" to "rugby/270557"))
            assertTrue(f, parseScoreboard(fx(f), leagueById(l)!!).isNotEmpty())
        val cricket = parseCricket(fx("cricket-header.json"), leagueById("cricket/header")!!)
        assertTrue(cricket.isNotEmpty())
        assertTrue(cricket.any { it.state == GameState.POST && it.home.score != null })
        assertTrue(cricket.all { it.series?.toIntOrNull() != null }) // the match page 404s on "header" (#70)
    }

    @Test fun badShapesDropGamesNotTheScreen() {
        val bad = Json.parseToJsonElement("""{"events":[{"id":"1"},{"id":"2","date":"x","competitions":[{"competitors":"no"}]}, 3], "leagues": "?"}""")
        assertTrue(parseScoreboard(bad, eng2).isEmpty())
        assertTrue(parseSummary(Json.parseToJsonElement("[]"), eng2).teams.isEmpty())
        assertTrue(parseStandings(Json.parseToJsonElement("{}")).isEmpty())
    }

    @Test fun summaryLineupsFormAndStats() {
        val m = parseSummary(fx("summary-soccer-eng2-post.json"), eng2)
        assertEquals(GameState.POST, m.game!!.state)
        val saints = m.teams.single { it.side.name == "Southampton" }
        assertEquals("4-2-3-1", saints.formation)
        assertEquals(11, saints.starters.size)
        assertEquals(9, saints.subs.size)
        assertEquals(5, saints.form.size)
        assertTrue(m.stats.any { it.label == "Possession" })
        // Keeper, then the back four left to right, two, three, one.
        val lines = lineup(saints.formation, saints.starters).map { l -> l.map { it.name } }
        assertEquals(listOf(listOf("D. Peretz"), listOf("R. Manning", "J. Stephens", "Z. Abbott", "F. Downes"), listOf("J. Ward-Prowse", "C. Bragg"),
            listOf("S. Edozie", "F. Azaz", "T. Fellows"), listOf("C. Larin")), lines)
    }

    @Test fun preMatchGenericPositionsUseFormationPlaces() {
        val m = parseSummary(fx("summary-soccer-ucl-pre-lineups.json"), ucl)
        val villa = m.teams.single { it.side.name == "Aston Villa" }
        val lines = lineup(villa.formation, villa.starters).map { l -> l.map { it.name } }
        // 4-2-3-1: left-back Maatsen (3) ... right-back Harwood-Bellis (2); Gomes (4) and Kamara (8) behind McGinn (11), Manzambi (10), Alysson (7).
        assertEquals(listOf(listOf("Z. Suzuki"), listOf("I. Maatsen", "T. Mings", "V. Lindelöf", "T. Harwood-Bellis"), listOf("J. Gomes", "B. Kamara"),
            listOf("J. McGinn", "J. Manzambi", "Alysson"), listOf("N. Jackson")), lines)
        val gala = m.teams.single { it.side.name == "Galatasaray" }
        assertEquals(listOf(1, 4, 3, 3), lineup(gala.formation, gala.starters).map { it.size })
    }

    @Test fun kitColoursAvoidAClash() {
        val m = parseSummary(fx("summary-soccer-ucl-pre-lineups.json"), ucl)
        val gala = m.teams.single { it.side.name == "Galatasaray" }.side
        val villa = m.teams.single { it.side.name == "Aston Villa" }.side
        assertEquals("aa0031" to "000000", kitColours(gala, villa)) // Villa away in their away colour
        val whiteHome = gala.copy(color = "ffffff")
        val whiteAway = villa.copy(altColor = "fefefe")
        assertEquals("ffffff" to "660e36", kitColours(whiteHome, whiteAway)) // both white: Villa wear their home colour
    }

    @Test fun lineupWithoutFormationStillPlacesEveryone() {
        val ps = listOf("G", "LB", "CD", "RB", "CM", "F").mapIndexed { i, p -> Player("$i", p, p, true, i + 1, false, false) }
        val lines = lineup(null, ps)
        assertEquals(6, lines.flatten().size)
        assertEquals("G", lines[0][0].position)
    }

    @Test fun standingsAndTeams() {
        val t = parseStandings(fx("standings-eng1.json")).single()
        assertEquals(20, t.rows.size)
        assertEquals(1, t.rows[0].rank)
        assertEquals(20, parseTeams(fx("teams-eng1.json")).size)
    }

    @Test fun favouriteTeamBeatsFollowedLeague() {
        val games = parseScoreboard(fx("scoreboard-soccer-eng2-20261124.json"), eng2) + parseScoreboard(fx("scoreboard-soccer-ucl-20261124.json"), ucl)
        val (fav, rest) = favouritesFirst(games, setOf(favouriteKey(Sport.FOOTBALL, "362", "Aston Villa")), setOf("soccer/eng.1", "soccer/eng.2"))
        assertEquals("401915300", fav.first().id) // UCL: not a followed league, but Villa are playing
        assertEquals(9, fav.size)
        assertTrue(rest.none { it.league == eng2 })
        assertFalse(rest.any { it.id == "401915300" })
    }

    @Test fun finishedTeamGameLeavesFavouritesWhenResultsOff() {
        val games = parseScoreboard(fx("scoreboard-soccer-eng2-20261124.json"), eng2) + parseScoreboard(fx("scoreboard-soccer-ucl-20261124.json"), ucl)
        val villa = setOf(favouriteKey(Sport.FOOTBALL, "362", "Aston Villa"))
        val ended = games.single { it.id == "401915300" }.copy(state = GameState.POST)
        val list = games.map { if (it.id == ended.id) ended else it }
        assertTrue(favouritesFirst(list, villa, emptySet(), teamResults = true).first.any { it.id == ended.id })
        assertTrue(favouritesFirst(list, villa, emptySet(), teamResults = false).second.any { it.id == ended.id })
    }

    @Test fun eventChannelNamesNameBothTeams() {
        val wolves = Side("380", "Wolverhampton Wanderers", "Wolves", "WOL", null, null)
        val leeds = Side("357", "Leeds United", "Leeds", "LEE", null, null)
        assertTrue(titleNamesGame("UK| EPL 03: Wolves v Leeds 20:00", wolves, leeds))
        assertFalse(titleNamesGame("UK| Championship PPV 03", wolves, leeds))
    }

    @Test fun clubCalledByItsSharedLastWord() {
        val city = Side("382", "Manchester City", "Man City", "MNC", null, null)
        val bradford = Side("3", "Bradford City", "Bradford", "BRA", null, null)
        // Real UK guide, Main Event (user, 15 Dec): the description calls Man City just "City".
        assertEquals(1, gameMatch("Live Carabao Cup Football. City's defence of the Carabao cup continues with a quarter final clash at home to third-tier Bradford", city, bradford))
        // "City" inside Bradford City's own name doesn't count as Man City.
        assertEquals(null, gameMatch("Bradford City: The Season So Far", city, bradford))
        assertEquals(null, gameMatch("Live EFL: Bradford City v Walsall", city, bradford))
    }

    @Test fun programmeTitlesNameBothTeams() {
        val gala = Side("1", "Galatasaray", "Galatasaray", "GAL", null, null)
        val villa = Side("362", "Aston Villa", "Aston Villa", "AVL", null, null)
        assertTrue(titleNamesGame("Live: Galatasaray v Aston Villa", gala, villa))
        // TNT Sports 2 in a real UK guide (2026-11-24): the title names only the competition, the description the teams.
        assertFalse(titleNamesGame("Live UEFA Champions League", gala, villa))
        assertTrue(titleNamesGame("Live UEFA Champions League Galatasaray v Aston Villa (Kick-off 5.45pm). Coverage of the league phase match from Rams Park.", gala, villa))
        assertTrue(titleNamesGame("UEFA Champions League - Galatasaray vs Aston Villa FC", gala, villa))
        assertEquals(0, gameMatch("Live UEFA Champions League Galatasaray v Aston Villa (Kick-off 5.45pm). Coverage of the league phase match from Rams Park.", gala, villa))
        assertEquals(0, gameMatch("UEFA Champions League - Galatasaray vs Aston Villa FC", gala, villa))
        assertEquals(0, gameMatch("UCL: Aston Villa @ Galatasaray", gala, villa))
        // Real UK goals show (2026-11-24): names the game among others, so it ranks below the match itself.
        assertEquals(1, gameMatch("Live: UEFA Champions League Goals Show Xtra Coverage of all the goals from Tuesday's fixtures, including Manchester City v Napoli, Arsenal v Borussia Dortmund, and Galatasaray v Aston Villa.", gala, villa))
        assertEquals(1, gameMatch("Galatasaray host Aston Villa in Istanbul", gala, villa))
        assertFalse(titleNamesGame("Aston Villa: Season Review", gala, villa))
        val utd = Side("360", "Manchester United", "Man United", "MUN", null, null)
        val spurs = Side("367", "Tottenham Hotspur", "Tottenham", "TOT", null, null)
        assertTrue(titleNamesGame("Live PL: Man Utd v Spurs", utd, spurs))
        assertTrue(titleNamesGame("Brighton & Hove Albion v Man Utd", Side("331", "Brighton & Hove Albion", "Brighton", "BHA", null, null), utd))
    }

    @Test fun keyEventsNewestFirst() {
        val ev = parseSummary(fx("summary-soccer-eng2-post.json"), eng2).events
        assertEquals(EventKind.FULLTIME, ev.first().kind)
        assertEquals(EventKind.KICKOFF, ev.last().kind)
        assertEquals(2, ev.count { it.kind == EventKind.GOAL })
        assertTrue(ev.none { it.who.isEmpty() && it.kind == EventKind.SUB })
        val sub = ev.last { it.kind == EventKind.SUB } // the first substitution of the game
        assertEquals(listOf("Kuryu Matsuki", "Cameron Bragg"), sub.who)
        assertEquals("45'", sub.minute)
        val lastGoal = ev.first { it.kind == EventKind.GOAL }
        assertEquals("90'+5'", lastGoal.minute); assertEquals("376", lastGoal.teamId); assertEquals("Divin Mubama", lastGoal.who.first())
    }

    private val f1 = leagueById("racing/f1")!!

    @Test fun f1WeekendIsOneGamePerSession() {
        val sessions = parseRacing(fx("scoreboard-f1-20261121.json"), f1)
        assertEquals(listOf(RaceSession.FP1, RaceSession.FP2, RaceSession.FP3, RaceSession.QUALIFYING, RaceSession.RACE), sessions.map { it.race!!.session })
        val race = sessions.last()
        assertEquals("Las Vegas Grand Prix", race.race!!.gp)
        assertEquals(GameState.POST, race.state)
        assertEquals("Max Verstappen", race.race!!.order.first().name)
        assertTrue(race.has("racing:106893:Mercedes"))
        assertFalse(race.has("soccer:362:Aston Villa"))
    }

    @Test fun gpNameDropsTheSponsor() {
        assertEquals("Qatar Grand Prix", gpName("Qatar Airways Qatar Grand Prix"))
        assertEquals("São Paulo Grand Prix", gpName("MSC Cruises São Paulo Grand Prix"))
        assertEquals("Mexico City Grand Prix", gpName("Mexico City Grand Prix"))
        assertEquals("Monaco Grand Prix", gpName("Monaco Grand Prix"))
        assertEquals("Bahrain Grand Prix in Malaysia", gpName("Gulf Air Bahrain Grand Prix in Malaysia"))
    }

    @Test fun raceMatchKnowsTheSession() {
        val r = Race("Qatar Grand Prix", RaceSession.QUALIFYING, setOf("qatar", "lusail"), emptyList())
        assertEquals(0, raceMatch("Formula 1: Qatar Grand Prix Qualifying", r))
        assertEquals(1, raceMatch("F1: Qatar Grand Prix", r))
        assertEquals(null, raceMatch("F1: Qatar Grand Prix Sprint Qualifying", r))
        assertEquals(null, raceMatch("Formula 1: Qatar Grand Prix - Race", r))
        assertEquals(null, raceMatch("Formula 1: Las Vegas Grand Prix Qualifying", r))
        assertEquals(null, raceMatch("Qatar v Oman", r))
        assertEquals(0, raceMatch("Formula 1: Qatar GP Race", r.copy(session = RaceSession.RACE)))
        assertEquals(0, raceMatch("F1 Sprint Qualifying Lusail", r.copy(session = RaceSession.SPRINT_QUALIFYING)))
    }

    @Test fun f1DriversAndTeams() {
        val teams = parseDriverTeams(fx("jolpica-driverstandings.json"))
        assertTrue(teams.size >= 20)
        val race = parseRacing(fx("scoreboard-f1-20261121.json"), f1).last().race!!
        assertTrue(race.order.count { driverTeam(it, teams) != null } >= 20)
        assertTrue(sameTeam("Haas F1 Team", "Haas")); assertTrue(sameTeam("RB F1 Team", "Racing Bulls")); assertFalse(sameTeam("Red Bull", "Racing Bulls"))
        val tables = parseStandings(fx("standings-f1.json"))
        assertEquals(2, tables.size)
        assertTrue(tables[0].rows.first().stats["championshipPts"].orEmpty().isNotEmpty())
    }

    @Test fun usualEndIsKickOffPlusTheSportsLength() {
        val g = parseScoreboard(fx("scoreboard-soccer-ucl-20261124.json"), ucl).first()
        assertEquals(g.start + 115 * 60_000L, usualEnd(g))
        val race = parseRacing(fx("scoreboard-f1-20261121.json"), f1)
        assertEquals(race.first().start + 60 * 60_000L, usualEnd(race.first())) // practice
        assertEquals(race.last().start + 120 * 60_000L, usualEnd(race.last()))
    }

    /** 26 Nov: ESPN's "CSU Craiova" is "Universitatea Craiova" in the guide and event channel names, so Brighton's game found nothing. */
    @Test fun clubsMatchOnTheirDistinctiveLastWord() {
        val brighton = Side("331", "Brighton & Hove Albion", "Brighton", "BHA", null, null)
        val craiova = Side("2", "CSU Craiova", "CSU Craiova", "CRA", null, null)
        assertEquals(0, gameMatch("Brighton vs. Universitatea Craiova", brighton, craiova))
        assertEquals(0, gameMatch("Live UEFA Conference League Brighton v Universitatea Craiova (Kick-off 5.45pm).", brighton, craiova))
        // Generic last words stay out: "Leeds United" must not match any "... United".
        val leeds = Side("357", "Leeds United", "Leeds United", "LEE", null, null)
        assertEquals(null, gameMatch("Brighton v Newcastle United", brighton, leeds))
        assertEquals(null, gameMatch("Brighton v Aston Villa", brighton, craiova))
    }

    @Test
    fun levelScoreSettledOnPenaltiesIsADraw() {
        assertEquals("D", formResult("L", "1-1"))  // Carabao Cup, lost the shoot-out
        assertEquals("D", formResult("W", "2 - 2"))
        assertEquals("L", formResult("L", "0-1"))
        assertEquals("W", formResult("W", ""))
    }

    @Test fun golfIsALeaderboardAndUfcACardOfFights() {
        val golf = parseGolf(fx("scoreboard-golf-lpga.json"), leagueById("golf/lpga")!!).single()
        val r = golf.race!!
        assertEquals("CME Group Tour Championship", r.gp)
        assertEquals(GameState.POST, golf.state)
        assertEquals("Jeeno Thitikul", r.order.first().name)
        assertEquals("-24", r.order.first().score)
        assertEquals(0, golfMatch("Live Golf: CME Group Tour Championship", r))
        assertEquals(1, golfMatch("LPGA Tour Golf highlights", r))
        assertEquals(null, golfMatch("CME Group news", r))
        val cup = Race("NASCAR Cup Series at Miami", RaceSession.RACE, setOf("miami"), emptyList())
        assertEquals(0, nascarMatch("NASCAR Cup Series: Miami", cup))
        assertEquals(1, nascarMatch("Live NASCAR", cup))
        assertEquals(null, nascarMatch("NASCAR Truck Series: Miami", cup))
        assertEquals(null, nascarMatch("Miami Dolphins", cup))
        assertEquals("racing", leagueById("nascar/nascar-premier")!!.sport.path)
        assertEquals(Sport.entries.size, Sport.entries.map { it.key }.toSet().size)
        val fights = parseFights(fx("scoreboard-ufc.json"), leagueById("mma/ufc")!!)
        assertEquals(14, fights.size)
        assertTrue(fights.all { it.home.name.isNotEmpty() && it.away.name.isNotEmpty() && it.home.logo != null })
        assertEquals("UFC Fight Night: Adesanya vs Magomedov", fights.first().leagueName)
    }

    /** Shapes as TheSportsDB returned them (2026-11-30), trimmed. */
    @Test fun sportsDbEventsBecomeGames() { // #68
        fun day(id: String, e: String, now: String) = parseSportsDb(kotlinx.serialization.json.Json.parseToJsonElement("""{"events":[$e]}"""), leagueById(id)!!, java.time.Instant.parse(now).toEpochMilli())
        val gp = day("motorsport/4407", """{"idEvent":"1","strEvent":"Valencia GP","strTimestamp":"2026-11-29T13:00:00","strTime":"13:00:00","strStatus":"FT","strVenue":"Circuit Ricardo Tormo",
            "strHomeTeam":null,"strResult":"1\t/Raul Fernandez\t\t/Trackhouse\t/40:46.900\r\n2\t/Marc Marquez\t/Ducati"}""", "2026-11-29T18:00:00Z").single()
        assertEquals(GameState.POST, gp.state)
        assertEquals(listOf("Raul Fernandez", "Marc Marquez"), gp.race!!.order.map { it.name })
        assertEquals(0, sdbMatch("MotoGP: Valencia", gp)); assertEquals(1, sdbMatch("Moto GP review", gp)); assertEquals(null, sdbMatch("Valencia v Betis", gp))
        val ball = """{"idEvent":"2","strEvent":"A vs B","strTimestamp":"2026-12-06T15:00:00","strTime":"15:00:00","strStatus":"NS","strHomeTeam":"TBV Lemgo","strAwayTeam":"Bergischer HC","idHomeTeam":"7","idAwayTeam":"8","intHomeScore":null}"""
        assertEquals(listOf(GameState.PRE, GameState.IN, GameState.POST), listOf("14:00", "15:30", "20:00").map { day("handball/4533", ball, "2026-12-06T$it:00Z").single().state })
        val gaa = day("gaelic/5564", """{"idEvent":"3","strEvent":"x","strTimestamp":"2026-07-26T14:30:00","strTime":"14:30:00","strStatus":"FT","strHomeTeam":"Kerry GAA Football","strAwayTeam":"Mayo GAA Football","intHomeScore":"1","intAwayScore":"1"}""", "2026-07-27T00:00:00Z").single()
        assertEquals("Kerry", gaa.home.name); assertEquals(null, gaa.home.score) // goals without points
        val fight = day("boxing/4445", """{"idEvent":"4","strEvent":"Conah Walker vs Alexis Rocha","strTimestamp":"2026-12-05T00:00:00","strTime":"00:00:00","strStatus":null,"strHomeTeam":null}""", "2026-12-05T12:00:00Z").single()
        assertEquals("Conah Walker" to "Alexis Rocha", fight.home.name to fight.away.name)
        assertEquals(false, fight.timed); assertEquals(GameState.PRE, fight.state)
        assertEquals(emptyList<Game>(), parseSportsDb(kotlinx.serialization.json.Json.parseToJsonElement("""{"events":null}"""), leagueById("darts/4554")!!))
    }

    @Test fun cricketScoreSplitsFromItsOvers() { // #70
        fun side(score: String?) = Side("1", "A", "A", "A", null, score)
        assertEquals("78", side("78 (23.2/50 ov, target 224)").shortScore)
        assertEquals("23.2/50 ov, target 224", side("78 (23.2/50 ov, target 224)").overs)
        assertEquals("250 & 123/3", side("250 & 123/3").shortScore)
        assertEquals("", side("2").overs)
        assertEquals("", side(null).shortScore)
    }

    @Test fun aTestMatchStaysOnTodayWhileItIsPlayed() { // #68
        val day = java.time.LocalDate.of(2026, 11, 27); val utc = java.time.ZoneOffset.UTC
        fun on(state: GameState, d: java.time.LocalDate, today: java.time.LocalDate) = cricketOn(
            parseCricket(fx("cricket-header.json"), leagueById("cricket/header")!!).first()
                .copy(start = day.atTime(5, 0).toInstant(utc).toEpochMilli(), state = state), d, today, utc)
        assertTrue(on(GameState.PRE, day, day))
        assertTrue(on(GameState.IN, day.plusDays(3), day.plusDays(3)))
        assertFalse(on(GameState.IN, day.plusDays(4), day.plusDays(3))) // not tomorrow
        assertFalse(on(GameState.POST, day.plusDays(3), day.plusDays(3)))
    }

    @Test fun theSportsDbLimit() {
        val l = RequestLimit(max = 3, windowMs = 60_000)
        assertTrue((0..2).all { l.take(1_000L * it) })
        assertFalse(l.take(3_000))
        assertEquals(60_001, l.until)
        assertFalse(l.take(59_000))
        assertTrue(l.take(60_500)) // the first is a minute old
        assertFalse(l.take(60_600))
        l.refused(100_000, 120)
        assertFalse(l.take(219_000))
        assertTrue(l.take(220_000))
    }

    private fun js(s: String) = Json.parseToJsonElement(s)
    private fun at(iso: String, state: GameState = GameState.PRE, detail: String = "") = Side("1", "A", "A", "A", null, null)
        .let { Game(iso, leagueById("handball/4533")!!, "X", null, java.time.Instant.parse(iso).toEpochMilli(), state, detail, it, it, emptyList()) }

    @Test fun tennisIsTheToursSinglesOfTheDay() {
        val utc = java.time.ZoneOffset.UTC; val d = java.time.LocalDate.of(2026, 9, 1)
        val men = parseTennis(fx("scoreboard-tennis.json"), leagueById("tennis/atp")!!, d, utc)
        val women = parseTennis(fx("scoreboard-tennis.json"), leagueById("tennis/wta")!!, d, utc)
        assertEquals(3, men.size); assertEquals(3, women.size)
        assertTrue(men.none { m -> women.any { it.id == m.id } })
        assertTrue(men.all { it.state == GameState.POST && it.home.logo != null && it.detail.matches(Regex("(\\d+-\\d+ ?)+")) && maxOf(it.home.score!!.toInt(), it.away.score!!.toInt()) >= 2 })
        assertEquals("US Open · ATP", men.first().leagueName)
        assertEquals(emptyList<Game>(), parseTennis(fx("scoreboard-tennis.json"), leagueById("tennis/atp")!!, d.plusDays(1), utc))
        assertEquals(0, tennisMatch("${men[0].home.name} v ${men[0].away.name}", men[0]))
        assertEquals(1, tennisMatch("Live Tennis: US Open", men[0])); assertEquals(null, tennisMatch("US Open golf", men[0]))
    }

    @Test fun aFullSportsDbDayAsksForItsRounds() {
        fun day(vararg rounds: String) = js("""{"events":[${rounds.joinToString(",") { """{"intRound":"$it","strSeason":"2026"}""" }}]}""")
        assertEquals(listOf("15" to "2026"), sdbRounds(day("15", "15", "15")))
        assertEquals(emptyList<Any>(), sdbRounds(day("15", "15")))           // not full
        assertTrue(roundPerEvent(sdbRounds(day("121", "122", "123"))))       // boxing: a round per card
        assertFalse(roundPerEvent(sdbRounds(day("15", "15", "15"))))
        assertEquals(emptyList<Any>(), sdbRounds(day("0", "0", "0")))
        assertEquals(emptyList<Any>(), sdbRounds(js("""{"events":null}""")))
    }

    @Test fun sportsDbNextEventRulesDaysOut() {
        val d = java.time.LocalDate.of(2026, 12, 5)
        assertFalse(sdbMayPlay(js("""{"events":null}"""), d))
        assertFalse(sdbMayPlay(js("""{"events":[{"dateEvent":"2027-03-06"}]}"""), d))
        assertTrue(sdbMayPlay(js("""{"events":[{"dateEvent":"2026-12-07"}]}"""), d)) // its practice may be on the 5th
        assertTrue(sdbMayPlay(js("""{"events":[{"dateEvent":"2026-12-03"}]}"""), d))
        assertTrue(sdbMayPlay(js("""{"events":[{"dateEvent":null}]}"""), d))
    }

    @Test fun sportsDbDaysKeepUnlessAScoreIsToCome() {
        val t = java.time.LocalDate.of(2026, 12, 5); val h = 3_600_000L
        assertEquals(0L, sdbMaxAge(null, t, t))
        assertEquals(6 * h, sdbMaxAge(emptyList(), t, t))
        assertEquals(h / 2, sdbMaxAge(listOf(at("2026-12-05T15:00:00Z")), t, t))
        assertEquals(h / 2, sdbMaxAge(listOf(at("2026-12-05T15:00:00Z", GameState.POST)), t, t)) // over by the clock, no result yet
        assertEquals(6 * h, sdbMaxAge(listOf(at("2026-12-05T15:00:00Z", GameState.POST, "FT")), t, t))
        assertEquals(6 * h, sdbMaxAge(listOf(at("2026-12-06T15:00:00Z")), t.plusDays(1), t))
        assertEquals(Long.MAX_VALUE, sdbMaxAge(emptyList(), t.minusDays(2), t))
    }

    @Test fun gamesAfterMidnightAreInEspnsDayBefore() {
        assertTrue(startsTheDayBefore(leagueById("basketball/nba")!!, 0)); assertTrue(startsTheDayBefore(leagueById("soccer/usa.1")!!, 0))
        assertFalse(startsTheDayBefore(leagueById("soccer/eng.1")!!, 0)); assertTrue(startsTheDayBefore(leagueById("soccer/eng.1")!!, 10))
        assertFalse(startsTheDayBefore(leagueById("tennis/atp")!!, 10)); assertFalse(startsTheDayBefore(leagueById("handball/4533")!!, 10))
        val now = java.time.Instant.parse("2026-12-05T00:40:00Z").toEpochMilli()
        assertEquals(0L, spillMaxAge(listOf(at("2026-12-05T00:30:00Z", GameState.IN)), now))
        assertEquals(0L, spillMaxAge(listOf(at("2026-12-05T00:41:00Z")), now))
        assertEquals(30 * 60_000L, spillMaxAge(listOf(at("2026-12-05T03:00:00Z")), now))
        assertEquals(6 * 3_600_000L, spillMaxAge(listOf(at("2026-12-05T00:10:00Z", GameState.POST)), now))
    }

    @Test fun leaguesAreUniqueAndEveryRegionHasAName() {
        assertEquals(LEAGUES.size, LEAGUES.map { it.id }.toSet().size)
        // The team picker and the tables list them without their country.
        assertEquals(emptyList<String>(), LEAGUES.groupBy { it.sport to it.name }.filter { it.value.size > 1 }.map { it.key.second })
        val named = setOf(Region.NONE, Region.ENGLAND, Region.SCOTLAND, Region.EUROPE, Region.ASIA, Region.INTERNATIONAL)
        assertTrue(Region.entries.all { it in named || it.country != null })
    }

    @Test fun cricketPanelLeavesYouthAndClubsOut() {
        val games = parseCricketPanel(fx("cricket-panel.json"), leagueById("cricket/header")!!)
        assertEquals(listOf("Namibia", "South Africa", "Baroda"), games.map { it.home.name }) // internationals first
        assertEquals("21320", games.first().series)
        assertEquals("ICC Cricket World Cup Qualifier Play-off", games.first().leagueName)
    }

    @Test fun onlySomeSportsKickOff() =
        assertEquals(listOf(Sport.FOOTBALL, Sport.AMERICAN_FOOTBALL, Sport.RUGBY, Sport.RUGBY_LEAGUE), Sport.entries.filter(::kicksOff))
}
