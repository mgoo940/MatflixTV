package com.matflixtv.app.data.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StremioSessionManagerTest {

    @Test
    fun detectsOnlyExplicitStremioCode1SessionErrors() {
        // Explicit expired/invalid session errors -> true
        assertTrue(isStremioSessionExpiredError(StremioException(1, "Session does not exist")))
        assertTrue(isStremioSessionExpiredError(StremioException(1, "User does not exist")))
        assertTrue(isStremioSessionExpiredError(StremioException(1, "Invalid session token")))
        assertTrue(isStremioSessionExpiredError(StremioException(1, "Session expired")))
        assertTrue(isStremioSessionExpiredError(RuntimeException("wrapped", StremioException(1, "Invalid authKey"))))

        // Generic code 1, wrong password (code 3), HTTP/network/add-on errors -> false
        assertFalse(isStremioSessionExpiredError(StremioException(1, "Temporary database timeout")))
        assertFalse(isStremioSessionExpiredError(StremioException(1, "")))
        assertFalse(isStremioSessionExpiredError(StremioException(3, "Wrong password")))
        assertFalse(isStremioSessionExpiredError(StremioException(500, "HTTP 500 api.strem.io")))
        assertFalse(isStremioSessionExpiredError(StremioException(401, "HTTP 401 addon.example.com")))
        assertFalse(isStremioSessionExpiredError(IOException("timeout")))
        assertFalse(isStremioSessionExpiredError(null))
    }

    @Test
    fun invalidatesTokenSuppressesRepeatedBackgroundPromptsAndResetsOnReconnectOrRemoval() {
        val manager = StremioSessionManager()
        val secretKey = "raw_stremio_auth_key_value_123456"

        // Non-session error is ignored
        assertFalse(manager.reportError(7L, "Stremio", secretKey, StremioException(503, "HTTP 503"), userInitiated = false))
        assertFalse(manager.isInvalidated(7L, secretKey))
        assertNull(manager.prompt.value)
        assertEquals(0, manager.invalidatedCount())

        // Add-on-only "addons:" URL records are never marked session-invalidated
        assertFalse(manager.reportError(8L, "Stremio Add-ons", "addons:https://v3-cinemeta.strem.io/manifest.json", StremioException(1, "Session does not exist"), userInitiated = true))
        assertEquals(0, manager.invalidatedCount())

        // Background detection marks invalidated and queues non-urgent prompt
        assertTrue(manager.reportError(7L, "Stremio", secretKey, StremioException(1, "Session does not exist"), userInitiated = false))
        assertTrue(manager.isInvalidated(7L, secretKey))
        assertEquals(1, manager.invalidatedCount())
        val bgPrompt = manager.prompt.value
        assertNotNull(bgPrompt)
        assertEquals(7L, bgPrompt!!.providerId)
        assertFalse(bgPrompt.urgent)

        // Dismiss ("Later") suppresses repeated background popups for the same expired token
        manager.dismissPrompt(7L)
        assertNull(manager.prompt.value)
        assertTrue(manager.isInvalidated(7L, secretKey))
        manager.reportError(7L, "Stremio", secretKey, StremioException(1, "Session does not exist"), userInitiated = false)
        assertNull("Dismissed token must not re-pop from background work", manager.prompt.value)

        // Explicit user action against the same expired account shows urgent prompt immediately
        manager.notifyAlreadyInvalidated(7L, "Stremio", secretKey, userInitiated = true)
        assertTrue(manager.prompt.value?.urgent == true)

        // Token digest never stores raw secret
        val digest = StremioSessionManager.tokenDigest(secretKey)
        assertFalse(digest.contains(secretKey))
        assertEquals(64, digest.length)

        // Reconnect clears invalidation & prompt state
        manager.onReconnected(7L)
        assertFalse(manager.isInvalidated(7L, secretKey))
        assertNull(manager.prompt.value)
        assertEquals(0, manager.invalidatedCount())

        // Provider removal also clears state cleanly
        manager.reportError(9L, "Stremio 2", "another_key_987", StremioException(1, "User does not exist"), userInitiated = true)
        assertEquals(1, manager.invalidatedCount())
        manager.onProviderRemoved(9L)
        assertEquals(0, manager.invalidatedCount())
        assertNull(manager.prompt.value)
    }
}
