package com.matflixtv.app.ui.home

import android.app.Application
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.ui.AppViewModel
import com.matflixtv.app.ui.FormJob
import com.matflixtv.app.ui.FormState
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.Tab
import com.matflixtv.app.ui.setupCompleteDestination
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class HomeBrandedPreviewAndSetupNavTest {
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
                    throwable = outcome.exceptionOrNull() ?: IOException("Image error"),
                )
            }
        }
        Coil.setImageLoader(ImageLoader.Builder(app).components { add(interceptor) }.build())
    }

    @Test
    fun homeIdlePreviewShowsBrandedPlaceholderWhenNoArtOrArtFails() {
        val brokenPrimary = "https://images.btttr.cc/broken.jpg"
        val brokenFallback = "https://playlist.example/broken.jpg"
        installFakeCoil(
            mapOf(
                brokenPrimary to Result.failure(IOException("503")),
                brokenFallback to Result.failure(IOException("404")),
            ),
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                Box(Modifier.size(530.dp, 300.dp)) {
                    HomeIdlePreview(
                        primaryArt = brokenPrimary,
                        fallbackArt = brokenFallback,
                        framed = false,
                        modifier = Modifier.size(530.dp, 300.dp),
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithTag("heroBrandedPlaceholder").assertIsDisplayed(); true }.getOrDefault(false)
        }
        rule.onNodeWithTag("heroBrandedLogo").assertIsDisplayed()
    }

    @Test
    fun homeIdlePreviewFallsBackToPlaylistArtWhenPrimaryArtFails() {
        val brokenPrimary = "https://images.btttr.cc/broken_primary.jpg"
        val workingFallback = "https://playlist.example/working_poster.jpg"
        installFakeCoil(
            mapOf(
                brokenPrimary to Result.failure(IOException("503")),
                workingFallback to Result.success(Color.BLUE),
            ),
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                Box(Modifier.size(530.dp, 300.dp)) {
                    HomeIdlePreview(
                        primaryArt = brokenPrimary,
                        fallbackArt = workingFallback,
                        framed = true,
                        modifier = Modifier.size(530.dp, 300.dp),
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithTag("heroArtPrimary").assertDoesNotExist(); true }.getOrDefault(false)
        }
        rule.onNodeWithTag("heroArtFallback").assertIsDisplayed()
        rule.onNodeWithTag("heroArtPrimary").assertDoesNotExist()
    }

    @Test
    fun setupCompleteDestinationOpensHomeWhenSupportedOrLiveOtherwise() {
        val (homeTab, homeStack) = setupCompleteDestination(
            isFirstSetup = true,
            settings = AppSettings(theme = ThemeId.CELESTIAL_GLASS, homeOn = true),
        )
        assertEquals(Tab.HOME, homeTab)
        assertEquals(listOf(Screen.Home), homeStack)

        val (liveTab, liveStack) = setupCompleteDestination(
            isFirstSetup = true,
            settings = AppSettings(theme = ThemeId.CELESTIAL_PLUS),
        )
        assertEquals(Tab.LIVE, liveTab)
        assertEquals(listOf(Screen.Live), liveStack)

        val (offTab, offStack) = setupCompleteDestination(
            isFirstSetup = true,
            settings = AppSettings(theme = ThemeId.CELESTIAL_GLASS, homeOn = false),
        )
        assertEquals(Tab.LIVE, offTab)
        assertEquals(listOf(Screen.Live), offStack)
    }

    @Test
    fun firstTimeSetupCompletionPersistsFavouritesClearsSetupStackAndLandsOnHomeWithoutAutoplay() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.prefs.edit { it.clear() }
        withContext(Dispatchers.IO) { c.db.clearAllTables() }
        val providerId = c.providerRepository.add(
            ProviderEntity(
                name = MatflixConfig.XTREAM_PLAYLIST_NAME,
                type = ProviderType.XTREAM,
                url = MatflixConfig.XTREAM_SERVER_URL,
                username = "demo",
                password = "secret",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = System.currentTimeMillis(),
            ),
        )
        c.db.categoryDao().upsert(
            listOf(CategoryEntity(id = 10L, providerId = providerId, kind = Kind.LIVE, remoteId = "10", name = "UK")),
        )
        c.db.channelDao().upsert(
            listOf(
                ChannelEntity(id = 101L, providerId = providerId, categoryId = 10L, remoteId = "101", name = "BBC One", logo = null, number = 1, tvgId = null, streamUrl = "http://127.0.0.1:9/101.ts"),
                ChannelEntity(id = 102L, providerId = providerId, categoryId = 10L, remoteId = "102", name = "ITV 1", logo = null, number = 2, tvgId = null, streamUrl = "http://127.0.0.1:9/102.ts"),
            ),
        )
        val vm = AppViewModel(app)
        val deadlineInit = System.currentTimeMillis() + 5_000
        while (vm.stack.value == listOf(Screen.Loading) && System.currentTimeMillis() < deadlineInit) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        vm.stack.value = listOf(Screen.Setup())
        vm.form.value = FormState(providerId = providerId, job = FormJob.ADD)
        vm.pickFavourites(listOf(101L, 102L))
        vm.done()
        val deadlineDone = System.currentTimeMillis() + 5_000
        while (vm.stack.value != listOf(Screen.Home) && System.currentTimeMillis() < deadlineDone) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(Tab.HOME, vm.tab.value)
        assertEquals(listOf(Screen.Home), vm.stack.value)
        assertFalse(vm.back())
        assertEquals(providerId, c.providerRepository.activeProviderId.first())
        val savedFavs = c.db.favouriteDao().list(providerId, Kind.LIVE).map { it.itemId }
        assertEquals(setOf(101L, 102L), savedFavs.toSet())
        assertNull(vm.startChannel.value)
        assertNull(vm.player.playingUrl.value)

        // Completing optional Stremio onboarding preserves primary Xtream playlist and enters Home.
        val stremioId = c.providerRepository.add(
            ProviderEntity(
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "",
                password = "AUTH_KEY",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = System.currentTimeMillis(),
                contentOff = Kind.LIVE.name,
            ),
        )
        c.providerRepository.setActive(stremioId)
        vm.stack.value = listOf(Screen.Setup())
        vm.form.value = FormState(providerId = providerId, job = FormJob.ADD, stremioOffer = true)
        vm.completeStremioOnboarding()
        val deadlineStremio = System.currentTimeMillis() + 5_000
        while (vm.stack.value != listOf(Screen.Home) && System.currentTimeMillis() < deadlineStremio) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(Tab.HOME, vm.tab.value)
        assertEquals(listOf(Screen.Home), vm.stack.value)
        assertEquals(providerId, c.providerRepository.activeProviderId.first())
        assertNull(vm.startChannel.value)
        assertNull(vm.player.playingUrl.value)
    }
}
