package com.matflixtv.app.data.update

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.ui.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class WhatsNewTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun newPrefs(scope: CoroutineScope, name: String) =
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "$name.preferences_pb") }

    private fun newUpdater(
        prefs: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
        currentVersion: String = "1.3.2",
        currentVersionCode: Int = 29,
        packageWasUpdated: Boolean = false,
    ): Updater {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Updater(
            context = context,
            http = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true },
            prefs = prefs,
            currentVersion = currentVersion,
            currentVersionCode = currentVersionCode,
            packageWasUpdatedProvider = { packageWasUpdated },
        )
    }

    @Test
    fun freshInstallNeverDisplaysWhatsNewEvenWhenSideloadTimestampsDiffer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs(scope, "fresh_install")
            // Simulate Fire TV sideload where lastUpdateTime > firstInstallTime on a brand-new install
            val updater = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)

            updater.checkWhatsNew()

            assertNull(updater.whatsNewRelease.value)
            assertNull(updater.whatsNew.value)

            val stored = prefs.data.first()
            assertEquals("1.3.2", stored[Updater.KEY_LAST_INSTALLED_VERSION])
            assertEquals(29, stored[Updater.KEY_LAST_INSTALLED_VERSION_CODE])
            assertEquals("1.3.2", stored[Updater.KEY_NOTES_SEEN])
            assertEquals(29, stored[Updater.KEY_NOTES_SEEN_CODE])

            // Relaunch also never shows What's New
            val relaunched = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)
            relaunched.checkWhatsNew()
            assertNull(relaunched.whatsNewRelease.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun upgradeFrom131DisplaysWhatsNewOnceAndPersistsDismissal() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs(scope, "upgrade_131_to_132")
            // Existing 1.3.1 installation persisted `notes_seen = "1.3.1"`
            prefs.edit { it[Updater.KEY_NOTES_SEEN] = "1.3.1" }

            val updater = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)
            updater.checkWhatsNew()

            val notes = updater.whatsNewRelease.value
            assertNotNull("Expected What's New dialog after upgrade from 1.3.1 to 1.3.2", notes)
            assertEquals("1.3.2", notes!!.version)
            assertEquals("What's New in Matflix TV 1.3.2", notes.heading)
            assertEquals(6, notes.sections.size)

            // If the app restarts before the user dismisses the modal (e.g. deferred during onboarding),
            // it remains eligible on the next launch.
            val beforeDismissRelaunch = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)
            beforeDismissRelaunch.checkWhatsNew()
            assertNotNull(beforeDismissRelaunch.whatsNewRelease.value)

            // User clicks Continue / presses Back
            beforeDismissRelaunch.closeWhatsNew()
            assertNull(beforeDismissRelaunch.whatsNewRelease.value)
            assertNull(beforeDismissRelaunch.whatsNew.value)

            val stored = prefs.data.first()
            assertEquals("1.3.2", stored[Updater.KEY_NOTES_SEEN])
            assertEquals(29, stored[Updater.KEY_NOTES_SEEN_CODE])
            assertEquals("1.3.2", stored[Updater.KEY_LAST_INSTALLED_VERSION])
            assertEquals(29, stored[Updater.KEY_LAST_INSTALLED_VERSION_CODE])

            // Subsequent launches must never re-display What's New for 1.3.2
            val afterDismissRelaunch = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)
            afterDismissRelaunch.checkWhatsNew()
            assertNull(afterDismissRelaunch.whatsNewRelease.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun legacyConfiguredOfflineInstallUpgradingTo132DisplaysWhatsNew() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs(scope, "legacy_offline_upgrade")
            // Existing user had an active provider configured but no `notes_seen` yet
            prefs.edit { it[Updater.KEY_ACTIVE_PROVIDER_ID] = 1L }

            val updater = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)
            updater.checkWhatsNew()

            assertNotNull(updater.whatsNewRelease.value)
            updater.closeWhatsNew()
            assertNull(updater.whatsNewRelease.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun downgradeNeverTriggersWhatsNew() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs(scope, "downgrade")
            prefs.edit {
                it[Updater.KEY_LAST_INSTALLED_VERSION] = "1.3.3"
                it[Updater.KEY_LAST_INSTALLED_VERSION_CODE] = 30
                it[Updater.KEY_NOTES_SEEN] = "1.3.3"
                it[Updater.KEY_NOTES_SEEN_CODE] = 30
            }

            val downgraded = newUpdater(prefs, currentVersion = "1.3.2", currentVersionCode = 29, packageWasUpdated = true)
            downgraded.checkWhatsNew()

            assertNull(downgraded.whatsNewRelease.value)
            assertNull(downgraded.whatsNew.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun evaluateWhatsNewActionCoversAllTransitions() {
        // Fresh install -> never show
        assertEquals(
            WhatsNewAction.FRESH_INSTALL,
            evaluateWhatsNewAction("1.3.2", 29, null, null, null, null, hasExistingProvider = false, packageWasUpdated = true),
        )
        // Upgrade from tracked 1.3.1 (28) -> 1.3.2 (29)
        assertEquals(
            WhatsNewAction.SHOW_UPGRADE,
            evaluateWhatsNewAction("1.3.2", 29, "1.3.1", 28, "1.3.1", 28, hasExistingProvider = true, packageWasUpdated = false),
        )
        // Upgrade from legacy 1.3.1 `notes_seen` only
        assertEquals(
            WhatsNewAction.SHOW_UPGRADE,
            evaluateWhatsNewAction("1.3.2", 29, null, null, "1.3.1", null, hasExistingProvider = true, packageWasUpdated = false),
        )
        // Already seen 1.3.2 (29)
        assertEquals(
            WhatsNewAction.ALREADY_SEEN,
            evaluateWhatsNewAction("1.3.2", 29, "1.3.2", 29, "1.3.2", 29, hasExistingProvider = true, packageWasUpdated = true),
        )
        // Downgrade 1.3.2 (29) -> 1.3.1 (28)
        assertEquals(
            WhatsNewAction.DOWNGRADE,
            evaluateWhatsNewAction("1.3.1", 28, "1.3.2", 29, "1.3.2", 29, hasExistingProvider = true, packageWasUpdated = true),
        )
        // Downgrade by versionCode even with same versionName
        assertEquals(
            WhatsNewAction.DOWNGRADE,
            evaluateWhatsNewAction("1.3.2", 29, "1.3.2", 30, "1.3.2", 30, hasExistingProvider = true, packageWasUpdated = true),
        )
    }

    @Test
    fun dialogGatingDefersDuringOnboardingAndNeverOverlapsOtherDialogs() {
        // Never interrupt onboarding or initial loading
        assertFalse(canShowWhatsNewDialog(Screen.Setup()))
        assertFalse(canShowWhatsNewDialog(Screen.Loading))
        assertFalse(canShowWhatsNewDialog(Screen.Settings()))
        assertFalse(canShowWhatsNewDialog(Screen.MultiWatch))

        // Allowed once onboarding finishes and user is on a main browsing screen
        assertTrue(canShowWhatsNewDialog(Screen.Home))
        assertTrue(canShowWhatsNewDialog(Screen.Live))
        assertTrue(canShowWhatsNewDialog(Screen.Vod))

        // Never overlaps subscription, Stremio, update, parental, pairing, or recording dialogs
        assertFalse(canShowWhatsNewDialog(Screen.Home, hasSubscriptionPrompt = true))
        assertFalse(canShowWhatsNewDialog(Screen.Home, hasStremioPrompt = true))
        assertFalse(canShowWhatsNewDialog(Screen.Home, hasUpdatePrompt = true))
        assertFalse(canShowWhatsNewDialog(Screen.Home, hasParentalPrompt = true))
        assertFalse(canShowWhatsNewDialog(Screen.Home, hasPairingPrompt = true))
        assertFalse(canShowWhatsNewDialog(Screen.Home, hasRecordingPrompt = true))
    }

    @Test
    fun releaseNotes132MatchExpectedStructureAndWording() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notes = ReleaseNotesCatalog.forVersion(context, "1.3.2")
        assertNotNull(notes)
        notes!!

        assertEquals("What's New in Matflix TV 1.3.2", notes.heading)
        assertEquals(
            "This update brings new features, improved live TV playback, smarter channel matching and a more reliable viewing experience.",
            notes.intro,
        )
        assertEquals(
            "Thank you for using Matflix TV. Enjoy a smarter, smoother entertainment experience!",
            notes.footer,
        )
        assertEquals(
            listOf(
                "Movies & Series",
                "Live TV & Catch-up",
                "Improved Channel Loading",
                "Improved Setup Experience",
                "Stremio Integration",
                "Stability & Performance",
            ),
            notes.sections.map { it.title },
        )
        assertEquals(
            listOf(
                "Watch movie and TV series trailers directly within Matflix TV.",
                "Next episode prompts towards the end of the current episode.",
                "Improved trailer playback and navigation.",
            ),
            notes.sections[0].items,
        )
        assertEquals(
            listOf(
                "Expanded catch-up availability within the UK Sky TV category.",
                "Improved regional BBC and ITV channel matching.",
            ),
            notes.sections[1].items,
        )
        assertEquals(
            listOf(
                "New loading indicators across homepage previews, TV Guide previews and fullscreen playback.",
                "Connection troubleshooting and VPN guidance during prolonged loading.",
            ),
            notes.sections[2].items,
        )
        assertEquals(
            listOf(
                "Popular channel selection now prioritises UK Sky TV channels.",
                "Improved favourite channel matching.",
                "Improved onboarding stability.",
            ),
            notes.sections[3].items,
        )
        assertEquals(
            listOf("Notifications when your linked Stremio session expires."),
            notes.sections[4].items,
        )
        assertEquals(
            listOf(
                "Improved background task management.",
                "Optimised resource usage on Fire TV and Android TV devices.",
                "General bug fixes, reliability improvements and interface refinements.",
            ),
            notes.sections[5].items,
        )
    }

    @Test
    fun markdownFallbackParsesFutureReleasesCleanly() {
        val parsed = parseReleaseNotesMarkdown(
            version = "1.3.3",
            heading = "What's New in Matflix TV 1.3.3",
            markdown = """
                Welcome to Matflix TV 1.3.3.

                ## Live TV & Catch-up
                - Faster EPG sync
                - Extra regional channels
            """.trimIndent(),
        )
        assertNotNull(parsed)
        assertEquals("1.3.3", parsed!!.version)
        assertEquals("Welcome to Matflix TV 1.3.3.", parsed.intro)
        assertEquals(1, parsed.sections.size)
        assertEquals("Live TV & Catch-up", parsed.sections[0].title)
        assertEquals(ReleaseNoteIcon.LIVE_TV, parsed.sections[0].icon)
        assertEquals(listOf("Faster EPG sync", "Extra regional channels"), parsed.sections[0].items)
    }

    @Test
    fun freshInstall140NeverDisplaysWhatsNewEvenWhenSideloadTimestampsDiffer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs(scope, "fresh_install_140")
            val updater = newUpdater(prefs, currentVersion = "1.4.0", currentVersionCode = 30, packageWasUpdated = true)

            updater.checkWhatsNew()

            assertNull(updater.whatsNewRelease.value)
            assertNull(updater.whatsNew.value)

            val stored = prefs.data.first()
            assertEquals("1.4.0", stored[Updater.KEY_LAST_INSTALLED_VERSION])
            assertEquals(30, stored[Updater.KEY_LAST_INSTALLED_VERSION_CODE])
            assertEquals("1.4.0", stored[Updater.KEY_NOTES_SEEN])
            assertEquals(30, stored[Updater.KEY_NOTES_SEEN_CODE])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun upgradeFrom132To140DisplaysWhatsNewOnceAndPersistsDismissal() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = newPrefs(scope, "upgrade_132_to_140")
            prefs.edit {
                it[Updater.KEY_LAST_INSTALLED_VERSION] = "1.3.2"
                it[Updater.KEY_LAST_INSTALLED_VERSION_CODE] = 29
                it[Updater.KEY_NOTES_SEEN] = "1.3.2"
                it[Updater.KEY_NOTES_SEEN_CODE] = 29
            }

            val updater = newUpdater(prefs, currentVersion = "1.4.0", currentVersionCode = 30, packageWasUpdated = true)
            updater.checkWhatsNew()

            val notes = updater.whatsNewRelease.value
            assertNotNull("Expected What's New dialog after upgrade from 1.3.2 (29) to 1.4.0 (30)", notes)
            assertEquals("1.4.0", notes!!.version)
            assertEquals("What's New in Matflix TV 1.4", notes.heading)
            assertEquals(6, notes.sections.size)

            updater.closeWhatsNew()
            assertNull(updater.whatsNewRelease.value)

            val stored = prefs.data.first()
            assertEquals("1.4.0", stored[Updater.KEY_NOTES_SEEN])
            assertEquals(30, stored[Updater.KEY_NOTES_SEEN_CODE])

            val relaunched = newUpdater(prefs, currentVersion = "1.4.0", currentVersionCode = 30, packageWasUpdated = true)
            relaunched.checkWhatsNew()
            assertNull(relaunched.whatsNewRelease.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun releaseNotes140MatchExpectedStructureAndWording() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notes = ReleaseNotesCatalog.forVersion(context, "1.4.0")
        assertNotNull(notes)
        notes!!

        assertEquals("What's New in Matflix TV 1.4", notes.heading)
        assertEquals(
            "Our biggest update yet, bringing faster performance, smarter Stremio integration and a more reliable entertainment experience.",
            notes.intro,
        )
        assertEquals(
            "Thank you for choosing Matflix TV. Enjoy a faster, smarter and smoother entertainment experience!",
            notes.footer,
        )
        assertEquals(
            listOf(
                "Faster Performance",
                "Movies & Series",
                "Live TV & Catch-up",
                "Smarter Stremio Integration",
                "Expanded Multi-Watch",
                "Improved User Experience",
            ),
            notes.sections.map { it.title },
        )
        assertEquals(
            listOf(
                "Faster playlist and TV Guide loading.",
                "Improved channel and EPG matching.",
                "Reduced memory usage and background processing.",
            ),
            notes.sections[0].items,
        )
        assertEquals(
            listOf(
                "Improved search and source selection.",
                "Improved episode navigation and playback controls.",
                "Ability to remove unwanted titles from Continue Watching.",
            ),
            notes.sections[1].items,
        )
        assertEquals(
            listOf(
                "Resume previously watched catch-up programmes.",
                "Improved TV Guide navigation and programme visibility.",
                "Enhanced playback and recording reliability.",
                "Ability to remove individual channels from viewing history.",
            ),
            notes.sections[2].items,
        )
        assertEquals(
            listOf(
                "Automatic account linking for eligible Matflix TV accounts.",
                "Automatic recovery of eligible expired sessions.",
                "Continued access through supported add-ons when sessions expire.",
                "Simplified login and automatic catalogue setup.",
            ),
            notes.sections[3].items,
        )
        assertEquals(
            listOf(
                "Watch movies and series alongside live TV.",
                "Improved subscription connection limit handling.",
                "Enhanced simultaneous playback stability.",
            ),
            notes.sections[4].items,
        )
        assertEquals(
            listOf(
                "Simplified onboarding.",
                "Improved application update notifications.",
                "Automatic duplicate playlist recovery.",
                "Improved Fire TV and Android TV stability.",
            ),
            notes.sections[5].items,
        )

        val allCopy = buildString {
            append(notes.heading).append(' ')
            append(notes.intro.orEmpty()).append(' ')
            notes.sections.forEach { s ->
                append(s.title).append(' ')
                s.items.forEach { append(it).append(' ') }
            }
            append(notes.footer.orEmpty())
        }.lowercase()
        assertFalse("1.4.0 What's New must not advertise TMDB filmography", "filmography" in allCopy)
        assertFalse("1.4.0 What's New must not advertise TMDB recommendations", "tmdb" in allCopy)
    }
}
