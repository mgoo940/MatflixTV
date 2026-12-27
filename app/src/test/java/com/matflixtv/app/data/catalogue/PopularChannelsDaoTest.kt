package com.matflixtv.app.data.catalogue

import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PopularChannelsDaoTest {
    private lateinit var db: AppDatabase
    private val table = parsePopular(File("src/main/assets/popular_channels.txt").readText())

    @Before fun setUp() { db = inMemoryDb() }
    @After fun tearDown() { db.close() }

    @Test fun popularRowsPrefersVisibleUkSkyTvFallsBackWhenHiddenAndLeavesExistingFavouritesUntouched() = runTest {
        val providerId = db.insertTestProvider()
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "ent", name = "UK | Entertainment", country = "GB", sortOrder = 0),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = "GB", sortOrder = 1),
            )
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        val entId = cats.getValue("ent").id
        val skyId = cats.getValue("sky").id

        db.channelDao().upsert(
            listOf(
                ChannelEntity(providerId = providerId, categoryId = entId, remoteId = "bbc_ent", name = "UK: BBC One FHD", logo = null, number = 1, tvgId = null, streamUrl = "http://x/1"),
                ChannelEntity(providerId = providerId, categoryId = skyId, remoteId = "bbc_sky", name = "UK: BBC One HD", logo = null, number = 2, tvgId = null, streamUrl = "http://x/2"),
            )
        )
        val byRemote = db.channelDao().byProvider(providerId).associateBy { it.remoteId }
        val entBbc = byRemote.getValue("bbc_ent")
        val skyBbc = byRemote.getValue("bbc_sky")

        // Existing custom favourite in another category must never be overwritten or removed by popularRows/findPopular.
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.LIVE, entBbc.id, 100L))

        val visibleRows = db.channelDao().popularRows(providerId)
        val visiblePick = findPopular(visibleRows, table, "GB").single().picks.single { it.name == "BBC One" }
        assertEquals(skyBbc.id, visiblePick.channelId)
        assertEquals(listOf(entBbc.id), db.favouriteDao().observe(providerId, Kind.LIVE).first().map { it.itemId })

        // When UK | SKY TV is hidden, popularRows excludes it and findPopular falls back cleanly to UK | Entertainment.
        db.categoryDao().setHidden(skyId, true)
        val afterHiddenRows = db.channelDao().popularRows(providerId)
        val fallbackPick = findPopular(afterHiddenRows, table, "GB").single().picks.single { it.name == "BBC One" }
        assertEquals(entBbc.id, fallbackPick.channelId)
        assertEquals(listOf(entBbc.id), db.favouriteDao().observe(providerId, Kind.LIVE).first().map { it.itemId })
    }

    @Test fun popularRowsSelectsSkyNumberedChannelsWithoutCatchUpAndRespectsParentalLock() = runTest {
        val providerId = db.insertTestProvider()
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "ent", name = "UK Entertainment", country = "GB", sortOrder = 0),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = "GB", sortOrder = 1),
            )
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        val entId = cats.getValue("ent").id
        val skyId = cats.getValue("sky").id

        // All channels have archiveDays = null so popular channel matching is proven independent of catch-up.
        db.channelDao().upsert(
            listOf(
                ChannelEntity(providerId = providerId, categoryId = entId, remoteId = "bbc1_ent", name = "BBC One FHD", logo = null, number = 1, tvgId = null, streamUrl = "http://x/e1", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = entId, remoteId = "bbc2_ent", name = "BBC Two FHD", logo = null, number = 2, tvgId = null, streamUrl = "http://x/e2", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = entId, remoteId = "itv1_ent", name = "ITV 1 FHD", logo = null, number = 3, tvgId = null, streamUrl = "http://x/e3", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = entId, remoteId = "ch4_ent", name = "Channel 4 FHD", logo = null, number = 4, tvgId = null, streamUrl = "http://x/e4", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = entId, remoteId = "ch5_ent", name = "Channel 5 FHD", logo = null, number = 5, tvgId = null, streamUrl = "http://x/e5", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = skyId, remoteId = "bbc1_sky", name = "101 BBC One HD London", logo = null, number = 101, tvgId = null, streamUrl = "http://x/s1", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = skyId, remoteId = "bbc2_sky", name = "102 BBC Two Network (England & Scotland)", logo = null, number = 102, tvgId = null, streamUrl = "http://x/s2", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = skyId, remoteId = "itv1_sky", name = "103 ITV 1 London", logo = null, number = 103, tvgId = null, streamUrl = "http://x/s3", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = skyId, remoteId = "ch4_sky", name = "104 Channel 4 HD", logo = null, number = 104, tvgId = null, streamUrl = "http://x/s4", archiveDays = null),
                ChannelEntity(providerId = providerId, categoryId = skyId, remoteId = "ch5_sky", name = "105 5 HD", logo = null, number = 105, tvgId = null, streamUrl = "http://x/s5", archiveDays = null),
            )
        )
        val byRemote = db.channelDao().byProvider(providerId).associateBy { it.remoteId }

        // Existing saved favourite must stay untouched.
        val existingFavId = byRemote.getValue("ch5_ent").id
        db.favouriteDao().add(FavouriteEntity(providerId, Kind.LIVE, existingFavId, 200L))

        val picks = findPopular(db.channelDao().popularRows(providerId), table, "GB").single().picks.associateBy { it.name }
        assertEquals(byRemote.getValue("bbc1_sky").id, picks.getValue("BBC One").channelId)
        assertEquals(byRemote.getValue("bbc2_sky").id, picks.getValue("BBC Two").channelId)
        assertEquals(byRemote.getValue("itv1_sky").id, picks.getValue("ITV1").channelId)
        assertEquals(byRemote.getValue("ch4_sky").id, picks.getValue("Channel 4").channelId)
        assertEquals(byRemote.getValue("ch5_sky").id, picks.getValue("Channel 5").channelId)
        assertEquals(listOf(existingFavId), db.favouriteDao().observe(providerId, Kind.LIVE).first().map { it.itemId })

        // Parental-locking UK | SKY TV excludes it from popularRows and falls back cleanly to UK Entertainment.
        db.categoryDao().setParentalLock(skyId, true)
        val lockedFallback = findPopular(db.channelDao().popularRows(providerId), table, "GB").single().picks.associateBy { it.name }
        assertEquals(byRemote.getValue("bbc1_ent").id, lockedFallback.getValue("BBC One").channelId)
        assertEquals(byRemote.getValue("ch5_ent").id, lockedFallback.getValue("Channel 5").channelId)
        assertEquals(listOf(existingFavId), db.favouriteDao().observe(providerId, Kind.LIVE).first().map { it.itemId })
    }
}

