package com.matflixtv.app.data.source

import android.util.Log
import com.matflixtv.app.data.db.ProviderDao
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.security.Secrets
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
 * - Verifies that the associated playlist still exists and its Keystore-backed HMAC credential
 *   fingerprint matches the fingerprint recorded at link time; if the playlist credentials changed,
 *   invalidates the automatic association and refuses to send newly entered credentials to Stremio.
 * - Revalidates playlist existence, credential HMAC, account identity, consent, auto-reconnect
 *   state, session generation, and active stored token immediately before committing the recovered
 *   token so in-flight recoveries can never overwrite a replaced or invalidated account.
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
        if (stremioProvider.password != expiredAuthKey) {
            return StremioAutoRecoveryResult.Failed("token_already_replaced")
        }

        val playlist = providerDao.get(playlistId)
            ?.takeIf { it.type == ProviderType.XTREAM }
        if (playlist == null) {
            sessionManager.invalidateAutoAssociationForPlaylist(playlistId)
            return StremioAutoRecoveryResult.Failed("playlist_removed")
        }

        if (!StremioSessionManager.verifyPlaylistCredentialDigest(
                recordedDigest = recordedCredDigest,
                serverUrl = playlist.url,
                username = playlist.username,
                password = playlist.password,
            )
        ) {
            // Associated Matflix TV playlist credentials changed: suspend automatic association
            // and never send newly entered credentials to Stremio without explicit re-confirmation.
            sessionManager.invalidateAutoAssociationForPlaylist(playlistId)
            return StremioAutoRecoveryResult.Failed("playlist_credentials_changed")
        }
        val upgradedDigest = if (!Secrets.isKeyedHmacDigest(recordedCredDigest)) {
            StremioSessionManager.playlistCredentialDigest(playlist.url, playlist.username, playlist.password)
        } else {
            null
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

            StremioAutoRecoveryResult.Recovered(
                newAuthKey = newKey,
                verifiedIdentity = verifiedIdentity,
                addons = refreshedAddons,
                upgradedCredentialDigest = upgradedDigest,
                commitProvider = {
                    // Full pre-commit revalidation immediately before mutating Room so an in-flight
                    // recovery can never overwrite a replaced account or complete after association
                    // invalidation, credential edits, consent revocation, or provider removal.
                    if (sessionManager.isStaleSession(stremioProviderId, expiredAuthKey, expectedGeneration)) {
                        false
                    } else {
                        val currentMeta = sessionManager.accountMeta(stremioProviderId)
                        val metaValid = currentMeta != null &&
                            currentMeta.autoLinked &&
                            currentMeta.autoReconnectEnabled &&
                            currentMeta.associatedPlaylistId == playlistId &&
                            currentMeta.associatedPlaylistCredentialDigest != null &&
                            Secrets.constantTimeEquals(currentMeta.associatedPlaylistCredentialDigest, recordedCredDigest)

                        val latestPlaylist = if (metaValid) {
                            providerDao.get(playlistId)?.takeIf { it.type == ProviderType.XTREAM }
                        } else {
                            null
                        }
                        val playlistValid = latestPlaylist != null &&
                            StremioSessionManager.verifyPlaylistCredentialDigest(
                                recordedDigest = recordedCredDigest,
                                serverUrl = latestPlaylist.url,
                                username = latestPlaylist.username,
                                password = latestPlaylist.password,
                            ) &&
                            MatflixConfig.buildStremioEmail(latestPlaylist.username)
                                ?.equals(verifiedIdentity, ignoreCase = true) == true

                        val latestProvider = if (playlistValid) {
                            providerDao.get(stremioProviderId)
                                ?.takeIf { it.type == ProviderType.STREMIO && addonUrls(it.password.orEmpty()) == null }
                        } else {
                            null
                        }
                        val providerValid = latestProvider != null &&
                            latestProvider.password == expiredAuthKey &&
                            evaluateStremioReconnectIdentity(latestProvider.username, verifiedIdentity) ==
                            StremioReconnectIdentityCheck.MATCHED

                        if (providerValid) {
                            // Update the expired token strictly in place — preserving provider ID,
                            // catalogue selections (skipLibraries), favourites, Continue Watching,
                            // watch history, cached artwork, and manifest cache.
                            providerDao.update(
                                latestProvider!!.copy(
                                    username = verifiedIdentity,
                                    password = newKey,
                                ),
                            )
                            true
                        } else {
                            false
                        }
                    }
                },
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
