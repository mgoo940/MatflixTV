package com.matflixtv.app.ui

import android.app.Application
import android.content.ComponentName
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.settings.RemoteAction
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.settings.parseRemoteButtons
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w960dp-h540dp-land")
class StartupAndMenuShortcutRegressionTest {
    val rule = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(tmp)
        .around(object : ExternalResource() {
            override fun before() {
                val app = ApplicationProvider.getApplicationContext<Application>()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
            }
        })
        .around(rule)

    @Test
    fun packageUpdateAndPostUpdateMaintenanceDetectionDistinguishesUpgradeFromFreshInstall() {
        val t0 = 1_700_000_000_000L
        assertFalse(isPackageUpdatedSinceInstall(t0, t0))
        assertFalse(isPackageUpdatedSinceInstall(t0, t0 + 500L))
        assertTrue(isPackageUpdatedSinceInstall(t0, t0 + 10_000L))

        assertFalse(
            detectPostUpdateMaintenance(
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
                storedVersionName = null,
                storedVersionCode = null,
                packageUpdated = false,
                hasPendingRecoveryJournal = false,
                hasExistingData = false,
                recoveryDone = false,
            ),
        )
        assertTrue(
            detectPostUpdateMaintenance(
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
                storedVersionName = "1.3.2",
                storedVersionCode = 29,
                packageUpdated = false,
                hasPendingRecoveryJournal = true,
                hasExistingData = true,
                recoveryDone = false,
            ),
        )
        assertTrue(
            detectPostUpdateMaintenance(
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
                storedVersionName = "1.3.1",
                storedVersionCode = 28,
                packageUpdated = true,
                hasPendingRecoveryJournal = false,
                hasExistingData = true,
                recoveryDone = false,
            ),
        )
        assertTrue(
            detectPostUpdateMaintenance(
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
                storedVersionName = "1.3.1",
                storedVersionCode = 28,
                packageUpdated = false,
                hasPendingRecoveryJournal = false,
                hasExistingData = true,
                recoveryDone = true,
            ),
        )
    }

    @Test
    fun startupLoadingScreenShowsBrandedUpdateProgressAndRetryOnFailure() {
        var retried = 0
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                StartupLoadingScreen(
                    state = StartupMaintenanceState(
                        phase = StartupMaintenancePhase.FAILED,
                        isPostUpdate = true,
                        errorDetail = "Database busy",
                        canRetry = true,
                    ),
                    onRetry = { retried++ },
                )
            }
        }
        rule.onNodeWithTag("startup_loading_screen").assertIsDisplayed()
        rule.onNodeWithTag("startup_retry_button").assertIsDisplayed().performClick()
        assertEquals(1, retried)
    }

    @Test
    fun startupLoadingScreenShowsPostUpdateMessagingDuringPlaylistConsolidation() {
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides themeOf(ThemeId.CELESTIAL_GLASS)) {
                StartupLoadingScreen(
                    state = StartupMaintenanceState(
                        phase = StartupMaintenancePhase.CONSOLIDATING_PLAYLISTS,
                        isPostUpdate = true,
                    ),
                    onRetry = {},
                )
            }
        }
        rule.onNodeWithTag("startup_loading_screen").assertIsDisplayed()
        rule.onNodeWithText("Updating Matflix TV").assertIsDisplayed()
        rule.onNodeWithText("Consolidating playlists and settings…").assertIsDisplayed()
        rule.onNodeWithTag("startup_retry_button").assertDoesNotExist()
    }

    @Test
    fun freshInstallInitializesMenuShortcutToHomeAndPreservesUpgradedOrCustomizedUsers() = runBlocking {
        // 1. Fresh install gets KEYCODE_MENU (82) -> HOME
        val freshStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { File(tmp.newFolder("fresh"), "settings.preferences_pb") },
        )
        val freshRepo = SettingsRepository(freshStore)
        assertTrue(
            freshRepo.initializeFreshInstallRemoteButtons(
                hasExistingProviders = { false },
                packageWasUpdated = { false },
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
            ),
        )
        val freshButtons = parseRemoteButtons(freshRepo.settings.first().remoteButtons)
        assertEquals(RemoteAction.HOME, freshButtons[KeyEvent.KEYCODE_MENU])

        // 2. User clears Menu shortcut -> subsequent launch MUST NOT overwrite it back to HOME
        freshRepo.update { it.copy(remoteButtons = "") }
        assertFalse(
            freshRepo.initializeFreshInstallRemoteButtons(
                hasExistingProviders = { false },
                packageWasUpdated = { false },
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
            ),
        )
        assertNull(parseRemoteButtons(freshRepo.settings.first().remoteButtons)[KeyEvent.KEYCODE_MENU])

        // 3. Existing upgraded installation (providers exist / package updated) must NOT have Menu shortcut forced
        val upgradedStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { File(tmp.newFolder("upgraded"), "settings.preferences_pb") },
        )
        val upgradedRepo = SettingsRepository(upgradedStore)
        assertFalse(
            upgradedRepo.initializeFreshInstallRemoteButtons(
                hasExistingProviders = { true },
                packageWasUpdated = { true },
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
            ),
        )
        assertNull(parseRemoteButtons(upgradedRepo.settings.first().remoteButtons)[KeyEvent.KEYCODE_MENU])
    }
}
