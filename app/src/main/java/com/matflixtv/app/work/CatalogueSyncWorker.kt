package com.matflixtv.app.work

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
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
     */
    private suspend fun promoteToForegroundSafely() {
        try {
            setForeground(getForegroundInfo())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val isStartNotAllowed = Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException
            if (isStartNotAllowed || e is IllegalStateException || e is SecurityException) {
                Log.i(TAG, "Continuing catalogue sync without foreground service: ${e::class.simpleName}")
            } else {
                Log.w(TAG, "Foreground promotion failed for catalogue sync: ${e::class.simpleName}")
            }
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
        val nowMs = System.currentTimeMillis()
        val due = providersDueForSync(
            providers = c.db.providerDao().all(),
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
        )
        // Never start a foreground service when there is no due work — avoids short-lived FGS races
        // (ForegroundServiceDidNotStartInTimeException) and unnecessary wakeups.
        if (due.isEmpty()) {
            Log.i(TAG, "Catalogue sync skipped: no enabled providers due (launch=$isLaunch)")
            return Result.success()
        }

        // #196: promote to foreground only when real sync work is about to run, so long catalogues aren't cut off at 10 min.
        promoteToForegroundSafely()

        var failed = false
        var iptvSynced = false
        for (candidate in due) {
            val p = candidate.provider
            if (c.providerRepository.isSyncing(p.id)) {
                Log.i(TAG, "Skipping background sync for provider ${p.id}: sync already in progress")
                continue
            }
            if (p.type == com.matflixtv.app.data.db.ProviderType.STREMIO &&
                c.stremioSession.isInvalidated(p.id, p.password.orEmpty())
            ) {
                Log.i(TAG, "Skipping background sync for Stremio provider ${p.id}: session expired")
                continue
            }
            try {
                val res = if (candidate.forceOnLaunch) {
                    c.providerRepository.syncNow(p.id)
                } else {
                    c.providerRepository.syncIfStale(p.id, candidate.maxAge)
                }
                if (res != null && !p.type.mediaServer) {
                    c.epgMatcher.rematch(p.id)
                    iptvSynced = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val expiredSession = p.type == com.matflixtv.app.data.db.ProviderType.STREMIO &&
                    c.stremioSession.reportError(p.id, p.name, p.password.orEmpty(), e, userInitiated = false)
                if (expiredSession) {
                    Log.w(TAG, "Catalogue sync halted for Stremio provider ${p.id}: session expired")
                } else {
                    failed = true
                    Log.w(TAG, "Catalogue sync failed for provider ${p.id} error=${e::class.simpleName}")
                }
            }
        }
        if (iptvSynced && c.settings.settings.first().epgUpdateOnPlaylistChange) {
            EpgRefreshWorker.runNow(applicationContext, automatic = true)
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
        private val running = kotlinx.coroutines.sync.Mutex()

        internal fun isBusy(): Boolean = running.isLocked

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
        ): List<SyncCandidate> {
            val seenXtream = HashSet<com.matflixtv.app.data.repo.XtreamAccountKey>()
            return providers.mapNotNull { p ->
                if (!p.enabled || isSyncing(p.id) || isAuthInvalidated(p)) return@mapNotNull null
                val xtreamKey = p.xtreamAccountKey()
                if (xtreamKey != null && !seenXtream.add(xtreamKey)) return@mapNotNull null
                val forceOnLaunch = shouldForceMediaServerSyncOnLaunch(p.type.mediaServer, isLaunch, mediaServerUpdateOnStart)
                // 30 min early still counts: the periodic run may start a little before the period is up.
                val intervalHours = (if (p.type.mediaServer) serverUpdateHours else playlistUpdateHours).coerceAtLeast(1)
                val maxAge = intervalHours.hours - 30.minutes
                val isStale = p.lastSync == null || (nowMs - p.lastSync) >= maxAge.inWholeMilliseconds
                if (forceOnLaunch || isStale) SyncCandidate(p, forceOnLaunch, maxAge) else null
            }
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
