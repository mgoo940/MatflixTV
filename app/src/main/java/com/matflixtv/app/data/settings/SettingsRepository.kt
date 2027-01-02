package com.matflixtv.app.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first

/** AppSettings in the app's DataStore, alongside ProviderRepository's "active_provider_id". */
class SettingsRepository(private val prefs: DataStore<Preferences>) {
    private val theme = stringPreferencesKey("theme")
    private val themeColour = stringPreferencesKey("theme_colour")
    private val autoplay = booleanPreferencesKey("autoplay_on_scroll")
    private val okFullScreen = booleanPreferencesKey("ok_full_screen")
    private val decoder = stringPreferencesKey("audio_decoder")
    private val audioDelay = intPreferencesKey("audio_delay_ms")
    private val channelAudioDelays = stringPreferencesKey("channel_audio_delays")
    private val bufferSeconds = intPreferencesKey("buffer_seconds")
    private val skipForwardS = intPreferencesKey("skip_forward_s")
    private val skipBackS = intPreferencesKey("skip_back_s")
    private val mediaKeysSkip = booleanPreferencesKey("media_keys_skip")
    private val lastChannelOnStart = booleanPreferencesKey("last_channel_on_start")
    private val lastChannelOnStartMode = stringPreferencesKey("last_channel_on_start_mode")
    private val posterSource = stringPreferencesKey("poster_source")
    private val confirmExit = booleanPreferencesKey("confirm_exit")
    private val zapLeftRight = booleanPreferencesKey("zap_left_right")
    private val dpadKeys = stringPreferencesKey("dpad_keys")
    private val remoteButtons = stringPreferencesKey("remote_buttons")
    private val numberKeysForChannels = booleanPreferencesKey("number_keys_for_channels")
    private val backToFullScreen = booleanPreferencesKey("back_to_full_screen")
    private val backToCategories = booleanPreferencesKey("back_to_categories")
    private val showChannelNumbers = booleanPreferencesKey("show_channel_numbers")
    private val themeDark = booleanPreferencesKey("theme_dark")
    private val clock24h = booleanPreferencesKey("clock_24h")
    private val oldPlayerClock = booleanPreferencesKey("player_clock") // before Live TV only / Universal: true = Universal
    private val playerClock = stringPreferencesKey("player_clock_mode")
    private val showDate = booleanPreferencesKey("show_date")
    private val themeLooks = stringPreferencesKey("theme_looks")
    private val guidesOff = androidx.datastore.preferences.core.stringSetPreferencesKey("guides_off")
    private val topMenuOrder = stringPreferencesKey("top_menu_order")
    private val topMenuNames = stringPreferencesKey("top_menu_names")
    private val topMenuHidden = stringPreferencesKey("top_menu_hidden")
    private val topMenuStyle = stringPreferencesKey("top_menu_style")
    private val topMenuDim = stringPreferencesKey("top_menu_dim")
    private val topMenuOpenOnHighlight = androidx.datastore.preferences.core.booleanPreferencesKey("top_menu_open_on_highlight")
    private val homeHidden = stringPreferencesKey("home_hidden")
    private val homeOn = booleanPreferencesKey("home_on")
    private val homeOrder = stringPreferencesKey("home_order")
    private val seenThemes = androidx.datastore.preferences.core.stringSetPreferencesKey("seen_themes")
    private val sportsTab = booleanPreferencesKey("sports_tab")
    private val vodTabs = booleanPreferencesKey("vod_tabs")
    private val vodAllOneList = booleanPreferencesKey("vod_all_one_list")
    private val playlistOrder = stringPreferencesKey("playlist_order")
    private val vodRecentlyAdded = booleanPreferencesKey("vod_recently_added")
    private val removeVodTitlePrefixes = booleanPreferencesKey("remove_vod_title_prefixes")
    private val mergeIptvStremioSearch = booleanPreferencesKey("merge_iptv_stremio_search")
    private val randomisePlaylistCatalogues = booleanPreferencesKey("randomise_playlist_catalogues")
    private val vodTrending = booleanPreferencesKey("vod_trending")
    private val vodAutoLibrary = booleanPreferencesKey("vod_auto_library")
    private val vodAutoLibraryAll = booleanPreferencesKey("vod_auto_library_all")
    private val spoilerFree = booleanPreferencesKey("spoiler_free")
    private val sportsReminders = booleanPreferencesKey("sports_reminders")
    private val matchFrameRate = booleanPreferencesKey("match_frame_rate")
    private val homeLive = booleanPreferencesKey("home_live")
    private val homeVod = booleanPreferencesKey("home_vod")
    private val nameGuideAuto = booleanPreferencesKey("name_guide_auto")
    private val nameGuideChannels = androidx.datastore.preferences.core.stringSetPreferencesKey("name_guide_channels")
    private val sports = androidx.datastore.preferences.core.stringSetPreferencesKey("sports")
    /** The sports that existed when [sports] was saved: one added since starts switched on. */
    private val sportsKnown = androidx.datastore.preferences.core.stringSetPreferencesKey("sports_known")
    private val sportsSport = stringPreferencesKey("sports_sport")
    private val sportsLeagues = androidx.datastore.preferences.core.stringSetPreferencesKey("sports_leagues")
    private val sportsTeams = androidx.datastore.preferences.core.stringSetPreferencesKey("sports_teams")
    private val sportsPreviewFade = booleanPreferencesKey("sports_preview_fade")
    private val sportsTeamResults = booleanPreferencesKey("sports_team_results")
    private val sportsFocusPreview = booleanPreferencesKey("sports_focus_preview")
    private val liveSubtitlesOn = booleanPreferencesKey("live_subtitles_on")
    private val videoAspect = stringPreferencesKey("video_aspect")
    private val mergeChannels = booleanPreferencesKey("merge_channels")
    private val mergeAcross = booleanPreferencesKey("merge_across")
    private val mergeBy = stringPreferencesKey("merge_by")
    private val vodTwoRows = booleanPreferencesKey("vod_two_rows")
    private val logoSize = stringPreferencesKey("logo_size")
    private val titleSize = stringPreferencesKey("title_size")
    private val vodTitleSize = stringPreferencesKey("vod_title_size")
    private val epgTextSize = stringPreferencesKey("epg_text_size")
    private val guideLogos = booleanPreferencesKey("guide_logos") // read-only: the pre-"Channel display" switch
    private val guideDisplay = stringPreferencesKey("guide_display")
    private val vodSort = stringPreferencesKey("vod_sort")
    private val parentalOn = booleanPreferencesKey("parental_on")
    private val parentalPin = stringPreferencesKey("parental_pin")
    private val parentalWord = stringPreferencesKey("parental_word")
    private val ageLimit = stringPreferencesKey("age_limit")
    private val unlockFor = stringPreferencesKey("unlock_for")
    private val lockUnrated = booleanPreferencesKey("lock_unrated")
    private val lockSettings = booleanPreferencesKey("lock_settings")
    private val catchUpOn = booleanPreferencesKey("catch_up_on")
    private val holdBackOther = booleanPreferencesKey("hold_back_other")
    private val holdBackToPlaying = booleanPreferencesKey("hold_back_to_playing")
    private val guideTimeoutMin = intPreferencesKey("guide_timeout_min")
    private val descScrollSec = intPreferencesKey("desc_scroll_sec")
    private val favouritesSortBy = stringPreferencesKey("favourites_sort_by")
    private val headerSize = stringPreferencesKey("header_size")
    private val previewFade = booleanPreferencesKey("preview_fade")
    private val startOnBoot = booleanPreferencesKey("start_on_boot")
    private val interval = intPreferencesKey("epg_update_interval_hours")
    private val playlistHours = intPreferencesKey("playlist_update_hours")
    private val serverHours = intPreferencesKey("server_update_hours")
    private val mediaServerOnStart = booleanPreferencesKey("media_server_update_on_start")
    private val allowStremioAddonFallback = booleanPreferencesKey("allow_stremio_addon_fallback")
    private val epgOnStart = booleanPreferencesKey("epg_update_on_start")
    private val updateSpeed = stringPreferencesKey("update_speed")
    private val leftHoldCatchUp = booleanPreferencesKey("left_hold_catch_up")
    private val wrapChannelList = booleanPreferencesKey("wrap_channel_list")
    private val reminderSwitch = booleanPreferencesKey("reminder_switch")
    private val epgOnPlaylist = booleanPreferencesKey("epg_update_on_playlist_change")
    private val daysToKeep = intPreferencesKey("epg_days_to_keep")
    private val pastDays = intPreferencesKey("epg_past_days")
    private val lastChannel = longPreferencesKey("last_live_channel_id")
    private val lastEntry = stringPreferencesKey("last_live_entry_key")
    private val lastGuideCategories = stringPreferencesKey("last_guide_categories")
    private val matchLanguage = booleanPreferencesKey("match_tv_language")
    private val logoOrder = stringPreferencesKey("logo_order")
    private val logoCountries = androidx.datastore.preferences.core.stringSetPreferencesKey("logo_countries")
    private val guideOrder = stringPreferencesKey("guide_order")
    /** Since "Your EPG sources" became a kind: an order here may leave it out on purpose; one under [guideOrder] predates it. */
    private val guideKinds = stringPreferencesKey("guide_kinds")
    // Single-choice settings before 2026-11-12, read once to seed the orders.
    private val oldLogoSource = stringPreferencesKey("logo_source")
    private val oldGuideSource = stringPreferencesKey("guide_source")
    private val borrowSibling = booleanPreferencesKey("borrow_sibling_guide")
    private val hideHeaders = booleanPreferencesKey("hide_header_channels")
    private val nameSymbols = booleanPreferencesKey("remove_name_symbols")
    private val capitaliseNames = booleanPreferencesKey("capitalise_names")
    private val showDateTime = booleanPreferencesKey("show_date_time")
    private val showPing = booleanPreferencesKey("show_ping")
    private val showRecent = booleanPreferencesKey("show_recent")
    private val showLiveBadge = booleanPreferencesKey("show_live_badge")
    private val showCatchUpCategory = booleanPreferencesKey("show_catch_up_category")
    private val showNavHints = booleanPreferencesKey("show_nav_hints")
    private val showCategoryCounts = booleanPreferencesKey("show_category_counts")
    private val showOverlayRecents = booleanPreferencesKey("show_overlay_recents")
    private val railHoldJump = booleanPreferencesKey("rail_hold_jump")
    private val railHoldSides = booleanPreferencesKey("rail_hold_sides")
    private val genreGroups = booleanPreferencesKey("genre_groups")
    private val autoGuide = booleanPreferencesKey("auto_guide")
    private val autoGuideCountry = stringPreferencesKey("auto_guide_country")
    private val onlineSubs = stringPreferencesKey("online_subs")
    private val globalGroups = booleanPreferencesKey("global_groups")
    private val favouritesPerPlaylist = booleanPreferencesKey("favourites_per_playlist")
    private val customColours = stringPreferencesKey("custom_colours")
    private val railOtherPlaylists = booleanPreferencesKey("rail_other_playlists")
    private val dateMonthFirst = booleanPreferencesKey("date_month_first") // before Date format: read once to carry month-first over
    private val dateFormat = stringPreferencesKey("date_format")
    private val clock12Colon = booleanPreferencesKey("clock_12_colon")
    private val categoriesAz = booleanPreferencesKey("categories_az")
    private val wideGuideNames = booleanPreferencesKey("wide_guide_names") // before #223: on reads as X-Large
    private val channelWidth = stringPreferencesKey("channel_width")
    private val multiPip = booleanPreferencesKey("multi_pip")
    private val multiFrame = booleanPreferencesKey("multi_frame")
    private val timeshiftMinutes = intPreferencesKey("timeshift_minutes")
    private val liveRewindSource = stringPreferencesKey("live_rewind_source")
    private val markPlaying = booleanPreferencesKey("mark_playing")
    private val playlistInPlayer = booleanPreferencesKey("playlist_in_player")
    private val playlistInGuide = booleanPreferencesKey("playlist_in_guide")
    private val railDocked = booleanPreferencesKey("rail_docked")
    private val autoHideMenu = booleanPreferencesKey("auto_hide_menu")
    private val railOpenOnFocus = booleanPreferencesKey("rail_open_on_focus")
    private val autoplayNext = booleanPreferencesKey("autoplay_next_episode")
    private val nextEpisodeThresholdSec = intPreferencesKey("next_episode_threshold_sec")
    private val autoLinkCatchUp = booleanPreferencesKey("auto_link_catch_up")
    private val externalPlayer = booleanPreferencesKey("external_player")
    private val guideRows = intPreferencesKey("guide_rows")
    private val multiLineGuide = booleanPreferencesKey("multi_line_guide")
    private val subtitlesOn = booleanPreferencesKey("subtitles_on")
    private val subtitleLanguage = stringPreferencesKey("subtitle_language")
    private val backupFolder = stringPreferencesKey("backup_folder")
    private val recordingOn = booleanPreferencesKey("recording_on")
    private val recordButtons = booleanPreferencesKey("record_buttons")
    private val recordTo = stringPreferencesKey("record_to")
    private val shiftTo = stringPreferencesKey("shift_to")
    private val recordUsbPath = stringPreferencesKey("record_usb_path")
    private val startEarly = intPreferencesKey("start_early_min")
    private val endLate = intPreferencesKey("end_late_min")
    private val keepAwake = booleanPreferencesKey("keep_awake")
    private val smbServer = stringPreferencesKey("smb_server")
    private val smbShare = stringPreferencesKey("smb_share")
    private val smbFolder = stringPreferencesKey("smb_folder")
    private val smbUser = stringPreferencesKey("smb_user")
    private val smbPassword = stringPreferencesKey("smb_password")
    private val onlineSubsKey = stringPreferencesKey("online_subs_key")
    private val tmdbOn = booleanPreferencesKey("tmdb_on")
    private val tmdbKey = stringPreferencesKey("tmdb_key")
    private val introDbEnabled = booleanPreferencesKey("intro_db_enabled")
    private val preferredPlaybackQuality = stringPreferencesKey("preferred_playback_quality")

    val settings: Flow<AppSettings> = prefs.data.map { it.toSettings() }.distinctUntilChanged()

    /**
     * One-time 1.3.2 settings migration that switches existing BetterPosters artwork preferences
     * back to Playlist Artwork ([PosterSource.PLAYLIST_ONLY]).
     *
     * Runs once per installation, persists [KEY_POSTER_SOURCE_V132_MIGRATED] in DataStore, leaves
     * all other settings untouched, and allows users to manually re-enable BetterPosters afterwards
     * across restarts, reboots, and future app updates.
     */
    suspend fun migratePosterSourceDefaultV132(): Boolean {
        var migrated = false
        prefs.edit { p ->
            if (p[KEY_POSTER_SOURCE_V132_MIGRATED] == true) return@edit
            if (p[posterSource] == PosterSource.BETTER_POSTERS_FIRST.name) {
                p[posterSource] = PosterSource.PLAYLIST_ONLY.name
                migrated = true
            }
            p[KEY_POSTER_SOURCE_V132_MIGRATED] = true
        }
        return migrated
    }

    /**
     * One-time 1.4.1 settings migration that enables random playlist catalogue ordering for
     * installations upgrading from Matflix TV 1.4.0 (including those with previously stored
     * alphabetical or other pre-1.4.1 VOD sorting preferences, or an obsolete passive `false`
     * written before this migration marker existed).
     *
     * Persists [KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] so it runs at most once per installation,
     * preserves any explicit post-1.4.0 randomisation choice already saved (tracked via
     * [KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] or [KEY_RANDOMISE_CATALOGUES_EXPLICIT]), and never
     * re-enables randomisation after the user disables it or selects a manual sort order.
     */
    suspend fun migrateRandomisePlaylistCataloguesV141(): Boolean {
        var migrated = false
        prefs.edit { p ->
            if (p[KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] == true) return@edit
            if (p[KEY_RANDOMISE_CATALOGUES_EXPLICIT] == true) {
                p[KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] = true
                return@edit
            }
            if (p[randomisePlaylistCatalogues] != true) {
                p[randomisePlaylistCatalogues] = true
                migrated = true
            }
            p[KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] = true
        }
        return migrated
    }

    /**
     * One-time fresh-installation initialisation that configures the physical remote Menu button
     * (`KEYCODE_MENU` = 82) to navigate to Home (`82=HOME`).
     *
     * Strict preservation guarantees:
     * - Runs at most once per installation (tracked via [KEY_REMOTE_BUTTONS_FRESH_DEFAULT_INIT]).
     * - Only applies on a genuine fresh installation: if DataStore already holds persisted user/app
     *   preferences, if [remoteButtons] was already saved (even empty), if Room already has playlists
     *   ([hasExistingProviders]), or if Android reports an app upgrade ([packageWasUpdated]), existing
     *   configuration is preserved untouched and the marker is written so it never re-runs.
     * - Any user customisation, removal, backup restore, or LAN sync sets the marker via [write], so
     *   removed or modified shortcuts persist across restarts and updates.
     */
    suspend fun initializeFreshInstallRemoteButtons(
        hasExistingProviders: suspend () -> Boolean = { false },
        packageWasUpdated: () -> Boolean = { false },
        currentVersionName: String? = null,
        currentVersionCode: Int? = null,
    ): Boolean {
        val providersExist = runCatching { hasExistingProviders() }.getOrDefault(false)
        val upgraded = runCatching { packageWasUpdated() }.getOrDefault(false)
        var applied = false
        var skipReason: String? = null
        prefs.edit { p ->
            if (p[KEY_REMOTE_BUTTONS_FRESH_DEFAULT_INIT] == true) {
                skipReason = "already_initialized"
                return@edit
            }
            val hasStoredRemoteButtons = p.contains(remoteButtons)
            val nonStartupKeys = p.asMap().keys.map { it.name }.filter { it !in FRESH_INSTALL_IGNORABLE_KEYS }
            val hasNonStartupPrefs = nonStartupKeys.isNotEmpty()
            val storedVersion = p[KEY_UPDATER_LAST_INSTALLED_VERSION]
            val storedVersionCode = p[KEY_UPDATER_LAST_INSTALLED_VERSION_CODE]
            val hasEarlierVersionStamp = (storedVersion != null && currentVersionName != null && storedVersion != currentVersionName) ||
                (storedVersionCode != null && currentVersionCode != null && storedVersionCode != currentVersionCode)
            val isFreshInstall = !hasStoredRemoteButtons &&
                !hasNonStartupPrefs &&
                !providersExist &&
                !upgraded &&
                !hasEarlierVersionStamp
            if (isFreshInstall) {
                p[remoteButtons] = DEFAULT_FRESH_REMOTE_BUTTONS
                applied = true
            } else {
                skipReason = listOfNotNull(
                    "storedRemoteButtons".takeIf { hasStoredRemoteButtons },
                    "existingPrefs(${nonStartupKeys.size})".takeIf { hasNonStartupPrefs },
                    "existingProviders".takeIf { providersExist },
                    "packageUpdated".takeIf { upgraded },
                    "earlierVersion".takeIf { hasEarlierVersionStamp },
                ).joinToString(",")
            }
            p[KEY_REMOTE_BUTTONS_FRESH_DEFAULT_INIT] = true
        }
        runCatching {
            if (applied) {
                android.util.Log.i("SettingsRepository", "Initialised fresh-install remote button default: $DEFAULT_FRESH_REMOTE_BUTTONS")
            } else if (skipReason != "already_initialized") {
                android.util.Log.i("SettingsRepository", "Preserved existing remote buttons (skipped fresh default: $skipReason)")
            }
        }
        return applied
    }

    suspend fun update(change: (AppSettings) -> AppSettings) {
        prefs.edit { p ->
            val before = p.toSettings()
            val after = change(before).clamped()
            val explicitRandomiseChoice = after.randomisePlaylistCatalogues != before.randomisePlaylistCatalogues ||
                after.vodSort != before.vodSort
            p.write(after, explicitRandomiseChoice = explicitRandomiseChoice)
        }
    }

    private fun Preferences.toSettings(): AppSettings {
        val d = AppSettings()
        val storedVodSort = VodSort.entries.find { it.name == this[vodSort] }
        return AppSettings(
            theme = themeIdOf(this[theme]),
            themeColour = ThemeColour.entries.find { it.name == this[themeColour] } ?: d.themeColour,
            autoplayOnScroll = this[autoplay] ?: d.autoplayOnScroll, okFullScreen = this[okFullScreen] ?: d.okFullScreen,
            audioDecoder = this[decoder]?.let { n -> AudioDecoder.entries.find { it.name == n } } ?: d.audioDecoder,
            audioDelayMs = this[audioDelay] ?: d.audioDelayMs,
            channelAudioDelays = this[channelAudioDelays] ?: d.channelAudioDelays,
            bufferSeconds = this[bufferSeconds] ?: d.bufferSeconds,
            skipForwardS = this[skipForwardS] ?: d.skipForwardS,
            skipBackS = this[skipBackS] ?: d.skipBackS,
            mediaKeysSkip = this[mediaKeysSkip] ?: d.mediaKeysSkip,
            lastChannelOnStart = LastChannelOnStart.entries.find { it.name == this[lastChannelOnStartMode] }
                ?: this[lastChannelOnStart]?.let { if (it) LastChannelOnStart.FULL_SCREEN else LastChannelOnStart.OFF }
                ?: d.lastChannelOnStart,
            confirmExit = this[confirmExit] ?: d.confirmExit,
            zapLeftRight = this[zapLeftRight] ?: d.zapLeftRight,
            dpadKeys = this[dpadKeys] ?: d.dpadKeys,
            remoteButtons = this[remoteButtons] ?: d.remoteButtons,
            numberKeysForChannels = this[numberKeysForChannels] ?: d.numberKeysForChannels,
            backToFullScreen = this[backToFullScreen] ?: d.backToFullScreen,
            backToCategories = this[backToCategories] ?: d.backToCategories,
            showChannelNumbers = this[showChannelNumbers] ?: d.showChannelNumbers,
            themeDark = this[themeDark] ?: d.themeDark,
            clock24h = this[clock24h] ?: d.clock24h,
            playerClock = PlayerClock.entries.find { it.name == this[playerClock] }
                ?: this[oldPlayerClock]?.let { if (it) PlayerClock.ALL else PlayerClock.OFF } ?: d.playerClock,
            showDate = this[showDate] ?: d.showDate,
            guidesOff = this[guidesOff].orEmpty(),
            topMenuOrder = this[topMenuOrder]?.split(',')?.filter { it.isNotEmpty() }.orEmpty(),
            // One KEY=name per line, split at the first '=' (names may hold one; cleanTabName keeps newlines out).
            topMenuNames = this[topMenuNames]?.lines()?.mapNotNull { e -> e.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }?.toMap().orEmpty(),
            topMenuHidden = this[topMenuHidden]?.split(',')?.filter { it.isNotEmpty() }?.toSet().orEmpty(),
            topMenuStyle = TopMenuStyle.entries.find { it.name == this[topMenuStyle] } ?: d.topMenuStyle,
            topMenuDim = TopMenuDim.entries.find { it.name == this[topMenuDim] } ?: d.topMenuDim,
            topMenuOpenOnHighlight = this[topMenuOpenOnHighlight] ?: d.topMenuOpenOnHighlight,
            homeOn = this[homeOn] ?: d.homeOn,
            homeHidden = this[homeHidden]?.split(',')?.filter { it.isNotEmpty() }?.toSet().orEmpty(),
            homeOrder = this[homeOrder]?.split(',')?.filter { it.isNotEmpty() }.orEmpty(),
            seenThemes = this[seenThemes].orEmpty(),
            sportsTab = this[sportsTab] ?: d.sportsTab, vodTabs = this[vodTabs] ?: d.vodTabs, vodAllOneList = this[vodAllOneList] ?: d.vodAllOneList, playlistOrder = this[playlistOrder] ?: d.playlistOrder, vodRecentlyAdded = this[vodRecentlyAdded] ?: d.vodRecentlyAdded, removeVodTitlePrefixes = this[removeVodTitlePrefixes] ?: d.removeVodTitlePrefixes, mergeIptvStremioSearch = this[mergeIptvStremioSearch] ?: d.mergeIptvStremioSearch, randomisePlaylistCatalogues = if (this[KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] == true || this[KEY_RANDOMISE_CATALOGUES_EXPLICIT] == true) (this[randomisePlaylistCatalogues] ?: d.randomisePlaylistCatalogues) else d.randomisePlaylistCatalogues, preferredPlaybackQuality = PreferredPlaybackQuality.entries.find { it.name == this[preferredPlaybackQuality] } ?: d.preferredPlaybackQuality, vodTrending = this[vodTrending] ?: d.vodTrending, vodAutoLibrary = this[vodAutoLibrary] ?: d.vodAutoLibrary, vodAutoLibraryAll = this[vodAutoLibraryAll] ?: d.vodAutoLibraryAll, spoilerFree = this[spoilerFree] ?: d.spoilerFree, sportsReminders = this[sportsReminders] ?: d.sportsReminders, matchFrameRate = this[matchFrameRate] ?: d.matchFrameRate, homeLive = this[homeLive] ?: d.homeLive, homeVod = this[homeVod] ?: d.homeVod, nameGuideAuto = this[nameGuideAuto] ?: d.nameGuideAuto, nameGuideChannels = this[nameGuideChannels] ?: d.nameGuideChannels, sports = this[sports]?.let { it + (d.sports - (this[sportsKnown] ?: SPORTS_0_7)) } ?: d.sports, sportsSport = this[sportsSport] ?: d.sportsSport,
            sportsLeagues = this[sportsLeagues] ?: d.sportsLeagues, sportsTeams = this[sportsTeams] ?: d.sportsTeams,
            sportsPreviewFade = this[sportsPreviewFade] ?: d.sportsPreviewFade, sportsTeamResults = this[sportsTeamResults] ?: d.sportsTeamResults,
            sportsFocusPreview = this[sportsFocusPreview] ?: d.sportsFocusPreview,
            themeLooks = this[themeLooks]?.split('|')?.mapNotNull { e -> e.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }?.toMap().orEmpty(),
            liveSubtitlesOn = this[liveSubtitlesOn] ?: d.liveSubtitlesOn,
            videoAspect = VideoAspect.entries.find { it.name == this[videoAspect] } ?: d.videoAspect,
            mergeChannels = this[mergeChannels] ?: d.mergeChannels,
            mergeAcross = this[mergeAcross] ?: d.mergeAcross,
            mergeBy = MergeBy.entries.find { it.name == this[mergeBy] } ?: d.mergeBy,
            vodTwoRows = this[vodTwoRows] ?: d.vodTwoRows,
            logoSize = LogoSize.entries.find { it.name == this[logoSize] } ?: d.logoSize,
            titleSize = TitleSize.entries.find { it.name == this[titleSize] } ?: d.titleSize,
            vodTitleSize = TitleSize.entries.find { it.name == this[vodTitleSize] } ?: d.vodTitleSize,
            epgTextSize = EpgTextSize.entries.find { it.name == this[epgTextSize] } ?: d.epgTextSize,
            guideDisplay = GuideChannelDisplay.entries.find { it.name == this[guideDisplay] } ?: if (this[guideLogos] == true) GuideChannelDisplay.LOGO else d.guideDisplay,
            posterSource = PosterSource.entries.find { it.name == this[posterSource] }?.let { stored ->
                if (this[KEY_POSTER_SOURCE_V132_MIGRATED] != true && stored == PosterSource.BETTER_POSTERS_FIRST) {
                    PosterSource.PLAYLIST_ONLY
                } else {
                    stored
                }
            } ?: d.posterSource,
            vodSort = storedVodSort ?: d.vodSort,
            parentalOn = this[parentalOn] ?: d.parentalOn,
            parentalPin = this[parentalPin], parentalWord = this[parentalWord],
            ageLimit = com.matflixtv.app.data.parental.AgeLimit.entries.find { it.name == this[ageLimit] } ?: d.ageLimit,
            unlockFor = com.matflixtv.app.data.parental.UnlockFor.entries.find { it.name == this[unlockFor] } ?: d.unlockFor,
            lockUnrated = this[lockUnrated] ?: d.lockUnrated, lockSettings = this[lockSettings] ?: d.lockSettings,
            catchUpOn = this[catchUpOn] ?: d.catchUpOn,
            holdBackOther = this[holdBackOther] ?: d.holdBackOther,
            holdBackToPlaying = this[holdBackToPlaying] ?: d.holdBackToPlaying,
            guideTimeoutMin = this[guideTimeoutMin] ?: d.guideTimeoutMin,
            descScrollSec = this[descScrollSec] ?: d.descScrollSec,
            favouritesSortBy = this[favouritesSortBy]?.let { n -> com.matflixtv.app.data.db.SortBy.entries.find { it.name == n } },
            headerSize = HeaderSize.entries.find { it.name == this[headerSize] } ?: d.headerSize,
            previewFade = this[previewFade] ?: d.previewFade,
            startOnBoot = this[startOnBoot] ?: d.startOnBoot,
            epgUpdateIntervalHours = this[interval] ?: d.epgUpdateIntervalHours,
            playlistUpdateHours = this[playlistHours] ?: d.playlistUpdateHours,
            serverUpdateHours = this[serverHours] ?: this[playlistHours] ?: d.serverUpdateHours,
            mediaServerUpdateOnStart = this[mediaServerOnStart] ?: d.mediaServerUpdateOnStart,
            allowStremioAddonFallback = this[allowStremioAddonFallback] ?: d.allowStremioAddonFallback,
            epgUpdateOnStart = this[epgOnStart] ?: d.epgUpdateOnStart,
            updateSpeed = UpdateSpeed.entries.find { it.name == this[updateSpeed] } ?: d.updateSpeed,
            leftHoldCatchUp = this[leftHoldCatchUp] ?: d.leftHoldCatchUp,
            wrapChannelList = this[wrapChannelList] ?: d.wrapChannelList,
            reminderSwitch = this[reminderSwitch] ?: d.reminderSwitch,
            epgUpdateOnPlaylistChange = this[epgOnPlaylist] ?: d.epgUpdateOnPlaylistChange,
            epgDaysToKeep = this[daysToKeep] ?: d.epgDaysToKeep,
            epgPastDays = this[pastDays] ?: d.epgPastDays,
            lastLiveChannelId = this[lastChannel],
            lastLiveEntryKey = this[lastEntry],
            lastGuideCategories = this[lastGuideCategories]?.lines()?.mapNotNull { line ->
                val parts = line.split('=', limit = 2)
                if (parts.size == 2) parts[0].toLongOrNull()?.let { id -> id to parts[1] } else null
            }?.toMap().orEmpty(),
            matchTvLanguage = this[matchLanguage] ?: d.matchTvLanguage,
            logoOrder = order(this[logoOrder] ?: this[oldLogoSource]?.let(OLD_LOGO::get), LogoKind.entries) ?: d.logoOrder,
            logoCountries = this[logoCountries],
            guideOrder = order(this[guideKinds], GuideKind.entries)
                ?: order(this[guideOrder] ?: this[oldGuideSource]?.let(OLD_GUIDE::get), GuideKind.entries)?.let(::withUserGuides)
                ?: d.guideOrder,
            borrowSiblingGuide = this[borrowSibling] ?: d.borrowSiblingGuide,
            hideHeaderChannels = this[hideHeaders] ?: d.hideHeaderChannels,
            removeNameSymbols = this[nameSymbols] ?: d.removeNameSymbols,
            capitaliseNames = this[capitaliseNames] ?: d.capitaliseNames,
            showDateTime = this[showDateTime] ?: d.showDateTime,
            showPing = this[showPing] ?: d.showPing,
            showRecent = this[showRecent] ?: d.showRecent,
            showLiveBadge = this[showLiveBadge] ?: d.showLiveBadge,
            showCatchUpCategory = this[showCatchUpCategory] ?: d.showCatchUpCategory,
            showNavHints = this[showNavHints] ?: d.showNavHints,
            showCategoryCounts = this[showCategoryCounts] ?: d.showCategoryCounts,
            showOverlayRecents = this[showOverlayRecents] ?: d.showOverlayRecents,
            railHoldJump = this[railHoldJump] ?: d.railHoldJump,
            railHoldSides = this[railHoldSides] ?: d.railHoldSides,
            genreGroups = this[genreGroups] ?: d.genreGroups,
            autoGuide = this[autoGuide] ?: d.autoGuide, autoGuideCountry = this[autoGuideCountry] ?: d.autoGuideCountry,
            onlineSubs = this[onlineSubs] ?: d.onlineSubs,
            globalGroups = this[globalGroups] ?: d.globalGroups,
            favouritesPerPlaylist = this[favouritesPerPlaylist] ?: d.favouritesPerPlaylist,
            customColours = this[customColours] ?: d.customColours,
            railOtherPlaylists = this[railOtherPlaylists] ?: d.railOtherPlaylists,
            dateFormat = this[dateFormat]?.let { n -> DateFormat.entries.find { it.name == n } } ?: if (this[dateMonthFirst] == true) DateFormat.MD else d.dateFormat,
            clock12Colon = this[clock12Colon] ?: d.clock12Colon,
            categoriesAz = this[categoriesAz] ?: d.categoriesAz,
            channelWidth = ChannelWidth.entries.find { it.name == this[channelWidth] } ?: if (this[wideGuideNames] == true) ChannelWidth.XLARGE else d.channelWidth,
            multiPip = this[multiPip] ?: d.multiPip,
            multiFrame = this[multiFrame] ?: d.multiFrame,
            timeshiftMinutes = this[timeshiftMinutes] ?: d.timeshiftMinutes,
            liveRewindSource = LiveRewindSource.entries.find { it.name == this[liveRewindSource] } ?: d.liveRewindSource,
            markPlaying = this[markPlaying] ?: d.markPlaying,
            playlistInPlayer = this[playlistInPlayer] ?: d.playlistInPlayer, playlistInGuide = this[playlistInGuide] ?: d.playlistInGuide, railDocked = this[railDocked] ?: d.railDocked, autoHideMenu = this[autoHideMenu] ?: d.autoHideMenu, railOpenOnFocus = this[railOpenOnFocus] ?: d.railOpenOnFocus,
            autoplayNext = this[autoplayNext] ?: d.autoplayNext,
            nextEpisodeThresholdSec = this[nextEpisodeThresholdSec] ?: d.nextEpisodeThresholdSec,
            autoLinkCatchUp = this[autoLinkCatchUp] ?: d.autoLinkCatchUp,
            externalPlayer = this[externalPlayer] ?: d.externalPlayer,
            guideRows = this[guideRows] ?: d.guideRows,
            multiLineGuide = this[multiLineGuide] ?: d.multiLineGuide,
            subtitlesOn = this[subtitlesOn] ?: d.subtitlesOn,
            subtitleLanguage = this[subtitleLanguage],
            backupFolder = this[backupFolder],
            recordingOn = this[recordingOn] ?: d.recordingOn,
            recordButtons = this[recordButtons] ?: d.recordButtons,
            recordTo = com.matflixtv.app.recording.RecStorage.entries.find { it.name == this[recordTo] } ?: d.recordTo,
            shiftTo = com.matflixtv.app.recording.RecStorage.entries.find { it.name == this[shiftTo] } ?: d.shiftTo,
            recordUsbPath = this[recordUsbPath],
            startEarlyMin = this[startEarly] ?: d.startEarlyMin,
            endLateMin = this[endLate] ?: d.endLateMin,
            keepAwake = this[keepAwake] ?: d.keepAwake,
            smbServer = this[smbServer] ?: "",
            smbShare = this[smbShare] ?: "",
            smbFolder = this[smbFolder] ?: "",
            smbUser = this[smbUser] ?: "",
            smbPassword = com.matflixtv.app.data.security.Secrets.decrypt(this[smbPassword]) ?: "",
            onlineSubsKey = com.matflixtv.app.data.security.Secrets.decrypt(this[onlineSubsKey]) ?: "",
            tmdbOn = this[tmdbOn] ?: d.tmdbOn,
            tmdbKey = com.matflixtv.app.data.security.Secrets.decrypt(this[tmdbKey]) ?: "",
            introDbEnabled = this[introDbEnabled] ?: d.introDbEnabled,
        ).clamped()
    }

    private fun MutablePreferences.write(s: AppSettings, explicitRandomiseChoice: Boolean = false) {
        this[theme] = s.theme.name
        this[themeColour] = s.themeColour.name
        this[autoplay] = s.autoplayOnScroll
        this[okFullScreen] = s.okFullScreen
        this[decoder] = s.audioDecoder.name
        this[audioDelay] = s.audioDelayMs
        this[channelAudioDelays] = s.channelAudioDelays
        this[bufferSeconds] = s.bufferSeconds
        this[skipForwardS] = s.skipForwardS
        this[skipBackS] = s.skipBackS
        this[mediaKeysSkip] = s.mediaKeysSkip
        this[lastChannelOnStartMode] = s.lastChannelOnStart.name
        this[lastChannelOnStart] = s.lastChannelOnStart == LastChannelOnStart.FULL_SCREEN
        this[confirmExit] = s.confirmExit
        this[zapLeftRight] = s.zapLeftRight
        this[dpadKeys] = s.dpadKeys
        this[remoteButtons] = s.remoteButtons
        this[KEY_REMOTE_BUTTONS_FRESH_DEFAULT_INIT] = true
        this[numberKeysForChannels] = s.numberKeysForChannels
        this[backToFullScreen] = s.backToFullScreen
        this[backToCategories] = s.backToCategories
        this[showChannelNumbers] = s.showChannelNumbers
        this[themeDark] = s.themeDark
        this[clock24h] = s.clock24h
        this[playerClock] = s.playerClock.name
        this[showDate] = s.showDate
        this[guidesOff] = s.guidesOff
        this[topMenuOrder] = s.topMenuOrder.joinToString(",")
        this[topMenuNames] = s.topMenuNames.entries.joinToString("\n") { "${it.key}=${it.value}" }
        this[topMenuHidden] = s.topMenuHidden.joinToString(",")
        this[topMenuStyle] = s.topMenuStyle.name
        this[topMenuDim] = s.topMenuDim.name
        this[topMenuOpenOnHighlight] = s.topMenuOpenOnHighlight
        this[homeHidden] = s.homeHidden.joinToString(",")
        this[homeOn] = s.homeOn
        this[homeOrder] = s.homeOrder.joinToString(",")
        this[seenThemes] = s.seenThemes
        this[sportsTab] = s.sportsTab; this[vodTabs] = s.vodTabs; this[vodAllOneList] = s.vodAllOneList; this[playlistOrder] = s.playlistOrder; this[vodRecentlyAdded] = s.vodRecentlyAdded; this[removeVodTitlePrefixes] = s.removeVodTitlePrefixes; this[mergeIptvStremioSearch] = s.mergeIptvStremioSearch
        if (explicitRandomiseChoice) {
            this[randomisePlaylistCatalogues] = s.randomisePlaylistCatalogues
            this[KEY_RANDOMISE_CATALOGUES_EXPLICIT] = true
            this[KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] = true
        } else if (this[KEY_RANDOMISE_CATALOGUES_V141_MIGRATED] == true || this[KEY_RANDOMISE_CATALOGUES_EXPLICIT] == true) {
            this[randomisePlaylistCatalogues] = s.randomisePlaylistCatalogues
        }
        this[preferredPlaybackQuality] = s.preferredPlaybackQuality.name; this[vodTrending] = s.vodTrending; this[vodAutoLibrary] = s.vodAutoLibrary; this[vodAutoLibraryAll] = s.vodAutoLibraryAll; this[spoilerFree] = s.spoilerFree; this[sportsReminders] = s.sportsReminders; this[matchFrameRate] = s.matchFrameRate; this[homeLive] = s.homeLive; this[homeVod] = s.homeVod; this[nameGuideAuto] = s.nameGuideAuto; this[nameGuideChannels] = s.nameGuideChannels; this[sports] = s.sports; this[sportsKnown] = AppSettings().sports; this[sportsSport] = s.sportsSport
        this[sportsLeagues] = s.sportsLeagues; this[sportsTeams] = s.sportsTeams; this[sportsPreviewFade] = s.sportsPreviewFade; this[sportsTeamResults] = s.sportsTeamResults; this[sportsFocusPreview] = s.sportsFocusPreview
        this[themeLooks] = s.themeLooks.entries.joinToString("|") { "${it.key}=${it.value}" }
        this[liveSubtitlesOn] = s.liveSubtitlesOn
        this[videoAspect] = s.videoAspect.name
        this[mergeChannels] = s.mergeChannels
        this[mergeAcross] = s.mergeAcross
        this[mergeBy] = s.mergeBy.name
        this[vodTwoRows] = s.vodTwoRows
        this[titleSize] = s.titleSize.name
        this[logoSize] = s.logoSize.name
        this[vodTitleSize] = s.vodTitleSize.name
        this[epgTextSize] = s.epgTextSize.name
        this[guideDisplay] = s.guideDisplay.name
        this[posterSource] = s.posterSource.name
        this[KEY_POSTER_SOURCE_V132_MIGRATED] = true
        this[vodSort] = s.vodSort.name
        this[parentalOn] = s.parentalOn
        if (s.parentalPin != null) this[parentalPin] = s.parentalPin else remove(parentalPin)
        if (s.parentalWord != null) this[parentalWord] = s.parentalWord else remove(parentalWord)
        this[ageLimit] = s.ageLimit.name
        this[unlockFor] = s.unlockFor.name
        this[lockUnrated] = s.lockUnrated
        this[lockSettings] = s.lockSettings
        this[catchUpOn] = s.catchUpOn
        this[holdBackOther] = s.holdBackOther
        this[holdBackToPlaying] = s.holdBackToPlaying
        this[guideTimeoutMin] = s.guideTimeoutMin
        this[descScrollSec] = s.descScrollSec
        s.favouritesSortBy?.let { this[favouritesSortBy] = it.name } ?: remove(favouritesSortBy)
        this[headerSize] = s.headerSize.name
        this[previewFade] = s.previewFade
        this[startOnBoot] = s.startOnBoot
        this[interval] = s.epgUpdateIntervalHours
        this[playlistHours] = s.playlistUpdateHours
        this[serverHours] = s.serverUpdateHours
        this[mediaServerOnStart] = s.mediaServerUpdateOnStart
        this[allowStremioAddonFallback] = s.allowStremioAddonFallback
        this[epgOnStart] = s.epgUpdateOnStart
        this[updateSpeed] = s.updateSpeed.name
        this[leftHoldCatchUp] = s.leftHoldCatchUp
        this[wrapChannelList] = s.wrapChannelList
        this[reminderSwitch] = s.reminderSwitch
        this[epgOnPlaylist] = s.epgUpdateOnPlaylistChange
        this[daysToKeep] = s.epgDaysToKeep
        this[pastDays] = s.epgPastDays
        this[matchLanguage] = s.matchTvLanguage
        this[logoOrder] = s.logoOrder.joinToString(",") { it.name }
        s.logoCountries?.let { this[logoCountries] = it } ?: this.remove(logoCountries)
        this[guideKinds] = s.guideOrder.joinToString(",") { it.name }
        this[borrowSibling] = s.borrowSiblingGuide
        this[hideHeaders] = s.hideHeaderChannels
        this[nameSymbols] = s.removeNameSymbols
        this[capitaliseNames] = s.capitaliseNames
        this[showDateTime] = s.showDateTime
        this[showPing] = s.showPing
        this[showRecent] = s.showRecent
        this[showLiveBadge] = s.showLiveBadge
        this[showCatchUpCategory] = s.showCatchUpCategory
        this[showNavHints] = s.showNavHints
        this[showCategoryCounts] = s.showCategoryCounts
        this[showOverlayRecents] = s.showOverlayRecents
        this[railHoldJump] = s.railHoldJump
        this[railHoldSides] = s.railHoldSides
        this[genreGroups] = s.genreGroups
        this[autoGuide] = s.autoGuide; this[autoGuideCountry] = s.autoGuideCountry
        this[onlineSubs] = s.onlineSubs
        this[globalGroups] = s.globalGroups
        this[favouritesPerPlaylist] = s.favouritesPerPlaylist
        this[customColours] = s.customColours
        this[railOtherPlaylists] = s.railOtherPlaylists
        this[dateFormat] = s.dateFormat.name
        this[clock12Colon] = s.clock12Colon
        this[categoriesAz] = s.categoriesAz
        this[channelWidth] = s.channelWidth.name
        this[markPlaying] = s.markPlaying
        this[playlistInPlayer] = s.playlistInPlayer; this[playlistInGuide] = s.playlistInGuide; this[railDocked] = s.railDocked; this[autoHideMenu] = s.autoHideMenu; this[railOpenOnFocus] = s.railOpenOnFocus
        this[timeshiftMinutes] = s.timeshiftMinutes
        this[liveRewindSource] = s.liveRewindSource.name
        this[multiPip] = s.multiPip
        this[multiFrame] = s.multiFrame
        this[autoplayNext] = s.autoplayNext
        this[nextEpisodeThresholdSec] = s.nextEpisodeThresholdSec
        this[autoLinkCatchUp] = s.autoLinkCatchUp
        this[externalPlayer] = s.externalPlayer
        this[subtitlesOn] = s.subtitlesOn
        this[guideRows] = s.guideRows
        this[multiLineGuide] = s.multiLineGuide
        s.subtitleLanguage?.let { this[subtitleLanguage] = it } ?: remove(subtitleLanguage)
        s.backupFolder?.let { this[backupFolder] = it } ?: remove(backupFolder)
        s.lastLiveChannelId?.let { this[lastChannel] = it } ?: remove(lastChannel)
        s.lastLiveEntryKey?.let { this[lastEntry] = it } ?: remove(lastEntry)
        if (s.lastGuideCategories.isEmpty()) remove(lastGuideCategories)
        else this[lastGuideCategories] = s.lastGuideCategories.entries.joinToString("\n") { "${it.key}=${it.value}" }
        this[recordingOn] = s.recordingOn
        this[recordButtons] = s.recordButtons
        this[recordTo] = s.recordTo.name
        this[shiftTo] = s.shiftTo.name
        s.recordUsbPath?.let { this[recordUsbPath] = it } ?: remove(recordUsbPath)
        this[startEarly] = s.startEarlyMin
        this[endLate] = s.endLateMin
        this[keepAwake] = s.keepAwake
        this[smbServer] = s.smbServer
        this[smbShare] = s.smbShare
        this[smbFolder] = s.smbFolder
        this[smbUser] = s.smbUser
        // Re-encrypt only when changed: Secrets.encrypt of the same text gives a new ciphertext each time.
        if (com.matflixtv.app.data.security.Secrets.decrypt(this[smbPassword]).orEmpty() != s.smbPassword) {
            this[smbPassword] = com.matflixtv.app.data.security.Secrets.encrypt(s.smbPassword).orEmpty()
        }
        if (com.matflixtv.app.data.security.Secrets.decrypt(this[onlineSubsKey]).orEmpty() != s.onlineSubsKey) {
            this[onlineSubsKey] = com.matflixtv.app.data.security.Secrets.encrypt(s.onlineSubsKey).orEmpty()
        }
        this[tmdbOn] = s.tmdbOn
        if (com.matflixtv.app.data.security.Secrets.decrypt(this[tmdbKey]).orEmpty() != s.tmdbKey) {
            this[tmdbKey] = com.matflixtv.app.data.security.Secrets.encrypt(s.tmdbKey).orEmpty()
        }
        this[introDbEnabled] = s.introDbEnabled
    }

    /** True once existing Stremio installations have completed the one-time catalogue membership recovery refresh. */
    suspend fun isStremioCatalogMembershipRefreshDone(): Boolean =
        prefs.data.first()[KEY_STREMIO_CATALOG_MEMBERSHIP_REFRESH_V1] == true

    /** Marks the one-time Stremio catalogue membership recovery refresh as completed for this installation. */
    suspend fun markStremioCatalogMembershipRefreshDone() {
        prefs.edit { it[KEY_STREMIO_CATALOG_MEMBERSHIP_REFRESH_V1] = true }
    }

    companion object {
        internal val KEY_POSTER_SOURCE_V132_MIGRATED = booleanPreferencesKey("poster_source_v132_migrated")
        internal val KEY_RANDOMISE_CATALOGUES_V141_MIGRATED = booleanPreferencesKey("randomise_playlist_catalogues_v141_migrated")
        internal val KEY_RANDOMISE_CATALOGUES_EXPLICIT = booleanPreferencesKey("randomise_playlist_catalogues_explicit")
        internal val KEY_REMOTE_BUTTONS_FRESH_DEFAULT_INIT = booleanPreferencesKey("remote_buttons_fresh_default_v1")
        internal val KEY_STREMIO_CATALOG_MEMBERSHIP_REFRESH_V1 = booleanPreferencesKey("stremio_catalog_membership_refresh_v1")
        private val KEY_UPDATER_LAST_INSTALLED_VERSION = stringPreferencesKey("last_installed_version")
        private val KEY_UPDATER_LAST_INSTALLED_VERSION_CODE = intPreferencesKey("last_installed_version_code")

        /**
         * Updater keys that may be stamped concurrently by `MainActivity.onStart()` on first launch.
         * Any other persisted preference key proves this is an existing installation rather than a fresh install.
         */
        private val FRESH_INSTALL_IGNORABLE_KEYS = setOf(
            "last_installed_version",
            "last_installed_version_code",
            "notes_seen",
            "notes_seen_code",
        )

        private val OLD_LOGO = mapOf("PLAYLIST" to "PLAYLIST", "PLAYLIST_FILLED" to "PLAYLIST,OPEN_SOURCE", "TV_LOGOS" to "OPEN_SOURCE",
            "MY_PACK" to "PACK,PLAYLIST", "MY_PACK_FILLED" to "PACK,OPEN_SOURCE,PLAYLIST")
        private val OLD_GUIDE = mapOf("PLAYLIST" to "PLAYLIST", "PLAYLIST_FILLED" to "PLAYLIST,OPEN_SOURCE", "EPGSHARE" to "OPEN_SOURCE")

        /** Known names in order, no repeats; null when nothing usable is left (the first priority can't be empty). */
        private fun <T : Enum<T>> order(s: String?, all: List<T>): List<T>? =
            s?.split(',')?.mapNotNull { n -> all.find { it.name == n.trim() } }?.distinct()?.takeIf { it.isNotEmpty() }
    }
}

/** The sports before "sports_known" was saved (0.7.x). */
private val SPORTS_0_7 = setOf("soccer", "football", "basketball", "hockey", "rugby", "cricket")
