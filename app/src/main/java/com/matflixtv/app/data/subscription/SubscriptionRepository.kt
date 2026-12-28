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
    private data class ExpectedAccount(
        val username: String?,
        val serverKey: String?,
        val generation: Long,
    )

    private val storeKey = stringPreferencesKey("subscription_state_v1")
    private val storeMutex = Mutex()
    private val inFlightLock = Any()
    private val inFlightChecks = HashMap<Long, Pair<Long, Deferred<RecheckResult>>>()
    private val accountGenerations = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val expectedAccounts = java.util.concurrent.ConcurrentHashMap<Long, ExpectedAccount>()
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

    /** Current monotonic account generation for [providerId], used to ignore delayed responses from prior credentials. */
    fun currentAccountGeneration(providerId: Long): Long = accountGenerations[providerId] ?: 0L

    /**
     * Marks the start of a playlist credential/server edit so any in-flight check or delayed response
     * belonging to the old credentials cannot overwrite the new account (and vice versa if rolled back).
     * Never clears existing cached subscription data before the new account succeeds.
     */
    fun beginAccountEdit(providerId: Long, newUsername: String?, newServerUrl: String?): Long {
        val nextGen = (accountGenerations[providerId] ?: 0L) + 1L
        accountGenerations[providerId] = nextGen
        expectedAccounts[providerId] = ExpectedAccount(
            username = newUsername?.trim()?.takeIf { it.isNotEmpty() },
            serverKey = normalizeSubscriptionServerKey(newServerUrl),
            generation = nextGen,
        )
        synchronized(inFlightLock) {
            inFlightChecks.remove(providerId)?.second?.cancel()
        }
        _checkingIds.update { it - providerId }
        return nextGen
    }

    /** Restores the previous account expectation if a playlist edit failed and was rolled back. */
    fun rollbackAccountEdit(providerId: Long, restoredUsername: String?, restoredServerUrl: String?): Long {
        val nextGen = (accountGenerations[providerId] ?: 0L) + 1L
        accountGenerations[providerId] = nextGen
        expectedAccounts[providerId] = ExpectedAccount(
            username = restoredUsername?.trim()?.takeIf { it.isNotEmpty() },
            serverKey = normalizeSubscriptionServerKey(restoredServerUrl),
            generation = nextGen,
        )
        return nextGen
    }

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
     * - Ignores incomplete, invalid-credentials, or stale responses from a superseded account generation.
     * - Ties expiry comparison strictly to account continuity (case-sensitive username + normalised server identity).
     * - Switching to a different account establishes a fresh baseline without firing extension/reactivation notices
     *   and clears previous pending renewals, delivered keys, and reminder history for that playlist slot.
     * - Password-only changes on the same account preserve the baseline so genuine renewals still work normally.
     * - Legacy cached records lacking username identity establish a baseline safely without false extension alerts.
     */
    suspend fun recordServerAccount(
        providerId: Long,
        playlistName: String,
        fallbackUsername: String?,
        snapshot: XtreamAccountSnapshot,
        serverUrl: String? = null,
        expectedGeneration: Long? = null,
    ): PendingRenewalNotification? {
        if (providerId <= 0L) return null
        val currentGen = accountGenerations[providerId] ?: 0L
        if (expectedGeneration != null && expectedGeneration != currentGen) {
            return null
        }

        val checkedAt = now()
        val info = snapshot.userInfo
        val statusTrimmed = info.status?.trim()?.takeIf { it.isNotEmpty() }
        val lowerStatus = statusTrimmed?.lowercase()
        val isRecognizedStatus = lowerStatus in RECOGNIZED_STATUSES
        if (info.auth != 1 && !isRecognizedStatus) {
            // Incomplete or invalid-credentials response: do not interpret as renewal, reactivation, or expiration.
            return null
        }

        val resolvedUsername = info.username?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackUsername?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedServerKey = normalizeSubscriptionServerKey(serverUrl)

        val expected = expectedAccounts[providerId]
        if (expected != null) {
            if (expectedGeneration != null && expectedGeneration != expected.generation) {
                return null
            }
            if (expected.username != null && resolvedUsername != null && expected.username != resolvedUsername) {
                return null
            }
            if (expected.serverKey != null && resolvedServerKey != null && expected.serverKey != resolvedServerKey) {
                return null
            }
        }

        val isInactive = lowerStatus in INACTIVE_STATUSES
        val serverConfirmedExpired = lowerStatus == "expired" ||
            (info.auth == 0 && !isInactive && snapshot.expiryKind == ExpiryKind.TIMESTAMP &&
                snapshot.expiryEpochMs != null && snapshot.expiryEpochMs <= checkedAt)

        val updatedAccount = CachedSubscription(
            providerId = providerId,
            playlistName = playlistName,
            username = resolvedUsername,
            serverKey = resolvedServerKey,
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
        var ignoredAsStale = false
        mutateStore { current ->
            // Re-check generation inside storeMutex to guard against races during suspend points.
            val latestGen = accountGenerations[providerId] ?: 0L
            if (expectedGeneration != null && expectedGeneration != latestGen) {
                ignoredAsStale = true
                return@mutateStore current
            }

            val previous = current.accounts[providerId]
            val continuity = if (previous == null) {
                AccountContinuity.LEGACY_UNKNOWN
            } else {
                classifyAccountContinuity(
                    previousUsername = previous.username,
                    previousServerKey = previous.serverKey,
                    newUsername = updatedAccount.username,
                    newServerKey = updatedAccount.serverKey,
                )
            }

            val nextAccounts = current.accounts + (providerId to updatedAccount)
            var nextHistory = current.reminderHistory
            var nextPending = current.pendingRenewals
            var nextDelivered = current.deliveredRenewalKeys

            if (continuity == AccountContinuity.ACCOUNT_CHANGED) {
                // Different subscriber account on the same playlist slot: establish a clean baseline without
                // comparing expiry dates or triggering extension/reactivation notifications.
                nextHistory = nextHistory - providerId
                nextPending = nextPending - providerId
                nextDelivered = nextDelivered - providerId
                clearSessionDismissalsFor(providerId)
                return@mutateStore current.copy(
                    accounts = nextAccounts,
                    reminderHistory = nextHistory,
                    pendingRenewals = nextPending,
                    deliveredRenewalKeys = nextDelivered,
                )
            }

            if (continuity == AccountContinuity.LEGACY_UNKNOWN) {
                // First observation or legacy cache lacking account identity: establish baseline safely
                // without false extension or reactivation notifications.
                if (previous != null && previous.expiryEpochMs != updatedAccount.expiryEpochMs) {
                    nextHistory = nextHistory - providerId
                    clearSessionDismissalsFor(providerId)
                }
                val existingPending = nextPending[providerId]
                if (existingPending != null && !isPendingRenewalValid(existingPending, updatedAccount, checkedAt)) {
                    nextPending = nextPending - providerId
                }
                return@mutateStore current.copy(
                    accounts = nextAccounts,
                    reminderHistory = nextHistory,
                    pendingRenewals = nextPending,
                    deliveredRenewalKeys = nextDelivered,
                )
            }

            // Confirmed SAME_ACCOUNT continuity (including password-only updates on the same username/server).
            val deliveredKey = nextDelivered[providerId]
            val existingPending = nextPending[providerId]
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
                nextPending = nextPending - providerId
            } else if (isShortenedTimestamp) {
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
                        val baselinePrev = existingPending
                            ?.takeIf {
                                it.kind == RenewalKind.EXTENDED &&
                                    it.previousExpiryEpochMs != null &&
                                    newExpiry > it.previousExpiryEpochMs &&
                                    pendingMatchesAccount(it, updatedAccount)
                            }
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
                                username = updatedAccount.username,
                                serverKey = updatedAccount.serverKey,
                            )
                            nextPending = nextPending + (providerId to notification)
                            queuedRenewal = notification
                        } else if (existingPending?.dedupeKey == dedupeKey && isPendingRenewalValid(existingPending, updatedAccount, checkedAt)) {
                            queuedRenewal = existingPending
                        }
                    }

                    (previousWasExpired || previousWasInactive) -> {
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
                                username = updatedAccount.username,
                                serverKey = updatedAccount.serverKey,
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
                deliveredRenewalKeys = nextDelivered,
            )
        }
        if (!ignoredAsStale) {
            _recheckErrors.update { it - providerId }
        }
        return if (ignoredAsStale) null else queuedRenewal
    }

    private fun pendingMatchesAccount(
        pending: PendingRenewalNotification,
        cached: CachedSubscription,
    ): Boolean {
        val pendingUser = pending.username?.trim()?.takeIf { it.isNotEmpty() }
        val cachedUser = cached.username?.trim()?.takeIf { it.isNotEmpty() }
        if (pendingUser != null && cachedUser != null && pendingUser != cachedUser) return false
        val pendingServer = normalizeSubscriptionServerKey(pending.serverKey)
        val cachedServer = normalizeSubscriptionServerKey(cached.serverKey)
        if (pendingServer != null && cachedServer != null && pendingServer != cachedServer) return false
        return true
    }

    private fun cachedMatchesProvider(
        cached: CachedSubscription,
        provider: ProviderEntity,
    ): Boolean {
        val cachedUser = cached.username?.trim()?.takeIf { it.isNotEmpty() }
        val provUser = provider.username?.trim()?.takeIf { it.isNotEmpty() }
        if (cachedUser != null && provUser != null && cachedUser != provUser) return false
        val cachedServer = normalizeSubscriptionServerKey(cached.serverKey)
        val provServer = normalizeSubscriptionServerKey(provider.url)
        if (cachedServer != null && provServer != null && cachedServer != provServer) return false
        return true
    }

    /**
     * Validates that a persisted [PendingRenewalNotification] still matches the latest verified [cached]
     * subscription state and account identity at [nowMs].
     */
    internal fun isPendingRenewalValid(
        pending: PendingRenewalNotification,
        cached: CachedSubscription?,
        nowMs: Long,
    ): Boolean {
        if (cached == null) return false
        if (!pendingMatchesAccount(pending, cached)) return false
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
     * Deduplicates simultaneous requests for the same playlist and account generation, uses the playlist's
     * saved server URL, and retains previously cached information on any failure.
     */
    suspend fun recheck(provider: ProviderEntity): RecheckResult {
        if (provider.type != ProviderType.XTREAM) {
            return RecheckResult.Failure(RecheckFailureKind.NOT_XTREAM, "Subscription check is only available for Xtream Codes playlists.")
        }
        val gen = currentAccountGeneration(provider.id)
        val deferred: Deferred<RecheckResult>
        var startedByUs = false
        synchronized(inFlightLock) {
            val existing = inFlightChecks[provider.id]?.takeIf { it.first == gen && it.second.isActive }?.second
            if (existing != null) {
                deferred = existing
            } else {
                val created = scope.async(start = CoroutineStart.LAZY) {
                    performRecheck(provider, gen)
                }
                inFlightChecks[provider.id] = gen to created
                created.invokeOnCompletion {
                    synchronized(inFlightLock) {
                        if (inFlightChecks[provider.id]?.second === created) inFlightChecks.remove(provider.id)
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

    private suspend fun performRecheck(provider: ProviderEntity, expectedGen: Long): RecheckResult {
        val source = sourceFor(provider) as? XtreamSource
            ?: return RecheckResult.Failure(RecheckFailureKind.NOT_XTREAM, "Subscription check is only available for Xtream Codes playlists.")
        return try {
            val snapshot = source.fetchAccountDetails()
            val renewal = recordServerAccount(
                providerId = provider.id,
                playlistName = provider.name,
                fallbackUsername = provider.username,
                snapshot = snapshot,
                serverUrl = provider.url,
                expectedGeneration = expectedGen,
            )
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
            val cached = store.accounts[p.id] ?: continue
            if (!cachedMatchesProvider(cached, p)) continue
            if (!isPendingRenewalValid(pending, cached, nowMs)) continue
            return SubscriptionPrompt.Renewed(pending.copy(playlistName = p.name))
        }

        // 2. Confirmed expired subscriptions (once per fresh app session while confirmed expired).
        for (p in xtreamProviders) {
            val cached = store.accounts[p.id] ?: continue
            if (!cachedMatchesProvider(cached, p)) continue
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
            if (!cachedMatchesProvider(cached, p)) return@mapNotNull null
            val expiry = cached.expiryEpochMs ?: return@mapNotNull null
            val eval = SubscriptionCalculator.evaluate(cached, nowMs, zoneId)
            val bucket = eval.reminderBucketKey ?: return@mapNotNull null
            if (eval.health != SubscriptionHealth.EXPIRING_SOON) return@mapNotNull null
            if (isReminderAlreadyHandled(store, p.id, cached, expiry, bucket)) return@mapNotNull null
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
        cached: CachedSubscription,
        expiryEpochMs: Long,
        bucketKey: String,
    ): Boolean {
        val sessionKey = "$providerId:${cached.username.orEmpty()}:$expiryEpochMs:$bucketKey"
        if (sessionKey in sessionDismissed) return true
        val history = store.reminderHistory[providerId] ?: return false
        if (history.username != null && cached.username != null && history.username != cached.username) return false
        if (history.serverKey != null && cached.serverKey != null && history.serverKey != cached.serverKey) return false
        return history.expiryEpochMs == expiryEpochMs && bucketKey in history.shownBuckets
    }

    /**
     * Records dismissal/acknowledgement of a shown subscription prompt.
     * - Renewed: ignores stale acknowledgements so dismissing an older notification never removes a newer pending renewal.
     * - Expired: suppresses for the remainder of the current app session only (not persisted across restarts).
     * - ExpiringSoon: persists reminder history only if the cached expiry date and account still match.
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
                sessionDismissed += "${prompt.providerId}:${prompt.username.orEmpty()}:${prompt.expiryEpochMs}:${prompt.bucketKey}"
                mutateStore { current ->
                    val cached = current.accounts[prompt.providerId]
                    if (cached == null || cached.expiryEpochMs != prompt.expiryEpochMs) {
                        // Stale reminder dismissal after expiry already changed: do not pollute new reminder history.
                        return@mutateStore current
                    }
                    if (prompt.username != null && cached.username != null && prompt.username.trim() != cached.username.trim()) {
                        return@mutateStore current
                    }
                    val existing = current.reminderHistory[prompt.providerId]
                    val sameAccountHistory = existing != null &&
                        existing.expiryEpochMs == prompt.expiryEpochMs &&
                        (existing.username == null || cached.username == null || existing.username == cached.username)
                    val buckets = if (sameAccountHistory) {
                        existing!!.shownBuckets + prompt.bucketKey
                    } else {
                        setOf(prompt.bucketKey)
                    }
                    current.copy(
                        reminderHistory = current.reminderHistory + (
                            prompt.providerId to ReminderHistory(
                                expiryEpochMs = prompt.expiryEpochMs,
                                shownBuckets = buckets,
                                username = cached.username,
                                serverKey = cached.serverKey,
                            )
                        ),
                    )
                }
            }
            is SubscriptionPrompt.Expired -> {
                // Suppress for the remainder of this app session only; a fresh launch will notify once while still expired.
                sessionExpiredDismissed += prompt.providerId
            }
        }
    }

    /**
     * Consolidates cached subscription state when duplicate Xtream providers ([duplicateIds]) are merged
     * into [canonicalId]. Preserves the freshest valid expiry/account record and already-shown reminder
     * history, removes duplicate entries, and never synthesises false renewal or expiry notifications.
     */
    suspend fun consolidateProviders(
        canonicalId: Long,
        duplicateIds: List<Long>,
        canonicalName: String,
    ) {
        val dupSet = duplicateIds.filter { it != canonicalId }.toSet()
        if (dupSet.isEmpty()) return
        dupSet.forEach { dupId ->
            accountGenerations.remove(dupId)
            expectedAccounts.remove(dupId)
            synchronized(inFlightLock) {
                inFlightChecks.remove(dupId)?.second?.cancel()
            }
            clearSessionDismissalsFor(dupId)
            _recheckErrors.update { it - dupId }
        }
        val nowMs = now()
        mutateStore { current ->
            val involvedIds = listOf(canonicalId) + dupSet.sorted()
            val candidateAccounts = involvedIds.mapNotNull { current.accounts[it] }
            val chosenAccount = candidateAccounts
                .maxWithOrNull(
                    compareBy<CachedSubscription>(
                        { it.expiryKind != ExpiryKind.UNKNOWN },
                        { it.expiryEpochMs != null || it.expiryKind == ExpiryKind.NO_EXPIRY },
                        { it.lastCheckedAtMs },
                        { it.providerId == canonicalId },
                    ),
                )
                ?.copy(providerId = canonicalId, playlistName = canonicalName)

            val chosenExpiry = chosenAccount?.expiryEpochMs
            val matchingHistories = involvedIds
                .mapNotNull { current.reminderHistory[it] }
                .filter { h -> chosenExpiry == null || h.expiryEpochMs == chosenExpiry }
            val mergedHistory = if (matchingHistories.isNotEmpty()) {
                val base = matchingHistories.firstOrNull { it.expiryEpochMs == chosenExpiry } ?: matchingHistories.first()
                ReminderHistory(
                    expiryEpochMs = base.expiryEpochMs,
                    shownBuckets = matchingHistories.flatMapTo(LinkedHashSet()) { it.shownBuckets },
                    username = chosenAccount?.username ?: base.username,
                    serverKey = chosenAccount?.serverKey ?: base.serverKey,
                )
            } else {
                current.reminderHistory[canonicalId]
            }

            val retainedPending = current.pendingRenewals[canonicalId]
                ?.takeIf { isPendingRenewalValid(it, chosenAccount, nowMs) }
                ?.copy(providerId = canonicalId, playlistName = canonicalName)

            val retainedDelivered = current.deliveredRenewalKeys[canonicalId]
                ?: dupSet.sorted().firstNotNullOfOrNull { current.deliveredRenewalKeys[it] }

            var nextAccounts = current.accounts - dupSet
            if (chosenAccount != null) nextAccounts = nextAccounts + (canonicalId to chosenAccount)

            var nextHistory = current.reminderHistory - dupSet
            if (mergedHistory != null) nextHistory = nextHistory + (canonicalId to mergedHistory)

            var nextPending = current.pendingRenewals - dupSet - canonicalId
            if (retainedPending != null) nextPending = nextPending + (canonicalId to retainedPending)

            var nextDelivered = current.deliveredRenewalKeys - dupSet
            if (retainedDelivered != null) nextDelivered = nextDelivered + (canonicalId to retainedDelivered)

            current.copy(
                accounts = nextAccounts,
                reminderHistory = nextHistory,
                pendingRenewals = nextPending,
                deliveredRenewalKeys = nextDelivered,
            )
        }
    }

    /** Removes cached subscription data and reminder history when a playlist is deleted. */
    suspend fun removeProvider(providerId: Long) {
        accountGenerations.remove(providerId)
        expectedAccounts.remove(providerId)
        synchronized(inFlightLock) {
            inFlightChecks.remove(providerId)?.second?.cancel()
        }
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
