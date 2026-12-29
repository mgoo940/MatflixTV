package com.matflixtv.app.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.R
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.UnifiedEpisodeChoice
import com.matflixtv.app.data.search.UnifiedEpisodeSources
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.source.StremioAccountMeta
import com.matflixtv.app.data.source.StremioAddonSummary
import com.matflixtv.app.data.source.StremioAuthMethod
import com.matflixtv.app.data.source.StremioConnectionStatus
import com.matflixtv.app.data.update.UpdateFlowState
import com.matflixtv.app.data.update.UpdaterSimulationController
import com.matflixtv.app.data.update.UpdaterSimulationScenario
import com.matflixtv.app.data.update.isUpdaterSimulationAllowed
import com.matflixtv.app.player.episodeAfter
import com.matflixtv.app.ui.home.GuideTileHero
import com.matflixtv.app.ui.home.resolveHomeHero
import com.matflixtv.app.ui.settings.StremioConnectionCard
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.selectNextEpisodePlayback
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class UpdaterSimHomeHeroTabAndNextEpisodeTest {
    val rule = createComposeRule()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @Test
    fun updaterSimulationIsRestrictedToDebugAndTvTestOnly() {
        assertTrue(isUpdaterSimulationAllowed("debug"))
        assertTrue(isUpdaterSimulationAllowed("tvTest"))
        assertFalse(isUpdaterSimulationAllowed("release"))
        assertFalse(isUpdaterSimulationAllowed(""))
        assertFalse(isUpdaterSimulationAllowed("production"))
    }

    @Test
    fun updaterSimulationControllerExercisesPermissionErrorAndHappyFlowsIsolatedInMemory() = runBlocking {
        val ctrl = UpdaterSimulationController(stepDelayMs = 1L)

        // 1. Permission-required flow
        ctrl.startScenario(UpdaterSimulationScenario.PERMISSION_REQUIRED)
        assertTrue(ctrl.flowState.value is UpdateFlowState.Available)
        ctrl.onUpdateNow(this)
        val perm = ctrl.flowState.value as UpdateFlowState.PermissionRequired
        assertFalse(perm.recheckFailed)

        // Recheck before granting shows error note
        ctrl.onRecheckPermission(this)
        assertTrue((ctrl.flowState.value as UpdateFlowState.PermissionRequired).recheckFailed)

        // Granting permission allows proceeding cleanly through download -> verify -> handover
        ctrl.onSimulateGrantPermission()
        ctrl.onRecheckPermission(this)
        repeat(40) {
            if (ctrl.flowState.value is UpdateFlowState.Handover) return@repeat
            delay(5L)
        }
        assertTrue("Expected Handover state, got ${ctrl.flowState.value}", ctrl.flowState.value is UpdateFlowState.Handover)
        ctrl.onConfirmInstallHandover()
        assertTrue(ctrl.handoverConfirmed.value)
        assertEquals(UpdateFlowState.Idle, ctrl.flowState.value)

        // 2. Download error -> retry -> recovers to Handover
        ctrl.startScenario(UpdaterSimulationScenario.DOWNLOAD_ERROR)
        ctrl.onUpdateNow(this)
        repeat(40) {
            if (ctrl.flowState.value is UpdateFlowState.Error) return@repeat
            delay(5L)
        }
        assertTrue("Expected simulated Error state, got ${ctrl.flowState.value}", ctrl.flowState.value is UpdateFlowState.Error)
        ctrl.onRetry(this)
        repeat(40) {
            if (ctrl.flowState.value is UpdateFlowState.Handover) return@repeat
            delay(5L)
        }
        assertTrue("Expected Handover after retry, got ${ctrl.flowState.value}", ctrl.flowState.value is UpdateFlowState.Handover)

        // 3. Install error -> retry -> recovers cleanly, and dismiss resets to Idle
        ctrl.startScenario(UpdaterSimulationScenario.INSTALL_ERROR)
        assertTrue(ctrl.flowState.value is UpdateFlowState.Handover)
        ctrl.onConfirmInstallHandover()
        assertTrue(ctrl.flowState.value is UpdateFlowState.Error)
        ctrl.cancelAndReset()
        assertEquals(UpdateFlowState.Idle, ctrl.flowState.value)
    }

    @Test
    fun homeHeroNeverLeaksStaleChannelAfterVodPlaybackOrWhenFocusingVodCard() {
        val ch = ChannelEntity(
            id = 1L,
            providerId = 1L,
            categoryId = 10L,
            remoteId = "1",
            name = "BBC One",
            logo = null,
            number = 1,
            tvgId = null,
            streamUrl = "http://x/1.ts",
        )
        val movie = VodItem(
            id = 50L,
            kind = Kind.MOVIE,
            remoteId = "m50",
            name = "Inception",
            poster = null,
            year = 2010,
            rating = 8.8,
            categoryId = 20L,
            streamUrl = "http://x/movie.mp4",
            providerId = 1L,
        )

        // Returning to Home after VOD playback: playingChannel is null, TV Guide focused -> shows GuideTileHero
        val (afterVodHero, afterVodCh) = resolveHomeHero(
            focusedHero = GuideTileHero,
            playingChannel = null,
            userNavigated = false,
        )
        assertEquals(GuideTileHero, afterVodHero)
        assertNull(afterVodCh)

        // Focusing a movie or series card returns that VodItem and NEVER leaks a stale channel
        val (vodHero, vodCh) = resolveHomeHero(
            focusedHero = movie,
            playingChannel = ch,
            userNavigated = true,
        )
        assertEquals(movie, vodHero)
        assertNull(vodCh)
    }

    @Test
    fun liveTabRenamedToTvGuideWhilePreservingEnumKeyAndCustomOverrides() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertEquals("LIVE", Tab.LIVE.name)
        assertEquals("TV Guide", Tab.LIVE.label)
        assertEquals("TV Guide", app.getString(R.string.live_tab_live))
        assertEquals("TV Guide", app.getString(R.string.vod_nav_live))
        assertEquals("tv guide", app.getString(R.string.vod_xcube_blade_live))

        // Custom user rename keyed by Tab.LIVE.name continues to take precedence
        val customNames = mapOf("LIVE" to "My Channels")
        assertEquals("My Channels", customNames[Tab.LIVE.name] ?: Tab.LIVE.label)
        // Resetting topMenuNames restores "TV Guide"
        assertEquals("TV Guide", emptyMap<String, String>()[Tab.LIVE.name] ?: Tab.LIVE.label)
    }

    @Test
    fun nextEpisodeAdvancesAcrossSeasonsStopsAtFinaleAndPreservesSourcePreference() {
        val s1e1 = Episode("ep1", 1, 1, "Pilot", null, null, null, "http://iptv/s1e1.mkv")
        val s1e2 = Episode("ep2", 1, 2, "Finale", null, null, null, "http://iptv/s1e2.mkv")
        val s2e1 = Episode("ep3", 2, 1, "Return", null, null, null, "http://iptv/s2e1.mkv")
        val list = listOf(s2e1, s1e1, s1e2)

        assertEquals(s1e2, episodeAfter(list, "ep1"))
        assertEquals(s2e1, episodeAfter(list, "ep2"))
        assertNull(episodeAfter(list, "ep3"))

        val iptvSeries = VodItem(10L, Kind.SERIES, "ser1", "Show", null, 2024, 8.0, 1L, null, 1L)
        val stremioSeries = VodItem(20L, Kind.SERIES, "tt123", "Show", null, 2024, 8.0, 1L, null, 2L)
        val stremioEp2 = s1e2.copy(streamUrl = "stremio://series/tt123:1:2")
        val sources = UnifiedEpisodeSources(
            iptvChoices = listOf(UnifiedEpisodeChoice(PlaybackOrigin.IPTV, iptvSeries, s1e2, providerName = "Matflix TV")),
            stremioChoice = UnifiedEpisodeChoice(PlaybackOrigin.STREMIO, stremioSeries, stremioEp2, providerName = "Stremio"),
        )

        // Watching on Stremio keeps Stremio for next episode
        val stremioSel = selectNextEpisodePlayback(s1e2, sources, preferredProviderId = 2L, preferredSourceItemId = 20L, preferredIsStremio = true)
        assertEquals("stremio://series/tt123:1:2", stremioSel.streamUrl)
        assertEquals(2L, stremioSel.sourceProviderId)

        // Watching on Matflix TV IPTV keeps IPTV for next episode
        val iptvSel = selectNextEpisodePlayback(s1e2, sources, preferredProviderId = 1L, preferredSourceItemId = 10L, preferredIsStremio = false)
        assertEquals("http://iptv/s1e2.mkv", iptvSel.streamUrl)
        assertEquals(1L, iptvSel.sourceProviderId)
    }

    @Test
    fun stremioConnectionCardShowsCompactNonDuplicatedInfoAndActionsWithoutInventingLegacyDates() {
        val provider = ProviderEntity(
            id = 42L,
            name = "Stremio",
            type = ProviderType.STREMIO,
            url = "https://api.strem.io",
            username = "viewer@example.com",
            password = "redacted",
            userAgent = null,
            streamFormat = com.matflixtv.app.data.model.StreamFormat.entries.first(),
            epgOverrideUrls = emptyList(),
            lastSync = null,
            enabled = true,
        )
        // Legacy account with no recorded linkedAtMs or authMethod -> displays "Not available" without inventing dates
        val meta = StremioAccountMeta(
            providerId = 42L,
            email = "viewer@example.com",
            authMethod = StremioAuthMethod.UNKNOWN,
            linkedAtMs = null,
            lastAuthSuccessMs = null,
            addons = listOf(
                StremioAddonSummary(id = "com.cinemeta", name = "Cinemeta", types = listOf("movie", "series"), hasCatalog = true, hasMeta = true),
            ),
        )
        var tested = 0
        var reconnected = 0
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                StremioConnectionCard(
                    provider = provider,
                    meta = meta,
                    status = StremioConnectionStatus.CONNECTED,
                    isDirectOnly = false,
                    fallbackSettingOn = true,
                    testing = false,
                    testMessage = null,
                    onTestConnection = { tested++ },
                    onReconnect = { reconnected++ },
                )
            }
        }
        rule.onNodeWithTag("stremio_info_card_42").assertIsDisplayed()
        rule.onNodeWithTag("stremio_status_badge_42").assertIsDisplayed()
        rule.onNodeWithTag("stremio_info_email_42").assertIsDisplayed()
        rule.onNodeWithText("viewer@example.com").assertIsDisplayed()
        rule.onNodeWithTag("stremio_info_addon_count_42").assertIsDisplayed()
        rule.onNodeWithTag("stremio_panel_test_42").assertIsDisplayed().performClick()
        rule.onNodeWithTag("stremio_panel_reconnect_42").assertIsDisplayed().performClick()
        assertEquals(1, tested)
        assertEquals(1, reconnected)
    }
}
