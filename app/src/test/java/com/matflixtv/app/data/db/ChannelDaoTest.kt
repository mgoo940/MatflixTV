package com.matflixtv.app.data.db

import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.matflixtv.app.data.model.Kind

@RunWith(RobolectricTestRunner::class)
class ChannelDaoTest {
    private lateinit var db: AppDatabase

    @Before fun setUp() { db = inMemoryDb() }
    @After fun tearDown() { db.close() }

    @Test
    fun anyInCountsHiddenChannelsButNotOtherPlaylists() = runTest {
        val p = db.insertTestProvider()
        val empty = db.insertTestProvider()
        db.channelDao().upsert(listOf(ChannelEntity(providerId = p, categoryId = null, remoteId = "h", name = "h", logo = null, number = null,
            hidden = true, tvgId = null, streamUrl = "http://x/h")))
        assertEquals(true, db.channelDao().anyIn(p).first())
        assertEquals(false, db.channelDao().anyIn(empty).first())
    }

    @Test
    fun observeByCategoryOrdersByEffectiveNumberAndExcludesHidden() = runTest {
        val p = db.insertTestProvider()
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = Kind.LIVE, remoteId = "1", name = "News", sortOrder = 0)))
        val catId = db.categoryDao().byRemoteIds(p, Kind.LIVE).single().id

        fun ch(remoteId: String, number: Int?, customNumber: Int? = null, hidden: Boolean = false) =
            ChannelEntity(providerId = p, categoryId = catId, remoteId = remoteId, name = "Ch$remoteId",
                logo = null, number = number, customNumber = customNumber, hidden = hidden,
                tvgId = null, streamUrl = "http://x/$remoteId")

        db.channelDao().upsert(listOf(ch("three", 3), ch("one", 1), ch("custom", 7, customNumber = 0), ch("hid", 2, hidden = true)))

        val ids = db.channelDao().observeByCategory(catId).first().map { it.remoteId }

        assertEquals(listOf("custom", "one", "three"), ids)
    }

    @Test
    fun byNumberPrefersCustomNumberAndSkipsHiddenAndOtherProviders() = runTest {
        val p = db.insertTestProvider()
        val other = db.insertTestProvider()
        fun ch(prov: Long, id: String, number: Int?, customNumber: Int? = null, hidden: Boolean = false) =
            ChannelEntity(providerId = prov, categoryId = null, remoteId = id, name = id, logo = null, number = number,
                customNumber = customNumber, hidden = hidden, tvgId = null, streamUrl = "http://x/$id")
        db.channelDao().upsert(listOf(
            ch(p, "plain", 7), ch(p, "custom", 3, customNumber = 7), ch(p, "moved", 7, customNumber = 9),
            ch(p, "hid", 7, hidden = true), ch(other, "foreign", 7),
        ))

        assertEquals(listOf("custom", "plain"), db.channelDao().byNumber(p, 7).map { it.remoteId })
        assertEquals(listOf("moved"), db.channelDao().byNumber(p, 9).map { it.remoteId })
        assertEquals(emptyList<String>(), db.channelDao().byNumber(p, 3).map { it.remoteId })
    }

    @Test
    fun countsAndGuideVersionEmitOnChange() = runBlocking {
        val p = db.insertTestProvider()
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = Kind.LIVE, remoteId = "1", name = "News")))
        val cat = db.categoryDao().byRemoteIds(p, Kind.LIVE).single().id
        val counts = Channel<List<CategoryCount>>(Channel.UNLIMITED)
        val versions = Channel<Long>(Channel.UNLIMITED)
        val jobs = listOf(
            launch(Dispatchers.IO) { db.channelDao().observeCounts(p).collect { counts.send(it) } },
            launch(Dispatchers.IO) { db.epgDao().observeGuideVersion().collect { versions.send(it) } },
        )
        withTimeout(5_000) {
            assertEquals(emptyList<CategoryCount>(), counts.receive())
            val v0 = versions.receive()
            db.channelDao().upsert(listOf(ChannelEntity(providerId = p, categoryId = cat, remoteId = "a", name = "A",
                logo = null, number = null, tvgId = null, streamUrl = "http://x/a")))
            assertEquals(listOf(CategoryCount(cat, 1)), counts.receive())
            val ch = db.channelDao().byProvider(p).single().id
            val s = db.epgDao().insertSource(EpgSourceEntity(providerId = p, url = "u", priority = 0))
            db.epgDao().upsertLinks(listOf(EpgLinkEntity(ch, s, "x", manual = false)))
            var v = versions.receive()
            while (v == v0) v = versions.receive()
        }
        jobs.forEach { it.cancel() }
    }
}
