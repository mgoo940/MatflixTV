package com.matflixtv.app.work

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.first
import com.matflixtv.app.IptvApp
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.minutes

/** On launch and every Update playlists / media servers every hours (the shorter): re-syncs catalogues that old, then rematches their EPG links. */
class CatalogueSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // The launch run and the periodic one may start together: one at a time, so the second finds the playlists fresh.
    override suspend fun doWork(): Result = running.withLock {
        // #196: as a foreground job Android doesn't stop it at 10 minutes (a big catalogue on a slow box restarted forever).
        // Refused when started from the background on Android 12+: then it runs as before.
        runCatching { setForeground(getForegroundInfo()) }.onFailure { Log.i(TAG, "sync not in the foreground: $it") }
        work()
    }

    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo {
        val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, applicationContext.getString(com.matflixtv.app.R.string.sync_channel_name), android.app.NotificationManager.IMPORTANCE_MIN))
        @Suppress("DEPRECATION") val n = (if (android.os.Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(applicationContext, CHANNEL) else android.app.Notification.Builder(applicationContext))
            .setSmallIcon(com.matflixtv.app.R.drawable.ic_tab_recordings).setContentTitle(applicationContext.getString(com.matflixtv.app.R.string.sync_notification)).setOngoing(true).build()
        return if (android.os.Build.VERSION.SDK_INT >= 29) androidx.work.ForegroundInfo(NOTIFICATION_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else androidx.work.ForegroundInfo(NOTIFICATION_ID, n)
    }

    private suspend fun work(): Result {
        val c = (applicationContext as IptvApp).container
        var failed = false
        var iptvSynced = false
        val isLaunch = inputData.getBoolean(KEY_ON_LAUNCH, false)
        // 30 min early still counts: the periodic run may start a little before the period is up.
        val s = c.settings.settings.first()
        // #182: a switched-off playlist keeps its settings but isn't updated until it's switched back on.
        for (p in c.db.providerDao().all().filter { it.enabled }) {
            if (c.providerRepository.isSyncing(p.id)) {
                Log.i(TAG, "Skipping background sync for provider ${p.id}: sync already in progress")
                continue
            }
            val refreshServerOnLaunch = shouldForceMediaServerSyncOnLaunch(p.type.mediaServer, isLaunch, s.mediaServerUpdateOnStart)
            val maxAge = (if (p.type.mediaServer) s.serverUpdateHours else s.playlistUpdateHours).hours - 30.minutes
            runCatching {
                if (refreshServerOnLaunch) c.providerRepository.syncNow(p.id)
                else c.providerRepository.syncIfStale(p.id, maxAge)
            }
                .onSuccess {
                    if (it != null && !p.type.mediaServer) {
                        c.epgMatcher.rematch(p.id)
                        iptvSynced = true
                    }
                }
                .onFailure { failed = true; Log.w(TAG, "Catalogue sync failed for provider ${p.id} error=${it::class.simpleName}") }
        }
        if (iptvSynced && c.settings.settings.first().epgUpdateOnPlaylistChange) EpgRefreshWorker.runNow(applicationContext, automatic = true)
        return when {
            !failed -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> Result.failure()
        }
    }

    companion object {
        const val TAG = "MatflixSync"
        const val KEY_ON_LAUNCH = "on_launch"
        private const val MAX_RETRIES = 2
        private const val CHANNEL = "playlist-update"
        private const val NOTIFICATION_ID = 2 // RecordingService uses 1
        private val running = kotlinx.coroutines.sync.Mutex()

        internal fun shouldForceMediaServerSyncOnLaunch(isMediaServer: Boolean, isLaunch: Boolean, mediaServerUpdateOnStart: Boolean): Boolean =
            isMediaServer && isLaunch && mediaServerUpdateOnStart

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
