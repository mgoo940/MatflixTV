package com.matflixtv.app.data.source

import android.util.Log
import com.matflixtv.app.data.db.ProviderDao
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.ui.settings.StremioReconnectIdentityCheck
import com.matflixtv.app.ui.settings.evaluateStremioReconnectIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout

/**
 * Performs bounded, verified automatic reauthentication for an expired Stremio session that was
 * automatically linked to a Matflix TV Xtream playlist.
 *
 * Security & data-integrity guarantees:
 * - Never stores a second copy of the Stremio password; retrieves the Xtream password strictly on
 *   demand from Room's encrypted [ProviderEntity.password] storage.
 * - Verifies that the associated playlist still exists and its credential digest matches the digest
 *   recorded at link time; if the playlist credentials changed, invalidates the automatic association
 *   and refuses to send newly entered credentials to Stremio.
 * - Verifies that the newly authenticated Stremio account identity matches the previously linked
 *   identity before replacing the expired token in place.
 * - Updates only the existing Stremio provider row (`password` and `username`), preserving its
 *   provider ID, add-ons, catalogue selections, favourites, Continue Watching, watch history, cached
 *   artwork, and encrypted manifest cache.
 * - Never logs passwords, auth keys, generated email credentials, or manifest URLs.
 */
class MatflixStremioAutoRecovery(
    private val providerDao: ProviderDao,
    private val stremioAuth: StremioAuth,
    private val sessionManager: StremioSessionManager,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    suspend fun recover(
        stremioProviderId: Long,
        expiredAuthKey: String,
        expectedGeneration: Long,
        meta: StremioAccountMeta,
    ): StremioAutoRecoveryResult {
        if (!meta.autoLinked || !meta.autoReconnectEnabled) {
            return StremioAutoRecoveryResult.Failed("disabled")
        }
        val playlistId = meta.associatedPlaylistId
            ?: return StremioAutoRecoveryResult.Failed("missing_playlist")
        val recordedCredDigest = meta.associatedPlaylistCredentialDigest?.takeIf { it.isNotBlank() }
            ?: return StremioAutoRecoveryResult.Failed("missing_credential_digest")

        val stremioProvider = providerDao.get(stremioProviderId)
            ?.takeIf { it.type == ProviderType.STREMIO && addonUrls(it.password.orEmpty()) == null }
            ?: return StremioAutoRecoveryResult.Failed("missing_stremio_provider")

        val playlist = providerDao.get(playlistId)
            ?.takeIf { it.type == ProviderType.XTREAM }
        if (playlist == null) {
            sessionManager.invalidateAutoAssociationForPlaylist(playlistId)
            return StremioAutoRecoveryResult.Failed("playlist_removed")
        }

        val currentCredDigest = StremioSessionManager.playlistCredentialDigest(
            serverUrl = playlist.url,
            username = playlist.username,
            password = playlist.password,
        )
        if (currentCredDigest == null || currentCredDigest != recordedCredDigest) {
            // Associated Matflix TV playlist credentials changed: suspend automatic association
            // and never send newly entered credentials to Stremio without explicit re-confirmation.
            sessionManager.invalidateAutoAssociationForPlaylist(playlistId)
            return StremioAutoRecoveryResult.Failed("playlist_credentials_changed")
        }

        val stremioEmail = MatflixConfig.buildStremioEmail(playlist.username)
            ?: return StremioAutoRecoveryResult.Failed("invalid_username")
        val password = playlist.password?.takeIf { it.isNotEmpty() }
            ?: return StremioAutoRecoveryResult.Failed("missing_password")

        val expectedIdentity = meta.verifiedIdentity?.trim()?.takeIf { it.isNotEmpty() }
            ?: stremioProvider.username?.trim()?.takeIf { it.isNotEmpty() }
            ?: return StremioAutoRecoveryResult.Failed("missing_linked_identity")

        if (!stremioEmail.equals(expectedIdentity, ignoreCase = true)) {
            sessionManager.invalidateAutoAssociationForPlaylist(playlistId)
            return StremioAutoRecoveryResult.Failed("email_identity_mismatch")
        }

        return try {
            val (newKey, verifiedIdentity, refreshedAddons) = withTimeout(timeoutMs) {
                val key = stremioAuth.withPassword(stremioEmail, password)
                val resolvedIdentity = stremioAuth.userIdentity(key)?.trim()?.takeIf { it.isNotEmpty() }
                if (evaluateStremioReconnectIdentity(expectedIdentity, resolvedIdentity) != StremioReconnectIdentityCheck.MATCHED) {
                    throw IdentityVerificationFailedException()
                }
                // Refresh add-ons if available, but preserve existing encrypted manifest cache if add-on fetch transiently fails.
                val addons = runCatching { stremioAuth.addons(key) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                Triple(key, resolvedIdentity!!, addons)
            }

            if (sessionManager.isStaleSession(stremioProviderId, expiredAuthKey, expectedGeneration)) {
                return StremioAutoRecoveryResult.Failed("superseded")
            }

            val latestProvider = providerDao.get(stremioProviderId)
                ?.takeIf { it.type == ProviderType.STREMIO && addonUrls(it.password.orEmpty()) == null }
                ?: return StremioAutoRecoveryResult.Failed("provider_removed_during_recovery")

            // Update the expired token strictly in place — preserving provider ID, catalogue selections,
            // favourites, Continue Watching, watch history, cached artwork, and manifest cache.
            providerDao.update(
                latestProvider.copy(
                    username = verifiedIdentity,
                    password = newKey,
                ),
            )
            StremioAutoRecoveryResult.Recovered(
                newAuthKey = newKey,
                verifiedIdentity = verifiedIdentity,
                addons = refreshedAddons,
            )
        } catch (ce: CancellationException) {
            if (ce is kotlinx.coroutines.TimeoutCancellationException) {
                runCatching { Log.w(TAG, "Automatic Stremio recovery timed out for provider=$stremioProviderId") }
                StremioAutoRecoveryResult.Failed("timeout")
            } else {
                throw ce
            }
        } catch (_: IdentityVerificationFailedException) {
            runCatching { Log.w(TAG, "Automatic Stremio recovery rejected mismatched/unverified account identity for provider=$stremioProviderId") }
            StremioAutoRecoveryResult.Failed("identity_mismatch")
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Automatic Stremio recovery failed for provider=$stremioProviderId (${t.javaClass.simpleName})") }
            StremioAutoRecoveryResult.Failed(t.javaClass.simpleName)
        }
    }

    private class IdentityVerificationFailedException : Exception("Stremio account identity verification failed")

    companion object {
        private const val TAG = "StremioAutoRecovery"
        const val DEFAULT_TIMEOUT_MS = 15_000L
    }
}
