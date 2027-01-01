package com.matflixtv.app.data.db

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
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
    fun resolveEffectiveVodOrderAndSettingsTransitionsAreConsistentAcrossAllModes() {
        // IPTV randomises whenever randomisePlaylistCatalogues is enabled; respects vodSort when disabled.
        assertEquals(
            VodEffectiveOrder.RANDOM,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.AZ, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.RANDOM,
            resolveEffectiveVodOrder(ProviderType.M3U, VodSort.PLAYLIST, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.RANDOM,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.ADDED, randomisePlaylistCatalogues = true),
        )
        assertEquals(
            VodEffectiveOrder.AZ,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.AZ, randomisePlaylistCatalogues = false),
        )
        assertEquals(
            VodEffectiveOrder.PLAYLIST,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.PLAYLIST, randomisePlaylistCatalogues = false),
        )
        assertEquals(
            VodEffectiveOrder.ADDED,
            resolveEffectiveVodOrder(ProviderType.XTREAM, VodSort.ADDED, randomisePlaylistCatalogues = false),
        )

        // Manual VOD sort choices consistently disable randomisation across ALL three sort options.
        val starting = AppSettings()
        assertTrue(starting.randomisePlaylistCatalogues)
        for (sort in VodSort.entries) {
            val updated = applyManualVodSort(starting, sort)
            assertFalse("Choosing $sort must turn randomisePlaylistCatalogues off", updated.randomisePlaylistCatalogues)
            assertEquals(sort, updated.vodSort)
            val expectedOrder = when (sort) {
                VodSort.AZ -> VodEffectiveOrder.AZ
                VodSort.PLAYLIST -> VodEffectiveOrder.PLAYLIST
                VodSort.ADDED -> VodEffectiveOrder.ADDED
            }
            assertEquals(
                expectedOrder,
                resolveEffectiveVodOrder(ProviderType.XTREAM, updated.vodSort, updated.randomisePlaylistCatalogues),
            )
        }

        // Turning randomisation back on immediately restores RANDOM even from ADDED; turning off reverts to AZ.
        val afterAdded = applyManualVodSort(starting, VodSort.ADDED)
        val reEnabled = applyRandomisePlaylistCatalogues(afterAdded, true)
        assertTrue(reEnabled.randomisePlaylistCatalogues)
        assertEquals(
            VodEffectiveOrder.RANDOM,
            resolveEffectiveVodOrder(ProviderType.XTREAM, reEnabled.vodSort, reEnabled.randomisePlaylistCatalogues),
        )
        val disabledAgain = applyRandomisePlaylistCatalogues(reEnabled, false)
        assertFalse(disabledAgain.randomisePlaylistCatalogues)
        assertEquals(VodSort.AZ, disabledAgain.vodSort)
        assertEquals(
            VodEffectiveOrder.AZ,
            resolveEffectiveVodOrder(ProviderType.XTREAM, disabledAgain.vodSort, disabledAgain.randomisePlaylistCatalogues),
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
        assertEquals(
            VodEffectiveOrder.ADDED,
            resolveEffectiveVodOrder(ProviderType.PLEX, VodSort.ADDED, randomisePlaylistCatalogues = true),
        )
    }

    @Test
    fun freshInstallDefaultsToRandomisedWhileExistingPersistedVodSortPreferencesArePreserved() = runTest {
        assertTrue(AppSettings().randomisePlaylistCatalogues)

        // 1. Fresh install (empty DataStore) -> randomisePlaylistCatalogues defaults to true.
        val freshStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "fresh_prefs.preferences_pb") },
        )
        val freshRepo = SettingsRepository(freshStore)
        val freshSettings = freshRepo.settings.first()
        assertTrue(freshSettings.randomisePlaylistCatalogues)
        assertEquals(VodSort.AZ, freshSettings.vodSort)

        // 2. Existing installation with only unrelated preferences (no vod_sort key) -> receives randomise default true.
        val unrelatedStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "unrelated_prefs.preferences_pb") },
        )
        unrelatedStore.edit { p ->
            p[androidx.datastore.preferences.core.booleanPreferencesKey("clock_24h")] = false
        }
        val unrelatedRepo = SettingsRepository(unrelatedStore)
        assertTrue(unrelatedRepo.settings.first().randomisePlaylistCatalogues)

        // 3. Existing 1.4.0 installations with persisted vod_sort (AZ, PLAYLIST, ADDED) and no
        //    migration/explicit marker default to randomisePlaylistCatalogues = true and remain
        //    eligible for one-time migration even after an unrelated startup settings update.
        for (legacySort in VodSort.entries) {
            val upgradeStore = PreferenceDataStoreFactory.create(
                scope = backgroundScope,
                produceFile = { File(tmp.root, "upgrade_${legacySort.name.lowercase()}.preferences_pb") },
            )
            upgradeStore.edit { p ->
                p[androidx.datastore.preferences.core.stringPreferencesKey("vod_sort")] = legacySort.name
            }
            val upgradeRepo = SettingsRepository(upgradeStore)
            val firstRead = upgradeRepo.settings.first()
            assertTrue(
                "1.4.0 upgrade with vod_sort=${legacySort.name} must enable randomisation by default",
                firstRead.randomisePlaylistCatalogues,
            )
            assertEquals(legacySort, firstRead.vodSort)

            // An unrelated startup update before migration must NOT prematurely stamp the migration marker.
            upgradeRepo.update { it.copy(clock24h = false) }
            val afterUnrelatedUpdate = SettingsRepository(upgradeStore).settings.first()
            assertTrue(afterUnrelatedUpdate.randomisePlaylistCatalogues)
            assertEquals(legacySort, afterUnrelatedUpdate.vodSort)
            assertTrue(
                "One-time migration must still execute after an unrelated pre-migration update",
                upgradeRepo.migrateRandomisePlaylistCataloguesV141(),
            )
        }

        // 4. Existing newer development installation with an explicit post-1.4.0 disable choice
        //    preserves randomisePlaylistCatalogues = false and its stored sort order.
        val explicitStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "explicit_disabled.preferences_pb") },
        )
        explicitStore.edit { p ->
            p[androidx.datastore.preferences.core.stringPreferencesKey("vod_sort")] = VodSort.PLAYLIST.name
            p[androidx.datastore.preferences.core.booleanPreferencesKey("randomise_playlist_catalogues")] = false
            p[SettingsRepository.KEY_RANDOMISE_CATALOGUES_EXPLICIT] = true
        }
        val explicitRepo = SettingsRepository(explicitStore)
        assertFalse(explicitRepo.settings.first().randomisePlaylistCatalogues)
        assertEquals(VodSort.PLAYLIST, explicitRepo.settings.first().vodSort)
        explicitRepo.update { it.copy(clock24h = false) }
        assertFalse(SettingsRepository(explicitStore).settings.first().randomisePlaylistCatalogues)
        assertEquals(VodSort.PLAYLIST, SettingsRepository(explicitStore).settings.first().vodSort)

        // 5. Explicit UI toggle transitions persist cleanly across SettingsRepository instances.
        freshRepo.update { applyManualVodSort(it, VodSort.ADDED) }
        assertFalse(SettingsRepository(freshStore).settings.first().randomisePlaylistCatalogues)
        assertEquals(VodSort.ADDED, SettingsRepository(freshStore).settings.first().vodSort)

        freshRepo.update { applyRandomisePlaylistCatalogues(it, true) }
        assertTrue(SettingsRepository(freshStore).settings.first().randomisePlaylistCatalogues)

        freshRepo.update { applyRandomisePlaylistCatalogues(it, false) }
        assertFalse(SettingsRepository(freshStore).settings.first().randomisePlaylistCatalogues)
        assertEquals(VodSort.AZ, SettingsRepository(freshStore).settings.first().vodSort)
    }

    @Test
    fun backupRestorePreservesExplicitSortPreferencesAndNewRandomiseFlag() {
        // 1. 1.4.1+ backup preserves explicit false and explicit true values.
        val exportedOff = encodeBackup(
            Backup(playlists = emptyList(), settings = BSettings.of(AppSettings(vodSort = VodSort.PLAYLIST, randomisePlaylistCatalogues = false))),
        )
        val restoredOff = decodeBackup(exportedOff).settings.toAppSettings(AppSettings(randomisePlaylistCatalogues = true))
        assertFalse(restoredOff.randomisePlaylistCatalogues)
        assertEquals(VodSort.PLAYLIST, restoredOff.vodSort)

        val exportedOn = encodeBackup(
            Backup(playlists = emptyList(), settings = BSettings.of(AppSettings(vodSort = VodSort.AZ, randomisePlaylistCatalogues = true))),
        )
        val restoredOn = decodeBackup(exportedOn).settings.toAppSettings(AppSettings(randomisePlaylistCatalogues = false))
        assertTrue(restoredOn.randomisePlaylistCatalogues)

        // 2. Legacy 1.4.0 backup containing explicit vodSort (without randomisePlaylistCatalogues)
        //    restores randomisePlaylistCatalogues = false even onto a fresh device where current=true.
        for (legacySort in VodSort.entries) {
            val legacyWithVodSort = """{"version":1,"playlists":[],"settings":{"vodTabs":true,"vodSort":"${legacySort.name}"}}"""
            val restoredLegacy = decodeBackup(legacyWithVodSort).settings.toAppSettings(
                AppSettings(randomisePlaylistCatalogues = true),
            )
            assertFalse(
                "Legacy backup with explicit vodSort=${legacySort.name} must disable randomisation",
                restoredLegacy.randomisePlaylistCatalogues,
            )
            assertEquals(legacySort, restoredLegacy.vodSort)
        }

        // 3. Legacy partial backup missing BOTH randomisePlaylistCatalogues and vodSort preserves device state.
        val legacyPartial = """{"version":1,"playlists":[],"settings":{"vodTabs":true}}"""
        val preservedFalse = decodeBackup(legacyPartial).settings.toAppSettings(AppSettings(randomisePlaylistCatalogues = false))
        assertFalse(preservedFalse.randomisePlaylistCatalogues)
        val preservedTrue = decodeBackup(legacyPartial).settings.toAppSettings(AppSettings(randomisePlaylistCatalogues = true))
        assertTrue(preservedTrue.randomisePlaylistCatalogues)
    }

    @Test
    fun v141OneTimeMigrationEnablesRandomisationOnUpgradeFrom140AndNeverReEnablesAfterUserDisables() = runTest {
        // 1. Existing 1.4.0 installations with persisted vod_sort (including AZ, PLAYLIST, ADDED)
        //    receive randomisePlaylistCatalogues = true once via migrateRandomisePlaylistCataloguesV141().
        for (legacySort in VodSort.entries) {
            val upgradeStore = PreferenceDataStoreFactory.create(
                scope = backgroundScope,
                produceFile = { File(tmp.root, "v141_upgrade_${legacySort.name.lowercase()}.preferences_pb") },
            )
            upgradeStore.edit { p ->
                p[androidx.datastore.preferences.core.stringPreferencesKey("vod_sort")] = legacySort.name
            }
            val repo = SettingsRepository(upgradeStore)

            assertTrue(
                "First migration run on 1.4.0 upgrade (${legacySort.name}) must migrate",
                repo.migrateRandomisePlaylistCataloguesV141(),
            )
            val afterMigration = repo.settings.first()
            assertTrue(afterMigration.randomisePlaylistCatalogues)
            assertEquals(
                VodEffectiveOrder.RANDOM,
                resolveEffectiveVodOrder(ProviderType.XTREAM, afterMigration.vodSort, afterMigration.randomisePlaylistCatalogues),
            )

            // Re-running migration on subsequent launches is a strict no-op.
            assertFalse(SettingsRepository(upgradeStore).migrateRandomisePlaylistCataloguesV141())

            // Disabling randomisation restores alphabetical order and must NEVER be re-enabled by future launches.
            repo.update { applyRandomisePlaylistCatalogues(it, false) }
            val disabled = SettingsRepository(upgradeStore).settings.first()
            assertFalse(disabled.randomisePlaylistCatalogues)
            assertEquals(VodSort.AZ, disabled.vodSort)
            assertEquals(
                VodEffectiveOrder.AZ,
                resolveEffectiveVodOrder(ProviderType.XTREAM, disabled.vodSort, disabled.randomisePlaylistCatalogues),
            )

            assertFalse(SettingsRepository(upgradeStore).migrateRandomisePlaylistCataloguesV141())
            val afterNextLaunch = SettingsRepository(upgradeStore).settings.first()
            assertFalse(afterNextLaunch.randomisePlaylistCatalogues)
            assertEquals(VodSort.AZ, afterNextLaunch.vodSort)

            // Explicit manual sort choice after migration is also respected permanently.
            repo.update { applyManualVodSort(it, VodSort.ADDED) }
            assertFalse(SettingsRepository(upgradeStore).migrateRandomisePlaylistCataloguesV141())
            val afterManualSort = SettingsRepository(upgradeStore).settings.first()
            assertFalse(afterManualSort.randomisePlaylistCatalogues)
            assertEquals(VodSort.ADDED, afterManualSort.vodSort)
        }

        // 2. Fresh install: randomisation is enabled by default, migration stamps completion marker,
        //    and turning randomisation off persists across restarts.
        val freshStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "v141_fresh.preferences_pb") },
        )
        val freshRepo = SettingsRepository(freshStore)
        assertTrue(freshRepo.settings.first().randomisePlaylistCatalogues)
        assertTrue(freshRepo.migrateRandomisePlaylistCataloguesV141())
        assertTrue(freshRepo.settings.first().randomisePlaylistCatalogues)
        freshRepo.update { applyRandomisePlaylistCatalogues(it, false) }
        assertFalse(SettingsRepository(freshStore).migrateRandomisePlaylistCataloguesV141())
        assertFalse(SettingsRepository(freshStore).settings.first().randomisePlaylistCatalogues)
        assertEquals(VodSort.AZ, SettingsRepository(freshStore).settings.first().vodSort)

        // 3. Pre-migration passive false (written without migration or explicit-choice marker) is
        //    migrated once to true, while Stremio catalogue ordering stays PROVIDER_DEFAULT.
        val passiveFalseStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "v141_passive_false.preferences_pb") },
        )
        passiveFalseStore.edit { p ->
            p[androidx.datastore.preferences.core.stringPreferencesKey("vod_sort")] = VodSort.AZ.name
            p[androidx.datastore.preferences.core.booleanPreferencesKey("randomise_playlist_catalogues")] = false
        }
        val passiveRepo = SettingsRepository(passiveFalseStore)
        assertTrue(passiveRepo.migrateRandomisePlaylistCataloguesV141())
        assertTrue(SettingsRepository(passiveFalseStore).settings.first().randomisePlaylistCatalogues)
        assertFalse(SettingsRepository(passiveFalseStore).migrateRandomisePlaylistCataloguesV141())
        assertEquals(
            VodEffectiveOrder.PROVIDER_DEFAULT,
            resolveEffectiveVodOrder(ProviderType.STREMIO, VodSort.AZ, true),
        )

        // 4. Explicit user disable choice on a newer dev installation is preserved untouched by migration.
        val explicitDevStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "v141_explicit_dev.preferences_pb") },
        )
        explicitDevStore.edit { p ->
            p[androidx.datastore.preferences.core.stringPreferencesKey("vod_sort")] = VodSort.AZ.name
            p[androidx.datastore.preferences.core.booleanPreferencesKey("randomise_playlist_catalogues")] = false
            p[SettingsRepository.KEY_RANDOMISE_CATALOGUES_EXPLICIT] = true
        }
        val explicitDevRepo = SettingsRepository(explicitDevStore)
        assertFalse(explicitDevRepo.migrateRandomisePlaylistCataloguesV141())
        val afterExplicitMigration = SettingsRepository(explicitDevStore).settings.first()
        assertFalse(afterExplicitMigration.randomisePlaylistCatalogues)
        assertEquals(VodSort.AZ, afterExplicitMigration.vodSort)
    }
}
