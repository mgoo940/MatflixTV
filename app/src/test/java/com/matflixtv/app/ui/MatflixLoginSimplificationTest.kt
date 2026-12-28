package com.matflixtv.app.ui

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.IptvApp
import com.matflixtv.app.R
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.support.PhoneField
import com.matflixtv.app.data.support.PhoneFormServer
import com.matflixtv.app.ui.settings.SettingsViewModel
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import kotlinx.coroutines.runBlocking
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
import java.net.InetAddress
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land")
class MatflixLoginSimplificationTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<IptvApp>()
            Shadows.shadowOf(app.packageManager)
                .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
            runCatching {
                androidx.work.WorkManager.initialize(
                    app,
                    androidx.work.Configuration.Builder().build(),
                )
            }
        }
    }).around(composeRule)

    @Test
    fun newMatflixLoginHidesAlternativeProviderSelectorsAndDefaultsToXtream() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val vm = AppViewModel(app)
        val settingsVm = SettingsViewModel(app)

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                ProviderFormScreen(vm = vm, settingsVm = settingsVm, editId = null)
            }
        }
        composeRule.waitForIdle()
        val enterRemote = app.getString(R.string.pl_enter_remote)
        if (composeRule.onAllNodesWithText(enterRemote).fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithText(enterRemote).performClick()
            composeRule.waitForIdle()
        }

        // Alternative provider selectors are NOT shown during initial Matflix TV login / Add Playlist
        val hiddenLabels = listOf("M3U", "Stalker", "Dispatcharr", "Plex", "Jellyfin", "Emby", "SMB", "Stremio")
        for (label in hiddenLabels) {
            assertEquals(
                "Provider option '$label' must be hidden on simplified Matflix TV login",
                0,
                composeRule.onAllNodesWithText(label, ignoreCase = true).fetchSemanticsNodes().size,
            )
        }

        // Matflix Sign In heading, Username, Password, and Sign In action are shown; server URL stays hidden by default
        composeRule.onNodeWithText(app.getString(R.string.set_b_matflix_sign_in_title)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.set_b_username)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.set_b_password)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.set_b_matflix_sign_in)).assertExists()
        assertEquals(0, composeRule.onAllNodesWithText(app.getString(R.string.set_b_alt_server_address)).fetchSemanticsNodes().size)
    }

    @Test
    fun existingM3uProviderCanStillBeEditedWithoutBreakingCompatibility() {
        val app = ApplicationProvider.getApplicationContext<IptvApp>()
        val editId = runBlocking {
            app.container.providerRepository.add(
                ProviderEntity(
                    name = "Legacy M3U",
                    type = ProviderType.M3U,
                    url = "https://legacy.example/playlist.m3u",
                    username = null,
                    password = null,
                    userAgent = null,
                    streamFormat = StreamFormat.TS,
                    epgOverrideUrls = emptyList(),
                    lastSync = null,
                ),
            )
        }
        val vm = AppViewModel(app)
        val settingsVm = SettingsViewModel(app)

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                ProviderFormScreen(vm = vm, settingsVm = settingsVm, editId = editId)
            }
        }
        composeRule.waitForIdle()

        // Legacy M3U URL field still renders when editing an existing M3U playlist
        composeRule.onNodeWithText(app.getString(R.string.set_b_playlist_url)).assertExists()
        composeRule.onNodeWithText("https://legacy.example/playlist.m3u").assertExists()
    }

    @Test
    fun phoneQrFormCollectsMatflixUsernameAndPasswordOnlyAndDefaultsServerUrl() {
        val server = PhoneFormServer(
            addr = InetAddress.getLoopbackAddress(),
            path = "add",
            title = "Sign in to Matflix TV",
            types = emptyList(),
            type = "Xtream",
            fields = listOf(
                PhoneField("user", "Username"),
                PhoneField("pass", "Password", secret = true),
            ),
            sendLabel = "Send to TV",
            doneText = "Sent",
            onSubmit = {},
        )
        try {
            val html = URL(server.url).readText()
            assertTrue(html.contains("Username"))
            assertTrue(html.contains("Password"))
            assertFalse("QR form must not ask for playlist type picker", html.contains("<select"))
            assertFalse("QR form must not expose M3U", html.contains("M3U"))
            assertFalse("QR form must not expose Dispatcharr", html.contains("Dispatcharr"))
            assertEquals("https://matflixtv.xyz", MatflixConfig.XTREAM_SERVER_URL)
        } finally {
            server.stop()
        }
    }
}
