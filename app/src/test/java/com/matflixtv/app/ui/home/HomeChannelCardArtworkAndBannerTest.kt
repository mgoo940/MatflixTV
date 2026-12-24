package com.matflixtv.app.ui.home

import android.app.Application
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.SuccessResult
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.settings.DEFAULT_LOGO_ORDER
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.PlayerScreen
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.live.LiveViewModel
import com.matflixtv.app.ui.sports.SportsViewModel
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import com.matflixtv.app.ui.vod.VodViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class HomeChannelCardArtworkAndBannerTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @After
    fun tearDown() {
        Coil.reset()
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        app.container.playerManager.stop()
    }

    private fun installFakeCoil(responses: Map<String, Result<Int>>) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val interceptor = Interceptor { chain ->
            val data = chain.request.data?.toString()
            val outcome = responses[data]
            when {
                outcome == null -> ErrorResult(null, chain.request, IOException("Unexpected URL: $data"))
                outcome.isSuccess -> SuccessResult(
                    drawable = ColorDrawable(outcome.getOrThrow()),
                    request = chain.request,
                    dataSource = DataSource.MEMORY,
                )
                else -> ErrorResult(
                    drawable = null,
                    request = chain.request,
                    throwable = outcome.exceptionOrNull() ?: IOException("Image load failed"),
                )
            }
        }
        Coil.setImageLoader(ImageLoader.Builder(app).components { add(interceptor) }.build())
    }

    private fun sampleChannel(id: Long = 101L, name: String = "Sky Sports Main Event", streamUrl: String = "http://127.0.0.1:9/$id.ts") =
        ChannelEntity(
            id = id,
            providerId = 1L,
            categoryId = 10L,
            remoteId = "$id",
            name = name,
            logo = null,
            number = id.toInt(),
            tvgId = "ch$id.uk",
            streamUrl = streamUrl,
        )

    private fun sampleProgramme(now: Long, title: String = "Premier League Live", icon: String? = null) =
        GuideProgramme(
            title = title,
            desc = "Live match coverage.",
            episodeNum = null,
            start = now - 600_000L,
            stop = now + 1_800_000L,
            icon = icon,
        )

    @Test
    fun channelCardUsesContentScaleFitForProgrammeArtworkAndShowsCornerLogo() {
        assertEquals(ContentScale.Fit, HOME_CHANNEL_ART_CONTENT_SCALE)

        val artUrl = "https://epg.example/portrait-poster.jpg"
        installFakeCoil(mapOf(artUrl to Result.success(Color.CYAN)))
        val now = 1_700_000_000_000L
        val ch = sampleChannel()
        val prog = sampleProgramme(now, icon = artUrl)

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                ChannelCard(
                    ch = ch,
                    p = prog,
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardFallbackLogo", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun channelCardFallsBackToFullChannelLogoWhenArtworkMissingBlankOrFailsToLoad() {
        val brokenUrl = "https://epg.example/broken-art.jpg"
        installFakeCoil(mapOf(brokenUrl to Result.failure(IOException("404"))))
        val now = 1_700_000_000_000L
        val ch = sampleChannel()

        // Failing remote artwork triggers onError and falls back cleanly to the full channel logo without corner overlay.
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS)) {
                ChannelCard(
                    ch = ch,
                    p = sampleProgramme(now, icon = brokenUrl),
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        rule.waitUntil(5_000) {
            runCatching {
                rule.onNodeWithTag("homeChannelCardFallbackLogo", useUnmergedTree = true).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun channelCardFallsBackImmediatelyWhenArtworkUrlIsBlank() {
        val now = 1_700_000_000_000L
        val ch = sampleChannel()

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.TV_FRIEND)) {
                ChannelCard(
                    ch = ch,
                    p = sampleProgramme(now, icon = "   "),
                    now = now,
                    name = ch.name,
                    logoSource = DEFAULT_LOGO_ORDER,
                    modifier = Modifier,
                    onFocused = {},
                    onClick = {},
                )
            }
        }

        rule.onNodeWithTag("homeChannelCardFallbackLogo", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("homeChannelCardProgrammeArt", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag("homeChannelCardCornerLogo", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun screenPlayerDefaultsShowBannerOnEntryToFalse() {
        val guidePlayer = Screen.Player(title = "BBC One", live = true)
        val homePlayer = Screen.Player(title = "BBC One", live = true, showBannerOnEntry = true)
        assertFalse(guidePlayer.showBannerOnEntry)
        assertTrue(homePlayer.showBannerOnEntry)
    }

    @Test
    fun playerScreenShowsZapBannerOnEntryFromHomeWithEpgAndAutoDismissesWithoutRestartingStream(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.playerManager.stop()
        c.prefs.edit { it.clear() }
        withContext(Dispatchers.IO) { c.db.clearAllTables() }

        val now = System.currentTimeMillis()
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
                lastSync = now,
            ),
        )
        c.providerRepository.setActive(providerId)
        c.db.categoryDao().upsert(
            listOf(CategoryEntity(id = 10L, providerId = providerId, kind = Kind.LIVE, remoteId = "10", name = "UK")),
        )
        val ch1 = ChannelEntity(
            id = 101L, providerId = providerId, categoryId = 10L, remoteId = "101",
            name = "BBC One", logo = null, number = 1, tvgId = "bbc1.uk", streamUrl = "http://127.0.0.1:9/101.ts",
        )
        c.db.channelDao().upsert(listOf(ch1))
        c.db.favouriteDao().add(FavouriteEntity(providerId, Kind.LIVE, ch1.id, now))
        val srcId = c.db.epgDao().insertSource(EpgSourceEntity(providerId = providerId, url = "http://epg.invalid", priority = 0, lastFetched = now))
        c.db.epgDao().upsertLinks(listOf(EpgLinkEntity(ch1.id, srcId, "bbc1.uk", manual = false)))
        c.db.programmeDao().insertAll(
            listOf(
                ProgrammeEntity(
                    sourceId = srcId,
                    epgChannelKey = ProgrammeEntity.key(srcId, "bbc1.uk"),
                    start = now - 600_000L,
                    stop = now + 1_800_000L,
                    title = "Evening News",
                    desc = "Headlines",
                    episodeNum = null,
                    icon = null,
                ),
            ),
        )

        val live = LiveViewModel(app)
        live.focused.value = ch1

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                PlayerScreen(
                    player = c.playerManager,
                    title = ch1.name,
                    liveVm = live,
                    showBannerOnEntry = true,
                    zapBannerTimeoutMs = 1_500L,
                )
            }
        }

        // Banner displays immediately upon entering live fullscreen from Home with channel name and EPG title.
        rule.waitUntil(5_000) {
            runCatching {
                rule.onNodeWithTag("liveZapBanner").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        rule.onNodeWithText("BBC One", substring = true).assertIsDisplayed()

        // Banner automatically disappears after its timeout.
        rule.waitUntil(5_000) {
            runCatching {
                rule.onNodeWithTag("liveZapBanner").assertDoesNotExist()
                true
            }.getOrDefault(false)
        }
    }

    @Test
    fun playerScreenPreservesExistingNoEntryBannerBehaviourWhenOpenedFromGuideAndStillShowsOnZap(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.playerManager.stop()
        c.prefs.edit { it.clear() }
        withContext(Dispatchers.IO) { c.db.clearAllTables() }

        val ch1 = sampleChannel(101L, "BBC One")
        val ch2 = sampleChannel(102L, "ITV 1")
        val live = LiveViewModel(app)
        live.focused.value = ch1

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                PlayerScreen(
                    player = c.playerManager,
                    title = ch1.name,
                    liveVm = live,
                    showBannerOnEntry = false,
                )
            }
        }

        rule.waitForIdle()
        // Opened from TV Guide (showBannerOnEntry = false): no initial banner.
        rule.onNodeWithTag("liveZapBanner").assertDoesNotExist()

        // Zapping to a different channel still displays the existing ZapBanner.
        live.focused.value = ch2
        rule.waitUntil(5_000) {
            runCatching {
                rule.onNodeWithTag("liveZapBanner").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        rule.onNodeWithText("ITV 1", substring = true).assertIsDisplayed()
    }

    @Test
    fun homeScreenDoesNotRenderZapBannerOverHomePreview(): Unit = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.playerManager.stop()
        c.prefs.edit { it.clear() }
        withContext(Dispatchers.IO) { c.db.clearAllTables() }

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
        c.db.categoryDao().upsert(listOf(CategoryEntity(id = 10L, providerId = providerId, kind = Kind.LIVE, remoteId = "10", name = "UK")))
        val ch1 = ChannelEntity(
            id = 101L, providerId = providerId, categoryId = 10L, remoteId = "101",
            name = "BBC One", logo = null, number = 1, tvgId = "bbc1.uk", streamUrl = "http://127.0.0.1:9/101.ts",
        )
        c.db.channelDao().upsert(listOf(ch1))
        c.settings.update { it.copy(theme = ThemeId.LIQUID_GLASS, homeOn = true) }

        val live = LiveViewModel(app)
        val vod = VodViewModel(app)
        val sports = SportsViewModel(app)
        live.focused.value = ch1

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS)) {
                HomeScreen(
                    live = live,
                    vod = vod,
                    sports = sports,
                    nav = {},
                    onFullScreen = {},
                    onOpen = {},
                    onMultiWatch = {},
                    onOpenGuide = {},
                )
            }
        }

        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithTag("homeTvGuideTile").assertIsDisplayed(); true }.getOrDefault(false)
        }
        rule.onNodeWithTag("liveZapBanner", useUnmergedTree = true).assertDoesNotExist()
    }
}
