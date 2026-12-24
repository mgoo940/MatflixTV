package com.matflixtv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.LastChannelOnStart
import com.matflixtv.app.data.settings.ThemeId

class StartStackTest {
    @Test fun defaultLastChannelOnStartOpensHomePreviewOrFallsBackToGuide() {
        assertEquals(LastChannelOnStart.HOME_PREVIEW, AppSettings().lastChannelOnStart)
        assertEquals(listOf(Screen.Home), startStack(true, AppSettings(theme = ThemeId.CELESTIAL_GLASS, lastLiveChannelId = 5), true))
        assertEquals(listOf(Screen.Live), startStack(true, AppSettings(theme = ThemeId.CELESTIAL_PLUS, lastLiveChannelId = 5), true))
        assertEquals(listOf(Screen.Live), startStack(true, AppSettings(theme = ThemeId.CELESTIAL_GLASS, homeOn = false, lastLiveChannelId = 5), true))
    }

    @Test fun explicitFullScreenOpensFullScreenOverGuide() =
        assertEquals(
            listOf(Screen.Live, Screen.Player("", live = true)),
            startStack(true, AppSettings(lastChannelOnStart = LastChannelOnStart.FULL_SCREEN, lastLiveChannelId = 5), true),
        )

    @Test fun previewModeOpensGuideWithoutPlayer() {
        assertEquals(
            listOf(Screen.Live),
            startStack(true, AppSettings(theme = ThemeId.CELESTIAL_GLASS, lastChannelOnStart = LastChannelOnStart.PREVIEW, lastLiveChannelId = 5), true),
        )
    }

    @Test fun noLastChannelOrSettingOffShowsGuideOrHome() {
        val plus = ThemeId.CELESTIAL_PLUS
        assertEquals(listOf(Screen.Live), startStack(true, AppSettings(theme = plus, lastLiveChannelId = null), true))
        assertEquals(listOf(Screen.Live), startStack(true, AppSettings(theme = plus, lastChannelOnStart = LastChannelOnStart.OFF, lastLiveChannelId = 5), true))
        assertEquals(listOf(Screen.Live), startStack(true, AppSettings(theme = plus, lastLiveChannelId = 5), lastChannelExists = false))
    }

    @Test fun noProviderShowsSetup() = assertEquals(listOf(Screen.Setup()), startStack(false, AppSettings(lastLiveChannelId = 5), true))

    @Test fun theOpeningLogoOnlyWhereNoChannelStartsFullScreenAtOnce() {
        assertEquals(false, opensWithLogo(startStack(true, AppSettings(lastChannelOnStart = LastChannelOnStart.FULL_SCREEN, lastLiveChannelId = 5), true)))
        assertEquals(true, opensWithLogo(startStack(true, AppSettings(lastLiveChannelId = 5), true))) // default HOME_PREVIEW
        assertEquals(true, opensWithLogo(startStack(true, AppSettings(lastChannelOnStart = LastChannelOnStart.OFF, lastLiveChannelId = 5), true)))
        assertEquals(true, opensWithLogo(startStack(false, AppSettings(lastLiveChannelId = 5), true))) // first run
        assertEquals(true, opensWithLogo(startStack(true, AppSettings(lastLiveChannelId = null), true)))
    }

    @Test fun themesWithAHomePageOpenOnIt() {
        val glass = AppSettings(theme = ThemeId.CELESTIAL_GLASS, lastChannelOnStart = LastChannelOnStart.OFF)
        assertEquals(listOf(Screen.Home), startStack(true, glass, true))
        assertEquals(listOf(Screen.Home), startStack(true, glass.copy(theme = ThemeId.LIQUID_GLASS), true))
        assertEquals(listOf(Screen.Home), startStack(true, glass.copy(theme = ThemeId.TV_FRIEND), true))
        assertEquals(listOf(Screen.Live), startStack(true, glass.copy(theme = ThemeId.TELETEXT), true))
        assertEquals(listOf(Screen.Live, Screen.Player("", live = true)), startStack(true, glass.copy(lastChannelOnStart = LastChannelOnStart.FULL_SCREEN, lastLiveChannelId = 5), true))
        assertEquals(true, opensWithLogo(listOf(Screen.Home)))
    }

    @Test fun homePageOffOpensOnLive() =
        assertEquals(listOf(Screen.Live), startStack(true, AppSettings(theme = ThemeId.CELESTIAL_GLASS, lastChannelOnStart = LastChannelOnStart.OFF, homeOn = false), true))
}
