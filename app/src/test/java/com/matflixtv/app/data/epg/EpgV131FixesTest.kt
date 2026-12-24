package com.matflixtv.app.data.epg

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.EpgChannelEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EpgV131FixesTest {
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        db.close()
        runCatching { server.shutdown() }
    }

    @Test
    fun importerKeepsAllProgrammesWhenXmltvInterleavesChannelsAndProgrammes() = runBlocking {
        val providerId = db.providerDao().insert(
            ProviderEntity(
                name = "Matflix TV",
                type = ProviderType.XTREAM,
                url = "https://matflixtv.xyz",
                username = "u",
                password = "p",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
        )
        val xmltv = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="ch.one"><display-name>Channel One</display-name></channel>
              <programme start="20261223100000 +0000" stop="20261223110000 +0000" channel="ch.one">
                <title>Morning News</title>
              </programme>
              <channel id="ch.two"><display-name>Channel Two</display-name></channel>
              <programme start="20261223100000 +0000" stop="20261223110000 +0000" channel="ch.two">
                <title>Afternoon Film</title>
              </programme>
            </tv>
        """.trimIndent()
        server.enqueue(MockResponse().setBody(xmltv))
        val sourceId = db.epgDao().insertSource(
            EpgSourceEntity(providerId = providerId, url = server.url("/guide.xml").toString(), priority = 0, offsetMinutes = 0)
        )
        val source = db.epgDao().source(sourceId)!!
        val fixedNow = java.time.Instant.parse("2026-12-23T10:30:00Z").toEpochMilli()

        // Wanted filter only sees ch.one when the first programme arrives (before ch.two is parsed).
        val importer = EpgImporter(
            db = db,
            http = OkHttpClient(),
            parser = XmltvParser(),
            now = { fixedNow },
            wanted = { _ -> { channels -> channels.map { it.first }.toSet() } },
        )
        val stored = importer.import(source, daysToKeep = 2, pastDays = 1)
        assertEquals(2, stored)
        val epgChannels = db.epgDao().channels(sourceId).map { it.xmltvId }.toSet()
        assertEquals(setOf("ch.one", "ch.two"), epgChannels)
    }

    @Test
    fun matcherSkipsDeletedChannelsWithoutForeignKeyCrashAndPreservesManualLinks() = runBlocking {
        val providerId = db.providerDao().insert(
            ProviderEntity(
                name = "Matflix TV",
                type = ProviderType.XTREAM,
                url = "https://matflixtv.xyz",
                username = "u",
                password = "p",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
        )
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "1", name = "UK")))
        val catId = db.categoryDao().all(providerId, Kind.LIVE).first().id
        db.channelDao().upsert(
            listOf(
                ChannelEntity(providerId = providerId, categoryId = catId, remoteId = "1", name = "BBC One", logo = null, number = 1, tvgId = "bbc1.uk", streamUrl = "https://example.invalid/1.ts"),
                ChannelEntity(providerId = providerId, categoryId = catId, remoteId = "2", name = "ITV 1", logo = null, number = 2, tvgId = "itv1.uk", streamUrl = "https://example.invalid/2.ts"),
            )
        )
        val channels = db.channelDao().byProvider(providerId)
        val bbc = channels.first { it.remoteId == "1" }
        val itv = channels.first { it.remoteId == "2" }

        val sourceId = db.epgDao().insertSource(EpgSourceEntity(providerId = providerId, url = "https://example.invalid/epg.xml", priority = 0, offsetMinutes = 0))
        db.epgDao().insertChannelsBlocking(
            listOf(
                EpgChannelEntity(sourceId, "bbc1.uk", "BBC One", "bbc one", null),
                EpgChannelEntity(sourceId, "itv1.uk", "ITV 1", "itv 1", null),
                EpgChannelEntity(sourceId, "custom.uk", "Custom BBC", "custom bbc", null),
            )
        )
        // Pin a manual link on BBC One.
        db.epgDao().upsertLinks(listOf(EpgLinkEntity(bbc.id, sourceId, "custom.uk", manual = true)))

        // Run rematch while ITV is deleted (simulating concurrent playlist refresh removing channels).
        db.channelDao().deleteIds(listOf(itv.id))
        val result = EpgMatcher(db).rematch(providerId)
        assertTrue(result.matched >= 1)
        val savedLinks = db.epgDao().links(providerId)
        assertEquals(1, savedLinks.size)
        assertEquals(bbc.id, savedLinks.first().channelId)
        assertEquals("custom.uk", savedLinks.first().xmltvId)
        assertTrue(savedLinks.first().manual)
    }
}
