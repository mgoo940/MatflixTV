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
}
