package com.matflixtv.app.data.db

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.matflixtv.app.data.backup.BSettings
import com.matflixtv.app.data.backup.Backup
import com.matflixtv.app.data.backup.decodeBackup
import com.matflixtv.app.data.backup.encodeBackup
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.settings.VodSort
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
class PlaylistRandomisationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = inMemoryDb()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun movieAndSeriesRandomQueriesAreDeterministicWithinSessionPaginationSafeAndVaryAcrossSessions() = runTest {
        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.MOVIE, remoteId = "m1", name = "Action"),
                CategoryEntity(providerId = providerId, kind = Kind.MOVIE, remoteId = "m2", name = "Comedy"),
                CategoryEntity(providerId = providerId, kind = Kind.SERIES, remoteId = "s1", name = "Drama"),
            ),
        )
        val cats = db.categoryDao().allKinds(providerId)
        val movieCat1 = cats.first { it.remoteId == "m1" }.id
        val movieCat2 = cats.first { it.remoteId == "m2" }.id
        val seriesCat = cats.first { it.remoteId == "s1" }.id

        val movies1 = (1..30).map { i ->
            MovieEntity(
                providerId = providerId,
                categoryId = movieCat1,
                remoteId = "mv-$i",
                name = "Movie %02d".format(i),
                poster = null,
                year = 2020,
                rating = 7.5,
                streamUrl = "http://example/$i.mkv",
                addedAt = i.toLong(),
            )
        }
        val movies2 = (31..45).map { i ->
            MovieEntity(
                providerId = providerId,
                categoryId = movieCat2,
                remoteId = "mv-$i",
                name = "Movie %02d".format(i),
                poster = null,
                year = 2021,
                rating = 7.8,
                streamUrl = "http://example/$i.mkv",
                addedAt = i.toLong(),
            )
        }
        val series = (1..24).map { i ->
            SeriesEntity(
                providerId = providerId,
                categoryId = seriesCat,
                remoteId = "sr-$i",
                name = "Series %02d".format(i),
                poster = null,
                year = 2022,
                rating = 8.1,
                addedAt = i.toLong(),
            )
        }
        db.movieDao().upsert(movies1 + movies2)
        db.seriesDao().upsert(series)

        val seedA = SessionVodRandomSeed.generate(Random(101))
        val seedB = SessionVodRandomSeed.generate(Random(202))

        // 1) Repeated single-category queries with the same session seed return identical order.
        val firstPass = db.movieDao().inCategoryRandom(movieCat1, 30, 0, seedA.seedA, seedA.seedB).map { it.id }
        val secondPass = db.movieDao().inCategoryRandom(movieCat1, 30, 0, seedA.seedA, seedA.seedB).map { it.id }
        assertEquals(firstPass, secondPass)

        // 2) Paginated LIMIT/OFFSET pages stitch together with zero duplicates and zero missing titles.
        val paged = (0 until 30 step 7).flatMap { offset ->
            db.movieDao().inCategoryRandom(movieCat1, 7, offset, seedA.seedA, seedA.seedB).map { it.id }
        }
        assertEquals(firstPass, paged)
        assertEquals(30, paged.distinct().size)

        // 3) Order is actually randomised (not plain alphabetical/insertion order) and changes with a new session seed.
        val alphabetical = db.movieDao().inCategory(movieCat1, 30, "AZ").map { it.id }
        assertNotEquals(alphabetical, firstPass)
        val newSessionPass = db.movieDao().inCategoryRandom(movieCat1, 30, 0, seedB.seedA, seedB.seedB).map { it.id }
        assertNotEquals(firstPass, newSessionPass)
        assertEquals(firstPass.toSet(), newSessionPass.toSet())

        // 4) Multi-category ("All as one list") randomisation is also deterministic and pagination-safe.
        val allFull = db.movieDao().inCategoriesRandom(listOf(movieCat1, movieCat2), 50, 0, seedA.seedA, seedA.seedB).map { it.id }
        val allPaged = (0 until 45 step 10).flatMap { offset ->
            db.movieDao().inCategoriesRandom(listOf(movieCat1, movieCat2), 10, offset, seedA.seedA, seedA.seedB).map { it.id }
        }
        assertEquals(45, allFull.size)
        assertEquals(allFull, allPaged)
        assertEquals(45, allPaged.distinct().size)

        // 5) Series randomisation matches the exact same guarantees.
        val seriesFull = db.seriesDao().inCategoryRandom(seriesCat, 24, 0, seedA.seedA, seedA.seedB).map { it.id }
        val seriesPaged = (0 until 24 step 5).flatMap { offset ->
            db.seriesDao().inCategoryRandom(seriesCat, 5, offset, seedA.seedA, seedA.seedB).map { it.id }
        }
        assertEquals(seriesFull, seriesPaged)
        assertEquals(24, seriesPaged.distinct().size)
        val seriesOtherSession = db.seriesDao().inCategoryRandom(seriesCat, 24, 0, seedB.seedA, seedB.seedB).map { it.id }
        assertNotEquals(seriesFull, seriesOtherSession)
    }

    @Test
    fun resolveEffectiveVodOrderRandomisesIptvOnlyAndPreservesStremioAndManualSort() {
        // IPTV defaults to randomised when enabled, reverts to A-Z when disabled.
        assertEquals(
            VodEffectiveOrder.RANDOM,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.AZ, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.RANDOM,
            resolveEffectiveVodOrder(ProviderType.M3U, VodSort.PLAYLIST, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.AZ,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.AZ, randomisePlaylistCatalogues = false),
        )
        assertEquals(
            VodEffectiveOrder.PLAYLIST,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.PLAYLIST, randomisePlaylistCatalogues = false),
        )
        // Explicit Recently Added manual sort is respected even if randomise flag is true.
        assertEquals(
            VodEffectiveOrder.ADDED,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.ADDED, randomisePlaylistCatalogues = true),
        )

        // Stremio catalogues are NEVER randomised or alphabetised (Latest, Trending, Netflix, Disney+ keep native order).
        assertEquals(
            VodEffectiveOrder.PLAYLIST,
            resolveEffectiveVodOrder(ProviderType.STREMIO, VodSort.AZ, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.PLAYLIST,
            resolveEffectiveVodOrder(ProviderType.STREMIO, VodSort.ADDED, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.PLAYLIST,
            resolveEffectiveVodOrder(ProviderType.STREMIO, VodSort.AZ, randomisePlaylistCatalogues = false),
        )

        // Media servers are never randomised.
        assertEquals(
            VodEffectiveOrder.AZ,
            resolveEffectiveVodOrder(ProviderType.PLEX, VodSort.AZ, randomisePlaylistCatalogues = true),
        )
    }

    @Test
    fun settingDefaultsToTruePersistsInDataStoreAndPreservesBackwardCompatibleBackups() = runTest {
        assertTrue(AppSettings().randomisePlaylistCatalogues)

        val store = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "vod_random_prefs.preferences_pb") },
        )
        val repo = SettingsRepository(store)

        // Fresh install or 1.4.0 upgrade (absent DataStore key) defaults to enabled.
        assertTrue(repo.settings.first().randomisePlaylistCatalogues)

        // Disabling persists immediately.
        repo.update { it.copy(randomisePlaylistCatalogues = false) }
        assertFalse(repo.settings.first().randomisePlaylistCatalogues)

        // Backup round-trip includes explicit false value.
        val exported = encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(repo.settings.first())))
        val decoded = decodeBackup(exported)
        val restored = decoded.settings.toAppSettings(AppSettings(randomisePlaylistCatalogues = true))
        assertFalse(restored.randomisePlaylistCatalogues)

        // Older 1.4.0 backup missing `randomisePlaylistCatalogues` preserves the device's existing preference.
        val legacyJson = """{"version":1,"playlists":[],"settings":{"vodTabs":true}}"""
        val legacyDecoded = decodeBackup(legacyJson)
        val preserved = legacyDecoded.settings.toAppSettings(AppSettings(randomisePlaylistCatalogues = false))
        assertFalse(preserved.randomisePlaylistCatalogues)
    }
}
