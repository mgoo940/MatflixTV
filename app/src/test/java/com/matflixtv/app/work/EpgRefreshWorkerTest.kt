package com.matflixtv.app.work

import androidx.work.ExistingWorkPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import androidx.work.WorkInfo
import org.junit.Test

class EpgRefreshWorkerTest {
    @Test
    fun retriesOnlyWhenEverySourceFailed() {
        assertTrue(EpgRefreshWorker.shouldRetry(attempted = 2, failed = 2))
        assertFalse(EpgRefreshWorker.shouldRetry(attempted = 3, failed = 1)) // one dead feed mustn't re-import the good ones
        assertFalse(EpgRefreshWorker.shouldRetry(attempted = 0, failed = 0))
    }

    @Test
    fun queuesAtMostOneRunBehindTheRunningOne() {
        val (R, B, E, D) = listOf(WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED, WorkInfo.State.ENQUEUED, WorkInfo.State.SUCCEEDED)
        val p = EpgRefreshWorker::policy
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, p(emptyList(), false, false))
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, p(listOf(R, D), false, false)) // the running one may have read old settings
        assertNull(p(listOf(R, B), false, false))                                         // the waiting one picks up the change
        assertEquals(ExistingWorkPolicy.KEEP, p(listOf(R), true, false))
        assertNull(p(listOf(R), true, true))
        assertEquals(ExistingWorkPolicy.REPLACE, p(listOf(R, B, B, B), false, false))     // an old backlog becomes one run
        assertEquals(ExistingWorkPolicy.REPLACE, p(listOf(E, B), true, true))
    }

    @Test
    fun restartedRunSkipsGuidesTheStoppedRunImported() {
        val start = 10 * 3_600_000L
        assertFalse(EpgRefreshWorker.importedThisRun(start + 60_000, null))   // a fresh run imports everything
        assertTrue(EpgRefreshWorker.importedThisRun(start + 60_000, start))   // the stopped run got this one
        assertFalse(EpgRefreshWorker.importedThisRun(start - 60_000, start))  // an earlier run did: the stopped one never got here
        assertFalse(EpgRefreshWorker.importedThisRun(null, start))            // never imported
    }

    @Test
    fun onlyAGuideOlderThanItsIntervalIsOverdue() {
        val now = 100 * 3_600_000L
        fun hoursAgo(h: Int) = now - h * 3_600_000L
        assertTrue(EpgRefreshWorker.overdue(hoursAgo(14), now, 12))
        assertFalse(EpgRefreshWorker.overdue(hoursAgo(12), now, 12)) // the periodic run is about to: not twice
        assertFalse(EpgRefreshWorker.overdue(hoursAgo(1), now, 12))  // back from a short standby, or another guide is the dead one
        assertTrue(EpgRefreshWorker.overdue(null, now, 12))
    }

    @Test
    fun anOverdueRunGivesUpOnADeadFeed() {
        assertTrue(EpgRefreshWorker.retryOverdue(failed = 1, attempt = 0)) // one of several is enough: the others aren't overdue any more
        assertFalse(EpgRefreshWorker.retryOverdue(failed = 0, attempt = 0))
        assertFalse(EpgRefreshWorker.retryOverdue(failed = 1, attempt = 4))
    }

    @Test
    fun anOverdueRunInItsBackoffStartsAgainButARunningOneIsLeft() {
        assertEquals(ExistingWorkPolicy.KEEP, EpgRefreshWorker.overduePolicy(listOf(WorkInfo.State.RUNNING)))
        assertEquals(ExistingWorkPolicy.REPLACE, EpgRefreshWorker.overduePolicy(listOf(WorkInfo.State.ENQUEUED)))
        assertEquals(ExistingWorkPolicy.REPLACE, EpgRefreshWorker.overduePolicy(emptyList()))
    }
}
