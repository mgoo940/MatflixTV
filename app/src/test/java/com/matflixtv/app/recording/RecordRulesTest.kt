package com.matflixtv.app.recording

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.data.search.GuideHit
import com.matflixtv.app.data.settings.AppSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class RecordRulesTest {
    private lateinit var db: AppDatabase
    private val MIN = 60_000L; private val HOUR = 60 * MIN; private val DAY = 24 * HOUR
    private val now = 1_000_000_000L
    private var limit: Int? = null
    private var asked = false // the limit is unknown until the provider is asked
    private var guide = listOf<GuideHit>()
    private lateinit var one: ChannelEntity; private lateinit var two: ChannelEntity
    private lateinit var recordings: RecordingRepository

    @Before fun setUp() {
        db = androidx.room.Room.inMemoryDatabaseBuilder(androidx.test.core.app.ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor { it.run() }.setTransactionExecutor { it.run() }.build()
    }
    @After fun tearDown() { db.close() }

    private suspend fun TestScope.rules(): RecordRules {
        val p = db.insertTestProvider()
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = Kind.LIVE, remoteId = "c", name = "c")))
        val cat = db.categoryDao().byRemoteIds(p, Kind.LIVE).single().id
        db.channelDao().upsert(listOf("1", "2").map { ChannelEntity(providerId = p, categoryId = cat, remoteId = it, name = "Ch $it", logo = null, number = it.toInt(), tvgId = null, streamUrl = "http://s/$it.ts") })
        db.channelDao().byProvider(p).sortedBy { it.number }.let { one = it[0]; two = it[1] }
        recordings = RecordingRepository(db, settings = { AppSettings(recordingOn = true, startEarlyMin = 0, endLateMin = 0) }, arm = {}, disarm = {}, limitOf = { asked = true; limit }, storedLimit = { limit.takeIf { asked } },
            activeProviderId = { p }, startService = {}, stopService = {}, stopPlayer = {}, watching = { false }, scope = this, now = { now })
        return RecordRules(db, recordings, recordingOn = { true }, airings = { r -> guide.filter { r.anyChannel || it.ch.id == r.channelId } },
            programmes = { ch, from, to -> guide.filter { it.ch.id == ch.id && it.p.stop > from && it.p.start < to }.map { it.p } }, nameOf = { it.name }, now = { now })
    }
    private fun hit(ch: ChannelEntity, at: Long, title: String = "Show", ep: String? = null, desc: String? = null) = GuideHit(ch, GuideProgramme(title, desc, ep, now + at, now + at + 30 * MIN))
    private suspend fun rows() = db.recordingDao().withStatus(*RecStatus.entries.toTypedArray()).sortedBy { it.scheduledStart }
    private fun series(any: Boolean = false) = RecordRuleEntity(providerId = one.providerId, text = "Show", keyword = false, channelId = one.id, anyChannel = any)

    @Test fun eachEpisodeOnceAndOnlyTheExactTitle() = runTest {
        val r = rules()
        guide = listOf(hit(one, HOUR, ep = "S1 E1"), hit(one, 5 * HOUR, ep = "S1 E1"), hit(one, DAY, ep = "S1 E2"), hit(one, 2 * HOUR, title = "Show Extra", ep = "1"), hit(two, HOUR, ep = "S1 E3"))
        r.save(series()); r.apply(); r.save(series())
        assertEquals(listOf(now + HOUR, now + DAY), rows().map { it.programmeStart })
        assertEquals(1, db.recordRuleDao().all().size)
    }

    @Test fun cancelledStaysAwayFailedIsTriedAgain() = runTest {
        val r = rules()
        guide = listOf(hit(one, HOUR, ep = "1"), hit(one, 5 * HOUR, ep = "1"), hit(one, 2 * HOUR, ep = "2"), hit(one, 6 * HOUR, ep = "2"))
        r.save(series())
        val (a, b) = rows()
        recordings.cancel(a.id); db.recordingDao().update(b.copy(status = RecStatus.FAILED))
        r.apply()
        assertEquals(listOf(now + 2 * HOUR, now + 6 * HOUR), rows().map { it.programmeStart })
    }

    @Test fun aRecordedEpisodeDeletedDoesNotComeBackAndDeletingTheRuleClearsWhatWaits() = runTest {
        val r = rules()
        guide = listOf(hit(one, HOUR, ep = "1"), hit(one, 5 * HOUR, ep = "1"), hit(one, 7 * HOUR, ep = "2"))
        r.save(series())
        rows().first().let { db.recordingDao().update(it.copy(status = RecStatus.DONE)); recordings.delete(it.id) {} }
        r.apply()
        assertEquals(listOf(now + 7 * HOUR), rows().map { it.programmeStart })
        db.recordingDao().update(rows().single().copy(status = RecStatus.DONE))
        guide += hit(one, 9 * HOUR, ep = "3"); r.apply(); r.delete(db.recordRuleDao().all().single().id)
        assertEquals(listOf(RecStatus.DONE), rows().map { it.status })
        recordings.delete(rows().single().id) {} // its rule is gone
        assertTrue(rows().isEmpty())
    }

    @Test fun anyChannelPrefersTheOneThatFits() = runTest {
        val r = rules(); limit = 1
        guide = listOf(hit(two, HOUR, ep = "1"), hit(one, HOUR, ep = "1"), hit(two, 3 * HOUR, ep = "2"), hit(two, 5 * HOUR, ep = "2"))
        recordings.add(one, "Ch 1", hit(one, 3 * HOUR, title = "Film").p)
        r.save(series(any = true))
        assertEquals(listOf(one.id to now + HOUR, one.id to now + 3 * HOUR, two.id to now + 5 * HOUR), rows().map { it.channelId to it.programmeStart })
        assertTrue(recordings.over(rows()).isEmpty())
    }

    @Test fun aMovedProgrammeTakesItsRecordingAlong() = runTest {
        val r = rules()
        guide = listOf(hit(one, 4 * HOUR, desc = "Ep")); r.save(series())
        guide = listOf(hit(one, 5 * HOUR, desc = "Ep")); r.apply()
        assertEquals(listOf(now + 5 * HOUR to now + 5 * HOUR + 30 * MIN), rows().map { it.scheduledStart to it.scheduledEnd })
    }

    @Test fun aNewsChannelAllDayIsNotOneEpisode() = runTest {
        val r = rules()
        guide = (1..5).map { hit(one, it * HOUR, ep = ".139.", desc = "Round-up.") } + listOf(hit(two, HOUR, title = "Other", desc = "x"))
        r.save(series())
        assertEquals(5, rows().size)
    }

    /** A soap: a new episode each day is recorded, one shown again four or more times in the week is not. */
    @Test fun aNumberedEpisodeRepeatedAllWeekIsRecordedOnce() = runTest {
        val r = rules()
        guide = (0..4).map { hit(one, HOUR + it * DAY, ep = "S1 E1") } + (1..3).map { hit(one, 3 * HOUR + it * DAY, ep = "S1 E${it + 1}") }
        r.save(series())
        assertEquals(listOf("S1 E1", "S1 E2", "S1 E3", "S1 E4"), rows().map { it.episodeNum })
    }

    @Test fun aDailyProgrammeWithOneNumberForAllIsNotOneEpisode() = runTest {
        val r = rules()
        guide = (0..4).map { hit(one, HOUR + it * DAY, ep = "1") }
        r.save(series())
        assertEquals(5, rows().size)
    }

    @Test fun aGeneralDescriptionDoesNotMakeARepeat() = runTest {
        rules()
        fun p(day: Int, d: String) = GuideHit(one, GuideProgramme("News", d, null, day * DAY, day * DAY + HOUR))
        val general = generalDetails(listOf(p(1, "The latest."), p(2, "The latest."), p(3, "The latest."), p(1, "Special"), p(2, "Special")), ZoneOffset.UTC)
        assertEquals(setOf("the latest."), general)
        assertNotEquals(episodeKey("News", null, "The latest.", 1, general), episodeKey("News", null, "The latest.", 2, general))
        assertEquals(episodeKey("News", null, "Special", 1, general), episodeKey("news ", null, "special", 2, general))
    }

    @Test fun overLimitCountsChannelsAtOneMoment() {
        fun rec(id: Long, ch: Long, from: Long, to: Long) = RecordingEntity(id = id, providerId = 1, channelId = ch, channelName = "", channelLogo = null, title = "", description = null, scheduledStart = from, scheduledEnd = to, programmeStart = null)
        val rows = listOf(rec(1, 1, 0, 10), rec(2, 2, 5, 15), rec(3, 3, 12, 20), rec(4, 4, 30, 40))
        assertEquals(setOf(1L, 2L, 3L), overLimit(rows) { 1 })
        assertEquals(emptySet<Long>(), overLimit(rows) { 2 }) // 1 and 3 never run together
        assertEquals(emptySet<Long>(), overLimit(rows) { null })
    }

    @Test fun episodeNumbersReadAsPeopleWriteThem() {
        assertEquals(listOf("S2 E5", "E140", "S3", "S01E02", "12", ""), listOf("1.4.0/1", ".139.", "2..", "S01E02", "12", "..").map(::episodeLabel))
    }
}
