package com.matflixtv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import com.matflixtv.app.R
import com.matflixtv.app.data.catalogue.cleanVodDisplayTitle
import com.matflixtv.app.data.catalogue.displayName
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.repo.RailEntry
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.glass
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.VodViewModel

private enum class PickerMode { LIVE, MOVIES, SERIES }

/**
 * Multi-Watch tile picker: supports Live TV channels, Movies, and Series Episodes (up to [MULTI_MAX] tiles).
 * ◀ ▶ on the category line steps through the active tab's categories.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun MultiPicker(
    chosen: List<MultiTile>,
    live: LiveViewModel,
    vod: VodViewModel,
    tileProgs: Map<Long, List<GuideProgramme>>,
    onToggle: (MultiTile) -> Unit,
    onWatch: () -> Unit,
    canAddTile: (MultiTile) -> MultiWatchLimitDecision = { MultiWatchLimitDecision.Allowed },
    dialogOpen: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val strip by live.strip.collectAsState()
    val settings by live.settings.collectAsState()
    val rail by live.rail.collectAsState()
    val matflixProviderIds = LocalMatflixProviderIds.current
    var mode by remember { mutableStateOf(PickerMode.LIVE) }
    var selectedSeries by remember { mutableStateOf<VodItem?>(null) }
    var pendingKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var lastFocusedRequester by remember { mutableStateOf<FocusRequester?>(null) }

    // Live TV categories & channels
    val liveEntries = rail.orEmpty().map { it.entry }.filter { it !is RailEntry.CatchUp }
    var liveCatIdx by remember { mutableIntStateOf(0) }
    val liveEntry = liveEntries.getOrNull(liveCatIdx.coerceAtMost(liveEntries.lastIndex.coerceAtLeast(0)))
    val liveList by remember(liveEntry?.key) { liveEntry?.let { live.railChannels(it) } ?: flowOf(emptyList()) }.collectAsState(emptyList())
    val liveProgs by produceState(emptyMap<Long, List<GuideProgramme>>(), liveList, mode) {
        value = if (mode == PickerMode.LIVE) live.programmesNow(liveList.take(200)) else emptyMap()
    }

    // Movies & Series categories & items
    val vodKind = if (mode == PickerMode.SERIES) Kind.SERIES else Kind.MOVIE
    val vodCategories by produceState<List<CategoryEntity>>(emptyList(), vodKind, mode) {
        value = if (mode == PickerMode.LIVE) emptyList() else vod.pickerCategories(vodKind)
    }
    var movieCatIdx by remember { mutableIntStateOf(0) }
    var seriesCatIdx by remember { mutableIntStateOf(0) }
    val activeVodCatIdx = if (mode == PickerMode.SERIES) seriesCatIdx else movieCatIdx
    // Index 0 = Continue Watching (null categoryId); indices 1..N = provider categories
    val totalVodCategories = 1 + vodCategories.size
    val activeVodCat: CategoryEntity? = if (activeVodCatIdx == 0) null else vodCategories.getOrNull(activeVodCatIdx - 1)
    val vodItems by produceState<List<VodItem>>(emptyList(), vodKind, activeVodCat?.id, activeVodCatIdx, mode) {
        value = if (mode == PickerMode.LIVE) emptyList() else vod.pickerItems(vodKind, activeVodCat?.id)
    }

    // Episodes for expanded series
    val episodesState by produceState<Pair<Boolean, List<Episode>>>(true to emptyList(), selectedSeries?.id, selectedSeries?.providerId) {
        val s = selectedSeries
        if (s == null) {
            value = false to emptyList()
        } else {
            value = true to emptyList()
            value = false to vod.pickerEpisodes(s)
        }
    }

    // Pressing Back while browsing a series' episodes returns cleanly to the Series list.
    BackHandler(enabled = selectedSeries != null && !dialogOpen) { selectedSeries = null }

    val now = System.currentTimeMillis()
    val full = chosen.size >= MULTI_MAX
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; runCatching { first.requestFocus() } }
    var prevDialogOpen by remember { mutableStateOf(false) }
    LaunchedEffect(dialogOpen) {
        val justDismissed = prevDialogOpen && !dialogOpen
        prevDialogOpen = dialogOpen
        if (justDismissed) {
            androidx.compose.runtime.withFrameNanos { }
            val target = lastFocusedRequester ?: first
            runCatching { target.requestFocus() }.onFailure { runCatching { first.requestFocus() } }
        }
    }

    Box(Modifier.fillMaxSize().background(Color(0x99000000))) {
        val glassy = LocalGlassBackdrop.current != null
        val panel = RoundedCornerShape(18.dp)
        Column(
            Modifier.align(Alignment.CenterEnd).padding(end = 28.dp, top = 24.dp, bottom = 24.dp).width(370.dp).fillMaxHeight()
                .clip(panel).then(if (glassy) Modifier.glass(panel) else Modifier.background(LocalTheme.current.colors.cell.copy(alpha = .96f)))
                .border(1.dp, Color(0x40FFFFFF), panel).padding(18.dp)
                // The tiles behind wait until the panel closes (Back, or Watch).
                .focusProperties { exit = { FocusRequester.Cancel } }.focusGroup(),
        ) {
            Text(stringResource(R.string.multi_create_title), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(stringResource(R.string.multi_create_sub, MULTI_MAX), fontSize = 12.sp, color = Color.White.copy(alpha = .75f))

            // Mode switcher: Live TV | Movies | Series
            Row(
                Modifier.padding(top = 10.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PickerTabChip(
                    label = stringResource(R.string.multi_tab_live),
                    selected = mode == PickerMode.LIVE,
                    modifier = Modifier.weight(1f).testTag("multi_picker_tab_live")
                        .then(if (chosen.isEmpty() && mode == PickerMode.LIVE) Modifier.focusRequester(first) else Modifier),
                ) { mode = PickerMode.LIVE; selectedSeries = null }
                PickerTabChip(
                    label = stringResource(R.string.multi_tab_movies),
                    selected = mode == PickerMode.MOVIES,
                    modifier = Modifier.weight(1f).testTag("multi_picker_tab_movies"),
                ) { mode = PickerMode.MOVIES; selectedSeries = null }
                PickerTabChip(
                    label = stringResource(R.string.multi_tab_series),
                    selected = mode == PickerMode.SERIES,
                    modifier = Modifier.weight(1f).testTag("multi_picker_tab_series"),
                ) { mode = PickerMode.SERIES; selectedSeries = null }
            }

            LazyColumn(Modifier.padding(top = 10.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chosen.isNotEmpty()) item("watch") {
                    FocusBox(onClick = onWatch, modifier = Modifier.focusRequester(first).testTag("multi_picker_watch_btn")) { f ->
                        Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp)).background(if (f) Color.White else Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.multi_watch_n, chosen.size), fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (f) Color.Black else Color.White)
                        }
                    }
                }
                if (chosen.isNotEmpty()) item("selected") {
                    Text(stringResource(R.string.multi_selected), fontSize = 12.sp, color = Color.White.copy(alpha = .75f), modifier = Modifier.padding(top = 4.dp))
                }
                items(chosen, key = { "sel_${it.tileKey}" }) { tile ->
                    when (tile) {
                        is MultiTile.Live -> {
                            val ch = tile.channel
                            PickRow(
                                kicker = ch.displayName(strip),
                                title = tileProgs.now(ch, now)?.title ?: ch.displayName(strip),
                                meta = tileProgs.now(ch, now)?.let { stringResource(R.string.live_overlay_min_left, ((it.stop - now) / 60_000).toInt().coerceAtLeast(0)) },
                                chosen = true,
                                enabled = true,
                            ) { onToggle(tile) }
                        }
                        is MultiTile.Vod -> {
                            PickRow(
                                kicker = stringResource(if (tile.item.kind == Kind.SERIES) R.string.multi_tab_series else R.string.multi_tab_movies),
                                title = tile.displayTitle,
                                meta = tile.subtitle,
                                chosen = true,
                                enabled = true,
                            ) { onToggle(tile) }
                        }
                    }
                }

                when (mode) {
                    PickerMode.LIVE -> {
                        if (liveEntry != null) item("live_cats") {
                            CategoryStepper(
                                title = if (liveEntry.titleRes != 0) stringResource(liveEntry.titleRes) else liveEntry.title,
                                onStep = { dir -> liveCatIdx = cycle(liveCatIdx, dir, liveEntries.size) },
                            )
                        }
                        items(liveList, key = { "live_${it.id}" }) { ch ->
                            val tile = MultiTile.Live(ch)
                            val isChosen = chosen.any { it.tileKey == tile.tileKey }
                            val prog = liveProgs.now(ch, now)
                            val rowFocus = remember(tile.tileKey) { FocusRequester() }
                            PickRow(
                                kicker = ch.displayName(strip),
                                title = prog?.title ?: ch.displayName(strip),
                                meta = prog?.let { stringResource(R.string.live_overlay_min_left, ((it.stop - now) / 60_000).toInt().coerceAtLeast(0)) },
                                chosen = isChosen,
                                enabled = isChosen || !full,
                                modifier = Modifier.focusRequester(rowFocus),
                                onFocused = { lastFocusedRequester = rowFocus },
                            ) {
                                if (!dialogOpen) onToggle(tile)
                            }
                        }
                    }

                    PickerMode.MOVIES -> {
                        item("movie_cats") {
                            CategoryStepper(
                                title = activeVodCat?.name ?: stringResource(R.string.multi_continue_watching),
                                onStep = { dir -> movieCatIdx = cycle(movieCatIdx, dir, totalVodCategories) },
                            )
                        }
                        items(vodItems, key = { "mov_${it.id}" }) { movie ->
                            val cleanTitle = cleanVodDisplayTitle(
                                raw = movie.name,
                                removePrefixes = settings.removeVodTitlePrefixes,
                                removeQualityPrefixes = movie.providerId in matflixProviderIds,
                            )
                            val key = "vod:${movie.kind.name}:${movie.id}:"
                            val existing = chosen.firstOrNull { it.tileKey == key }
                            val isChosen = existing != null
                            val rowFocus = remember(key) { FocusRequester() }
                            PickRow(
                                kicker = movie.year?.toString() ?: stringResource(R.string.multi_tab_movies),
                                title = cleanTitle,
                                meta = movie.rating?.takeIf { it > 0f }?.let { "★ %.1f".format(it) },
                                chosen = isChosen,
                                enabled = isChosen || !full,
                                modifier = Modifier.focusRequester(rowFocus),
                                onFocused = { lastFocusedRequester = rowFocus },
                            ) {
                                if (dialogOpen) return@PickRow
                                if (existing != null) {
                                    onToggle(existing)
                                } else if (key !in pendingKeys) {
                                    val url = movie.streamUrl ?: return@PickRow
                                    val candidate = MultiTile.Vod(
                                        item = movie,
                                        episode = null,
                                        streamUrl = url,
                                        displayTitle = cleanTitle,
                                        subtitle = movie.year?.toString(),
                                        sourceProviderId = movie.providerId,
                                        sourceItem = movie,
                                        startMs = 0L,
                                    )
                                    // Synchronous pre-check prevents rapid double-taps from racing past limits.
                                    if (canAddTile(candidate) is MultiWatchLimitDecision.Blocked) {
                                        onToggle(candidate)
                                        return@PickRow
                                    }
                                    pendingKeys = pendingKeys + key
                                    scope.launch {
                                        try {
                                            val startMs = vod.resumePositionFor(movie)
                                            onToggle(candidate.copy(startMs = startMs))
                                        } finally {
                                            pendingKeys = pendingKeys - key
                                        }
                                    }
                                }
                            }
                        }
                    }

                    PickerMode.SERIES -> {
                        val series = selectedSeries
                        if (series != null) {
                            item("series_back") {
                                FocusBox(onClick = { selectedSeries = null }, modifier = Modifier.testTag("multi_picker_back_series")) { f ->
                                    Box(
                                        Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp))
                                            .background(if (f) Color.White else Color(0x28FFFFFF))
                                            .padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        Text(
                                            stringResource(R.string.multi_back_to_series),
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = if (f) Color.Black else Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            val (loadingEps, eps) = episodesState
                            if (loadingEps) {
                                item("eps_loading") {
                                    Text(stringResource(R.string.multi_loading_episodes), fontSize = 13.sp, color = Color.White.copy(alpha = .75f), modifier = Modifier.padding(8.dp))
                                }
                            } else if (eps.isEmpty()) {
                                item("eps_empty") {
                                    Text(stringResource(R.string.multi_no_episodes), fontSize = 13.sp, color = Color.White.copy(alpha = .75f), modifier = Modifier.padding(8.dp))
                                }
                            } else {
                                val seriesTitle = cleanVodDisplayTitle(
                                    raw = series.name,
                                    removePrefixes = settings.removeVodTitlePrefixes,
                                    removeQualityPrefixes = series.providerId in matflixProviderIds,
                                )
                                items(eps, key = { "ep_${series.id}_${it.remoteId}" }) { ep ->
                                    val epKey = "vod:${series.kind.name}:${series.id}:${ep.remoteId}"
                                    val existing = chosen.firstOrNull { it.tileKey == epKey }
                                    val isChosen = existing != null
                                    val code = "S%dE%02d".format(ep.season, ep.number)
                                    val display = "$seriesTitle · $code"
                                    val rowFocus = remember(epKey) { FocusRequester() }
                                    PickRow(
                                        kicker = code,
                                        title = ep.title.ifBlank { code },
                                        meta = ep.durationSecs?.takeIf { it > 0 }?.let { "${(it / 60).coerceAtLeast(1)}m" },
                                        chosen = isChosen,
                                        enabled = isChosen || !full,
                                        modifier = Modifier.focusRequester(rowFocus),
                                        onFocused = { lastFocusedRequester = rowFocus },
                                    ) {
                                        if (dialogOpen) return@PickRow
                                        if (existing != null) {
                                            onToggle(existing)
                                        } else if (epKey !in pendingKeys) {
                                            val candidate = MultiTile.Vod(
                                                item = series,
                                                episode = ep,
                                                streamUrl = ep.streamUrl,
                                                displayTitle = display,
                                                subtitle = ep.title.takeIf { it.isNotBlank() },
                                                sourceProviderId = series.providerId,
                                                sourceItem = series,
                                                startMs = 0L,
                                            )
                                            if (canAddTile(candidate) is MultiWatchLimitDecision.Blocked) {
                                                onToggle(candidate)
                                                return@PickRow
                                            }
                                            pendingKeys = pendingKeys + epKey
                                            scope.launch {
                                                try {
                                                    val startMs = vod.resumePositionFor(series, ep.remoteId)
                                                    onToggle(candidate.copy(startMs = startMs))
                                                } finally {
                                                    pendingKeys = pendingKeys - epKey
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            item("series_cats") {
                                CategoryStepper(
                                    title = activeVodCat?.name ?: stringResource(R.string.multi_continue_watching),
                                    onStep = { dir -> seriesCatIdx = cycle(seriesCatIdx, dir, totalVodCategories) },
                                )
                            }
                            items(vodItems, key = { "ser_${it.id}" }) { ser ->
                                val cleanTitle = cleanVodDisplayTitle(
                                    raw = ser.name,
                                    removePrefixes = settings.removeVodTitlePrefixes,
                                    removeQualityPrefixes = ser.providerId in matflixProviderIds,
                                )
                                FocusBox(onClick = { selectedSeries = ser }) { f ->
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                            .background(if (f) Color.White else Color(0x1FFFFFFF))
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val fg = if (f) Color.Black else Color.White
                                        Column(Modifier.weight(1f)) {
                                            Text(ser.year?.toString() ?: stringResource(R.string.multi_tab_series), fontSize = 11.sp, color = fg.copy(alpha = .7f), maxLines = 1)
                                            Text(cleanTitle, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        Text("›", fontSize = 20.sp, color = fg.copy(alpha = .85f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerTabChip(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FocusBox(onClick = onClick, modifier = modifier) { f ->
        Box(
            Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp))
                .background(
                    when {
                        f -> Color.White
                        selected -> Color(0x44FFFFFF)
                        else -> Color(0x1AFFFFFF)
                    },
                )
                .border(
                    width = if (selected && !f) 1.dp else 0.dp,
                    color = if (selected && !f) Color(0x88FFFFFF) else Color.Transparent,
                    shape = RoundedCornerShape(10.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                fontSize = 13.sp,
                fontWeight = if (selected || f) FontWeight.SemiBold else FontWeight.Normal,
                color = if (f) Color.Black else Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CategoryStepper(title: String, onStep: (Int) -> Unit) {
    FocusBox(
        onClick = { onStep(1) },
        modifier = Modifier.onPreviewKeyEvent { e ->
            val dir = when (e.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> 0
            }
            if (dir != 0 && e.type == KeyEventType.KeyDown) onStep(dir)
            dir != 0
        },
    ) { f ->
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(if (f) Color(0x33FFFFFF) else Color.Transparent)
                .padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "◀   $title   ▶",
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun Map<Long, List<GuideProgramme>>.now(ch: ChannelEntity, t: Long) =
    this[ch.id]?.firstOrNull { it.start <= t && t < it.stop }

/** A channel, movie, or episode row in the picker: kicker, title, optional meta, and ✓ / +. */
@Composable
private fun PickRow(
    kicker: String,
    title: String,
    meta: String?,
    chosen: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    onClick: () -> Unit,
) {
    FocusBox(onClick = { if (enabled) onClick() }, modifier = modifier, onFocused = onFocused) { f ->
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(if (f) Color.White else Color(0x1FFFFFFF))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fg = if (f) Color.Black else Color.White
            Column(Modifier.weight(1f)) {
                Text(kicker, fontSize = 11.sp, color = fg.copy(alpha = .7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                meta?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 11.sp, color = fg.copy(alpha = .7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Box(
                Modifier.size(26.dp).clip(CircleShape)
                    .background(if (chosen) fg else Color.Transparent)
                    .border(1.5.dp, fg.copy(alpha = if (enabled) 1f else .3f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (chosen) "✓" else "+",
                    fontSize = 14.sp,
                    color = if (chosen) (if (f) Color.White else Color.Black) else fg.copy(alpha = if (enabled) 1f else .3f),
                )
            }
        }
    }
}
