package com.matflixtv.app.data.source

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.security.Secrets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Snapshot of a Stremio provider's active session at the moment an authenticated network call begins.
 * Passed back on completion so delayed responses from before a reconnect, account replacement, or
 * provider removal cannot overwrite newer session state.
 */
data class StremioSessionHandle(
    val providerId: Long,
    val tokenDigest: String?,
    val generation: Long,
)

/** UI prompt emitted when a connected Stremio account session has explicitly expired. */
data class StremioSessionPrompt(
    val providerId: Long,
    val providerName: String,
    /** True when triggered by explicit user Stremio playback/action (show immediately); false when queued from background work. */
    val urgent: Boolean,
    /** True when direct add-on fallback is actively keeping previously authorised add-ons working. */
    val fallbackActive: Boolean = false,
)

/** How a Stremio account was linked, when known. */
@Serializable
enum class StremioAuthMethod {
    QR_CODE,
    EMAIL_PASSWORD,
    MATFLIX_AUTO,
    DIRECT_ADDONS,
    UNKNOWN,
}

/** High-level Stremio connection state for the Settings information panel. */
enum class StremioConnectionStatus {
    CONNECTED,
    RECONNECTING,
    SESSION_EXPIRED,
    FALLBACK_ACTIVE,
    CONNECTION_UNAVAILABLE,
    NOT_CONNECTED,
}

/** Manual test result for an individual installed Stremio add-on. */
@Serializable
enum class StremioAddonHealth {
    UNTESTED,
    AVAILABLE,
    TIMEOUT,
    UNAVAILABLE,
}

/** Classification of the most recent Stremio authentication error for redacted diagnostics. */
@Serializable
enum class StremioAuthErrorClass {
    NONE,
    CONFIRMED_SESSION_EXPIRED,
    UNCONFIRMED_SESSION_ERROR,
    TRANSIENT_SERVER_OR_NETWORK,
    ADDON_ERROR,
}

/** Outcome of [StremioSessionManager.confirmAndReportError]. */
enum class StremioAuthConfirmOutcome {
    CONFIRMED_EXPIRED,
    AUTO_RECONNECTED,
    RECOVERED_VALID,
    TRANSIENT_UNAVAILABLE,
    IGNORED_STALE_TOKEN,
    NOT_AUTH_ERROR,
}

/**
 * Credential-free association linking an automatically authenticated Stremio account back to its
 * Matflix TV Xtream playlist. Never stores a second copy of the password — only a device-bound
 * Keystore-backed HMAC-SHA256 fingerprint of the playlist credentials so credential edits invalidate
 * automatic reconnection safely.
 */
data class StremioAutoAssociation(
    val playlistProviderId: Long,
    val playlistCredentialDigest: String,
    val verifiedIdentity: String,
    val autoReconnectEnabled: Boolean = true,
)

/** Outcome returned by an automatic expired-session reauthentication delegate. */
sealed interface StremioAutoRecoveryResult {
    data class Recovered(
        val newAuthKey: String,
        val verifiedIdentity: String,
        val addons: List<StremioAddon>? = null,
        val upgradedCredentialDigest: String? = null,
        /**
         * Persists the recovered token to Room after final pre-commit revalidation. Invoked by
         * [StremioSessionManager] only if in-memory session invariants still hold; returning `false`
         * aborts recovery cleanly without mutating session state.
         */
        val commitProvider: (suspend () -> Boolean) = { true },
    ) : StremioAutoRecoveryResult

    data class Failed(val reason: String) : StremioAutoRecoveryResult
}

/** Credential-free summary of an installed Stremio add-on (never contains raw manifest URLs or secrets). */
@Serializable
data class StremioAddonSummary(
    val id: String,
    val name: String,
    val types: List<String> = emptyList(),
    val hasCatalog: Boolean = false,
    val hasMeta: Boolean = false,
    val hasStream: Boolean = false,
    /** SHA-256 digest of the manifest URL so manual per-add-on testing can resolve its encrypted URL safely. */
    val urlDigest: String = "",
    val health: StremioAddonHealth = StremioAddonHealth.UNTESTED,
    val lastTestedAtMs: Long? = null,
)

/** Persistent credential-free connection metadata for a Stremio provider. */
@Serializable
data class StremioAccountMeta(
    val providerId: Long,
    val email: String? = null,
    val authMethod: StremioAuthMethod = StremioAuthMethod.UNKNOWN,
    val linkedAtMs: Long? = null,
    val lastAuthSuccessMs: Long? = null,
    val lastCatalogRefreshMs: Long? = null,
    val addons: List<StremioAddonSummary> = emptyList(),
    val fallbackActive: Boolean = false,
    val temporarilyUnavailable: Boolean = false,
    val lastErrorClass: StremioAuthErrorClass = StremioAuthErrorClass.NONE,
    val lastErrorOperation: String? = null,
    val lastErrorConfirmed: Boolean = false,
    val lastErrorAtMs: Long? = null,
    /** SHA-256 digest of the active authKey so stale errors from a replaced key are safely ignored. */
    val activeTokenDigest: String? = null,
    /** SHA-256 digest of the confirmed-invalid authKey so invalidation state survives restarts until reconnected. */
    val invalidatedTokenDigest: String? = null,
    /** Associated Matflix TV Xtream playlist ID when this Stremio account was automatically linked. */
    val associatedPlaylistId: Long? = null,
    /** One-way SHA-256 digest of the associated playlist's server + username + password at link time. */
    val associatedPlaylistCredentialDigest: String? = null,
    /** Verified Stremio account identity recorded at automatic link time for reconnection verification. */
    val verifiedIdentity: String? = null,
    /** True only when this Stremio account was automatically linked from a Matflix TV playlist with user consent. */
    val autoLinked: Boolean = false,
    /** User preference permitting automatic expired-session reconnection for this automatically linked account. */
    val autoReconnectEnabled: Boolean = false,
)

@Serializable
private data class StremioAccountMetaStore(
    val accounts: Map<String, StremioAccountMeta> = emptyMap(),
)

/**
 * Tracks Stremio authentication session state, bounded single-request invalid-session confirmation,
 * encrypted direct add-on manifest caching for fallback mode, and redacted diagnostics.
 *
 * Security & reliability guarantees:
 * - Never stores or logs Stremio passwords, raw authKeys, or private add-on manifest URLs in plaintext.
 * - Cached add-on manifest URLs are encrypted at rest via [Secrets.encrypt].
 * - Requires confirmation via one bounded authenticated check before invalidating a session.
 * - Deduplicates concurrent confirmation checks per `(providerId, tokenDigest)`.
 * - Protects active sessions from delayed responses belonging to superseded tokens, older generations,
 *   or removed providers.
 * - Serialises DataStore writes so older async updates can never overwrite newer session metadata.
 * - Never invalidates on network timeouts, HTTP 5xx responses, add-on errors, or empty streams.
 * - Never runs periodic background polling or keep-alive loops.
 */
class StremioSessionManager(
    private val prefs: DataStore<Preferences>? = null,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
    private val now: () -> Long = System::currentTimeMillis,
    private val encrypt: (String) -> String? = Secrets::encrypt,
    private val decrypt: (String) -> String? = Secrets::decrypt,
) {
    private val lock = Any()
    private val persistMutex = Mutex()
    /** providerId -> SHA-256 hex digest of the invalidated authKey. */
    private val invalidatedTokens = HashMap<Long, String>()
    /** providerId -> SHA-256 hex digest for which the user already dismissed the prompt ("Later"). */
    private val dismissedTokens = HashMap<Long, String>()
    /** providerId -> active token digest recorded on link/reconnect/auth success. */
    private val activeTokens = HashMap<Long, String>()
    /** providerId -> monotonic session generation bumped on link, reconnect, replacement, or removal. */
    private val sessionGenerations = HashMap<Long, Long>()
    /** providerIds removed or cleared; suppresses late async writes until explicitly re-linked. */
    private val removedProviders = HashSet<Long>()
    /** providerId -> decrypted cached manifest URLs (in-memory mirror of encrypted DataStore entry). */
    private val cachedAddonUrls = HashMap<Long, List<String>>()
    /** providerId -> credential-free persistent metadata. */
    private val accounts = HashMap<Long, StremioAccountMeta>()
    /** providerId -> SHA-256 hex digest of an expired token for which automatic recovery was already attempted once. */
    private val autoRecoveryAttemptedTokens = HashMap<Long, String>()
    /** Deduplicates concurrent invalid-session confirmation (and any follow-up automatic recovery) per "providerId:tokenDigest:generation". */
    private val inFlightConfirmations = ConcurrentHashMap<String, CompletableDeferred<StremioAuthConfirmOutcome>>()
    /** Listeners notified whenever a Stremio session or authoritative add-on list changes. */
    private val sessionChangeListeners = CopyOnWriteArrayList<(Long) -> Unit>()

    @Volatile private var loadedFromPrefs = false
    @Volatile private var autoReconnectHandler: (suspend (providerId: Long, expiredAuthKey: String, expectedGeneration: Long, meta: StremioAccountMeta) -> StremioAutoRecoveryResult)? = null

    private val _prompt = MutableStateFlow<StremioSessionPrompt?>(null)
    val prompt: StateFlow<StremioSessionPrompt?> = _prompt.asStateFlow()

    private val _metaByProvider = MutableStateFlow<Map<Long, StremioAccountMeta>>(emptyMap())
    val metaByProvider: StateFlow<Map<Long, StremioAccountMeta>> = _metaByProvider.asStateFlow()

    private val _reconnectingProviders = MutableStateFlow<Set<Long>>(emptySet())
    /** Stremio provider IDs currently undergoing silent automatic expired-session recovery. */
    val reconnectingProviders: StateFlow<Set<Long>> = _reconnectingProviders.asStateFlow()

    private val _sessionRevision = MutableStateFlow(0L)
    /** Monotonically incremented whenever a Stremio session or authoritative add-on list changes. */
    val sessionRevision: StateFlow<Long> = _sessionRevision.asStateFlow()

    /** Configures the delegate invoked once per confirmed-expired session for eligible auto-linked accounts. */
    fun setAutoReconnectHandler(
        handler: (suspend (providerId: Long, expiredAuthKey: String, expectedGeneration: Long, meta: StremioAccountMeta) -> StremioAutoRecoveryResult)?,
    ) {
        autoReconnectHandler = handler
    }

    /** Registers a callback invoked when a provider's session is linked/reconnected/removed or its add-ons change. */
    fun addSessionChangeListener(listener: (Long) -> Unit) {
        sessionChangeListeners.addIfAbsent(listener)
    }

    private fun notifySessionChanged(providerId: Long) {
        synchronized(lock) {
            _sessionRevision.value = _sessionRevision.value + 1L
        }
        sessionChangeListeners.forEach { listener ->
            runCatching { listener(providerId) }
        }
    }

    /** Captures the current session generation and token digest before starting an async Stremio call. */
    fun captureSession(providerId: Long, authKey: String): StremioSessionHandle {
        val digest = authKey.takeIf { it.isNotBlank() && addonUrls(it) == null }?.let(::tokenDigest)
        val gen = synchronized(lock) { sessionGenerations[providerId] ?: 0L }
        return StremioSessionHandle(providerId = providerId, tokenDigest = digest, generation = gen)
    }

    /** Loads persisted credential-free metadata and cached fallback URL availability from DataStore once. */
    suspend fun ensureLoaded() {
        val store = prefs ?: return
        if (loadedFromPrefs) return
        val snap = runCatching { store.data.first() }.getOrNull() ?: return
        val raw = snap[META_KEY]
        val parsed = raw?.let {
            runCatching { json.decodeFromString<StremioAccountMetaStore>(it) }.getOrNull()
        }
        val decryptedUrlsByProvider = HashMap<Long, List<String>>()
        parsed?.accounts?.values?.forEach { meta ->
            val enc = snap[addonUrlsKey(meta.providerId)]
            val urls = if (enc.isNullOrEmpty()) {
                emptyList()
            } else {
                decrypt(enc).orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            }
            decryptedUrlsByProvider[meta.providerId] = urls
        }
        synchronized(lock) {
            if (loadedFromPrefs) return
            loadedFromPrefs = true
            parsed?.accounts?.values?.forEach { meta ->
                if (!accounts.containsKey(meta.providerId) && meta.providerId !in removedProviders) {
                    val urls = decryptedUrlsByProvider[meta.providerId].orEmpty()
                    val sanitizedMeta = if (urls.isEmpty() && meta.fallbackActive) {
                        meta.copy(fallbackActive = false)
                    } else {
                        meta
                    }
                    accounts[meta.providerId] = sanitizedMeta
                    cachedAddonUrls.putIfAbsent(meta.providerId, urls)
                    sanitizedMeta.activeTokenDigest?.let { activeTokens.putIfAbsent(meta.providerId, it) }
                    sanitizedMeta.invalidatedTokenDigest?.let { invalidatedTokens.putIfAbsent(meta.providerId, it) }
                }
            }
            _metaByProvider.value = accounts.toMap()
        }
    }

    /** Returns the latest known credential-free metadata snapshot for [providerId]. */
    fun accountMeta(providerId: Long): StremioAccountMeta? = synchronized(lock) { accounts[providerId] }

    /** Computes the current user-facing connection status for [provider] given [fallbackAllowed]. */
    fun connectionStatus(provider: ProviderEntity?, fallbackAllowed: Boolean): StremioConnectionStatus {
        if (provider == null || provider.type != ProviderType.STREMIO) return StremioConnectionStatus.NOT_CONNECTED
        val authKey = provider.password.orEmpty()
        if (authKey.isBlank()) return StremioConnectionStatus.NOT_CONNECTED
        if (addonUrls(authKey) != null) return StremioConnectionStatus.CONNECTED
        if (provider.id in _reconnectingProviders.value) return StremioConnectionStatus.RECONNECTING
        val (meta, hasUsableFallback) = synchronized(lock) {
            accounts[provider.id] to hasUsableFallbackAddonsLocked(provider.id)
        }
        val invalidated = isInvalidated(provider.id, authKey)
        if (invalidated) {
            return if (fallbackAllowed && hasUsableFallback) {
                StremioConnectionStatus.FALLBACK_ACTIVE
            } else {
                StremioConnectionStatus.SESSION_EXPIRED
            }
        }
        if (meta?.temporarilyUnavailable == true) return StremioConnectionStatus.CONNECTION_UNAVAILABLE
        return StremioConnectionStatus.CONNECTED
    }

    /** True if [providerId]'s current [authKey] has already been confirmed expired by Stremio. */
    fun isInvalidated(providerId: Long, authKey: String): Boolean {
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        val digest = tokenDigest(authKey)
        return synchronized(lock) { invalidatedTokens[providerId] == digest }
    }

    /** True if direct add-on fallback is currently active and backed by usable cached add-ons for [providerId]. */
    fun isFallbackActive(providerId: Long): Boolean =
        synchronized(lock) { accounts[providerId]?.fallbackActive == true && hasUsableFallbackAddonsLocked(providerId) }

    /** True if [authKey] is known to be stale because a newer token was linked/reconnected or provider was removed. */
    fun isStaleToken(providerId: Long, authKey: String): Boolean {
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        return isStaleSession(providerId, authKey, expectedGeneration = null)
    }

    /** True if a request captured with [authKey] and [expectedGeneration] has been superseded or the provider removed. */
    fun isStaleSession(providerId: Long, authKey: String? = null, expectedGeneration: Long? = null): Boolean {
        val digest = authKey?.takeIf { it.isNotBlank() && addonUrls(it) == null }?.let(::tokenDigest)
        return synchronized(lock) { isRequestStaleLocked(providerId, digest, expectedGeneration) }
    }

    private fun isRequestStaleLocked(providerId: Long, digest: String?, expectedGeneration: Long?): Boolean {
        if (providerId in removedProviders) return true
        if (expectedGeneration != null && (sessionGenerations[providerId] ?: 0L) != expectedGeneration) return true
        if (digest != null) {
            val active = activeTokens[providerId]
            if (active != null && active != digest) return true
        }
        return false
    }

    private fun hasUsableFallbackAddonsLocked(providerId: Long): Boolean {
        val cached = cachedAddonUrls[providerId]
        if (cached != null) return cached.isNotEmpty()
        return false
    }

    /**
     * Bounded, deduplicated session-expiry confirmation:
     * - Ignores non-session errors (recording transient unavailability without invalidating).
     * - Ignores stale errors belonging to an already-replaced `authKey`, older generation, or removed provider.
     * - Confirms an explicit invalid-session error with at most ONE additional authenticated request
     *   ([confirmAuth]), deduplicated across concurrent callers for the same `(providerId, tokenDigest)`.
     * - Invalidates the session ONLY when [confirmAuth] also returns an explicit invalid-session error.
     */
    suspend fun confirmAndReportError(
        providerId: Long,
        providerName: String,
        authKey: String,
        operation: String,
        error: Throwable,
        userInitiated: Boolean,
        fallbackAllowed: Boolean = false,
        expectedGeneration: Long? = null,
        allowBackgroundPrompt: Boolean = true,
        confirmAuth: suspend (String) -> Unit,
    ): StremioAuthConfirmOutcome {
        ensureLoaded()
        if (authKey.isBlank() || addonUrls(authKey) != null) return StremioAuthConfirmOutcome.NOT_AUTH_ERROR
        val digest = tokenDigest(authKey)
        val effectiveGen = synchronized(lock) {
            if (isRequestStaleLocked(providerId, digest, expectedGeneration)) {
                return StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
            }
            expectedGeneration ?: (sessionGenerations[providerId] ?: 0L)
        }
        if (!isStremioSessionExpiredError(error)) {
            recordTransientError(providerId, operation, isAddon = false, expectedGeneration = effectiveGen)
            return StremioAuthConfirmOutcome.NOT_AUTH_ERROR
        }
        if (isInvalidated(providerId, authKey)) {
            val canFallback = fallbackAllowed && getCachedAddonUrls(providerId).isNotEmpty()
            val applied = updateMetaIfCurrent(providerId, digest, effectiveGen) { cur ->
                cur.copy(fallbackActive = canFallback, temporarilyUnavailable = false)
            }
            if (!applied) return StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
            markInvalidatedAndPrompt(
                providerId = providerId,
                providerName = providerName,
                authKey = authKey,
                userInitiated = userInitiated,
                fallbackActive = canFallback,
                expectedGeneration = effectiveGen,
                allowBackgroundPrompt = allowBackgroundPrompt,
            )
            return StremioAuthConfirmOutcome.CONFIRMED_EXPIRED
        }

        val dedupKey = "$providerId:$digest:$effectiveGen"
        val candidate = CompletableDeferred<StremioAuthConfirmOutcome>()
        val existing = inFlightConfirmations.putIfAbsent(dedupKey, candidate)
        if (existing != null) {
            val outcome = existing.await()
            if (outcome == StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                return if (synchronized(lock) { providerId in removedProviders }) {
                    StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                } else {
                    StremioAuthConfirmOutcome.AUTO_RECONNECTED
                }
            }
            if (isStaleSession(providerId, authKey, effectiveGen)) {
                return StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
            }
            if (outcome == StremioAuthConfirmOutcome.CONFIRMED_EXPIRED && userInitiated) {
                val canFallback = fallbackAllowed && getCachedAddonUrls(providerId).isNotEmpty()
                markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated = true, fallbackActive = canFallback, expectedGeneration = effectiveGen)
            }
            return outcome
        }

        return try {
            val outcome = try {
                confirmAuth(authKey)
                // Confirmation succeeded — the original error was transient/unconfirmed.
                val ts = now()
                val applied = updateMetaIfCurrent(providerId, digest, effectiveGen) { cur ->
                    cur.copy(
                        lastAuthSuccessMs = ts,
                        temporarilyUnavailable = false,
                        fallbackActive = false,
                        lastErrorClass = StremioAuthErrorClass.UNCONFIRMED_SESSION_ERROR,
                        lastErrorOperation = operation,
                        lastErrorConfirmed = false,
                        lastErrorAtMs = ts,
                    )
                }
                if (!applied) {
                    StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                } else {
                    logInfo("Stremio auth check succeeded for provider=$providerId after $operation; session remains valid")
                    StremioAuthConfirmOutcome.RECOVERED_VALID
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (confirmError: Throwable) {
                if (isStaleSession(providerId, authKey, effectiveGen)) {
                    StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                } else if (isStremioSessionExpiredError(confirmError)) {
                    // Attempt silent, single-shot automatic recovery for eligible auto-linked Matflix accounts
                    // BEFORE marking the session expired or emitting any user-facing expiry prompt.
                    val recoveryOutcome = attemptAutomaticRecoveryIfEligible(
                        providerId = providerId,
                        expiredAuthKey = authKey,
                        expiredDigest = digest,
                        expectedGeneration = effectiveGen,
                    )
                    if (recoveryOutcome != null) {
                        recoveryOutcome
                    } else {
                        val canFallback = fallbackAllowed && getCachedAddonUrls(providerId).isNotEmpty()
                        val ts = now()
                        val applied = updateMetaIfCurrent(providerId, digest, effectiveGen) { cur ->
                            cur.copy(
                                fallbackActive = canFallback,
                                temporarilyUnavailable = false,
                                lastErrorClass = StremioAuthErrorClass.CONFIRMED_SESSION_EXPIRED,
                                lastErrorOperation = operation,
                                lastErrorConfirmed = true,
                                lastErrorAtMs = ts,
                                invalidatedTokenDigest = digest,
                            )
                        }
                        if (!applied) {
                            StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                        } else {
                            markInvalidatedAndPrompt(
                                providerId = providerId,
                                providerName = providerName,
                                authKey = authKey,
                                userInitiated = userInitiated,
                                fallbackActive = canFallback,
                                expectedGeneration = effectiveGen,
                                allowBackgroundPrompt = allowBackgroundPrompt,
                            )
                            StremioAuthConfirmOutcome.CONFIRMED_EXPIRED
                        }
                    }
                } else {
                    // Transient network/5xx during confirmation: do NOT invalidate the session.
                    recordTransientError(providerId, operation, isAddon = false, expectedGeneration = effectiveGen)
                    logWarn("Stremio auth confirmation failed transiently for provider=$providerId (${confirmError.javaClass.simpleName}); keeping session valid")
                    StremioAuthConfirmOutcome.TRANSIENT_UNAVAILABLE
                }
            }
            candidate.complete(outcome)
            outcome
        } catch (t: Throwable) {
            candidate.completeExceptionally(t)
            throw t
        } finally {
            inFlightConfirmations.remove(dedupKey, candidate)
        }
    }

    /**
     * Attempts silent automatic reauthentication at most once per confirmed-expired token for an
     * automatically linked Matflix TV Stremio account with automatic reconnection enabled.
     *
     * Returns [StremioAuthConfirmOutcome.AUTO_RECONNECTED] on success, [StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN]
     * if superseded during recovery, or `null` if ineligible or automatic recovery failed (caller should
     * then fall through to standard expiry + direct add-on fallback handling).
     */
    private suspend fun attemptAutomaticRecoveryIfEligible(
        providerId: Long,
        expiredAuthKey: String,
        expiredDigest: String,
        expectedGeneration: Long,
    ): StremioAuthConfirmOutcome? {
        val handler = autoReconnectHandler ?: return null
        val eligibleMeta: StremioAccountMeta? = synchronized(lock) {
            if (isRequestStaleLocked(providerId, expiredDigest, expectedGeneration)) return@synchronized null
            val meta = accounts[providerId] ?: return@synchronized null
            if (!meta.autoLinked || !meta.autoReconnectEnabled) return@synchronized null
            if (meta.associatedPlaylistId == null || meta.associatedPlaylistCredentialDigest.isNullOrBlank()) return@synchronized null
            if (autoRecoveryAttemptedTokens[providerId] == expiredDigest) return@synchronized null
            autoRecoveryAttemptedTokens[providerId] = expiredDigest
            _reconnectingProviders.value = _reconnectingProviders.value + providerId
            meta
        }
        if (eligibleMeta == null) return null

        val result = try {
            handler(providerId, expiredAuthKey, expectedGeneration, eligibleMeta)
        } catch (ce: CancellationException) {
            synchronized(lock) {
                if (autoRecoveryAttemptedTokens[providerId] == expiredDigest) {
                    autoRecoveryAttemptedTokens.remove(providerId)
                }
                _reconnectingProviders.value = _reconnectingProviders.value - providerId
            }
            throw ce
        } catch (t: Throwable) {
            logWarn("Automatic Stremio session recovery failed for provider=$providerId (${t.javaClass.simpleName})")
            StremioAutoRecoveryResult.Failed(t.javaClass.simpleName)
        } finally {
            synchronized(lock) {
                _reconnectingProviders.value = _reconnectingProviders.value - providerId
            }
        }

        return when (result) {
            is StremioAutoRecoveryResult.Recovered -> {
                val newKey = result.newAuthKey
                if (newKey.isBlank() || addonUrls(newKey) != null) return null
                val newDigest = tokenDigest(newKey)
                val normalizedId = result.verifiedIdentity.trim().lowercase(Locale.ROOT)
                val expectedDigest = eligibleMeta.associatedPlaylistCredentialDigest.orEmpty()

                fun canCommitLocked(): Boolean {
                    if (isRequestStaleLocked(providerId, expiredDigest, expectedGeneration)) return false
                    val cur = accounts[providerId] ?: return false
                    if (!cur.autoLinked || !cur.autoReconnectEnabled) return false
                    if (cur.associatedPlaylistId != eligibleMeta.associatedPlaylistId) return false
                    val curDigest = cur.associatedPlaylistCredentialDigest ?: return false
                    if (!Secrets.constantTimeEquals(curDigest, expectedDigest)) return false
                    val curId = cur.verifiedIdentity?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                    if (curId != null && normalizedId.isNotEmpty() && curId != normalizedId) return false
                    return true
                }

                // Pre-commit revalidation BEFORE persisting to Room: abort if the account was
                // replaced, unlinked, disabled, or had its association invalidated in flight.
                val preCheckPassed = synchronized(lock) { canCommitLocked() }
                if (!preCheckPassed) {
                    logInfo("Aborting stale/invalidated automatic Stremio recovery before DB commit for provider=$providerId")
                    return if (isStaleSession(providerId, expiredAuthKey, expectedGeneration)) {
                        StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                    } else {
                        null
                    }
                }

                val providerCommitted = try {
                    result.commitProvider()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logWarn("Automatic Stremio provider commit failed for provider=$providerId (${t.javaClass.simpleName})")
                    false
                }
                if (!providerCommitted) {
                    logInfo("Automatic Stremio recovery pre-commit check rejected commit for provider=$providerId")
                    return if (isStaleSession(providerId, expiredAuthKey, expectedGeneration)) {
                        StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                    } else {
                        null
                    }
                }

                val cleanedUrls = result.addons?.map { it.manifestUrl.trim() }?.filter { it.isNotEmpty() }?.distinct()
                val ts = now()
                val committed = synchronized(lock) {
                    if (!canCommitLocked()) {
                        false
                    } else {
                        sessionGenerations[providerId] = (sessionGenerations[providerId] ?: 0L) + 1L
                        invalidatedTokens.remove(providerId)
                        dismissedTokens.remove(providerId)
                        autoRecoveryAttemptedTokens.remove(providerId)
                        activeTokens[providerId] = newDigest
                        if (_prompt.value?.providerId == providerId) _prompt.value = null
                        val cur = accounts[providerId] ?: eligibleMeta
                        val nextSummaries = if (result.addons != null) buildAddonSummaries(result.addons, cur.addons) else cur.addons
                        if (cleanedUrls != null) {
                            cachedAddonUrls[providerId] = cleanedUrls
                        }
                        accounts[providerId] = cur.copy(
                            email = normalizedId.ifBlank { cur.email },
                            verifiedIdentity = normalizedId.ifBlank { cur.verifiedIdentity },
                            associatedPlaylistCredentialDigest = result.upgradedCredentialDigest ?: cur.associatedPlaylistCredentialDigest,
                            lastAuthSuccessMs = ts,
                            addons = nextSummaries,
                            fallbackActive = false,
                            temporarilyUnavailable = false,
                            lastErrorClass = StremioAuthErrorClass.NONE,
                            lastErrorOperation = null,
                            lastErrorConfirmed = false,
                            lastErrorAtMs = null,
                            activeTokenDigest = newDigest,
                            invalidatedTokenDigest = null,
                        )
                        _metaByProvider.value = accounts.toMap()
                        true
                    }
                }
                if (!committed) {
                    logInfo("Discarding stale automatic Stremio recovery for provider=$providerId")
                    if (isStaleSession(providerId, expiredAuthKey, expectedGeneration)) {
                        StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                    } else {
                        null
                    }
                } else {
                    persistProviderState(providerId, syncAddonUrls = cleanedUrls != null)
                    notifySessionChanged(providerId)
                    logInfo("Stremio session automatically recovered for provider=$providerId")
                    StremioAuthConfirmOutcome.AUTO_RECONNECTED
                }
            }
            is StremioAutoRecoveryResult.Failed -> {
                logWarn("Automatic Stremio session recovery unsuccessful for provider=$providerId (reason=${result.reason}); falling back")
                null
            }
        }
    }

    /**
     * Immediate (synchronous) error handler preserved for legacy unit tests.
     * Production callers must use [confirmAndReportError] so transient failures are verified first.
     */
    fun reportError(
        providerId: Long,
        providerName: String,
        authKey: String,
        error: Throwable,
        userInitiated: Boolean,
        operation: String = "api",
    ): Boolean {
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        if (isStaleToken(providerId, authKey)) return false
        if (!isStremioSessionExpiredError(error)) return false
        val digest = tokenDigest(authKey)
        val ts = now()
        val canFallback = synchronized(lock) {
            hasUsableFallbackAddonsLocked(providerId) && accounts[providerId]?.fallbackActive == true
        }
        synchronized(lock) {
            if (isRequestStaleLocked(providerId, digest, null)) return false
            val cur = accounts[providerId] ?: StremioAccountMeta(providerId)
            accounts[providerId] = cur.copy(
                lastErrorClass = StremioAuthErrorClass.CONFIRMED_SESSION_EXPIRED,
                lastErrorOperation = operation,
                lastErrorConfirmed = true,
                lastErrorAtMs = ts,
                invalidatedTokenDigest = digest,
                temporarilyUnavailable = false,
            )
            _metaByProvider.value = accounts.toMap()
        }
        markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated, fallbackActive = canFallback)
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
        fallbackActive: Boolean = isFallbackActive(providerId),
        expectedGeneration: Long? = null,
    ) {
        if (authKey.isBlank() || addonUrls(authKey) != null) return
        markInvalidatedAndPrompt(
            providerId = providerId,
            providerName = providerName,
            authKey = authKey,
            userInitiated = userInitiated,
            fallbackActive = fallbackActive,
            expectedGeneration = expectedGeneration,
        )
    }

    private fun markInvalidatedAndPrompt(
        providerId: Long,
        providerName: String,
        authKey: String,
        userInitiated: Boolean,
        fallbackActive: Boolean,
        expectedGeneration: Long? = null,
        allowBackgroundPrompt: Boolean = true,
    ) {
        val digest = tokenDigest(authKey)
        var shouldEmitPrompt = false
        var wasAlreadyInvalid = false
        var effectiveFallback = false
        synchronized(lock) {
            if (isRequestStaleLocked(providerId, digest, expectedGeneration)) return
            effectiveFallback = fallbackActive && hasUsableFallbackAddonsLocked(providerId)
            wasAlreadyInvalid = invalidatedTokens[providerId] == digest
            invalidatedTokens[providerId] = digest
            val alreadyDismissed = dismissedTokens[providerId] == digest
            if (userInitiated) {
                shouldEmitPrompt = true
            } else if (allowBackgroundPrompt && !alreadyDismissed && _prompt.value?.providerId != providerId) {
                shouldEmitPrompt = true
            }
        }
        if (!wasAlreadyInvalid) {
            logWarn("Stremio session confirmed expired for provider=$providerId (userInitiated=$userInitiated, fallbackActive=$effectiveFallback)")
        }
        if (shouldEmitPrompt) {
            val cur = _prompt.value
            val urgent = userInitiated || (cur?.providerId == providerId && cur.urgent)
            _prompt.value = StremioSessionPrompt(
                providerId = providerId,
                providerName = providerName.ifBlank { "Stremio" },
                urgent = urgent,
                fallbackActive = effectiveFallback,
            )
        }
    }

    /**
     * Records a newly linked or reconnected Stremio account (clears invalidation and fallback state,
     * advances the session generation so any earlier in-flight requests are rejected).
     *
     * Pass an authoritative [addons] list (including `emptyList()` when Stremio returns zero installed
     * add-ons) to replace cached fallback add-on URLs, or `null` when add-ons were not fetched.
     */
    suspend fun recordAccountLinked(
        providerId: Long,
        email: String?,
        authMethod: StremioAuthMethod,
        authKey: String,
        addons: List<StremioAddon>? = null,
        autoAssociation: StremioAutoAssociation? = null,
        preserveExistingAutoAssociation: Boolean = false,
    ) {
        ensureLoaded()
        val digest = authKey.takeIf { it.isNotBlank() && addonUrls(it) == null }?.let(::tokenDigest)
        val cleanedUrls = addons?.map { it.manifestUrl.trim() }?.filter { it.isNotEmpty() }?.distinct()
        val ts = now()
        synchronized(lock) {
            removedProviders.remove(providerId)
            sessionGenerations[providerId] = (sessionGenerations[providerId] ?: 0L) + 1L
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            autoRecoveryAttemptedTokens.remove(providerId)
            _reconnectingProviders.value = _reconnectingProviders.value - providerId
            if (digest != null) activeTokens[providerId] = digest else activeTokens.remove(providerId)
            if (_prompt.value?.providerId == providerId) _prompt.value = null
            val cur = accounts[providerId] ?: StremioAccountMeta(providerId)
            val summaries = if (addons != null) buildAddonSummaries(addons, cur.addons) else cur.addons
            if (cleanedUrls != null) {
                cachedAddonUrls[providerId] = cleanedUrls
            }
            val nextPlaylistId = when {
                autoAssociation != null -> autoAssociation.playlistProviderId
                preserveExistingAutoAssociation -> cur.associatedPlaylistId
                else -> null
            }
            val nextCredDigest = when {
                autoAssociation != null -> autoAssociation.playlistCredentialDigest
                preserveExistingAutoAssociation -> cur.associatedPlaylistCredentialDigest
                else -> null
            }
            val nextVerifiedId = when {
                autoAssociation != null -> autoAssociation.verifiedIdentity.trim().lowercase(Locale.ROOT)
                preserveExistingAutoAssociation -> cur.verifiedIdentity ?: email?.trim()?.lowercase(Locale.ROOT)
                else -> email?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            }
            val nextAutoLinked = when {
                autoAssociation != null -> true
                preserveExistingAutoAssociation -> cur.autoLinked
                else -> false
            }
            val nextAutoReconnect = when {
                autoAssociation != null -> autoAssociation.autoReconnectEnabled
                preserveExistingAutoAssociation -> cur.autoReconnectEnabled
                else -> false
            }
            accounts[providerId] = cur.copy(
                email = email?.trim()?.takeIf { it.isNotEmpty() } ?: cur.email,
                authMethod = authMethod,
                linkedAtMs = ts,
                lastAuthSuccessMs = ts,
                addons = summaries,
                fallbackActive = false,
                temporarilyUnavailable = false,
                lastErrorClass = StremioAuthErrorClass.NONE,
                lastErrorOperation = null,
                lastErrorConfirmed = false,
                lastErrorAtMs = null,
                activeTokenDigest = digest,
                invalidatedTokenDigest = null,
                associatedPlaylistId = nextPlaylistId,
                associatedPlaylistCredentialDigest = nextCredDigest,
                verifiedIdentity = nextVerifiedId,
                autoLinked = nextAutoLinked,
                autoReconnectEnabled = nextAutoReconnect,
            )
            _metaByProvider.value = accounts.toMap()
        }
        persistProviderState(providerId, syncAddonUrls = cleanedUrls != null)
        notifySessionChanged(providerId)
        logInfo("Stremio account linked for provider=$providerId (method=$authMethod, autoLinked=${autoAssociation != null || preserveExistingAutoAssociation}, addons=${addons?.size ?: -1})")
    }

    /** Updates the user's automatic-reconnection preference for an automatically linked Stremio account. */
    suspend fun setAutoReconnectEnabled(providerId: Long, enabled: Boolean): Boolean {
        ensureLoaded()
        val changed = synchronized(lock) {
            if (providerId in removedProviders) return@synchronized false
            val cur = accounts[providerId] ?: return@synchronized false
            if (!cur.autoLinked || cur.associatedPlaylistId == null) return@synchronized false
            if (cur.autoReconnectEnabled == enabled) return@synchronized false
            accounts[providerId] = cur.copy(autoReconnectEnabled = enabled)
            _metaByProvider.value = accounts.toMap()
            true
        }
        if (changed) {
            persistProviderState(providerId, syncAddonUrls = false)
            logInfo("Updated Stremio auto-reconnect for provider=$providerId to $enabled")
        }
        return changed
    }

    /**
     * Invalidates or clears automatic Stremio account associations linked to [playlistProviderId]
     * (e.g. when the Matflix TV playlist's credentials change or the playlist is deleted).
     */
    suspend fun invalidateAutoAssociationForPlaylist(playlistProviderId: Long) {
        ensureLoaded()
        val affected = synchronized(lock) {
            val ids = ArrayList<Long>()
            accounts.forEach { (stremioId, meta) ->
                if (meta.associatedPlaylistId == playlistProviderId) {
                    accounts[stremioId] = meta.copy(
                        associatedPlaylistId = null,
                        associatedPlaylistCredentialDigest = null,
                        autoLinked = false,
                        autoReconnectEnabled = false,
                    )
                    autoRecoveryAttemptedTokens.remove(stremioId)
                    ids += stremioId
                }
            }
            if (ids.isNotEmpty()) _metaByProvider.value = accounts.toMap()
            ids
        }
        affected.forEach { stremioId ->
            persistProviderState(stremioId, syncAddonUrls = false)
            logInfo("Invalidated automatic Stremio association for provider=$stremioId after playlist=$playlistProviderId change")
        }
    }

    /** Remaps automatic Stremio associations from a removed duplicate playlist ID to its canonical playlist ID. */
    suspend fun remapAssociatedPlaylist(fromPlaylistId: Long, toPlaylistId: Long) {
        if (fromPlaylistId == toPlaylistId) return
        ensureLoaded()
        val affected = synchronized(lock) {
            val ids = ArrayList<Long>()
            accounts.forEach { (stremioId, meta) ->
                if (meta.associatedPlaylistId == fromPlaylistId) {
                    accounts[stremioId] = meta.copy(associatedPlaylistId = toPlaylistId)
                    ids += stremioId
                }
            }
            if (ids.isNotEmpty()) _metaByProvider.value = accounts.toMap()
            ids
        }
        affected.forEach { stremioId ->
            persistProviderState(stremioId, syncAddonUrls = false)
        }
    }

    /**
     * Records successful authenticated API activity and refreshes the encrypted direct add-on manifest cache.
     *
     * Rejects stale responses belonging to a superseded token, older session generation, or removed provider.
     * When [addons] is non-null (including an authoritative `emptyList()`), replaces cached summaries and
     * encrypted fallback manifest URLs so uninstalled add-ons are never retained.
     */
    suspend fun recordAuthSuccess(
        providerId: Long,
        authKey: String,
        addons: List<StremioAddon>? = null,
        email: String? = null,
        expectedGeneration: Long? = null,
    ): Boolean {
        ensureLoaded()
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        val digest = tokenDigest(authKey)
        val cleanedUrls = addons?.map { it.manifestUrl.trim() }?.filter { it.isNotEmpty() }?.distinct()
        val ts = now()
        var addonsChanged = false
        val accepted = synchronized(lock) {
            if (isRequestStaleLocked(providerId, digest, expectedGeneration)) {
                false
            } else {
                activeTokens[providerId] = digest
                invalidatedTokens.remove(providerId)
                dismissedTokens.remove(providerId)
                if (_prompt.value?.providerId == providerId) _prompt.value = null
                val cur = accounts[providerId] ?: StremioAccountMeta(providerId)
                val nextSummaries = if (addons != null) buildAddonSummaries(addons, cur.addons) else cur.addons
                if (cleanedUrls != null) {
                    val prevUrls = cachedAddonUrls[providerId]
                    val prevDigests = cur.addons.map { it.urlDigest }
                    val nextDigests = nextSummaries.map { it.urlDigest }
                    addonsChanged = (prevUrls != null && prevUrls != cleanedUrls) || prevDigests != nextDigests
                    cachedAddonUrls[providerId] = cleanedUrls
                }
                accounts[providerId] = cur.copy(
                    email = email?.trim()?.takeIf { it.isNotEmpty() } ?: cur.email,
                    lastAuthSuccessMs = ts,
                    addons = nextSummaries,
                    fallbackActive = false,
                    temporarilyUnavailable = false,
                    activeTokenDigest = digest,
                    invalidatedTokenDigest = null,
                )
                _metaByProvider.value = accounts.toMap()
                true
            }
        }
        if (!accepted) {
            logInfo("Ignoring stale Stremio auth success for provider=$providerId")
            return false
        }
        persistProviderState(providerId, syncAddonUrls = cleanedUrls != null)
        if (addonsChanged) {
            notifySessionChanged(providerId)
        }
        return true
    }

    /** Records a successful catalogue refresh timestamp for [providerId]. */
    suspend fun recordCatalogRefresh(providerId: Long, expectedGeneration: Long? = null) {
        ensureLoaded()
        val ts = now()
        updateMetaIfCurrent(providerId, digest = null, expectedGeneration = expectedGeneration) { cur ->
            cur.copy(lastCatalogRefreshMs = ts)
        }
    }

    /**
     * Updates the cached add-on summaries for standalone add-on-URL providers (no account key).
     *
     * Rejects stale or post-removal responses unless [isExplicitLink] is `true` (used exclusively
     * when the user explicitly adds/links a direct add-on provider).
     */
    suspend fun recordDirectAddons(
        providerId: Long,
        addons: List<StremioAddon>,
        expectedGeneration: Long? = null,
        isExplicitLink: Boolean = false,
    ): Boolean {
        ensureLoaded()
        val ts = now()
        var addonsChanged = false
        val accepted = synchronized(lock) {
            if (isExplicitLink) {
                removedProviders.remove(providerId)
                sessionGenerations[providerId] = (sessionGenerations[providerId] ?: 0L) + 1L
                activeTokens.remove(providerId)
                invalidatedTokens.remove(providerId)
                dismissedTokens.remove(providerId)
                autoRecoveryAttemptedTokens.remove(providerId)
                _reconnectingProviders.value = _reconnectingProviders.value - providerId
                cachedAddonUrls.remove(providerId)
                if (_prompt.value?.providerId == providerId) _prompt.value = null
            } else if (isRequestStaleLocked(providerId, digest = null, expectedGeneration = expectedGeneration)) {
                return@synchronized false
            }
            val cur = accounts[providerId] ?: StremioAccountMeta(providerId)
            val nextSummaries = buildAddonSummaries(addons, cur.addons)
            addonsChanged = isExplicitLink || cur.addons.map { it.urlDigest } != nextSummaries.map { it.urlDigest }
            accounts[providerId] = cur.copy(
                authMethod = StremioAuthMethod.DIRECT_ADDONS,
                linkedAtMs = if (isExplicitLink) ts else (cur.linkedAtMs ?: ts),
                addons = nextSummaries,
                fallbackActive = false,
                temporarilyUnavailable = false,
                activeTokenDigest = null,
                invalidatedTokenDigest = null,
                associatedPlaylistId = if (isExplicitLink) null else cur.associatedPlaylistId,
                associatedPlaylistCredentialDigest = if (isExplicitLink) null else cur.associatedPlaylistCredentialDigest,
                verifiedIdentity = if (isExplicitLink) null else cur.verifiedIdentity,
                autoLinked = if (isExplicitLink) false else cur.autoLinked,
                autoReconnectEnabled = if (isExplicitLink) false else cur.autoReconnectEnabled,
            )
            _metaByProvider.value = accounts.toMap()
            true
        }
        if (!accepted) {
            logInfo("Ignoring stale Stremio direct add-ons update for provider=$providerId")
            return false
        }
        persistProviderState(providerId, syncAddonUrls = isExplicitLink)
        if (addonsChanged) {
            notifySessionChanged(providerId)
        }
        return true
    }

    /** Updates whether direct add-on fallback is actively serving [providerId]. */
    suspend fun setFallbackActive(providerId: Long, active: Boolean, expectedGeneration: Long? = null): Boolean {
        ensureLoaded()
        return updateMetaIfCurrent(providerId, digest = null, expectedGeneration = expectedGeneration) { cur ->
            val effective = active && hasUsableFallbackAddonsLocked(providerId)
            cur.copy(fallbackActive = effective)
        }
    }

    /** Records a manual per-add-on test result. */
    suspend fun recordAddonTestResult(
        providerId: Long,
        urlDigest: String,
        health: StremioAddonHealth,
        expectedGeneration: Long? = null,
    ) {
        ensureLoaded()
        val ts = now()
        updateMetaIfCurrent(providerId, digest = null, expectedGeneration = expectedGeneration) { cur ->
            cur.copy(
                addons = cur.addons.map { a ->
                    if (a.urlDigest == urlDigest) a.copy(health = health, lastTestedAtMs = ts) else a
                },
            )
        }
    }

    /** Records a transient non-invalidating connectivity or add-on error. */
    suspend fun recordTransientError(
        providerId: Long,
        operation: String,
        isAddon: Boolean,
        expectedGeneration: Long? = null,
    ) {
        ensureLoaded()
        val ts = now()
        updateMetaIfCurrent(providerId, digest = null, expectedGeneration = expectedGeneration) { cur ->
            cur.copy(
                temporarilyUnavailable = !isAddon,
                lastErrorClass = if (isAddon) StremioAuthErrorClass.ADDON_ERROR else StremioAuthErrorClass.TRANSIENT_SERVER_OR_NETWORK,
                lastErrorOperation = operation,
                lastErrorConfirmed = false,
                lastErrorAtMs = ts,
            )
        }
    }

    /** Returns decrypted cached add-on manifest URLs for [providerId], preserving order. */
    suspend fun getCachedAddonUrls(providerId: Long): List<String> {
        synchronized(lock) {
            if (providerId in removedProviders) return emptyList()
            cachedAddonUrls[providerId]?.let { return it }
        }
        val store = prefs ?: return emptyList()
        val enc = runCatching { store.data.first()[addonUrlsKey(providerId)] }.getOrNull()
        val urls = if (enc.isNullOrEmpty()) {
            emptyList()
        } else {
            decrypt(enc).orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
        synchronized(lock) {
            if (providerId in removedProviders) return emptyList()
            cachedAddonUrls.putIfAbsent(providerId, urls)
            return cachedAddonUrls[providerId] ?: urls
        }
    }

    /** Resolves the decrypted manifest URL for an add-on summary by its [urlDigest] (for manual testing). */
    suspend fun resolveAddonUrlByDigest(providerId: Long, urlDigest: String, directAuthKey: String? = null): String? {
        val direct = directAuthKey?.let(::addonUrls).orEmpty()
        direct.firstOrNull { tokenDigest(it) == urlDigest }?.let { return it }
        return getCachedAddonUrls(providerId).firstOrNull { tokenDigest(it) == urlDigest }
    }

    /** Returns all currently cached add-on manifest URLs across providers (for log redaction only — never log directly!). */
    fun cachedSecretsForRedaction(): List<String> = synchronized(lock) {
        cachedAddonUrls.values.flatten().distinct()
    }

    private suspend fun updateMetaIfCurrent(
        providerId: Long,
        digest: String?,
        expectedGeneration: Long?,
        transform: (StremioAccountMeta) -> StremioAccountMeta,
    ): Boolean {
        val applied = synchronized(lock) {
            if (isRequestStaleLocked(providerId, digest, expectedGeneration)) {
                false
            } else {
                val cur = accounts[providerId] ?: StremioAccountMeta(providerId)
                val next = transform(cur)
                accounts[providerId] = next
                _metaByProvider.value = accounts.toMap()
                true
            }
        }
        if (!applied) return false
        persistProviderState(providerId, syncAddonUrls = false)
        return true
    }

    /**
     * Serialises all DataStore metadata and encrypted add-on URL writes through [persistMutex],
     * always reading the latest authoritative in-memory snapshot under [lock] so delayed async
     * completions can never overwrite newer persisted state or resurrect removed accounts.
     */
    private suspend fun persistProviderState(providerId: Long, syncAddonUrls: Boolean) {
        val store = prefs ?: return
        persistMutex.withLock {
            val (metaSnapshot, isRemoved, urlsSnapshot) = synchronized(lock) {
                Triple(accounts.toMap(), providerId in removedProviders, cachedAddonUrls[providerId])
            }
            val encodedMeta = runCatching {
                json.encodeToString(StremioAccountMetaStore(metaSnapshot.mapKeys { it.key.toString() }))
            }.getOrNull()
            val shouldSyncUrls = syncAddonUrls || isRemoved
            val encryptedUrls = if (shouldSyncUrls && !isRemoved && !urlsSnapshot.isNullOrEmpty()) {
                encrypt(urlsSnapshot.joinToString("\n"))
            } else {
                null
            }
            runCatching {
                store.edit { p ->
                    if (encodedMeta != null) {
                        p[META_KEY] = encodedMeta
                    }
                    if (shouldSyncUrls) {
                        if (isRemoved || urlsSnapshot.isNullOrEmpty() || encryptedUrls.isNullOrEmpty()) {
                            p.remove(addonUrlsKey(providerId))
                        } else {
                            p[addonUrlsKey(providerId)] = encryptedUrls
                        }
                    }
                }
            }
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

    /**
     * Clears any pending urgent Stremio prompt when the user switches to an unrelated playback source
     * (e.g. Matflix TV IPTV or Plex), without permanently dismissing future legitimate Stremio prompts.
     */
    fun clearUrgentPrompt() {
        synchronized(lock) {
            if (_prompt.value?.urgent == true) _prompt.value = null
        }
    }

    /** Clears invalidation and prompt state and advances the session generation after a reconnect. */
    fun onReconnected(providerId: Long, newAuthKey: String? = null) {
        val isDirectKey = newAuthKey != null && addonUrls(newAuthKey) != null
        val newDigest = newAuthKey?.takeIf { it.isNotBlank() && !isDirectKey }?.let(::tokenDigest)
        synchronized(lock) {
            removedProviders.remove(providerId)
            sessionGenerations[providerId] = (sessionGenerations[providerId] ?: 0L) + 1L
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            autoRecoveryAttemptedTokens.remove(providerId)
            _reconnectingProviders.value = _reconnectingProviders.value - providerId
            if (isDirectKey) {
                activeTokens.remove(providerId)
                cachedAddonUrls.remove(providerId)
            } else if (newDigest != null) {
                activeTokens[providerId] = newDigest
            }
            accounts[providerId]?.let { cur ->
                accounts[providerId] = cur.copy(
                    fallbackActive = false,
                    temporarilyUnavailable = false,
                    lastAuthSuccessMs = now(),
                    activeTokenDigest = if (isDirectKey) null else (newDigest ?: cur.activeTokenDigest),
                    invalidatedTokenDigest = null,
                    lastErrorClass = StremioAuthErrorClass.NONE,
                    lastErrorOperation = null,
                    lastErrorConfirmed = false,
                )
                _metaByProvider.value = accounts.toMap()
            }
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
        notifySessionChanged(providerId)
        logInfo("Stremio session restored for provider=$providerId")
    }

    /** Clears in-memory tracking state and advances the session generation when a Stremio provider is removed. */
    fun onProviderRemoved(providerId: Long) {
        synchronized(lock) {
            sessionGenerations[providerId] = (sessionGenerations[providerId] ?: 0L) + 1L
            removedProviders.add(providerId)
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            autoRecoveryAttemptedTokens.remove(providerId)
            _reconnectingProviders.value = _reconnectingProviders.value - providerId
            activeTokens.remove(providerId)
            cachedAddonUrls.remove(providerId)
            accounts.remove(providerId)
            _metaByProvider.value = accounts.toMap()
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
        notifySessionChanged(providerId)
    }

    /** Clears both in-memory and persisted metadata + encrypted add-on URLs when a Stremio account is deleted or replaced. */
    suspend fun clearAccountData(providerId: Long) {
        onProviderRemoved(providerId)
        persistProviderState(providerId, syncAddonUrls = true)
    }

    /** Snapshot count of currently invalidated Stremio accounts for redacted diagnostics. */
    fun invalidatedCount(): Int = synchronized(lock) { invalidatedTokens.size }

    /**
     * Produces strictly redacted Stremio authentication & fallback diagnostics for Send Logs.
     * Never includes auth keys, passwords, account emails, or private add-on manifest URLs.
     */
    fun diagnosticsLines(providers: List<ProviderEntity>, fallbackSettingOn: Boolean): List<String> {
        val stremioProviders = providers.filter { it.type == ProviderType.STREMIO }
        if (stremioProviders.isEmpty()) return listOf("Stremio: none configured (fallbackSetting=$fallbackSettingOn)")
        val ts = now()
        return stremioProviders.map { p ->
            val meta = synchronized(lock) { accounts[p.id] }
            val status = connectionStatus(p, fallbackSettingOn)
            val isDirectOnly = addonUrls(p.password.orEmpty()) != null
            val method = if (isDirectOnly) StremioAuthMethod.DIRECT_ADDONS else (meta?.authMethod ?: StremioAuthMethod.UNKNOWN)
            val linkedAge = meta?.linkedAtMs?.let { formatAge(ts - it) } ?: "unknown"
            val lastAuthAge = meta?.lastAuthSuccessMs?.let { formatAge(ts - it) } ?: "unknown"
            val lastSyncAge = (meta?.lastCatalogRefreshMs ?: p.lastSync)?.let { formatAge(ts - it) } ?: "never"
            val addonCount = meta?.addons?.size ?: 0
            val errClass = meta?.lastErrorClass ?: StremioAuthErrorClass.NONE
            val errOp = meta?.lastErrorOperation ?: "none"
            val errConf = meta?.lastErrorConfirmed ?: false
            "Stremio[id=${p.id}]: status=$status method=$method autoLinked=${meta?.autoLinked == true} autoReconnect=${meta?.autoReconnectEnabled == true} " +
                "linkedAge=$linkedAge lastAuthAge=$lastAuthAge lastSyncAge=$lastSyncAge addons=$addonCount " +
                "fallbackSetting=$fallbackSettingOn fallbackActive=${meta?.fallbackActive == true} " +
                "lastErr=$errClass op=$errOp confirmed=$errConf"
        }
    }

    private fun buildAddonSummaries(
        addons: List<StremioAddon>,
        previous: List<StremioAddonSummary>,
    ): List<StremioAddonSummary> {
        val prevByDigest = previous.associateBy { it.urlDigest }
        return addons.map { addon ->
            val digest = tokenDigest(addon.manifestUrl)
            val old = prevByDigest[digest]
            StremioAddonSummary(
                id = addon.id.ifBlank { addon.name },
                name = addon.name.ifBlank { addon.id },
                types = addon.supportedContentTypes(),
                hasCatalog = addon.catalogs.isNotEmpty() || addon.searchCatalogs.isNotEmpty(),
                hasMeta = addon.supportsResource("meta"),
                hasStream = addon.supportsResource("stream"),
                urlDigest = digest,
                health = old?.health ?: StremioAddonHealth.UNTESTED,
                lastTestedAtMs = old?.lastTestedAtMs,
            )
        }
    }

    private fun logInfo(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logWarn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object {
        private const val TAG = "StremioSession"
        private val META_KEY = stringPreferencesKey("stremio_account_meta_v1")
        private fun addonUrlsKey(providerId: Long) = stringPreferencesKey("stremio_addon_urls_enc_$providerId")

        internal fun tokenDigest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun playlistCredentialPayload(serverUrl: String?, username: String?, password: String?): String? {
            val normUrl = MatflixConfig.normalizeUrl(serverUrl)?.lowercase(Locale.ROOT) ?: return null
            val user = username?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val pass = password?.takeIf { it.isNotEmpty() } ?: return null
            return "matflix-xtream-cred|$normUrl|$user|$pass"
        }

        /**
         * Computes a device-bound Keystore-backed HMAC-SHA256 fingerprint of a Matflix TV Xtream
         * playlist's normalized server URL, username, and password so automatic Stremio session
         * recovery can verify that the associated playlist's credentials have not changed without
         * storing a second copy of the password or exposing an unkeyed offline-guessable hash.
         */
        fun playlistCredentialDigest(serverUrl: String?, username: String?, password: String?): String? {
            val payload = playlistCredentialPayload(serverUrl, username, password) ?: return null
            return Secrets.hmacSha256(payload)
        }

        /**
         * Verifies [recordedDigest] against the playlist's current credentials in constant time.
         * Supports current Keystore/HMAC-SHA256 fingerprints (`hmac1:` / `hmac-mem:`) as well as
         * seamless upgrade verification of legacy unprefixed 64-hex SHA-256 digests.
         */
        fun verifyPlaylistCredentialDigest(
            recordedDigest: String?,
            serverUrl: String?,
            username: String?,
            password: String?,
        ): Boolean {
            if (recordedDigest.isNullOrBlank()) return false
            val payload = playlistCredentialPayload(serverUrl, username, password) ?: return false
            if (Secrets.isKeyedHmacDigest(recordedDigest)) {
                return Secrets.constantTimeEquals(recordedDigest, Secrets.hmacSha256(payload))
            }
            val isLegacyHex = recordedDigest.length == 64 &&
                recordedDigest.all { it in '0'..'9' || it in 'a'..'f' }
            if (!isLegacyHex) return false
            return Secrets.constantTimeEquals(recordedDigest, tokenDigest(payload))
        }

        private fun formatAge(deltaMs: Long): String {
            if (deltaMs < 0L) return "0m"
            val mins = deltaMs / 60_000L
            return when {
                mins < 60L -> "${mins}m"
                mins < 24 * 60L -> "${mins / 60L}h${mins % 60L}m"
                else -> "${mins / (24 * 60L)}d${(mins % (24 * 60L)) / 60L}h"
            }
        }
    }
}
