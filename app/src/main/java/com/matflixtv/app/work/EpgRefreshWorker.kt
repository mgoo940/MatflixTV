package com.matflixtv.app.work

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.matflixtv.app.IptvApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import com.matflixtv.app.data.epg.EpgImporter
import com.matflixtv.app.data.epg.epgErrorStatus
import com.matflixtv.app.data.epg.epgOkStatus
import com.matflixtv.app.data.epg.selectSources
import com.matflixtv.app.data.repo.xtreamAccountKey
import com.matflixtv.app.data.settings.GuideKind
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/** Imports every EPG source of every provider, then rematches channels to guide entries. */
class EpgRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    // The periodic job and "Update now" are separate jobs that Android may start together: both imported the same guide into
    // the same generation, doubling every programme and the time (#76).
    override suspend fun doWork(): Result = System.currentTimeMillis().let { queued -> running.withLock { refresh(queued) } }

    /** [queued]: when this run was asked for; a source another run has imported since (keeping the same days) isn't imported again. */
    private suspend fun refresh(queued: Long): Result {
        val c = (applicationContext as IptvApp).container
        c.awaitStartupMaintenance()
        if (c.duplicatePlaylistRecovery.hasPendingJournal()) {
            runCatching { c.duplicatePlaylistRecovery.runOnce() }
            if (c.duplicatePlaylistRecovery.hasPendingJournal()) {
                Log.w(EpgImporter.TAG, "EPG refresh deferred: duplicate playlist recovery journal still pending")
                return Result.retry()
            }
        }
        val settings = c.settings.settings.first()
        val days = settings.epgDaysToKeep to settings.epgPastDays
        val sameDays = lastDays == days
        lastDays = days
        val mode = settings.guideOrder
        val active = c.providerRepository.activeProviderId.first()
        var attempted = 0
        var failed = 0
        val started = System.currentTimeMillis()
        val overdueOnly = inputData.getBoolean(OVERDUE, false)
        val manualRefresh = inputData.getBoolean(MANUAL, false)
        // Android stops a job after 10 minutes and WorkManager restarts it; big guides on two playlists can take longer.
        // A restart skips what the stopped run already imported, so it carries on instead of starting over (#66). The run's
        // first start is kept on disk: Android may have killed the app too.
        val starts = applicationContext.getSharedPreferences("epg_runs", Context.MODE_PRIVATE)
        val firstStart = if (runAttemptCount == 0) null else starts.getLong(id.toString(), 0L).takeIf { it > 0 }
        // Also a restart whose start isn't known (a finished run Android stopped in its last moment keeps its attempt count): without
        // one, every restart imported everything again and never got done in 10 minutes (email 19 Dec: attempt 118, a day of updating).
        if (firstStart == null) starts.edit().putLong(id.toString(), started).apply()
        Log.i(EpgImporter.TAG, "Guide refresh started (attempt ${runAttemptCount + 1}${if (overdueOnly) ", overdue guides" else ""})")
        // The active playlist first: it's the guide on screen. Never run duplicate EPG jobs for the same Xtream account.
        val seenXtream = HashSet<com.matflixtv.app.data.repo.XtreamAccountKey>()
        val providersToRefresh = c.db.providerDao().all()
            .filter { it.enabled || it.id == active }
            .sortedBy { it.id != active }
            .filter { p ->
                val key = p.xtreamAccountKey()
                key == null || seenXtream.add(key)
            }
        for (p in providersToRefresh) { // #182: switched off, no update
            if (p.type.mediaServer) {
                // No live channels. 0.7.0 could make Plex active, which gave it open-source guide files to import: drop them.
                c.db.epgDao().sources(p.id).forEach { s ->
                    c.db.programmeDao().deleteForSource(s.id); c.db.epgDao().deleteLinksForSource(s.id); c.db.epgDao().deleteSource(s.id)
                }
                continue
            }
            // epgshare01 files follow the active playlist's shown countries; other playlists keep theirs as they are.
            if (GuideKind.OPEN_SOURCE in mode && p.id == active && !overdueOnly) {
                runCatching { c.epgShare.sync(p.id) }.onFailure { e ->
                    if (e is CancellationException) throw e // a stopped run must not write "Job was cancelled" as a status
                    Log.w(EpgImporter.TAG, "epgshare01 list failed", e)
                    // Not a status: the known files are still imported below, and say themselves how that went.
                }
            }
            val all = c.db.epgDao().sources(p.id)
            // A guide picked by hand stays fed even when its kind isn't in the order.
            val picked = c.db.epgDao().links(p.id).filter { it.manual }.mapTo(HashSet()) { it.sourceId }
            val sources = (selectSources(all, mode, c.providerRepository.playlistGuideUrls(p.id), settings.guidesOff) + all.filter { it.id in picked }).distinctBy { it.id }
            // Open-source mode keeps epgshare01 files for the active playlist only: another one would lose all its links.
            if (sources.isEmpty() && p.id != active) continue
            val due = if (overdueOnly) sources.filter { overdue(it.lastFetched, started, settings.epgUpdateIntervalHours) } else sources
            val failedBefore = failed
            val todo = due.filterNot { s -> importedThisRun(s.lastFetched, firstStart) || sameDays && (s.lastFetched ?: 0) >= queued }
            for ((i, s) in todo.withIndex()) {
                attempted++
                val name = s.name ?: android.net.Uri.parse(s.url).host ?: ""
                stage(GuideStage.DOWNLOADING, name, i + 1, todo.size, started)
                // One bad source must not block the others; keep its previous guide (importer is atomic).
                runCatching { c.epgImporter.import(s, settings.epgDaysToKeep, settings.epgPastDays, catchUp = settings.catchUpOn,
                    onSaving = { stage(GuideStage.SAVING, name, i + 1, todo.size, started) }) }
                    .onSuccess { c.db.epgDao().setStatus(s.id, epgOkStatus(applicationContext, System.currentTimeMillis(), it, ZoneId.systemDefault())) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        failed++
                        Log.w(EpgImporter.TAG, "EPG import failed for ${EpgImporter.logUrl(s.url)}", it)
                        c.db.epgDao().setStatus(s.id, epgErrorStatus(it))
                    }
            }
            if (overdueOnly && failed - failedBefore == due.size) continue // nothing new to match
            val t = System.currentTimeMillis()
            stage(GuideStage.MATCHING, "", 0, 0, started)
            val m = c.epgMatcher.rematch(p.id, mode, force = manualRefresh)
            Log.i(EpgImporter.TAG, "Provider ${p.id}: ${m.matched} matched (${m.borrowed} borrowed), ${m.unmatched} unmatched in ${System.currentTimeMillis() - t} ms")
            if (!p.type.mediaServer && settings.autoLinkCatchUp) {
                runCatching { c.catchUpLinker.relink(p.id) }
                    .onFailure { if (it is CancellationException) throw it; Log.w(EpgImporter.TAG, "Catch-up relink failed for provider ${p.id}", it) }
            }
        }
        runCatching { c.recordRules.apply() }.onFailure { if (it is CancellationException) throw it; Log.w(EpgImporter.TAG, "recording rules failed", it) }
        val again = if (overdueOnly) retryOverdue(failed, runAttemptCount) else shouldRetry(attempted, failed)
        if (again) return Result.retry()
        starts.edit().remove(id.toString()).apply()
        return Result.success()
    }

    /** #162: what the run is doing, read by [progress]. Best effort: a progress write that fails doesn't stop the run. */
    private suspend fun stage(stage: GuideStage, source: String, i: Int, n: Int, started: Long) {
        runCatching { setProgress(workDataOf(P_STAGE to stage.name, P_SOURCE to source, P_I to i, P_N to n, P_STARTED to started)) }
            .onFailure { if (it is CancellationException) throw it }
    }

    companion object {
        private const val P_STAGE = "stage"; private const val P_SOURCE = "source"; private const val P_I = "i"; private const val P_N = "n"; private const val P_STARTED = "started"

        /** The running refresh's stage (#162); null when none runs or it hasn't said yet. */
        fun progress(context: Context): kotlinx.coroutines.flow.Flow<GuideProgress?> =
            WorkManager.getInstance(context).getWorkInfosFlow(androidx.work.WorkQuery.fromUniqueWorkNames(listOf(NOW, "epg-refresh", NAME_OVERDUE)))
                .map { infos -> infos.firstOrNull { it.state == WorkInfo.State.RUNNING }?.progress?.let(::progressOf) }
                .distinctUntilChanged()

        internal fun progressOf(d: androidx.work.Data): GuideProgress? {
            val stage = GuideStage.entries.find { it.name == d.getString(P_STAGE) } ?: return null
            return GuideProgress(stage, d.getString(P_SOURCE).orEmpty(), d.getInt(P_I, 0), d.getInt(P_N, 0), d.getLong(P_STARTED, 0L))
        }

        private val running = kotlinx.coroutines.sync.Mutex()
        private var lastDays: Pair<Int, Int>? = null // under [running]

        internal fun isBusy(): Boolean = running.isLocked

        /** A dead feed among good ones waits for the next period instead of re-importing every source. */
        fun shouldRetry(attempted: Int, failed: Int) = attempted > 0 && failed == attempted

        /** A restarted run skips a source imported since its [firstStart]; null = this is its first attempt (or that isn't known). */
        fun importedThisRun(lastFetched: Long?, firstStart: Long?) = lastFetched != null && firstStart != null && lastFetched >= firstStart

        /** Past its interval. The hour's grace leaves a guide that is just due to the periodic run. */
        fun overdue(lastFetched: Long?, now: Long, intervalHours: Int) = lastFetched == null || now - lastFetched > TimeUnit.HOURS.toMillis(intervalHours + 1L)

        /** About a quarter of an hour of tries; then the next return to the app. */
        fun retryOverdue(failed: Int, attempt: Int) = failed > 0 && attempt < 4

        /** One waiting for its next try has nothing to lose: the box may have network now. */
        fun overduePolicy(states: List<WorkInfo.State>) = if (WorkInfo.State.RUNNING in states) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE

        private const val OVERDUE = "overdue"
        private const val MANUAL = "manual"

        /**
         * The app is back on screen: guides that are overdue are fetched now. In standby the periodic run fails (no network, or no
         * DNS yet) and its next try can be 5 hours off, or a whole interval if another guide worked (#84). A job of its own, so
         * one of the others in that wait doesn't hold it up; the delay gives Wi-Fi and DNS time after a wake.
         */
        fun runOverdue(context: Context) {
            val wm = WorkManager.getInstance(context)
            val infos = wm.getWorkInfosForUniqueWork(NAME_OVERDUE)
            infos.addListener({
                val states = runCatching { infos.get().map { it.state } }.getOrDefault(emptyList())
                wm.enqueueUniqueWork(NAME_OVERDUE, overduePolicy(states), OneTimeWorkRequestBuilder<EpgRefreshWorker>()
                    .setConstraints(network).setInitialDelay(15, TimeUnit.SECONDS).setInputData(workDataOf(OVERDUE to true)).build())
            }, Runnable::run)
        }

        private const val NAME_OVERDUE = "epg-refresh-overdue"
        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** UPDATE keeps the period's timing but applies a changed interval. */
        fun schedule(context: Context, intervalHours: Int) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "epg-refresh", ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<EpgRefreshWorker>(intervalHours.toLong(), TimeUnit.HOURS).setConstraints(network).build(),
            )
        }

        /** True while a refresh runs (or waits for the network after Update now). */
        fun updating(context: Context): kotlinx.coroutines.flow.Flow<Boolean> =
            WorkManager.getInstance(context).getWorkInfosFlow(androidx.work.WorkQuery.fromUniqueWorkNames(listOf(NOW, "epg-refresh")))
                // The periodic job is ENQUEUED between runs, so only a one-off counts while it waits; a failed one waiting for its
                // retry (up to hours away) isn't updating: see [waiting].
                .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING ||
                    (it.state == WorkInfo.State.ENQUEUED && it.periodicityInfo == null && it.runAttemptCount == 0) } }

        /**
         * Why a one-off refresh isn't running: null = it is, or there's none; [WAITING_FOR_NETWORK] = its first try has waited
         * 10 s (WorkManager holds it until the network has working internet, which may never come); else the time of its next
         * try after a failed one. Either way "Updating guide…" would have spun for hours.
         */
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        fun waiting(context: Context): kotlinx.coroutines.flow.Flow<Long?> =
            WorkManager.getInstance(context).getWorkInfosFlow(androidx.work.WorkQuery.fromUniqueWorkNames(listOf(NOW, "epg-refresh")))
                .map { infos ->
                    if (infos.any { it.state == WorkInfo.State.RUNNING }) null
                    else infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED && it.periodicityInfo == null }
                        ?.let { if (it.runAttemptCount == 0) WAITING_FOR_NETWORK else it.nextScheduleTimeMillis }
                }
                .distinctUntilChanged()
                .transformLatest { if (it == WAITING_FOR_NETWORK) kotlinx.coroutines.delay(10_000); emit(it) }

        const val WAITING_FOR_NETWORK = 0L

        /**
         * Runs a refresh now. Never cancels one already running: [automatic] triggers (app start, daily playlist sync)
         * leave a running or queued one alone; user changes queue one more run after it, so their change is included.
         * [backlogOnly]: only collapse a backlog (app start with "Update on start" off).
         */
        fun runNow(context: Context, automatic: Boolean = false, backlogOnly: Boolean = false) {
            val wm = WorkManager.getInstance(context)
            val infos = wm.getWorkInfosForUniqueWork(NOW)
            infos.addListener({
                val all = runCatching { infos.get() }.getOrDefault(emptyList())
                val states = all.map { it.state }
                // Update now on one waiting hours for its retry: start again now.
                val retrying = all.any { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
                (if (!automatic && retrying) ExistingWorkPolicy.REPLACE else policy(states, automatic, backlogOnly))?.let {
                    wm.enqueueUniqueWork(
                        NOW,
                        it,
                        OneTimeWorkRequestBuilder<EpgRefreshWorker>()
                            .setConstraints(network)
                            .setInputData(workDataOf(MANUAL to !automatic))
                            .build(),
                    )
                }
            }, Runnable::run)
        }

        private const val NOW = "epg-refresh-now"

        /**
         * A run still waiting reads the settings when it starts, so it already includes the latest change: appending one
         * per change (0.5.1 and older) queued runs that re-imported every guide back to back (stutter on slower boxes).
         * Such a backlog is replaced by a single run; null = nothing to enqueue.
         */
        fun policy(states: List<WorkInfo.State>, automatic: Boolean, backlogOnly: Boolean = false): ExistingWorkPolicy? {
            val waiting = states.count { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED }
            return when {
                waiting > 1 -> ExistingWorkPolicy.REPLACE
                backlogOnly -> null
                automatic -> ExistingWorkPolicy.KEEP
                waiting == 1 -> null
                else -> ExistingWorkPolicy.APPEND_OR_REPLACE
            }
        }
    }
}

enum class GuideStage { DOWNLOADING, SAVING, MATCHING }
/** [i] of [n] guides; [started]: when the run began (the stopwatch). */
data class GuideProgress(val stage: GuideStage, val source: String, val i: Int, val n: Int, val started: Long)
