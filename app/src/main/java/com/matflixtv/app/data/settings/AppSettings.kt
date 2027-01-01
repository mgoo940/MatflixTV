package com.matflixtv.app.data.settings

import androidx.annotation.StringRes
import com.matflixtv.app.R

/** Layout themes (spec §6A); each sub-stage appends its entry, so the drop-down lists only built themes. */
enum class ThemeId(val label: String, @StringRes val labelRes: Int) {
    // List order (user, 15 Dec): Celestial Q under Celestial Glass, Teletext under TV Friend. Stored by name, so reordering is safe.
    CELESTIAL_GLASS("Celestial Glass", R.string.set_a_theme_celestial_glass), CELESTIAL_Q("Celestial Q", R.string.set_a_theme_celestial_q),
    CELESTIAL_PLUS("Celestial +", R.string.set_a_theme_celestial_plus),
    CELESTIAL_RETRO("Celestial Retro", R.string.set_a_theme_celestial_retro), TV_FRIEND("TV Friend", R.string.set_a_theme_tv_friend),
    TELETEXT("Teletext", R.string.set_a_theme_teletext),
    LIQUID_GLASS("Liquid Glass", R.string.set_a_theme_liquid_glass),
    XCUBE_180("Xcube 360", R.string.set_a_theme_xcube), GAMESTATION("Gamestation", R.string.set_a_theme_gamestation),
    ;
    // shortcut: the 1.2 themes, hard-coded; empty it (or swap in the next release's) when they're no longer new.
    val isNew get() = this == TV_FRIEND || this == TELETEXT || this == CELESTIAL_Q
    /** Has a Home page, and opens on it. */
    val hasHome get() = this == CELESTIAL_GLASS || this == LIQUID_GLASS || this == TV_FRIEND
}

/** A stored theme name this build doesn't know (old SKY_GLASS/MIDNIGHT…, or a newer build's theme) reads as the default. */
fun themeIdOf(stored: String?): ThemeId = ThemeId.entries.find { it.name == stored } ?: ThemeId.CELESTIAL_GLASS

/**
 * Background colour for Celestial Glass and Liquid Glass (Appearance › Theme colour). ARGB stops: [glass] is Celestial
 * Glass's dark→light gradient, [liquid] Liquid Glass's backdrop gradient. DEFAULT keeps each theme's own colours.
 */
enum class ThemeColour(val label: String, @StringRes val labelRes: Int, val glass: List<Long>, val liquid: List<Long>) {
    DEFAULT("Default", R.string.set_a_colour_default, listOf(0xFF0A1753, 0xFF1A39A6, 0xFF3459CA), listOf(0xFF0FB5BA, 0xFF7A3CF0)),
    PURPLE("Purple", R.string.set_a_colour_purple, listOf(0xFF22104F, 0xFF4B21A0, 0xFF6E45C8), listOf(0xFF9B3CF0, 0xFFF03C9B)),
    TEAL("Teal", R.string.set_a_colour_teal, listOf(0xFF06323A, 0xFF0D6F7A, 0xFF1C9AA0), listOf(0xFF0FB5BA, 0xFF0F5FBA)),
    GREEN("Green", R.string.set_a_colour_green, listOf(0xFF0A3318, 0xFF1A6E35, 0xFF2F9752), listOf(0xFF2FBF71, 0xFF0F9AB5)),
    RED("Red", R.string.set_a_colour_red, listOf(0xFF420A12, 0xFF8C1A2A, 0xFFB43544), listOf(0xFFF0563C, 0xFFB03CF0)),
    GRAPHITE("Graphite", R.string.set_a_colour_graphite, listOf(0xFF12151C, 0xFF29303B, 0xFF444E5E), listOf(0xFF5A6478, 0xFF262B38)),
    /** #92: the colours typed in [AppSettings.customColours]; any left empty keep the theme's own. */
    CUSTOM("Custom", R.string.set_a_colour_custom, listOf(0xFF0A1753, 0xFF1A39A6, 0xFF3459CA), listOf(0xFF0FB5BA, 0xFF7A3CF0)),
}

/** #92: [AppSettings.customColours] parsed; null = not set (or not a 6-digit hex colour). */
data class CustomColours(val accent: Long?, val background: Long?, val text: Long?, val accentText: Long?) {
    fun encode() = listOf(accent, background, text, accentText).joinToString(",") { c -> c?.let { "%06X".format(it and 0xFFFFFF) }.orEmpty() }
    companion object {
        fun parse(s: String): CustomColours {
            val v = s.split(',').map { hex(it) }
            return CustomColours(v.getOrNull(0), v.getOrNull(1), v.getOrNull(2), v.getOrNull(3))
        }
        /** "#E5A00D", "e5a00d" → 0xFFE5A00D; anything else null. */
        fun hex(s: String): Long? = s.trim().removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { it or 0xFF000000 }
    }
}

enum class AudioDecoder { HARDWARE, SOFTWARE }

/** Where a channel logo can come from; the setting is an order of these (first available wins). */
enum class LogoKind(val label: String, @StringRes val labelRes: Int) {
    PLAYLIST("Playlist", R.string.set_a_logo_playlist), OPEN_SOURCE("Open-source logos", R.string.set_a_logo_open_source), PACK("My logo pack", R.string.set_a_logo_pack),
    /** The icon in the channel's guide (XMLTV), e.g. from Your EPG sources (issue #4). */
    EPG("EPG logos", R.string.set_a_logo_epg)
}

/** Where the guide can come from; the setting is an order of these (spec §5.1, reversible since 2026-11-12). */
enum class GuideKind(val label: String, @StringRes val labelRes: Int) {
    PLAYLIST("Playlist", R.string.set_a_guide_playlist), USER("Your EPG sources", R.string.set_a_guide_user), OPEN_SOURCE("Open-source guide", R.string.set_a_guide_open_source)
}

val DEFAULT_LOGO_ORDER = listOf(LogoKind.PLAYLIST, LogoKind.OPEN_SOURCE)
val DEFAULT_GUIDE_ORDER = listOf(GuideKind.PLAYLIST, GuideKind.USER, GuideKind.OPEN_SOURCE)

/**
 * An order saved before "Your EPG sources" was its own kind (2026-11-17): those sources ranked with the playlist's,
 * so the new kind goes right after Playlist (nothing changes), or last when Playlist wasn't in the order.
 */
fun withUserGuides(old: List<GuideKind>): List<GuideKind> = when {
    GuideKind.USER in old -> old
    GuideKind.PLAYLIST in old -> old.toMutableList().apply { add(indexOf(GuideKind.PLAYLIST) + 1, GuideKind.USER) }
    else -> old + GuideKind.USER
}

val EPG_INTERVALS = listOf(6, 12, 24, 48)
val START_EARLY = listOf(0, 1, 2, 5, 10)
val END_LATE = listOf(0, 2, 5, 10, 15, 30)

/** App-wide settings (spec §2.1). Per-playlist data lives in Room. */
/** Guide header size: a smaller header leaves the guide taller. */
/** Clock in the full-screen player. */
enum class PlayerClock(val label: String, @StringRes val labelRes: Int) {
    OFF("Off", R.string.set_a_clock_off), LIVE("On (Live TV only)", R.string.set_a_clock_live), ALL("On (Universal)", R.string.set_a_clock_all)
}

/** Full-screen picture shape: the stream's own, forced 16:9 or 4:3, or zoomed to fill the screen. */
enum class VideoAspect(val label: String, @StringRes val labelRes: Int) {
    AUTO("Auto", R.string.set_a_aspect_auto), WIDE("16:9", R.string.set_a_aspect_wide), STANDARD("4:3", R.string.set_a_aspect_standard), FILL("Fill", R.string.set_a_aspect_fill)
}

/** How a merged channel picks which of its sources to play. */
/** How hard background updates (guide downloads and matching) may work: Low leaves the box to playback. */
enum class UpdateSpeed(@StringRes val labelRes: Int) { LOW(R.string.set_a_update_speed_low), HIGH(R.string.set_a_update_speed_high) }

enum class MergeBy(@StringRes val labelRes: Int) { RESOLUTION(R.string.set_a_merge_by_resolution), LATENCY(R.string.set_a_merge_by_latency) }

/** Whether live pause and rewind prefers provider catch-up on supported channels or always uses a local buffer. */
enum class LiveRewindSource(@StringRes val labelRes: Int) {
    AUTOMATIC(R.string.set_b_live_rewind_auto),
    LOCAL_BUFFER_ONLY(R.string.set_b_live_rewind_local),
}

enum class HeaderSize(val label: String, @StringRes val labelRes: Int) {
    LARGE("Large", R.string.set_a_size_large), MEDIUM("Medium", R.string.set_a_size_medium), SMALL("Small", R.string.set_a_size_small)
}

/** Scales programme, channel and movie/series titles (Appearance › Title size). */
enum class TitleSize(val label: String, @StringRes val labelRes: Int, val scale: Float) {
    LARGE("Large", R.string.set_a_size_large, 1f), MEDIUM("Medium", R.string.set_a_size_medium, .85f), SMALL("Small", R.string.set_a_size_small, .72f)
}

/** Scales all TV guide text, on top of Title size (Appearance › Live TV › Text size); short rows still cap it to fit. */
enum class EpgTextSize(@StringRes val labelRes: Int, val scale: Float) {
    XLARGE(R.string.set_a_size_xlarge, 1.2f), LARGE(R.string.set_a_size_large, 1.1f), MEDIUM(R.string.set_a_size_medium, 1f), SMALL(R.string.set_a_size_small, .88f)
}

/** Channel logo in the guide header and the info overlay (Appearance › Live TV, #80). */
/** The guide's channel column (#223): Medium is the theme's own width; X-Large is the old Wide Channel Names (#20). */
enum class ChannelWidth(@StringRes val labelRes: Int, val scale: Float) { SMALL(R.string.set_a_size_small, .8f), MEDIUM(R.string.set_a_size_medium, 1f), LARGE(R.string.set_a_size_large, 1.5f), XLARGE(R.string.set_a_size_xlarge, 2f) }
enum class LogoSize(@StringRes val labelRes: Int, val scale: Float) { MEDIUM(R.string.set_a_size_medium, 1f), LARGE(R.string.set_a_size_large, 1.35f), XLARGE(R.string.set_a_size_xlarge, 1.8f) }

/** Glass themes' top menu (1.3): how each tab is drawn, and how much the picture behind the bar is dimmed. */
enum class TopMenuStyle(@StringRes val labelRes: Int) { ICON_NAME(R.string.set_a_top_style_icon_name), NAME(R.string.set_a_top_style_name), ICON(R.string.set_a_top_style_icon) }
/** Home's rows, in their default order on the page: key and title. */
val HOME_ROWS = listOf(
    "favourites" to R.string.home_row_favourites,
    "movies" to R.string.home_row_movies,
    "series" to R.string.home_row_series,
    "catchup" to R.string.home_row_catchup,
    "recent" to R.string.home_row_recent,
    "sport" to R.string.home_row_sport,
    "soon" to R.string.home_row_soon,
    "tonight" to R.string.home_row_tonight,
    "multiview" to R.string.home_row_multiview,
)

/** Home's content rows top to bottom: the saved order ([AppSettings.homeOrder]), unknown keys dropped and any missing row added cleanly. */
fun homeRowOrder(saved: List<String>): List<String> {
    // Matflix TV default order: 1. On now (favourites + TV Guide tile), 2. Continue watching (movies, series, catch-up), 3. Recent channels, 4. Remaining rows.
    val all = listOf("favourites", "movies", "series", "catchup", "recent", "sport", "soon", "tonight")
    if (saved.isEmpty()) return all
    val filtered = saved.filter { it in all }.distinct().toMutableList()
    if ("catchup" !in filtered) {
        val afterSeries = filtered.indexOf("series")
        val afterMovies = filtered.indexOf("movies")
        val insertAt = when {
            afterSeries >= 0 -> afterSeries + 1
            afterMovies >= 0 -> afterMovies + 1
            else -> filtered.indexOf("recent").takeIf { it >= 0 } ?: filtered.size
        }
        filtered.add(insertAt, "catchup")
    }
    return filtered + all.filter { it !in filtered }
}

/** [key] moved to [to], swapping with the row that was there. */
fun moveHomeRow(saved: List<String>, key: String, to: Int): List<String> {
    val order = homeRowOrder(saved).toMutableList()
    val i = order.indexOf(key)
    if (i >= 0 && to in order.indices) { order[i] = order[to]; order[to] = key }
    return order
}
enum class TopMenuDim(@StringRes val labelRes: Int) { LIGHT(R.string.set_a_top_dim_light), STRONG(R.string.set_a_top_dim_strong) }

/** Settings › Channels › Channel display: what the TV guide's channel column shows. */
enum class GuideChannelDisplay(@StringRes val labelRes: Int) { NAME(R.string.set_a_guide_display_name), LOGO(R.string.set_a_guide_display_logo), BOTH(R.string.set_a_guide_display_both) }

/** Settings › Live TV › Last channel on start: how startup handles the last watched channel. */
enum class LastChannelOnStart(@StringRes val labelRes: Int) {
    OFF(R.string.set_b_last_channel_off),
    FULL_SCREEN(R.string.set_b_last_channel_fullscreen),
    PREVIEW(R.string.set_b_last_channel_preview),
    HOME_PREVIEW(R.string.set_b_last_channel_home_preview),
}

/** Settings › Appearance › Movies & Series › Poster Source: use playlist artwork by default or prioritise Stremio BetterPosters. */
enum class PosterSource(@StringRes val labelRes: Int) {
    PLAYLIST_ONLY(R.string.set_a_poster_source_playlist),
    BETTER_POSTERS_FIRST(R.string.set_a_poster_source_better),
}

/** An arrow key while live TV plays full screen (#21). */
enum class Dpad { UP, DOWN, LEFT, RIGHT }

/** What an arrow does full screen; DEFAULT = what Change channel with / View Previous Channel With set. */
enum class DpadAction(@StringRes val labelRes: Int) {
    DEFAULT(R.string.set_b_dpad_default),
    /** Saved before 26 Nov: direction from the arrow; [dpadAction] turns them into the named ones below. Not offered. */
    CHANNEL(R.string.set_b_dpad_channel), PREVIOUS(R.string.set_b_dpad_previous),
    CHANNEL_PREV(R.string.set_b_dpad_channel_prev), CHANNEL_NEXT(R.string.set_b_dpad_channel_next),
    WATCHED_BACK(R.string.set_b_dpad_watched_back), WATCHED_FORWARD(R.string.set_b_dpad_watched_forward),
    GUIDE(R.string.live_tv_guide), CATEGORIES(R.string.set_a_page_categories), INFO(R.string.set_b_dpad_info),
    SETTINGS(R.string.set_b_settings), MULTI_WATCH(R.string.multi_add), NOTHING(R.string.set_b_dpad_nothing),
}

/** "LEFT=GUIDE,UP=INFO" → the arrows set; unknown names are skipped, so an old or hand-edited value can't break the keys. */
fun parseDpadKeys(s: String): Map<Dpad, DpadAction> = s.split(',').mapNotNull { kv ->
    val k = Dpad.entries.find { it.name == kv.substringBefore('=') } ?: return@mapNotNull null
    val a = DpadAction.entries.find { it.name == kv.substringAfter('=', "") } ?: return@mapNotNull null
    k to a
}.toMap()

fun Map<Dpad, DpadAction>.encodeDpadKeys() = filterValues { it != DpadAction.DEFAULT }.entries.joinToString(",") { "${it.key.name}=${it.value.name}" }

/** [key]'s action; DEFAULT becomes CHANNEL on the change-channel pair and PREVIOUS on the other, as before #21. */
fun dpadAction(key: Dpad, zapLeftRight: Boolean, custom: Map<Dpad, DpadAction>): DpadAction =
    when (val a = custom[key]?.takeIf { it != DpadAction.DEFAULT } ?: if ((key == Dpad.LEFT || key == Dpad.RIGHT) == zapLeftRight) DpadAction.CHANNEL else DpadAction.PREVIOUS) {
        // Up/Left went down the list (and forward through watched channels); Down/Right up it (and back).
        DpadAction.CHANNEL -> if (key.delta < 0) DpadAction.CHANNEL_PREV else DpadAction.CHANNEL_NEXT
        DpadAction.PREVIOUS -> if (key.delta < 0) DpadAction.WATCHED_FORWARD else DpadAction.WATCHED_BACK
        else -> a
    }

/** The choices offered for an arrow (the old direction-less ones are left out). */
val DPAD_CHOICES = DpadAction.entries - DpadAction.DEFAULT - DpadAction.CHANNEL - DpadAction.PREVIOUS

/** -1 for Up and Left, 1 for Down and Right (the zap and previous-channel step). */
val Dpad.delta get() = if (this == Dpad.UP || this == Dpad.LEFT) -1 else 1

/** A channel's key for [AppSettings.channelAudioDelays]: its playlist and its id there (kept across playlist updates). */
fun channelDelayKey(providerId: Long, remoteId: String) = "$providerId:$remoteId"
/** "key=ms" lines (M3U ids are links, which may hold "=" or ";" but never a line break). */
fun parseChannelDelays(s: String): Map<String, Int> = s.lines().mapNotNull { l ->
    l.substringBeforeLast('=', "").takeIf { it.isNotEmpty() }?.let { k -> l.substringAfterLast('=').toIntOrNull()?.let { k to it } }
}.toMap()
fun Map<String, Int>.encodeChannelDelays() = entries.joinToString("\n") { "${it.key}=${it.value}" }

/** Settings › Movies & Series › Sort by: one order for every movie and series list (issue #11). */
enum class VodSort(@StringRes val labelRes: Int) { PLAYLIST(R.string.set_b_vod_sort_playlist), AZ(R.string.set_b_vod_sort_az), ADDED(R.string.set_b_vod_sort_added) }

/** Settings › Movies & Series › Preferred playback quality: default quality highlighted when multiple playlist variants exist. */
enum class PreferredPlaybackQuality(@StringRes val labelRes: Int) {
    FULL_HD(R.string.set_b_vod_quality_fhd),
    UHD_4K(R.string.set_b_vod_quality_4k),
    DOLBY_VISION_4K(R.string.set_b_vod_quality_4k_dv),
    HD(R.string.set_b_vod_quality_hd),
    HIGHEST(R.string.set_b_vod_quality_highest),
}

data class AppSettings(
    val theme: ThemeId = ThemeId.CELESTIAL_GLASS,
    val autoplayOnScroll: Boolean = false,
    val audioDecoder: AudioDecoder = AudioDecoder.SOFTWARE,
    val lastChannelOnStart: LastChannelOnStart = LastChannelOnStart.HOME_PREVIEW,
    val confirmExit: Boolean = true,
    val startOnBoot: Boolean = false,
    val epgUpdateIntervalHours: Int = 12,
    val epgUpdateOnStart: Boolean = false,
    val epgUpdateOnPlaylistChange: Boolean = true,
    val epgDaysToKeep: Int = 7,
    val epgPastDays: Int = 1,
    val lastLiveChannelId: Long? = null,
    val matchTvLanguage: Boolean = false,
    val logoOrder: List<LogoKind> = DEFAULT_LOGO_ORDER,
    /** Open-source logos' countries (tv-logos folders, data.logos.LOGO_FOLDERS); null = Automatic. */
    val logoCountries: Set<String>? = null,
    val guideOrder: List<GuideKind> = DEFAULT_GUIDE_ORDER,
    val borrowSiblingGuide: Boolean = true,
    val hideHeaderChannels: Boolean = false,
    /** Channel names lose superscript / circled letters and symbols (ᴿᴬᵂ, ⓋⒾⓅ, ◉). */
    val removeNameSymbols: Boolean = false,
    /** #216: channel names in all capitals shown capitalised ("Sky Movies Action"); initials stay. */
    val capitaliseNames: Boolean = false,
    val themeColour: ThemeColour = ThemeColour.DEFAULT,
    /** Celestial Glass / Liquid Glass: near-black versions of the theme colour. */
    val themeDark: Boolean = false,
    /** The clock at the top of the screen. */
    val showDateTime: Boolean = true,
    /** The date beside that clock. */
    val showDate: Boolean = true,
    val showPing: Boolean = false,
    /** #164: the LIVE tag over the guide preview. */
    val showLiveBadge: Boolean = true,
    /** #178: the Catch-up entry in the live category list (catch-up from the guide still works). */
    val showCatchUpCategory: Boolean = true,
    /** #188: the hold-key hint texts in the guides and category lists. */
    val showNavHints: Boolean = true,
    /** #203: the channel count beside each category name. */
    val showCategoryCounts: Boolean = true,
    /** #204: the recent-channel cards (and the line before them) in the full-screen info bar. */
    val showOverlayRecents: Boolean = true,
    /** The "Recently watched" category in the TV guide. */
    val showRecent: Boolean = true,
    /** Holding Up/Down in a category rail jumps to the top/bottom or the next playlist (#35); off = it scrolls row by row. */
    val railHoldJump: Boolean = true,
    /** #129: the hold jump is on Left/Right instead of Up/Down (only with [railHoldJump]). */
    val railHoldSides: Boolean = false,
    /** #124: the rail also shows genres (Sports, News, Kids…) gathering the playlist categories named for them. */
    val genreGroups: Boolean = false,
    /** The automatic guide: every channel sorted into genres by its name and guide, above the playlist's own categories. */
    val autoGuide: Boolean = false,
    /** Only this country's channels in it (as detectCountry); "" = all. */
    val autoGuideCountry: String = "",
    /** #133: OnlineSubs name: where movies and series look for subtitles online. */
    val onlineSubs: String = "OFF",
    /** #132: your categories from every playlist in use show in every playlist's guide (they can hold channels from several playlists). */
    val globalGroups: Boolean = false,
    /** #190: Favourites show only the playlist in use's own; off = every playlist in use's. */
    val favouritesPerPlaylist: Boolean = false,
    /** #92: Theme colour › Custom: "accent,background,text,accentText" as RRGGBB hex, each may be empty (= the theme's own). */
    val customColours: String = "",
    /** #118: the other playlists' sections in the live category list; off = only this playlist, and its header row picks another. */
    val railOtherPlaylists: Boolean = true,
    /** #116: how dates show beside the clock (was a month-first switch). */
    val dateFormat: DateFormat = DateFormat.DM,
    /** #116: 12-hour times as 11:20pm instead of 11.20pm. */
    val clock12Colon: Boolean = false,
    /** #136: the guide's playlist categories in A–Z order instead of the playlist's (or the hand-moved) order. */
    val categoriesAz: Boolean = false,
    /** Channel rows the Celestial/Liquid Glass guide shows: one of [guideRowChoices] for the header size. */
    val guideRows: Int = 5,
    /** Channel names and programme titles may wrap onto 2 lines in the guide grid. */
    val multiLineGuide: Boolean = false,
    /** Twice the guide's channel column, and the channel name beside the header logo (#20). */
    val channelWidth: ChannelWidth = ChannelWidth.MEDIUM,
    /** #57: ▶ before the playing channel's name in the guide. */
    val markPlaying: Boolean = false,
    /** #105 / #106: the playlist's name in the player overlay / the guide's header (off by default). */
    val playlistInPlayer: Boolean = false,
    val playlistInGuide: Boolean = false,
    /** #101: Celestial Glass / Liquid Glass keep the category list on the left of the guide (off by default). */
    val railDocked: Boolean = false,
    /** The menu (top bar or TV Friend's side menu) fades out until focus moves onto it, like an auto-hiding taskbar. */
    val autoHideMenu: Boolean = false,
    /** #146: moving onto a category in the list shows its channels in the guide straight away, without OK. */
    val railOpenOnFocus: Boolean = false,
    /** Series: the next episode starts when one ends (#71); the Next episode button counts down to it. */
    val autoplayNext: Boolean = true,
    /** Live pause (#79): minutes of the channel watched kept on disk; 0 = off. Default 30 min. */
    val timeshiftMinutes: Int = 30,
    /** Live rewind source: Automatic prefers provider catch-up on supported channels without duplicating a local buffer. */
    val liveRewindSource: LiveRewindSource = LiveRewindSource.AUTOMATIC,
    /** #131: where live pause keeps the channel: this box, the Recording USB drive or the Recording network share. */
    val shiftTo: com.matflixtv.app.recording.RecStorage = com.matflixtv.app.recording.RecStorage.INTERNAL,
    /** Multi-Watch as picture in picture (#81); off = tiles. */
    val multiPip: Boolean = false,
    /** #210: Multi-Watch tiles framed thinly around the picture; off = the bold frame round the whole tile. */
    val multiFrame: Boolean = false,
    /** Movies and series open in another video player app (#77). */
    val externalPlayer: Boolean = false,
    /** Movies and series start with subtitles in [subtitleLanguage] when the file has that language. */
    val subtitlesOn: Boolean = false,
    /** ISO 639-1 code; null = the TV's language. */
    val subtitleLanguage: String? = null,
    /** Folder backups are saved to (absolute path; needs all files access). Null = Downloads. Not backed up: per box. */
    val backupFolder: String? = null,
    val recordingOn: Boolean = false,
    /** #254: Record / Stop recording in the live player; off hides them only (recording and catch-up downloads stay). */
    val recordButtons: Boolean = true,
    val recordTo: com.matflixtv.app.recording.RecStorage = com.matflixtv.app.recording.RecStorage.INTERNAL,
    /** The chosen USB drive's recordings folder; null = the first drive found. Not backed up: per box. */
    val recordUsbPath: String? = null,
    val startEarlyMin: Int = 2,
    val endLateMin: Int = 5,
    val keepAwake: Boolean = true,
    val smbServer: String = "",
    val smbShare: String = "",
    val smbFolder: String = "",
    val smbUser: String = "",
    /** Stored encrypted (Secrets); never backed up. */
    val smbPassword: String = "",
    /** #133: the user's OpenSubtitles/SubDL API key. Encrypted, not backed up (like smbPassword). */
    val onlineSubsKey: String = "",
    /** Add-ons › TMDB: scores on the movie/series page, with the user's own key (encrypted, not backed up). */
    val tmdbOn: Boolean = false,
    val tmdbKey: String = "",
    /** Add-ons › IntroDB: optional Skip Intro / Skip Recap timestamps for series episodes (off by default). */
    val introDbEnabled: Boolean = false,
    /** Live full screen: Left/Right zaps (Left = previous) instead of Up/Down. */
    val zapLeftRight: Boolean = false,
    /** Arrow actions full screen (#21), as [encodeDpadKeys] writes them; "" = every arrow DEFAULT. */
    val dpadKeys: String = "",
    /** Customisable spare remote buttons, as [encodeRemoteButtons] writes them; "" = none assigned. */
    val remoteButtons: String = "",
    /** Whether 0–9 keys enter channel numbers; turning off allows assigning number keys as custom shortcuts (independent of [showChannelNumbers]). */
    val numberKeysForChannels: Boolean = true,
    /** Back in the live TV guide opens the playing channel full screen instead of going to the menu. */
    val backToFullScreen: Boolean = false,
    /** Back in a guide with a category rail opens the rail; Back there goes on to the menu (#31). Only while [backToFullScreen] is off. */
    val backToCategories: Boolean = false,
    /** Holding Back in the live TV guide does what a tap doesn't (full screen or the menu). */
    val holdBackOther: Boolean = true,
    /** #180: holding Back anywhere outside the guide and full screen opens the playing channel full screen. */
    val holdBackToPlaying: Boolean = false,
    /** Minutes without a key press in the live TV guide before the playing channel goes full screen; 0 = never. */
    val guideTimeoutMin: Int = 0,
    /** Seconds a long programme description waits at each end before it scrolls. */
    val descScrollSec: Int = 3,
    /** Sort by for Favourites (categories keep theirs in the database); null = not picked yet (see ChannelSort). */
    val favouritesSortBy: com.matflixtv.app.data.db.SortBy? = null,
    val showChannelNumbers: Boolean = false,
    /** 13:05 instead of 1.05pm. */
    val clock24h: Boolean = true,
    val playerClock: PlayerClock = PlayerClock.OFF,
    val liveSubtitlesOn: Boolean = false,
    val videoAspect: VideoAspect = VideoAspect.AUTO,
    /** Settings › Channels › Merge channels, and its Merge options (each playlist also has its own switch). */
    val mergeChannels: Boolean = false,
    val mergeAcross: Boolean = false,
    val mergeBy: MergeBy = MergeBy.RESOLUTION,
    val vodTwoRows: Boolean = false,
    val titleSize: TitleSize = TitleSize.LARGE,
    val vodTitleSize: TitleSize = TitleSize.LARGE,
    val epgTextSize: EpgTextSize = EpgTextSize.MEDIUM,
    val logoSize: LogoSize = LogoSize.MEDIUM,
    val guideDisplay: GuideChannelDisplay = GuideChannelDisplay.BOTH,
    val posterSource: PosterSource = PosterSource.PLAYLIST_ONLY,
    val vodSort: VodSort = VodSort.AZ,
    /** Parental controls (App behaviour); [parentalPin] and [parentalWord] are hashes (Pin.hash), never the PIN itself. */
    val parentalOn: Boolean = false,
    val parentalPin: String? = null,
    val parentalWord: String? = null,
    val ageLimit: com.matflixtv.app.data.parental.AgeLimit = com.matflixtv.app.data.parental.AgeLimit.A12,
    val unlockFor: com.matflixtv.app.data.parental.UnlockFor = com.matflixtv.app.data.parental.UnlockFor.APP,
    /** #141: programmes and films with no age rating need the PIN too. */
    val lockUnrated: Boolean = false,
    /** #142: opening Settings needs the PIN. */
    val lockSettings: Boolean = false,
    /** Playback › Catch-up: off hides every catch-up control, even on channels that have it. */
    val catchUpOn: Boolean = true,
    /** Channels › Automatically link catch-up sources: use equivalent same-playlist catch-up donor when native catch-up is unavailable. */
    val autoLinkCatchUp: Boolean = true,
    /** Movies & Series › Estimated seconds before episode end to show Play Next Episode when verified credits timestamps are unavailable. */
    val nextEpisodeThresholdSec: Int = 60,
    val headerSize: HeaderSize = HeaderSize.LARGE,
    val previewFade: Boolean = true,
    /** Other themes' [look]s by theme name, so a glass theme's colour/header/rows don't carry to another theme. */
    val themeLooks: Map<String, String> = emptyMap(),
    /** Open-source guide files (URLs) turned off in EPG sources: kept in the list, never imported or matched. */
    val guidesOff: Set<String> = emptySet(),
    /** Glass themes' top menu: tab order and hidden tabs by [com.matflixtv.app.ui.Tab] name, custom names by tab name (empty = defaults). */
    val topMenuOrder: List<String> = emptyList(),
    val topMenuNames: Map<String, String> = emptyMap(),
    val topMenuHidden: Set<String> = emptySet(),
    val topMenuStyle: TopMenuStyle = TopMenuStyle.ICON_NAME,
    val topMenuDim: TopMenuDim = TopMenuDim.LIGHT,
    val topMenuOpenOnHighlight: Boolean = false,
    /** Glass themes' Home: rows switched off, by [HOME_ROWS] key. */
    val homeHidden: Set<String> = emptySet(),
    /** User, 21 Dec: Settings › Home › Home Page off = no Home tab, the app opens on Live. */
    val homeOn: Boolean = true,
    /** Glass themes' Home: its rows' order by [HOME_ROWS] key; empty = [homeRowOrder]'s default. */
    val homeOrder: List<String> = emptyList(),
    /** New themes ([ThemeId.isNew]) highlighted once in the theme list: their NEW! badge is gone. By name. */
    val seenThemes: Set<String> = emptySet(),
    /** Settings › Playlists & servers › Update playlists every: each playlist is synced again once this old. */
    val playlistUpdateHours: Int = 24,
    /** Media servers › Update media servers every (was shared with playlists until 1.2; starts from the playlists' value). */
    val serverUpdateHours: Int = 24,
    /** Media servers › Update media servers on app start (off by default). */
    val mediaServerUpdateOnStart: Boolean = false,
    /** Media servers › Stremio › Allow direct add-on fallback using cached manifest URLs when the Stremio session expires. */
    val allowStremioAddonFallback: Boolean = true,
    /** SportsHub (#26): its tab after Recordings; nothing is fetched until the screen opens. */
    val sportsTab: Boolean = true,
    /** SportsHub › Spoiler-free (#90): scores, results and match events hidden. */
    val spoilerFree: Boolean = false,
    /** SportsHub › Game reminders (#96): a popup before a followed team's game; ESPN is then asked while the app is open. */
    val sportsReminders: Boolean = false,
    /** Playback › Match frame rate (#100): full screen asks the TV for a mode at the stream's rate (25 fps → 50 Hz). */
    val matchFrameRate: Boolean = false,
    /** Playback › OK opens full screen (#97): one OK on a channel goes full screen, no preview first. */
    val okFullScreen: Boolean = false,
    /** App behaviour › home screen (#67): the TV's Play Next row shows the last channel / movies and series part-way. */
    val homeLive: Boolean = true,
    val homeVod: Boolean = true,
    /** TV guide › Event channels: name as guide (off by default); and the channels set to it by hand ("providerId:remoteId"). */
    val nameGuideAuto: Boolean = false,
    val nameGuideChannels: Set<String> = emptySet(),
    /** Movies & Series › Show Movies & Series tabs (#95): off for live-TV-only use. */
    val vodTabs: Boolean = true,
    /** #134: Movies and Series' All is one poster grid of every shown category, in [vodSort] order, instead of a row per category. */
    val vodAllOneList: Boolean = false,
    /** #176: playlist ids in the user's order (Move up/down), comma-separated; the rest follow by name. Per box: not backed up (ids differ). */
    val playlistOrder: String = "",
    /** #201: a Recently added category (newest first, by the playlist's added date) after Continue watching. */
    val vodRecentlyAdded: Boolean = false,
    /** Movies & Series › Remove title prefixes: strips recognised provider/country/language prefixes for display only. */
    val removeVodTitlePrefixes: Boolean = false,
    /** Movies & Series › Merge IPTV & Stremio Search Results: combines matching IPTV and Stremio search titles into one card, prioritising MatflixTV. */
    val mergeIptvStremioSearch: Boolean = true,
    /** Movies & Series › Randomise playlist catalogues: displays IPTV playlist movies and series in session-seeded random order instead of alphabetically. */
    val randomisePlaylistCatalogues: Boolean = true,
    /** Movies & Series › Preferred playback quality: default quality highlighted in the playback quality selector and used for fallback. */
    val preferredPlaybackQuality: PreferredPlaybackQuality = PreferredPlaybackQuality.FULL_HD,
    /** Movies & Series: this week's trending titles on TMDB that the playlists have (needs a TMDB key). */
    val vodTrending: Boolean = true,
    /** Movies & Series: genre categories filled from TMDB (needs a TMDB key). */
    val vodAutoLibrary: Boolean = false,
    /** The automatic library's genres gather titles from every playlist in use; off = the active playlist only. */
    val vodAutoLibraryAll: Boolean = true,
    /** Sport keys (data.sports.Sport.key) Change sport cycles through. */
    val sports: Set<String> = com.matflixtv.app.data.sports.Sport.entries.map { it.key }.toSet(),
    /** The sport SportsHub shows. */
    val sportsSport: String = "soccer",
    /** Followed leagues ("soccer/eng.1") and favourite teams ("soccer:362:Aston Villa"). */
    val sportsLeagues: Set<String> = emptySet(),
    val sportsTeams: Set<String> = emptySet(),
    val sportsPreviewFade: Boolean = true,
    /** A favourite team's finished game stays in the favourites box (off: it moves to the league list). */
    val sportsTeamResults: Boolean = false,
    /** A SportsHub card in focus for a moment switches the preview to its game; off: only the card menu's Preview does. */
    val sportsFocusPreview: Boolean = true,
    /** #52 Audio sync, -1000..1000 ms in 50 ms steps; + = sound later. */
    val audioDelayMs: Int = 0,
    /** Audio sync per live channel, overriding [audioDelayMs]: see [parseChannelDelays]. */
    val channelAudioDelays: String = "",
    /** #53 Buffer before playing, seconds; 0 = default. */
    val bufferSeconds: Int = 0,
    /** #202: Right/Left (live pause bar) and FF/RW (movies, series) step, seconds; 0 = that place's own default. */
    val skipForwardS: Int = 0,
    val skipBackS: Int = 0,
    /** #202: FF/RW in live pause step by those amounts instead of scanning. */
    val mediaKeysSkip: Boolean = false,
    /** The custom category or Favourites [lastLiveChannelId] was played from (#63); null = its own category. */
    val lastLiveEntryKey: String? = null,
    /** Last TV Guide rail entry key selected per provider ID, persisted across app restarts. */
    val lastGuideCategories: Map<Long, String> = emptyMap(),
    /** Background updates' share of the box (user, 18 Dec): Low as before; High finishes sooner but playback may stutter. */
    val updateSpeed: UpdateSpeed = UpdateSpeed.LOW,
    /** #230: Left in the guide always opens the categories; holding it goes back in time on a catch-up channel. */
    val leftHoldCatchUp: Boolean = false,
    /** Guide: a fresh Up on the first channel goes to the last, Down on the last to the first. Off: Up there still reaches the top menu. */
    val wrapChannelList: Boolean = false,
    /** A reminder nobody answered switches to its channel when the programme starts. */
    val reminderSwitch: Boolean = false,
) {
    /** The theme has a Home page and it's on. */
    val homePage get() = theme.hasHome && homeOn
    /** The per-theme appearance: colour, mode, guide rows, header size, preview fade. */
    fun look() = listOf(themeColour.name, themeDark, guideRows, headerSize.name, previewFade).joinToString(";")

    /** Switch theme: stash this theme's look, bring back [t]'s (defaults the first time). */
    fun withTheme(t: ThemeId): AppSettings {
        if (t == theme) return this
        val looks = themeLooks + (theme.name to look())
        val v = looks[t.name]?.split(';').orEmpty()
        val d = AppSettings()
        return copy(theme = t, themeLooks = looks - t.name,
            themeColour = ThemeColour.entries.find { it.name == v.getOrNull(0) } ?: d.themeColour,
            themeDark = v.getOrNull(1)?.toBooleanStrictOrNull() ?: d.themeDark,
            guideRows = v.getOrNull(2)?.toIntOrNull() ?: d.guideRows,
            headerSize = HeaderSize.entries.find { it.name == v.getOrNull(3) } ?: d.headerSize,
            previewFade = v.getOrNull(4)?.toBooleanStrictOrNull() ?: d.previewFade,
        ).clamped()
    }

    /** Header size change: Channels in guide follows, so the guide keeps about the same row height. */
    fun withHeader(h: HeaderSize): AppSettings {
        val liquid = theme == ThemeId.LIQUID_GLASS
        val n = Math.round(guideRows / headerRowFactor(headerSize, liquid) * headerRowFactor(h, liquid))
        val choices = guideRowChoices(h, liquid)
        return copy(headerSize = h, guideRows = n.coerceIn(choices.first(), choices.last()))
    }

    /** Appearance › Reset: every Appearance setting (all themes' looks too) back to its default. */
    fun resetAppearance() = AppSettings().let { d ->
        copy(theme = d.theme, themeColour = d.themeColour, themeDark = d.themeDark, guideRows = d.guideRows, headerSize = d.headerSize,
            previewFade = d.previewFade, themeLooks = emptyMap(), multiLineGuide = d.multiLineGuide, channelWidth = d.channelWidth, markPlaying = d.markPlaying, playlistInPlayer = d.playlistInPlayer, playlistInGuide = d.playlistInGuide, railDocked = d.railDocked, autoHideMenu = d.autoHideMenu, showDateTime = d.showDateTime,
            showDate = d.showDate, clock24h = d.clock24h, playerClock = d.playerClock, epgTextSize = d.epgTextSize, logoSize = d.logoSize, guideDisplay = d.guideDisplay, posterSource = d.posterSource, customColours = d.customColours, clock12Colon = d.clock12Colon, dateFormat = d.dateFormat,
            topMenuOrder = d.topMenuOrder, topMenuNames = d.topMenuNames, topMenuHidden = d.topMenuHidden, topMenuStyle = d.topMenuStyle, topMenuDim = d.topMenuDim, topMenuOpenOnHighlight = d.topMenuOpenOnHighlight, homeHidden = d.homeHidden, homeOrder = d.homeOrder)
    }

    fun clamped() = copy(
        epgUpdateIntervalHours = epgUpdateIntervalHours.takeIf { it in EPG_INTERVALS } ?: 12,
        playlistUpdateHours = playlistUpdateHours.takeIf { it in EPG_INTERVALS } ?: 24,
        serverUpdateHours = serverUpdateHours.takeIf { it in EPG_INTERVALS } ?: 24,
        epgDaysToKeep = epgDaysToKeep.coerceIn(1, 14),
        epgPastDays = epgPastDays.coerceIn(0, 7),
        startEarlyMin = startEarlyMin.takeIf { it in START_EARLY } ?: 2,
        endLateMin = endLateMin.takeIf { it in END_LATE } ?: 5,
        guideRows = guideRows.coerceIn(GUIDE_ROWS.first(), 15),
        nextEpisodeThresholdSec = when {
            nextEpisodeThresholdSec <= NEXT_EPISODE_THRESHOLDS.first() -> NEXT_EPISODE_THRESHOLDS.first()
            nextEpisodeThresholdSec >= NEXT_EPISODE_THRESHOLDS.last() -> NEXT_EPISODE_THRESHOLDS.last()
            nextEpisodeThresholdSec in NEXT_EPISODE_THRESHOLDS -> nextEpisodeThresholdSec
            else -> NEXT_EPISODE_THRESHOLDS.minBy { kotlin.math.abs(it - nextEpisodeThresholdSec) }
        },
    )
}

/** Supported estimated end-of-episode thresholds (in seconds) when verified credits timestamps are unavailable. */
val NEXT_EPISODE_THRESHOLDS = listOf(30, 45, 60, 90, 120)

/** Channels in guide choices with the Large header. */
val GUIDE_ROWS = listOf(5, 6, 7, 8, 9)

/**
 * How many more rows a header size fits than Large, on a 540dp-tall TV (1080p): the grid starts [shift] higher
 * (LiveGuideScreen: grid top 306dp Glass / 334dp Liquid, 12dp foot).
 */
fun headerRowFactor(h: HeaderSize, liquid: Boolean): Float {
    val area = 540f - (if (liquid) 334f else 306f) - 12f
    return (area + headerShiftDp(h)) / area
}

fun headerShiftDp(h: HeaderSize) = when (h) { HeaderSize.LARGE -> 0f; HeaderSize.MEDIUM -> 70f; HeaderSize.SMALL -> 130f }

/** Large's 5–9 rows, scaled to the header size (e.g. Small in Celestial Glass: 8–14). */
fun guideRowChoices(h: HeaderSize, liquid: Boolean): List<Int> =
    headerRowFactor(h, liquid).let { f -> (Math.round(GUIDE_ROWS.first() * f)..Math.round(GUIDE_ROWS.last() * f)).toList() }

/** The Subtitle language choices besides "TV language" (ISO 639-1); shown sorted by display name. */
val SUBTITLE_LANGUAGES = listOf("ar", "bg", "cs", "da", "de", "el", "en", "es", "et", "fa", "fi", "fr", "he", "hi", "hr",
    "hu", "id", "it", "ja", "ko", "nl", "no", "pl", "pt", "ro", "ru", "sk", "sv", "th", "tr")

/** Appearance › Date format: [pattern] for java.time, [code] shown in the list before today's date as an example. */
enum class DateFormat(val pattern: String, val code: String) {
    DM("d/M", "dd/mm"), MD("M/d", "mm/dd"), DMY("dd/MM/yy", "dd/mm/yy"), MDY("MM/dd/yy", "mm/dd/yy"),
    D_MON("d MMM", "dd mmm"), MON_D("MMM d", "mmm dd"), D_MON_Y("d MMM yyyy", "dd mmm yyyy"), ISO("yyyy-MM-dd", "yyyy-mm-dd"),
    FULL("EEEE d MMMM yyyy", "dddd dd mmmm yyyy");
    /** For backups read by older versions, which only knew month-first or not. */
    val monthFirst get() = this == MD || this == MDY || this == MON_D
}
