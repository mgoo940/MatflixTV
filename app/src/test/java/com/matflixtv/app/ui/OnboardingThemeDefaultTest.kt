package com.matflixtv.app.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.matflixtv.app.data.catalogue.PopularCountry
import com.matflixtv.app.data.db.CountryCount
import com.matflixtv.app.data.repo.SyncResult
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.settings.ThemeId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OnboardingThemeDefaultTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun freshInstallationDefaultsToCelestialGlass() = runBlocking {
        assertEquals(ThemeId.CELESTIAL_GLASS, AppSettings().theme)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = PreferenceDataStoreFactory.create(scope = scope) {
                File(tmp.root, "fresh_settings.preferences_pb")
            }
            val repo = SettingsRepository(prefs)
            assertEquals(ThemeId.CELESTIAL_GLASS, repo.settings.first().theme)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun existingUserThemePreferenceIsPreservedUnchanged() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prefs = PreferenceDataStoreFactory.create(scope = scope) {
                File(tmp.root, "existing_user_theme.preferences_pb")
            }
            val repo = SettingsRepository(prefs)
            repo.update { it.withTheme(ThemeId.LIQUID_GLASS) }

            // Re-reading from a fresh repository instance simulates an app upgrade/restart
            val reopened = SettingsRepository(prefs)
            assertEquals(ThemeId.LIQUID_GLASS, reopened.settings.first().theme)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun onboardingSkipsThemeSelectionAndFlowsDirectlyThroughSetup() {
        val syncResult = SyncResult(categories = 10, channels = 200, movies = 50, series = 20, newlyHidden = 0)
        val countries = listOf(CountryCount(country = "UK", channels = 100, hidden = false))
        val popular = listOf(PopularCountry(country = "UK", picks = emptyList()))

        // Welcome -> Form -> Loading -> Countries -> Favourites -> Stremio -> Done (no theme step anywhere)
        assertEquals(
            OnboardingStage.WELCOME,
            resolveOnboardingStage(firstRun = true, page = SetupPage.WELCOME, state = FormState()),
        )
        assertEquals(
            OnboardingStage.FORM,
            resolveOnboardingStage(firstRun = true, page = SetupPage.FORM, state = FormState()),
        )
        assertEquals(
            OnboardingStage.LOADING,
            resolveOnboardingStage(firstRun = true, page = SetupPage.FORM, state = FormState(busy = true)),
        )
        assertEquals(
            OnboardingStage.COUNTRIES,
            resolveOnboardingStage(firstRun = true, page = SetupPage.FORM, state = FormState(countries = countries)),
        )
        assertEquals(
            OnboardingStage.FAVOURITES,
            resolveOnboardingStage(firstRun = true, page = SetupPage.FORM, state = FormState(popular = popular, job = FormJob.ADD)),
        )
        assertEquals(
            OnboardingStage.STREMIO,
            resolveOnboardingStage(firstRun = true, page = SetupPage.FORM, state = FormState(stremioOffer = true, job = FormJob.ADD)),
        )
        assertEquals(
            OnboardingStage.DONE,
            resolveOnboardingStage(firstRun = true, page = SetupPage.FORM, state = FormState(result = syncResult, job = FormJob.ADD)),
        )

        // All themes remain available in Settings -> Appearance
        assertTrue(ThemeId.entries.contains(ThemeId.CELESTIAL_GLASS))
        assertEquals(9, ThemeId.entries.size)
    }
}
