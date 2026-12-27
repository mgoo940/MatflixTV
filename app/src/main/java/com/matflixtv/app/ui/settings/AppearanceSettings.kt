package com.matflixtv.app.ui.settings

import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import com.matflixtv.app.data.settings.ThemeColour
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.DateFormat
import com.matflixtv.app.data.settings.guideRowChoices
import com.matflixtv.app.data.settings.HeaderSize
import com.matflixtv.app.data.settings.PlayerClock
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.settings.TitleSize
import com.matflixtv.app.data.settings.TopMenuDim
import com.matflixtv.app.data.settings.TopMenuStyle
import com.matflixtv.app.ui.Tab
import com.matflixtv.app.ui.UNHIDEABLE_TABS
import com.matflixtv.app.ui.cleanTabName
import com.matflixtv.app.ui.moveTab
import com.matflixtv.app.ui.topMenuOrder

internal fun AppSettings.glass() = theme == ThemeId.CELESTIAL_GLASS || theme == ThemeId.LIQUID_GLASS
/** #86/#92: the themes that take Theme colour and mode (the others are their colours by design). */
private fun AppSettings.colourable() = glass() || theme == ThemeId.GAMESTATION || theme == ThemeId.TV_FRIEND

/** Appearance › App: theme, its colour and mode, Date and time ›, Reset appearance. */
@Composable
fun AppearanceAppRows(vm: SettingsViewModel, first: FocusRequester, openers: Map<ChannelPage, FocusRequester>, onOpen: (ChannelPage) -> Unit) {
    val s by vm.settings.collectAsState()
    // Glass themes add two rows and padding: more than fits, so the page scrolls (as Live TV does).
    androidx.compose.foundation.layout.Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
    // Each theme keeps its own colour, mode, rows, header and fade (withTheme).
    SettingsHeading(R.string.set_h_theme, top = false)
    ChoiceRow(stringResource(R.string.set_a_theme), stringResource(R.string.set_a_theme_expl), ThemeId.entries, s.theme, { stringResource(it.labelRes) }, Modifier.focusRequester(first), default = AppSettings().theme,
        // NEW! on the new themes until each has been highlighted once (not picked): seen when focus lands on it.
        badge = { t -> if (t.isNew && t.name !in s.seenThemes) "NEW!" else null },
        onFocusOption = { t -> if (t.isNew && t.name !in s.seenThemes) vm.update { it.copy(seenThemes = it.seenThemes + t.name) } },
        preview = { t -> ThemePreview(t) },
        onPick = { t -> vm.update { it.withTheme(t) } })
    if (s.colourable()) {
        ChoiceRow(stringResource(R.string.set_a_theme_colour), stringResource(R.string.set_a_theme_colour_expl, stringResource(s.theme.labelRes)), ThemeColour.entries, s.themeColour, { stringResource(it.labelRes) }) { c -> vm.update { it.copy(themeColour = c) } }
        // #92: four hex colours; an empty one keeps the theme's own. Under their own row, folded until it's opened.
        var customOpen by remember { mutableStateOf(false) }
        if (s.themeColour == ThemeColour.CUSTOM) SettingRow(stringResource(R.string.set_a_colour_custom), stringResource(R.string.set_a_custom_colours_expl), if (customOpen) "▾" else "›") { customOpen = !customOpen }
        if (s.themeColour == ThemeColour.CUSTOM && customOpen) {
            val c = com.matflixtv.app.data.settings.CustomColours.parse(s.customColours)
            listOf(R.string.set_a_custom_accent to c.accent, R.string.set_a_custom_background to c.background, R.string.set_a_custom_text to c.text,
                R.string.set_a_custom_accent_text to c.accentText).forEachIndexed { i, (label, v) ->
                val shown = v?.let { "#%06X".format(it and 0xFFFFFF) }
                EditRow(stringResource(label), stringResource(R.string.set_a_custom_colour_expl), shown ?: stringResource(R.string.set_a_colour_default), shown.orEmpty(), Modifier.padding(start = 24.dp)) { typed ->
                    val parsed = com.matflixtv.app.data.settings.CustomColours.hex(typed)
                    if (typed.isBlank() || parsed != null) vm.update {
                        val now = com.matflixtv.app.data.settings.CustomColours.parse(it.customColours)
                        it.copy(customColours = when (i) { 0 -> now.copy(accent = parsed); 1 -> now.copy(background = parsed); 2 -> now.copy(text = parsed); else -> now.copy(accentText = parsed) }.encode())
                    }
                }
            }
        }
        ChoiceRow(stringResource(R.string.set_a_theme_mode), stringResource(R.string.set_a_theme_mode_expl), listOf(false, true), s.themeDark, { if (it) stringResource(R.string.set_a_mode_dark) else stringResource(R.string.set_a_mode_light) }, default = AppSettings().themeDark, onPick = { d -> vm.update { it.copy(themeDark = d) } })
    }
    SettingsHeading(R.string.set_h_menu_top_bar)
    // Celestial Q's column always shows (user, 15 Dec): no switch there.
    if (s.theme != ThemeId.CELESTIAL_Q) SwitchRow(stringResource(R.string.set_a_auto_hide_menu), stringResource(R.string.set_a_auto_hide_menu_expl), s.autoHideMenu) { on -> vm.update { it.copy(autoHideMenu = on) } }
    val dt = ChannelPage.DATE_TIME
    SettingRow(stringResource(dt.titleRes), stringResource(dt.explanationRes), "›", Modifier.focusRequester(openers.getValue(dt))) { onOpen(dt) }
    if (s.glass()) {
        val tm = ChannelPage.TOP_MENU
        SettingRow(stringResource(tm.titleRes), stringResource(tm.explanationRes), "›", Modifier.focusRequester(openers.getValue(tm))) { onOpen(tm) }
    }
    SwitchRow(stringResource(R.string.set_b_show_ping), stringResource(R.string.set_b_show_ping_expl), s.showPing) { on -> vm.update { it.copy(showPing = on) } }
    SettingsHeading(R.string.set_h_general)
    SwitchRow(stringResource(R.string.set_a_nav_hints), stringResource(R.string.set_a_nav_hints_expl), s.showNavHints) { on -> vm.update { it.copy(showNavHints = on) } }
    SettingsHeading(R.string.set_h_category_list)
    SwitchRow(stringResource(R.string.set_a_category_counts), stringResource(R.string.set_a_category_counts_expl), s.showCategoryCounts) { on -> vm.update { it.copy(showCategoryCounts = on) } }
    var confirmReset by remember { mutableStateOf(false) }
    val resetNotice = stringResource(R.string.set_b_appearance_reset)
    SettingsHeading(R.string.set_h_reset)
    SettingRow(stringResource(R.string.set_a_reset_appearance), if (confirmReset) stringResource(R.string.set_a_reset_appearance_confirm) else stringResource(R.string.set_a_reset_appearance_expl), null) {
        if (confirmReset) { vm.update { it.resetAppearance() }; confirmReset = false; vm.notice.value = resetNotice } else confirmReset = true
    }
    }
}

/** Appearance › Live TV: guide rows, header size, preview fade (glass themes), multi-line names, title size. */
@Composable
fun AppearanceLiveRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val f = Modifier.focusRequester(first)
    // More rows than fit on screen since Wide channel names and Overlay buttons: the page scrolls (as the logo page does).
    androidx.compose.foundation.layout.Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
    SettingsHeading(R.string.set_h_guide_layout, top = false)
    if (s.glass()) {
        val rowChoices = guideRowChoices(s.headerSize, s.theme == ThemeId.LIQUID_GLASS)
        ChoiceRow(stringResource(R.string.set_a_guide_rows), stringResource(R.string.set_a_guide_rows_expl), rowChoices, s.guideRows, { "$it" }, f, default = rowChoices.first()) { n -> vm.update { it.copy(guideRows = n) } }
        ChoiceRow(stringResource(R.string.set_a_header_size), stringResource(R.string.set_a_header_size_expl), HeaderSize.entries, s.headerSize, { stringResource(it.labelRes) }, default = AppSettings().headerSize) { h -> vm.update { it.withHeader(h) } }
        if (s.theme == ThemeId.CELESTIAL_GLASS) {
            SwitchRow(stringResource(R.string.set_a_preview_fade), stringResource(R.string.set_a_preview_fade_expl), s.previewFade) { on -> vm.update { it.copy(previewFade = on) } }
        }
        SwitchRow(stringResource(R.string.set_a_rail_docked), stringResource(R.string.set_a_rail_docked_expl), s.railDocked) { on -> vm.update { it.copy(railDocked = on) } }
    }
    if (s.theme == ThemeId.TV_FRIEND) SwitchRow(stringResource(R.string.set_a_rail_docked), stringResource(R.string.set_a_rail_docked_expl), s.railDocked, f) { on -> vm.update { it.copy(railDocked = on) } }
    SwitchRow(stringResource(R.string.set_a_multi_line), stringResource(R.string.set_a_multi_line_expl), s.multiLineGuide, if (s.glass() || s.theme == ThemeId.TV_FRIEND) Modifier else f) { on -> vm.update { it.copy(multiLineGuide = on) } }
    SettingsHeading(R.string.set_h_channel_names)
    ChoiceRow(stringResource(R.string.set_a_wide_names), stringResource(R.string.set_a_wide_names_expl), com.matflixtv.app.data.settings.ChannelWidth.entries, s.channelWidth, { stringResource(it.labelRes) }, default = AppSettings().channelWidth) { v -> vm.update { it.copy(channelWidth = v) } }
    SwitchRow(stringResource(R.string.set_a_mark_playing), stringResource(R.string.set_a_mark_playing_expl), s.markPlaying) { on -> vm.update { it.copy(markPlaying = on) } }
    SettingsHeading(R.string.set_h_playlist_name)
    SwitchRow(stringResource(R.string.set_a_playlist_guide), stringResource(R.string.set_a_playlist_guide_expl), s.playlistInGuide) { on -> vm.update { it.copy(playlistInGuide = on) } }
    SwitchRow(stringResource(R.string.set_a_playlist_player), stringResource(R.string.set_a_playlist_player_expl), s.playlistInPlayer) { on -> vm.update { it.copy(playlistInPlayer = on) } }
    SettingsHeading(R.string.set_h_text)
    ChoiceRow(stringResource(R.string.set_a_title_size), stringResource(R.string.set_a_title_size_live_expl), TitleSize.entries, s.titleSize, { stringResource(it.labelRes) }, default = AppSettings().titleSize, onPick = { v -> vm.update { it.copy(titleSize = v) } })
    ChoiceRow(stringResource(R.string.set_a_logo_size), stringResource(R.string.set_a_logo_size_expl), com.matflixtv.app.data.settings.LogoSize.entries, s.logoSize, { stringResource(it.labelRes) }, default = AppSettings().logoSize, onPick = { v -> vm.update { it.copy(logoSize = v) } })
    ChoiceRow(stringResource(R.string.set_a_epg_text_size), stringResource(R.string.set_a_epg_text_size_expl), com.matflixtv.app.data.settings.EpgTextSize.entries, s.epgTextSize, { stringResource(it.labelRes) }, default = AppSettings().epgTextSize, onPick = { v -> vm.update { it.copy(epgTextSize = v) } })
    ChoiceRow(stringResource(R.string.set_a_desc_scroll), stringResource(R.string.set_a_desc_scroll_expl), listOf(5, 3, 2), s.descScrollSec, { stringResource(R.string.set_a_desc_scroll_sec, it) }, default = AppSettings().descScrollSec, onPick = { v -> vm.update { it.copy(descScrollSec = v) } })
    }
}

/** Appearance › Movies & Series: rows, title size, and Poster Source (Playlist Artwork vs BetterPosters). */
@Composable
fun AppearanceVodRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val bp by vm.betterPostersState.collectAsState()
    val betterPostersSelected = s.posterSource == com.matflixtv.app.data.settings.PosterSource.BETTER_POSTERS_FIRST
    androidx.compose.runtime.LaunchedEffect(betterPostersSelected) {
        if (betterPostersSelected) vm.refreshBetterPosters(force = false)
    }
    val statusText = when (bp.status) {
        com.matflixtv.app.data.addons.BetterPostersStatus.DETECTED -> stringResource(R.string.set_a_poster_status_detected)
        com.matflixtv.app.data.addons.BetterPostersStatus.NOT_INSTALLED -> stringResource(R.string.set_a_poster_status_not_installed)
        com.matflixtv.app.data.addons.BetterPostersStatus.NOT_CONNECTED -> stringResource(R.string.set_a_poster_status_not_connected)
        com.matflixtv.app.data.addons.BetterPostersStatus.CHECKING -> stringResource(R.string.set_a_poster_status_checking)
    }
    val posterSourceExpl = if (betterPostersSelected) {
        stringResource(R.string.set_a_poster_source_expl) + " · " + statusText
    } else {
        stringResource(R.string.set_a_poster_source_expl)
    }
    ChoiceRow(stringResource(R.string.set_a_vod_rows), stringResource(R.string.set_a_vod_rows_expl), listOf(false, true), s.vodTwoRows, { if (it) stringResource(R.string.set_a_vod_rows_2) else stringResource(R.string.set_a_vod_rows_1) }, Modifier.focusRequester(first), default = AppSettings().vodTwoRows, onPick = { v -> vm.update { it.copy(vodTwoRows = v) } })
    ChoiceRow(stringResource(R.string.set_a_title_size), stringResource(R.string.set_a_title_size_vod_expl), TitleSize.entries, s.vodTitleSize, { stringResource(it.labelRes) }, default = AppSettings().vodTitleSize, onPick = { v -> vm.update { it.copy(vodTitleSize = v) } })
    ChoiceRow(
        stringResource(R.string.set_a_poster_source),
        posterSourceExpl,
        com.matflixtv.app.data.settings.PosterSource.entries,
        s.posterSource,
        { stringResource(it.labelRes) },
        default = AppSettings().posterSource,
        onPick = { v ->
            vm.update { it.copy(posterSource = v) }
            if (v == com.matflixtv.app.data.settings.PosterSource.BETTER_POSTERS_FIRST) vm.refreshBetterPosters(force = true)
        },
    )
}

/** Appearance › App › Top Menu (glass themes): the bar's look, then each tab under its heading: rename, position, show. */
@Composable
fun TopMenuRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val d = AppSettings()
    androidx.compose.foundation.layout.Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
    ChoiceRow(stringResource(R.string.set_a_top_style), stringResource(R.string.set_a_top_style_expl), TopMenuStyle.entries, s.topMenuStyle, { stringResource(it.labelRes) }, Modifier.focusRequester(first), default = d.topMenuStyle) { v -> vm.update { it.copy(topMenuStyle = v) } }
    ChoiceRow(stringResource(R.string.set_a_top_dim), stringResource(R.string.set_a_top_dim_expl), TopMenuDim.entries, s.topMenuDim, { stringResource(it.labelRes) }, default = d.topMenuDim) { v -> vm.update { it.copy(topMenuDim = v) } }
    SwitchRow(stringResource(R.string.set_a_top_open_highlight), stringResource(R.string.set_a_top_open_highlight_expl), s.topMenuOpenOnHighlight) { on -> vm.update { it.copy(topMenuOpenOnHighlight = on) } }
    // Each tab under its own heading with its rows always shown (user, 18 Dec: folding them open felt clunky).
    val order = topMenuOrder(s.topMenuOrder)
    val names = order.map { o -> s.topMenuNames[o.name] ?: stringResource(o.labelRes) }
    order.forEachIndexed { at, t ->
        // Keyed by tab, so a moved tab's rows (and the focus on its Position row) go with it.
        androidx.compose.runtime.key(t) {
            val usual = stringResource(t.labelRes)
            val custom = s.topMenuNames[t.name]
            SettingsHeading(custom ?: usual)
            EditRow(stringResource(R.string.set_a_top_rename), stringResource(R.string.set_a_top_rename_expl), custom ?: usual, custom.orEmpty()) { typed ->
                val n = cleanTabName(typed)
                vm.update { it.copy(topMenuNames = if (n == null) it.topMenuNames - t.name else it.topMenuNames + (t.name to n)) }
            }
            ChoiceRow(stringResource(R.string.set_a_top_position), stringResource(R.string.set_a_top_move_expl, at + 1, order.size), order.indices.toList(), at, { i -> "${i + 1}  ${names[i]}" }) { to ->
                vm.update { it.copy(topMenuOrder = moveTab(it.topMenuOrder, t, to)) }
            }
            val locked = t in UNHIDEABLE_TABS
            SwitchRow(stringResource(R.string.set_a_top_show), if (locked) stringResource(R.string.set_a_top_always) else "", locked || t.name !in s.topMenuHidden, enabled = !locked) { on ->
                vm.update { it.copy(topMenuHidden = if (on) it.topMenuHidden - t.name else it.topMenuHidden + t.name) }
            }
        }
    }
    SettingsHeading(R.string.set_h_reset)
    SettingRow(stringResource(R.string.set_a_top_reset), stringResource(R.string.set_a_top_reset_expl), null) {
        vm.update { it.copy(topMenuOrder = d.topMenuOrder, topMenuNames = d.topMenuNames, topMenuHidden = d.topMenuHidden, topMenuStyle = d.topMenuStyle, topMenuDim = d.topMenuDim, topMenuOpenOnHighlight = d.topMenuOpenOnHighlight) }
    }
    }
}

/** Settings › Home (glass themes): each row under its own heading, shown or not and its position; then the preview. */
@Composable
fun HomeRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    val order = com.matflixtv.app.data.settings.homeRowOrder(s.homeOrder)
    val titles = com.matflixtv.app.data.settings.HOME_ROWS.toMap()
    val names = order.map { stringResource(titles.getValue(it)) }
    SwitchRow(stringResource(R.string.home_page_on), stringResource(R.string.home_page_on_expl), s.homeOn, Modifier.focusRequester(first)) { on -> vm.update { it.copy(homeOn = on) } }
    if (!s.homeOn) return
    // In Home's order (Multi-Watch's card last, where it always sits). Keyed by row, so a moved row's focus goes with it.
    (order + "multiview").forEachIndexed { i, key ->
        androidx.compose.runtime.key(key) {
            SettingsHeading(stringResource(titles.getValue(key)))
            SwitchRow(stringResource(R.string.set_a_home_show), stringResource(R.string.set_a_home_row_expl), key !in s.homeHidden) { on ->
                vm.update { it.copy(homeHidden = if (on) it.homeHidden - key else it.homeHidden + key) }
            }
            if (key in order) ChoiceRow(stringResource(R.string.set_a_top_position), stringResource(R.string.set_a_home_position_expl, i + 1, order.size), order.indices.toList(), i,
                { n -> "${n + 1}  ${names[n]}" }) { to -> vm.update { it.copy(homeOrder = com.matflixtv.app.data.settings.moveHomeRow(it.homeOrder, key, to)) } }
        }
    }
    // Home's preview follows the guide's Autoplay on Scroll: the same switch, shown here too so it can be found.
    SettingsHeading(R.string.set_h_playing)
    SwitchRow(stringResource(R.string.set_b_autoplay_title), stringResource(R.string.set_b_autoplay_expl), s.autoplayOnScroll) { on -> vm.update { it.copy(autoplayOnScroll = on) } }
}

/** Appearance › Date and time. */
@Composable
fun DateTimeRows(vm: SettingsViewModel, first: FocusRequester) {
    val s by vm.settings.collectAsState()
    SettingsHeading(R.string.set_h_clock, top = false)
    SwitchRow(stringResource(R.string.set_a_clock), stringResource(R.string.set_a_clock_expl), s.showDateTime, Modifier.focusRequester(first)) { on -> vm.update { it.copy(showDateTime = on) } }
    SwitchRow(stringResource(R.string.set_a_date), stringResource(R.string.set_a_date_expl), s.showDate) { on -> vm.update { it.copy(showDate = on) } }
    SwitchRow(stringResource(R.string.set_a_clock_24h), stringResource(R.string.set_a_clock_24h_expl), s.clock24h) { on -> vm.update { it.copy(clock24h = on) } }
    // #116: the 12-hour style only matters with the 24-hour clock off.
    if (!s.clock24h) SwitchRow(stringResource(R.string.set_a_clock_colon), stringResource(R.string.set_a_clock_colon_expl), s.clock12Colon) { on -> vm.update { it.copy(clock12Colon = on) } }
    // Each with today's date as the example: the codes alone mean little to most people.
    val today = java.time.LocalDate.now()
    SettingsHeading(R.string.set_h_date)
    ChoiceRow(stringResource(R.string.set_a_date_format), stringResource(R.string.set_a_date_format_expl), DateFormat.entries, s.dateFormat,
        // "dd/mm - 15/12 (Default)" (user, 15 Dec).
        { f -> f.code + " - " + java.time.format.DateTimeFormatter.ofPattern(f.pattern, com.matflixtv.app.ui.namesLocale).format(today) }, default = AppSettings().dateFormat) { f ->
        vm.update { it.copy(dateFormat = f) }
    }
    SettingsHeading(R.string.set_h_full_screen)
    ChoiceRow(stringResource(R.string.set_a_player_clock), stringResource(R.string.set_a_player_clock_expl), PlayerClock.entries, s.playerClock, { stringResource(it.labelRes) }, default = AppSettings().playerClock) { c ->
        vm.update { it.copy(playerClock = c) }
    }
    SwitchRow(stringResource(R.string.set_a_overlay_recents), stringResource(R.string.set_a_overlay_recents_expl), s.showOverlayRecents) { on -> vm.update { it.copy(showOverlayRecents = on) } }
}

/** A picture of [t]'s guide: beside the theme list here, and on first run's theme page. */
internal fun themePreviewRes(t: ThemeId) = when (t) {
    ThemeId.CELESTIAL_GLASS -> R.drawable.theme_preview_celestial_glass
    ThemeId.CELESTIAL_PLUS -> R.drawable.theme_preview_celestial_plus
    ThemeId.CELESTIAL_RETRO -> R.drawable.theme_preview_celestial_retro
    ThemeId.TV_FRIEND -> R.drawable.theme_preview_tv_friend
    ThemeId.LIQUID_GLASS -> R.drawable.theme_preview_liquid_glass
    ThemeId.XCUBE_180 -> R.drawable.theme_preview_xcube_180
    ThemeId.GAMESTATION -> R.drawable.theme_preview_gamestation
    ThemeId.TELETEXT -> R.drawable.theme_preview_teletext
    ThemeId.CELESTIAL_Q -> R.drawable.theme_preview_celestial_q
}

@Composable
private fun ThemePreview(t: ThemeId) = androidx.compose.foundation.Image(
    androidx.compose.ui.res.painterResource(themePreviewRes(t)),
    contentDescription = null,
    modifier = androidx.compose.ui.Modifier.width(480.dp).height(270.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)),
)

/** Settings › System › Language. Not an AppSettings value: Android (13+) or AppLanguage keeps it, and the screen restarts in the new language. */
@Composable
fun LanguageChoiceRow() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val activity = remember(ctx) { generateSequence(ctx) { (it as? android.content.ContextWrapper)?.baseContext }.filterIsInstance<android.app.Activity>().first() }
    ChoiceRow(stringResource(R.string.set_b_language), stringResource(R.string.set_b_language_expl), listOf("") + com.matflixtv.app.ui.AppLanguage.TAGS,
        remember(activity) { com.matflixtv.app.ui.AppLanguage.get(activity).substringBefore('-').substringBefore(',') },
        { if (it.isEmpty()) stringResource(R.string.set_b_system_default) else com.matflixtv.app.ui.AppLanguage.nativeName(it) }) { tag -> // no "(Default)": the option is already called System default
        com.matflixtv.app.ui.AppLanguage.set(activity, tag)
    }
}

