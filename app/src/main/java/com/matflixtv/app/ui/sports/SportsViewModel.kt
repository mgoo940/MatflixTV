package com.matflixtv.app.ui.sports

import kotlinx.coroutines.awaitAll
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.sports.EspnClient
import com.matflixtv.app.data.sports.Fetched
import com.matflixtv.app.data.sports.Game
import com.matflixtv.app.data.sports.GameState
import com.matflixtv.app.data.sports.LEAGUES
import com.matflixtv.app.data.sports.League
import com.matflixtv.app.data.sports.Match
import com.matflixtv.app.data.sports.Side
import com.matflixtv.app.data.sports.Sport
import com.matflixtv.app.data.sports.Table
import com.matflixtv.app.data.sports.favouritesFirst
import com.matflixtv.app.data.sports.teamNames
import com.matflixtv.app.data.sports.gameMatch
import java.time.LocalDate

enum class SportsPage { GAMES, TEAMS, LEAGUES, STANDINGS, SETTINGS }

/** Change sport's first choice, as [AppSettings.sportsSport] keeps it (#68). */
const val ALL_SPORTS = "all"

/** Where a game is on: the channel and the programme that names both teams. */
data class OnTv(val ch: ChannelEntity, val p: GuideProgramme) { fun liveAt(t: Long) = p.start <= t && t < p.stop }

/** Two copies of a channel name can be the same channel unless both name a country and they differ ("VIP:" names none). */
internal fun sameCountry(a: String?, b: String?) = a == null || b == null || a == b

private val RADIO = Regex("""\bradio\b|\btalk\s?sport\b""", RegexOption.IGNORE_CASE)
/** Sound only, and its commentary runs ahead of every TV picture: offered for a game after the TV channels. */
internal fun isRadio(name: String) = RADIO.containsMatchIn(name)

/** The preview pane: a game, and the channel playing it (null = the score card). */
data class Pane(val game: Game, val tv: OnTv?, val looked: Boolean)

/** The box's big cards: the favourite teams' games, then the game [picked] below them. */
internal fun boxGames(heroes: List<Game>, picked: Game?) = if (picked == null || heroes.any { it.id == picked.id }) heroes else heroes + picked

/** Game reminders (#96) pop up this long before kick-off. */
const val REMIND_BEFORE_GAME = 5 * 60_000L

/** A game worth a reminder: still to start, at a known time, one of [keys]' teams playing (race weekends left out: every session would remind). */
internal fun remindable(g: Game, keys: Set<String>) = g.state == GameState.PRE && g.timed && g.race == null && keys.any(g::has)

class SportsViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as IptvApp).container
    private val espn by lazy { EspnClient(c.http, c.json, java.io.File(app.cacheDir, "espn")) }
    val settings: StateFlow<AppSettings> = c.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    // Kept here, so Back from a match page returns to the same page, day and card.
    var page = MutableStateFlow(SportsPage.GAMES)
    val dayOffset = MutableStateFlow(0)
    var lastFocusedGame: String? = null
    /** Set when a match page opens: on return the screen puts focus back on [lastFocusedGame]. */
    var returning = false

    /** The day's games for the sport; null before the first answer. [failed]: no answer and no cache. */
    val games = MutableStateFlow<Fetched<List<Game>>?>(null)
    val failed = MutableStateFlow(false)
    val pane = MutableStateFlow<Pane?>(null)
    /** True once the user picked a preview: auto-play then leaves the pane alone until the day or sport changes. */
    var paneManual by androidx.compose.runtime.mutableStateOf(false)
        private set
    private var shownKey: Pair<List<Sport>, Int>? = null

    fun sport(s: AppSettings = settings.value): Sport =
        Sport.entries.find { it.key == s.sportsSport && it.key in s.sports } ?: Sport.entries.firstOrNull { it.key in s.sports } ?: Sport.FOOTBALL

    /** The sports Games shows: the one picked, or all of them. */
    fun gameSports(s: AppSettings = settings.value): List<Sport> = if (s.sportsSport == ALL_SPORTS) Sport.entries.filter { it.key in s.sports } else listOf(sport(s))

    /** Today's games from SportsHub's last saved fetch: no network, no channel lookups (Home's event check). */
    suspend fun savedToday(): List<Game> = espn.day(dayLeagues(gameSports()), LocalDate.now(), cacheOnly = true)?.value.orEmpty()

    fun leagues(s: Sport) = LEAGUES.filter { it.sport == s }

    /** The leagues whose games a day shows: opt-in ones only when followed. */
    private fun dayLeagues(s: List<Sport>) = LEAGUES.filter { it.sport in s }.filter { !it.optIn || it.id in settings.value.sportsLeagues }

    fun day(): LocalDate = LocalDate.now().plusDays(dayOffset.value.toLong())

    /** SportsHub › Game reminders (#96): the followed team's game whose popup shows; answering clears it. */
    val dueGame = MutableStateFlow<Game?>(null)
    // shortcut: kept in memory, so a restart before kick-off reminds again; persist it if that annoys anyone.
    private val reminded = HashSet<String>()

    /** While the app is open with reminders on: today's games of followed teams, each one's popup [REMIND_BEFORE_GAME] before it starts. */
    suspend fun watchReminders() {
        while (true) {
            val keys = settings.value.sportsTeams.map { com.matflixtv.app.data.sports.favouriteTeamKey(it) }.toSet()
            val sports = Sport.entries.filter { sp -> keys.any { it.startsWith(sp.key + ":") } }
            val now = System.currentTimeMillis()
            val next = (if (keys.isEmpty()) null else runCatching { espn.day(dayLeagues(sports), LocalDate.now()) }.getOrNull())?.value.orEmpty()
                .filter { g -> remindable(g, keys) && g.id !in reminded }.sortedBy { it.start }
            next.firstOrNull { it.start - REMIND_BEFORE_GAME <= now }?.takeIf { dueGame.value == null }?.let { reminded += it.id; dueGame.value = it }
            val wait = next.firstOrNull { it.id !in reminded }?.let { it.start - REMIND_BEFORE_GAME - now } ?: (30 * 60_000L)
            delay(wait.coerceIn(30_000L, 30 * 60_000L))
        }
    }

    suspend fun warm(strip: List<String>) {
        c.providerRepository.activeProviderId.first()?.let { c.search.warm(it, strip, listOf(com.matflixtv.app.data.model.Kind.LIVE)) }
    }

    fun update(change: (AppSettings) -> AppSettings) { viewModelScope.launch { c.settings.update(change) } }

    /** Polls while the caller (the screen's LaunchedEffect) is alive: every 60 s with a live game, else at the next kick-off or 15 min. */
    suspend fun poll(sports: List<Sport>, offset: Int, strip: List<String>) {
        // Same sport and day as last time (back from a match page or full screen): keep what's shown, refresh in place.
        if (shownKey != sports to offset) { games.value = null; failed.value = false; paneManual = false; pane.value = null }
        // SportsHub opened again: a favourite team's game comes first, not the last game browsed.
        else if (!returning && heroes(games.value?.value.orEmpty()).isNotEmpty()) paneManual = false
        shownKey = sports to offset
        // Nothing shown yet: the last saved games at once ("Updated hh:mm"), and the preview's channel lookup starts from them
        // (teams and kick-off don't change) while ESPN answers.
        if (games.value == null) espn.day(dayLeagues(sports), LocalDate.now().plusDays(offset.toLong()), cacheOnly = true)?.let {
            games.value = it
            viewModelScope.launch { autoPane(strip) }
        }
        while (true) {
            val leagues = dayLeagues(sports)
            // All sports is ~50 leagues: each minute only those playing (or about to) are asked again.
            val soon = System.currentTimeMillis() + 90_000
            val quiet = if (sports.size == 1 || games.value?.stale != false) emptySet() else
                leagues.toSet() - games.value!!.value.filter { it.state == GameState.IN || it.state == GameState.PRE && it.start < soon }.map { it.league }.toSet()
            val asked = System.currentTimeMillis()
            val got = espn.day(leagues, LocalDate.now().plusDays(offset.toLong()), quiet = quiet)
            android.util.Log.i("SportsHub", "day +$offset: ${leagues.size} leagues, ${got?.value?.size} games in ${System.currentTimeMillis() - asked} ms")
            if (got != null) games.value = got
            failed.value = got == null && games.value == null
            autoPane(strip)
            val list = games.value?.value.orEmpty()
            val now = System.currentTimeMillis()
            val nextKickOff = list.filter { it.state == GameState.PRE && it.start > now }.minOfOrNull { it.start }
            val wait = when {
                got == null || got.stale -> 60_000L // offline, or some league refused: try again soon
                list.any { it.state == GameState.IN } -> 60_000L
                nextKickOff != null -> (nextKickOff - now + 30_000).coerceIn(60_000L, 15 * 60_000L)
                else -> 15 * 60_000L
            }
            // Leagues TheSportsDB's limit left out: as soon as it allows.
            val limited = espn.limitedUntil - System.currentTimeMillis()
            delay(if (limited > 0 && leagues.any { it.sdb }) minOf(wait, limited + 500) else wait)
        }
    }

    /** Favourite teams' games: each gets the big card at the top of the favourites box. */
    fun heroes(list: List<Game>, s: AppSettings = settings.value): List<Game> {
        val keys = s.sportsTeams.map { com.matflixtv.app.data.sports.favouriteTeamKey(it) }
        return favouritesFirst(list, s.sportsTeams, emptySet(), s.sportsTeamResults).first.filter { g -> keys.any(g::has) && (s.sportsTeamResults || g.state != GameState.POST) }
    }

    /** Favourite team's game first; the first favourite whose programme is on now plays, else the first favourite's score card. */
    private suspend fun autoPane(strip: List<String>) {
        val s = settings.value
        val favs = favouritesFirst(games.value?.value.orEmpty(), s.sportsTeams, s.sportsLeagues, s.sportsTeamResults).first
        val shown = pane.value
        if (paneManual && shown != null) {
            // Keep the picked game, with its fresh score.
            pane.value = shown.copy(game = games.value?.value?.find { it.id == shown.game.id } ?: shown.game)
            return
        }
        val now = System.currentTimeMillis()
        // The first favourite's card at once; a channel lookup only for games on now or about to start (one per game, in turn:
        // every favourite took ~30 s with cups followed, and the preview switched game when one turned up).
        if (shown == null) pane.value = favs.firstOrNull()?.let { Pane(it, null, false) }
        val live = favs.filter { it.state == GameState.IN || it.state == GameState.PRE && it.start - now < 15 * 60_000 }
        for (g in live) {
            val tv = onTv(g, strip)
            if (tv != null && tv.liveAt(now)) { pane.value = Pane(g, tv, true); return }
        }
        pane.value = favs.firstOrNull()?.let { Pane(it, null, false) }
    }

    /** Preview button: that game in the pane (playing if a channel shows it now). */
    fun preview(g: Game, strip: List<String>) {
        paneManual = true
        pane.value = Pane(g, null, false)
        viewModelScope.launch { pane.value = Pane(g, onTv(g, strip), true) }
    }

    /** Per game: (time, category writes, channels): a category hidden or shown drops out at once; a single hidden channel within 5 min. */
    private val tvCache = HashMap<String, Triple<Long, Long, List<OnTv>>>()
    private val categoryNames = HashMap<Long, String?>()

    /**
     * EPG lookup: a programme on at kick-off (or now) naming both teams in its title or description, on a channel in a shown
     * category (the search index leaves hidden ones out). Title matches beat description ones; then a channel in the TV's
     * language (from its name or category, e.g. "FR| Canal+ Sport"); then the earliest start.
     * Cached 5 min per game: auto-play asks for every favourite on each live poll.
     */
    private val ENDED_EVENT = Regex("""^\W*(ended|end)\b""", RegexOption.IGNORE_CASE)

    suspend fun onTv(g: Game, strip: List<String>): OnTv? = whereToWatch(g, strip).firstOrNull()

    /** A failed search counts as no hits, but a cancelled one stops the lookup: caching it as "no channel" hid games for 5 min. */
    private inline fun <T> searchOrEmpty(block: () -> List<T>): List<T> =
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyList() }

    /** Nothing left to watch: an hour after the game ended (finished, and an hour past its usual end). */
    private fun over(g: Game) = g.state == GameState.POST && System.currentTimeMillis() > com.matflixtv.app.data.sports.usualEnd(g) + 3_600_000L

    private val inFlight = HashMap<String, kotlinx.coroutines.Deferred<List<OnTv>>>()

    /** Every channel showing [g], best first (the match page's Where to watch row). Callers asking for the same game at once
     *  (auto-play and the focused card) share one lookup, run in the ViewModel so one caller leaving doesn't cancel it. */
    suspend fun whereToWatch(g: Game, strip: List<String>): List<OnTv> = if (over(g)) emptyList() else
        // LAZY: Main.immediate would run a cached lookup to the end (and its remove) before getOrPut stores it.
        inFlight.getOrPut(g.id) { viewModelScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { try { lookup(g, strip) } finally { inFlight.remove(g.id) } } }.await()

    private suspend fun lookup(g: Game, strip: List<String>): List<OnTv> {
        val now = System.currentTimeMillis()
        val version = c.search.writesTo("category") // a hidden/shown category; not every channel write (guide/logo updates re-ran each hover)
        tvCache[g.id]?.takeIf { now - it.first < 5 * 60_000 && it.second == version }?.let { return it.third }
        val pid = c.providerRepository.activeProviderId.first() ?: return emptyList()
        val at = maxOf(now, g.start)
        // Per channel: the best programme and its match strength (0 = the game as the only fixture named).
        val hits = LinkedHashMap<Long, Pair<com.matflixtv.app.data.search.GuideHit, Int>>()
        // Every name, the full one too: a common short one ("villa") can fill a cap the full one ("aston villa") isn't caught by.
        // F1: programmes naming Formula 1 and the place ("Formula 1: Qatar Grand Prix Qualifying"), scored by session.
        val race = g.race
        val golf = g.league.sport == com.matflixtv.app.data.sports.Sport.GOLF
        // Golf: programmes naming golf, the tournament's own first.
        val nascar = g.league.sport == com.matflixtv.app.data.sports.Sport.NASCAR
        val tennis = g.league.sport == com.matflixtv.app.data.sports.Sport.TENNIS
        val sdb = g.league.sdbWords?.takeIf { race != null }
        val names = when { sdb != null -> sdb.toSet(); nascar -> listOf("nascar"); tennis -> teamNames(g.home) + "tennis"; golf -> listOf("golf") + race!!.place; race != null -> listOf("formula 1", "f1", "grand prix"); else -> teamNames(g.home) + teamNames(g.away) } // the away side too: a guide may name only it (Bradford, 15 Dec)
        fun strength(text: String) = when { sdb != null -> com.matflixtv.app.data.sports.sdbMatch(text, g); nascar -> com.matflixtv.app.data.sports.nascarMatch(text, race!!); tennis -> com.matflixtv.app.data.sports.tennisMatch(text, g); golf -> com.matflixtv.app.data.sports.golfMatch(text, race!!); race != null -> com.matflixtv.app.data.sports.raceMatch(text, race); else -> gameMatch(text, g.home, g.away) }
        for (q in names) {
            // From kick-off (not now), so earlier mentions of a common word ("Villa") can't use up the cap before the game.
            searchOrEmpty { c.search.guide(pid, strip, q, at, cap = 300, inDesc = true, startsBy = at + 10 * 60_000) }
                .filter { it.p.start <= at + 10 * 60_000 && it.p.stop > at }
                // For Send logs: what the guide has for this team at kick-off, so a miss can be explained from the user's own guide.
                .also { on -> android.util.Log.i("SportsHub", "${g.home.name} v ${g.away.name} \"$q\": ${on.size} on at kick-off; " + on.take(8).joinToString(" / ") { "${it.ch.name}: ${it.p.title} — ${it.p.desc.orEmpty().take(80)}" }) }
                .forEach { h ->
                    val m = strength(h.p.title + ". " + h.p.desc.orEmpty()) ?: return@forEach // ". ": the description starts a sentence (see gameMatch)
                    if (hits[h.ch.id].let { it == null || m < it.second }) hits[h.ch.id] = h to m
                }
        }
        // The same channel in other categories ("TNT Sports 1" as HD, RAW, VIP…): often only one copy carries the guide; list each.
        val sameName = HashMap<String, List<ChannelEntity>>()
        for ((h, m) in hits.values.toList()) {
            val key = com.matflixtv.app.data.logos.logoKey(h.ch.name)?.key ?: continue
            sameName.getOrPut(key) { searchOrEmpty { c.search.universal(pid, strip, key.replace('-', ' '), cap = 100, vod = { emptyList() }).channels.items } }
                // Not another country's channel of that name: "DE: Sky Sport Mix" isn't "UK: Sky Sport Mix" (26 Nov).
                .filter { !hits.containsKey(it.id) && com.matflixtv.app.data.logos.logoKey(it.name)?.key == key &&
                    sameCountry(com.matflixtv.app.data.catalogue.detectCountry(it.name), com.matflixtv.app.data.catalogue.detectCountry(h.ch.name)) }
                .forEach { hits[it.id] = com.matflixtv.app.data.search.GuideHit(it, h.p) to m }
        }
        // Event channels with no guide, named for the game ("EPL 03: Wolves v Leeds"): on from kick-off for 3 hours.
        for (q in names) {
            searchOrEmpty { c.search.universal(pid, strip, q, cap = 100, vod = { emptyList() }).channels.items }
                // Not one the provider has renamed as over ("ENDED | Australia - New Zealand", "End | …"): user, 18 Dec.
                .filter { !hits.containsKey(it.id) && !ENDED_EVENT.containsMatchIn(it.name) }
                .forEach { ch -> val m = strength(ch.name) ?: return@forEach; hits[ch.id] = com.matflixtv.app.data.search.GuideHit(ch, GuideProgramme(ch.name, null, null, g.start, g.start + 3 * 3_600_000L)) to m }
        }
        val lang = com.matflixtv.app.data.catalogue.tvLanguage()
        val home = java.util.Locale.getDefault().country // "GB": a UK channel beats an Australian one, though both are English
        /** 0 = the TV's country, 1 = its language, 2 = elsewhere. */
        suspend fun place(ch: ChannelEntity): Int {
            val cat = ch.categoryId?.let { id -> categoryNames.getOrPut(id) { c.db.categoryDao().get(id)?.name } }
            val country = com.matflixtv.app.data.catalogue.detectCountry(ch.name) ?: cat?.let { com.matflixtv.app.data.catalogue.detectCountry(it) }
            return when { country != null && country == home -> 0; com.matflixtv.app.data.catalogue.languageOf(country) == lang -> 1; else -> 2 }
        }
        // TV before radio; the game as the only fixture named; then on now (not a show starting in 10 min); then the TV's country, language; then start.
        // "Match TV language": a channel named for another language ("CY| Cytavision Sports") stays out, even in a shown category.
        val keep = settings.value.matchTvLanguage
        val found = hits.values.filter { (h, _) -> !keep || com.matflixtv.app.data.catalogue.matchesLanguage(com.matflixtv.app.data.catalogue.detectCountry(h.ch.name), lang) }
            .map { (h, m) -> Triple(h, m, place(h.ch)) }
            .sortedWith(compareBy({ isRadio(it.first.ch.name) }, { it.second }, { it.first.p.start > now }, { it.third }, { it.first.p.start }))
            .also { r -> android.util.Log.i("SportsHub", "${g.home.name} v ${g.away.name}: " + r.joinToString { "${it.first.ch.name} (match ${it.second}, place ${it.third})" }.ifEmpty { "no channel" }) }
            .map { OnTv(it.first.ch, it.first.p) }
        tvCache[g.id] = Triple(now, version, found)
        return found
    }

    /** The favourite team's card focused: its game in the preview (playing if on now, else its score card). */
    fun focusHero(g: Game, strip: List<String>) {
        paneManual = false
        if (pane.value?.game?.id == g.id) return
        pane.value = Pane(g, null, false)
        viewModelScope.launch { onTv(g, strip).let { if (pane.value?.game?.id == g.id) pane.value = Pane(g, it, true) } }
    }

    /** A card held in focus: its score card in the preview at once, then its channel if one shows it now. */
    fun focusPreview(g: Game, strip: List<String>) {
        paneManual = true
        if (pane.value?.game?.id == g.id) return
        pane.value = Pane(g, null, false)
        // Not the caller's: moving from the card up to the box must not stop the lookup.
        viewModelScope.launch { onTv(g, strip).let { if (pane.value?.game?.id == g.id) pane.value = Pane(g, it, true) } }
    }

    /** Top card's game: whether ESPN has its lineups yet. */
    val lineupsOut = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /** Asks until [g]'s lineups are out or it has kicked off. Runs while its card shows, followed or only browsed. */
    suspend fun watchLineups(g: Game) {
        while (lineupsOut.value[g.id] != true) {
            delay(nextLineupCheck(g, System.currentTimeMillis()) ?: return)
            val m = runCatching { espn.match(g) }.getOrNull()
            if (m?.value?.teams?.any { it.starters.isNotEmpty() } == true) lineupsOut.value = lineupsOut.value + (g.id to true)
            else delay(2 * 60_000L)
        }
    }

    // --- Match page ---
    val match = MutableStateFlow<Fetched<Match>?>(null)
    val matchFailed = MutableStateFlow(false)

    suspend fun pollMatch(g: Game) {
        match.value = null; matchFailed.value = false
        while (true) {
            // F1, golf, tennis, UFC and TheSportsDB have no summary: the session, tournament, match or fight comes back with its day.
            val m = runCatching {
                if (g.race == null && g.league.sport != com.matflixtv.app.data.sports.Sport.MMA && g.league.sport != com.matflixtv.app.data.sports.Sport.TENNIS && !g.league.sdb) espn.match(g)
                else espn.day(listOf(g.league), java.time.Instant.ofEpochMilli(g.start).atZone(java.time.ZoneId.systemDefault()).toLocalDate())
                    ?.let { f -> f.value.find { it.id == g.id }?.let { Fetched(com.matflixtv.app.data.sports.Match(it, emptyList(), emptyList(), null), f.updatedAt, f.stale) } }
            }.getOrNull()
            if (m != null) match.value = m
            matchFailed.value = m == null && match.value == null
            val shown = m?.value?.game ?: g
            delay(when {
                shown.state == GameState.IN -> 60_000L
                shown.state == GameState.PRE && m?.value?.teams?.any { it.starters.isNotEmpty() } != true && nextLineupCheck(shown, System.currentTimeMillis()) == LINEUP_SETTLE -> 2 * 60_000L
                shown.state == GameState.PRE -> (shown.start - System.currentTimeMillis() + 30_000).coerceIn(60_000L, 15 * 60_000L) // wake at kick-off
                else -> 15 * 60_000L
            })
        }
    }

    // --- Standings and team picker: fetched when their page opens. ---
    suspend fun standings(l: League): Fetched<List<Table>>? = runCatching { espn.standings(l) }.getOrNull()

    /**
     * Each team's last five (oldest first) from its latest result; the standings feed has no form. A week at a time, up to
     * four, until every team in [teams] has one (European cups play every other week).
     */
    suspend fun form(l: League, teams: Set<String>): Map<String, String> = kotlinx.coroutines.coroutineScope {
        val found = LinkedHashMap<String, String>()
        for (week in 0 until 4) {
            (week * 7 until week * 7 + 7).map { d -> async { runCatching { espn.day(listOf(l), LocalDate.now().minusDays(d.toLong()))?.value }.getOrNull().orEmpty() } }.awaitAll()
                .flatten().filter { it.state == GameState.POST }.sortedByDescending { it.start }
                .flatMap { listOf(it.home, it.away) }.filter { !it.form.isNullOrEmpty() && it.id !in found }
                .forEach { found.putIfAbsent(it.id, it.form!!.take(5).reversed()) }
            if (found.keys.containsAll(teams)) break
        }
        found
    }
    suspend fun teams(l: League): List<Side>? = runCatching { espn.teams(l) }.getOrNull()

    /** F1 drivers' teams: fetched once, when an F1 page first needs them. */
    val driverTeams = MutableStateFlow<List<com.matflixtv.app.data.sports.DriverTeam>>(emptyList())
    private var driverTeamsAsked = false
    fun loadDriverTeams() {
        if (driverTeamsAsked) return
        driverTeamsAsked = true
        viewModelScope.launch { runCatching { espn.driverTeams() }.onSuccess { driverTeams.value = it }.onFailure { driverTeamsAsked = false } }
    }
}