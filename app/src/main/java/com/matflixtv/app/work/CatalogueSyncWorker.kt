package com.matflixtv.app.work

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.repo.xtreamAccountKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** On launch and every Update playlists / media servers every hours (the shorter): re-syncs catalogues that old, then rematches their EPG links. */
class CatalogueSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // The launch run and the periodic one may start together: serialize them and skip if nothing is due.
    override suspend fun doWork(): Result = running.withLock {
        work()
    }

    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo {
        val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    CHANNEL,
                    applicationContext.getString(com.matflixtv.app.R.string.sync_channel_name),
                    android.app.NotificationManager.IMPORTANCE_MIN,
                ),
            )
        }
        @Suppress("DEPRECATION")
        val n = (if (Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(applicationContext, CHANNEL)
        } else {
            android.app.Notification.Builder(applicationContext)
        })
            .setSmallIcon(com.matflixtv.app.R.drawable.ic_tab_recordings)
            .setContentTitle(applicationContext.getString(com.matflixtv.app.R.string.sync_notification))
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            androidx.work.ForegroundInfo(
                NOTIFICATION_ID,
                n,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            androidx.work.ForegroundInfo(NOTIFICATION_ID, n)
        }
    }

    /**
     * Promotes to foreground only after confirming sync work is due.
     * On Android 12+ background starts or restricted states, FGS promotion may be rejected by the OS;
     * we log and continue gracefully as a normal worker without crashing or swallowing cancellation.
     * Returns true when the worker was promoted to foreground.
     */
    private suspend fun promoteToForegroundSafely(): Boolean {
        return try {
            setForeground(getForegroundInfo())
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val isStartNotAllowed = Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException
            if (isStartNotAllowed || e is IllegalStateException || e is SecurityException) {
                Log.i(TAG, "Continuing catalogue sync without foreground service: ${e::class.simpleName}")
            } else {
                Log.w(TAG, "Foreground promotion failed for catalogue sync: ${e::class.simpleName}")
            }
            false
        }
    }

    private suspend fun work(): Result {
        val c = (applicationContext as IptvApp).container
        c.awaitStartupMaintenance()
        if (c.duplicatePlaylistRecovery.hasPendingJournal()) {
            runCatching { c.duplicatePlaylistRecovery.runOnce() }
            if (c.duplicatePlaylistRecovery.hasPendingJournal()) {
                Log.w(TAG, "Catalogue sync deferred: duplicate playlist recovery journal still pending")
                return Result.retry()
            }
        }
        val isLaunch = inputData.getBoolean(KEY_ON_LAUNCH, false)
        val s = c.settings.settings.first()
        c.stremioSession.ensureLoaded()
        val nowMs = System.currentTimeMillis()
        val allProviders = c.db.providerDao().all()
        val needsStremioRefresh = !c.settings.isStremioCatalogMembershipRefreshDone()
        val enabledStremioIds = allProviders
            .filter { it.enabled && it.type == com.matflixtv.app.data.db.ProviderType.STREMIO }
            .map { it.id }
            .toSet()
        val due = providersDueForSync(
            providers = allProviders,
            isLaunch = isLaunch,
            mediaServerUpdateOnStart = s.mediaServerUpdateOnStart,
            playlistUpdateHours = s.playlistUpdateHours,
            serverUpdateHours = s.serverUpdateHours,
            nowMs = nowMs,
            isSyncing = { id -> c.providerRepository.isSyncing(id) },
            isAuthInvalidated = { p ->
                p.type == com.matflixtv.app.data.db.ProviderType.STREMIO &&
                    c.stremioSession.isInvalidated(p.id, p.password.orEmpty())
            },
            forceStremioRefresh = needsStremioRefresh,
        )
        // Never start a foreground service when there is no due work — avoids short-lived FGS races
        // (ForegroundServiceDidNotStartInTimeException) and unnecessary wakeups.
        if (due.isEmpty()) {
            Log.i(TAG, "Catalogue sync skipped: no enabled providers due (launch=$isLaunch)")
            return Result.success()
        }

        // Space back-to-back foreground catalogue jobs so WorkManager's previous SystemForegroundService
        // has finished tearing down before we request a new foreground promotion (avoids FGS start races).
        // Zero delay on cold first launch (lastForegroundEndedAtMs == 0).
        awaitForegroundCooldownIfNeeded()

        // #196: promote to foreground only when real sync work is about to run, so long catalogues aren't cut off at 10 min.
        val promotedToForeground = promoteToForegroundSafely()

        var failed = false
        var iptvSynced = false
        val syncedStremioIds = HashSet<Long>()
        try {
            for (candidate in due) {
                val p = candidate.provider
                if (c.providerRepository.isSyncing(p.id)) {
                    Log.i(TAG, "Skipping background sync for provider ${p.id}: sync already in progress")
                    continue
                }
                val isStremio = p.type == com.matflixtv.app.data.db.ProviderType.STREMIO
                if (isStremio && c.stremioSession.isInvalidated(p.id, p.password.orEmpty())) {
                    Log.i(TAG, "Skipping background sync for Stremio provider ${p.id}: session expired")
                    continue
                }
                val sessionHandle = if (isStremio) {
                    c.stremioSession.captureSession(p.id, p.password.orEmpty())
                } else {
                    null
                }
                try {
                    val res = if (candidate.forceOnLaunch) {
                        c.providerRepository.syncNow(p.id)
                    } else {
                        c.providerRepository.syncIfStale(p.id, candidate.maxAge)
                    }
                    if (isStremio && res != null) {
                        if (res.isComplete) {
                            syncedStremioIds += p.id
                        } else {
                            Log.w(TAG, "Stremio catalogue sync incomplete for provider ${p.id} (incompleteCatalogs=${res.incompleteCatalogs}); retaining recovery flag for next scheduled refresh")
                        }
                    }
                    if (res != null && !p.type.mediaServer) {
                        c.epgMatcher.rematch(p.id)
                        iptvSynced = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (isStremio) {
                        val outcome = handleBackgroundStremioSyncError(
                            provider = p,
                            error = e,
                            sessionManager = c.stremioSession,
                            fallbackAllowed = s.allowStremioAddonFallback,
                            expectedGeneration = sessionHandle?.generation,
                            confirmAuth = { key -> c.stremioAuth.userIdentity(key) },
                        )
                        when (outcome) {
                            com.matflixtv.app.data.source.StremioAuthConfirmOutcome.AUTO_RECONNECTED -> {
                                Log.i(TAG, "Catalogue sync recovered Stremio session for provider ${p.id}; retrying sync once")
                                try {
                                    val retryRes = if (candidate.forceOnLaunch) {
                                        c.providerRepository.syncNow(p.id)
                                    } else {
                                        c.providerRepository.syncIfStale(p.id, candidate.maxAge)
                                    }
                                    if (retryRes != null) {
                                        if (retryRes.isComplete) {
                                            syncedStremioIds += p.id
                                        } else {
                                            Log.w(TAG, "Stremio catalogue sync retry incomplete for provider ${p.id} (incompleteCatalogs=${retryRes.incompleteCatalogs}); retaining recovery flag for next scheduled refresh")
                                        }
                                    }
                                } catch (retryErr: CancellationException) {
                                    throw retryErr
                                } catch (retryErr: Throwable) {
                                    failed = true
                                    Log.w(TAG, "Catalogue sync retry failed after Stremio recovery for provider ${p.id} error=${retryErr::class.simpleName}")
                                }
                            }
                            com.matflixtv.app.data.source.StremioAuthConfirmOutcome.CONFIRMED_EXPIRED ->
                                Log.w(TAG, "Catalogue sync halted for Stremio provider ${p.id}: session confirmed expired")
                            com.matflixtv.app.data.source.StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN ->
                                Log.i(TAG, "Catalogue sync error ignored for Stremio provider ${p.id}: superseded session")
                            else -> {
                                failed = true
                                Log.w(TAG, "Catalogue sync failed for Stremio provider ${p.id} outcome=$outcome error=${e::class.simpleName}")
                            }
                        }
                    } else {
                        failed = true
                        Log.w(TAG, "Catalogue sync failed for provider ${p.id} error=${e::class.simpleName}")
                    }
                }
            }
            if (needsStremioRefresh && enabledStremioIds.isNotEmpty() && syncedStremioIds.containsAll(enabledStremioIds)) {
                c.settings.markStremioCatalogMembershipRefreshDone()
            }
            if (iptvSynced && c.settings.settings.first().epgUpdateOnPlaylistChange) {
                EpgRefreshWorker.runNow(applicationContext, automatic = true)
            }
        } finally {
            if (promotedToForeground) {
                markForegroundEnded()
            }
        }
        return when {
            !failed -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> Result.failure()
        }
    }

    internal data class SyncCandidate(
        val provider: ProviderEntity,
        val forceOnLaunch: Boolean,
        val maxAge: Duration,
    )

    companion object {
        const val TAG = "MatflixSync"
        const val KEY_ON_LAUNCH = "on_launch"
        private const val MAX_RETRIES = 2
        private const val CHANNEL = "playlist-update"
        private const val NOTIFICATION_ID = 2 // RecordingService uses 1
        internal const val FOREGROUND_COOLDOWN_MS = 1_500L
        private val running = kotlinx.coroutines.sync.Mutex()
        private val lastForegroundEndedAtMs = AtomicLong(0L)

        internal fun isBusy(): Boolean = running.isLocked

        internal fun remainingForegroundCooldownMs(
            nowElapsedMs: Long = SystemClock.elapsedRealtime(),
            cooldownMs: Long = FOREGROUND_COOLDOWN_MS,
        ): Long {
            val ended = lastForegroundEndedAtMs.get()
            if (ended <= 0L) return 0L
            val elapsed = (nowElapsedMs - ended).coerceAtLeast(0L)
            return (cooldownMs - elapsed).coerceAtLeast(0L)
        }

        internal suspend fun awaitForegroundCooldownIfNeeded(
            nowElapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
            cooldownMs: Long = FOREGROUND_COOLDOWN_MS,
            sleep: suspend (Long) -> Unit = { delay(it) },
        ): Long {
            val waitMs = remainingForegroundCooldownMs(nowElapsedMs(), cooldownMs)
            if (waitMs > 0L) sleep(waitMs)
            return waitMs
        }

        internal fun markForegroundEnded(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
            lastForegroundEndedAtMs.set(nowElapsedMs.coerceAtLeast(1L))
        }

        internal fun resetForegroundCooldownForTests() {
            lastForegroundEndedAtMs.set(0L)
        }

        internal fun shouldForceMediaServerSyncOnLaunch(
            isMediaServer: Boolean,
            isLaunch: Boolean,
            mediaServerUpdateOnStart: Boolean,
        ): Boolean = isMediaServer && isLaunch && mediaServerUpdateOnStart

        /**
         * Determines which enabled providers are actually due for catalogue sync right now.
         * Used BEFORE calling [setForeground] so idle runs never spin up a foreground service.
         */
        internal fun providersDueForSync(
            providers: List<ProviderEntity>,
            isLaunch: Boolean,
            mediaServerUpdateOnStart: Boolean,
            playlistUpdateHours: Int,
            serverUpdateHours: Int,
            nowMs: Long,
            isSyncing: (Long) -> Boolean,
            isAuthInvalidated: (ProviderEntity) -> Boolean = { false },
            forceStremioRefresh: Boolean = false,
        ): List<SyncCandidate> {
            val seenXtream = HashSet<com.matflixtv.app.data.repo.XtreamAccountKey>()
            return providers.mapNotNull { p ->
                if (!p.enabled || isSyncing(p.id) || isAuthInvalidated(p)) return@mapNotNull null
                val xtreamKey = p.xtreamAccountKey()
                if (xtreamKey != null && !seenXtream.add(xtreamKey)) return@mapNotNull null
                val forceStremio = forceStremioRefresh && p.type == com.matflixtv.app.data.db.ProviderType.STREMIO
                val forceOnLaunch = forceStremio || shouldForceMediaServerSyncOnLaunch(p.type.mediaServer, isLaunch, mediaServerUpdateOnStart)
                // 30 min early still counts: the periodic run may start a little before the period is up.
                val intervalHours = (if (p.type.mediaServer) serverUpdateHours else playlistUpdateHours).coerceAtLeast(1)
                val maxAge = intervalHours.hours - 30.minutes
                val isStale = p.lastSync == null || (nowMs - p.lastSync) >= maxAge.inWholeMilliseconds
                if (forceOnLaunch || isStale) SyncCandidate(p, forceOnLaunch, maxAge) else null
            }
        }

        /**
         * Routes a background Stremio catalogue-sync failure through [StremioSessionManager.confirmAndReportError]
         * so sessions are only invalidated after explicit confirmation, without repeating confirmation for
         * sessions already marked expired or invalidating on transient network/5xx/add-on errors.
         */
        internal suspend fun handleBackgroundStremioSyncError(
            provider: ProviderEntity,
            error: Throwable,
            sessionManager: com.matflixtv.app.data.source.StremioSessionManager,
            fallbackAllowed: Boolean,
            expectedGeneration: Long? = null,
            confirmAuth: suspend (String) -> Unit,
        ): com.matflixtv.app.data.source.StremioAuthConfirmOutcome {
            val authKey = provider.password.orEmpty()
            if (error is com.matflixtv.app.data.source.StremioSessionExpiredException) {
                // Already confirmed expired by StremioSource — avoid repeating confirmation.
                return if (sessionManager.isStaleSession(provider.id, authKey, expectedGeneration)) {
                    com.matflixtv.app.data.source.StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN
                } else {
                    com.matflixtv.app.data.source.StremioAuthConfirmOutcome.CONFIRMED_EXPIRED
                }
            }
            return sessionManager.confirmAndReportError(
                providerId = provider.id,
                providerName = provider.name,
                authKey = authKey,
                operation = "background_catalogue_sync",
                error = error,
                userInitiated = false,
                fallbackAllowed = fallbackAllowed,
                expectedGeneration = expectedGeneration,
                confirmAuth = confirmAuth,
            )
        }

        /** UPDATE keeps the period's timing but applies a changed interval. */
        fun schedule(context: Context, hours: Int) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "catalogue-sync-periodic", androidx.work.ExistingPeriodicWorkPolicy.UPDATE,
                androidx.work.PeriodicWorkRequestBuilder<CatalogueSyncWorker>(hours.toLong(), java.util.concurrent.TimeUnit.HOURS)
                    .setInitialDelay(hours.toLong(), java.util.concurrent.TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build(),
            )
        }

        fun runOnLaunch(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                "catalogue-sync", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<CatalogueSyncWorker>()
                    .setInputData(androidx.work.workDataOf(KEY_ON_LAUNCH to true))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }
    }
}
