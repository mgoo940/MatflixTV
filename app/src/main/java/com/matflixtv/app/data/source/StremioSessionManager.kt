package com.matflixtv.app.data.source

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.Locale

/** UI prompt emitted when a connected Stremio account session has explicitly expired. */
data class StremioSessionPrompt(
    val providerId: Long,
    val providerName: String,
    /** True when triggered by explicit user Stremio playback/action (show immediately); false when queued from background work. */
    val urgent: Boolean,
)

/**
 * Tracks Stremio authentication session invalidation across playback, search, catalogue sync, and artwork discovery.
 *
 * - Only reacts to explicit Stremio invalid-session errors ([isStremioSessionExpiredError]).
 * - Stops repeated background retries against a known-invalid token until the account is reconnected or removed.
 * - Never stores or logs raw Stremio auth keys (uses SHA-256 token digests only).
 * - Never triggers periodic auth polling.
 */
class StremioSessionManager {
    private val lock = Any()
    /** providerId -> SHA-256 hex digest of the invalidated authKey. */
    private val invalidatedTokens = HashMap<Long, String>()
    /** providerId -> SHA-256 hex digest for which the user already dismissed the prompt ("Later"). */
    private val dismissedTokens = HashMap<Long, String>()

    private val _prompt = MutableStateFlow<StremioSessionPrompt?>(null)
    val prompt: StateFlow<StremioSessionPrompt?> = _prompt.asStateFlow()

    /** True if [providerId]'s current [authKey] has already been confirmed expired by Stremio. */
    fun isInvalidated(providerId: Long, authKey: String): Boolean {
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        val digest = tokenDigest(authKey)
        return synchronized(lock) { invalidatedTokens[providerId] == digest }
    }

    /**
     * Inspects [error] from a Stremio API call for [providerId].
     * Returns `true` if the error is an explicit invalid-session error and was handled (invalidated + prompt state updated).
     * Non-session errors (network, HTTP 5xx, add-on/torrent failures, generic code 1) return `false` untouched.
     */
    fun reportError(
        providerId: Long,
        providerName: String,
        authKey: String,
        error: Throwable,
        userInitiated: Boolean,
    ): Boolean {
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        if (!isStremioSessionExpiredError(error)) return false
        markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated)
        return true
    }

    /**
     * Called when an explicit user action hits an already-invalidated Stremio account so the user gets
     * the reconnect dialog immediately without making another doomed network request.
     */
    fun notifyAlreadyInvalidated(
        providerId: Long,
        providerName: String,
        authKey: String,
        userInitiated: Boolean,
    ) {
        if (authKey.isBlank() || addonUrls(authKey) != null) return
        markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated)
    }

    private fun markInvalidatedAndPrompt(
        providerId: Long,
        providerName: String,
        authKey: String,
        userInitiated: Boolean,
    ) {
        val digest = tokenDigest(authKey)
        var shouldEmitPrompt = false
        var wasAlreadyInvalid = false
        synchronized(lock) {
            wasAlreadyInvalid = invalidatedTokens[providerId] == digest
            invalidatedTokens[providerId] = digest
            val alreadyDismissed = dismissedTokens[providerId] == digest
            if (userInitiated) {
                shouldEmitPrompt = true
            } else if (!alreadyDismissed && _prompt.value?.providerId != providerId) {
                shouldEmitPrompt = true
            }
        }
        if (!wasAlreadyInvalid) {
            Log.w(TAG, "Stremio session invalidated for provider=$providerId (userInitiated=$userInitiated)")
        }
        if (shouldEmitPrompt) {
            val cur = _prompt.value
            val urgent = userInitiated || (cur?.providerId == providerId && cur.urgent)
            _prompt.value = StremioSessionPrompt(
                providerId = providerId,
                providerName = providerName.ifBlank { "Stremio" },
                urgent = urgent,
            )
        }
    }

    /** User pressed "Later" or Back on the expired-session dialog: suppress repeated background popups for this token. */
    fun dismissPrompt(providerId: Long) {
        synchronized(lock) {
            invalidatedTokens[providerId]?.let { dismissedTokens[providerId] = it }
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
    }

    /** User chose "Reconnect account": hide the dialog while the reconnect flow is open (does not mark token valid yet). */
    fun acknowledgeForReconnect(providerId: Long) {
        synchronized(lock) {
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
    }

    /** Clears invalidation and prompt state after a Stremio account has been successfully reconnected. */
    fun onReconnected(providerId: Long) {
        synchronized(lock) {
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
        Log.i(TAG, "Stremio session restored for provider=$providerId")
    }

    /** Clears tracking state when a Stremio provider is removed or disabled. */
    fun onProviderRemoved(providerId: Long) {
        synchronized(lock) {
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
    }

    /** Snapshot count of currently invalidated Stremio accounts for redacted diagnostics. */
    fun invalidatedCount(): Int = synchronized(lock) { invalidatedTokens.size }

    companion object {
        private const val TAG = "StremioSession"

        internal fun tokenDigest(authKey: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(authKey.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        }
    }
}
