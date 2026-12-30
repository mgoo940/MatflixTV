package com.matflixtv.app.data.update

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import org.junit.Assert.assertEquals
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
@Config(sdk = [34], qualifiers = "w960dp-h720dp-land")
class UpdateAvailableModalSimplificationTest {
    val rule = createComposeRule()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager)
                .addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @Test
    fun genuineUpdateAvailableModalOmitsReleaseNotesAndShowsConciseCopy() {
        val update = Update(
            version = "1.4.0",
            apkUrl = "https://example.com/Matflix-TV.apk",
            tag = "v1.4.0",
            apkSizeBytes = 42L * 1024L * 1024L,
            releaseSummary = "Should never appear in Update Available popup",
        )

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                UpdateAvailableModal(
                    update = update,
                    currentVersion = "1.3.2",
                    permissionStatus = InstallPermissionStatus.GRANTED,
                    onUpdateNow = {},
                    onRemindLater = {},
                )
            }
        }

        rule.onNodeWithTag("update_available_modal").assertIsDisplayed()
        rule.onNodeWithText("1.3.2").assertIsDisplayed()
        rule.onNodeWithText("1.4.0").assertIsDisplayed()
        rule.onNodeWithTag("update_download_size_cell").assertIsDisplayed()
        rule.onNodeWithText("42.0 MB").assertIsDisplayed()
        rule.onNodeWithTag("update_permission_badge").assertIsDisplayed()
        rule.onNodeWithText("Granted").assertIsDisplayed()
        rule.onNodeWithText(
            "A new version of Matflix TV is available. Your playlists, favourites and settings will be retained.",
        ).assertIsDisplayed()
        rule.onNodeWithText(
            "You'll be able to see what's new after installing the update.",
        ).assertIsDisplayed()
        rule.onNodeWithTag("update_now_button").assertIsDisplayed().assertIsFocused()
        rule.onNodeWithTag("update_remind_later_button").assertIsDisplayed()
        // Compact popup fits without needing scrolling
        rule.onNodeWithTag("update_modal_scroll_hint").assertDoesNotExist()

        // Release notes and What's New summary must be completely absent
        rule.onNodeWithText("What's in this update", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Should never appear", substring = true).assertDoesNotExist()
    }

    @Test
    fun genuineUpdateAvailableModalOmitsDownloadSizeWhenUnavailable() {
        val update = Update(
            version = "1.4.0",
            apkUrl = "https://example.com/Matflix-TV.apk",
            tag = "v1.4.0",
            apkSizeBytes = null,
            releaseSummary = "Ignored release notes",
        )

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                UpdateAvailableModal(
                    update = update,
                    currentVersion = "1.3.2",
                    permissionStatus = InstallPermissionStatus.DENIED,
                    onUpdateNow = {},
                    onRemindLater = {},
                )
            }
        }

        rule.onNodeWithTag("update_download_size_cell").assertDoesNotExist()
        rule.onNodeWithText("Required").assertIsDisplayed()
        rule.onNodeWithText("Ignored release notes", substring = true).assertDoesNotExist()
    }

    @Test
    fun testSimulationUpdateAvailableModalUsesSameSimplifiedLayoutWithoutReleaseNotes() {
        val controller = UpdaterSimulationController(stepDelayMs = 1L)
        assertNull(controller.simulatedUpdate.releaseSummary)

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                UpdateAvailableModal(
                    update = controller.simulatedUpdate,
                    currentVersion = "1.3.2",
                    permissionStatus = InstallPermissionStatus.GRANTED,
                    onUpdateNow = {},
                    onRemindLater = {},
                )
            }
        }

        rule.onNodeWithText("1.3.2").assertIsDisplayed()
        rule.onNodeWithText(SIMULATED_UPDATE_VERSION).assertIsDisplayed()
        rule.onNodeWithText("38.0 MB").assertIsDisplayed()
        rule.onNodeWithText(
            "A new version of Matflix TV is available. Your playlists, favourites and settings will be retained.",
        ).assertIsDisplayed()
        rule.onNodeWithText(
            "You'll be able to see what's new after installing the update.",
        ).assertIsDisplayed()
        rule.onNodeWithTag("update_now_button").assertIsDisplayed().assertIsFocused()
        rule.onNodeWithText("What's in this update", substring = true).assertDoesNotExist()
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    @Config(sdk = [34], qualifiers = "w960dp-h420dp-land")
    fun overflowingUpdaterGuidanceModalSupportsSharedWhatsNewDpadScrolling() {
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                UpdatePermissionModal(
                    recheckFailed = true,
                    onOpenSettings = {},
                    onCheckAgain = {},
                    onCancel = {},
                )
            }
        }

        rule.onNodeWithTag("update_permission_modal").assertIsDisplayed()
        rule.onNodeWithTag("update_perm_settings_button").assertIsFocused()
        rule.onNodeWithTag("update_modal_scroll_hint").assertIsDisplayed()

        val initialScroll = rule.onNodeWithTag("update_modal_scroll_body")
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertEquals(0f, initialScroll, 0.1f)

        // Pressing D-pad Down while focus remains on the primary button scrolls the guidance body
        rule.onNodeWithTag("update_perm_settings_button").performKeyInput {
            pressKey(Key.DirectionDown)
        }
        rule.waitForIdle()

        val afterDownScroll = rule.onNodeWithTag("update_modal_scroll_body")
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertTrue("Expected D-pad Down to scroll modal body, got $afterDownScroll", afterDownScroll > 0f)
        rule.onNodeWithTag("update_perm_settings_button").assertIsFocused()
    }

    @Test
    fun sharedModalScrollKeyStepMatchesWhatsNewDpadScrolling() {
        assertEquals(140f, modalScrollKeyStep(Key.DirectionDown))
        assertEquals(280f, modalScrollKeyStep(Key.PageDown))
        assertEquals(-140f, modalScrollKeyStep(Key.DirectionUp))
        assertEquals(-280f, modalScrollKeyStep(Key.PageUp))
        assertNull(modalScrollKeyStep(Key.DirectionLeft))
        assertNull(modalScrollKeyStep(Key.DirectionRight))
        assertNull(modalScrollKeyStep(Key.Enter))
    }
}
