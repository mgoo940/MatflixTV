package com.matflixtv.app.recording

import kotlinx.coroutines.test.runTest
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.inMemoryDb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Recordings the Dispatcharr server makes are mirrored as rows with serverId: nothing local may act on them. */
@RunWith(RobolectricTestRunner::class)
class ServerRowsTest {
    private lateinit var db: AppDatabase
    @Before fun setUp() { db = inMemoryDb() }
    @After fun tearDown() { db.close() }

    private fun rec(title: String, serverId: Int?) = RecordingEntity(providerId = 1, channelId = 1, channelName = "C", channelLogo = null,
        title = title, description = null, scheduledStart = 10, scheduledEnd = 20, programmeStart = 10, serverId = serverId)

    @Test fun serverRowsAreNeverArmed() = runTest {
        val dao = db.recordingDao()
        dao.insert(rec("box", null)); dao.insert(rec("server", 5))
        // The scheduler's re-arm, limit checks, rules and Recording off all read withStatus.
        assertEquals(listOf("box"), dao.withStatus(RecStatus.SCHEDULED, RecStatus.RECORDING).map { it.title })
        val rows = dao.serverRows(1).map { it.title }
        assertEquals(listOf("server"), rows)
        val plan = planOnRearm(dao.withStatus(RecStatus.SCHEDULED, RecStatus.RECORDING), now = 0, running = emptySet())
        assertEquals(1, plan.arm.size)
    }
}
