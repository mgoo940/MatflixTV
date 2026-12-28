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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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
    DIRECT_ADDONS,
    UNKNOWN,
}

/** High-level Stremio connection state for the Settings information panel. */
enum class StremioConnectionStatus {
    CONNECTED,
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
    RECOVERED_VALID,
    TRANSIENT_UNAVAILABLE,
    IGNORED_STALE_TOKEN,
    NOT_AUTH_ERROR,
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
 * - Ignores stale auth errors belonging to a previously replaced `authKey`.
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
    /** providerId -> SHA-256 hex digest of the invalidated authKey. */
    private val invalidatedTokens = HashMap<Long, String>()
    /** providerId -> SHA-256 hex digest for which the user already dismissed the prompt ("Later"). */
    private val dismissedTokens = HashMap<Long, String>()
    /** providerId -> active token digest recorded on link/reconnect/auth success. */
    private val activeTokens = HashMap<Long, String>()
    /** providerId -> decrypted cached manifest URLs (in-memory mirror of encrypted DataStore entry). */
    private val cachedAddonUrls = HashMap<Long, List<String>>()
    /** providerId -> credential-free persistent metadata. */
    private val accounts = HashMap<Long, StremioAccountMeta>()
    /** Deduplicates concurrent invalid-session confirmation calls per "providerId:tokenDigest". */
    private val inFlightConfirmations = ConcurrentHashMap<String, CompletableDeferred<StremioAuthConfirmOutcome>>()

    @Volatile private var loadedFromPrefs = false

    private val _prompt = MutableStateFlow<StremioSessionPrompt?>(null)
    val prompt: StateFlow<StremioSessionPrompt?> = _prompt.asStateFlow()

    private val _metaByProvider = MutableStateFlow<Map<Long, StremioAccountMeta>>(emptyMap())
    val metaByProvider: StateFlow<Map<Long, StremioAccountMeta>> = _metaByProvider.asStateFlow()

    /** Loads persisted credential-free metadata from DataStore once. Safe to call repeatedly. */
    suspend fun ensureLoaded() {
        val store = prefs ?: return
        if (loadedFromPrefs) return
        val snap = runCatching { store.data.first() }.getOrNull() ?: return
        val raw = snap[META_KEY]
        val parsed = raw?.let {
            runCatching { json.decodeFromString<StremioAccountMetaStore>(it) }.getOrNull()
        }
        synchronized(lock) {
            if (loadedFromPrefs) return
            loadedFromPrefs = true
            parsed?.accounts?.values?.forEach { meta ->
                if (!accounts.containsKey(meta.providerId)) {
                    accounts[meta.providerId] = meta
                    meta.activeTokenDigest?.let { activeTokens.putIfAbsent(meta.providerId, it) }
                    meta.invalidatedTokenDigest?.let { invalidatedTokens.putIfAbsent(meta.providerId, it) }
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
        val meta = synchronized(lock) { accounts[provider.id] }
        val invalidated = isInvalidated(provider.id, authKey)
        if (invalidated) {
            val hasCache = hasCachedAddonsInMemory(provider.id) || (meta?.addons?.isNotEmpty() == true)
            return if (fallbackAllowed && (meta?.fallbackActive == true || hasCache)) {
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

    /** True if direct add-on fallback is currently active for [providerId]. */
    fun isFallbackActive(providerId: Long): Boolean =
        synchronized(lock) { accounts[providerId]?.fallbackActive == true }

    /** True if [authKey] is known to be stale because a newer token was linked/reconnected for [providerId]. */
    fun isStaleToken(providerId: Long, authKey: String): Boolean {
        if (authKey.isBlank() || addonUrls(authKey) != null) return false
        val digest = tokenDigest(authKey)
        return synchronized(lock) {
            val active = activeTokens[providerId]
            active != null && active != digest
        }
    }

    /**
     * Bounded, deduplicated session-expiry confirmation:
     * - Ignores non-session errors (recording transient unavailability without invalidating).
     * - Ignores stale errors belonging to an already-replaced `authKey`.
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
        confirmAuth: suspend (String) -> Unit,
    ): StremioAuthConfirmOutcome {
        ensureLoaded()
        if (authKey.isBlank() || addonUrls(authKey) != null) return StremioAuthConfirmOutcome.NOT_AUTH_ERROR
        val digest = tokenDigest(authKey)
        if (isStaleToken(providerId, authKey)) {
            return StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
        }
        if (!isStremioSessionExpiredError(error)) {
            recordTransientError(providerId, operation, isAddon = false)
            return StremioAuthConfirmOutcome.NOT_AUTH_ERROR
        }
        if (isInvalidated(providerId, authKey)) {
            val canFallback = fallbackAllowed && getCachedAddonUrls(providerId).isNotEmpty()
            updateMeta(providerId) { cur ->
                cur.copy(fallbackActive = canFallback, temporarilyUnavailable = false)
            }
            markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated, fallbackActive = canFallback)
            return StremioAuthConfirmOutcome.CONFIRMED_EXPIRED
        }

        val dedupKey = "$providerId:$digest"
        val candidate = CompletableDeferred<StremioAuthConfirmOutcome>()
        val existing = inFlightConfirmations.putIfAbsent(dedupKey, candidate)
        if (existing != null) {
            val outcome = existing.await()
            if (outcome == StremioAuthConfirmOutcome.CONFIRMED_EXPIRED && userInitiated) {
                val canFallback = fallbackAllowed && getCachedAddonUrls(providerId).isNotEmpty()
                markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated = true, fallbackActive = canFallback)
            }
            return outcome
        }

        return try {
            val outcome = try {
                confirmAuth(authKey)
                // Confirmation succeeded — the original error was transient/unconfirmed.
                if (isStaleToken(providerId, authKey)) {
                    StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                } else {
                    val ts = now()
                    updateMeta(providerId) { cur ->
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
                    logInfo("Stremio auth check succeeded for provider=$providerId after $operation; session remains valid")
                    StremioAuthConfirmOutcome.RECOVERED_VALID
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (confirmError: Throwable) {
                if (isStaleToken(providerId, authKey)) {
                    StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                } else if (isStremioSessionExpiredError(confirmError)) {
                    val canFallback = fallbackAllowed && getCachedAddonUrls(providerId).isNotEmpty()
                    val ts = now()
                    updateMeta(providerId) { cur ->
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
                    markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated, fallbackActive = canFallback)
                    StremioAuthConfirmOutcome.CONFIRMED_EXPIRED
                } else {
                    // Transient network/5xx during confirmation: do NOT invalidate the session.
                    recordTransientError(providerId, operation, isAddon = false)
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
     * Immediate (synchronous) error handler preserved for existing callers and unit tests.
     * Prefer [confirmAndReportError] for live API calls so transient failures are verified first.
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
        val canFallback = hasCachedAddonsInMemory(providerId) && isFallbackActive(providerId)
        synchronized(lock) {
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
    ) {
        if (authKey.isBlank() || addonUrls(authKey) != null) return
        markInvalidatedAndPrompt(providerId, providerName, authKey, userInitiated, fallbackActive = fallbackActive)
    }

    private fun markInvalidatedAndPrompt(
        providerId: Long,
        providerName: String,
        authKey: String,
        userInitiated: Boolean,
        fallbackActive: Boolean,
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
            logWarn("Stremio session confirmed expired for provider=$providerId (userInitiated=$userInitiated, fallbackActive=$fallbackActive)")
        }
        if (shouldEmitPrompt) {
            val cur = _prompt.value
            val urgent = userInitiated || (cur?.providerId == providerId && cur.urgent)
            _prompt.value = StremioSessionPrompt(
                providerId = providerId,
                providerName = providerName.ifBlank { "Stremio" },
                urgent = urgent,
                fallbackActive = fallbackActive,
            )
        }
    }

    /** Records a newly linked or reconnected Stremio account (clears invalidation and fallback state). */
    suspend fun recordAccountLinked(
        providerId: Long,
        email: String?,
        authMethod: StremioAuthMethod,
        authKey: String,
        addons: List<StremioAddon> = emptyList(),
    ) {
        ensureLoaded()
        val digest = authKey.takeIf { it.isNotBlank() && addonUrls(it) == null }?.let(::tokenDigest)
        val ts = now()
        synchronized(lock) {
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            if (digest != null) activeTokens[providerId] = digest else activeTokens.remove(providerId)
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
        updateMeta(providerId) { cur ->
            val summaries = if (addons.isNotEmpty()) buildAddonSummaries(addons, cur.addons) else cur.addons
            cur.copy(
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
            )
        }
        if (addons.isNotEmpty()) {
            persistCachedAddonUrls(providerId, addons.map { it.manifestUrl })
        }
        logInfo("Stremio account linked for provider=$providerId (method=$authMethod, addons=${addons.size})")
    }

    /** Records successful authenticated API activity and refreshes the encrypted direct add-on manifest cache. */
    suspend fun recordAuthSuccess(
        providerId: Long,
        authKey: String,
        addons: List<StremioAddon>? = null,
        email: String? = null,
    ) {
        ensureLoaded()
        if (authKey.isBlank() || addonUrls(authKey) != null) return
        val digest = tokenDigest(authKey)
        val ts = now()
        synchronized(lock) {
            activeTokens[providerId] = digest
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
        updateMeta(providerId) { cur ->
            val nextSummaries = if (addons != null) buildAddonSummaries(addons, cur.addons) else cur.addons
            cur.copy(
                email = email?.trim()?.takeIf { it.isNotEmpty() } ?: cur.email,
                lastAuthSuccessMs = ts,
                addons = nextSummaries,
                fallbackActive = false,
                temporarilyUnavailable = false,
                activeTokenDigest = digest,
                invalidatedTokenDigest = null,
            )
        }
        if (!addons.isNullOrEmpty()) {
            persistCachedAddonUrls(providerId, addons.map { it.manifestUrl })
        }
    }

    /** Records a successful catalogue refresh timestamp for [providerId]. */
    suspend fun recordCatalogRefresh(providerId: Long) {
        ensureLoaded()
        val ts = now()
        updateMeta(providerId) { cur -> cur.copy(lastCatalogRefreshMs = ts) }
    }

    /** Updates the cached add-on summaries for standalone add-on-URL providers (no account key). */
    suspend fun recordDirectAddons(providerId: Long, addons: List<StremioAddon>) {
        ensureLoaded()
        val ts = now()
        updateMeta(providerId) { cur ->
            cur.copy(
                authMethod = StremioAuthMethod.DIRECT_ADDONS,
                linkedAtMs = cur.linkedAtMs ?: ts,
                addons = buildAddonSummaries(addons, cur.addons),
                temporarilyUnavailable = false,
            )
        }
    }

    /** Updates whether direct add-on fallback is actively serving [providerId]. */
    suspend fun setFallbackActive(providerId: Long, active: Boolean) {
        ensureLoaded()
        updateMeta(providerId) { cur -> cur.copy(fallbackActive = active) }
    }

    /** Records a manual per-add-on test result. */
    suspend fun recordAddonTestResult(providerId: Long, urlDigest: String, health: StremioAddonHealth) {
        ensureLoaded()
        val ts = now()
        updateMeta(providerId) { cur ->
            cur.copy(
                addons = cur.addons.map { a ->
                    if (a.urlDigest == urlDigest) a.copy(health = health, lastTestedAtMs = ts) else a
                },
            )
        }
    }

    /** Records a transient non-invalidating connectivity or add-on error. */
    suspend fun recordTransientError(providerId: Long, operation: String, isAddon: Boolean) {
        ensureLoaded()
        val ts = now()
        updateMeta(providerId) { cur ->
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
            cachedAddonUrls[providerId]?.let { return it }
        }
        val store = prefs ?: return emptyList()
        val enc = runCatching { store.data.first()[addonUrlsKey(providerId)] }.getOrNull() ?: return emptyList()
        val decrypted = decrypt(enc).orEmpty()
        val urls = decrypted.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        synchronized(lock) {
            cachedAddonUrls[providerId] = urls
        }
        return urls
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

    private fun hasCachedAddonsInMemory(providerId: Long): Boolean =
        synchronized(lock) { !cachedAddonUrls[providerId].isNullOrEmpty() }

    private suspend fun persistCachedAddonUrls(providerId: Long, urls: List<String>) {
        val cleaned = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        synchronized(lock) {
            cachedAddonUrls[providerId] = cleaned
        }
        val store = prefs ?: return
        val encrypted = encrypt(cleaned.joinToString("\n"))
        runCatching {
            store.edit { p ->
                if (encrypted.isNullOrEmpty() || cleaned.isEmpty()) {
                    p.remove(addonUrlsKey(providerId))
                } else {
                    p[addonUrlsKey(providerId)] = encrypted
                }
            }
        }
    }

    private suspend fun updateMeta(providerId: Long, transform: (StremioAccountMeta) -> StremioAccountMeta) {
        val snapshot = synchronized(lock) {
            val cur = accounts[providerId] ?: StremioAccountMeta(providerId)
            val next = transform(cur)
            accounts[providerId] = next
            val mapCopy = accounts.toMap()
            _metaByProvider.value = mapCopy
            mapCopy
        }
        persistMetaStore(snapshot)
    }

    private suspend fun persistMetaStore(snapshot: Map<Long, StremioAccountMeta>) {
        val store = prefs ?: return
        val encoded = runCatching {
            json.encodeToString(StremioAccountMetaStore(snapshot.mapKeys { it.key.toString() }))
        }.getOrNull() ?: return
        runCatching {
            store.edit { p -> p[META_KEY] = encoded }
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
    fun onReconnected(providerId: Long, newAuthKey: String? = null) {
        val newDigest = newAuthKey?.takeIf { it.isNotBlank() && addonUrls(it) == null }?.let(::tokenDigest)
        synchronized(lock) {
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            if (newDigest != null) activeTokens[providerId] = newDigest
            accounts[providerId]?.let { cur ->
                accounts[providerId] = cur.copy(
                    fallbackActive = false,
                    temporarilyUnavailable = false,
                    lastAuthSuccessMs = now(),
                    activeTokenDigest = newDigest ?: cur.activeTokenDigest,
                    invalidatedTokenDigest = null,
                    lastErrorClass = StremioAuthErrorClass.NONE,
                    lastErrorOperation = null,
                    lastErrorConfirmed = false,
                )
                _metaByProvider.value = accounts.toMap()
            }
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
        logInfo("Stremio session restored for provider=$providerId")
    }

    /** Clears in-memory tracking state when a Stremio provider is removed or disabled. */
    fun onProviderRemoved(providerId: Long) {
        synchronized(lock) {
            invalidatedTokens.remove(providerId)
            dismissedTokens.remove(providerId)
            activeTokens.remove(providerId)
            cachedAddonUrls.remove(providerId)
            accounts.remove(providerId)
            _metaByProvider.value = accounts.toMap()
            if (_prompt.value?.providerId == providerId) _prompt.value = null
        }
    }

    /** Clears both in-memory and persisted metadata + encrypted add-on URLs when a Stremio account is deleted or replaced. */
    suspend fun clearAccountData(providerId: Long) {
        onProviderRemoved(providerId)
        val store = prefs ?: return
        val snapshot = synchronized(lock) { accounts.toMap() }
        runCatching {
            store.edit { p ->
                p.remove(addonUrlsKey(providerId))
                p[META_KEY] = json.encodeToString(StremioAccountMetaStore(snapshot.mapKeys { it.key.toString() }))
            }
        }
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
            "Stremio[id=${p.id}]: status=$status method=$method linkedAge=$linkedAge lastAuthAge=$lastAuthAge " +
                "lastSyncAge=$lastSyncAge addons=$addonCount fallbackSetting=$fallbackSettingOn fallbackActive=${meta?.fallbackActive == true} " +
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
