package com.matflixtv.app.data.repo

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.ui.resolveFocusIndexAfterRemoval
import com.matflixtv.app.ui.resolveFocusKeyAfterRemoval
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Regression tests for removing individual items from Continue Watching (movies & series)
 * and Channel History, verifying progress preservation, persistence across restarts and
 * playlist refreshes, cross-source consistency, automatic reappearance on playback, and
 * D-pad focus restoration.
 */
@RunWith(RobolectricTestRunner::class)
class ContinueWatchingAndChannelHistoryRemovalTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var db: AppDatabase

    @Before fun setUp() { db = inMemoryDb() }
    @After fun tearDown() { db.close() }

    private fun openDismissals(file: File): Pair<ContinueWatchingDismissals, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        return ContinueWatchingDismissals(store) to scope
    }

    @Test
    fun dismissingMovieHidesFromContinueWatchingWhilePreservingSavedProgressAndPersistingAcrossRestart() = runTest {
        val p = db.insertTestProvider()
        val movieProgress = ProgressEntity(
            providerId = p,
            kind = Kind.MOVIE,
            itemId = 42L,
            positionMs = 1_800_000L,
            durationMs = 5_400_000L,
            updatedAt = 10_000L,
            completed = false,
            episode = "",
        )
        db.progressDao().upsert(movieProgress)

        val file = File(temp.newFolder(), "cw_movie.preferences_pb")
        val (dismissals1, scope1) = openDismissals(file)
        try {
            dismissals1.dismiss(
                listOf(
                    ContinueWatchingDismissals.Target(
                        providerId = p,
                        kind = Kind.MOVIE,
                        itemId = 42L,
                        remoteId = "xtream_movie_42",
                        name = "Inception",
                        year = 2010,
                        latestProgressUpdatedAt = movieProgress.updatedAt,
                    ),
                ),
                atMs = 15_000L,
            )
            val map1 = dismissals1.dismissed.first()
            assertTrue(
                ContinueWatchingDismissals.isDismissed(
                    dismissed = map1,
                    providerId = p,
                    kind = Kind.MOVIE,
                    itemId = 42L,
                    remoteId = "xtream_movie_42",
                    name = "Inception",
                    year = 2010,
                    latestUpdatedAt = movieProgress.updatedAt,
                ),
            )
        } finally {
            scope1.cancel()
        }

        // Saved playback progress in Room MUST remain untouched.
        val saved = db.progressDao().observe(p).first().filter { it.kind == Kind.MOVIE && it.itemId == 42L }
        assertEquals(1, saved.size)
        assertEquals(1_800_000L, saved.single().positionMs)
        assertEquals(5_400_000L, saved.single().durationMs)
        assertFalse(saved.single().completed)

        // Simulate app restart (new DataStore instance backed by the same file) AND playlist refresh
        // (new local DB itemId = 999L, same remoteId).
        val (dismissals2, scope2) = openDismissals(file)
        try {
            val map2 = dismissals2.dismissed.first()
            assertTrue(
                ContinueWatchingDismissals.isDismissed(
                    dismissed = map2,
                    providerId = p,
                    kind = Kind.MOVIE,
                    itemId = 999L,
                    remoteId = "xtream_movie_42",
                    name = "Inception",
                    year = 2010,
                    latestUpdatedAt = 10_000L,
                ),
            )
            // Resuming playback later (newer updatedAt OR clearFor) automatically restores it.
            assertFalse(
                ContinueWatchingDismissals.isDismissed(
                    dismissed = map2,
                    providerId = p,
                    kind = Kind.MOVIE,
                    itemId = 999L,
                    remoteId = "xtream_movie_42",
                    name = "Inception",
                    year = 2010,
                    latestUpdatedAt = 20_000L,
                ),
            )
            dismissals2.clearFor(
                listOf(
                    ContinueWatchingDismissals.Target(
                        providerId = p,
                        kind = Kind.MOVIE,
                        itemId = 42L,
                        remoteId = "xtream_movie_42",
                        name = "Inception",
                        year = 2010,
                    ),
                ),
            )
            assertFalse(
                ContinueWatchingDismissals.isDismissed(
                    dismissed = dismissals2.dismissed.first(),
                    providerId = p,
                    kind = Kind.MOVIE,
                    itemId = 42L,
                    remoteId = "xtream_movie_42",
                    name = "Inception",
                    year = 2010,
                    latestUpdatedAt = 10_000L,
                ),
            )
        } finally {
            scope2.cancel()
        }
    }

    @Test
    fun dismissingSeriesHidesEntireSeriesWhilePreservingWatchedEpisodesAcrossSources() = runTest {
        val iptvProvider = db.insertTestProvider("IPTV")
        val stremioProvider = db.insertTestProvider("Stremio")

        // Episode 1 completed, Episode 2 in progress.
        db.progressDao().upsert(
            ProgressEntity(
                providerId = iptvProvider,
                kind = Kind.SERIES,
                itemId = 77L,
                positionMs = 2_700_000L,
                durationMs = 2_700_000L,
                updatedAt = 5_000L,
                completed = true,
                episode = "ep1",
            ),
        )
        db.progressDao().upsert(
            ProgressEntity(
                providerId = iptvProvider,
                kind = Kind.SERIES,
                itemId = 77L,
                positionMs = 900_000L,
                durationMs = 2_700_000L,
                updatedAt = 8_000L,
                completed = false,
                episode = "ep2",
            ),
        )

        val file = File(temp.newFolder(), "cw_series.preferences_pb")
        val (dismissals, scope) = openDismissals(file)
        try {
            dismissals.dismiss(
                listOf(
                    ContinueWatchingDismissals.Target(
                        providerId = iptvProvider,
                        kind = Kind.SERIES,
                        itemId = 77L,
                        remoteId = "series_77",
                        name = "UK | Breaking Bad (2008)",
                        year = 2008,
                        latestProgressUpdatedAt = 8_000L,
                    ),
                ),
                atMs = 12_000L,
            )
            val map = dismissals.dismissed.first()

            // Entire series hidden for IPTV source...
            assertTrue(
                ContinueWatchingDismissals.isDismissed(
                    map, iptvProvider, Kind.SERIES, 77L, "series_77", "UK | Breaking Bad (2008)", 2008, 8_000L,
                ),
            )
            // ...and consistently hidden for a merged/Stremio source with the same normalized title & year.
            assertTrue(
                ContinueWatchingDismissals.isDismissed(
                    map, stremioProvider, Kind.SERIES, 501L, "tt0903747", "Breaking Bad", 2008, 8_000L,
                ),
            )
            // Different-year title must NOT be falsely dismissed.
            assertFalse(
                ContinueWatchingDismissals.isDismissed(
                    map, stremioProvider, Kind.SERIES, 888L, "tt9999999", "Breaking Bad", 2024, 8_000L,
                ),
            )

            // Both watched episode status and partial episode progress remain intact in Room.
            val episodes = db.progressDao().observe(iptvProvider).first()
                .filter { it.kind == Kind.SERIES && it.itemId == 77L }
                .associateBy { it.episode }
            assertEquals(2, episodes.size)
            assertTrue(episodes.getValue("ep1").completed)
            assertEquals(900_000L, episodes.getValue("ep2").positionMs)
            assertFalse(episodes.getValue("ep2").completed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sameContinueTitleMatchesPrefixesAndRespectsDifferentYears() {
        assertTrue(ContinueWatchingDismissals.sameContinueTitle("EN | Dune (2021)", 2021, "Dune", 2021))
        assertTrue(ContinueWatchingDismissals.sameContinueTitle("Dune", null, "Dune (2021)", 2021))
        assertFalse(ContinueWatchingDismissals.sameContinueTitle("Dune (1984)", 1984, "Dune (2021)", 2021))
    }

    @Test
    fun removingChannelFromHistoryPreservesPlaylistChannelFavouritesCatchUpAndAllowsReappearance() = runTest {
        val p = db.insertTestProvider()
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = Kind.LIVE, remoteId = "live_cat", name = "Entertainment", sortOrder = 0)))
        val catId = db.categoryDao().byRemoteIds(p, Kind.LIVE).single().id
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = p,
                    categoryId = catId,
                    remoteId = "ch1",
                    name = "BBC One",
                    logo = null,
                    number = 101,
                    tvgId = "bbc1",
                    streamUrl = "http://example.com/1",
                    archiveDays = 7,
                ),
                ChannelEntity(
                    providerId = p,
                    categoryId = catId,
                    remoteId = "ch2",
                    name = "ITV 1",
                    logo = null,
                    number = 103,
                    tvgId = "itv1",
                    streamUrl = "http://example.com/2",
                    archiveDays = 7,
                ),
            ),
        )
        val channels = db.channelDao().byProvider(p).sortedBy { it.remoteId }
        val bbc = channels[0]
        val itv = channels[1]

        // Mark BBC One as favourite and record both channels in history.
        db.favouriteDao().add(FavouriteEntity(providerId = p, kind = Kind.LIVE, itemId = bbc.id, addedAt = 100L))
        db.recentDao().record(p, bbc.id, 1_000L)
        db.recentDao().record(p, itv.id, 2_000L)
        assertEquals(listOf(itv.id, bbc.id), db.recentDao().observe(p).first().map { it.id })

        // Remove only BBC One from Channel History.
        db.recentDao().delete(bbc.id)
        assertEquals(listOf(itv.id), db.recentDao().observe(p).first().map { it.id })

        // BBC One must still exist in the playlist with its catch-up fields intact.
        val stillInPlaylist = db.channelDao().get(bbc.id)
        assertNotNull(stillInPlaylist)
        assertEquals(7, stillInPlaylist!!.archiveDays)

        // BBC One must still be in Favourites.
        assertTrue(bbc.id in db.favouriteDao().observeLiveIds().first())

        // Watching BBC One intentionally again restores it at the front of Channel History.
        db.recentDao().record(p, bbc.id, 3_000L)
        assertEquals(listOf(bbc.id, itv.id), db.recentDao().observe(p).first().map { it.id })
    }

    @Test
    fun focusRestorationAfterRemovalSelectsNextCardPreviousCardOrNearestRow() {
        val rows = listOf(
            "movies" to listOf("movies:1", "movies:2", "movies:3"),
            "series" to listOf("series:10"),
            "recent" to listOf("recent:100", "recent:101"),
        )

        // Removing first card moves focus to the next card sliding into slot 0.
        assertEquals("movies:2", resolveFocusKeyAfterRemoval(rows, "movies", 0))
        // Removing middle card moves focus to the next card.
        assertEquals("movies:3", resolveFocusKeyAfterRemoval(rows, "movies", 1))
        // Removing last card in a row moves focus to the previous card.
        assertEquals("movies:2", resolveFocusKeyAfterRemoval(rows, "movies", 2))

        // Removing the sole item in a middle row moves focus to the next non-empty row below.
        assertEquals("recent:100", resolveFocusKeyAfterRemoval(rows, "series", 0))

        // Removing the sole item in the last row moves focus to the nearest row above.
        val lastRowSingle = listOf(
            "movies" to listOf("movies:1"),
            "recent" to listOf("recent:100"),
        )
        assertEquals("movies:1", resolveFocusKeyAfterRemoval(lastRowSingle, "recent", 0))

        // Removing the only remaining card across all rows falls back cleanly.
        val onlyOne = listOf("recent" to listOf("recent:100"))
        assertEquals("multiview", resolveFocusKeyAfterRemoval(onlyOne, "recent", 0, fallbackKey = "multiview"))
        assertNull(resolveFocusKeyAfterRemoval(onlyOne, "recent", 0, fallbackKey = null))

        // Single-list / grid index helper.
        assertEquals(0, resolveFocusIndexAfterRemoval(remainingSize = 2, removedIndex = 0))
        assertEquals(1, resolveFocusIndexAfterRemoval(remainingSize = 2, removedIndex = 2))
        assertNull(resolveFocusIndexAfterRemoval(remainingSize = 0, removedIndex = 0))
    }
}
