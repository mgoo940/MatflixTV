package com.matflixtv.app.ui.home

import com.matflixtv.app.ui.displayTitle

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.matflixtv.app.data.epg.HomeArtSource
import com.matflixtv.app.data.epg.HomeEpgArtworkRepository
import com.matflixtv.app.data.epg.isSuitablyLandscape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.ui.ChannelLogo
import com.matflixtv.app.ui.ContextMenu
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.InfoBar
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.live.Preview
import com.matflixtv.app.data.search.GuideHit
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.live.PreviewEdge
import com.matflixtv.app.ui.live.backgroundBitmap
import com.matflixtv.app.ui.onLongOk
import com.matflixtv.app.ui.resolveFocusKeyAfterRemoval
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.vod.Poster
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import com.matflixtv.app.ui.vod.VodViewModel
import com.matflixtv.app.ui.vod.progressFraction

private const val HOUR = 3_600_000L
private val NOT_EVENT = Regex("""(?i)\b(highlights?|hlts|review|replay|rewind|classics?|preview|reaction)\b""")
private val LIVE_MARK = Regex("""(?i)^\W*live\b|\blive\s*[:|-]""")
private val FIXTURE = Regex("""(?i)\S\s+(?:v|vs\.?|versus)\s+\S""")

/** Sentinel hero object representing the dedicated TV Guide navigation tile at the start of the top Favourites row. */
internal data object GuideTileHero

/**
 * Resolves the hero subject for Home:
 * - While the user has not yet intentionally navigated ([userNavigated] == false), an active/resumed
 *   channel ([playingChannel]) retains the hero even if automatic startup focus landed on [GuideTileHero].
 * - Once the user deliberately navigates ([userNavigated] == true), focusing [GuideTileHero] displays
 *   the TV Guide information without interrupting playback, and focusing any other card shows that item.
 */
internal fun resolveHomeHero(
    focusedHero: Any?,
    playingChannel: ChannelEntity?,
    userNavigated: Boolean,
    initialTargetKey: String? = null,
    restoredGuideFocus: Boolean = false,
): Pair<Any?, ChannelEntity?> {
    if (focusedHero === GuideTileHero && (userNavigated || playingChannel == null || restoredGuideFocus)) {
        return GuideTileHero to null
    }
    if (!userNavigated && playingChannel != null && (focusedHero == null || focusedHero === GuideTileHero)) {
        return null to playingChannel
    }
    if (focusedHero == null && initialTargetKey == HOME_GUIDE_TILE_KEY && (playingChannel == null || restoredGuideFocus)) {
        return GuideTileHero to null
    }
    if (focusedHero is VodItem || focusedHero is com.matflixtv.app.ui.live.CatchUpContinueItem) {
        return focusedHero to null
    }
    val ch = (focusedHero as? ChannelEntity) ?: playingChannel
    return focusedHero to ch
}

/**
 * Sport On Now shows events, not a sport channel's news or magazine shows (user, 18 Dec): a title marked live, a fixture
 * ("Arsenal v Spurs"), or a game SportsHub has in progress. Highlights, reviews and replays never.
 */
internal fun isSportEvent(p: GuideProgramme, playing: List<com.matflixtv.app.data.sports.Game>): Boolean {
    if (NOT_EVENT.containsMatchIn(p.title)) return false
    if (LIVE_MARK.containsMatchIn(p.title) || FIXTURE.containsMatchIn(p.title)) return true
    // Short titles ("MNF", "FNF") carry the fixture in the description instead.
    val d = p.desc.orEmpty()
    if (LIVE_MARK.containsMatchIn(d) || FIXTURE.containsMatchIn(d) && !NOT_EVENT.containsMatchIn(d)) return true
    val text = p.title + ". " + p.desc.orEmpty()
    return playing.any { g -> com.matflixtv.app.data.sports.gameMatch(text, g.home, g.away) != null }
}

/** The programme on [ch] at [now], from now-and-next [progs]. */
internal fun onNow(progs: Map<Long, List<GuideProgramme>>, ch: ChannelEntity, now: Long) = progs[ch.id]?.firstOrNull { it.start <= now && now < it.stop }

/** Each of [channels]' first programme of 20 minutes or more starting from [from] until [until], soonest first. */
internal fun startingIn(progs: Map<Long, List<GuideProgramme>>, channels: List<ChannelEntity>, from: Long, until: Long): List<GuideHit> =
    channels.distinctBy { it.id }.mapNotNull { ch -> progs[ch.id]?.firstOrNull { it.start in from until until && it.stop - it.start >= 20 * 60_000L && !it.fromName }?.let { GuideHit(ch, it) } }
        .sortedBy { it.p.start }.take(20)

/** This evening, 7 pm to midnight where the TV is. */
internal fun evening(now: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Pair<Long, Long> =
    java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().let { d -> d.atTime(19, 0).atZone(zone).toInstant().toEpochMilli() to d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() }

/** How far through [p] [now] is, 0..1. */
internal fun progressOf(p: GuideProgramme, now: Long): Float = if (p.stop <= p.start) 0f else ((now - p.start).toFloat() / (p.stop - p.start)).coerceIn(0f, 1f)

internal const val HOME_FAVOURITES_ROW_KEY = "favourites"
internal const val HOME_NOW_PLAYING_KEY = "$HOME_FAVOURITES_ROW_KEY:now_playing"
internal const val HOME_GUIDE_TILE_KEY = "$HOME_FAVOURITES_ROW_KEY:guide"

/** A Home row: its settings key, title and cards (channels, games on a channel, or posters). [nowPlaying]: live preview shortcut tile placed before [hasGuideTile]. [later]: the programmes haven't started. */
internal class HomeRow(
    val key: String,
    val title: Int,
    val channels: List<Pair<ChannelEntity, GuideProgramme?>> = emptyList(),
    val posters: List<VodItem> = emptyList(),
    val catchUp: List<com.matflixtv.app.ui.live.CatchUpContinueItem> = emptyList(),
    val nowPlaying: Pair<ChannelEntity, GuideProgramme?>? = null,
    val hasGuideTile: Boolean = false,
    val later: Boolean = false,
) {
    val leadingCount: Int get() = (if (nowPlaying != null) 1 else 0) + (if (hasGuideTile) 1 else 0)
    val cardCount: Int get() = leadingCount + maxOf(channels.size, maxOf(posters.size, catchUp.size))

    fun keyAt(slot: Int): String {
        var cursor = 0
        if (nowPlaying != null) {
            if (slot == cursor) return "$key:now_playing"
            cursor++
        }
        if (hasGuideTile) {
            if (slot == cursor) return "$key:guide"
            cursor++
        }
        val idx = slot - cursor
        val catchUpKey = catchUp.getOrNull(idx)?.let { "${it.channel.id}:${it.progress.programmeStart}" }
        return "$key:" + (catchUpKey ?: channels.getOrNull(idx)?.first?.id ?: posters.getOrNull(idx)?.id)
    }
}

/**
 * Resolves the initial focus key for Home:
 * - Restores [savedBackKey] when returning from fullscreen/detail if that card still exists.
 * - On initial startup with Home Page Preview enabled ([preferNowPlayingOnStartup]), focuses the
 *   active Now Playing tile so pressing OK immediately transfers to fullscreen.
 * - Otherwise focuses the first available card on the top row (or Multi-Watch).
 */
internal fun resolveHomeFocusTarget(
    rows: List<HomeRow>,
    savedBackKey: String?,
    multiVisible: Boolean,
    preferNowPlayingOnStartup: Boolean,
): String? {
    val validKeys = rows.flatMap { r -> (0 until r.cardCount).map { r.keyAt(it) } }
    savedBackKey?.takeIf { it in validKeys || (it == "multiview" && multiVisible) }?.let { return it }
    if (preferNowPlayingOnStartup && HOME_NOW_PLAYING_KEY in validKeys) return HOME_NOW_PLAYING_KEY
    return rows.firstOrNull { it.cardCount > 0 }?.keyAt(0) ?: "multiview".takeIf { multiVisible }
}

/**
 * 1.3 Home (Celestial Glass, Liquid Glass, TV Friend): the guide's own preview top right with the highlighted channel's programme beside it,
 * then rows of what to watch: Favourites (starting with the dedicated TV Guide tile), Continue Watching, Sport On Now, recent channels, Multi-Watch.
 */
@Composable
fun HomeScreen(
    live: LiveViewModel,
    vod: VodViewModel,
    sports: com.matflixtv.app.ui.sports.SportsViewModel,
    nav: @Composable () -> Unit,
    onFullScreen: (ChannelEntity) -> Unit,
    onOpen: (VodItem) -> Unit,
    onMultiWatch: () -> Unit,
    onOpenGuide: () -> Unit = {},
    onNowPlayingFullScreen: (ChannelEntity) -> Unit = onFullScreen,
) {
    val settings by live.settings.collectAsState()
    val hidden = settings.homeHidden
    val movies by remember { vod.continueWatchingOf(Kind.MOVIE) }.collectAsState(null)
    val series by remember { vod.continueWatchingOf(Kind.SERIES) }.collectAsState(null)
    val catchUpItems by live.catchUpContinueWatching.collectAsState()
    val progress by vod.progress.collectAsState()
    val details by vod.details.collectAsState()
    val favourites by live.favouriteChannels.collectAsState()
    val recents by live.recents.collectAsState()
    val progs by live.homeProgrammes.collectAsState()
    val liveProgs by live.programmes.collectAsState()
    val liveFocused by live.focused.collectAsState()
    val now by live.now.collectAsState()
    val strip by live.strip.collectAsState()
    val logoSource by live.logoSource.collectAsState()
    val previewingChannel by live.previewingChannel.collectAsState()
    val previewingId = previewingChannel?.id

    // Sport On Now (approach taken from the naijaping fork, user 18 Dec): what's on now on the channels of the visible live
    // categories named like "Sport". One query and the guide, so it's there at once; SportsHub's game lookups took seconds each.
    val sportOn = "sport" !in hidden
    val sportChannels by live.homeSportChannels.collectAsState()
    val sportNow by live.homeSportNow.collectAsState()
    // shortcut: saved games only (SportsHub's full poll made the app crawl); a game shows here once SportsHub has fetched it.
    val games by produceState(emptyList<com.matflixtv.app.data.sports.Game>(), sportOn, settings.sportsTab) { if (sportOn && settings.sportsTab) value = sports.savedToday() }
    val sport = remember(sportOn, sportChannels, sportNow, games, now) {
        val playing = games.filter { it.state != com.matflixtv.app.data.sports.GameState.POST && it.start <= now && now - it.start < 4 * 3_600_000L } // saved states go stale: started, not finished, within 4 h
        if (!sportOn) emptyList() else sportChannels.mapNotNull { ch -> sportNow?.let { onNow(it, ch, now) }?.takeIf { isSportEvent(it, playing) }?.let { ch to it } }.take(20)
    }

    val allProgs = remember(liveProgs, progs, sportNow) { liveProgs + progs + sportNow.orEmpty() }
    val activeNowPlaying = previewingChannel?.let { ch -> ch to onNow(allProgs, ch, now) }

    val rows = listOfNotNull(
        movies?.takeIf { it.isNotEmpty() && "movies" !in hidden }?.let { HomeRow("movies", R.string.home_row_movies, posters = it) },
        series?.takeIf { it.isNotEmpty() && "series" !in hidden }?.let { HomeRow("series", R.string.home_row_series, posters = it) },
        catchUpItems.takeIf { it.isNotEmpty() && settings.catchUpOn && "catchup" !in hidden }?.let { HomeRow("catchup", R.string.home_row_catchup, catchUp = it) },
        // Always keep the top Favourites / On Now row visible (even with no favourites or EPG yet) so Now Playing and TV Guide are immediately accessible.
        if (HOME_FAVOURITES_ROW_KEY !in hidden) HomeRow(
            HOME_FAVOURITES_ROW_KEY,
            R.string.home_row_favourites,
            favourites.map { it to onNow(progs, it, now) },
            nowPlaying = activeNowPlaying,
            hasGuideTile = true,
        ) else null,
        sport.takeIf { it.isNotEmpty() }?.let { l -> HomeRow("sport", R.string.home_row_sport, l) },
        // From the guide already loaded for these two rows' channels.
        startingIn(progs, favourites + recents, now + 1, now + HOUR).takeIf { it.isNotEmpty() && "soon" !in hidden }?.let { l -> HomeRow("soon", R.string.home_row_soon, l.map { it.ch to it.p }, later = true) },
        evening(now).let { (from, until) -> startingIn(progs, favourites + recents, maxOf(from, now + HOUR), until) }.takeIf { it.isNotEmpty() && "tonight" !in hidden }
            ?.let { l -> HomeRow("tonight", R.string.home_row_tonight, l.map { it.ch to it.p }, later = true) },
        recents.takeIf { it.isNotEmpty() && "recent" !in hidden }?.let { l -> HomeRow("recent", R.string.home_row_recent, l.map { it to onNow(progs, it, now) }) },
    ).let { built -> val order = com.matflixtv.app.data.settings.homeRowOrder(settings.homeOrder); built.sortedBy { order.indexOf(it.key) } }
    val multi = "multiview" !in hidden
    // OK on a programme still to come offers Record and Remind me, as in the guide.
    val menus = remember(live) { com.matflixtv.app.ui.live.GuideState(live, 0, androidx.compose.foundation.lazy.LazyListState(), false, previews = false) }
    com.matflixtv.app.ui.live.GuideMenus(live, menus)

    val favouriteIds by live.favouriteIds.collectAsState()
    var cwMenu by remember { mutableStateOf<Triple<String, Int, VodItem>?>(null) }
    var catchUpMenu by remember { mutableStateOf<Triple<String, Int, com.matflixtv.app.ui.live.CatchUpContinueItem>?>(null) }
    var recentMenu by remember { mutableStateOf<Triple<String, Int, ChannelEntity>?>(null) }
    var removalNotice by remember { mutableStateOf<String?>(null) }
    var pendingFocusKey by remember { mutableStateOf<String?>(null) }
    var pendingRemovedKey by remember { mutableStateOf<String?>(null) }
    val removalFocus = remember { FocusRequester() }

    // Rows arrive at different times (Sport On Now last): until a key is pressed, focus follows the target as they do,
    // so a fresh Home always starts on its top row. Guard autoplay-on-scroll with `touched` so initial focus on Home
    // never overrides a channel resumed via Last channel on start (Home Page Preview).
    var touched by remember { mutableStateOf(false) }

    // Back from a details page or full screen lands on the card opened; a fresh Home on the first card (or Now Playing on startup preview).
    val back = remember { live.homeKey }
    val first = remember { FocusRequester() }
    val target = resolveHomeFocusTarget(
        rows = rows,
        savedBackKey = back,
        multiVisible = multi,
        preferNowPlayingOnStartup = !touched &&
            settings.lastChannelOnStart == com.matflixtv.app.data.settings.LastChannelOnStart.HOME_PREVIEW,
    )

    // What the top shows: the card highlighted, else the channel currently playing in the preview.
    // On genuine cold-start with Home Page Preview, retain the starting channel's hero until the
    // stream attaches or the user navigates — NEVER infer active playback from lastLiveChannelId
    // after returning from a movie or TV series when no live channel is actually playing.
    var hero by remember { mutableStateOf<Any?>(null) }
    val pendingHomePreviewId by live.homeStartupPreviewChannelId.collectAsState()
    LaunchedEffect(previewingId, touched) {
        if (previewingId != null || touched) live.clearHomeStartupPreview()
    }
    val resumingHomePreview = !touched &&
        pendingHomePreviewId != null &&
        settings.lastChannelOnStart == com.matflixtv.app.data.settings.LastChannelOnStart.HOME_PREVIEW
    val playingCh = previewingChannel
        ?: liveFocused.takeIf { resumingHomePreview && it?.id == pendingHomePreviewId }
    val (effectiveHero, heroCh) = resolveHomeHero(
        focusedHero = hero,
        playingChannel = playingCh,
        userNavigated = touched,
        initialTargetKey = target,
        restoredGuideFocus = back == HOME_GUIDE_TILE_KEY,
    )
    (effectiveHero as? VodItem)?.let { item -> LaunchedEffect(item.detailKey) { delay(500); vod.loadDetail(item) } }
    // Resting on a channel after user navigation plays it in the preview, as the guide does with Autoplay on Scroll.
    (effectiveHero as? ChannelEntity)?.let { ch ->
        if (settings.autoplayOnScroll && touched) LaunchedEffect(ch.id) { delay(1_000); if (previewingId != ch.id) live.preview(ch) }
    }
    val loaded = movies != null && series != null
    val col = rememberLazyListState()
    // The card's row is scrolled to first: a row off screen isn't composed, so its card can't take focus.
    val targetRow = rows.indexOfFirst { r -> target?.startsWith(r.key + ":") == true }.takeIf { it >= 0 } ?: if (target == "multiview") rows.size else 0
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(1_000); waited = true }
    val settled = loaded && (sportNow != null || !sportOn) || waited
    LaunchedEffect(settled, target) {
        if (settled && !touched) {
            col.scrollToItem(targetRow)
            androidx.compose.runtime.withFrameNanos { }
            runCatching { first.requestFocus() }
        }
    }

    val currentValidKeys = remember(rows, multi) {
        rows.flatMap { r -> (0 until r.cardCount).map { r.keyAt(it) } } + listOfNotNull("multiview".takeIf { multi })
    }
    LaunchedEffect(pendingFocusKey, pendingRemovedKey, currentValidKeys, cwMenu, catchUpMenu, recentMenu) {
        val nextKey = pendingFocusKey
        val removedKey = pendingRemovedKey ?: return@LaunchedEffect
        if (cwMenu != null || catchUpMenu != null || recentMenu != null) return@LaunchedEffect
        if (removedKey in currentValidKeys) return@LaunchedEffect
        if (nextKey != null && nextKey in currentValidKeys) {
            val nextRowIdx = rows.indexOfFirst { r -> nextKey.startsWith(r.key + ":") }
                .takeIf { it >= 0 } ?: if (nextKey == "multiview") rows.size else 0
            col.scrollToItem(nextRowIdx)
            for (attempt in 0 until 5) {
                androidx.compose.runtime.withFrameNanos { }
                if (runCatching { removalFocus.requestFocus() }.isSuccess) break
            }
        }
        pendingFocusKey = null
        pendingRemovedKey = null
    }

    val removeCwLabel = stringResource(R.string.vod_menu_remove_continue_watching)
    val removedCwNotice = stringResource(R.string.vod_removed_continue_watching)
    cwMenu?.let { (rowKey, slot, item) ->
        ContextMenu(
            title = item.displayTitle(),
            items = listOf(
                removeCwLabel to {
                    val rowKeysBefore = rows.map { r -> r.key to (0 until r.cardCount).map { r.keyAt(it) } }
                    val removedKey = rows.firstOrNull { it.key == rowKey }?.keyAt(slot)
                    val nextKey = resolveFocusKeyAfterRemoval(rowKeysBefore, rowKey, slot, fallbackKey = "multiview".takeIf { multi })
                    pendingRemovedKey = removedKey
                    pendingFocusKey = nextKey
                    live.homeKey = nextKey
                    if (hero == item) hero = null
                    vod.removeFromContinueWatching(item)
                    removalNotice = removedCwNotice
                    cwMenu = null
                },
            ),
        ) { cwMenu = null }
    }
    catchUpMenu?.let { (rowKey, slot, item) ->
        ContextMenu(
            title = item.programme.title,
            items = listOf(
                removeCwLabel to {
                    val rowKeysBefore = rows.map { r -> r.key to (0 until r.cardCount).map { r.keyAt(it) } }
                    val removedKey = rows.firstOrNull { it.key == rowKey }?.keyAt(slot)
                    val nextKey = resolveFocusKeyAfterRemoval(rowKeysBefore, rowKey, slot, fallbackKey = "multiview".takeIf { multi })
                    pendingRemovedKey = removedKey
                    pendingFocusKey = nextKey
                    live.homeKey = nextKey
                    if (hero == item) hero = null
                    live.dismissCatchUpContinue(item)
                    removalNotice = removedCwNotice
                    catchUpMenu = null
                },
            ),
        ) { catchUpMenu = null }
    }

    val removeRecentLabel = stringResource(R.string.live_menu_remove_channel_history)
    val removedRecentNotice = stringResource(R.string.live_removed_channel_history)
    val favAddLabel = stringResource(R.string.live_menu_fav_add)
    val favRemoveLabel = stringResource(R.string.live_menu_fav_remove)
    recentMenu?.let { (rowKey, slot, ch) ->
        val isFav = ch.id in favouriteIds
        ContextMenu(
            title = ch.displayName(strip),
            items = listOf(
                removeRecentLabel to {
                    val rowKeysBefore = rows.map { r -> r.key to (0 until r.cardCount).map { r.keyAt(it) } }
                    val removedKey = rows.firstOrNull { it.key == rowKey }?.keyAt(slot)
                    val nextKey = resolveFocusKeyAfterRemoval(rowKeysBefore, rowKey, slot, fallbackKey = "multiview".takeIf { multi })
                    pendingRemovedKey = removedKey
                    pendingFocusKey = nextKey
                    live.homeKey = nextKey
                    if (hero == ch) hero = null
                    live.removeRecent(ch)
                    removalNotice = removedRecentNotice
                    recentMenu = null
                },
                (if (isFav) favRemoveLabel else favAddLabel) to {
                    live.toggleFavourite(ch)
                    recentMenu = null
                },
            ),
        ) { recentMenu = null }
    }

    removalNotice?.let { notice ->
        LaunchedEffect(notice) {
            delay(2_200)
            if (removalNotice == notice) removalNotice = null
        }
        androidx.compose.ui.window.Popup(alignment = Alignment.BottomCenter) {
            InfoBar(notice, Modifier.padding(bottom = 40.dp))
        }
    }

    val backdrop = LocalGlassBackdrop.current
    val colors = LocalTheme.current.colors
    // TV Friend: a flat page, already moved clear of its side menu.
    val friend = LocalTheme.current.id == com.matflixtv.app.data.settings.ThemeId.TV_FRIEND
    val start = if (friend) 8.dp else 24.dp
    var screen by remember { mutableStateOf(Size.Zero) }
    Box(Modifier.fillMaxSize().onPreviewKeyEvent { if (it.type == androidx.compose.ui.input.key.KeyEventType.KeyDown) touched = true; false }.onSizeChanged { screen = Size(it.width.toFloat(), it.height.toFloat()) }.then(if (friend) Modifier else Modifier.drawWithCache {
        val img = backdrop?.sharp ?: backgroundBitmap(colors, this, size, Offset.Zero, size)
        onDrawBehind { drawImage(img) }
    })) {
        val previewMod = Modifier.align(Alignment.TopEnd).then(
            if (backdrop != null) Modifier.padding(top = 80.dp, end = 30.dp).size(352.dp, 198.dp) else Modifier.size(530.dp, 300.dp)
        )
        // The guide's preview when a channel is playing; otherwise VOD hero artwork (falling back to the seamless branded Matflix TV logo).
        Preview(
            live,
            visible = previewingId != null,
            screen = screen,
            edge = if (backdrop != null) PreviewEdge.RIM else PreviewEdge.FADE,
            flatBg = colors.bg.first().takeIf { friend },
            modifier = previewMod,
        )
        if (previewingId == null) {
            val vodHero = effectiveHero as? VodItem
            val catchUpHero = effectiveHero as? com.matflixtv.app.ui.live.CatchUpContinueItem
            val vodDetail = vodHero?.let { details[it.detailKey] }
            val vodBackdrop = vodDetail?.backdrop?.takeIf { it.isNotBlank() }
            val preferredPoster = com.matflixtv.app.ui.vod.rememberPreferredPoster(vodHero, enabled = vodBackdrop == null)
            val betterPosters = com.matflixtv.app.ui.vod.LocalBetterPosters.current
            HomeIdlePreview(
                primaryArt = vodBackdrop ?: preferredPoster?.takeIf { it.isNotBlank() } ?: catchUpHero?.progress?.programmeIcon?.takeIf { it.isNotBlank() },
                fallbackArt = vodHero?.poster?.takeIf { it.isNotBlank() } ?: catchUpHero?.channel?.logo?.takeIf { it.isNotBlank() },
                framed = backdrop != null,
                onPrimaryError = if (vodBackdrop == null && preferredPoster != null && preferredPoster != vodHero?.poster) {
                    { betterPosters?.markImageFailed(preferredPoster) }
                } else null,
                modifier = previewMod,
            )
        }
        Box(Modifier.padding(start = start, top = 22.dp).offset(x = if (friend) (-14).dp else 0.dp)) { nav() } // the clock's own inset, so it lines up with the text below
        val heroIsLive = heroCh != null && (heroCh.id == previewingId || (resumingHomePreview && heroCh.id == pendingHomePreviewId))
        HomeHero(
            hero = effectiveHero,
            ch = heroCh,
            progs = allProgs,
            now = now,
            strip = strip,
            logoSource = logoSource,
            isLive = heroIsLive,
            showLiveBadge = settings.showLiveBadge,
            details = details,
            modifier = Modifier.padding(start = start, top = 84.dp).width(if (friend) 456.dp else 520.dp),
        )

        LazyColumn(Modifier.padding(top = 260.dp).fillMaxSize(), col, contentPadding = PaddingValues(bottom = 120.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (settled && rows.isEmpty()) item("empty") {
                Text(stringResource(R.string.q_home_empty), fontSize = 14.sp, color = Color.White, modifier = Modifier.padding(start = start, top = 8.dp, end = 40.dp))
            }
            if (settled) rows.forEach { r ->
                item(r.key) {
                    RowTitle(stringResource(r.title), start)
                    val firstCard = (0 until r.cardCount).firstOrNull { r.keyAt(it) == target } ?: 0
                    val rowState = rememberLazyListState(firstCard)
                    LaunchedEffect(settled, target, firstCard) {
                        if (settled && !touched && target?.startsWith(r.key + ":") == true) {
                            rowState.scrollToItem(firstCard)
                            androidx.compose.runtime.withFrameNanos { }
                            runCatching { first.requestFocus() }
                        }
                    }
                    val pendingSlot = pendingFocusKey?.let { pk -> (0 until r.cardCount).firstOrNull { r.keyAt(it) == pk } }
                    LaunchedEffect(pendingSlot) {
                        if (pendingSlot != null) rowState.scrollToItem(pendingSlot)
                    }
                    fun cardFocusMod(cardKey: String): Modifier = Modifier
                        .then(if (cardKey == target) Modifier.focusRequester(first) else Modifier)
                        .then(if (cardKey == pendingFocusKey) Modifier.focusRequester(removalFocus) else Modifier)
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(start = start, end = 48.dp, top = 6.dp, bottom = 6.dp)) {
                        r.nowPlaying?.let { (nowCh, nowProg) ->
                            val nowKey = r.keyAt(0)
                            item(key = nowKey) {
                                NowPlayingCard(
                                    ch = nowCh,
                                    p = nowProg,
                                    now = now,
                                    name = nowCh.displayName(strip),
                                    logoSource = logoSource,
                                    modifier = cardFocusMod(nowKey),
                                    onFocused = { hero = nowCh },
                                    onClick = { live.homeKey = nowKey; onNowPlayingFullScreen(nowCh) },
                                )
                            }
                        }
                        if (r.hasGuideTile) {
                            val guideSlot = if (r.nowPlaying != null) 1 else 0
                            val guideKey = r.keyAt(guideSlot)
                            item(key = guideKey) {
                                GuideTileCard(
                                    modifier = cardFocusMod(guideKey),
                                    onFocused = { hero = GuideTileHero },
                                    onClick = { live.homeKey = guideKey; onOpenGuide() },
                                )
                            }
                        }
                        if (r.catchUp.isNotEmpty()) items(r.catchUp.size, key = { "${r.catchUp[it].channel.id}:${r.catchUp[it].progress.programmeStart}" }) { i ->
                            val item = r.catchUp[i]
                            val slot = r.leadingCount + i
                            val cardKey = r.keyAt(slot)
                            CatchUpContinueCard(
                                item = item,
                                channelDisplayName = item.channel.displayName(strip),
                                logoSource = logoSource,
                                modifier = cardFocusMod(cardKey)
                                    .testTag("home_catchup_card_${item.channel.id}_${item.progress.programmeStart}")
                                    .onLongOk { catchUpMenu = Triple(r.key, slot, item) },
                                onFocused = { hero = item },
                                onClick = {
                                    live.homeKey = cardKey
                                    live.resumeCatchUpContinue(item)
                                },
                            )
                        } else if (r.posters.isNotEmpty()) items(r.posters.size, key = { r.posters[it].id }) { i ->
                            val item = r.posters[i]
                            val slot = r.leadingCount + i
                            val cardKey = r.keyAt(slot)
                            val canDismissCw = r.key == "movies" || r.key == "series"
                            Poster(
                                item,
                                cardFocusMod(cardKey).then(if (canDismissCw) Modifier.onLongOk { cwMenu = Triple(r.key, slot, item) } else Modifier),
                                progress = progressFraction(item, progress),
                                height = 150.dp,
                                onFocused = { hero = item },
                                onClick = { live.homeKey = cardKey; onOpen(item) },
                            )
                        } else items(r.channels.size, key = { r.channels[it].first.id }) { i ->
                            val (ch, p) = r.channels[i]
                            val slot = r.leadingCount + i
                            val cardKey = r.keyAt(slot)
                            val rowArtworkRepo = LocalHomeEpgArtwork.current
                                ?: (LocalContext.current.applicationContext as? com.matflixtv.app.IptvApp)?.container?.homeEpgArtwork
                            ChannelCard(
                                ch, p, now,
                                (if (r.later && p != null) clockTime(p.start) + " · " else "") + ch.displayName(strip),
                                logoSource,
                                cardFocusMod(cardKey).then(if (r.key == "recent") Modifier.onLongOk { recentMenu = Triple(r.key, slot, ch) } else Modifier),
                                onFocused = {
                                    hero = if (r.later && p != null) GuideHit(ch, p) else ch
                                    // Gentle on-demand prefetch for the next 2 visible cards in this row only (never bulk EPG).
                                    if (rowArtworkRepo != null) {
                                        val nearby = (i + 1..minOf(r.channels.lastIndex, i + 2)).mapNotNull { idx -> r.channels[idx].second }
                                        if (nearby.isNotEmpty()) rowArtworkRepo.prefetch(nearby)
                                    }
                                },
                            ) {
                                live.homeKey = cardKey
                                if (r.later && p != null) menus.menu = com.matflixtv.app.ui.live.GuideMenu.Programme(ch, p) else onFullScreen(ch)
                            }
                        }
                    }
                }
            }
            if (multi && settled) item("multiview") {
                RowTitle(stringResource(R.string.home_row_multiview), start)
                FocusBox(onClick = { live.homeKey = "multiview"; onMultiWatch() }, onFocused = { hero = null },
                    modifier = Modifier.padding(start = start, top = 6.dp, bottom = 6.dp)
                        .then(if (target == "multiview") Modifier.focusRequester(first) else Modifier)
                        .then(if (pendingFocusKey == "multiview") Modifier.focusRequester(removalFocus) else Modifier)) { f ->
                    Row2(f) {
                        Icon(painterResource(R.drawable.ic_multiwatch), contentDescription = null, tint = if (f) Color.Black else Color.White, modifier = Modifier.size(22.dp))
                        Text("  " + stringResource(R.string.home_multiview_card), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = if (f) Color.Black else Color.White)
                    }
                }
            }
        }
    }
}

/**
 * Top-right preview region when no live stream is playing: shows the highlighted VOD item's artwork blended into
 * the theme background, falling back to [BrandedHeroPlaceholder] when idle or when artwork is absent/fails to load.
 */
@Composable
internal fun HomeIdlePreview(
    primaryArt: String?,
    fallbackArt: String?,
    framed: Boolean,
    onPrimaryError: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var primaryFailed by remember(primaryArt) { mutableStateOf(false) }
    var fallbackFailed by remember(fallbackArt) { mutableStateOf(false) }
    val showPrimary = !primaryArt.isNullOrBlank() && !primaryFailed
    val showFallback = !fallbackArt.isNullOrBlank() && fallbackArt != primaryArt && !fallbackFailed
    val context = LocalContext.current
    val shape = RoundedCornerShape(14.dp)

    if (!showPrimary && !showFallback) {
        BrandedHeroPlaceholder(modifier)
        return
    }
    val artMod = if (framed) {
        modifier.clip(shape).border(1.dp, Color.White.copy(alpha = 0.25f), shape)
    } else {
        // Softly feather the left and bottom edges into the Home background so artwork blends without a hard box edge.
        modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.horizontalGradient(
                        0.0f to Color.Transparent,
                        0.28f to Color.Black,
                        1.0f to Color.Black,
                    ),
                    blendMode = BlendMode.DstIn,
                )
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Black,
                        0.72f to Color.Black,
                        1.0f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
    }
    Box(artMod) {
        BrandedHeroPlaceholder(Modifier.fillMaxSize())
        if (showFallback) {
            AsyncImage(
                model = ImageRequest.Builder(context).data(fallbackArt).crossfade(300).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag("heroArtFallback"),
                onError = { fallbackFailed = true },
            )
        }
        if (showPrimary) {
            AsyncImage(
                model = ImageRequest.Builder(context).data(primaryArt).crossfade(300).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag("heroArtPrimary"),
                onError = {
                    primaryFailed = true
                    onPrimaryError?.invoke()
                },
            )
        }
    }
}

/**
 * Seamless Matflix TV branded preview placeholder for Home when no channel or media is actively previewed:
 * renders the high-resolution transparent Matflix TV logo centred in the preview window over a soft ambient blue glow
 * that fades completely to transparent so it blends naturally into any theme background with no box or borders.
 */
@Composable
fun BrandedHeroPlaceholder(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val logoBitmap = remember(context) {
        BitmapFactory.decodeResource(
            context.resources,
            R.drawable.logo,
            BitmapFactory.Options().apply { inScaled = false },
        )?.asImageBitmap()
    }
    val logoPainter = remember(logoBitmap) {
        logoBitmap?.let { BitmapPainter(it, filterQuality = FilterQuality.High) }
    }
    BoxWithConstraints(
        modifier.testTag("heroBrandedPlaceholder"),
        contentAlignment = Alignment.Center,
    ) {
        val logoSize = minOf(maxWidth * 0.42f, maxHeight * 0.58f)
        val logoPx = with(LocalDensity.current) { logoSize.toPx() }
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val outerRadius = minOf(size.width, size.height) * 0.48f
            val innerRadius = minOf(outerRadius * 0.7f, logoPx * 0.85f)
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFF1D62E8).copy(alpha = 0.24f),
                    0.50f to Color(0xFF14389E).copy(alpha = 0.11f),
                    1.0f to Color.Transparent,
                    center = center,
                    radius = outerRadius.coerceAtLeast(1f),
                ),
                radius = outerRadius,
                center = center,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFF28B5FF).copy(alpha = 0.16f),
                    0.52f to Color(0xFF1A6AF0).copy(alpha = 0.06f),
                    1.0f to Color.Transparent,
                    center = center,
                    radius = innerRadius.coerceAtLeast(1f),
                ),
                radius = innerRadius,
                center = center,
            )
        }
        Image(
            painter = logoPainter ?: painterResource(R.drawable.logo),
            contentDescription = stringResource(R.string.app_name),
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(logoSize)
                .testTag("heroBrandedLogo"),
        )
    }
}

/** Dedicated Home navigation tile at the start of the top Favourites row opening the full TV Guide. */
@Composable
private fun GuideTileCard(modifier: Modifier, onFocused: () -> Unit, onClick: () -> Unit) {
    val colors = LocalTheme.current.colors
    FocusBox(onClick = onClick, onFocused = onFocused, modifier = modifier.testTag("homeTvGuideTile")) { f ->
        Column(Modifier.width(196.dp)) {
            Box(
                Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(10.dp)).glass(RoundedCornerShape(10.dp))
                    .background(Brush.linearGradient(listOf(colors.focus.copy(alpha = if (f) .30f else .18f), Color(0x1AFFFFFF))))
                    .border(if (f) 3.dp else 1.dp, if (f) Color.White else Color(0x40FFFFFF), RoundedCornerShape(10.dp)),
            ) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        Modifier.size(38.dp, 28.dp).clip(RoundedCornerShape(6.dp))
                            .background(if (f) colors.focus.copy(alpha = .32f) else Color(0x26FFFFFF)),
                        contentAlignment = Alignment.Center,
                    ) {
                        TvGuideGridIcon(tint = Color.White, modifier = Modifier.size(22.dp, 16.dp))
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.home_tv_guide_title),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                stringResource(R.string.home_tv_guide_view_all),
                                fontSize = 12.sp,
                                color = if (f) Color.White.copy(alpha = .9f) else colors.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        GuideArrowIcon(
                            tint = Color.White.copy(alpha = if (f) .95f else .70f),
                            modifier = Modifier.padding(start = 8.dp).size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Crisp TV programme grid / EPG icon drawn cleanly for any TV display density. */
@Composable
private fun TvGuideGridIcon(tint: Color, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = 1.6.dp.toPx()
        val r = CornerRadius(2.5.dp.toPx())
        drawRoundRect(tint.copy(alpha = .92f), Offset.Zero, size, r, style = Stroke(stroke))
        val padX = size.width * .14f
        val padY = size.height * .22f
        val rowGap = (size.height - padY * 2f) / 3f
        val barH = (rowGap * .48f).coerceAtLeast(1.5.dp.toPx())
        val leftW = (size.width - padX * 2f) * .28f
        val colGap = size.width * .07f
        val rightX = padX + leftW + colGap
        val rightW = size.width - padX - rightX
        val rightSplits = floatArrayOf(.58f, .38f, .72f)
        for (i in 0 until 3) {
            val y = padY + i * rowGap + (rowGap - barH) / 2f
            val br = CornerRadius(barH / 2f)
            drawRoundRect(tint.copy(alpha = .9f), Offset(padX, y), Size(leftW, barH), br)
            val firstW = (rightW - colGap) * rightSplits[i]
            drawRoundRect(tint.copy(alpha = .78f), Offset(rightX, y), Size(firstW, barH), br)
            val secondX = rightX + firstW + colGap
            val secondW = (rightX + rightW - secondX).coerceAtLeast(0f)
            if (secondW > barH) drawRoundRect(tint.copy(alpha = .45f), Offset(secondX, y), Size(secondW, barH), br)
        }
    }
}

/** Subtle right-facing navigation arrow indicating opening the full TV Guide. */
@Composable
private fun GuideArrowIcon(tint: Color, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val midY = size.height / 2f
        val startX = size.width * .14f
        val tipX = size.width * .84f
        val headX = size.width * .54f
        drawLine(tint, Offset(startX, midY), Offset(tipX, midY), strokeWidth = stroke.width, cap = StrokeCap.Round)
        val chevron = Path().apply {
            moveTo(headX, size.height * .22f)
            lineTo(tipX, midY)
            lineTo(headX, size.height * .78f)
        }
        drawPath(chevron, tint, style = stroke)
    }
}

@Composable
private fun Row2(focused: Boolean, content: @Composable () -> Unit) =
    androidx.compose.foundation.layout.Row(
        Modifier.size(340.dp, 72.dp).clip(RoundedCornerShape(12.dp)).then(if (focused) Modifier.background(Color.White) else Modifier.glass(RoundedCornerShape(12.dp)).background(Color(0x1AFFFFFF)))
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }

@Composable
private fun RowTitle(text: String, start: androidx.compose.ui.unit.Dp) =
    Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, modifier = Modifier.padding(start = start, top = 10.dp))

/** The top left: channel logo, live status, programme, time left and description; or a movie or series' name and plot. As many lines as fit above the rows, then it scrolls. */
@Composable
internal fun HomeHero(
    hero: Any?,
    ch: ChannelEntity?,
    progs: Map<Long, List<GuideProgramme>>,
    now: Long,
    strip: List<String>,
    logoSource: List<com.matflixtv.app.data.settings.LogoKind>,
    isLive: Boolean,
    showLiveBadge: Boolean,
    details: Map<Pair<Kind, Long>, com.matflixtv.app.ui.vod.VodDetail>,
    modifier: Modifier,
) {
    Column(modifier) {
        when {
            hero === GuideTileHero -> {
                Text(stringResource(R.string.home_tv_guide_view_all), fontSize = 14.sp, color = LocalTheme.current.colors.muted, maxLines = 1)
                Text(
                    stringResource(R.string.home_tv_guide_title),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("homeHeroGuideTitle"),
                )
                Text(
                    stringResource(R.string.home_tv_guide_desc),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = Color.White.copy(alpha = .85f),
                    maxLines = 4,
                    modifier = Modifier.padding(top = 8.dp).testTag("homeHeroGuideDesc"),
                )
            }
            hero is VodItem -> {
                com.matflixtv.app.ui.ScrollingLine(hero.displayTitle(), fontSize = 26.sp, fontWeight = FontWeight.Medium, color = Color.White) // user, 21 Dec: a long title scrolls
                details[hero.detailKey]?.plot?.let { com.matflixtv.app.ui.ScrollingText(it, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = .85f), maxLines = 7, modifier = Modifier.padding(top = 10.dp)) }
            }
            hero is com.matflixtv.app.ui.live.CatchUpContinueItem -> {
                val minsLeft = ((hero.progress.durationMs - hero.progress.positionMs).coerceAtLeast(0L) / 60_000L).toInt()
                Text(
                    hero.channel.displayName(strip) + " · " + clockTime(hero.programme.start),
                    fontSize = 14.sp,
                    color = LocalTheme.current.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                com.matflixtv.app.ui.ScrollingLine(hero.programme.title, fontSize = 26.sp, fontWeight = FontWeight.Medium, color = Color.White)
                if (minsLeft > 0) {
                    Text(
                        stringResource(R.string.live_overlay_min_left, minsLeft),
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = .8f),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                hero.programme.desc?.let {
                    com.matflixtv.app.ui.ScrollingText(
                        it,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = Color.White.copy(alpha = .85f),
                        maxLines = 5,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
            hero is GuideHit -> {
                Text(clockTime(hero.p.start) + " · " + hero.ch.displayName(strip), fontSize = 14.sp, color = LocalTheme.current.colors.muted, maxLines = 1)
                Text(hero.p.title, fontSize = 26.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                hero.p.desc?.let { com.matflixtv.app.ui.ScrollingText(it, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = .85f), maxLines = 6, modifier = Modifier.padding(top = 8.dp)) }
            }
            ch != null -> {
                val p = onNow(progs, ch, now)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(34.dp, 22.dp).testTag("homeHeroChannelLogo")) {
                        ChannelLogo(ch, logoSource, Modifier.fillMaxSize())
                    }
                    Text(
                        ch.displayName(strip),
                        fontSize = 14.sp,
                        color = LocalTheme.current.colors.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).testTag("homeHeroChannelName"),
                    )
                    if (isLive && showLiveBadge) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x59000000))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                                .testTag("homeHeroLiveBadge"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(5.dp).clip(CircleShape).background(Color(0xFFFF3B3B)))
                            Text(stringResource(R.string.live_badge_live), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
                        }
                    }
                }
                Text(
                    p?.title ?: ch.displayName(strip),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp).testTag("homeHeroTitle"),
                )
                p?.let { Text(stringResource(R.string.live_overlay_min_left, ((it.stop - now) / 60_000).toInt().coerceAtLeast(0)), fontSize = 13.sp, color = Color.White.copy(alpha = .8f), modifier = Modifier.padding(top = 4.dp)) }
                p?.desc?.let { com.matflixtv.app.ui.ScrollingText(it, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = .85f), maxLines = 4, modifier = Modifier.padding(top = 6.dp).testTag("homeHeroDesc")) }
            }
        }
    }
}

/** Dynamic Now Playing shortcut tile placed immediately left of the TV Guide tile when a live channel is actively playing. */
@Composable
internal fun NowPlayingCard(
    ch: ChannelEntity,
    p: GuideProgramme?,
    now: Long,
    name: String,
    logoSource: List<com.matflixtv.app.data.settings.LogoKind>,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = LocalTheme.current.colors
    val fullScreenDesc = stringResource(R.string.home_now_playing_fullscreen_desc, name)
    FocusBox(
        onClick = onClick,
        onFocused = onFocused,
        modifier = modifier
            .testTag("homeNowPlayingTile")
            .semantics { contentDescription = fullScreenDesc },
    ) { f ->
        Column(Modifier.width(196.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(110.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .glass(RoundedCornerShape(10.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(
                                colors.focus.copy(alpha = if (f) .28f else .14f),
                                Color(0x26FFFFFF),
                            ),
                        ),
                    )
                    .border(if (f) 3.dp else 1.dp, if (f) Color.White else Color(0x40FFFFFF), RoundedCornerShape(10.dp)),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 12.dp)
                        .testTag("homeNowPlayingLogo"),
                ) {
                    ChannelLogo(ch, logoSource, Modifier.fillMaxSize())
                }
                Row(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(7.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xA6000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                        .testTag("homeNowPlayingBadge"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(Modifier.size(5.dp).clip(CircleShape).background(Color(0xFFFF3B3B)))
                    Text(
                        stringResource(R.string.home_now_playing),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                    )
                }
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(7.dp)
                        .size(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (f) colors.focus.copy(alpha = .45f) else Color(0x80000000))
                        .testTag("homeNowPlayingFullscreenIcon"),
                    contentAlignment = Alignment.Center,
                ) {
                    FullscreenExpandIcon(
                        tint = Color.White.copy(alpha = if (f) 1f else .85f),
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
            Text(
                p?.title ?: name,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp).testTag("homeNowPlayingTitle"),
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    name,
                    fontSize = 11.sp,
                    color = colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("homeNowPlayingChannelName"),
                )
                p?.takeIf { it.stop > it.start }?.let { prog ->
                    Text(
                        stringResource(R.string.home_now_playing_ends, clockTime(prog.stop)),
                        fontSize = 11.sp,
                        color = if (f) Color.White.copy(alpha = .85f) else colors.muted,
                        maxLines = 1,
                        modifier = Modifier.testTag("homeNowPlayingEndTime"),
                    )
                }
            }
            p?.takeIf { it.start <= now && it.stop > it.start }?.let { prog ->
                Box(
                    Modifier
                        .padding(top = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0x33FFFFFF))
                        .testTag("homeNowPlayingProgress"),
                ) {
                    Box(Modifier.fillMaxWidth(progressOf(prog, now)).fillMaxHeight().background(Color.White))
                }
            }
        }
    }
}

/** Crisp four-corner fullscreen expand icon indicating direct transfer to fullscreen playback. */
@Composable
private fun FullscreenExpandIcon(tint: Color, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val inset = size.minDimension * .10f
        val arm = size.minDimension * .30f
        val left = inset
        val top = inset
        val right = size.width - inset
        val bottom = size.height - inset
        val corners = Path().apply {
            // Top-left
            moveTo(left, top + arm); lineTo(left, top); lineTo(left + arm, top)
            // Top-right
            moveTo(right - arm, top); lineTo(right, top); lineTo(right, top + arm)
            // Bottom-left
            moveTo(left, bottom - arm); lineTo(left, bottom); lineTo(left + arm, bottom)
            // Bottom-right
            moveTo(right - arm, bottom); lineTo(right, bottom); lineTo(right, bottom - arm)
        }
        drawPath(corners, tint, style = stroke)
    }
}

/** Optional override for [HomeEpgArtworkRepository] (used by Compose tests; defaults to AppContainer's instance). */
internal val LocalHomeEpgArtwork = staticCompositionLocalOf<HomeEpgArtworkRepository?> { null }

/** Homepage EPG channel tile artwork preserves aspect ratio without cropping portrait posters or narrow programme art. */
internal val HOME_CHANNEL_ART_CONTENT_SCALE = androidx.compose.ui.layout.ContentScale.Fit

/** Maximum priority-chain candidates probed per Home channel card when validating external landscape artwork dimensions. */
private const val MAX_EXTERNAL_ARTWORK_ATTEMPTS = 6

/** A channel on Home: its landscape programme artwork (or adaptive blurred portrait / channel logo), name, programme title and progress bar. */
@Composable
internal fun ChannelCard(ch: ChannelEntity, p: GuideProgramme?, now: Long, name: String, logoSource: List<com.matflixtv.app.data.settings.LogoKind>, modifier: Modifier,
                         onFocused: () -> Unit, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val artworkRepo = LocalHomeEpgArtwork.current
        ?: remember(ctx) { (ctx.applicationContext as? com.matflixtv.app.IptvApp)?.container?.homeEpgArtwork }

    val originalPic = p?.icon?.trim()?.takeIf { it.isNotEmpty() }
    var originalIsLandscape by remember(originalPic) { mutableStateOf(artworkRepo?.isKnownLandscape(originalPic)) }
    var originalFailed by remember(originalPic) { mutableStateOf(false) }
    var validatedExternalUrl by remember(p?.title, p?.episodeNum, originalPic) { mutableStateOf<String?>(null) }
    var externalRetryTick by remember(p?.title, p?.episodeNum, originalPic) { mutableStateOf(0) }
    var adaptiveBackdrop by remember(originalPic) { mutableStateOf(originalPic?.let { HomeArtworkBlur.cached(it) }) }
    var drawableForBlur by remember(originalPic) { mutableStateOf<android.graphics.drawable.Drawable?>(null) }

    // On-demand external landscape resolution with actual decoded dimension validation before display:
    // runs only when original EPG art is missing, failed, or non-landscape, and steps through the
    // priority chain automatically if any external candidate is portrait, square, invalid, or broken.
    LaunchedEffect(artworkRepo, p?.title, p?.episodeNum, p?.desc, originalPic, originalIsLandscape, originalFailed, externalRetryTick) {
        if (p == null || artworkRepo == null) return@LaunchedEffect
        val needsLookup = originalPic == null || originalFailed || originalIsLandscape == false
        if (!needsLookup) {
            validatedExternalUrl = null
            return@LaunchedEffect
        }
        val loader = coil.Coil.imageLoader(ctx)
        var acceptedUrl: String? = null
        for (attempt in 0 until MAX_EXTERNAL_ARTWORK_ATTEMPTS) {
            val candidate = artworkRepo.resolveForProgramme(
                programme = p,
                originalIsLandscape = if (originalFailed) false else originalIsLandscape,
            )
            if (!candidate.isLandscape || candidate.url.isNullOrBlank() || candidate.source == HomeArtSource.ORIGINAL_LANDSCAPE) {
                break
            }
            val candidateUrl = candidate.url
            if (artworkRepo.isKnownLandscape(candidateUrl) == true) {
                acceptedUrl = candidateUrl
                break
            }
            val result = loader.execute(
                ImageRequest.Builder(ctx)
                    .data(candidateUrl)
                    .build(),
            )
            if (result is coil.request.SuccessResult) {
                val d = result.drawable
                val (w, h) = if (d is android.graphics.drawable.BitmapDrawable && d.bitmap != null) {
                    d.bitmap.width to d.bitmap.height
                } else {
                    d.intrinsicWidth to d.intrinsicHeight
                }
                if (isSuitablyLandscape(w, h)) {
                    artworkRepo.recordAspect(candidateUrl, w, h)
                    acceptedUrl = candidateUrl
                    break
                } else {
                    artworkRepo.markNotLandscape(candidateUrl)
                }
            } else {
                artworkRepo.markImageFailed(candidateUrl)
            }
        }
        validatedExternalUrl = acceptedUrl
    }

    // Off-main-thread cached blur / colour gradient generation for portrait or square EPG artwork.
    LaunchedEffect(originalPic, drawableForBlur, originalIsLandscape) {
        val pic = originalPic ?: return@LaunchedEffect
        val d = drawableForBlur ?: return@LaunchedEffect
        if (originalIsLandscape == false && adaptiveBackdrop == null) {
            adaptiveBackdrop = HomeArtworkBlur.generate(pic, d)
        }
    }

    FocusBox(onClick = onClick, onFocused = onFocused, modifier = modifier) { f ->
        Column(Modifier.width(196.dp)) {
            Box(Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(10.dp)).glass(RoundedCornerShape(10.dp)).background(Color(0x26FFFFFF))
                .border(if (f) 3.dp else 1.dp, if (f) Color.White else Color(0x40FFFFFF), RoundedCornerShape(10.dp))) {
                when {
                    validatedExternalUrl != null -> {
                        val extUrl = validatedExternalUrl!!
                        coil.compose.AsyncImage(
                            model = extUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.Center,
                            onError = {
                                artworkRepo?.markImageFailed(extUrl)
                                validatedExternalUrl = null
                                externalRetryTick++
                            },
                            modifier = Modifier.fillMaxSize().testTag("homeChannelCardProgrammeArt"),
                        )
                        ChannelCardCornerLogo(ch, logoSource, Modifier.align(Alignment.TopStart))
                    }
                    originalPic != null && !originalFailed -> {
                        if (originalIsLandscape == false) {
                            Box(Modifier.fillMaxSize().testTag("homeChannelCardBlurredBackdrop")) {
                                val blurred = adaptiveBackdrop?.blurredImage
                                if (blurred != null) {
                                    Image(
                                        bitmap = blurred,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        filterQuality = FilterQuality.Medium,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .background(Brush.linearGradient(adaptiveBackdrop?.gradientColors ?: HomeArtworkBlur.DEFAULT_GRADIENT)),
                                    )
                                }
                                Box(Modifier.fillMaxSize().background(Color(0x66000000)))
                            }
                        }
                        coil.compose.AsyncImage(
                            model = originalPic,
                            contentDescription = null,
                            contentScale = if (originalIsLandscape == true) ContentScale.Crop else HOME_CHANNEL_ART_CONTENT_SCALE,
                            alignment = Alignment.Center,
                            onSuccess = { state ->
                                val d = state.result.drawable
                                val (w, h) = if (d is android.graphics.drawable.BitmapDrawable && d.bitmap != null) {
                                    d.bitmap.width to d.bitmap.height
                                } else {
                                    d.intrinsicWidth to d.intrinsicHeight
                                }
                                val landscape = if (w > 0 && h > 0) {
                                    artworkRepo?.recordAspect(originalPic, w, h) ?: isSuitablyLandscape(w, h)
                                } else {
                                    false
                                }
                                originalIsLandscape = landscape
                                if (!landscape) {
                                    drawableForBlur = d
                                }
                            },
                            onError = {
                                artworkRepo?.markImageFailed(originalPic)
                                originalFailed = true
                            },
                            modifier = Modifier.fillMaxSize().testTag("homeChannelCardProgrammeArt"),
                        )
                        ChannelCardCornerLogo(ch, logoSource, Modifier.align(Alignment.TopStart))
                    }
                    else -> {
                        ChannelLogo(ch, logoSource, Modifier.fillMaxSize().padding(18.dp).testTag("homeChannelCardFallbackLogo"))
                    }
                }
            }
            Text(p?.title ?: name, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
            Text(name, fontSize = 11.sp, color = LocalTheme.current.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            p?.takeIf { it.start <= now }?.let {
                Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x33FFFFFF))) {
                    Box(Modifier.fillMaxWidth(progressOf(it, now)).fillMaxHeight().background(Color.White))
                }
            }
        }
    }
}

@Composable
private fun ChannelCardCornerLogo(
    ch: ChannelEntity,
    logoSource: List<com.matflixtv.app.data.settings.LogoKind>,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .padding(6.dp)
            .size(width = 44.dp, height = 26.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0x99000000))
            .padding(3.dp)
            .testTag("homeChannelCardCornerLogo"),
    ) {
        ChannelLogo(ch, logoSource, Modifier.fillMaxSize())
    }
}

/** Landscape card for Continue Watching · Catch-up showing artwork/logo, programme title, channel name, and resume progress. */
@Composable
private fun CatchUpContinueCard(
    item: com.matflixtv.app.ui.live.CatchUpContinueItem,
    channelDisplayName: String,
    logoSource: List<com.matflixtv.app.data.settings.LogoKind>,
    modifier: Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val pic = item.progress.programmeIcon?.trim()?.takeIf { it.isNotEmpty() }
    var artFailed by remember(pic) { mutableStateOf(false) }
    val fraction = if (item.progress.durationMs > 0L) {
        (item.progress.positionMs.toFloat() / item.progress.durationMs).coerceIn(0f, 1f)
    } else 0f
    val minsLeft = ((item.progress.durationMs - item.progress.positionMs).coerceAtLeast(0L) / 60_000L).toInt()

    FocusBox(onClick = onClick, onFocused = onFocused, modifier = modifier) { f ->
        Column(Modifier.width(196.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(110.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .glass(RoundedCornerShape(10.dp))
                    .background(Color(0x26FFFFFF))
                    .border(if (f) 3.dp else 1.dp, if (f) Color.White else Color(0x40FFFFFF), RoundedCornerShape(10.dp)),
            ) {
                if (pic != null && !artFailed) {
                    AsyncImage(
                        model = pic,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        onError = { artFailed = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                    ChannelCardCornerLogo(item.channel, logoSource, Modifier.align(Alignment.TopStart))
                } else {
                    ChannelLogo(item.channel, logoSource, Modifier.fillMaxSize().padding(18.dp))
                }
                if (minsLeft > 0) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0xB3000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            stringResource(R.string.live_overlay_min_left, minsLeft),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White,
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                item.programme.title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(
                channelDisplayName,
                fontSize = 11.sp,
                color = LocalTheme.current.colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (fraction > 0f) {
                Box(
                    Modifier
                        .padding(top = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0x33FFFFFF)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(fraction)
                            .fillMaxHeight()
                            .background(LocalTheme.current.colors.accent),
                    )
                }
            }
        }
    }
}
