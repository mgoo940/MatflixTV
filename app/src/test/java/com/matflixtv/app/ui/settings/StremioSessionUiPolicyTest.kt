package com.matflixtv.app.ui.settings

import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.source.StremioSessionPrompt
import com.matflixtv.app.ui.Screen
import com.matflixtv.app.ui.vod.VodItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StremioSessionUiPolicyTest {

    @Test
    fun reconnectIdentityCheckRequiresVerifiedIdentityAndHandlesLegacyExplicitly() {
        // Same verified identity (case-insensitive, trimmed) -> MATCHED
        assertEquals(
            StremioReconnectIdentityCheck.MATCHED,
            evaluateStremioReconnectIdentity("user@example.com", " USER@EXAMPLE.COM "),
        )
        // Legacy account without stored identity + verified new identity -> explicit CONFIRM_LEGACY prompt
        assertEquals(
            StremioReconnectIdentityCheck.CONFIRM_LEGACY,
            evaluateStremioReconnectIdentity(null, "user@example.com"),
        )
        assertEquals(
            StremioReconnectIdentityCheck.CONFIRM_LEGACY,
            evaluateStremioReconnectIdentity("   ", "user@example.com"),
        )
        // Missing/blank new identity -> UNVERIFIED (never silently assumes match)
        assertEquals(
            StremioReconnectIdentityCheck.UNVERIFIED,
            evaluateStremioReconnectIdentity("user@example.com", null),
        )
        assertEquals(
            StremioReconnectIdentityCheck.UNVERIFIED,
            evaluateStremioReconnectIdentity("user@example.com", "  "),
        )
        assertEquals(
            StremioReconnectIdentityCheck.UNVERIFIED,
            evaluateStremioReconnectIdentity(null, null),
        )
        // Different verified Stremio account -> MISMATCH (blocked to protect favourites/watch history)
        assertEquals(
            StremioReconnectIdentityCheck.MISMATCH,
            evaluateStremioReconnectIdentity("alice@example.com", "bob@example.com"),
        )
    }

    @Test
    fun sessionPromptPolicyRespectsUrgentVsBackgroundScreens() {
        val urgent = StremioSessionPrompt(providerId = 5L, providerName = "Stremio", urgent = true)
        val background = StremioSessionPrompt(providerId = 5L, providerName = "Stremio", urgent = false)
        val detail = Screen.Detail(VodItem(1L, Kind.MOVIE, "tt1", "Film", null, 2024, null, null, null, 5L))

        assertFalse(shouldShowStremioSessionPrompt(null, Screen.Home))

        // Urgent (user-initiated) prompts show everywhere including Player / Detail
        assertTrue(shouldShowStremioSessionPrompt(urgent, Screen.Player("Film", live = false)))
        assertTrue(shouldShowStremioSessionPrompt(urgent, detail))
        assertTrue(shouldShowStremioSessionPrompt(urgent, Screen.Home))

        // Background prompts show on browsing screens, never over active fullscreen playback, MultiWatch, or Settings
        assertTrue(shouldShowStremioSessionPrompt(background, Screen.Home))
        assertTrue(shouldShowStremioSessionPrompt(background, Screen.Live))
        assertTrue(shouldShowStremioSessionPrompt(background, Screen.Vod))
        assertTrue(shouldShowStremioSessionPrompt(background, Screen.Search))
        assertTrue(shouldShowStremioSessionPrompt(background, detail))

        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Player("BBC One", live = true)))
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.MultiWatch))
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Settings()))
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Setup()))
        assertFalse(shouldShowStremioSessionPrompt(background, Screen.Loading))
    }
}
