package org.imdtv.iptvtv.ui.live

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.imdtv.iptvtv.data.db.AppDatabase
import org.imdtv.iptvtv.data.db.CategoryEntity
import org.imdtv.iptvtv.data.db.inMemoryDb
import org.imdtv.iptvtv.data.db.insertTestProvider
import org.imdtv.iptvtv.data.model.Category
import org.imdtv.iptvtv.data.model.Kind
import org.imdtv.iptvtv.data.model.Movie
import org.imdtv.iptvtv.data.model.Series
import org.imdtv.iptvtv.data.repo.CatalogueSync
import org.imdtv.iptvtv.data.repo.FakeSource
import org.imdtv.iptvtv.data.repo.RailEntry
import org.imdtv.iptvtv.data.settings.SettingsRepository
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
}
