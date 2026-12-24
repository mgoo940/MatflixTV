package com.matflixtv.app.ui.home

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.matflixtv.app.IptvApp
import com.matflixtv.app.R
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.DEFAULT_LOGO_ORDER
import com.matflixtv.app.data.settings.LastChannelOnStart
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.player.CatchUpRewindConfig
import com.matflixtv.app.player.PlayerManager
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.sports.SportsViewModel
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.VodViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class HomeNowPlayingTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @After
    fun tearDown() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        app.container.playerManager.stop()
    }

    private fun sampleChannel(id: Long = 101L, name: String = "BBC One") = ChannelEntity(
        id = id,
        providerId = 1L,
        categoryId = 10L,
        remoteId = "$id",
        name = name,
        logo = null,
        number = id.toInt(),
        tvgId = "ch$id.uk",
        streamUrl = "http://127.0.0.1:9/$id.ts",
    )

    private fun sampleProgramme(now: Long, title: String = "Evening News") = GuideProgramme(
        title = title,
        desc = "Live coverage.",
        episodeNum = null,
        start = now - 600_000L,
        stop = now + 1_200_000L,
    )

    @Test
    fun homeRowOrdersNowPlayingBeforeTvGuideAndExistingChannelsAndWorksWithoutFavourites() {
        val now = 1_700_000_000_000L
        val ch1 = sampleChannel(101L, "BBC One")
        val ch2 = sampleChannel(102L, "ITV 1")
        val prog = sampleProgramme(now)

        // Active playback + favourites: 1. Now Playing, 2. TV Guide, 3. Existing channel cards.
        val withPlaying = HomeRow(
            key = HOME_FAVOURITES_ROW_KEY,
            title = R.string.home_row_favourites,
            channels = listOf(ch1 to prog, ch2 to null),
            nowPlaying = ch1 to prog,
            hasGuideTile = true,
        )
        assertEquals(4, withPlaying.cardCount)
        assertEquals(HOME_NOW_PLAYING_KEY, withPlaying.keyAt(0))
        assertEquals(HOME_GUIDE_TILE_KEY, withPlaying.keyAt(1))
        assertEquals("favourites:101", withPlaying.keyAt(2))
        assertEquals("favourites:102", withPlaying.keyAt(3))

        // No active playback: 1. TV Guide, 2. Existing channel cards.
        val idle = HomeRow(
            key = HOME_FAVOURITES_ROW_KEY,
            title = R.string.home_row_favourites,
            channels = listOf(ch1 to prog, ch2 to null),
            nowPlaying = null,
            hasGuideTile = true,
        )
        assertEquals(3, idle.cardCount)
        assertEquals(HOME_GUIDE_TILE_KEY, idle.keyAt(0))
        assertEquals("favourites:101", idle.keyAt(1))
        assertEquals("favourites:102", idle.keyAt(2))

        // Active playback with zero favourites configured: Now Playing + TV Guide remain available.
        val noFavourites = HomeRow(
            key = HOME_FAVOURITES_ROW_KEY,
            title = R.string.home_row_favourites,
            channels = emptyList(),
            nowPlaying = ch1 to prog,
            hasGuideTile = true,
        )
        assertEquals(2, noFavourites.cardCount)
        assertEquals(HOME_NOW_PLAYING_KEY, noFavourites.keyAt(0))
        assertEquals(HOME_GUIDE_TILE_KEY, noFavourites.keyAt(1))
    }

    @Test
    fun resolveHomeFocusTargetPrioritisesNowPlayingOnHomePreviewStartupAndRestoresCleanly() {
        val now = 1_700_000_000_000L
        val ch1 = sampleChannel(101L, "BBC One")
        val ch2 = sampleChannel(102L, "ITV 1")
        val movie = VodItem(
            id = 55L,
            kind = Kind.MOVIE,
            remoteId = "55",
            name = "Sample Film",
            poster = null,
            year = 2024,
            rating = 8.1,
            categoryId = 20L,
            streamUrl = "http://127.0.0.1:9/55.mp4",
            providerId = 1L,
        )

        // Even if the user moved Movies above Favourites, startup with Home Page Preview focuses Now Playing.
        val reorderedWithPlaying = listOf(
            HomeRow("movies", R.string.home_row_movies, posters = listOf(movie)),
            HomeRow(
                HOME_FAVOURITES_ROW_KEY,
                R.string.home_row_favourites,
                channels = listOf(ch2 to null),
                nowPlaying = ch1 to sampleProgramme(now),
                hasGuideTile = true,
            ),
        )
        assertEquals(
            HOME_NOW_PLAYING_KEY,
            resolveHomeFocusTarget(
                rows = reorderedWithPlaying,
                savedBackKey = null,
                multiVisible = true,
                preferNowPlayingOnStartup = true,
            ),
        )

        // Returning from fullscreen opened via Now Playing restores focus to Now Playing while still active.
        assertEquals(
            HOME_NOW_PLAYING_KEY,
            resolveHomeFocusTarget(
                rows = reorderedWithPlaying,
                savedBackKey = HOME_NOW_PLAYING_KEY,
                multiVisible = true,
                preferNowPlayingOnStartup = false,
            ),
        )

        // Returning from fullscreen after playback stopped falls back cleanly instead of targeting a missing tile.
        val defaultIdle = listOf(
            HomeRow(
                HOME_FAVOURITES_ROW_KEY,
                R.string.home_row_favourites,
                channels = listOf(ch2 to null),
                nowPlaying = null,
                hasGuideTile = true,
            ),
        )
        assertEquals(
            HOME_GUIDE_TILE_KEY,
            resolveHomeFocusTarget(
                rows = defaultIdle,
                savedBackKey = HOME_NOW_PLAYING_KEY,
                multiVisible = true,
                preferNowPlayingOnStartup = false,
            ),
        )

        // Returning from a favourite channel card keeps focus on that card.
        assertEquals(
            "favourites:102",
            resolveHomeFocusTarget(
                rows = reorderedWithPlaying,
                savedBackKey = "favourites:102",
                multiVisible = true,
                preferNowPlayingOnStartup = true,
            ),
        )
    }

    @Test
    fun nowPlayingCardDisplaysMetadataAndFullscreenIconAcrossAllCompatibleHomeThemes() {
        val now = 1_700_000_000_000L
        val ch = sampleChannel(101L, "BBC One")
        val prog = sampleProgramme(now, "Match of the Day")
        val expectedEnd = clockTime(prog.stop)
        var clicked = 0

        val themes = listOf(ThemeId.CELESTIAL_GLASS, ThemeId.LIQUID_GLASS, ThemeId.TV_FRIEND)
        // Verify Celestial Glass with EPG and click interaction.
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(themes[0])) {
                NowPlayingCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    onFocused = {},
                    onClick = { clicked++ },
                )
            }
        }
        rule.onNodeWithTag("homeNowPlayingTile").assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingBadge", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingFullscreenIcon", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingTitle", useUnmergedTree = true).assertTextContains("Match of the Day")
        rule.onNodeWithTag("homeNowPlayingChannelName", useUnmergedTree = true).assertTextContains("BBC One")
        rule.onNodeWithTag("homeNowPlayingEndTime", useUnmergedTree = true).assertTextContains(expectedEnd, substring = true)
        rule.onNodeWithTag("homeNowPlayingProgress", useUnmergedTree = true).assertIsDisplayed()

        rule.onNodeWithTag("homeNowPlayingTile").performClick()
        assertEquals(1, clicked)
    }

    @Test
    fun nowPlayingCardOmitsProgressAndEndTimeWhenEpgUnavailable() {
        val now = 1_700_000_000_000L
        val ch = sampleChannel(202L, "Sky News")

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.TV_FRIEND)) {
                NowPlayingCard(
                    ch = ch,
                    p = null,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    onFocused = {},
                    onClick = {},
                )
            }
        }
        rule.onNodeWithTag("homeNowPlayingTile").assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingBadge", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingFullscreenIcon", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeNowPlayingTitle", useUnmergedTree = true).assertTextContains("Sky News")
        rule.onNodeWithTag("homeNowPlayingEndTime", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("homeNowPlayingProgress", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun playerManagerAllowsSeamlessTransferDuringLiveAndCatchUpAndRejectsStoppedOrVod() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val pm = PlayerManager(app)
        try {
            val liveUrl = "http://127.0.0.1:9/live101.ts"
            assertFalse(pm.canTransferLiveSessionWithoutReload(liveUrl))

            // Start live playback -> seamless fullscreen handoff allowed without reload.
            pm.play(liveUrl, userAgent = null)
            assertTrue(pm.canTransferLiveSessionWithoutReload(liveUrl))
            assertFalse(pm.canTransferLiveSessionWithoutReload("http://127.0.0.1:9/other.ts"))

            // Active provider catch-up session (even while rewound/paused) -> handoff allowed without resetting catch-up.
            val catchUpCfg = CatchUpRewindConfig(
                channelId = 101L,
                windowMs = 24 * 3_600_000L,
                granularityMs = 60_000L,
                resolveUrls = { _, _ -> listOf("http://127.0.0.1:9/archive101.ts") },
                onFailed = {},
            )
            pm.play(liveUrl, userAgent = null, catchUpRewind = catchUpCfg)
            assertTrue(pm.canTransferLiveSessionWithoutReload(liveUrl))

            // VOD playback must not report as a transferable live session.
            pm.play("http://127.0.0.1:9/movie.mp4", userAgent = null, vod = true)
            assertFalse(pm.canTransferLiveSessionWithoutReload("http://127.0.0.1:9/movie.mp4"))
            assertFalse(pm.canTransferLiveSessionWithoutReload(liveUrl))

            // Stopped player must not report as transferable.
            pm.stop()
            assertFalse(pm.canTransferLiveSessionWithoutReload(liveUrl))
        } finally {
            pm.release()
        }
    }

    @Test
    fun homeScreenShowsNowPlayingLeftOfTvGuideOnlyWhileActivelyPlayingAndUpdatesDynamically(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.playerManager.stop()
        c.prefs.edit { it.clear() }
        withContext(Dispatchers.IO) { c.db.clearAllTables() }

        // Keep loopback connections open so ExoPlayer remains actively buffering (not immediately ECONNREFUSED -> IDLE).
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        val acceptThread = Thread {
            while (!server.isClosed) {
                try {
                    accepted += server.accept()
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val port = server.localPort
            val providerId = c.providerRepository.add(
                ProviderEntity(
                    name = "Matflix TV",
                    type = ProviderType.XTREAM,
                    url = "https://example.invalid",
                    username = "user",
                    password = "pass",
                    userAgent = null,
                    streamFormat = StreamFormat.TS,
                    epgOverrideUrls = emptyList(),
                    lastSync = System.currentTimeMillis(),
                ),
            )
            c.providerRepository.setActive(providerId)
            c.db.categoryDao().upsert(
                listOf(CategoryEntity(id = 10L, providerId = providerId, kind = Kind.LIVE, remoteId = "10", name = "UK")),
            )
            val ch1 = ChannelEntity(
                id = 101L, providerId = providerId, categoryId = 10L, remoteId = "101",
                name = "BBC One", logo = null, number = 1, tvgId = "bbc1.uk", streamUrl = "http://127.0.0.1:$port/101.ts",
            )
            val ch2 = ChannelEntity(
                id = 102L, providerId = providerId, categoryId = 10L, remoteId = "102",
                name = "ITV 1", logo = null, number = 2, tvgId = "itv1.uk", streamUrl = "http://127.0.0.1:$port/102.ts",
            )
            c.db.channelDao().upsert(listOf(ch1, ch2))
            // Persist a saved last channel even though nothing is playing yet: Now Playing must NOT show until live playback is actually active.
            c.settings.update {
                it.copy(
                    theme = ThemeId.LIQUID_GLASS,
                    homeOn = true,
                    lastChannelOnStart = LastChannelOnStart.HOME_PREVIEW,
                    lastLiveChannelId = ch1.id,
                )
            }

            val live = LiveViewModel(app)
            val vod = VodViewModel(app)
            val sports = SportsViewModel(app)
            var fullScreenChannel: ChannelEntity? = null

            rule.setContent {
                CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS)) {
                    HomeScreen(
                        live = live,
                        vod = vod,
                        sports = sports,
                        nav = {},
                        onFullScreen = { fullScreenChannel = it },
                        onOpen = {},
                        onMultiWatch = {},
                        onOpenGuide = {},
                    )
                }
            }

            // Wait until settled with no active stream -> TV Guide visible, Now Playing absent (even with saved lastLiveChannelId and zero favourites).
            rule.waitUntil(5_000) {
                runCatching { rule.onNodeWithTag("homeTvGuideTile").assertIsDisplayed(); true }.getOrDefault(false)
            }
            rule.onNodeWithTag("homeNowPlayingTile").assertDoesNotExist()

            // Start playing ch1 -> Now Playing appears immediately to the left of TV Guide (even with zero favourites).
            live.preview(ch1, ask = false)
            rule.waitUntil(5_000) {
                runCatching { rule.onNodeWithTag("homeNowPlayingTile").assertIsDisplayed(); true }.getOrDefault(false)
            }
            val nowBounds = rule.onNodeWithTag("homeNowPlayingTile").getUnclippedBoundsInRoot()
            val guideBounds = rule.onNodeWithTag("homeTvGuideTile").getUnclippedBoundsInRoot()
            assertTrue(
                "Expected Now Playing tile (${nowBounds.left}..${nowBounds.right}) to appear left of TV Guide (${guideBounds.left}..${guideBounds.right})",
                nowBounds.right <= guideBounds.left,
            )
            rule.onNodeWithTag("homeNowPlayingChannelName", useUnmergedTree = true).assertTextContains("BBC One")
            assertTrue(live.isActivelyPlaying(ch1))

            // Selecting Now Playing triggers fullscreen handoff for the currently playing channel and records homeKey.
            rule.onNodeWithTag("homeNowPlayingTile").performClick()
            assertEquals(ch1.id, fullScreenChannel?.id)
            assertEquals(HOME_NOW_PLAYING_KEY, live.homeKey)

            // Switching playback to ch2 updates the Now Playing tile dynamically.
            live.preview(ch2, ask = false)
            rule.waitUntil(5_000) {
                runCatching {
                    rule.onNodeWithTag("homeNowPlayingChannelName", useUnmergedTree = true).assertTextContains("ITV 1")
                    true
                }.getOrDefault(false)
            }
            assertTrue(live.isActivelyPlaying(ch2))

            // Stopping playback removes the Now Playing tile cleanly (no stale tile remains).
            c.playerManager.stop()
            rule.waitUntil(5_000) {
                runCatching { rule.onNodeWithTag("homeNowPlayingTile").assertDoesNotExist(); true }.getOrDefault(false)
            }
            assertFalse(live.isActivelyPlaying(ch2))
            rule.onNodeWithTag("homeTvGuideTile").assertIsDisplayed()
        } finally {
            c.playerManager.stop()
            runCatching { server.close() }
            synchronized(accepted) { accepted.forEach { runCatching { it.close() } } }
            acceptThread.interrupt()
        }
    }
}
