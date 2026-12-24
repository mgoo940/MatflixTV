package com.matflixtv.app.ui.home

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.DEFAULT_LOGO_ORDER
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class HomeStartupPreviewTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    private fun sampleChannel(id: Long = 101L, name: String = "BBC One") = ChannelEntity(
        id = id,
        providerId = 1L,
        categoryId = 10L,
        remoteId = "$id",
        name = name,
        logo = null,
        number = 1,
        tvgId = "bbc1.uk",
        streamUrl = "http://127.0.0.1:9/$id.ts",
    )

    @Test
    fun resolveHomeHeroRetainsPlayingChannelDuringAutomaticGuideTileFocusAndRestoresGuideOnUserNav() {
        val resumed = sampleChannel(101L, "BBC One")
        val other = sampleChannel(102L, "ITV 1")

        // Automatic startup focus on GuideTileHero while user has not navigated -> retains resumed channel.
        val (autoHero, autoCh) = resolveHomeHero(
            focusedHero = GuideTileHero,
            playingChannel = resumed,
            userNavigated = false,
        )
        assertNull(autoHero)
        assertEquals(resumed, autoCh)

        // Deliberate user navigation to another channel shows that channel.
        val (otherHero, otherCh) = resolveHomeHero(
            focusedHero = other,
            playingChannel = resumed,
            userNavigated = true,
        )
        assertEquals(other, otherHero)
        assertEquals(other, otherCh)

        // Deliberate user navigation back onto TV Guide tile restores GuideTileHero without clearing playback state.
        val (guideHero, guideCh) = resolveHomeHero(
            focusedHero = GuideTileHero,
            playingChannel = resumed,
            userNavigated = true,
        )
        assertEquals(GuideTileHero, guideHero)
        assertNull(guideCh)

        // When no channel is playing at all, automatic focus on GuideTileHero shows TV Guide info.
        val (idleHero, idleCh) = resolveHomeHero(
            focusedHero = GuideTileHero,
            playingChannel = null,
            userNavigated = false,
        )
        assertEquals(GuideTileHero, idleHero)
        assertNull(idleCh)
    }

    @Test
    fun homeHeroShowsResumedChannelLogoProgrammeAndLiveStatusUntilUserNavigatesToGuideTile() {
        val ch = sampleChannel(101L, "BBC One")
        val now = 1_700_000_000_000L
        val prog = GuideProgramme(
            title = "Evening News",
            desc = "Live national and international news coverage.",
            episodeNum = null,
            start = now - 600_000L,
            stop = now + 1_200_000L,
        )
        val progs = mapOf(ch.id to listOf(prog))

        val (startupHero, startupCh) = resolveHomeHero(GuideTileHero, ch, userNavigated = false)
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                HomeHero(
                    hero = startupHero,
                    ch = startupCh,
                    progs = progs,
                    now = now,
                    strip = emptyList(),
                    logoSource = DEFAULT_LOGO_ORDER,
                    isLive = true,
                    showLiveBadge = true,
                    details = emptyMap(),
                    modifier = Modifier.width(520.dp),
                )
            }
        }
        rule.onNodeWithTag("homeHeroChannelLogo").assertIsDisplayed()
        rule.onNodeWithTag("homeHeroChannelName").assertTextContains("BBC One")
        rule.onNodeWithTag("homeHeroLiveBadge").assertIsDisplayed()
        rule.onNodeWithTag("homeHeroTitle").assertTextContains("Evening News")
        rule.onNodeWithTag("homeHeroDesc").assertIsDisplayed()
        rule.onNodeWithText("Live national and international news coverage.").assertIsDisplayed()
        rule.onNodeWithTag("homeHeroGuideTitle").assertDoesNotExist()
    }

    @Test
    fun homeHeroDisplaysTvGuideInfoAfterDeliberateNavigation() {
        val ch = sampleChannel(101L, "BBC One")
        val now = 1_700_000_000_000L
        val (guideHero, guideCh) = resolveHomeHero(GuideTileHero, ch, userNavigated = true)
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                HomeHero(
                    hero = guideHero,
                    ch = guideCh,
                    progs = emptyMap(),
                    now = now,
                    strip = emptyList(),
                    logoSource = DEFAULT_LOGO_ORDER,
                    isLive = false,
                    showLiveBadge = true,
                    details = emptyMap(),
                    modifier = Modifier.width(520.dp),
                )
            }
        }
        rule.onNodeWithTag("homeHeroGuideTitle").assertIsDisplayed()
        rule.onNodeWithTag("homeHeroGuideDesc").assertIsDisplayed()
        rule.onNodeWithTag("homeHeroLiveBadge").assertDoesNotExist()
    }

    @Test
    fun homeHeroImmediatelyShowsTvGuideOnInitialStartupAndRestoredGuideFocus() {
        val playing = sampleChannel(101L, "BBC One")

        // Before first focus callback when TV Guide tile is the initial target and nothing is playing
        val (initialHero, initialCh) = resolveHomeHero(
            focusedHero = null,
            playingChannel = null,
            userNavigated = false,
            initialTargetKey = HOME_GUIDE_TILE_KEY,
            restoredGuideFocus = false,
        )
        assertEquals(GuideTileHero, initialHero)
        assertNull(initialCh)

        // When returning to Home with restored focus on TV Guide tile, show TV Guide hero immediately
        // even while a preview channel continues playing in the background
        val (restoredHero, restoredCh) = resolveHomeHero(
            focusedHero = GuideTileHero,
            playingChannel = playing,
            userNavigated = false,
            initialTargetKey = HOME_GUIDE_TILE_KEY,
            restoredGuideFocus = true,
        )
        assertEquals(GuideTileHero, restoredHero)
        assertNull(restoredCh)
    }
}
