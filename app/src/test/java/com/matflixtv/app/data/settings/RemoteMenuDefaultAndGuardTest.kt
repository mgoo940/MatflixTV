package com.matflixtv.app.data.settings

import android.view.KeyEvent
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteMenuDefaultAndGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun newRepo(folderName: String): Pair<androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>, SettingsRepository> {
        val prefs = PreferenceDataStoreFactory.create(scope = scope) {
            File(tmp.newFolder(folderName), "prefs.preferences_pb")
        }
        return prefs to SettingsRepository(prefs)
    }

    @Test
    fun freshInstallInitialisesMenuButtonToHomeOnce() = runTest {
        val (_, repo) = newRepo("fresh_install")

        val appliedFirst = repo.initializeFreshInstallRemoteButtons(
            hasExistingProviders = { false },
            packageWasUpdated = { false },
            currentVersionName = "1.3.2",
            currentVersionCode = 29,
        )
        assertTrue(appliedFirst)
        assertEquals(DEFAULT_FRESH_REMOTE_BUTTONS, repo.settings.first().remoteButtons)
        assertEquals(
            mapOf(KeyEvent.KEYCODE_MENU to RemoteAction.HOME),
            parseRemoteButtons(repo.settings.first().remoteButtons),
        )

        // Running again on restart is a no-op
        val appliedSecond = repo.initializeFreshInstallRemoteButtons(
            hasExistingProviders = { false },
            packageWasUpdated = { false },
            currentVersionName = "1.3.2",
            currentVersionCode = 29,
        )
        assertFalse(appliedSecond)
    }

    @Test
    fun freshInstallIgnoresConcurrentCurrentVersionUpdaterStamps() = runTest {
        val (prefs, repo) = newRepo("fresh_with_updater_stamps")
        // Simulate MainActivity.onStart() stamping current version concurrently on first launch
        prefs.edit { p ->
            p[stringPreferencesKey("last_installed_version")] = "1.3.2"
            p[intPreferencesKey("last_installed_version_code")] = 29
            p[stringPreferencesKey("notes_seen")] = "1.3.2"
            p[intPreferencesKey("notes_seen_code")] = 29
        }

        val applied = repo.initializeFreshInstallRemoteButtons(
            hasExistingProviders = { false },
            packageWasUpdated = { false },
            currentVersionName = "1.3.2",
            currentVersionCode = 29,
        )
        assertTrue(applied)
        assertEquals("82=HOME", repo.settings.first().remoteButtons)
    }

    @Test
    fun existingInstallWithPersistedSettingsOrEmptyRemoteButtonsIsPreserved() = runTest {
        val (prefs, repo) = newRepo("existing_settings")
        // Existing install had persisted settings (even with intentionally empty remoteButtons)
        prefs.edit { p ->
            p[stringPreferencesKey("theme")] = ThemeId.CELESTIAL_GLASS.name
        }

        val applied = repo.initializeFreshInstallRemoteButtons(
            hasExistingProviders = { false },
            packageWasUpdated = { false },
            currentVersionName = "1.3.2",
            currentVersionCode = 29,
        )
        assertFalse(applied)
        assertEquals("", repo.settings.first().remoteButtons)
    }

    @Test
    fun existingInstallWithProvidersOrUpgradeSignalsNeverAppliesFreshDefault() = runTest {
        val (_, repoWithProviders) = newRepo("existing_providers")
        assertFalse(
            repoWithProviders.initializeFreshInstallRemoteButtons(
                hasExistingProviders = { true },
                packageWasUpdated = { false },
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
            ),
        )
        assertEquals("", repoWithProviders.settings.first().remoteButtons)

        val (_, repoUpgradedPkg) = newRepo("upgraded_pkg")
        assertFalse(
            repoUpgradedPkg.initializeFreshInstallRemoteButtons(
                hasExistingProviders = { false },
                packageWasUpdated = { true },
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
            ),
        )
        assertEquals("", repoUpgradedPkg.settings.first().remoteButtons)

        val (prefsEarlierVer, repoEarlierVer) = newRepo("earlier_version_stamp")
        prefsEarlierVer.edit { p ->
            p[stringPreferencesKey("last_installed_version")] = "1.3.1"
            p[intPreferencesKey("last_installed_version_code")] = 28
        }
        assertFalse(
            repoEarlierVer.initializeFreshInstallRemoteButtons(
                hasExistingProviders = { false },
                packageWasUpdated = { false },
                currentVersionName = "1.3.2",
                currentVersionCode = 29,
            ),
        )
        assertEquals("", repoEarlierVer.settings.first().remoteButtons)
    }

    @Test
    fun userEditRemovalAndBackupRestorePersistAcrossRestartsWithoutReapplyingDefault() = runTest {
        val (_, repo) = newRepo("user_edit_remove")
        assertTrue(repo.initializeFreshInstallRemoteButtons())
        assertEquals("82=HOME", repo.settings.first().remoteButtons)

        // User reassigns Menu to SEARCH
        repo.update { it.copy(remoteButtons = mapOf(KeyEvent.KEYCODE_MENU to RemoteAction.SEARCH).encodeRemoteButtons()) }
        assertEquals("82=SEARCH", repo.settings.first().remoteButtons)
        assertFalse(repo.initializeFreshInstallRemoteButtons())
        assertEquals("82=SEARCH", repo.settings.first().remoteButtons)

        // User removes Menu shortcut completely
        repo.update { it.copy(remoteButtons = "") }
        assertEquals("", repo.settings.first().remoteButtons)
        assertFalse(repo.initializeFreshInstallRemoteButtons())
        assertEquals("", repo.settings.first().remoteButtons)

        // Restoring a backup with custom shortcuts preserves them and never re-triggers fresh default
        val (_, restoredRepo) = newRepo("backup_restore_empty")
        restoredRepo.update { it.copy(remoteButtons = "") }
        assertFalse(restoredRepo.initializeFreshInstallRemoteButtons())
        assertEquals("", restoredRepo.settings.first().remoteButtons)
    }

    @Test
    fun menuResolvesToHomeAndSystemHomeKeyIsNeverIntercepted() {
        val assignments = parseRemoteButtons(DEFAULT_FRESH_REMOTE_BUTTONS)
        assertEquals(RemoteAction.HOME, resolveRemoteAction(KeyEvent.KEYCODE_MENU, assignments, numberKeysForChannels = true))
        assertEquals(RemoteAction.HOME, resolveRemoteAction(KeyEvent.KEYCODE_MENU, assignments, numberKeysForChannels = false))

        // System Home key is strictly reserved and never assignable or resolvable
        assertFalse(isAssignableRemoteKey(KeyEvent.KEYCODE_HOME, allowNumberKeys = true))
        val poisoned = mapOf(KeyEvent.KEYCODE_HOME to RemoteAction.HOME, KeyEvent.KEYCODE_MENU to RemoteAction.HOME)
        assertNull(resolveRemoteAction(KeyEvent.KEYCODE_HOME, poisoned, numberKeysForChannels = false))
        assertEquals(RemoteAction.HOME, resolveRemoteAction(KeyEvent.KEYCODE_MENU, poisoned, numberKeysForChannels = false))
    }

    @Test
    fun canDispatchRemoteShortcutBlocksUnsafeContextsAndAllowsNormalNavigation() {
        assertTrue(
            canDispatchRemoteShortcut(
                isOnboardingOrLoading = false,
                capturing = false,
                trailerActive = false,
                parentalOpen = false,
                inSearchTyping = false,
                criticalModalOpen = false,
            ),
        )
        assertFalse(canDispatchRemoteShortcut(true, false, false, false, false, false))
        assertFalse(canDispatchRemoteShortcut(false, true, false, false, false, false))
        assertFalse(canDispatchRemoteShortcut(false, false, true, false, false, false))
        assertFalse(canDispatchRemoteShortcut(false, false, false, true, false, false))
        assertFalse(canDispatchRemoteShortcut(false, false, false, false, true, false))
        assertFalse(canDispatchRemoteShortcut(false, false, false, false, false, true))
    }
}
