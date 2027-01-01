package com.matflixtv.app.data.backup

import com.matflixtv.app.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.DateFormat
import com.matflixtv.app.data.settings.AudioDecoder
import com.matflixtv.app.data.settings.GuideKind
import com.matflixtv.app.data.settings.HeaderSize
import com.matflixtv.app.data.settings.LogoKind
import com.matflixtv.app.data.settings.PlayerClock
import com.matflixtv.app.data.settings.ThemeColour
import com.matflixtv.app.data.settings.themeIdOf
import com.matflixtv.app.data.settings.withUserGuides

const val BACKUP_VERSION = 1

class BackupException(message: String, @androidx.annotation.StringRes val resId: Int? = null) : Exception(message) {
    /** The message in the app's language where it has a resource, else the English text. */
    fun localized(context: android.content.Context): String = resId?.let { context.getString(it) } ?: message.orEmpty()
}

/** Backup file (spec §7). Never holds a username or password; enums are stored by name so unknown ones read as defaults. */
@Serializable
data class Backup(val version: Int = BACKUP_VERSION, val playlists: List<BPlaylist>, val settings: BSettings)

@Serializable
data class BPlaylist(
    val name: String,
    val type: String,
    val url: String,
    val userAgent: String?,
    val streamFormat: String,
    val nameStrip: String,
    val epgSources: List<BEpgSource>,
    val categories: List<BCategory>,
    val groups: List<BGroup>,
    val favourites: List<BFavourite>,
    val categoryStrip: String = "",
    /** Where movies and episodes were left (older backups have none). */
    val progress: List<BProgress> = emptyList(),
    /** The user's channel order within live categories (older backups have none). */
    val channelOrder: List<BChannelOrder> = emptyList(),
    /** Kinds the playlist doesn't load (older backups: all loaded). */
    val contentOff: String = "",
    /** "Use this playlist" (older backups: on). */
    val enabled: Boolean = true,
    /** Channel numbers the user changed (older backups have none). */
    val channelNumbers: List<BChannelNumber> = emptyList(),
    /** Channels with Parental Lock on, by remote id (older backups have none). */
    val lockedChannels: List<String> = emptyList(),
    /** Channels hidden one by one, by remote id (older backups have none; a sync follower kept showing them, #22). */
    val hiddenChannels: List<String> = emptyList(),
    /** Renamed channels and channels with their own guide offset (older backups have none). */
    val channelEdits: List<BChannelEdit> = emptyList(),
    /** Channels merged by hand (older backups have none). */
    val merges: List<BMerge> = emptyList(),
    /** Merge channels for this playlist (older backups: on). */
    val mergeOn: Boolean = true,
    /** #149: catch-up offset in minutes (older backups: 0). */
    val catchUpOffsetMinutes: Int = 0,
    /** Guides picked or removed by hand per channel (older backups have none). */
    val guideLinks: List<BGuideLink> = emptyList(),
    /** Optional login details included only when the user explicitly opts in during a manual backup. */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val username: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val password: String? = null,
)

@Serializable
data class BChannelEdit(val channel: String, val name: String? = null, val offsetMinutes: Int? = null,
                        /** A logo picked by its web address (a file on this box can't travel; older backups have none, #62). */
                        val logo: String? = null)

/**
 * "Use guide from…" / "Remove guide" on a channel (#62): [source] = the guide's address, or "own:N" for the playlist's
 * own guide N (its address carries the login); [xmltvId] "" = no guide.
 */
@Serializable
data class BGuideLink(val channel: String, val source: String, val xmltvId: String)

/** [member] plays through [head]; both remote ids. */
@Serializable
data class BMerge(val member: String, val head: String)

@Serializable
data class BChannelNumber(val channel: String, val number: Int)

/** [url] null = the playlist's own guide, whose URL carries the login: restored from the new login. */
@Serializable
data class BEpgSource(val url: String?, val name: String?, val priority: Int, val offsetMinutes: Int)

@Serializable
data class BCategory(val kind: String, val remoteId: String, val hidden: Boolean, val sortOrder: Int, val pinned: Boolean, val sortBy: String? = null, val parentalLock: Boolean = false, val customName: String? = null)

/** [channels] are channel remoteIds in group order. */
@Serializable
data class BGroup(val name: String, val sortOrder: Int, val channels: List<String>, val placement: String = "NORMAL", val sortBy: String? = null)

@Serializable
data class BFavourite(val kind: String, val remoteId: String)

/** [category] is a LIVE category remoteId; [channels] are the placed channels' remoteIds in order. */
@Serializable
data class BChannelOrder(val category: String, val channels: List<String>)

/** [remoteId] of the movie or series; [episode] the episode's remoteId ("" for a movie). */
@Serializable
data class BProgress(val kind: String, val remoteId: String, val episode: String, val positionMs: Long, val durationMs: Long,
                     val updatedAt: Long, val completed: Boolean)

/** One for every default below: an AppSettings() in each made [BSettings] so big that R8 never finished the release build. */
private val DEFAULTS = AppSettings()

/** [AppSettings] minus lastLiveChannelId (a row id, meaningless after restore). */
@Serializable
data class BSettings(
    val theme: String = DEFAULTS.theme.name,
    val themeColour: String = DEFAULTS.themeColour.name,
    val autoplayOnScroll: Boolean = DEFAULTS.autoplayOnScroll,
    val audioDecoder: String = DEFAULTS.audioDecoder.name,
    val lastChannelOnStart: Boolean? = null,
    val confirmExit: Boolean = DEFAULTS.confirmExit,
    val startOnBoot: Boolean = DEFAULTS.startOnBoot,
    val epgUpdateIntervalHours: Int = DEFAULTS.epgUpdateIntervalHours,
    val epgUpdateOnStart: Boolean = DEFAULTS.epgUpdateOnStart,
    val epgUpdateOnPlaylistChange: Boolean = DEFAULTS.epgUpdateOnPlaylistChange,
    val epgDaysToKeep: Int = DEFAULTS.epgDaysToKeep,
    val epgPastDays: Int = DEFAULTS.epgPastDays,
    val matchTvLanguage: Boolean = DEFAULTS.matchTvLanguage,
    val logoOrder: List<String> = DEFAULTS.logoOrder.map { it.name },
    val guideOrder: List<String> = DEFAULTS.guideOrder.map { it.name },
    val borrowSiblingGuide: Boolean = DEFAULTS.borrowSiblingGuide,
    val hideHeaderChannels: Boolean = DEFAULTS.hideHeaderChannels,
    val showDateTime: Boolean = DEFAULTS.showDateTime,
    val showPing: Boolean = DEFAULTS.showPing,
    val subtitlesOn: Boolean = DEFAULTS.subtitlesOn,
    val subtitleLanguage: String? = DEFAULTS.subtitleLanguage,
    val recordingOn: Boolean = DEFAULTS.recordingOn,
    val recordButtons: Boolean = DEFAULTS.recordButtons,
    val recordTo: String = DEFAULTS.recordTo.name,
    val shiftTo: String = DEFAULTS.shiftTo.name,
    val startEarlyMin: Int = DEFAULTS.startEarlyMin,
    val endLateMin: Int = DEFAULTS.endLateMin,
    val keepAwake: Boolean = DEFAULTS.keepAwake,
    val smbServer: String = "",
    val smbShare: String = "",
    val smbFolder: String = "",
    val smbUser: String = "",
    val playlistUpdateHours: Int = DEFAULTS.playlistUpdateHours,
    val serverUpdateHours: Int? = null, // null: a backup from before 1.2, when both shared playlistUpdateHours
    val mediaServerUpdateOnStart: Boolean = DEFAULTS.mediaServerUpdateOnStart,
    val sportsTab: Boolean = DEFAULTS.sportsTab,
    val vodTabs: Boolean = DEFAULTS.vodTabs,
    val vodAllOneList: Boolean = DEFAULTS.vodAllOneList,
    val vodRecentlyAdded: Boolean = DEFAULTS.vodRecentlyAdded,
    val removeVodTitlePrefixes: Boolean = DEFAULTS.removeVodTitlePrefixes,
    val mergeIptvStremioSearch: Boolean = DEFAULTS.mergeIptvStremioSearch,
    val randomisePlaylistCatalogues: Boolean = DEFAULTS.randomisePlaylistCatalogues,
    val preferredPlaybackQuality: String = DEFAULTS.preferredPlaybackQuality.name,
    val vodTrending: Boolean = DEFAULTS.vodTrending,
    val vodAutoLibrary: Boolean = DEFAULTS.vodAutoLibrary,
    val vodAutoLibraryAll: Boolean = DEFAULTS.vodAutoLibraryAll,
    val spoilerFree: Boolean = DEFAULTS.spoilerFree,
    val okFullScreen: Boolean = DEFAULTS.okFullScreen,
    val sportsReminders: Boolean = DEFAULTS.sportsReminders,
    val matchFrameRate: Boolean = DEFAULTS.matchFrameRate,
    val skipForwardS: Int = DEFAULTS.skipForwardS,
    val skipBackS: Int = DEFAULTS.skipBackS,
    val mediaKeysSkip: Boolean = DEFAULTS.mediaKeysSkip,
    val homeLive: Boolean = DEFAULTS.homeLive,
    val homeVod: Boolean = DEFAULTS.homeVod,
    val nameGuideAuto: Boolean = DEFAULTS.nameGuideAuto,
    val sports: List<String> = DEFAULTS.sports.toList(),
    val sportsSport: String = DEFAULTS.sportsSport,
    val sportsLeagues: List<String> = emptyList(),
    val sportsTeams: List<String> = emptyList(),
    val sportsPreviewFade: Boolean = DEFAULTS.sportsPreviewFade,
    val sportsTeamResults: Boolean = DEFAULTS.sportsTeamResults,
    val sportsFocusPreview: Boolean = DEFAULTS.sportsFocusPreview,
    val guideRows: Int = DEFAULTS.guideRows,
    val multiLineGuide: Boolean = DEFAULTS.multiLineGuide,
    val zapLeftRight: Boolean = DEFAULTS.zapLeftRight,
    val dpadKeys: String = DEFAULTS.dpadKeys,
    val remoteButtons: String = DEFAULTS.remoteButtons,
    val numberKeysForChannels: Boolean = DEFAULTS.numberKeysForChannels,
    val backToFullScreen: Boolean = DEFAULTS.backToFullScreen,
    val backToCategories: Boolean = DEFAULTS.backToCategories,
    val showChannelNumbers: Boolean = DEFAULTS.showChannelNumbers,
    val clock24h: Boolean = DEFAULTS.clock24h,
    /** Before Live TV only / Universal (true = Universal); read only when [playerClockMode] is absent. */
    val playerClock: Boolean = false,
    val playerClockMode: String? = null,
    val showDate: Boolean = DEFAULTS.showDate,
    val themeLooks: Map<String, String> = emptyMap(),
    val guidesOff: List<String> = emptyList(),
    val topMenuOrder: List<String> = emptyList(),
    val topMenuNames: Map<String, String> = emptyMap(),
    val topMenuHidden: List<String> = emptyList(),
    val topMenuStyle: String? = null,
    val topMenuDim: String? = null,
    val topMenuOpenOnHighlight: Boolean = DEFAULTS.topMenuOpenOnHighlight,
    val homeHidden: List<String> = emptyList(),
    val homeOn: Boolean = true,
    val homeOrder: List<String> = emptyList(),
    val logoCountries: List<String>? = null,
    val liveSubtitlesOn: Boolean = DEFAULTS.liveSubtitlesOn,
    val videoAspect: String? = null,
    val vodTwoRows: Boolean = DEFAULTS.vodTwoRows,
    val titleSize: String? = null,
    val logoSize: String? = null,
    val vodTitleSize: String? = null,
    val epgTextSize: String? = null,
    val guideLogos: Boolean = false, // old backups only
    val guideDisplay: String? = null,
    val vodSort: String? = null,
    /** Parental controls: the PIN and backup word as hashes only; sync passes them on to followers. */
    val parentalOn: Boolean = false,
    val parentalPin: String? = null,
    val parentalWord: String? = null,
    val ageLimit: String? = null,
    val unlockFor: String? = null,
    val lockUnrated: Boolean = false,
    val lockSettings: Boolean = false,
    val catchUpOn: Boolean = DEFAULTS.catchUpOn,
    val holdBackOther: Boolean = DEFAULTS.holdBackOther,
    val holdBackToPlaying: Boolean = DEFAULTS.holdBackToPlaying,
    val guideTimeoutMin: Int = DEFAULTS.guideTimeoutMin,
    val descScrollSec: Int = DEFAULTS.descScrollSec,
    val favouritesSortBy: String? = null,
    val showRecent: Boolean = DEFAULTS.showRecent,
    val showLiveBadge: Boolean = DEFAULTS.showLiveBadge,
    val showCatchUpCategory: Boolean = DEFAULTS.showCatchUpCategory,
    val showNavHints: Boolean = DEFAULTS.showNavHints,
    val showCategoryCounts: Boolean = DEFAULTS.showCategoryCounts,
    val showOverlayRecents: Boolean = DEFAULTS.showOverlayRecents,
    val railHoldJump: Boolean = DEFAULTS.railHoldJump,
    val railHoldSides: Boolean = DEFAULTS.railHoldSides,
    val genreGroups: Boolean = DEFAULTS.genreGroups,
    val autoGuide: Boolean = DEFAULTS.autoGuide, val autoGuideCountry: String = DEFAULTS.autoGuideCountry,
    val onlineSubs: String = DEFAULTS.onlineSubs,
    val globalGroups: Boolean = DEFAULTS.globalGroups,
    val favouritesPerPlaylist: Boolean = DEFAULTS.favouritesPerPlaylist,
    val customColours: String = DEFAULTS.customColours,
    val railOtherPlaylists: Boolean = DEFAULTS.railOtherPlaylists,
    val autoHideMenu: Boolean = DEFAULTS.autoHideMenu,
    val railOpenOnFocus: Boolean = DEFAULTS.railOpenOnFocus,
    val dateMonthFirst: Boolean = false, // older versions read this; Date format is in [dateFormat]
    val dateFormat: String? = null,
    val clock12Colon: Boolean = DEFAULTS.clock12Colon,
    val categoriesAz: Boolean = DEFAULTS.categoriesAz,
    val wideGuideNames: Boolean = false, // before #223; still written for older versions
    val channelWidth: String? = null,
    val markPlaying: Boolean = DEFAULTS.markPlaying,
    val playlistInPlayer: Boolean = DEFAULTS.playlistInPlayer,
    val playlistInGuide: Boolean = DEFAULTS.playlistInGuide,
    val railDocked: Boolean = DEFAULTS.railDocked,
    val multiPip: Boolean = DEFAULTS.multiPip,
    val multiFrame: Boolean = DEFAULTS.multiFrame,
    val autoplayNext: Boolean = DEFAULTS.autoplayNext,
    val externalPlayer: Boolean = DEFAULTS.externalPlayer,
    val headerSize: String = DEFAULTS.headerSize.name,
    val previewFade: Boolean = DEFAULTS.previewFade,
    val themeDark: Boolean = DEFAULTS.themeDark,
    /** The guide order with "Your EPG sources"; absent in older backups, whose [guideOrder] then gets it added. */
    val guideKinds: List<String>? = null,
    // Absent in older backups. Merging changes which channels a list shows, so a follower without them didn't match (#22).
    val removeNameSymbols: Boolean = DEFAULTS.removeNameSymbols,
    val capitaliseNames: Boolean = DEFAULTS.capitaliseNames,
    val mergeChannels: Boolean = DEFAULTS.mergeChannels,
    val mergeAcross: Boolean = DEFAULTS.mergeAcross,
    val mergeBy: String = DEFAULTS.mergeBy.name,
    val updateSpeed: String = DEFAULTS.updateSpeed.name,
    val leftHoldCatchUp: Boolean = DEFAULTS.leftHoldCatchUp,
    val wrapChannelList: Boolean = DEFAULTS.wrapChannelList,
    val reminderSwitch: Boolean = DEFAULTS.reminderSwitch,
    val lastChannelOnStartMode: String? = null,
    val posterSource: String? = null,
    val liveRewindSource: String? = null,
    // Matflix-specific settings preserved across backups and LAN sync:
    val allowStremioAddonFallback: Boolean = DEFAULTS.allowStremioAddonFallback,
    val autoLinkCatchUp: Boolean = DEFAULTS.autoLinkCatchUp,
    val nextEpisodeThresholdSec: Int = DEFAULTS.nextEpisodeThresholdSec,
    val timeshiftMinutes: Int = DEFAULTS.timeshiftMinutes,
    val audioDelayMs: Int = DEFAULTS.audioDelayMs,
    val channelAudioDelays: String = DEFAULTS.channelAudioDelays,
    val bufferSeconds: Int = DEFAULTS.bufferSeconds,
    val tmdbOn: Boolean = DEFAULTS.tmdbOn,
    val introDbEnabled: Boolean = DEFAULTS.introDbEnabled,
    /**
     * Exact JSON keys present inside the "settings" object when decoded via [decodeBackup] or [decodeSnapshot].
     * Null for in-memory [BSettings] instances (all fields treated as explicitly provided).
     * Allows older backups/sync payloads that omit newer Matflix fields to preserve the current device's values
     * without ever confusing an absent field with an explicitly stored false/0/empty/default value.
     */
    @kotlinx.serialization.Transient
    val presentKeys: Set<String>? = null,
) {
    /** Compatibility overload for callers without an existing [AppSettings] snapshot. */
    fun toAppSettings(lastLiveChannelId: Long?): AppSettings =
        toAppSettings(AppSettings(lastLiveChannelId = lastLiveChannelId))

    /**
     * Applies only keys present in [presentKeys] (or all keys when [presentKeys] is null) onto [current],
     * preserving existing device settings for any fields absent from older backup/sync JSON while always
     * applying explicitly present values (including false, 0, empty strings/lists, or defaults).
     */
    fun toAppSettings(current: AppSettings): AppSettings {
        val d = AppSettings()
        fun has(vararg keys: String): Boolean = presentKeys == null || keys.any { it in presentKeys }
        fun <T> pick(key: String, value: T, fallback: T): T = if (has(key)) value else fallback
        return current.copy(
            theme = if (has("theme")) themeIdOf(theme) else current.theme,
            themeColour = if (has("themeColour")) ThemeColour.entries.find { it.name == themeColour } ?: d.themeColour else current.themeColour,
            autoplayOnScroll = pick("autoplayOnScroll", autoplayOnScroll, current.autoplayOnScroll),
            audioDecoder = if (has("audioDecoder")) AudioDecoder.entries.find { it.name == audioDecoder } ?: d.audioDecoder else current.audioDecoder,
            lastChannelOnStart = when {
                has("lastChannelOnStartMode") -> com.matflixtv.app.data.settings.LastChannelOnStart.entries.find { it.name == lastChannelOnStartMode }
                    ?: lastChannelOnStart?.let { if (it) com.matflixtv.app.data.settings.LastChannelOnStart.FULL_SCREEN else com.matflixtv.app.data.settings.LastChannelOnStart.OFF }
                    ?: current.lastChannelOnStart
                has("lastChannelOnStart") -> lastChannelOnStart?.let {
                    if (it) com.matflixtv.app.data.settings.LastChannelOnStart.FULL_SCREEN else com.matflixtv.app.data.settings.LastChannelOnStart.OFF
                } ?: current.lastChannelOnStart
                else -> current.lastChannelOnStart
            },
            confirmExit = pick("confirmExit", confirmExit, current.confirmExit),
            zapLeftRight = pick("zapLeftRight", zapLeftRight, current.zapLeftRight),
            dpadKeys = pick("dpadKeys", dpadKeys, current.dpadKeys),
            remoteButtons = pick("remoteButtons", remoteButtons, current.remoteButtons),
            numberKeysForChannels = pick("numberKeysForChannels", numberKeysForChannels, current.numberKeysForChannels),
            backToFullScreen = pick("backToFullScreen", backToFullScreen, current.backToFullScreen),
            backToCategories = pick("backToCategories", backToCategories, current.backToCategories),
            showChannelNumbers = pick("showChannelNumbers", showChannelNumbers, current.showChannelNumbers),
            clock24h = pick("clock24h", clock24h, current.clock24h),
            playerClock = when {
                has("playerClockMode") -> PlayerClock.entries.find { it.name == playerClockMode }
                    ?: if (has("playerClock") && playerClock) PlayerClock.ALL else PlayerClock.OFF
                has("playerClock") -> if (playerClock) PlayerClock.ALL else PlayerClock.OFF
                else -> current.playerClock
            },
            showDate = pick("showDate", showDate, current.showDate),
            themeLooks = pick("themeLooks", themeLooks, current.themeLooks),
            guidesOff = if (has("guidesOff")) guidesOff.toSet() else current.guidesOff,
            topMenuOrder = pick("topMenuOrder", topMenuOrder, current.topMenuOrder),
            topMenuNames = pick("topMenuNames", topMenuNames, current.topMenuNames),
            topMenuHidden = if (has("topMenuHidden")) topMenuHidden.toSet() else current.topMenuHidden,
            topMenuStyle = if (has("topMenuStyle")) com.matflixtv.app.data.settings.TopMenuStyle.entries.find { it.name == topMenuStyle } ?: d.topMenuStyle else current.topMenuStyle,
            topMenuDim = if (has("topMenuDim")) com.matflixtv.app.data.settings.TopMenuDim.entries.find { it.name == topMenuDim } ?: d.topMenuDim else current.topMenuDim,
            topMenuOpenOnHighlight = pick("topMenuOpenOnHighlight", topMenuOpenOnHighlight, current.topMenuOpenOnHighlight),
            homeHidden = if (has("homeHidden")) homeHidden.toSet() else current.homeHidden,
            homeOn = pick("homeOn", homeOn, current.homeOn),
            homeOrder = pick("homeOrder", homeOrder, current.homeOrder),
            logoCountries = if (has("logoCountries")) logoCountries?.toSet() else current.logoCountries,
            liveSubtitlesOn = pick("liveSubtitlesOn", liveSubtitlesOn, current.liveSubtitlesOn),
            showRecent = pick("showRecent", showRecent, current.showRecent),
            showOverlayRecents = pick("showOverlayRecents", showOverlayRecents, current.showOverlayRecents),
            showLiveBadge = pick("showLiveBadge", showLiveBadge, current.showLiveBadge),
            showCatchUpCategory = pick("showCatchUpCategory", showCatchUpCategory, current.showCatchUpCategory),
            showNavHints = pick("showNavHints", showNavHints, current.showNavHints),
            showCategoryCounts = pick("showCategoryCounts", showCategoryCounts, current.showCategoryCounts),
            railHoldJump = pick("railHoldJump", railHoldJump, current.railHoldJump),
            railHoldSides = pick("railHoldSides", railHoldSides, current.railHoldSides),
            genreGroups = pick("genreGroups", genreGroups, current.genreGroups),
            autoGuide = pick("autoGuide", autoGuide, current.autoGuide),
            autoGuideCountry = pick("autoGuideCountry", autoGuideCountry, current.autoGuideCountry),
            onlineSubs = pick("onlineSubs", onlineSubs, current.onlineSubs),
            globalGroups = pick("globalGroups", globalGroups, current.globalGroups),
            favouritesPerPlaylist = pick("favouritesPerPlaylist", favouritesPerPlaylist, current.favouritesPerPlaylist),
            customColours = pick("customColours", customColours, current.customColours),
            railOtherPlaylists = pick("railOtherPlaylists", railOtherPlaylists, current.railOtherPlaylists),
            autoHideMenu = pick("autoHideMenu", autoHideMenu, current.autoHideMenu),
            railOpenOnFocus = pick("railOpenOnFocus", railOpenOnFocus, current.railOpenOnFocus),
            dateFormat = when {
                has("dateFormat") -> dateFormat?.let { n -> DateFormat.entries.find { it.name == n } }
                    ?: if (has("dateMonthFirst") && dateMonthFirst) DateFormat.MD else DateFormat.DM
                has("dateMonthFirst") -> if (dateMonthFirst) DateFormat.MD else DateFormat.DM
                else -> current.dateFormat
            },
            clock12Colon = pick("clock12Colon", clock12Colon, current.clock12Colon),
            categoriesAz = pick("categoriesAz", categoriesAz, current.categoriesAz),
            channelWidth = when {
                has("channelWidth") -> com.matflixtv.app.data.settings.ChannelWidth.entries.find { it.name == channelWidth }
                    ?: if (has("wideGuideNames") && wideGuideNames) com.matflixtv.app.data.settings.ChannelWidth.XLARGE else d.channelWidth
                has("wideGuideNames") -> if (wideGuideNames) com.matflixtv.app.data.settings.ChannelWidth.XLARGE else d.channelWidth
                else -> current.channelWidth
            },
            markPlaying = pick("markPlaying", markPlaying, current.markPlaying),
            playlistInPlayer = pick("playlistInPlayer", playlistInPlayer, current.playlistInPlayer),
            playlistInGuide = pick("playlistInGuide", playlistInGuide, current.playlistInGuide),
            railDocked = pick("railDocked", railDocked, current.railDocked),
            multiPip = pick("multiPip", multiPip, current.multiPip),
            multiFrame = pick("multiFrame", multiFrame, current.multiFrame),
            autoplayNext = pick("autoplayNext", autoplayNext, current.autoplayNext),
            externalPlayer = pick("externalPlayer", externalPlayer, current.externalPlayer),
            videoAspect = if (has("videoAspect")) com.matflixtv.app.data.settings.VideoAspect.entries.find { it.name == videoAspect } ?: com.matflixtv.app.data.settings.VideoAspect.AUTO else current.videoAspect,
            vodTwoRows = pick("vodTwoRows", vodTwoRows, current.vodTwoRows),
            logoSize = if (has("logoSize")) com.matflixtv.app.data.settings.LogoSize.entries.find { it.name == logoSize } ?: com.matflixtv.app.data.settings.LogoSize.MEDIUM else current.logoSize,
            titleSize = if (has("titleSize")) com.matflixtv.app.data.settings.TitleSize.entries.find { it.name == titleSize } ?: com.matflixtv.app.data.settings.TitleSize.LARGE else current.titleSize,
            vodTitleSize = if (has("vodTitleSize")) com.matflixtv.app.data.settings.TitleSize.entries.find { it.name == vodTitleSize } ?: com.matflixtv.app.data.settings.TitleSize.LARGE else current.vodTitleSize,
            epgTextSize = if (has("epgTextSize")) com.matflixtv.app.data.settings.EpgTextSize.entries.find { it.name == epgTextSize } ?: com.matflixtv.app.data.settings.EpgTextSize.MEDIUM else current.epgTextSize,
            guideDisplay = when {
                has("guideDisplay") -> com.matflixtv.app.data.settings.GuideChannelDisplay.entries.find { it.name == guideDisplay }
                    ?: if (has("guideLogos") && guideLogos) com.matflixtv.app.data.settings.GuideChannelDisplay.LOGO else d.guideDisplay
                has("guideLogos") -> if (guideLogos) com.matflixtv.app.data.settings.GuideChannelDisplay.LOGO else d.guideDisplay
                else -> current.guideDisplay
            },
            posterSource = if (has("posterSource")) com.matflixtv.app.data.settings.PosterSource.entries.find { it.name == posterSource } ?: current.posterSource else current.posterSource,
            vodSort = if (has("vodSort")) com.matflixtv.app.data.settings.VodSort.entries.find { it.name == vodSort } ?: com.matflixtv.app.data.settings.VodSort.PLAYLIST else current.vodSort,
            parentalOn = if (has("parentalOn", "parentalPin")) {
                val resolvedPin = if (has("parentalPin")) parentalPin else current.parentalPin
                (if (has("parentalOn")) parentalOn else current.parentalOn) && resolvedPin != null
            } else current.parentalOn,
            parentalPin = pick("parentalPin", parentalPin, current.parentalPin),
            parentalWord = pick("parentalWord", parentalWord, current.parentalWord),
            ageLimit = if (has("ageLimit")) com.matflixtv.app.data.parental.AgeLimit.entries.find { it.name == ageLimit } ?: com.matflixtv.app.data.parental.AgeLimit.A12 else current.ageLimit,
            unlockFor = if (has("unlockFor")) com.matflixtv.app.data.parental.UnlockFor.entries.find { it.name == unlockFor } ?: com.matflixtv.app.data.parental.UnlockFor.APP else current.unlockFor,
            lockUnrated = pick("lockUnrated", lockUnrated, current.lockUnrated),
            lockSettings = pick("lockSettings", lockSettings, current.lockSettings),
            catchUpOn = pick("catchUpOn", catchUpOn, current.catchUpOn),
            holdBackOther = pick("holdBackOther", holdBackOther, current.holdBackOther),
            holdBackToPlaying = pick("holdBackToPlaying", holdBackToPlaying, current.holdBackToPlaying),
            guideTimeoutMin = pick("guideTimeoutMin", guideTimeoutMin, current.guideTimeoutMin),
            descScrollSec = pick("descScrollSec", descScrollSec, current.descScrollSec),
            favouritesSortBy = if (has("favouritesSortBy")) favouritesSortBy?.let { n -> com.matflixtv.app.data.db.SortBy.entries.find { it.name == n } } else current.favouritesSortBy,
            headerSize = if (has("headerSize")) HeaderSize.entries.find { it.name == headerSize } ?: d.headerSize else current.headerSize,
            previewFade = pick("previewFade", previewFade, current.previewFade),
            themeDark = pick("themeDark", themeDark, current.themeDark),
            removeNameSymbols = pick("removeNameSymbols", removeNameSymbols, current.removeNameSymbols),
            capitaliseNames = pick("capitaliseNames", capitaliseNames, current.capitaliseNames),
            mergeChannels = pick("mergeChannels", mergeChannels, current.mergeChannels),
            mergeAcross = pick("mergeAcross", mergeAcross, current.mergeAcross),
            mergeBy = if (has("mergeBy")) com.matflixtv.app.data.settings.MergeBy.entries.find { it.name == mergeBy } ?: d.mergeBy else current.mergeBy,
            startOnBoot = pick("startOnBoot", startOnBoot, current.startOnBoot),
            epgUpdateIntervalHours = pick("epgUpdateIntervalHours", epgUpdateIntervalHours, current.epgUpdateIntervalHours),
            epgUpdateOnStart = pick("epgUpdateOnStart", epgUpdateOnStart, current.epgUpdateOnStart),
            updateSpeed = if (has("updateSpeed")) com.matflixtv.app.data.settings.UpdateSpeed.entries.find { it.name == updateSpeed } ?: d.updateSpeed else current.updateSpeed,
            leftHoldCatchUp = pick("leftHoldCatchUp", leftHoldCatchUp, current.leftHoldCatchUp),
            wrapChannelList = pick("wrapChannelList", wrapChannelList, current.wrapChannelList),
            reminderSwitch = pick("reminderSwitch", reminderSwitch, current.reminderSwitch),
            epgUpdateOnPlaylistChange = pick("epgUpdateOnPlaylistChange", epgUpdateOnPlaylistChange, current.epgUpdateOnPlaylistChange),
            epgDaysToKeep = pick("epgDaysToKeep", epgDaysToKeep, current.epgDaysToKeep),
            epgPastDays = pick("epgPastDays", epgPastDays, current.epgPastDays),
            matchTvLanguage = pick("matchTvLanguage", matchTvLanguage, current.matchTvLanguage),
            logoOrder = if (has("logoOrder")) logoOrder.mapNotNull { n -> LogoKind.entries.find { it.name == n } }.distinct().ifEmpty { d.logoOrder } else current.logoOrder,
            guideOrder = when {
                has("guideKinds") -> guideKinds?.let(::guideKindsOf)?.ifEmpty { null }
                    ?: if (has("guideOrder")) guideKindsOf(guideOrder).ifEmpty { null }?.let(::withUserGuides) ?: d.guideOrder else current.guideOrder
                has("guideOrder") -> guideKindsOf(guideOrder).ifEmpty { null }?.let(::withUserGuides) ?: d.guideOrder
                else -> current.guideOrder
            },
            borrowSiblingGuide = pick("borrowSiblingGuide", borrowSiblingGuide, current.borrowSiblingGuide),
            hideHeaderChannels = pick("hideHeaderChannels", hideHeaderChannels, current.hideHeaderChannels),
            showDateTime = pick("showDateTime", showDateTime, current.showDateTime),
            showPing = pick("showPing", showPing, current.showPing),
            guideRows = pick("guideRows", guideRows, current.guideRows),
            multiLineGuide = pick("multiLineGuide", multiLineGuide, current.multiLineGuide),
            subtitlesOn = pick("subtitlesOn", subtitlesOn, current.subtitlesOn),
            subtitleLanguage = pick("subtitleLanguage", subtitleLanguage, current.subtitleLanguage),
            recordingOn = pick("recordingOn", recordingOn, current.recordingOn),
            recordButtons = pick("recordButtons", recordButtons, current.recordButtons),
            recordTo = if (has("recordTo")) com.matflixtv.app.recording.RecStorage.entries.find { it.name == recordTo } ?: d.recordTo else current.recordTo,
            shiftTo = if (has("shiftTo")) com.matflixtv.app.recording.RecStorage.entries.find { it.name == shiftTo } ?: d.shiftTo else current.shiftTo,
            liveRewindSource = if (has("liveRewindSource")) com.matflixtv.app.data.settings.LiveRewindSource.entries.find { it.name == liveRewindSource } ?: current.liveRewindSource else current.liveRewindSource,
            startEarlyMin = pick("startEarlyMin", startEarlyMin, current.startEarlyMin),
            endLateMin = pick("endLateMin", endLateMin, current.endLateMin),
            keepAwake = pick("keepAwake", keepAwake, current.keepAwake),
            smbServer = pick("smbServer", smbServer, current.smbServer),
            smbShare = pick("smbShare", smbShare, current.smbShare),
            smbFolder = pick("smbFolder", smbFolder, current.smbFolder),
            smbUser = pick("smbUser", smbUser, current.smbUser),
            playlistUpdateHours = pick("playlistUpdateHours", playlistUpdateHours, current.playlistUpdateHours),
            serverUpdateHours = when {
                has("serverUpdateHours") -> serverUpdateHours ?: if (has("playlistUpdateHours")) playlistUpdateHours else current.serverUpdateHours
                has("playlistUpdateHours") -> playlistUpdateHours
                else -> current.serverUpdateHours
            },
            mediaServerUpdateOnStart = pick("mediaServerUpdateOnStart", mediaServerUpdateOnStart, current.mediaServerUpdateOnStart),
            sportsTab = pick("sportsTab", sportsTab, current.sportsTab),
            vodTabs = pick("vodTabs", vodTabs, current.vodTabs),
            vodAllOneList = pick("vodAllOneList", vodAllOneList, current.vodAllOneList),
            vodRecentlyAdded = pick("vodRecentlyAdded", vodRecentlyAdded, current.vodRecentlyAdded),
            removeVodTitlePrefixes = pick("removeVodTitlePrefixes", removeVodTitlePrefixes, current.removeVodTitlePrefixes),
            mergeIptvStremioSearch = pick("mergeIptvStremioSearch", mergeIptvStremioSearch, current.mergeIptvStremioSearch),
            randomisePlaylistCatalogues = when {
                has("randomisePlaylistCatalogues") -> randomisePlaylistCatalogues
                has("vodSort") -> false
                else -> current.randomisePlaylistCatalogues
            },
            preferredPlaybackQuality = if (has("preferredPlaybackQuality")) {
                com.matflixtv.app.data.settings.PreferredPlaybackQuality.entries.find { it.name == preferredPlaybackQuality }
                    ?: d.preferredPlaybackQuality
            } else {
                current.preferredPlaybackQuality
            },
            vodTrending = pick("vodTrending", vodTrending, current.vodTrending),
            vodAutoLibrary = pick("vodAutoLibrary", vodAutoLibrary, current.vodAutoLibrary),
            vodAutoLibraryAll = pick("vodAutoLibraryAll", vodAutoLibraryAll, current.vodAutoLibraryAll),
            spoilerFree = pick("spoilerFree", spoilerFree, current.spoilerFree),
            okFullScreen = pick("okFullScreen", okFullScreen, current.okFullScreen),
            sportsReminders = pick("sportsReminders", sportsReminders, current.sportsReminders),
            matchFrameRate = pick("matchFrameRate", matchFrameRate, current.matchFrameRate),
            skipForwardS = pick("skipForwardS", skipForwardS, current.skipForwardS),
            skipBackS = pick("skipBackS", skipBackS, current.skipBackS),
            mediaKeysSkip = pick("mediaKeysSkip", mediaKeysSkip, current.mediaKeysSkip),
            homeLive = pick("homeLive", homeLive, current.homeLive),
            homeVod = pick("homeVod", homeVod, current.homeVod),
            nameGuideAuto = pick("nameGuideAuto", nameGuideAuto, current.nameGuideAuto),
            sports = if (has("sports")) sports.toSet() else current.sports,
            sportsSport = pick("sportsSport", sportsSport, current.sportsSport),
            sportsLeagues = if (has("sportsLeagues")) sportsLeagues.toSet() else current.sportsLeagues,
            sportsTeams = if (has("sportsTeams")) sportsTeams.toSet() else current.sportsTeams,
            sportsPreviewFade = pick("sportsPreviewFade", sportsPreviewFade, current.sportsPreviewFade),
            sportsTeamResults = pick("sportsTeamResults", sportsTeamResults, current.sportsTeamResults),
            sportsFocusPreview = pick("sportsFocusPreview", sportsFocusPreview, current.sportsFocusPreview),
            // Matflix-specific settings: preserve current values when absent from older backups/sync payloads.
            allowStremioAddonFallback = pick("allowStremioAddonFallback", allowStremioAddonFallback, current.allowStremioAddonFallback),
            autoLinkCatchUp = pick("autoLinkCatchUp", autoLinkCatchUp, current.autoLinkCatchUp),
            nextEpisodeThresholdSec = pick("nextEpisodeThresholdSec", nextEpisodeThresholdSec, current.nextEpisodeThresholdSec),
            timeshiftMinutes = pick("timeshiftMinutes", timeshiftMinutes, current.timeshiftMinutes),
            audioDelayMs = pick("audioDelayMs", audioDelayMs, current.audioDelayMs),
            channelAudioDelays = pick("channelAudioDelays", channelAudioDelays, current.channelAudioDelays),
            bufferSeconds = pick("bufferSeconds", bufferSeconds, current.bufferSeconds),
            tmdbOn = pick("tmdbOn", tmdbOn, current.tmdbOn),
            introDbEnabled = pick("introDbEnabled", introDbEnabled, current.introDbEnabled),
        ).clamped()
    }

    companion object {
        fun of(s: AppSettings) = BSettings(
            s.theme.name, s.themeColour.name, s.autoplayOnScroll, s.audioDecoder.name, s.lastChannelOnStart == com.matflixtv.app.data.settings.LastChannelOnStart.FULL_SCREEN, s.confirmExit,
            s.startOnBoot, s.epgUpdateIntervalHours, s.epgUpdateOnStart, s.epgUpdateOnPlaylistChange, s.epgDaysToKeep,
            s.epgPastDays, s.matchTvLanguage, s.logoOrder.map { it.name }, s.guideOrder.map { it.name },
            s.borrowSiblingGuide, s.hideHeaderChannels, s.showDateTime, s.showPing, s.subtitlesOn, s.subtitleLanguage,
            guideRows = s.guideRows, multiLineGuide = s.multiLineGuide,
            zapLeftRight = s.zapLeftRight, dpadKeys = s.dpadKeys, remoteButtons = s.remoteButtons, numberKeysForChannels = s.numberKeysForChannels, backToFullScreen = s.backToFullScreen, backToCategories = s.backToCategories, showChannelNumbers = s.showChannelNumbers, clock24h = s.clock24h,
            playerClockMode = s.playerClock.name, showDate = s.showDate, themeLooks = s.themeLooks, guidesOff = s.guidesOff.toList(), topMenuOrder = s.topMenuOrder, topMenuNames = s.topMenuNames, topMenuHidden = s.topMenuHidden.toList(), topMenuStyle = s.topMenuStyle.name, topMenuDim = s.topMenuDim.name, topMenuOpenOnHighlight = s.topMenuOpenOnHighlight, homeHidden = s.homeHidden.toList(), homeOn = s.homeOn, homeOrder = s.homeOrder, logoCountries = s.logoCountries?.toList(), liveSubtitlesOn = s.liveSubtitlesOn, showRecent = s.showRecent, showOverlayRecents = s.showOverlayRecents, showLiveBadge = s.showLiveBadge, showCatchUpCategory = s.showCatchUpCategory, showNavHints = s.showNavHints, showCategoryCounts = s.showCategoryCounts, railHoldJump = s.railHoldJump, railHoldSides = s.railHoldSides, genreGroups = s.genreGroups, autoGuide = s.autoGuide, autoGuideCountry = s.autoGuideCountry, onlineSubs = s.onlineSubs, globalGroups = s.globalGroups, favouritesPerPlaylist = s.favouritesPerPlaylist, customColours = s.customColours, railOtherPlaylists = s.railOtherPlaylists, autoHideMenu = s.autoHideMenu, railOpenOnFocus = s.railOpenOnFocus, dateMonthFirst = s.dateFormat.monthFirst, dateFormat = s.dateFormat.name, clock12Colon = s.clock12Colon, categoriesAz = s.categoriesAz, wideGuideNames = s.channelWidth == com.matflixtv.app.data.settings.ChannelWidth.XLARGE, channelWidth = s.channelWidth.name, markPlaying = s.markPlaying, playlistInPlayer = s.playlistInPlayer, playlistInGuide = s.playlistInGuide, railDocked = s.railDocked, multiPip = s.multiPip, multiFrame = s.multiFrame, autoplayNext = s.autoplayNext, externalPlayer = s.externalPlayer, videoAspect = s.videoAspect.name, vodTwoRows = s.vodTwoRows, titleSize = s.titleSize.name, logoSize = s.logoSize.name, vodTitleSize = s.vodTitleSize.name, epgTextSize = s.epgTextSize.name, guideDisplay = s.guideDisplay.name, vodSort = s.vodSort.name, parentalOn = s.parentalOn, parentalPin = s.parentalPin, parentalWord = s.parentalWord, ageLimit = s.ageLimit.name, unlockFor = s.unlockFor.name, lockUnrated = s.lockUnrated, lockSettings = s.lockSettings, catchUpOn = s.catchUpOn, holdBackOther = s.holdBackOther, holdBackToPlaying = s.holdBackToPlaying, guideTimeoutMin = s.guideTimeoutMin, descScrollSec = s.descScrollSec, favouritesSortBy = s.favouritesSortBy?.name,
            updateSpeed = s.updateSpeed.name, leftHoldCatchUp = s.leftHoldCatchUp, wrapChannelList = s.wrapChannelList, reminderSwitch = s.reminderSwitch, headerSize = s.headerSize.name, previewFade = s.previewFade, themeDark = s.themeDark, guideKinds = s.guideOrder.map { it.name },
            removeNameSymbols = s.removeNameSymbols, capitaliseNames = s.capitaliseNames, mergeChannels = s.mergeChannels, mergeAcross = s.mergeAcross, mergeBy = s.mergeBy.name,
            recordingOn = s.recordingOn, recordButtons = s.recordButtons, recordTo = s.recordTo.name, shiftTo = s.shiftTo.name, startEarlyMin = s.startEarlyMin, endLateMin = s.endLateMin,
            keepAwake = s.keepAwake, smbServer = s.smbServer, smbShare = s.smbShare, smbFolder = s.smbFolder, smbUser = s.smbUser, playlistUpdateHours = s.playlistUpdateHours, serverUpdateHours = s.serverUpdateHours, mediaServerUpdateOnStart = s.mediaServerUpdateOnStart,
            sportsTab = s.sportsTab, vodTabs = s.vodTabs, vodAllOneList = s.vodAllOneList, vodRecentlyAdded = s.vodRecentlyAdded, removeVodTitlePrefixes = s.removeVodTitlePrefixes, mergeIptvStremioSearch = s.mergeIptvStremioSearch, randomisePlaylistCatalogues = s.randomisePlaylistCatalogues, preferredPlaybackQuality = s.preferredPlaybackQuality.name, vodTrending = s.vodTrending, vodAutoLibrary = s.vodAutoLibrary, vodAutoLibraryAll = s.vodAutoLibraryAll, spoilerFree = s.spoilerFree, okFullScreen = s.okFullScreen, sportsReminders = s.sportsReminders, matchFrameRate = s.matchFrameRate, skipForwardS = s.skipForwardS, skipBackS = s.skipBackS, mediaKeysSkip = s.mediaKeysSkip, homeLive = s.homeLive, homeVod = s.homeVod, nameGuideAuto = s.nameGuideAuto, sports = s.sports.toList(), sportsSport = s.sportsSport, sportsLeagues = s.sportsLeagues.toList(),
            sportsTeams = s.sportsTeams.toList(), sportsPreviewFade = s.sportsPreviewFade, sportsTeamResults = s.sportsTeamResults, sportsFocusPreview = s.sportsFocusPreview,
            lastChannelOnStartMode = s.lastChannelOnStart.name, posterSource = s.posterSource.name,
            liveRewindSource = s.liveRewindSource.name,
            allowStremioAddonFallback = s.allowStremioAddonFallback,
            autoLinkCatchUp = s.autoLinkCatchUp,
            nextEpisodeThresholdSec = s.nextEpisodeThresholdSec,
            timeshiftMinutes = s.timeshiftMinutes,
            audioDelayMs = s.audioDelayMs,
            channelAudioDelays = s.channelAudioDelays,
            bufferSeconds = s.bufferSeconds,
            tmdbOn = s.tmdbOn,
            introDbEnabled = s.introDbEnabled,
        )
    }
}

private fun guideKindsOf(names: List<String>) = names.mapNotNull { n -> GuideKind.entries.find { it.name == n } }.distinct()

private val backupJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

fun encodeBackup(b: Backup): String = backupJson.encodeToString(Backup.serializer(), b)

/** The version is read before the body, so a newer file is named as such even when its shape has changed. */
fun decodeBackup(s: String): Backup {
    val tree = try {
        backupJson.parseToJsonElement(s).jsonObject
    } catch (e: SerializationException) {
        throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
    } catch (e: IllegalArgumentException) {
        throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
    }
    val version = (tree["version"] as? JsonPrimitive)?.intOrNull ?: throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
    if (version > BACKUP_VERSION) throw BackupException("This backup was made by a newer version of the app", R.string.set_b_backup_newer)
    val decoded = try {
        backupJson.decodeFromJsonElement(Backup.serializer(), tree)
    } catch (e: SerializationException) {
        throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
    } catch (e: IllegalArgumentException) {
        throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
    }
    val settingsKeys = (tree["settings"] as? kotlinx.serialization.json.JsonObject)?.keys
    return if (settingsKeys != null) {
        decoded.copy(settings = decoded.settings.copy(presentKeys = settingsKeys))
    } else {
        decoded
    }
}

/** Xtream and Stalker (MAC) always; M3U when its backed-up address had its login taken out. */
fun needsLogin(p: BPlaylist) = p.type == com.matflixtv.app.data.db.ProviderType.XTREAM.name || p.type == com.matflixtv.app.data.db.ProviderType.STALKER.name ||
    (p.type == com.matflixtv.app.data.db.ProviderType.M3U.name && com.matflixtv.app.data.security.hasLoginPlaceholders(p.url))

/** Embedded credentials stored in a manual backup when the user explicitly opted in. */
fun embeddedLogin(p: BPlaylist): Pair<String, String>? {
    val user = p.username?.takeIf { it.isNotBlank() } ?: return null
    return when (p.type) {
        com.matflixtv.app.data.db.ProviderType.STALKER.name -> user to p.password.orEmpty()
        com.matflixtv.app.data.db.ProviderType.XTREAM.name,
        com.matflixtv.app.data.db.ProviderType.M3U.name -> p.password?.takeIf { it.isNotBlank() }?.let { user to it }
        else -> null
    }
}

fun hasEmbeddedLogin(p: BPlaylist): Boolean = embeddedLogin(p) != null
