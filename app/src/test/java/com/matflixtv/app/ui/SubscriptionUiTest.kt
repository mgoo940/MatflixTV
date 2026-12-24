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
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.subscription.CachedSubscription
import com.matflixtv.app.data.subscription.ExpiryKind
import com.matflixtv.app.data.subscription.PendingRenewalNotification
import com.matflixtv.app.data.subscription.RenewalKind
import com.matflixtv.app.data.subscription.SubscriptionCalculator
import com.matflixtv.app.data.subscription.SubscriptionPrompt
import com.matflixtv.app.ui.settings.SubscriptionCard
import com.matflixtv.app.ui.subscription.SubscriptionExpiredDialog
import com.matflixtv.app.ui.subscription.SubscriptionExpiringDialog
import com.matflixtv.app.ui.subscription.SubscriptionRenewedDialog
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
import java.time.ZoneOffset
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class SubscriptionUiTest {
    val rule = createComposeRule()

    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    private fun epochMs(y: Int, m: Int, d: Int): Long =
        ZonedDateTime.of(y, m, d, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun expiringDialogShowsExactCopyHoursAndBothButtons() {
        val actions = mutableListOf<String>()
        val prompt = SubscriptionPrompt.ExpiringSoon(
            providerId = 1L,
            playlistName = "Matflix TV",
            username = "alice",
            expiryEpochMs = epochMs(2026, 3, 20),
            daysRemaining = null,
            hoursRemaining = 8,
            bucketKey = "UNDER_24H",
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                SubscriptionExpiringDialog(
                    prompt = prompt,
                    onRemindLater = { actions += "later" },
                    onOk = { actions += "ok" },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Subscription Expiring Soon").assertIsDisplayed()
        rule.onNodeWithText("Your Matflix TV subscription will expire in 8 hours.").assertIsDisplayed()
        rule.onNodeWithText("To avoid interruption to your service, please contact Matflix TV Support to arrange your renewal.").assertIsDisplayed()
        rule.onNodeWithTag("sub_expiring_remind_later").assertIsDisplayed().performClick()
        rule.onNodeWithTag("sub_expiring_ok").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf("later", "ok"), actions)
    }

    @Test
    fun expiredDialogShowsExactCopyInlineStatusAndButtons() {
        val actions = mutableListOf<String>()
        val prompt = SubscriptionPrompt.Expired(
            providerId = 1L,
            playlistName = "Matflix TV",
            username = "alice",
            expiryEpochMs = epochMs(2026, 3, 10),
            bucketKey = "EXPIRED",
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                SubscriptionExpiredDialog(
                    prompt = prompt,
                    checking = false,
                    statusMessage = "Your subscription is still shown as expired by the server.",
                    onDismiss = { actions += "dismiss" },
                    onCheckSubscription = { actions += "check" },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Subscription Expired").assertIsDisplayed()
        rule.onNodeWithText("Your Matflix TV subscription has expired.").assertIsDisplayed()
        rule.onNodeWithText("Please contact Matflix TV Support to renew your subscription and restore access to your service.").assertIsDisplayed()
        rule.onNodeWithTag("sub_expired_status_message").assertIsDisplayed()
        rule.onNodeWithTag("sub_expired_check_button").assertIsDisplayed().performClick()
        rule.onNodeWithTag("sub_expired_dismiss_button").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(listOf("check", "dismiss"), actions)
    }

    @Test
    fun renewedDialogShowsExtensionDurationDatesAndSingleOkButton() {
        var dismissed = false
        val notification = PendingRenewalNotification(
            providerId = 1L,
            playlistName = "Matflix TV",
            kind = RenewalKind.EXTENDED,
            previousExpiryEpochMs = epochMs(2026, 3, 20),
            newExpiryEpochMs = epochMs(2027, 3, 20),
            extensionLabel = "+12 months",
            dedupeKey = "EXT:1->2",
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                SubscriptionRenewedDialog(notification = notification, onOk = { dismissed = true })
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Subscription Renewed!").assertIsDisplayed()
        rule.onNodeWithText("Your Matflix TV subscription has been successfully extended.").assertIsDisplayed()
        rule.onNodeWithText("+12 months").assertIsDisplayed()
        rule.onNodeWithText("Thank you for continuing to use Matflix TV. Happy streaming!").assertIsDisplayed()
        rule.onNodeWithTag("sub_renewed_prev_expiry").assertIsDisplayed()
        rule.onNodeWithTag("sub_renewed_new_expiry").assertIsDisplayed()
        val dialogBounds = rule.onNodeWithTag("sub_renewed_dialog").fetchSemanticsNode().boundsInRoot
        val okBounds = rule.onNodeWithTag("sub_renewed_ok").fetchSemanticsNode().boundsInRoot
        val density = rule.density.density
        assertTrue("Renewed dialog width should be compact (<= 410dp), was ${dialogBounds.width / density}dp", dialogBounds.width / density <= 410f)
        assertTrue("OK button height should meet 48dp touch target, was ${okBounds.height / density}dp", okBounds.height / density >= 47.5f)
        rule.onNodeWithTag("sub_renewed_ok").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(true, dismissed)
    }

    @Test
    fun subscriptionCardDisplaysAllDetailsNeverPasswordAndTriggersForceRecheck() {
        var rechecks = 0
        val provider = ProviderEntity(
            id = 7L,
            name = "Matflix TV",
            type = ProviderType.XTREAM,
            url = "https://matflixtv.xyz",
            username = "member_one",
            password = "TOP_SECRET_PASSWORD_999",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
        )
        val nowMs = epochMs(2026, 3, 1)
        val cached = CachedSubscription(
            providerId = 7L,
            playlistName = "Matflix TV",
            username = "member_one",
            rawStatus = "Active",
            auth = 1,
            expiryKind = ExpiryKind.TIMESTAMP,
            expiryEpochMs = epochMs(2026, 3, 25),
            maxConnections = 3,
            activeConnections = 1,
            lastCheckedAtMs = nowMs,
            serverConfirmedExpired = false,
        )
        val eval = SubscriptionCalculator.evaluate(cached, nowMs, ZoneOffset.UTC)
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                SubscriptionCard(
                    provider = provider,
                    cached = cached,
                    evaluation = eval,
                    checking = false,
                    errorMessage = null,
                    onForceRecheck = { rechecks++ },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Matflix TV").assertIsDisplayed()
        rule.onNodeWithText("member_one").assertIsDisplayed()
        rule.onNodeWithText("24 days").assertIsDisplayed()
        rule.onNodeWithText("3").assertIsDisplayed()
        rule.onNodeWithText("1").assertIsDisplayed()
        rule.onNodeWithText("Force Subscription Recheck").assertIsDisplayed()
        rule.onNodeWithText("TOP_SECRET_PASSWORD_999", substring = true).assertDoesNotExist()
        val cardBounds = rule.onNodeWithTag("sub_card_7").fetchSemanticsNode().boundsInRoot
        val btnBounds = rule.onNodeWithTag("sub_force_recheck_7").fetchSemanticsNode().boundsInRoot
        val activeConnBounds = rule.onNodeWithTag("sub_active_conn_7").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Recheck button (${btnBounds.width}) should be compact compared to card (${cardBounds.width})",
            btnBounds.width < cardBounds.width * 0.6f,
        )
        assertTrue(
            "Recheck button should be positioned in the right half of the card",
            btnBounds.left > cardBounds.left + cardBounds.width * 0.45f,
        )
        assertTrue(
            "Recheck button should sit below the metadata rows",
            btnBounds.top >= activeConnBounds.bottom,
        )
        rule.onNodeWithTag("sub_force_recheck_7").performClick()
        rule.waitForIdle()
        assertEquals(1, rechecks)
    }

    @Test
    fun subscriptionCardShowsCheckingStateAndIgnoresDuplicateClicks() {
        var rechecks = 0
        val provider = ProviderEntity(
            id = 8L,
            name = "Matflix TV",
            type = ProviderType.XTREAM,
            url = "https://matflixtv.xyz",
            username = "member_two",
            password = "secret",
            userAgent = null,
            streamFormat = StreamFormat.TS,
            epgOverrideUrls = emptyList(),
            lastSync = null,
        )
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                SubscriptionCard(
                    provider = provider,
                    cached = null,
                    evaluation = null,
                    checking = true,
                    errorMessage = null,
                    onForceRecheck = { rechecks++ },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Checking subscription…").assertIsDisplayed()
        rule.onNodeWithTag("sub_force_recheck_8").performClick()
        rule.waitForIdle()
        assertEquals(0, rechecks)
    }
}
