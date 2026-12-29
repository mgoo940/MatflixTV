package com.matflixtv.app.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.matflixtv.app.IptvApp
import com.matflixtv.app.MainActivity
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.settings.SettingsGroup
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
class SettingsAndStremioCrashReproTest {
    val rule = createAndroidComposeRule<MainActivity>()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<IptvApp>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
            runCatching { WorkManager.initialize(app, Configuration.Builder().build()) }
            runBlocking {
                val id = app.container.providerRepository.add(
                    ProviderEntity(
                        name = "Matflix TV",
                        type = ProviderType.XTREAM,
                        url = "https://matflixtv.xyz",
                        username = "demo",
                        password = "secret",
                        userAgent = null,
                        streamFormat = StreamFormat.TS,
                        epgOverrideUrls = emptyList(),
                        lastSync = System.currentTimeMillis(),
                    )
                )
                val catLive = app.container.db.categoryDao().upsert(listOf(
                    CategoryEntity(providerId = id, kind = Kind.LIVE, remoteId = "1", name = "UK Entertainment", sortOrder = 0),
                    CategoryEntity(providerId = id, kind = Kind.MOVIE, remoteId = "10", name = "Action Movies", sortOrder = 0),
                    CategoryEntity(providerId = id, kind = Kind.SERIES, remoteId = "20", name = "Drama Series", sortOrder = 0),
                ))
                val cats = app.container.db.categoryDao().allKinds(id)
                val liveCat = cats.first { it.kind == Kind.LIVE }.id
                val movCat = cats.first { it.kind == Kind.MOVIE }.id
                val serCat = cats.first { it.kind == Kind.SERIES }.id
                app.container.db.channelDao().upsert(listOf(
                    ChannelEntity(providerId = id, categoryId = liveCat, remoteId = "c1", name = "BBC One", logo = null, number = 1, tvgId = null, streamUrl = "https://example.invalid/live/1.ts")
                ))
                app.container.db.movieDao().upsert(listOf(
                    MovieEntity(providerId = id, categoryId = movCat, remoteId = "m1", name = "Inception", streamUrl = "https://example.invalid/movie/1.mp4", poster = null, year = 2010, rating = 8.8)
                ))
                app.container.db.seriesDao().upsert(listOf(
                    SeriesEntity(providerId = id, categoryId = serCat, remoteId = "s1", name = "Breaking Bad", poster = null, year = 2008, rating = 9.5)
                ))
                app.container.providerRepository.setActive(id)
            }
        }
    }).around(rule)

    @Test
    fun launchMainActivityAndOpenSettings() {
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(3_500)
        rule.waitForIdle()
        val settingsDesc = rule.activity.getString(com.matflixtv.app.R.string.live_tab_settings)
        rule.onNodeWithContentDescription(settingsDesc).performClick()
        rule.waitForIdle()
        // Explicitly assert Settings screen mounted
        val settingsTitle = rule.activity.getString(com.matflixtv.app.R.string.set_b_settings)
        rule.onNodeWithText(settingsTitle).assertExists()

        // Navigate through all key groups
        for (g in listOf(
            SettingsGroup.PLAYLISTS,
            SettingsGroup.SUBSCRIPTION,
            SettingsGroup.LIVE,
            SettingsGroup.EPG,
            SettingsGroup.CHANNELS,
            SettingsGroup.VOD,
            SettingsGroup.APPEARANCE,
            SettingsGroup.ABOUT,
        )) {
            val label = rule.activity.getString(g.labelRes)
            val nodes = rule.onAllNodesWithText(label)
            val count = nodes.fetchSemanticsNodes().size
            assert(count > 0) { "Expected group '$label' to exist in Settings" }
            nodes[0].performClick()
            rule.waitForIdle()
        }
    }

    @Test
    fun subscriptionEmptyStateFocusEnter() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        runBlocking {
            val existing = app.container.db.providerDao().all()
            val m3uId = app.container.providerRepository.add(
                ProviderEntity(
                    name = "Test M3U",
                    type = ProviderType.M3U,
                    url = "https://example.invalid/list.m3u",
                    username = null,
                    password = null,
                    userAgent = null,
                    streamFormat = StreamFormat.TS,
                    epgOverrideUrls = emptyList(),
                    lastSync = System.currentTimeMillis(),
                )
            )
            app.container.db.categoryDao().upsert(
                listOf(
                    CategoryEntity(providerId = m3uId, kind = Kind.LIVE, remoteId = "m1", name = "M3U Live", sortOrder = 0)
                )
            )
            val m3uCat = app.container.db.categoryDao().allKinds(m3uId).first().id
            app.container.db.channelDao().upsert(
                listOf(
                    ChannelEntity(
                        providerId = m3uId,
                        categoryId = m3uCat,
                        remoteId = "mc1",
                        name = "M3U Channel 1",
                        logo = null,
                        number = 1,
                        tvgId = null,
                        streamUrl = "https://example.invalid/live/m1.ts",
                    )
                )
            )
            app.container.providerRepository.setActive(m3uId)
            existing.forEach { app.container.db.providerDao().delete(it) }
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(3_500)
        rule.waitForIdle()
        val settingsDesc = rule.activity.getString(com.matflixtv.app.R.string.live_tab_settings)
        rule.waitUntil(timeoutMillis = 5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            rule.onAllNodesWithContentDescription(settingsDesc).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithContentDescription(settingsDesc).performClick()
        rule.waitForIdle()
        val subLabel = rule.activity.getString(SettingsGroup.SUBSCRIPTION.labelRes)
        rule.onAllNodesWithText(subLabel)[0].performClick()
        rule.waitForIdle()
        rule.waitUntil(timeoutMillis = 5_000) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            rule.onAllNodesWithTag("sub_empty_state").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("sub_empty_state").assertExists().performClick()
        rule.waitForIdle()
    }

    @Test
    fun multiProviderMovieAndSeriesCategoryManagementWorksAcrossProviders() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val db = app.container.db
        val (xtreamId, stremioId) = runBlocking {
            val activeId = db.providerDao().all().first().id
            val stremio = app.container.providerRepository.add(
                ProviderEntity(
                    name = "Stremio",
                    type = ProviderType.STREMIO,
                    url = "https://api.strem.io",
                    username = "",
                    password = "tok",
                    userAgent = null,
                    streamFormat = StreamFormat.TS,
                    epgOverrideUrls = emptyList(),
                    lastSync = System.currentTimeMillis(),
                    contentOff = Kind.LIVE.name,
                )
            )
            db.categoryDao().upsert(
                listOf(
                    CategoryEntity(providerId = stremio, kind = Kind.MOVIE, remoteId = "st1", name = "Cinemeta Movies", sortOrder = 0),
                    CategoryEntity(providerId = stremio, kind = Kind.MOVIE, remoteId = "st2", name = "Trending Films", sortOrder = 1),
                    CategoryEntity(providerId = stremio, kind = Kind.SERIES, remoteId = "ss1", name = "Cinemeta Series", sortOrder = 0),
                )
            )
            activeId to stremio
        }

        val vm = com.matflixtv.app.ui.settings.SettingsViewModel(app)
        val collectJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
            vm.categoryRows.collect {}
        }
        try {
            fun waitMain(condition: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 5_000
                while (!condition()) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out waiting for SettingsViewModel state")
                    Thread.sleep(20)
                }
            }
            // LIVE only includes active provider.
            vm.categoryKind.value = Kind.LIVE
            waitMain { vm.categoryRows.value.let { it.isNotEmpty() && it.all { r -> r.category.kind == Kind.LIVE } } }
            assert(vm.categoryRows.value.all { it.category.providerId == xtreamId })

            // MOVIE includes both Matflix TV and Stremio categories.
            vm.categoryKind.value = Kind.MOVIE
            waitMain {
                val list = vm.categoryRows.value
                list.any { it.category.providerId == xtreamId && it.category.kind == Kind.MOVIE } &&
                    list.any { it.category.providerId == stremioId && it.category.kind == Kind.MOVIE }
            }
            assert(vm.categoryRows.value.size >= 3)

            // Hide all / Show all updates both providers' movie categories.
            vm.setAllHidden(true)
            waitMain { vm.categoryRows.value.let { it.isNotEmpty() && it.all { r -> r.category.kind == Kind.MOVIE && r.category.hidden } } }
            vm.setAllHidden(false)
            waitMain { vm.categoryRows.value.let { it.isNotEmpty() && it.all { r -> r.category.kind == Kind.MOVIE && !r.category.hidden } } }

            // Reordering a Stremio category moves within Stremio's own providerId.
            val stremioSecond = vm.categoryRows.value.first { it.category.providerId == stremioId && it.category.remoteId == "st2" }.category
            vm.move(stremioSecond, -1)
            waitMain {
                val st = vm.categoryRows.value.filter { it.category.providerId == stremioId && it.category.kind == Kind.MOVIE }
                st.size == 2 && st.first().category.remoteId == "st2"
            }
            assert(vm.categoryRows.value.filter { it.category.providerId == stremioId }.map { it.category.remoteId } == listOf("st2", "st1"))
        } finally {
            collectJob.cancel()
        }
    }
}
