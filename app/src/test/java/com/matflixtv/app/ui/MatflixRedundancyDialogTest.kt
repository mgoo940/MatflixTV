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
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import org.junit.Assert.assertEquals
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
class MatflixRedundancyDialogTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @Test
    fun connectionFailureDialogDisplaysRequiredMessageAndThreeOptions() {
        val actions = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                MatflixConnectionFailureDialog(
                    onRetry = { actions += "retry" },
                    onChangeServer = { actions += "change" },
                    onCancel = { actions += "cancel" },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Unable to connect to Matflix TV servers").assertIsDisplayed()
        rule.onNodeWithText(
            "The server may be temporarily unavailable or experiencing connectivity issues. Please try again or contact Matflix TV Support for an alternative server address.",
        ).assertIsDisplayed()
        rule.onNodeWithTag("retry_connection_button").assertIsDisplayed().performClick()
        rule.onNodeWithTag("change_server_address_button").assertIsDisplayed().performClick()
        rule.onNodeWithTag("cancel_connection_button").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf("retry", "change", "cancel"), actions)
    }

    @Test
    fun confirmAlternativeServerDialogRequiresExplicitConfirmationWithSupportAdvice() {
        val actions = mutableListOf<String>()
        val altUrl = "https://backup.matflixtv.xyz"
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                ConfirmAlternativeServerDialog(
                    serverUrl = altUrl,
                    onConfirm = { actions += "confirm" },
                    onCancel = { actions += "cancel" },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Confirm alternative server").assertIsDisplayed()
        rule.onNodeWithTag("confirm_alt_server_body").assertIsDisplayed()
        rule.onNodeWithText(
            "You are about to send your Matflix TV credentials to:\n$altUrl\n\nOnly use an address supplied by Matflix TV Support.",
        ).assertIsDisplayed()
        rule.onNodeWithTag("confirm_alt_server_button").assertIsDisplayed().performClick()
        rule.onNodeWithTag("cancel_alt_server_button").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf("confirm", "cancel"), actions)
    }
}
