package com.matflixtv.app.data.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()
    // Own scope, not runTest's: DataStore keeps a coroutine alive that runTest would wait on.
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val prefs by lazy { PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("t.preferences_pb") } }
    private val repo by lazy { SettingsRepository(prefs) }

    @After fun tearDown() = scope.cancel()

    @Test fun defaultsMatchSpec() = runTest { assertEquals(AppSettings(), repo.settings.first()) }

    @Test fun updateRoundTripsEveryField() = runTest {
        val s = AppSettings(ThemeId.CELESTIAL_GLASS, true, AudioDecoder.HARDWARE, LastChannelOnStart.PREVIEW, false, true, 24, true, false, 14, 0, 42L, true)
            .copy(logoSize = LogoSize.LARGE, multiPip = true, timeshiftMinutes = 30, subtitlesOn = true, subtitleLanguage = "fr", zapLeftRight = true, backToFullScreen = true, showChannelNumbers = true, themeDark = true, clock24h = false, playerClock = PlayerClock.LIVE, liveSubtitlesOn = true, headerSize = HeaderSize.SMALL, previewFade = false, vodTwoRows = true,
                showDate = false, themeLooks = mapOf("CELESTIAL_GLASS" to "TEAL;true;7;MEDIUM;false"), guidesOff = setOf("https://g/ie1.xml.gz"), channelWidth = ChannelWidth.LARGE, dpadKeys = "LEFT=GUIDE")
            .copy(topMenuOrder = listOf("SETTINGS", "LIVE"), topMenuNames = mapOf("LIVE" to "TV Guide = now"), topMenuHidden = setOf("SPORTS"), topMenuStyle = TopMenuStyle.ICON, topMenuDim = TopMenuDim.STRONG, topMenuOpenOnHighlight = true, homeHidden = setOf("sport", "multiview"), homeOrder = listOf("recent", "movies"))
            .copy(numberKeysForChannels = false, remoteButtons = "183=LAST_CHANNEL,8=LIVE", removeVodTitlePrefixes = true, mediaServerUpdateOnStart = true)
        repo.update { s }
        assertEquals(s, repo.settings.first())
    }

    @Test fun oldPlayerClockOnReadsUniversal() = runTest {
        prefs.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("player_clock")] = true }
        assertEquals(PlayerClock.ALL, repo.settings.first().playerClock)
    }

    @Test fun oldWideChannelNamesReadsAsXLarge() = runTest {
        prefs.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("wide_guide_names")] = true }
        assertEquals(ChannelWidth.XLARGE, repo.settings.first().channelWidth)
    }

    @Test fun oldMonthFirstReadsAsMonthDayFormat() = runTest {
        prefs.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("date_month_first")] = true }
        assertEquals(DateFormat.MD, repo.settings.first().dateFormat)
        repo.update { it.copy(dateFormat = DateFormat.D_MON_Y) }
        assertEquals(DateFormat.D_MON_Y, repo.settings.first().dateFormat)
    }

    @Test fun dateFormatsShowTheWeekdayOnce() {
        val d = java.time.LocalDate.of(2026, 12, 15)
        fun f(x: DateFormat) = java.time.format.DateTimeFormatter.ofPattern(com.matflixtv.app.ui.dayDatePattern(x), java.util.Locale.UK).format(d)
        assertEquals("Tue 15/12", f(DateFormat.DM))
        assertEquals("Tue 12/15/26", f(DateFormat.MDY))
        assertEquals("Tuesday 15 December 2026", f(DateFormat.FULL))
    }

    @Test fun aSportAddedSinceIsSwitchedOnButAHiddenOneStaysHidden() = runTest {
        // Saved by 0.7.x (no "sports_known"), with cricket switched off.
        prefs.edit { it[androidx.datastore.preferences.core.stringSetPreferencesKey("sports")] = setOf("soccer", "football", "basketball", "hockey", "rugby") }
        val s = repo.settings.first().sports
        assertEquals(true, "racing" in s)
        assertFalse("cricket" in s)
        repo.update { it.copy(sports = it.sports - "racing") }
        assertFalse("racing" in repo.settings.first().sports)
    }

    @Test fun eachThemeKeepsItsOwnLook() {
        val liquid = AppSettings().copy(headerSize = HeaderSize.MEDIUM, themeColour = ThemeColour.TEAL).withTheme(ThemeId.LIQUID_GLASS)
        assertEquals(HeaderSize.LARGE, liquid.headerSize) // Celestial's Medium doesn't carry over
        assertEquals(ThemeColour.DEFAULT, liquid.themeColour)
        val back = liquid.copy(guideRows = 8).withTheme(ThemeId.CELESTIAL_GLASS)
        assertEquals(HeaderSize.MEDIUM, back.headerSize)
        assertEquals(ThemeColour.TEAL, back.themeColour)
        assertEquals(5, back.guideRows)
        assertEquals(8, back.withTheme(ThemeId.LIQUID_GLASS).guideRows)
        assertEquals(AppSettings().copy(confirmExit = false), back.copy(confirmExit = false, channelWidth = ChannelWidth.LARGE, topMenuOrder = listOf("SETTINGS"), topMenuNames = mapOf("LIVE" to "TV"), topMenuHidden = setOf("SPORTS"),
            topMenuStyle = TopMenuStyle.NAME, topMenuDim = TopMenuDim.STRONG, topMenuOpenOnHighlight = true, homeHidden = setOf("sport")).resetAppearance())
    }

    @Test fun channelsInGuideFollowsHeaderSize() {
        val med = AppSettings().withHeader(HeaderSize.MEDIUM)
        assertEquals(7, med.guideRows)                        // 5 at Large ≈ 6.6 at Medium on a 1080p TV
        assertEquals(5, med.withHeader(HeaderSize.LARGE).guideRows)
        assertEquals((8..14).toList(), guideRowChoices(HeaderSize.SMALL, liquid = false))
        assertEquals(14, AppSettings(guideRows = 9).withHeader(HeaderSize.SMALL).guideRows)
    }

    @Test fun subtitleLanguageClearsToNull() = runTest {
        repo.update { it.copy(subtitleLanguage = "fr") }
        repo.update { it.copy(subtitleLanguage = null) }
        assertEquals(null, repo.settings.first().subtitleLanguage)
    }

    @Test fun unknownHeaderSizeFallsBackToLarge() = runTest {
        prefs.edit { it[stringPreferencesKey("header_size")] = "HUGE" }
        assertEquals(HeaderSize.LARGE, repo.settings.first().headerSize)
    }

    @Test fun themeRoundTrips() = runTest {
        repo.update { it.copy(theme = ThemeId.CELESTIAL_GLASS) }
        assertEquals(ThemeId.CELESTIAL_GLASS, repo.settings.first().theme)
        prefs.edit { it[stringPreferencesKey("theme")] = "MIDNIGHT" }
        assertEquals(ThemeId.CELESTIAL_GLASS, repo.settings.first().theme)
    }

    @Test fun themeColourRoundTripsAndUnknownReadsDefault() = runTest {
        repo.update { it.copy(themeColour = ThemeColour.TEAL) }
        assertEquals(ThemeColour.TEAL, repo.settings.first().themeColour)
        prefs.edit { it[stringPreferencesKey("theme_colour")] = "nonsense" }
        assertEquals(ThemeColour.DEFAULT, repo.settings.first().themeColour)
    }

    @Test fun outOfRangeValuesAreClamped() = runTest {
        repo.update { it.copy(epgDaysToKeep = 30, epgPastDays = -1, epgUpdateIntervalHours = 5) }
        val s = repo.settings.first()
        assertEquals(14, s.epgDaysToKeep); assertEquals(0, s.epgPastDays); assertEquals(12, s.epgUpdateIntervalHours)
    }

    @Test fun clearingLastChannel() = runTest {
        repo.update { it.copy(lastLiveChannelId = 7) }; repo.update { it.copy(lastLiveChannelId = null) }
        assertNull(repo.settings.first().lastLiveChannelId)
    }

    @Test fun logoAndGuideOrdersRoundTrip() = runTest {
        repo.update { it.copy(logoOrder = listOf(LogoKind.OPEN_SOURCE, LogoKind.PLAYLIST), guideOrder = listOf(GuideKind.OPEN_SOURCE, GuideKind.PLAYLIST), borrowSiblingGuide = false) }
        val s = repo.settings.first()
        assertEquals(listOf(LogoKind.OPEN_SOURCE, LogoKind.PLAYLIST), s.logoOrder)
        assertEquals(listOf(GuideKind.OPEN_SOURCE, GuideKind.PLAYLIST), s.guideOrder); assertFalse(s.borrowSiblingGuide)
    }

    @Test fun logoCountriesRoundTripAndGoBackToAutomatic() = runTest {
        assertNull(repo.settings.first().logoCountries)
        repo.update { it.copy(logoCountries = setOf("spain")) }; assertEquals(setOf("spain"), repo.settings.first().logoCountries)
        repo.update { it.copy(logoCountries = emptySet()) }; assertEquals(emptySet<String>(), repo.settings.first().logoCountries)
        repo.update { it.copy(logoCountries = null) }; assertNull(repo.settings.first().logoCountries)
    }

    @Test fun defaultsArePlaylistUserThenOpenSource() = runTest {
        assertEquals(listOf(LogoKind.PLAYLIST, LogoKind.OPEN_SOURCE), repo.settings.first().logoOrder)
        assertEquals(listOf(GuideKind.PLAYLIST, GuideKind.USER, GuideKind.OPEN_SOURCE), repo.settings.first().guideOrder)
    }

    /** Settings saved by the single-choice options before 2026-11-12 keep their meaning. */
    @Test fun oldChoicesMigrate() = runTest {
        prefs.edit { it[stringPreferencesKey("logo_source")] = "MY_PACK_FILLED"; it[stringPreferencesKey("guide_source")] = "EPGSHARE" }
        assertEquals(listOf(LogoKind.PACK, LogoKind.OPEN_SOURCE, LogoKind.PLAYLIST), repo.settings.first().logoOrder)
        assertEquals(listOf(GuideKind.OPEN_SOURCE, GuideKind.USER), repo.settings.first().guideOrder)
        prefs.edit { it[stringPreferencesKey("logo_source")] = "TV_LOGOS"; it[stringPreferencesKey("guide_source")] = "PLAYLIST" }
        assertEquals(listOf(LogoKind.OPEN_SOURCE), repo.settings.first().logoOrder)
        assertEquals(listOf(GuideKind.PLAYLIST, GuideKind.USER), repo.settings.first().guideOrder)
    }

    @Test fun badOrdersFallBack() = runTest {
        prefs.edit { it[stringPreferencesKey("logo_order")] = "BOGUS,,PLAYLIST,PLAYLIST"; it[stringPreferencesKey("guide_order")] = "" }
        assertEquals(listOf(LogoKind.PLAYLIST), repo.settings.first().logoOrder)
        assertEquals(DEFAULT_GUIDE_ORDER, repo.settings.first().guideOrder)
    }

    private suspend fun oldGuideOrder(v: String) = prefs.edit { it[stringPreferencesKey("guide_order")] = v }.let { repo.settings.first().guideOrder }

    @Test fun oldGuideOrdersGainUserSources() = runTest {
        val P = GuideKind.PLAYLIST; val U = GuideKind.USER; val O = GuideKind.OPEN_SOURCE
        assertEquals(listOf(P, U, O), oldGuideOrder("PLAYLIST,OPEN_SOURCE"))
        assertEquals(listOf(O, P, U), oldGuideOrder("OPEN_SOURCE,PLAYLIST"))
        assertEquals(listOf(O, U), oldGuideOrder("OPEN_SOURCE"))
    }

    @Test fun leavingUserSourcesOutIsKept() = runTest {
        val order = listOf(GuideKind.PLAYLIST, GuideKind.OPEN_SOURCE)
        repo.update { it.copy(guideOrder = order) }
        assertEquals(order, repo.settings.first().guideOrder)
    }

    @Test fun guideSettingsRoundTripAndClamp() = runTest {
        assertEquals(5, repo.settings.first().guideRows); assertFalse(repo.settings.first().multiLineGuide)
        repo.update { it.copy(guideRows = 9, multiLineGuide = true) }
        assertEquals(9, repo.settings.first().guideRows); assertEquals(true, repo.settings.first().multiLineGuide)
        assertEquals(10, AppSettings(guideRows = 10).clamped().guideRows) // valid with a smaller header
        assertEquals(15, AppSettings(guideRows = 40).clamped().guideRows)
    }

    @Test fun hideHeaderChannelsRoundTrip() = runTest {
        assertFalse(repo.settings.first().hideHeaderChannels)
        repo.update { it.copy(hideHeaderChannels = true) }
        assertEquals(true, repo.settings.first().hideHeaderChannels)
    }

    @Test fun recordingSettingsRoundTripAndClamp() = runTest {
        val s = AppSettings(recordingOn = true, recordTo = com.matflixtv.app.recording.RecStorage.SMB, recordUsbPath = "/storage/AB/x",
            startEarlyMin = 5, endLateMin = 30, keepAwake = false, smbServer = "nas", smbShare = "tv", smbFolder = "Rec", smbUser = "me", smbPassword = "pw")
        repo.update { s }
        assertEquals(s, repo.settings.first())
        repo.update { it.copy(startEarlyMin = 7, endLateMin = 99) }
        repo.settings.first().let { assertEquals(2, it.startEarlyMin); assertEquals(5, it.endLateMin) }
    }

    @Test fun lastChannelOnStartMigratesLegacyBooleanAndRoundTripsModes() = runTest {
        assertEquals(LastChannelOnStart.HOME_PREVIEW, repo.settings.first().lastChannelOnStart)
        prefs.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("last_channel_on_start")] = false }
        assertEquals(LastChannelOnStart.OFF, SettingsRepository(prefs).settings.first().lastChannelOnStart)
        prefs.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("last_channel_on_start")] = true }
        assertEquals(LastChannelOnStart.FULL_SCREEN, SettingsRepository(prefs).settings.first().lastChannelOnStart)
        for (mode in LastChannelOnStart.entries) {
            repo.update { it.copy(lastChannelOnStart = mode) }
            assertEquals(mode, SettingsRepository(prefs).settings.first().lastChannelOnStart)
        }
    }

    @Test fun guideDisplayDefaultsToBothAndPreservesSavedChoice() = runTest {
        assertEquals(GuideChannelDisplay.BOTH, repo.settings.first().guideDisplay)
        repo.update { it.copy(guideDisplay = GuideChannelDisplay.NAME) }
        assertEquals(GuideChannelDisplay.NAME, SettingsRepository(prefs).settings.first().guideDisplay)
        assertEquals(GuideChannelDisplay.BOTH, repo.settings.first().resetAppearance().guideDisplay)
    }

    @Test fun posterSourceDefaultsToPlaylistArtworkAndRestoresOnReset() = runTest {
        assertEquals(PosterSource.PLAYLIST_ONLY, repo.settings.first().posterSource)
        repo.update { it.copy(posterSource = PosterSource.BETTER_POSTERS_FIRST) }
        assertEquals(PosterSource.BETTER_POSTERS_FIRST, SettingsRepository(prefs).settings.first().posterSource)
        assertEquals(PosterSource.PLAYLIST_ONLY, repo.settings.first().resetAppearance().posterSource)
    }

    @Test fun posterSourceV132MigrationMigratesBetterPostersOnceAndPreservesOtherSettings() = runTest {
        // Simulate an existing pre-1.3.2 installation with BetterPosters selected and custom settings.
        prefs.edit { p ->
            p[androidx.datastore.preferences.core.stringPreferencesKey("poster_source")] = PosterSource.BETTER_POSTERS_FIRST.name
            p[androidx.datastore.preferences.core.stringPreferencesKey("theme")] = ThemeId.LIQUID_GLASS.name
            p[androidx.datastore.preferences.core.intPreferencesKey("audio_delay_ms")] = 250
            p[androidx.datastore.preferences.core.booleanPreferencesKey("vod_two_rows")] = true
            p[androidx.datastore.preferences.core.intPreferencesKey("buffer_seconds")] = 15
        }

        // First launch on 1.3.2 migrates BetterPosters -> Playlist Artwork and marks completion.
        val migrated = repo.migratePosterSourceDefaultV132()
        assertEquals(true, migrated)
        val afterMigration = SettingsRepository(prefs).settings.first()
        assertEquals(PosterSource.PLAYLIST_ONLY, afterMigration.posterSource)
        // All other user settings remain untouched.
        assertEquals(ThemeId.LIQUID_GLASS, afterMigration.theme)
        assertEquals(250, afterMigration.audioDelayMs)
        assertEquals(true, afterMigration.vodTwoRows)
        assertEquals(15, afterMigration.bufferSeconds)
        assertEquals(true, prefs.data.first()[SettingsRepository.KEY_POSTER_SOURCE_V132_MIGRATED])

        // User manually re-enables BetterPosters after migration.
        repo.update { it.copy(posterSource = PosterSource.BETTER_POSTERS_FIRST) }
        assertEquals(PosterSource.BETTER_POSTERS_FIRST, SettingsRepository(prefs).settings.first().posterSource)

        // Subsequent app restarts and future updates must NOT repeat the migration.
        val restartedRepo = SettingsRepository(prefs)
        assertFalse(restartedRepo.migratePosterSourceDefaultV132())
        assertEquals(PosterSource.BETTER_POSTERS_FIRST, restartedRepo.settings.first().posterSource)
        assertEquals(ThemeId.LIQUID_GLASS, restartedRepo.settings.first().theme)
        assertEquals(250, restartedRepo.settings.first().audioDelayMs)
    }

    @Test fun posterSourceV132MigrationLeavesExistingPlaylistArtworkUnchanged() = runTest {
        prefs.edit { p ->
            p[androidx.datastore.preferences.core.stringPreferencesKey("poster_source")] = PosterSource.PLAYLIST_ONLY.name
            p[androidx.datastore.preferences.core.stringPreferencesKey("theme")] = ThemeId.CELESTIAL_PLUS.name
        }

        assertFalse(repo.migratePosterSourceDefaultV132())
        val after = SettingsRepository(prefs).settings.first()
        assertEquals(PosterSource.PLAYLIST_ONLY, after.posterSource)
        assertEquals(ThemeId.CELESTIAL_PLUS, after.theme)
        assertEquals(true, prefs.data.first()[SettingsRepository.KEY_POSTER_SOURCE_V132_MIGRATED])
    }

    @Test fun timeshiftDefaultsTo30MinutesAndPreservesExistingSavedChoices() = runTest {
        assertEquals(30, repo.settings.first().timeshiftMinutes)
        assertEquals(LiveRewindSource.AUTOMATIC, repo.settings.first().liveRewindSource)

        for (saved in listOf(0, 15, 60)) {
            repo.update { it.copy(timeshiftMinutes = saved) }
            assertEquals(saved, SettingsRepository(prefs).settings.first().timeshiftMinutes)
        }

        repo.update { it.copy(liveRewindSource = LiveRewindSource.LOCAL_BUFFER_ONLY) }
        assertEquals(LiveRewindSource.LOCAL_BUFFER_ONLY, SettingsRepository(prefs).settings.first().liveRewindSource)
    }

    @Test fun channelNumbersDefaultOffAndRemainIndependentOfNumberKeyEntry() = runTest {
        val initial = repo.settings.first()
        assertFalse(initial.showChannelNumbers)
        assertEquals(true, initial.numberKeysForChannels)
        assertFalse(initial.removeVodTitlePrefixes)
        assertFalse(initial.mediaServerUpdateOnStart)

        repo.update { it.copy(showChannelNumbers = true) }
        assertEquals(true, SettingsRepository(prefs).settings.first().showChannelNumbers)
        assertEquals(true, SettingsRepository(prefs).settings.first().numberKeysForChannels)

        repo.update { it.copy(numberKeysForChannels = false) }
        assertEquals(true, SettingsRepository(prefs).settings.first().showChannelNumbers)
        assertFalse(SettingsRepository(prefs).settings.first().numberKeysForChannels)

        repo.update { it.copy(showChannelNumbers = false) }
        assertFalse(SettingsRepository(prefs).settings.first().showChannelNumbers)
    }

    @Test fun autoLinkCatchUpAndNextEpisodeThresholdRoundTripAndClamp() = runTest {
        val initial = repo.settings.first()
        assertEquals(true, initial.autoLinkCatchUp)
        assertEquals(60, initial.nextEpisodeThresholdSec)

        repo.update { it.copy(autoLinkCatchUp = false, nextEpisodeThresholdSec = 90) }
        val updated = SettingsRepository(prefs).settings.first()
        assertFalse(updated.autoLinkCatchUp)
        assertEquals(90, updated.nextEpisodeThresholdSec)

        // Clamping protects against out-of-range values
        assertEquals(30, AppSettings(nextEpisodeThresholdSec = 5).clamped().nextEpisodeThresholdSec)
        assertEquals(120, AppSettings(nextEpisodeThresholdSec = 999).clamped().nextEpisodeThresholdSec)
    }
}

