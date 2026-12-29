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
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.update.Update
import com.matflixtv.app.data.update.UpdateHandoverModal
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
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
class Post133UiRefinementsTest {

    private val composeRule = createComposeRule()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(composeRule)

    @Test
    fun updateHandoverModalDisplaysFireTvReopenCopyAndRequiresExplicitConfirmation() {
        var installClicks = 0
        var cancelClicks = 0
        val update = Update(
            version = "1.3.3",
            apkUrl = "https://github.com/mgoo940/MatflixTV/releases/download/v1.3.3/Matflix-TV.apk",
            tag = "v1.3.3",
            apkSizeBytes = 42L * 1024L * 1024L,
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS)) {
                UpdateHandoverModal(
                    update = update,
                    onInstallUpdate = { installClicks++ },
                    onCancel = { cancelClicks++ },
                )
            }
        }

        composeRule.onNodeWithTag("update_handover_modal").assertIsDisplayed()
        composeRule.onNodeWithText(
            "If Matflix TV does not reopen automatically, please launch it from your device's home screen.",
            substring = true,
        ).assertIsDisplayed()
        composeRule.onNodeWithText(
            "Your playlists, favourites, watch history and settings will be retained.",
            substring = true,
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("update_handover_warning_text").assertIsDisplayed()
        composeRule.onNodeWithText("Please do not switch off your device during installation.").assertIsDisplayed()

        // Must never auto-commit installation before user selects Install Update
        assertEquals(0, installClicks)
        assertEquals(0, cancelClicks)

        composeRule.onNodeWithTag("update_handover_install_button").performClick()
        assertEquals(1, installClicks)
        assertEquals(0, cancelClicks)
    }

    @Test
    fun recoveryMaintenanceWarningGatingRespectsScreensCompetingModalsAndSingleSessionDismissal() {
        // Suppressed when no corrupt journal is present
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.Home, corruptJournalDetected = false, dismissedThisSession = false, hasOtherModal = false))

        // Suppressed during onboarding, loading, fullscreen playback, and multi-watch
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.Loading, corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.Setup(), corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.Player("BBC One", live = true), corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.MultiWatch, corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))

        // Suppressed when competing critical modal is open
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.Home, corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = true))

        // Allowed on normal idle screens when no other modal is open
        assertTrue(canShowRecoveryMaintenanceWarning(Screen.Home, corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))
        assertTrue(canShowRecoveryMaintenanceWarning(Screen.Live, corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))
        assertTrue(canShowRecoveryMaintenanceWarning(Screen.Settings(), corruptJournalDetected = true, dismissedThisSession = false, hasOtherModal = false))

        // Suppressed for the rest of the session once dismissed
        assertFalse(canShowRecoveryMaintenanceWarning(Screen.Home, corruptJournalDetected = true, dismissedThisSession = true, hasOtherModal = false))
    }

    @Test
    fun recoveryMaintenanceDialogAndSettingsBannerRenderAndDismissCleanly() {
        var dismissedCount = 0

        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS)) {
                RecoveryMaintenanceDialog(onContinue = { dismissedCount++ })
            }
        }

        composeRule.onNodeWithTag("recovery_maintenance_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("recovery_maintenance_title").assertIsDisplayed()
        composeRule.onNodeWithText("Playlist maintenance requires attention").assertIsDisplayed()
        composeRule.onNodeWithText("Your existing playlists and saved settings have been preserved safely.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("recovery_maintenance_continue_button").performClick()
        assertEquals(1, dismissedCount)
    }

    @Test
    fun recoveryMaintenanceSettingsBannerDisplaysPersistentStatus() {
        composeRule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.LIQUID_GLASS)) {
                RecoveryMaintenanceSettingsBanner()
            }
        }

        composeRule.onNodeWithTag("recovery_maintenance_settings_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Playlist maintenance requires attention").assertIsDisplayed()
        composeRule.onNodeWithText("Send Logs", substring = true).assertIsDisplayed()
    }
}
