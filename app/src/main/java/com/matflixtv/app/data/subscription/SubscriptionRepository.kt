package com.matflixtv.app.data.subscription

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.source.PlaylistSource
import com.matflixtv.app.data.source.XtreamAuthException
import com.matflixtv.app.data.source.XtreamSource
import com.matflixtv.app.data.source.isXtreamConnectionFailure
import java.time.ZoneId
import java.util.Collections

/**
 * Lightweight local cache, renewal detector, reminder scheduler, and manual verifier for Xtream Codes subscriptions.
 *
 * - Operates strictly from cached data populated by existing auth/sync requests and user-triggered manual rechecks.
 * - Never performs automatic polling, background workers, timers, or extra API calls.
 * - Persists non-sensitive subscription metadata and notification history in the existing DataStore.
 */
class SubscriptionRepository(
    private val prefs: DataStore<Preferences>,
    private val json: Json,
    private val sourceFor: (ProviderEntity) -> PlaylistSource,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val storeKey = stringPreferencesKey("subscription_state_v1")
    private val storeMutex = Mutex()
    private val inFlightLock = Any()
    private val inFlightChecks = HashMap<Long, Deferred<RecheckResult>>()
    private val sessionDismissed = Collections.synchronizedSet(HashSet<String>())
    /** In-memory per-app-session suppression for confirmed-expired dialogues (resets on fresh launch). */
    private val sessionExpiredDismissed = Collections.synchronizedSet(HashSet<Long>())

    private val _checkingIds = MutableStateFlow<Set<Long>>(emptySet())
    val checkingIds: StateFlow<Set<Long>> = _checkingIds.asStateFlow()

    private val _recheckErrors = MutableStateFlow<Map<Long, String>>(emptyMap())
    val recheckErrors: StateFlow<Map<Long, String>> = _recheckErrors.asStateFlow()

    internal val storeFlow: Flow<PersistedSubscriptionStore> = prefs.data
        .map { decodeStore(it[storeKey]) }
        .distinctUntilChanged()

    val accounts: Flow<Map<Long, CachedSubscription>> = storeFlow
        .map { it.accounts }
        .distinctUntilChanged()

    val pendingRenewals: Flow<Map<Long, PendingRenewalNotification>> = storeFlow
        .map { it.pendingRenewals }
        .distinctUntilChanged()

    private fun decodeStore(raw: String?): PersistedSubscriptionStore {
        if (raw.isNullOrBlank()) return PersistedSubscriptionStore()
        return runCatching { json.decodeFromString(PersistedSubscriptionStore.serializer(), raw) }
            .getOrDefault(PersistedSubscriptionStore())
    }

    private suspend fun mutateStore(transform: (PersistedSubscriptionStore) -> PersistedSubscriptionStore): PersistedSubscriptionStore =
        storeMutex.withLock {
            var updated = PersistedSubscriptionStore()
            prefs.edit { p ->
                val current = decodeStore(p[storeKey])
                updated = transform(current)
                if (updated != current) {
                    p[storeKey] = json.encodeToString(PersistedSubscriptionStore.serializer(), updated)
                }
            }
            updated
        }

    /**
     * Captures and caches subscription information from an existing Xtream auth/sync/recheck response.
     * - Ignores incomplete or invalid-credentials responses without overwriting cached data.
     * - Detects valid extensions and genuine reactivations (requiring confirmed future expiry or unlimited access).
     * - Cancels outdated pending renewals if the account is shortened, cancelled, suspended, disabled, or expired.
     * - Replaces unshown pending renewals when a subsequent valid extension arrives.
     * Returns any newly queued/updated valid [PendingRenewalNotification], or null.
     */
    suspend fun recordServerAccount(
        providerId: Long,
        playlistName: String,
        fallbackUsername: String?,
        snapshot: XtreamAccountSnapshot,
    ): PendingRenewalNotification? {
        if (providerId <= 0L) return null
        val checkedAt = now()
        val info = snapshot.userInfo
        val statusTrimmed = info.status?.trim()?.takeIf { it.isNotEmpty() }
        val lowerStatus = statusTrimmed?.lowercase()
        val isRecognizedStatus = lowerStatus in RECOGNIZED_STATUSES
        if (info.auth != 1 && !isRecognizedStatus) {
            // Incomplete or invalid-credentials response: do not interpret as renewal, reactivation, or expiration.
            return null
        }
        val isInactive = lowerStatus in INACTIVE_STATUSES
        val serverConfirmedExpired = lowerStatus == "expired" ||
            (info.auth == 0 && !isInactive && snapshot.expiryKind == ExpiryKind.TIMESTAMP &&
                snapshot.expiryEpochMs != null && snapshot.expiryEpochMs <= checkedAt)

        val updatedAccount = CachedSubscription(
            providerId = providerId,
            playlistName = playlistName,
            username = info.username?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackUsername?.trim()?.takeIf { it.isNotEmpty() },
            rawStatus = statusTrimmed,
            auth = info.auth,
            expiryKind = snapshot.expiryKind,
            expiryEpochMs = snapshot.expiryEpochMs,
            maxConnections = info.maxConnections?.takeIf { it > 0 },
            activeConnections = info.activeConnections?.takeIf { it >= 0 },
            lastCheckedAtMs = checkedAt,
            serverConfirmedExpired = serverConfirmedExpired,
        )

        var queuedRenewal: PendingRenewalNotification? = null
        mutateStore { current ->
            val previous = current.accounts[providerId]
            val nextAccounts = current.accounts + (providerId to updatedAccount)
            var nextHistory = current.reminderHistory
            var nextPending = current.pendingRenewals
            val deliveredKey = current.deliveredRenewalKeys[providerId]
            val existingPending = current.pendingRenewals[providerId]

            val prevExpiry = previous?.expiryEpochMs
            val newExpiry = updatedAccount.expiryEpochMs
            if (prevExpiry != newExpiry) {
                nextHistory = nextHistory - providerId
                clearSessionDismissalsFor(providerId)
            }

            val hasActiveAccess = updatedAccount.hasConfirmedActiveAccess(checkedAt)
            val isShortenedTimestamp = previous != null &&
                previous.expiryKind == ExpiryKind.TIMESTAMP &&
                updatedAccount.expiryKind == ExpiryKind.TIMESTAMP &&
                prevExpiry != null &&
                newExpiry != null &&
                newExpiry < prevExpiry

            if (!hasActiveAccess) {
                // Account is expired, inactive/cancelled/suspended/disabled, has past expiry, or unknown expiry:
                // cancel any pending renewal notification and never fire a renewal/reactivation.
                nextPending = nextPending - providerId
            } else if (isShortenedTimestamp) {
                // Shortened expiry: cancel any pending renewal notification and never fire a renewal/reactivation.
                nextPending = nextPending - providerId
            } else if (previous != null) {
                val previousWasExpired = previous.serverConfirmedExpired ||
                    previous.isExplicitlyExpiredStatus ||
                    (previous.expiryKind == ExpiryKind.TIMESTAMP && prevExpiry != null && prevExpiry <= checkedAt)
                val previousWasInactive = previous.isInactiveStatus

                when {
                    previous.expiryKind == ExpiryKind.TIMESTAMP &&
                        updatedAccount.expiryKind == ExpiryKind.TIMESTAMP &&
                        prevExpiry != null &&
                        newExpiry != null &&
                        newExpiry > prevExpiry -> {
                        // Valid extension on an active account with a future expiry date.
                        // If an unacknowledged pending extension already exists, combine from its baseline so consecutive
                        // extensions replace the outdated pending notification with the latest expiry and cumulative length.
                        val baselinePrev = existingPending
                            ?.takeIf { it.kind == RenewalKind.EXTENDED && it.previousExpiryEpochMs != null && newExpiry > it.previousExpiryEpochMs }
                            ?.previousExpiryEpochMs
                            ?: prevExpiry
                        val baselineWasExpired = if (baselinePrev == prevExpiry) previousWasExpired else baselinePrev <= checkedAt
                        val dedupeKey = "EXT:$baselinePrev->$newExpiry"
                        val duration = SubscriptionCalculator.formatExtensionDuration(
                            previousExpiryEpochMs = baselinePrev,
                            newExpiryEpochMs = newExpiry,
                            detectedAtMs = checkedAt,
                            wasExpired = baselineWasExpired,
                            zone = zone(),
                        )
                        nextHistory = nextHistory - providerId
                        clearSessionDismissalsFor(providerId)
                        if (deliveredKey != dedupeKey && existingPending?.dedupeKey != dedupeKey) {
                            val notification = PendingRenewalNotification(
                                providerId = providerId,
                                playlistName = playlistName,
                                kind = RenewalKind.EXTENDED,
                                previousExpiryEpochMs = baselinePrev,
                                newExpiryEpochMs = newExpiry,
                                extensionLabel = duration,
                                dedupeKey = dedupeKey,
                            )
                            nextPending = nextPending + (providerId to notification)
                            queuedRenewal = notification
                        } else if (existingPending?.dedupeKey == dedupeKey && isPendingRenewalValid(existingPending, updatedAccount, checkedAt)) {
                            queuedRenewal = existingPending
                        }
                    }

                    (previousWasExpired || previousWasInactive) -> {
                        // Genuine reactivation: previously expired/inactive and now active with confirmed future expiry or unlimited.
                        val dedupeKey = "ACT:${newExpiry ?: -1L}:${updatedAccount.expiryKind.name}"
                        nextHistory = nextHistory - providerId
                        clearSessionDismissalsFor(providerId)
                        if (deliveredKey != dedupeKey && existingPending?.dedupeKey != dedupeKey) {
                            val notification = PendingRenewalNotification(
                                providerId = providerId,
                                playlistName = playlistName,
                                kind = RenewalKind.REACTIVATED,
                                previousExpiryEpochMs = prevExpiry,
                                newExpiryEpochMs = newExpiry,
                                extensionLabel = null,
                                dedupeKey = dedupeKey,
                            )
                            nextPending = nextPending + (providerId to notification)
                            queuedRenewal = notification
                        } else if (existingPending?.dedupeKey == dedupeKey && isPendingRenewalValid(existingPending, updatedAccount, checkedAt)) {
                            queuedRenewal = existingPending
                        }
                    }
                }
            }

            // Revalidate any remaining pending renewal against the latest cached subscription state.
            val candidatePending = nextPending[providerId]
            if (candidatePending != null && !isPendingRenewalValid(candidatePending, updatedAccount, checkedAt)) {
                nextPending = nextPending - providerId
                if (queuedRenewal == candidatePending) queuedRenewal = null
            }

            current.copy(
                accounts = nextAccounts,
                reminderHistory = nextHistory,
                pendingRenewals = nextPending,
            )
        }
        _recheckErrors.update { it - providerId }
        return queuedRenewal
    }

    /**
     * Validates that a persisted [PendingRenewalNotification] still matches the latest verified [cached]
     * subscription state at [nowMs].
     */
    internal fun isPendingRenewalValid(
        pending: PendingRenewalNotification,
        cached: CachedSubscription?,
        nowMs: Long,
    ): Boolean {
        if (cached == null) return false
        if (!cached.hasConfirmedActiveAccess(nowMs)) return false
        return when (pending.kind) {
            RenewalKind.EXTENDED -> {
                val cachedExp = cached.expiryEpochMs
                val pendingExp = pending.newExpiryEpochMs
                cached.expiryKind == ExpiryKind.TIMESTAMP &&
                    cachedExp != null &&
                    pendingExp != null &&
                    cachedExp == pendingExp &&
                    (pending.previousExpiryEpochMs == null || cachedExp > pending.previousExpiryEpochMs)
            }
            RenewalKind.REACTIVATED -> {
                when (cached.expiryKind) {
                    ExpiryKind.TIMESTAMP -> cached.expiryEpochMs != null && pending.newExpiryEpochMs == cached.expiryEpochMs
                    ExpiryKind.NO_EXPIRY -> pending.newExpiryEpochMs == null
                    ExpiryKind.UNKNOWN -> false
                }
            }
        }
    }

    /**
     * Manually triggers a single lightweight Xtream `player_api.php` account check for [provider].
     * Deduplicates simultaneous requests for the same playlist, uses the playlist's saved server URL,
     * and retains previously cached information on any failure.
     */
    suspend fun recheck(provider: ProviderEntity): RecheckResult {
        if (provider.type != ProviderType.XTREAM) {
            return RecheckResult.Failure(RecheckFailureKind.NOT_XTREAM, "Subscription check is only available for Xtream Codes playlists.")
        }
        val deferred: Deferred<RecheckResult>
        var startedByUs = false
        synchronized(inFlightLock) {
            val existing = inFlightChecks[provider.id]?.takeIf { it.isActive }
            if (existing != null) {
                deferred = existing
            } else {
                val created = scope.async(start = CoroutineStart.LAZY) {
                    performRecheck(provider)
                }
                inFlightChecks[provider.id] = created
                created.invokeOnCompletion {
                    synchronized(inFlightLock) {
                        if (inFlightChecks[provider.id] === created) inFlightChecks.remove(provider.id)
                    }
                    _checkingIds.update { it - provider.id }
                }
                _checkingIds.update { it + provider.id }
                deferred = created
                startedByUs = true
            }
        }
        if (startedByUs) deferred.start()
        return deferred.await()
    }

    private suspend fun performRecheck(provider: ProviderEntity): RecheckResult {
        val source = sourceFor(provider) as? XtreamSource
            ?: return RecheckResult.Failure(RecheckFailureKind.NOT_XTREAM, "Subscription check is only available for Xtream Codes playlists.")
        return try {
            val snapshot = source.fetchAccountDetails()
            val renewal = recordServerAccount(provider.id, provider.name, provider.username, snapshot)
            val cached = storeFlow.first().accounts[provider.id]
                ?: return RecheckResult.Failure(RecheckFailureKind.UNKNOWN, "Unable to verify subscription status right now.")
            RecheckResult.Success(cached, renewal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: XtreamAuthException) {
            // Never log credentials or overwrite cached subscription info on failure.
            runCatching { Log.w("Subscription", "Manual recheck rejected for provider ${provider.id} (${e::class.simpleName})") }
            val msg = e.message?.takeIf { it.isNotBlank() } ?: "Invalid username or password"
            _recheckErrors.update { it + (provider.id to msg) }
            RecheckResult.Failure(RecheckFailureKind.INVALID_CREDENTIALS, msg)
        } catch (e: Exception) {
            val isConn = isXtreamConnectionFailure(e)
            runCatching { Log.w("Subscription", "Manual recheck failed for provider ${provider.id} (${e::class.simpleName}, connection=$isConn)") }
            val msg = if (isConn) {
                "Unable to connect to the server to verify subscription status."
            } else {
                "Unable to verify subscription status right now."
            }
            _recheckErrors.update { it + (provider.id to msg) }
            RecheckResult.Failure(if (isConn) RecheckFailureKind.CONNECTION else RecheckFailureKind.UNKNOWN, msg)
        }
    }

    /**
     * Evaluates locally cached subscription state to pick at most one prompt to display on a browsing screen.
     * Revalidates and prunes any outdated pending renewal notifications immediately before returning.
     * Priority: valid pending renewal confirmations > confirmed expired (once per app session) > most urgent upcoming expiry reminder.
     * Makes zero network requests.
     */
    suspend fun nextPrompt(xtreamProviders: List<ProviderEntity>): SubscriptionPrompt? {
        if (xtreamProviders.isEmpty()) return null
        val nowMs = now()
        var store = storeFlow.first()
        val stalePending = store.pendingRenewals.filter { (id, pending) ->
            !isPendingRenewalValid(pending, store.accounts[id], nowMs)
        }
        if (stalePending.isNotEmpty()) {
            store = mutateStore { current ->
                val pruned = current.pendingRenewals.filterNot { (id, pending) ->
                    stalePending[id]?.dedupeKey == pending.dedupeKey &&
                        !isPendingRenewalValid(pending, current.accounts[id], nowMs)
                }
                if (pruned.size == current.pendingRenewals.size) current else current.copy(pendingRenewals = pruned)
            }
        }
        return selectPrompt(store, xtreamProviders, nowMs, zone())
    }

    internal fun selectPrompt(
        store: PersistedSubscriptionStore,
        xtreamProviders: List<ProviderEntity>,
        nowMs: Long,
        zoneId: ZoneId,
    ): SubscriptionPrompt? {
        val byId = xtreamProviders.associateBy { it.id }

        // 1. Validated renewal confirmations always take priority and replace stale expiry warnings.
        for (p in xtreamProviders) {
            val pending = store.pendingRenewals[p.id] ?: continue
            val cached = store.accounts[p.id]
            if (!isPendingRenewalValid(pending, cached, nowMs)) continue
            return SubscriptionPrompt.Renewed(pending.copy(playlistName = p.name))
        }

        // 2. Confirmed expired subscriptions (once per fresh app session while confirmed expired).
        for (p in xtreamProviders) {
            val cached = store.accounts[p.id] ?: continue
            val eval = SubscriptionCalculator.evaluate(cached, nowMs, zoneId)
            val bucket = eval.reminderBucketKey ?: continue
            if (eval.health != SubscriptionHealth.EXPIRED) continue
            if (p.id in sessionExpiredDismissed) continue
            return SubscriptionPrompt.Expired(
                providerId = p.id,
                playlistName = p.name,
                username = cached.username ?: p.username,
                expiryEpochMs = cached.expiryEpochMs,
                bucketKey = bucket,
            )
        }

        // 3. Approaching expiry reminders (most urgent remaining duration first).
        val candidates = byId.values.mapNotNull { p ->
            val cached = store.accounts[p.id] ?: return@mapNotNull null
            val expiry = cached.expiryEpochMs ?: return@mapNotNull null
            val eval = SubscriptionCalculator.evaluate(cached, nowMs, zoneId)
            val bucket = eval.reminderBucketKey ?: return@mapNotNull null
            if (eval.health != SubscriptionHealth.EXPIRING_SOON) return@mapNotNull null
            if (isReminderAlreadyHandled(store, p.id, expiry, bucket)) return@mapNotNull null
            expiry to SubscriptionPrompt.ExpiringSoon(
                providerId = p.id,
                playlistName = p.name,
                username = cached.username ?: p.username,
                expiryEpochMs = expiry,
                daysRemaining = eval.daysRemaining,
                hoursRemaining = eval.hoursRemaining,
                bucketKey = bucket,
            )
        }
        return candidates.minByOrNull { it.first }?.second
    }

    private fun isReminderAlreadyHandled(
        store: PersistedSubscriptionStore,
        providerId: Long,
        expiryEpochMs: Long,
        bucketKey: String,
    ): Boolean {
        val sessionKey = "$providerId:$expiryEpochMs:$bucketKey"
        if (sessionKey in sessionDismissed) return true
        val history = store.reminderHistory[providerId] ?: return false
        return history.expiryEpochMs == expiryEpochMs && bucketKey in history.shownBuckets
    }

    /**
     * Records dismissal/acknowledgement of a shown subscription prompt.
     * - Renewed: ignores stale acknowledgements so dismissing an older notification never removes a newer pending renewal.
     * - Expired: suppresses for the remainder of the current app session only (not persisted across restarts).
     * - ExpiringSoon: persists reminder history only if the cached expiry date still matches.
     */
    suspend fun acknowledgePrompt(prompt: SubscriptionPrompt) {
        when (prompt) {
            is SubscriptionPrompt.Renewed -> {
                mutateStore { current ->
                    val latestPending = current.pendingRenewals[prompt.providerId]
                    if (latestPending == null || latestPending.dedupeKey != prompt.notification.dedupeKey) {
                        // Stale acknowledgement: protect any newer pending renewal and keep deliveredRenewalKeys intact.
                        current
                    } else {
                        current.copy(
                            pendingRenewals = current.pendingRenewals - prompt.providerId,
                            deliveredRenewalKeys = current.deliveredRenewalKeys + (prompt.providerId to prompt.notification.dedupeKey),
                        )
                    }
                }
            }
            is SubscriptionPrompt.ExpiringSoon -> {
                sessionDismissed += "${prompt.providerId}:${prompt.expiryEpochMs}:${prompt.bucketKey}"
                mutateStore { current ->
                    val latestExpiry = current.accounts[prompt.providerId]?.expiryEpochMs
                    if (latestExpiry != prompt.expiryEpochMs) {
                        // Stale reminder dismissal after expiry already changed: do not pollute new reminder history.
                        return@mutateStore current
                    }
                    val existing = current.reminderHistory[prompt.providerId]
                    val buckets = if (existing != null && existing.expiryEpochMs == prompt.expiryEpochMs) {
                        existing.shownBuckets + prompt.bucketKey
                    } else {
                        setOf(prompt.bucketKey)
                    }
                    current.copy(
                        reminderHistory = current.reminderHistory + (prompt.providerId to ReminderHistory(prompt.expiryEpochMs, buckets)),
                    )
                }
            }
            is SubscriptionPrompt.Expired -> {
                // Suppress for the remainder of this app session only; a fresh launch will notify once while still expired.
                sessionExpiredDismissed += prompt.providerId
            }
        }
    }

    /** Removes cached subscription data and reminder history when a playlist is deleted. */
    suspend fun removeProvider(providerId: Long) {
        clearSessionDismissalsFor(providerId)
        _recheckErrors.update { it - providerId }
        mutateStore { current ->
            current.copy(
                accounts = current.accounts - providerId,
                reminderHistory = current.reminderHistory - providerId,
                pendingRenewals = current.pendingRenewals - providerId,
                deliveredRenewalKeys = current.deliveredRenewalKeys - providerId,
            )
        }
    }

    private fun clearSessionDismissalsFor(providerId: Long) {
        val prefix = "$providerId:"
        synchronized(sessionDismissed) {
            sessionDismissed.removeAll { it.startsWith(prefix) }
        }
        sessionExpiredDismissed.remove(providerId)
    }

    companion object {
        private val INACTIVE_STATUSES = setOf("disabled", "banned", "suspended", "inactive", "cancelled", "canceled")
        private val RECOGNIZED_STATUSES = INACTIVE_STATUSES + setOf("active", "expired")
    }
}
