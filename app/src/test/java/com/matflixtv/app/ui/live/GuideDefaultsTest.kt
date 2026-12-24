package com.matflixtv.app.ui.live

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.repo.CatalogueSync
import com.matflixtv.app.data.repo.FakeSource
import com.matflixtv.app.data.repo.RailEntry
import com.matflixtv.app.data.settings.SettingsRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GuideDefaultsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var db: AppDatabase

    @Before fun setUp() { db = inMemoryDb() }
    @After fun tearDown() { db.close() }

    private fun cat(
        id: Long,
        name: String,
        providerId: Long = 1L,
        hidden: Boolean = false,
        parentalLock: Boolean = false,
    ) = RailEntry.Provider(
        CategoryEntity(
            id = id,
            providerId = providerId,
            kind = Kind.LIVE,
            remoteId = "r$id",
            name = name,
            sortOrder = id.toInt(),
            hidden = hidden,
            parentalLock = parentalLock,
        )
    )

    @Test
    fun ukSkyTvMatcherHandlesCaseSeparatorAndQualityVariationsWithoutFalsePositives() {
        // Positive matches (Tier 1)
        assertEquals(1, ukSkyTvMatchTier("UK Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("UK| Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("UK | SKY TV"))
        assertEquals(1, ukSkyTvMatchTier("UK - Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("UK: Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("[UK] Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("UK/Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("UK • Sky TV HD"))
        assertEquals(1, ukSkyTvMatchTier("4K - UK | Sky TV"))
        assertEquals(1, ukSkyTvMatchTier("Sky TV UK"))
        assertEquals(1, ukSkyTvMatchTier("Sky TV | UK"))

        // Close Tier 2 match when explicit "TV" is absent
        assertEquals(2, ukSkyTvMatchTier("UK | Sky"))
        assertEquals(2, ukSkyTvMatchTier("UK Sky"))

        // Strict non-matches (must never match unrelated categories)
        assertNull(ukSkyTvMatchTier("UK | Sky Sports"))
        assertNull(ukSkyTvMatchTier("UK Sky Movies"))
        assertNull(ukSkyTvMatchTier("UK | Sky Cinema"))
        assertNull(ukSkyTvMatchTier("UK | Sky News"))
        assertNull(ukSkyTvMatchTier("UK | Sky Kids"))
        assertNull(ukSkyTvMatchTier("UK | Sky Docs"))
        assertNull(ukSkyTvMatchTier("Sky Germany"))
        assertNull(ukSkyTvMatchTier("DE | Sky TV"))
        assertNull(ukSkyTvMatchTier("USA | Entertainment"))
        assertNull(ukSkyTvMatchTier("USA TV"))
        assertNull(ukSkyTvMatchTier("UK | Entertainment"))
    }

    @Test
    fun firstVisitSelectsUkSkyTvRegardlessOfPositionAndPrefersTier1OverTier2() {
        val entries = listOf(
            RailEntry.CatchUp,
            cat(10, "USA | Entertainment"),
            cat(11, "UK | Sky Sports"),
            cat(12, "UK | Sky"),
            cat(13, "UK | SKY TV"),
            cat(14, "UK | News"),
        )

        val selected = resolveGuideEntry(
            entries = entries,
            pendingEntryKey = null,
            currentEntryKey = null,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = null,
            parentalOn = false,
        )

        assertEquals("c13", selected?.key)
    }

    @Test
    fun firstVisitFallsBackWhenUkSkyTvUnavailableOrParentalLocked() {
        val noUkSky = listOf(
            RailEntry.CatchUp,
            cat(20, "USA | Entertainment"),
            cat(21, "UK | Sky Sports"),
            cat(22, "UK | News"),
        )
        val fallback = resolveGuideEntry(
            entries = noUkSky,
            pendingEntryKey = null,
            currentEntryKey = null,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = null,
            parentalOn = false,
        )
        assertEquals("c20", fallback?.key)

        val lockedUkSky = listOf(
            RailEntry.CatchUp,
            cat(30, "UK | Entertainment"),
            cat(31, "UK | Sky TV", parentalLock = true),
        )
        val unlockedFallback = resolveGuideEntry(
            entries = lockedUkSky,
            pendingEntryKey = null,
            currentEntryKey = null,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = null,
            parentalOn = true,
        )
        assertEquals("c30", unlockedFallback?.key)
    }

    @Test
    fun previouslySavedCategoryOverridesUkSkyTvDefaultAcrossRestarts() = runTest {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("guide_prefs.preferences_pb") }
        val repo = SettingsRepository(store)
        repo.update { it.copy(lastGuideCategories = mapOf(1L to "c14", 2L to "fav")) }
        val reloaded = SettingsRepository(store).settings.first()
        assertEquals("c14", reloaded.lastGuideCategories[1L])
        assertEquals("fav", reloaded.lastGuideCategories[2L])

        val entries = listOf(
            cat(10, "USA | Entertainment"),
            cat(13, "UK | Sky TV"),
            cat(14, "UK | News"),
        )
        val restored = resolveGuideEntry(
            entries = entries,
            pendingEntryKey = null,
            currentEntryKey = null,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = reloaded.lastGuideCategories[1L],
            parentalOn = false,
        )
        assertEquals("c14", restored?.key)
    }

    @Test
    fun explicitNavigationAndPlayingChannelOverrideSavedAndDefaultCategory() {
        val entries = listOf(
            RailEntry.Favourites,
            cat(10, "USA | Entertainment"),
            cat(13, "UK | Sky TV"),
            cat(14, "UK | News"),
            cat(15, "UK | Sports"),
        )

        // Priority 1: explicit category navigation (usePlaylistAt) overrides everything else.
        assertEquals(
            "c15",
            resolveGuideEntry(
                entries = entries,
                pendingEntryKey = "c15",
                currentEntryKey = "c14",
                playingCategoryId = 10L,
                savedChannelEntryKey = "fav",
                savedGuideEntryKey = "c14",
                parentalOn = false,
            )?.key,
        )

        // Priority 2: active in-memory category (e.g., returning from Home/VOD/Settings/fullscreen or startOn) wins.
        assertEquals(
            "c14",
            resolveGuideEntry(
                entries = entries,
                pendingEntryKey = null,
                currentEntryKey = "c14",
                playingCategoryId = 10L,
                savedChannelEntryKey = null,
                savedGuideEntryKey = "c15",
                parentalOn = false,
            )?.key,
        )

        // Priority 3: currently playing stream category wins over saved guide category and UK Sky TV default.
        assertEquals(
            "c10",
            resolveGuideEntry(
                entries = entries,
                pendingEntryKey = null,
                currentEntryKey = null,
                playingCategoryId = 10L,
                savedChannelEntryKey = null,
                savedGuideEntryKey = "c14",
                parentalOn = false,
            )?.key,
        )

        // Playing from Favourites keeps Favourites open instead of jumping to UK Sky TV.
        assertEquals(
            "fav",
            resolveGuideEntry(
                entries = entries,
                pendingEntryKey = null,
                currentEntryKey = null,
                playingCategoryId = 10L,
                savedChannelEntryKey = "fav",
                savedGuideEntryKey = "c14",
                parentalOn = false,
            )?.key,
        )
    }

    @Test
    fun matchTvLanguageSyncHidesOnlyForeignLiveCategoriesAndKeepsMoviesAndSeriesVisible() = runTest {
        val p = db.insertTestProvider()
        val sync = CatalogueSync(db, keepLanguage = { "English" })
        val src = FakeSource(
            liveCats = listOf(
                Category("l1", "UK | News", Kind.LIVE),
                Category("l2", "FR | News", Kind.LIVE),
            ),
            vodCats = listOf(
                Category("m1", "UK | Action Movies", Kind.MOVIE),
                Category("m2", "FR | Cinema", Kind.MOVIE),
                Category("m3", "DE | Thriller", Kind.MOVIE),
            ),
            seriesCats = listOf(
                Category("s1", "UK | Drama Series", Kind.SERIES),
                Category("s2", "ES | Series", Kind.SERIES),
            ),
            movieList = listOf(
                Movie("mv1", "m2", "Amelie", null, 2001, 8.3, "http://example.com/movie/1.mkv"),
            ),
            seriesList = listOf(
                Series("sr1", "s2", "La Casa", null, 2017, 8.2),
            ),
        )

        sync.sync(p, src)

        val liveCats = db.categoryDao().byRemoteIds(p, Kind.LIVE).associateBy { it.remoteId }
        val movieCats = db.categoryDao().byRemoteIds(p, Kind.MOVIE).associateBy { it.remoteId }
        val seriesCats = db.categoryDao().byRemoteIds(p, Kind.SERIES).associateBy { it.remoteId }

        assertFalse("English Live TV category should stay visible", liveCats.getValue("l1").hidden)
        assertTrue("Non-English Live TV category should be hidden by Match TV Language", liveCats.getValue("l2").hidden)
        assertFalse("English Movie category must stay visible", movieCats.getValue("m1").hidden)
        assertFalse("French Movie category must NOT be hidden by Live TV Match TV Language", movieCats.getValue("m2").hidden)
        assertFalse("German Movie category must NOT be hidden by Live TV Match TV Language", movieCats.getValue("m3").hidden)
        assertFalse("English Series category must stay visible", seriesCats.getValue("s1").hidden)
        assertFalse("Spanish Series category must NOT be hidden by Live TV Match TV Language", seriesCats.getValue("s2").hidden)
    }

    @Test
    fun temporaryFallbackDuringIncrementalLoadingUpgradesToUkSkyTvWhenAvailable() {
        val usa = cat(10, "USA | Entertainment")
        val ukSkyTv = cat(13, "UK | SKY TV")
        val ukNews = cat(14, "UK | News")

        // Chunk 1: only USA channels have loaded so far -> temporary AUTO_FALLBACK.
        val first = resolveGuideEntryWithOrigin(
            entries = listOf(RailEntry.CatchUp, usa),
            pendingEntryKey = null,
            currentEntryKey = null,
            currentOrigin = GuideSelectionOrigin.NONE,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = null,
            parentalOn = false,
        )
        assertEquals("c10", first.entry?.key)
        assertEquals(GuideSelectionOrigin.AUTO_FALLBACK, first.origin)

        // Chunk 2: UK | SKY TV arrives -> supersedes temporary AUTO_FALLBACK.
        val second = resolveGuideEntryWithOrigin(
            entries = listOf(RailEntry.CatchUp, usa, ukSkyTv, ukNews),
            pendingEntryKey = null,
            currentEntryKey = first.entry?.key,
            currentOrigin = first.origin,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = null,
            parentalOn = false,
        )
        assertEquals("c13", second.entry?.key)
        assertEquals(GuideSelectionOrigin.AUTO_PREFERRED, second.origin)
    }

    @Test
    fun temporaryFallbackDuringIncrementalLoadingStillRestoresSavedCategoryWhenItArrives() {
        val usa = cat(10, "USA | Entertainment")
        val ukSkyTv = cat(13, "UK | SKY TV")
        val ukNews = cat(14, "UK | News")

        val first = resolveGuideEntryWithOrigin(
            entries = listOf(usa),
            pendingEntryKey = null,
            currentEntryKey = null,
            currentOrigin = GuideSelectionOrigin.NONE,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = "c14",
            parentalOn = false,
        )
        assertEquals("c10", first.entry?.key)
        assertEquals(GuideSelectionOrigin.AUTO_FALLBACK, first.origin)

        val second = resolveGuideEntryWithOrigin(
            entries = listOf(usa, ukSkyTv, ukNews),
            pendingEntryKey = null,
            currentEntryKey = first.entry?.key,
            currentOrigin = first.origin,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = "c14",
            parentalOn = false,
        )
        assertEquals("c14", second.entry?.key)
        assertEquals(GuideSelectionOrigin.EXPLICIT, second.origin)
    }

    @Test
    fun explicitSelectionIsPreservedWhenRailUpdatesEvenIfUkSkyTvExists() {
        val usa = cat(10, "USA | Entertainment")
        val ukSkyTv = cat(13, "UK | SKY TV")

        val resolved = resolveGuideEntryWithOrigin(
            entries = listOf(usa, ukSkyTv),
            pendingEntryKey = null,
            currentEntryKey = "c10",
            currentOrigin = GuideSelectionOrigin.EXPLICIT,
            playingCategoryId = null,
            savedChannelEntryKey = null,
            savedGuideEntryKey = "c10",
            parentalOn = false,
        )
        assertEquals("c10", resolved.entry?.key)
        assertEquals(GuideSelectionOrigin.EXPLICIT, resolved.origin)
    }

    @Test
    fun strippedCategoryNameStillMatchesOriginalUkSkyTvNameThroughRailRepository() = runTest {
        val providerId = db.providerDao().insert(
            com.matflixtv.app.data.db.ProviderEntity(
                name = "Matflix TV",
                type = com.matflixtv.app.data.db.ProviderType.XTREAM,
                url = "https://matflixtv.xyz",
                username = "u",
                password = "p",
                userAgent = null,
                streamFormat = com.matflixtv.app.data.model.StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
                categoryStrip = "UK |",
            )
        )
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "usa", name = "USA | Entertainment", sortOrder = 0),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "uksky", name = "UK | SKY TV", sortOrder = 1),
            )
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        val usaId = cats.getValue("usa").id
        val ukSkyId = cats.getValue("uksky").id
        db.channelDao().upsert(
            listOf(
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = usaId, remoteId = "ch1",
                    name = "USA One", logo = null, number = 1, tvgId = null, streamUrl = "http://example.com/1.ts",
                ),
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = ukSkyId, remoteId = "ch2",
                    name = "Sky Showcase", logo = null, number = 2, tvgId = null, streamUrl = "http://example.com/2.ts",
                ),
            )
        )

        val items = com.matflixtv.app.data.repo.RailRepository(db).rail(providerId).first { it.size == 2 }
        val ukEntry = items.map { it.entry }.filterIsInstance<RailEntry.Provider>().first { it.category.id == ukSkyId }
        assertEquals("SKY TV", ukEntry.category.name)
        assertEquals("UK | SKY TV", ukEntry.originalName)

        val preferred = findPreferredGuideEntry(items.map { it.entry }, parentalOn = false)
        assertEquals("c$ukSkyId", preferred?.key)
    }

    @Test
    fun liveViewModelFreshInstallIncrementalLoadSelectsUkSkyTvAndRespectsLaterUserChoice(): Unit = kotlinx.coroutines.runBlocking {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<com.matflixtv.app.IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.playerManager.stop()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { c.db.clearAllTables() }
        c.settings.update { it.copy(lastGuideCategories = emptyMap(), lastLiveChannelId = null, lastLiveEntryKey = null, parentalOn = false) }

        fun awaitMain(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (System.currentTimeMillis() >= deadline) break
                Thread.sleep(10)
            }
            assertTrue("Timed out waiting for condition", condition())
        }

        val providerId = c.db.providerDao().insert(
            com.matflixtv.app.data.db.ProviderEntity(
                name = "Matflix TV",
                type = com.matflixtv.app.data.db.ProviderType.XTREAM,
                url = "https://matflixtv.xyz",
                username = "u",
                password = "p",
                userAgent = null,
                streamFormat = com.matflixtv.app.data.model.StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
        )
        c.providerRepository.setActive(providerId)
        c.db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "usa", name = "USA | Entertainment", sortOrder = 0),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "uksky", name = "UK | SKY TV", sortOrder = 1),
            )
        )
        val cats = c.db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        val usaCatId = cats.getValue("usa").id
        val ukSkyCatId = cats.getValue("uksky").id

        val live = LiveViewModel(app)
        try {
            // Chunk 1: only USA channels are present initially while sync is still running.
            c.db.channelDao().upsert(
                listOf(
                    com.matflixtv.app.data.db.ChannelEntity(
                        providerId = providerId, categoryId = usaCatId, remoteId = "u1",
                        name = "USA Channel", logo = null, number = 1, tvgId = null, streamUrl = "http://127.0.0.1:9/u1.ts",
                    )
                )
            )
            awaitMain { live.entry.value?.key == "c$usaCatId" }
            // Temporary fallback during loading must NOT be persisted as a user preference.
            assertNull(c.settings.settings.first().lastGuideCategories[providerId])

            // Chunk 2: UK | SKY TV channels finish loading.
            c.db.channelDao().upsert(
                listOf(
                    com.matflixtv.app.data.db.ChannelEntity(
                        providerId = providerId, categoryId = ukSkyCatId, remoteId = "k1",
                        name = "Sky Atlantic", logo = null, number = 2, tvgId = null, streamUrl = "http://127.0.0.1:9/k1.ts",
                    )
                )
            )
            awaitMain { live.entry.value?.key == "c$ukSkyCatId" }

            // Entering guide from either Live tab or Home TV Guide shortcut keeps UK | SKY TV.
            live.onEnterGuide()
            assertEquals("c$ukSkyCatId", live.entry.value?.key)

            // Intentional user selection persists and is respected on subsequent guide visits and restarts.
            val usaEntry = live.rail.value.orEmpty().map { it.entry }.first { it.key == "c$usaCatId" }
            live.select(usaEntry)
            awaitMain { live.settings.value.lastGuideCategories[providerId] == "c$usaCatId" }
            live.onEnterGuide()
            assertEquals("c$usaCatId", live.entry.value?.key)

            // Simulated app restart with a fresh LiveViewModel restores USA | Entertainment rather than forcing UK | SKY TV.
            val restarted = LiveViewModel(app)
            awaitMain { restarted.entry.value?.key == "c$usaCatId" }
            restarted.onEnterGuide()
            assertEquals("c$usaCatId", restarted.entry.value?.key)
        } finally {
            c.playerManager.stop()
        }
    }

    @Test
    fun resolveChannelGuideEntrySyncsHomeChannelCategoryHandlesNowPlayingAndFallbacksSafely() {
        val uk4k = cat(10, "UK | 4K")
        val ukSkyTv = cat(11, "UK | SKY TV")
        val customGroup = RailEntry.Custom(
            com.matflixtv.app.data.db.CustomGroupEntity(id = 99L, providerId = 1L, name = "My Channels", sortOrder = 0)
        )
        val entries = listOf(RailEntry.Favourites, RailEntry.Recent, customGroup, uk4k, ukSkyTv)
        val bbcTwo = com.matflixtv.app.data.db.ChannelEntity(
            id = 202L, providerId = 1L, categoryId = 11L, remoteId = "bbc2",
            name = "UK: BBC Two HD", logo = null, number = 102, tvgId = null, streamUrl = "http://127.0.0.1:9/bbc2.ts",
        )

        // Opening BBC Two from Home Favourites while previously in UK | 4K switches to UK | SKY TV.
        val fromHome = resolveChannelGuideEntry(
            channel = bbcTwo,
            entries = entries,
            currentEntry = uk4k,
            currentEntryChannelIds = setOf(101L),
            preserveExistingCategory = false,
            isFavourite = true,
        )
        assertEquals("c11", fromHome?.key)

        // Opening Now Playing while already browsing BBC Two inside Favourites preserves Favourites.
        val nowPlayingInFav = resolveChannelGuideEntry(
            channel = bbcTwo,
            entries = entries,
            currentEntry = RailEntry.Favourites,
            currentEntryChannelIds = setOf(202L, 203L),
            preserveExistingCategory = true,
            isFavourite = true,
        )
        assertEquals("fav", nowPlayingInFav?.key)

        // Opening Now Playing when current category does NOT contain BBC Two repairs to UK | SKY TV.
        val nowPlayingMismatch = resolveChannelGuideEntry(
            channel = bbcTwo,
            entries = entries,
            currentEntry = uk4k,
            currentEntryChannelIds = setOf(101L),
            preserveExistingCategory = true,
            isFavourite = true,
        )
        assertEquals("c11", nowPlayingMismatch?.key)

        // When the original provider category is hidden/removed, fall back to Custom -> Favourites -> Recent containing it.
        val withoutSky = listOf(RailEntry.Favourites, RailEntry.Recent, customGroup, uk4k)
        assertEquals(
            customGroup.key,
            resolveChannelGuideEntry(
                channel = bbcTwo,
                entries = withoutSky,
                currentEntry = uk4k,
                currentEntryChannelIds = setOf(101L),
                preserveExistingCategory = false,
                customGroupIdsContainingChannel = setOf(99L),
                isFavourite = true,
            )?.key,
        )
        assertEquals(
            "fav",
            resolveChannelGuideEntry(
                channel = bbcTwo,
                entries = withoutSky,
                currentEntry = uk4k,
                currentEntryChannelIds = setOf(101L),
                preserveExistingCategory = false,
                isFavourite = true,
            )?.key,
        )

        // If NO visible category contains the channel, return null (never select an unrelated category like UK | 4K).
        assertNull(
            resolveChannelGuideEntry(
                channel = bbcTwo,
                entries = listOf(uk4k),
                currentEntry = uk4k,
                currentEntryChannelIds = setOf(101L),
                preserveExistingCategory = false,
                isFavourite = false,
                isRecent = false,
            )
        )
    }

    @Test
    fun resolveZapTargetBlocksStaleOrUnrelatedCategoryListsAndWrapsOnceSynced() {
        // Stale listing key while category switch is still loading -> refuse to zap inside old category.
        assertNull(
            resolveZapTarget(
                listedKey = "c10",
                activeEntryKey = "c11",
                listedChannelIds = listOf(101L, 102L),
                currentChannelId = 202L,
                delta = 1,
            )
        )
        // Current channel missing from loaded list -> never jump to list.first() in an unrelated category.
        assertNull(
            resolveZapTarget(
                listedKey = "c10",
                activeEntryKey = "c10",
                listedChannelIds = listOf(101L, 102L),
                currentChannelId = 202L,
                delta = 1,
            )
        )
        // Once synced to the target category containing currentChannelId, zaps and wraps cleanly.
        assertEquals(
            203L,
            resolveZapTarget(
                listedKey = "c11",
                activeEntryKey = "c11",
                listedChannelIds = listOf(201L, 202L, 203L),
                currentChannelId = 202L,
                delta = 1,
            ),
        )
        assertEquals(
            201L,
            resolveZapTarget(
                listedKey = "c11",
                activeEntryKey = "c11",
                listedChannelIds = listOf(201L, 202L, 203L),
                currentChannelId = 203L,
                delta = 1,
            ),
        )
    }

    @Test
    fun openChannelFromHomeSynchronisesGuideCategoryZapListAndPersistedStateFromUk4kToUkSkyTv(): Unit = kotlinx.coroutines.runBlocking {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<com.matflixtv.app.IptvApp>()
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val c = app.container
        c.playerManager.stop()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { c.db.clearAllTables() }
        c.settings.update { it.copy(lastGuideCategories = emptyMap(), lastLiveChannelId = null, lastLiveEntryKey = null, parentalOn = false) }

        fun awaitMain(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!condition()) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (System.currentTimeMillis() >= deadline) break
                Thread.sleep(10)
            }
            assertTrue("Timed out waiting for condition", condition())
        }

        val providerId = c.db.providerDao().insert(
            com.matflixtv.app.data.db.ProviderEntity(
                name = "Matflix TV",
                type = com.matflixtv.app.data.db.ProviderType.XTREAM,
                url = "https://matflixtv.xyz",
                username = "u",
                password = "p",
                userAgent = null,
                streamFormat = com.matflixtv.app.data.model.StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
        )
        c.providerRepository.setActive(providerId)
        c.db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "uk4k", name = "UK | 4K", sortOrder = 0),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "uksky", name = "UK | SKY TV", sortOrder = 1),
            )
        )
        val cats = c.db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        val uk4kId = cats.getValue("uk4k").id
        val ukSkyId = cats.getValue("uksky").id

        c.db.channelDao().upsert(
            listOf(
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = uk4kId, remoteId = "tnt4k",
                    name = "UK: TNT Sports Ultimate 4K", logo = null, number = 1, tvgId = null, streamUrl = "http://127.0.0.1:9/tnt4k.ts",
                ),
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = uk4kId, remoteId = "sky4k",
                    name = "UK: Sky Sports Main Event 4K", logo = null, number = 2, tvgId = null, streamUrl = "http://127.0.0.1:9/sky4k.ts",
                ),
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = ukSkyId, remoteId = "bbc1",
                    name = "UK: BBC One HD", logo = null, number = 101, tvgId = null, streamUrl = "http://127.0.0.1:9/bbc1.ts",
                ),
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = ukSkyId, remoteId = "bbc2",
                    name = "UK: BBC Two HD", logo = null, number = 102, tvgId = null, streamUrl = "http://127.0.0.1:9/bbc2.ts",
                ),
                com.matflixtv.app.data.db.ChannelEntity(
                    providerId = providerId, categoryId = ukSkyId, remoteId = "itv1",
                    name = "UK: ITV 1 HD", logo = null, number = 103, tvgId = null, streamUrl = "http://127.0.0.1:9/itv1.ts",
                ),
            )
        )
        val allChannels = c.db.channelDao().byProvider(providerId).associateBy { it.remoteId }
        val tnt4k = allChannels.getValue("tnt4k")
        val bbc2 = allChannels.getValue("bbc2")
        val itv1 = allChannels.getValue("itv1")

        // BBC Two is favourited so it appears in Home › Favourites On Now.
        c.db.favouriteDao().add(
            com.matflixtv.app.data.db.FavouriteEntity(providerId, Kind.LIVE, bbc2.id, System.currentTimeMillis())
        )

        val live = LiveViewModel(app)
        try {
            awaitMain { live.rail.value.orEmpty().any { it.entry.key == "c$uk4kId" } && live.rail.value.orEmpty().any { it.entry.key == "c$ukSkyId" } }
            val uk4kEntry = live.rail.value.orEmpty().map { it.entry }.first { it.key == "c$uk4kId" }

            // User was watching TNT Sports 4K in UK | 4K.
            live.select(uk4kEntry)
            live.focused.value = tnt4k
            awaitMain { live.listing.value.first == "c$uk4kId" && live.channels.value.any { it.id == tnt4k.id } }

            // User goes to Home and selects BBC Two from Favourites On Now.
            live.openChannelFromHome(bbc2, preserveExistingCategory = false)
            assertEquals("c$ukSkyId", live.entry.value?.key)
            assertEquals(bbc2.id, live.focused.value?.id)

            // Wait for UK | SKY TV channel listing and persisted settings to synchronise.
            awaitMain { live.listing.value.first == "c$ukSkyId" && live.channels.value.any { it.id == bbc2.id } }
            awaitMain { live.settings.value.lastGuideCategories[providerId] == "c$ukSkyId" && live.settings.value.lastLiveChannelId == bbc2.id }

            // Pressing Up/Down in fullscreen zaps within UK | SKY TV (BBC Two -> ITV 1), never UK | 4K.
            live.zapBy(1)
            assertEquals(itv1.id, live.focused.value?.id)
            assertEquals("c$ukSkyId", live.entry.value?.key)

            // Deliberate Favourites browsing inside TV Guide + returning via Home Now Playing preserves Favourites.
            val favEntry = live.rail.value.orEmpty().map { it.entry }.first { it == RailEntry.Favourites }
            live.select(favEntry)
            live.focused.value = bbc2
            awaitMain { live.listing.value.first == "fav" && live.channels.value.any { it.id == bbc2.id } }
            live.openChannelFromHome(bbc2, preserveExistingCategory = true)
            assertEquals("fav", live.entry.value?.key)
        } finally {
            c.playerManager.stop()
        }
    }
}

