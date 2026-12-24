package com.matflixtv.app.ui.settings

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.BuildConfig
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import org.junit.Assert.assertEquals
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
class SupportRowTest {
    val rule = createComposeRule()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    @Test
    fun readAppVersionInfoReturnsDynamicInstalledVersionAndBuild() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val info = readAppVersionInfo(ctx)
        assertEquals(BuildConfig.VERSION_NAME, info.versionName)
        assertEquals(BuildConfig.VERSION_CODE.toLong(), info.versionCode)
        assertTrue(info.versionName.isNotBlank())
        assertTrue(info.versionCode > 0L)
    }

    @Test
    fun aboutSectionShowsMatflixTvBrandingDynamicVersionAndNoUpstreamPromo() {
        val expectedVersion = "${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
        val expectedBadge = "Version ${BuildConfig.VERSION_NAME} · Build ${BuildConfig.VERSION_CODE}"

        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AboutRows(Modifier)
                }
            }
        }
        rule.waitForIdle()

        // Matflix TV brand header, transparent logo, app name and dynamic version/build
        rule.onNodeWithTag("aboutBrandHeader").assertIsDisplayed()
        rule.onNodeWithTag("aboutLogo").assertIsDisplayed()
        rule.onNodeWithTag("aboutAppName").assertIsDisplayed().assertTextContains("Matflix TV")
        rule.onNodeWithTag("aboutVersionBadge").assertIsDisplayed().assertTextContains(expectedBadge)
        rule.onNodeWithTag("aboutVersionRow").assertIsDisplayed().assertTextContains(expectedVersion)
        rule.onNodeWithTag("aboutSupportRow").assertIsDisplayed().assertTextContains("Matflix TV Support")
        rule.onNodeWithTag("aboutSendLogsRow").assertIsDisplayed().assertTextContains("Send Logs")
        rule.onNodeWithTag("aboutLicencesRow").assertDoesNotExist()

        // Upstream IMD-TV branding, Ko-fi donations, upstream websites and support email must not appear
        listOf(
            "IMD TV",
            "imd-tv.com",
            "ko-fi.com",
            "majorleeevil",
            "support@imd-tv.com",
            "Open Source Licences",
        ).forEach { forbidden ->
            assertEquals(
                "Main About page must not show text: $forbidden",
                0,
                rule.onAllNodesWithText(forbidden, substring = true, ignoreCase = true).fetchSemanticsNodes().size,
            )
        }
    }

    @Test
    fun aboutSupportDialogOpensCleanly() {
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_PLUS)) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AboutRows(Modifier)
                }
            }
        }
        rule.waitForIdle()

        // Open Matflix TV Support dialog
        rule.onNodeWithTag("aboutSupportRow").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("aboutSupportDialog")
            .assertIsDisplayed()
            .assertTextContains("Matflix TV Support", substring = true)
            .assertTextContains(BuildConfig.VERSION_NAME, substring = true)

        // Close Support dialog cleanly
        rule.onAllNodesWithText("Close", useUnmergedTree = true)[0].performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("aboutSupportDialog").assertDoesNotExist()
    }

    @Test
    fun noticeAssetRetainsGpl3AndUpstreamAttribution() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val notice = ctx.assets.open("NOTICE").bufferedReader().use { it.readText() }
        assertTrue(notice.contains("GPL", ignoreCase = true))
        assertTrue(notice.contains("IMD TV", ignoreCase = true))
    }
}
