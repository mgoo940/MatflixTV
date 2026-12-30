package com.matflixtv.app.data.epg

import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.EpgChannelEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.NameRuleEntity
import com.matflixtv.app.data.db.NameRuleType
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.GuideKind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies EpgMatcher cache reuse when inputs are unchanged, strict cache invalidation on every
 * meaningful input mutation, explicit manual rematch cache bypass, and EPG logo propagation even
 * when matched (sourceId, xmltvId) pairs do not change.
 */
@RunWith(RobolectricTestRunner::class)
class EpgMatcherCacheTest {
    private lateinit var db: AppDatabase
    private var providerId = 0L

    @Before
    fun setUp() = runTest {
        db = inMemoryDb()
        providerId = db.insertTestProvider()
        db.ruleDao().insertNameRules(
            BuiltinRule.entries.mapIndexed { i, r ->
                NameRuleEntity(providerId = providerId, order = i, enabled = true, type = NameRuleType.BUILTIN, pattern = r.name)
            }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertSource(priority: Int, url: String = "http://epg/$priority.xml", gen: Int = 1): Long =
        db.epgDao().insertSource(EpgSourceEntity(providerId = providerId, url = url, priority = priority, gen = gen, lastFetched = 1_000L))

    private suspend fun insertXmltv(sourceId: Long, id: String, name: String, icon: String? = null) {
        db.epgDao().insertChannels(listOf(EpgChannelEntity(sourceId, id, name, name.lowercase(), icon)))
    }

    private suspend fun insertCategory(remoteId: String, name: String, country: String? = null, hidden: Boolean = false): Long {
        db.categoryDao().upsert(
            listOf(CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = remoteId, name = name, sortOrder = 0, hidden = hidden, country = country))
        )
        return db.categoryDao().byRemoteIds(providerId, Kind.LIVE).single { it.remoteId == remoteId }.id
    }

    private suspend fun insertChannel(
        remoteId: String,
        name: String,
        tvgId: String? = null,
        categoryId: Long? = null,
        hidden: Boolean = false,
    ): Long {
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = categoryId,
                    remoteId = remoteId,
                    name = name,
                    logo = null,
                    number = null,
                    hidden = hidden,
                    tvgId = tvgId,
                    streamUrl = "http://stream/$remoteId",
                )
            )
        )
        return db.channelDao().byProvider(providerId).single { it.remoteId == remoteId }.id
    }

    @Test
    fun unchangedInputsHitCacheAndForceRematchBypassesCache() = runTest {
        val src = insertSource(0)
        insertXmltv(src, "bbc1.uk", "BBC One", icon = "https://img/bbc1.png")
        insertChannel("1", "BBC One", tvgId = "bbc1.uk")

        val matcher = EpgMatcher(db)
        val first = matcher.rematch(providerId)
        assertEquals(1, matcher.fullRuns)
        assertEquals(0, matcher.cacheHits)
        assertEquals(1, first.matched)

        // Consecutive identical call -> cache hit
        val second = matcher.rematch(providerId)
        assertEquals(1, matcher.fullRuns)
        assertEquals(1, matcher.cacheHits)
        assertEquals(first, second)

        // Explicit manual rematch (force = true) -> bypasses cache
        val forced = matcher.rematch(providerId, force = true)
        assertEquals(2, matcher.fullRuns)
        assertEquals(1, matcher.cacheHits)
        assertEquals(first, forced)

        // Explicit invalidate -> next normal rematch runs fresh
        matcher.invalidate(providerId)
        matcher.rematch(providerId)
        assertEquals(3, matcher.fullRuns)
        assertEquals(1, matcher.cacheHits)
    }

    @Test
    fun channelAndCategoryMutationsInvalidateCache() = runTest {
        val catUk = insertCategory("uk", "UK Entertainment", country = "GB")
        val catUs = insertCategory("us", "US Entertainment", country = "US")
        val src = insertSource(0)
        insertXmltv(src, "bbc1.uk", "BBC One")
        val ch1 = insertChannel("1", "BBC One", tvgId = "bbc1.uk", categoryId = catUk)

        val matcher = EpgMatcher(db)
        matcher.rematch(providerId)
        assertEquals(1, matcher.fullRuns)

        // 1) Channel renamed
        db.channelDao().upsert(listOf(db.channelDao().byProvider(providerId).single { it.id == ch1 }.copy(name = "BBC One HD")))
        matcher.rematch(providerId)
        assertEquals(2, matcher.fullRuns)

        // 2) Channel tvgId changed
        db.channelDao().upsert(listOf(db.channelDao().byProvider(providerId).single { it.id == ch1 }.copy(tvgId = "other.id")))
        matcher.rematch(providerId)
        assertEquals(3, matcher.fullRuns)

        // 3) Channel category changed
        db.channelDao().upsert(listOf(db.channelDao().byProvider(providerId).single { it.id == ch1 }.copy(categoryId = catUs)))
        matcher.rematch(providerId)
        assertEquals(4, matcher.fullRuns)

        // 4) Channel hidden flag toggled
        db.channelDao().upsert(listOf(db.channelDao().byProvider(providerId).single { it.id == ch1 }.copy(hidden = true)))
        matcher.rematch(providerId)
        assertEquals(5, matcher.fullRuns)

        // 5) Channel added
        val ch2 = insertChannel("2", "BBC One Backup", categoryId = catUs)
        matcher.rematch(providerId)
        assertEquals(6, matcher.fullRuns)

        // 6) Category country changed
        val catUsRow = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).single { it.id == catUs }
        db.categoryDao().upsert(listOf(catUsRow.copy(country = "GB")))
        matcher.rematch(providerId)
        assertEquals(7, matcher.fullRuns)

        // 7) Channel removed
        db.channelDao().deleteIds(listOf(ch2))
        matcher.rematch(providerId)
        assertEquals(8, matcher.fullRuns)
    }

    @Test
    fun manualAndAutomaticLinkChangesInvalidateCache() = runTest {
        val srcA = insertSource(0, "http://epg/a.xml")
        val srcB = insertSource(1, "http://epg/b.xml")
        insertXmltv(srcA, "bbc1.uk", "BBC One")
        insertXmltv(srcB, "alt.uk", "Alt One")
        val ch1 = insertChannel("1", "BBC One", tvgId = "bbc1.uk")

        val matcher = EpgMatcher(db)
        matcher.rematch(providerId)
        assertEquals(1, matcher.fullRuns)

        // Manual link added -> invalidates cache and preserves manual link
        db.epgDao().upsertLinks(listOf(EpgLinkEntity(ch1, srcB, "alt.uk", manual = true)))
        matcher.rematch(providerId)
        assertEquals(2, matcher.fullRuns)
        assertEquals("alt.uk", db.epgDao().link(ch1)?.xmltvId)

        // Manual link removed -> invalidates cache and restores auto link
        db.epgDao().deleteLink(ch1)
        matcher.rematch(providerId)
        assertEquals(3, matcher.fullRuns)
        assertEquals("bbc1.uk", db.epgDao().link(ch1)?.xmltvId)

        // External mutation of automatic link -> invalidates cache and restores desired match
        db.epgDao().upsertLinks(listOf(EpgLinkEntity(ch1, srcB, "alt.uk", manual = false)))
        matcher.rematch(providerId)
        assertEquals(4, matcher.fullRuns)
        assertEquals("bbc1.uk", db.epgDao().link(ch1)?.xmltvId)
    }

    @Test
    fun epgSourceRulesSettingsOwnUrlsAndLiveProgrammesInvalidateCache() = runTest {
        val srcA = insertSource(0, "http://epg/a.xml", gen = 1)
        val srcB = insertSource(1, "http://epg/b.xml", gen = 1)
        insertXmltv(srcA, "bbc1.uk", "BBC One", icon = "https://img/v1.png")
        insertXmltv(srcB, "bbc1.uk", "BBC One", icon = "https://img/b.png")
        val ch1 = insertChannel("1", "BBC One", tvgId = "bbc1.uk")

        var currentSettings = AppSettings(
            guideOrder = listOf(GuideKind.PLAYLIST, GuideKind.USER, GuideKind.OPEN_SOURCE),
            borrowSiblingGuide = true,
            guidesOff = emptySet(),
        )
        var own: Set<String>? = setOf("http://epg/a.xml")
        val nowMs = 1_700_000_000_000L

        val matcher = EpgMatcher(
            db = db,
            settings = { currentSettings },
            now = { nowMs },
            ownUrls = { own },
        )

        matcher.rematch(providerId)
        assertEquals(1, matcher.fullRuns)
        assertEquals("https://img/v1.png", db.channelDao().byProvider(providerId).single { it.id == ch1 }.epgLogo)

        // 1) EPG channel artwork updated without changing matched (sourceId, xmltvId) -> invalidates cache AND updates epgLogo!
        insertXmltv(srcA, "bbc1.uk", "BBC One", icon = "https://img/v2.png")
        matcher.rematch(providerId)
        assertEquals(2, matcher.fullRuns)
        assertEquals("https://img/v2.png", db.channelDao().byProvider(providerId).single { it.id == ch1 }.epgLogo)

        // 2) EPG source generation / lastFetched changed
        val rowA = db.epgDao().sources(providerId).single { it.id == srcA }
        db.epgDao().updateSource(rowA.copy(gen = 2, lastFetched = 2_000L))
        matcher.rematch(providerId)
        assertEquals(3, matcher.fullRuns)

        // 3) Name rule added
        db.ruleDao().insertNameRules(
            listOf(NameRuleEntity(providerId = providerId, order = 99, enabled = true, type = NameRuleType.REGEX, pattern = "^TEST:", replacement = ""))
        )
        matcher.rematch(providerId)
        assertEquals(4, matcher.fullRuns)

        // 4) Guide order changed
        currentSettings = currentSettings.copy(guideOrder = listOf(GuideKind.USER, GuideKind.PLAYLIST))
        matcher.rematch(providerId)
        assertEquals(5, matcher.fullRuns)
        assertEquals(srcB, db.epgDao().link(ch1)?.sourceId)

        // 5) Disabled guides changed
        currentSettings = currentSettings.copy(guidesOff = setOf("http://epg/b.xml"))
        matcher.rematch(providerId)
        assertEquals(6, matcher.fullRuns)
        assertEquals(srcA, db.epgDao().link(ch1)?.sourceId)

        // 6) Sibling guide borrowing toggled
        currentSettings = currentSettings.copy(borrowSiblingGuide = false)
        matcher.rematch(providerId)
        assertEquals(7, matcher.fullRuns)

        // 7) ownUrls changed
        own = setOf("http://epg/a.xml", "http://epg/b.xml")
        matcher.rematch(providerId)
        assertEquals(8, matcher.fullRuns)

        // 8) Live programme availability changed
        db.programmeDao().insertAll(
            listOf(
                ProgrammeEntity(
                    sourceId = srcA,
                    epgChannelKey = ProgrammeEntity.key(srcA, "bbc1.uk"),
                    start = nowMs - 60_000L,
                    stop = nowMs + 60_000L,
                    title = "Live News",
                    desc = null,
                    episodeNum = null,
                    icon = null,
                    gen = 2,
                )
            )
        )
        matcher.rematch(providerId)
        assertEquals(9, matcher.fullRuns)

        // 9) Source removed
        db.epgDao().deleteSource(srcB)
        matcher.rematch(providerId)
        assertEquals(10, matcher.fullRuns)
        assertNotEquals(srcB, db.epgDao().link(ch1)?.sourceId)
    }
}
