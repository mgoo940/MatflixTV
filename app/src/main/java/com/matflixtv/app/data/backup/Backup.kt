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
) {
    fun toAppSettings(lastLiveChannelId: Long?): AppSettings {
        val d = AppSettings()
        return AppSettings(
            theme = themeIdOf(theme),
            themeColour = ThemeColour.entries.find { it.name == themeColour } ?: d.themeColour,
            autoplayOnScroll = autoplayOnScroll,
            audioDecoder = AudioDecoder.entries.find { it.name == audioDecoder } ?: d.audioDecoder,
            lastChannelOnStart = com.matflixtv.app.data.settings.LastChannelOnStart.entries.find { it.name == lastChannelOnStartMode }
                ?: lastChannelOnStart?.let { if (it) com.matflixtv.app.data.settings.LastChannelOnStart.FULL_SCREEN else com.matflixtv.app.data.settings.LastChannelOnStart.OFF }
                ?: d.lastChannelOnStart,
            confirmExit = confirmExit,
            zapLeftRight = zapLeftRight, dpadKeys = dpadKeys, remoteButtons = remoteButtons, numberKeysForChannels = numberKeysForChannels, backToFullScreen = backToFullScreen, backToCategories = backToCategories, showChannelNumbers = showChannelNumbers, clock24h = clock24h,
            playerClock = PlayerClock.entries.find { it.name == playerClockMode } ?: if (playerClock) PlayerClock.ALL else PlayerClock.OFF,
            showDate = showDate, themeLooks = themeLooks, guidesOff = guidesOff.toSet(), topMenuOrder = topMenuOrder, topMenuNames = topMenuNames, topMenuHidden = topMenuHidden.toSet(),
            topMenuStyle = com.matflixtv.app.data.settings.TopMenuStyle.entries.find { it.name == topMenuStyle } ?: d.topMenuStyle,
            topMenuDim = com.matflixtv.app.data.settings.TopMenuDim.entries.find { it.name == topMenuDim } ?: d.topMenuDim, topMenuOpenOnHighlight = topMenuOpenOnHighlight, homeHidden = homeHidden.toSet(), homeOn = homeOn, homeOrder = homeOrder, logoCountries = logoCountries?.toSet(), liveSubtitlesOn = liveSubtitlesOn, showRecent = showRecent, showOverlayRecents = showOverlayRecents, showLiveBadge = showLiveBadge, showCatchUpCategory = showCatchUpCategory, showNavHints = showNavHints, showCategoryCounts = showCategoryCounts, railHoldJump = railHoldJump, railHoldSides = railHoldSides, genreGroups = genreGroups, autoGuide = autoGuide, autoGuideCountry = autoGuideCountry, onlineSubs = onlineSubs, globalGroups = globalGroups, favouritesPerPlaylist = favouritesPerPlaylist, customColours = customColours, railOtherPlaylists = railOtherPlaylists, autoHideMenu = autoHideMenu, railOpenOnFocus = railOpenOnFocus, dateFormat = dateFormat?.let { n -> DateFormat.entries.find { it.name == n } } ?: if (dateMonthFirst) DateFormat.MD else DateFormat.DM, clock12Colon = clock12Colon, categoriesAz = categoriesAz, channelWidth = com.matflixtv.app.data.settings.ChannelWidth.entries.find { it.name == channelWidth } ?: if (wideGuideNames) com.matflixtv.app.data.settings.ChannelWidth.XLARGE else d.channelWidth, markPlaying = markPlaying, playlistInPlayer = playlistInPlayer, playlistInGuide = playlistInGuide, railDocked = railDocked, multiPip = multiPip, multiFrame = multiFrame, autoplayNext = autoplayNext, externalPlayer = externalPlayer,
            videoAspect = com.matflixtv.app.data.settings.VideoAspect.entries.find { it.name == videoAspect } ?: com.matflixtv.app.data.settings.VideoAspect.AUTO,
            vodTwoRows = vodTwoRows,
            logoSize = com.matflixtv.app.data.settings.LogoSize.entries.find { it.name == logoSize } ?: com.matflixtv.app.data.settings.LogoSize.MEDIUM,
            titleSize = com.matflixtv.app.data.settings.TitleSize.entries.find { it.name == titleSize } ?: com.matflixtv.app.data.settings.TitleSize.LARGE,
            vodTitleSize = com.matflixtv.app.data.settings.TitleSize.entries.find { it.name == vodTitleSize } ?: com.matflixtv.app.data.settings.TitleSize.LARGE,
            epgTextSize = com.matflixtv.app.data.settings.EpgTextSize.entries.find { it.name == epgTextSize } ?: com.matflixtv.app.data.settings.EpgTextSize.MEDIUM,
            guideDisplay = com.matflixtv.app.data.settings.GuideChannelDisplay.entries.find { it.name == guideDisplay } ?: if (guideLogos) com.matflixtv.app.data.settings.GuideChannelDisplay.LOGO else d.guideDisplay,
            posterSource = com.matflixtv.app.data.settings.PosterSource.entries.find { it.name == posterSource } ?: d.posterSource,
            vodSort = com.matflixtv.app.data.settings.VodSort.entries.find { it.name == vodSort } ?: com.matflixtv.app.data.settings.VodSort.PLAYLIST,
            parentalOn = parentalOn && parentalPin != null, parentalPin = parentalPin, parentalWord = parentalWord,
            ageLimit = com.matflixtv.app.data.parental.AgeLimit.entries.find { it.name == ageLimit } ?: com.matflixtv.app.data.parental.AgeLimit.A12,
            unlockFor = com.matflixtv.app.data.parental.UnlockFor.entries.find { it.name == unlockFor } ?: com.matflixtv.app.data.parental.UnlockFor.APP,
            lockUnrated = lockUnrated, lockSettings = lockSettings,
            catchUpOn = catchUpOn, holdBackOther = holdBackOther, holdBackToPlaying = holdBackToPlaying, guideTimeoutMin = guideTimeoutMin, descScrollSec = descScrollSec, favouritesSortBy = favouritesSortBy?.let { n -> com.matflixtv.app.data.db.SortBy.entries.find { it.name == n } },
            headerSize = HeaderSize.entries.find { it.name == headerSize } ?: d.headerSize, previewFade = previewFade, themeDark = themeDark,
            removeNameSymbols = removeNameSymbols, capitaliseNames = capitaliseNames, mergeChannels = mergeChannels, mergeAcross = mergeAcross,
            mergeBy = com.matflixtv.app.data.settings.MergeBy.entries.find { it.name == mergeBy } ?: d.mergeBy,
            startOnBoot = startOnBoot,
            epgUpdateIntervalHours = epgUpdateIntervalHours,
            epgUpdateOnStart = epgUpdateOnStart,
            updateSpeed = com.matflixtv.app.data.settings.UpdateSpeed.entries.find { it.name == updateSpeed } ?: d.updateSpeed,
            leftHoldCatchUp = leftHoldCatchUp, wrapChannelList = wrapChannelList, reminderSwitch = reminderSwitch,
            epgUpdateOnPlaylistChange = epgUpdateOnPlaylistChange,
            epgDaysToKeep = epgDaysToKeep,
            epgPastDays = epgPastDays,
            lastLiveChannelId = lastLiveChannelId,
            matchTvLanguage = matchTvLanguage,
            logoOrder = logoOrder.mapNotNull { n -> LogoKind.entries.find { it.name == n } }.distinct().ifEmpty { d.logoOrder },
            guideOrder = guideKinds?.let(::guideKindsOf)?.ifEmpty { null }
                ?: guideKindsOf(guideOrder).ifEmpty { null }?.let(::withUserGuides) ?: d.guideOrder,
            borrowSiblingGuide = borrowSiblingGuide,
            hideHeaderChannels = hideHeaderChannels,
            showDateTime = showDateTime,
            showPing = showPing,
            guideRows = guideRows,
            multiLineGuide = multiLineGuide,
            subtitlesOn = subtitlesOn,
            subtitleLanguage = subtitleLanguage,
            recordingOn = recordingOn, recordButtons = recordButtons,
            recordTo = com.matflixtv.app.recording.RecStorage.entries.find { it.name == recordTo } ?: d.recordTo,
            shiftTo = com.matflixtv.app.recording.RecStorage.entries.find { it.name == shiftTo } ?: d.shiftTo,
            liveRewindSource = com.matflixtv.app.data.settings.LiveRewindSource.entries.find { it.name == liveRewindSource } ?: d.liveRewindSource,
            startEarlyMin = startEarlyMin,
            endLateMin = endLateMin,
            keepAwake = keepAwake,
            smbServer = smbServer, smbShare = smbShare, smbFolder = smbFolder, smbUser = smbUser,
            playlistUpdateHours = playlistUpdateHours, serverUpdateHours = serverUpdateHours ?: playlistUpdateHours, mediaServerUpdateOnStart = mediaServerUpdateOnStart,
            sportsTab = sportsTab, vodTabs = vodTabs, vodAllOneList = vodAllOneList, vodRecentlyAdded = vodRecentlyAdded, removeVodTitlePrefixes = removeVodTitlePrefixes, mergeIptvStremioSearch = mergeIptvStremioSearch, vodTrending = vodTrending, vodAutoLibrary = vodAutoLibrary, vodAutoLibraryAll = vodAutoLibraryAll, spoilerFree = spoilerFree, okFullScreen = okFullScreen, sportsReminders = sportsReminders, matchFrameRate = matchFrameRate, skipForwardS = skipForwardS, skipBackS = skipBackS, mediaKeysSkip = mediaKeysSkip, homeLive = homeLive, homeVod = homeVod, nameGuideAuto = nameGuideAuto, sports = sports.toSet(), sportsSport = sportsSport, sportsLeagues = sportsLeagues.toSet(),
            sportsTeams = sportsTeams.toSet(), sportsPreviewFade = sportsPreviewFade, sportsTeamResults = sportsTeamResults, sportsFocusPreview = sportsFocusPreview,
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
            sportsTab = s.sportsTab, vodTabs = s.vodTabs, vodAllOneList = s.vodAllOneList, vodRecentlyAdded = s.vodRecentlyAdded, removeVodTitlePrefixes = s.removeVodTitlePrefixes, mergeIptvStremioSearch = s.mergeIptvStremioSearch, vodTrending = s.vodTrending, vodAutoLibrary = s.vodAutoLibrary, vodAutoLibraryAll = s.vodAutoLibraryAll, spoilerFree = s.spoilerFree, okFullScreen = s.okFullScreen, sportsReminders = s.sportsReminders, matchFrameRate = s.matchFrameRate, skipForwardS = s.skipForwardS, skipBackS = s.skipBackS, mediaKeysSkip = s.mediaKeysSkip, homeLive = s.homeLive, homeVod = s.homeVod, nameGuideAuto = s.nameGuideAuto, sports = s.sports.toList(), sportsSport = s.sportsSport, sportsLeagues = s.sportsLeagues.toList(),
            sportsTeams = s.sportsTeams.toList(), sportsPreviewFade = s.sportsPreviewFade, sportsTeamResults = s.sportsTeamResults, sportsFocusPreview = s.sportsFocusPreview,
            lastChannelOnStartMode = s.lastChannelOnStart.name, posterSource = s.posterSource.name,
            liveRewindSource = s.liveRewindSource.name,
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
    return try {
        backupJson.decodeFromJsonElement(Backup.serializer(), tree)
    } catch (e: SerializationException) {
        throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
    } catch (e: IllegalArgumentException) {
        throw BackupException("Not a readable backup file", R.string.set_b_backup_unreadable)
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
