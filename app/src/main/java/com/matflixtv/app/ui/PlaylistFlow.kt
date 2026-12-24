package com.matflixtv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil.compose.SubcomposeAsyncImage
import kotlinx.coroutines.delay
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.PopularKind
import com.matflixtv.app.data.catalogue.PopularPick
import com.matflixtv.app.data.logos.TV_LOGOS_RAW
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.SyncStage
import com.matflixtv.app.ui.settings.PillButton
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.work.EpgRefreshWorker
import java.util.Locale

enum class LoadRow { CONNECT, CHANNELS, MOVIES, SERIES, POPULAR }

/** A line of the loading screen: waiting ([startedAt] null), running, or [finished]. */
data class LoadStep(val row: LoadRow, val startedAt: Long? = null, val finished: Boolean = false, val done: Int? = null, val total: Int? = null, val count: Int? = null)

/** The loading screen's lines, as the importer reports them. */
data class LoadState(val steps: List<LoadStep>) {
    private fun start(row: LoadRow, now: Long, done: Int? = null, total: Int? = null) = LoadState(steps.map {
        when {
            it.row == row -> it.copy(startedAt = it.startedAt ?: now, done = done, total = total)
            it.row < row && it.startedAt != null -> it.copy(finished = true)
            else -> it
        }
    })

    fun after(stage: SyncStage, now: Long): LoadState = when (stage) {
        SyncStage.Connecting -> start(LoadRow.CONNECT, now)
        is SyncStage.Loading -> start(stage.kind.row, now, stage.done, stage.total)
        is SyncStage.Loaded ->
            if (stage.items == null) LoadState(steps.filter { it.row != stage.kind.row }) // not loaded for this playlist
            else LoadState(steps.map { if (it.row == stage.kind.row) it.copy(finished = true, count = stage.items) else it })
    }

    private val Kind.row get() = when (this) { Kind.LIVE -> LoadRow.CHANNELS; Kind.MOVIE -> LoadRow.MOVIES; Kind.SERIES -> LoadRow.SERIES }

    companion object {
        fun of() = LoadState((LoadRow.entries - LoadRow.POPULAR).map { LoadStep(it) })
        /** A playlist just added: looking for its well-known channels. */
        fun popular(now: Long) = LoadState(listOf(LoadStep(LoadRow.POPULAR, startedAt = now)))
    }
}

private val EDGE = PaddingValues(horizontal = 48.dp, vertical = 28.dp)

/** What a heading leaves free on its right for [SetupLogo]. */
internal val LOGO_ROOM = 112.dp

/** Where Settings has it. */
@Composable
internal fun SetupLogo() = Box(Modifier.fillMaxSize()) { AppLogo(Modifier.align(Alignment.TopEnd).padding(top = 24.dp, end = 48.dp).size(64.dp)) }

@Composable
internal fun Heading(title: String, text: String) {
    Column(Modifier.padding(end = LOGO_ROOM)) {
        Text(title, style = MaterialTheme.typography.headlineSmall, color = Color.White)
        if (text.isNotEmpty()) Text(text, fontSize = 14.sp, color = LocalTheme.current.colors.muted, modifier = Modifier.widthIn(max = 800.dp).padding(top = 4.dp))
    }
}

/** First run: the phone's QR code, or on with the remote; or a backup (#37), or another box, instead. */
@Composable
fun WelcomeScreen(phoneForm: @Composable (Modifier) -> Unit, onRemote: () -> Unit, onRestore: () -> Unit, onFollow: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Row(Modifier.fillMaxSize().padding(horizontal = 72.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(56.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AppLogo(Modifier.size(72.dp))
            Text(stringResource(R.string.pl_welcome), style = MaterialTheme.typography.headlineLarge, color = Color.White)
            Text(stringResource(R.string.pl_welcome_expl), fontSize = 16.sp, color = LocalTheme.current.colors.muted)
            Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PillButton(stringResource(R.string.pl_enter_remote), Modifier.focusRequester(first), onRemote)
                PillButton(stringResource(R.string.pl_restore_backup), onClick = onRestore)
                PillButton(stringResource(R.string.pl_sync_follower), onClick = onFollow)
            }
        }
        phoneForm(Modifier.width(280.dp))
    }
}

/** A playlist being added or imported again. Back is as the button. */
@Composable
fun LoadingScreen(state: FormState, onLeave: () -> Unit) {
    val load = state.load ?: return
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    // Cancel undoes the import, so one press only asks. Leaving an edit, or skipping the well-known channels, loses nothing.
    val undoes = state.job != FormJob.EDIT && state.result == null
    var asking by remember { mutableStateOf(false) }
    val leave = { if (undoes) asking = true else onLeave() }
    BackHandler(onBack = leave)
    if (asking && undoes) MenuFrame(stringResource(when (state.job) { FormJob.RESTORE -> R.string.pl_cancel_restore_q; FormJob.FOLLOW -> R.string.pl_cancel_copy_q; else -> R.string.pl_cancel_add_q }),
        onDismiss = { asking = false }) { f ->
        Text(stringResource(R.string.pl_cancel_expl), fontSize = 14.sp, color = Color.White, modifier = Modifier.padding(bottom = 10.dp))
        MenuItem(stringResource(R.string.pl_keep_loading), Modifier.focusRequester(f)) { asking = false }
        MenuItem(stringResource(R.string.pl_yes_cancel), Modifier) { asking = false; onLeave() }
    }
    val now by produceState(System.currentTimeMillis()) { while (true) { delay(500); value = System.currentTimeMillis() } }
    val finding = state.result != null // the playlist is added
    val showVpnNotice = state.matflix && !finding
    Column(Modifier.fillMaxSize().padding(EDGE).padding(top = if (showVpnNotice) 4.dp else 36.dp)) {
        Heading(when {
            finding || state.job == FormJob.ADD -> stringResource(R.string.pl_loading_title)
            state.job == FormJob.EDIT -> stringResource(R.string.pl_updating_title, state.name)
            state.job == FormJob.RESTORE -> stringResource(R.string.pl_restoring_title, state.name)
            else -> stringResource(R.string.pl_copying_title, state.name)
        }.trim(), if (finding) state.name else stringResource(R.string.pl_loading_expl))
        Column(
            Modifier.padding(vertical = if (showVpnNotice) 14.dp else 26.dp).width(560.dp),
            verticalArrangement = Arrangement.spacedBy(if (showVpnNotice) 8.dp else 14.dp),
        ) {
            load.steps.forEach { s ->
                val value = when {
                    s.count != null -> count(s.count)
                    s.finished || s.startedAt == null -> null
                    s.done != null && s.total != null -> stringResource(R.string.pl_of, count(s.done), count(s.total))
                    s.done != null -> count(s.done)
                    else -> ((now - s.startedAt) / 1000).coerceAtLeast(0).let { "%d:%02d".format(it / 60, it % 60) }
                }
                LoadLine(stringResource(when (s.row) {
                    LoadRow.CONNECT -> when {
                        state.m3u -> R.string.pl_download // an M3U comes whole, before anything in it is known
                        state.matflix -> R.string.pl_connect_matflix
                        else -> R.string.pl_connect
                    }
                    LoadRow.CHANNELS -> R.string.pl_channels
                    LoadRow.MOVIES -> R.string.pl_movies
                    LoadRow.SERIES -> R.string.pl_series
                    LoadRow.POPULAR -> R.string.pl_popular
                }), value, running = s.startedAt != null && !s.finished, done = s.finished)
            }
            if (state.guide && !finding) LoadLine(stringResource(R.string.pl_guide), stringResource(R.string.pl_background), running = false, done = false)
        }
        PillButton(stringResource(when { finding -> R.string.set_b_skip; state.job == FormJob.EDIT -> R.string.pl_continue_background; else -> R.string.set_b_cancel }), Modifier.focusRequester(first), leave)
        if (showVpnNotice) {
            Spacer(Modifier.weight(1f, fill = true))
            VpnRecommendedCard(Modifier.padding(top = 12.dp))
        }
    }
}

/** Non-focusable, non-interactive advisory card shown in the lower area while connecting to and loading Matflix TV. */
@Composable
private fun VpnRecommendedCard(modifier: Modifier = Modifier) {
    val c = LocalTheme.current.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .testTag("vpn_recommended_card")
            .fillMaxWidth()
            .widthIn(max = 840.dp)
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(Color(0x660B111C))
            .border(1.dp, Color(0x2EFFFFFF), shape)
            .focusProperties { canFocus = false },
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(c.accent))
        Column(
            Modifier.weight(1f).padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ShieldIcon(c.accent, Modifier.size(20.dp))
                Text(stringResource(R.string.pl_vpn_title), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
            Text(stringResource(R.string.pl_vpn_body_1), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, color = Color(0xEBFFFFFF))
            Text(stringResource(R.string.pl_vpn_body_2), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, color = Color(0xEBFFFFFF))
            Text(stringResource(R.string.pl_vpn_body_3), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, color = Color(0xEBFFFFFF))
        }
    }
}

@Composable
private fun ShieldIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val shield = Path().apply {
            moveTo(w * 0.50f, h * 0.08f)
            lineTo(w * 0.88f, h * 0.22f)
            lineTo(w * 0.88f, h * 0.50f)
            cubicTo(w * 0.88f, h * 0.74f, w * 0.69f, h * 0.88f, w * 0.50f, h * 0.94f)
            cubicTo(w * 0.31f, h * 0.88f, w * 0.12f, h * 0.74f, w * 0.12f, h * 0.50f)
            lineTo(w * 0.12f, h * 0.22f)
            close()
        }
        drawPath(shield, color = color.copy(alpha = 0.22f))
        drawPath(shield, color = color, style = Stroke(width = w * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        val check = Path().apply {
            moveTo(w * 0.33f, h * 0.52f)
            lineTo(w * 0.45f, h * 0.64f)
            lineTo(w * 0.68f, h * 0.39f)
        }
        drawPath(check, color = color, style = Stroke(width = w * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun LoadLine(label: String, value: String?, running: Boolean, done: Boolean) {
    val c = LocalTheme.current.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            when {
                done -> Text("✓", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.accent)
                running -> Spinner(size = 16.dp)
                else -> Box(Modifier.size(10.dp).border(1.5.dp, c.muted, RoundedCornerShape(5.dp)))
            }
        }
        Text(label, fontSize = 18.sp, color = if (done || running) Color.White else c.muted, modifier = Modifier.weight(1f).padding(start = 12.dp))
        value?.let { Text(it, fontSize = 16.sp, color = c.muted) }
    }
}

@Composable
private fun count(n: Int): String = String.format(LocalConfiguration.current.locales[0], "%,d", n)

/** One line on each theme for first run's theme page. */
private fun themeDescRes(t: com.matflixtv.app.data.settings.ThemeId) = when (t) {
    com.matflixtv.app.data.settings.ThemeId.CELESTIAL_GLASS -> R.string.pl_theme_desc_celestial_glass
    com.matflixtv.app.data.settings.ThemeId.CELESTIAL_Q -> R.string.pl_theme_desc_celestial_q
    com.matflixtv.app.data.settings.ThemeId.CELESTIAL_PLUS -> R.string.pl_theme_desc_celestial_plus
    com.matflixtv.app.data.settings.ThemeId.CELESTIAL_RETRO -> R.string.pl_theme_desc_celestial_retro
    com.matflixtv.app.data.settings.ThemeId.TV_FRIEND -> R.string.pl_theme_desc_tv_friend
    com.matflixtv.app.data.settings.ThemeId.TELETEXT -> R.string.pl_theme_desc_teletext
    com.matflixtv.app.data.settings.ThemeId.LIQUID_GLASS -> R.string.pl_theme_desc_liquid_glass
    com.matflixtv.app.data.settings.ThemeId.XCUBE_180 -> R.string.pl_theme_desc_xcube
    com.matflixtv.app.data.settings.ThemeId.GAMESTATION -> R.string.pl_theme_desc_gamestation
}

/** First run, after the playlist loads and before favourites: every theme with its picture and a line on it. OK picks it; Back keeps [current]. */
@Composable
fun ThemePickScreen(current: com.matflixtv.app.data.settings.ThemeId, onPick: (com.matflixtv.app.data.settings.ThemeId) -> Unit, onDone: () -> Unit) {
    val c = LocalTheme.current.colors
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { for (i in 0 until 10) { withFrameNanos { }; if (runCatching { first.requestFocus() }.isSuccess) break } }
    BackHandler { onDone() }
    Column(Modifier.fillMaxSize().padding(vertical = 24.dp)) {
        Column(Modifier.padding(horizontal = 48.dp).heightIn(min = 64.dp)) { Heading(stringResource(R.string.pl_theme_title), stringResource(R.string.pl_theme_expl)) }
        LazyColumn(Modifier.weight(1f).padding(top = 10.dp), contentPadding = PaddingValues(start = 48.dp, end = 48.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(com.matflixtv.app.data.settings.ThemeId.entries, key = { it.name }) { t ->
                val on = t == current
                val shape = RoundedCornerShape(12.dp)
                FocusBox(onClick = { onPick(t); onDone() }, modifier = if (on) Modifier.focusRequester(first) else Modifier) { f ->
                    Row(Modifier.fillMaxWidth().clip(shape).background(if (f) Color(0x33FFFFFF) else Color(0x14FFFFFF))
                        .border(if (f) 3.dp else 1.5.dp, if (f) c.focus else if (on) c.accent else Color.Transparent, shape).padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(com.matflixtv.app.ui.settings.themePreviewRes(t)), null,
                            Modifier.width(192.dp).height(108.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(t.labelRes) + if (on) "  ✓" else "", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                            Text(stringResource(themeDescRes(t)), fontSize = 14.sp, color = c.muted, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
        }
    }
}

/** Well-known channels of the new playlist, by country and category; [onDone] gets the chosen channels. Back goes to Continue, then on. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FavouritesScreen(state: FormState, onDone: (List<Long>) -> Unit) {
    val countries = state.popular ?: return
    val c = LocalTheme.current.colors
    var country by remember { mutableStateOf(countries.first()) }
    val picked = remember { mutableStateListOf<Long>() }
    val firstCard = remember { FocusRequester() }
    val next = remember { FocusRequester() }
    val chips = rememberLazyListState()
    val chosenChip = remember { FocusRequester() }
    var onNext by remember { mutableStateOf(false) }
    var lastCard by remember(country.country) { mutableStateOf<FocusRequester?>(null) }
    // In the order shown, whichever order they were picked in.
    fun chosen() = countries.flatMap { it.picks }.map { it.channelId }.filter { it in picked }
    // The lazy rows take a few frames to appear; until then requestFocus throws.
    LaunchedEffect(Unit) { for (i in 0 until 10) { withFrameNanos { }; if (runCatching { firstCard.requestFocus() }.isSuccess) break } }
    BackHandler { if (onNext) onDone(chosen()) else runCatching { next.requestFocus() } }
    val locale = LocalConfiguration.current.locales[0]
    Column(Modifier.fillMaxSize().padding(vertical = 24.dp)) {
        // As tall as the logo at any text size: the chips below run to the edge.
        Column(Modifier.padding(horizontal = 48.dp).heightIn(min = 64.dp)) { Heading(stringResource(R.string.pl_fav_title), stringResource(R.string.pl_fav_expl)) }
        // Up from the cards lands on the chosen country (not the nearest one); scrolled out of the lazy row it can't be focused.
        if (countries.size > 1) LazyRow(Modifier.padding(top = 12.dp).focusProperties {
            enter = { if (chips.layoutInfo.visibleItemsInfo.any { it.key == country.country }) chosenChip else FocusRequester.Default }
        }.focusGroup(), state = chips, contentPadding = PaddingValues(horizontal = 48.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(countries, key = { it.country }) { p ->
                val on = p.country == country.country
                FocusBox(onClick = { country = p }, modifier = if (on) Modifier.focusRequester(chosenChip) else Modifier) { f ->
                    Text(Locale("", p.country).getDisplayCountry(locale) + "  " + p.picks.size, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = if (f) Color.Black else if (on) Color.White else c.muted,
                        modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (f) Color.White else if (on) c.vodCard else Color(0x14FFFFFF))
                            .border(1.5.dp, if (on) c.accent else Color.Transparent, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
        }
        key(country.country) {
            val rows = remember { country.picks.groupBy { it.kind }.toSortedMap().toList() }
            LazyColumn(Modifier.weight(1f, fill = false).padding(top = 10.dp), contentPadding = PaddingValues(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(rows, key = { it.first }) { (kind, picks) ->
                    Text(stringResource(kind.label), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(start = 48.dp, bottom = 6.dp))
                    LazyRow(contentPadding = PaddingValues(horizontal = 48.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(picks, key = { it.channelId }) { p ->
                            val cardReq = remember(p.channelId) { if (p === country.picks.first()) firstCard else FocusRequester() }
                            PopularCard(
                                p,
                                p.channelId in picked,
                                Modifier.focusRequester(cardReq).onFocusChanged { if (it.isFocused) lastCard = cardReq },
                            ) {
                                if (!picked.remove(p.channelId)) picked.add(p.channelId)
                            }
                        }
                    }
                }
            }
        }
        // Down from any final-row card lands on Continue (bottom-right), never on Skip.
        Row(
            Modifier
                .fillMaxWidth()
                .focusProperties { enter = { next } }
                .focusGroup()
                .padding(start = 48.dp, end = 48.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                PillButton(stringResource(R.string.set_b_skip)) { onDone(emptyList()) }
                Text(stringResource(R.string.pl_selected, picked.size), fontSize = 14.sp, color = c.muted)
            }
            Spacer(Modifier.weight(1f))
            PrimaryContinueButton(
                enabled = true,
                modifier = Modifier
                    .focusRequester(next)
                    .focusProperties { up = lastCard ?: FocusRequester.Default }
                    .onFocusChanged { onNext = it.isFocused },
                onClick = { onDone(chosen()) },
            )
        }
    }
}

/** Prominent primary Continue button with right-facing arrow, styled with Matflix TV's theme accent. */
@Composable
internal fun PrimaryContinueButton(
    enabled: Boolean,
    modifier: Modifier = Modifier,
    label: String = stringResource(R.string.pl_continue),
    testTag: String = "onboarding_continue_button",
    onClick: () -> Unit,
) {
    val c = LocalTheme.current.colors
    val onAccent = if (c.accent.luminance() > 0.45f) Color.Black else Color.White
    FocusBox(onClick = { if (enabled) onClick() }, modifier = modifier.testTag(testTag)) { focused ->
        val bg = when {
            !enabled && focused -> Color(0x38FFFFFF)
            !enabled -> Color(0x1EFFFFFF)
            focused -> Color.White
            else -> c.accent
        }
        val fg = when {
            !enabled -> c.muted
            focused -> Color.Black
            else -> onAccent
        }
        val borderColor = when {
            !enabled && focused -> Color(0x77FFFFFF)
            !enabled -> Color(0x33FFFFFF)
            focused -> c.accent
            else -> Color.Transparent
        }
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .border(if (focused) 2.dp else 1.dp, borderColor, RoundedCornerShape(10.dp))
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1)
            Text("→", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = fg, maxLines = 1)
        }
    }
}

/** The open-source logo whatever the Channel logos setting says; the name while it loads or when it can't. */
@Composable
private fun PopularCard(p: PopularPick, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalTheme.current.colors
    val shape = RoundedCornerShape(10.dp)
    FocusBox(onClick = onClick, modifier = modifier) { f ->
        Column(Modifier.width(128.dp)) {
            Box(Modifier.fillMaxWidth().height(70.dp).clip(shape).background(c.vodCard).background(if (f) Color(0x33FFFFFF) else Color.Transparent)
                .border(if (f) 3.dp else 1.5.dp, if (f) c.focus else if (on) c.accent else Color.Transparent, shape), contentAlignment = Alignment.Center) {
                val name = @Composable { Text(p.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color.White, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(8.dp)) }
                if (p.logo == null) name()
                else SubcomposeAsyncImage(TV_LOGOS_RAW + p.logo, null, Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp), contentScale = ContentScale.Fit, loading = { name() }, error = { name() })
                if (on) Text("✓", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.Black,
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(9.dp)).background(c.accent).padding(horizontal = 5.dp))
            }
            Text(p.name, fontSize = 12.sp, color = if (f) Color.White else c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
        }
    }
}

private val PopularKind.label get() = when (this) {
    PopularKind.ENTERTAINMENT -> R.string.pl_kind_entertainment
    PopularKind.SPORTS -> R.string.sports_sports_title
    PopularKind.NEWS -> R.string.pl_kind_news
    PopularKind.KIDS -> R.string.pl_kind_kids
    PopularKind.MOVIES -> R.string.live_tab_movies
    PopularKind.DOCUMENTARIES -> R.string.pl_kind_documentaries
    PopularKind.MUSIC -> R.string.pl_kind_music
}

/** What was loaded, then on to watching (or back to Settings after an edit). */
@Composable
fun PlaylistDoneScreen(state: FormState, onFinish: () -> Unit, onBack: (() -> Unit)?) {
    val r = state.result ?: return
    val c = LocalTheme.current.colors
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    if (onBack != null) BackHandler(onBack = onBack)
    val context = LocalContext.current
    val guide by remember { EpgRefreshWorker.updating(context) }.collectAsState(true)
    Column(Modifier.fillMaxSize().padding(EDGE).padding(top = 36.dp)) {
        Heading(stringResource(when (state.job) {
            FormJob.ADD -> R.string.pl_done_title; FormJob.EDIT -> R.string.pl_updated_title; FormJob.RESTORE -> R.string.pl_restored_title; FormJob.FOLLOW -> R.string.pl_following_title
        }), if (state.job == FormJob.ADD || state.job == FormJob.EDIT) state.name else "")
        Row(Modifier.padding(vertical = 28.dp), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
            listOf(R.string.set_a_page_channels to r.channels, R.string.live_tab_movies to r.movies, R.string.live_tab_series to r.series, R.string.set_a_favourites to state.favourites)
                .filter { it.second > 0 }.forEach { (label, n) ->
                    Column {
                        Text(count(n), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Text(stringResource(label), fontSize = 14.sp, color = c.muted)
                    }
                }
        }
        state.notice?.let { Text(it, fontSize = 14.sp, color = c.muted, modifier = Modifier.widthIn(max = 800.dp)) }
        if (r.newlyHidden > 0) Text(stringResource(R.string.pl_hidden, count(r.newlyHidden)), fontSize = 14.sp, color = c.muted)
        if (r.skipped > 0) Text(stringResource(R.string.pl_skipped, count(r.skipped)), fontSize = 14.sp, color = c.muted)
        if (state.guide && guide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 4.dp)) {
            Spinner(size = 16.dp)
            Text(stringResource(R.string.set_b_guide_loading).trim(), fontSize = 14.sp, color = c.muted)
        }
        PillButton(stringResource(if (state.job != FormJob.EDIT) R.string.set_b_watch else R.string.set_b_finish), Modifier.padding(top = 22.dp).focusRequester(first), onFinish)
    }
}
