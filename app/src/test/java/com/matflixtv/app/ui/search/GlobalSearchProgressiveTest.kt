package com.matflixtv.app.ui.search

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.SearchRepository
import com.matflixtv.app.data.search.Section
import com.matflixtv.app.data.search.StremioSearchResults
import com.matflixtv.app.ui.vod.VodItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GlobalSearchProgressiveTest {

    private val iptvProvider = ProviderEntity(
        id = 1L,
        name = "Matflix TV",
        type = ProviderType.XTREAM,
        url = "http://iptv.example",
        username = "u",
        password = "p",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        enabled = true,
    )
    private val stremioProvider = ProviderEntity(
        id = 2L,
        name = "Stremio",
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = "u@example.com",
        password = "key",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        enabled = true,
    )
    private val providers = mapOf(1L to iptvProvider, 2L to stremioProvider)

    @Test
    fun progressiveSearchFlowCancelsSlowQueryImmediatelyOnRapidTyping() = runTest {
        val query = MutableStateFlow("")
        val completed = mutableListOf<String>()
        val states = mutableListOf<SearchSectionState<String>?>()
        val job = launch {
            progressiveSearchFlow(
                query = query,
                debounceMs = 250L,
            ) { q ->
                delay(1_000L)
                completed += q
                "res:$q"
            }.collect { states += it }
        }
        advanceUntilIdle()

        query.value = "mat"
        advanceTimeBy(300L) // debounce fires for "mat", work is still sleeping
        query.value = "matrix"
        advanceUntilIdle()

        assertEquals(listOf("matrix"), completed)
        val last = states.last()
        assertNotNull(last)
        assertEquals("matrix", last!!.query)
        assertFalse(last.loading)
        assertEquals("res:matrix", last.data)
        job.cancel()
    }

    @Test
    fun progressiveSearchFlowClearsImmediatelyWhenQueryIsBlank() = runTest {
        val query = MutableStateFlow("matrix")
        var latest: SearchSectionState<String>? = null
        val job = launch {
            progressiveSearchFlow(query = query, debounceMs = 250L) { q -> "res:$q" }
                .collect { latest = it }
        }
        advanceUntilIdle()
        assertEquals("res:matrix", latest?.data)

        query.value = "   "
        advanceTimeBy(1L) // immediate clear without waiting for debounce
        assertNull(latest)
        job.cancel()
    }

    @Test
    fun slowRemoteStremioDoesNotBlockLocalResultsAndMergesCleanlyWhenReady() = runTest {
        val query = MutableStateFlow("")
        val stremioGate = CompletableDeferred<StremioSearchResults>()

        val localMovie = VodItem(
            id = 10L, kind = Kind.MOVIE, remoteId = "iptv-1", name = "The Matrix",
            poster = "https://img/iptv.jpg", year = 1999, rating = 8.7,
            categoryId = 1L, streamUrl = "http://iptv/matrix.mp4", providerId = 1L,
        )
        val stremioMovieMatch = VodItem(
            id = -100_001L, kind = Kind.MOVIE, remoteId = "tt0133093", name = "The Matrix",
            poster = "https://img/stremio.jpg", year = 1999, rating = 8.7,
            categoryId = null, streamUrl = "stremio:movie/tt0133093", providerId = 2L,
        )
        val stremioOnlyMovie = VodItem(
            id = -100_002L, kind = Kind.MOVIE, remoteId = "tt0234215", name = "The Matrix Reloaded",
            poster = "https://img/reloaded.jpg", year = 2003, rating = 7.2,
            categoryId = null, streamUrl = "stremio:movie/tt0234215", providerId = 2L,
        )

        var localState: SearchSectionState<Section<VodItem>>? = null
        var remoteState = StremioSearchState.INACTIVE
        val localJob = launch {
            progressiveSearchFlow(query = query, debounceMs = 250L) {
                Section(listOf(localMovie), 1)
            }.collect { localState = it }
        }
        val remoteJob = launch {
            stremioSearchFlow(
                query = query,
                providerKey = MutableStateFlow("2:0"),
                debounceMs = 500L,
            ) {
                stremioGate.await()
            }.collect { remoteState = it }
        }

        query.value = "matrix"
        advanceTimeBy(300L) // Local finished at 250ms; remote still debouncing/pending

        val (beforeStremio, _) = buildGlobalVodKindDisplay(
            localState = localState,
            stremioActive = remoteState.active,
            stremioLoading = remoteState.loading,
            stremioQuery = remoteState.query,
            stremioSection = remoteState.movies,
            stremioAvailable = true,
            merge = true,
            providers = providers,
        )
        // Local result is ALREADY displayed while Stremio is still loading!
        assertFalse(beforeStremio.localLoading)
        assertTrue(beforeStremio.stremioLoading)
        assertEquals(listOf("The Matrix"), beforeStremio.primary.items.map { it.name })
        assertTrue(beforeStremio.stremioSeparate.items.isEmpty())

        // Now Stremio completes after a long delay
        advanceTimeBy(300L)
        stremioGate.complete(
            StremioSearchResults(
                movies = Section(listOf(stremioMovieMatch, stremioOnlyMovie), 2),
                series = Section(emptyList(), 0),
            ),
        )
        advanceUntilIdle()

        val (afterStremio, groups) = buildGlobalVodKindDisplay(
            localState = localState,
            stremioActive = remoteState.active,
            stremioLoading = remoteState.loading,
            stremioQuery = remoteState.query,
            stremioSection = remoteState.movies,
            stremioAvailable = true,
            merge = true,
            providers = providers,
        )
        assertFalse(afterStremio.stremioLoading)
        // Merged without duplicates: Matflix TV priority for "The Matrix", plus Stremio-only "The Matrix Reloaded"
        assertEquals(listOf("The Matrix", "The Matrix Reloaded"), afterStremio.primary.items.map { it.name })
        assertEquals(10L, afterStremio.primary.items.first().id)
        val matrixGroup = groups[Kind.MOVIE to 10L]
        assertNotNull(matrixGroup)
        assertEquals(listOf(PlaybackOrigin.MATFLIX_TV, PlaybackOrigin.STREMIO), matrixGroup!!.allSources.map { it.origin })

        localJob.cancel()
        remoteJob.cancel()
    }

    @Test
    fun buildGlobalVodKindDisplayIgnoresStaleStremioResultsAndSupportsSeparateMode() {
        val localMovie = VodItem(
            id = 11L, kind = Kind.MOVIE, remoteId = "iptv-2", name = "Inception",
            poster = null, year = 2010, rating = 8.8,
            categoryId = 1L, streamUrl = "http://iptv/inception.mp4", providerId = 1L,
        )
        val staleStremioMovie = VodItem(
            id = -200_001L, kind = Kind.MOVIE, remoteId = "tt0133093", name = "The Matrix",
            poster = null, year = 1999, rating = 8.7,
            categoryId = null, streamUrl = "stremio:movie/tt0133093", providerId = 2L,
        )
        val freshStremioMovie = VodItem(
            id = -200_002L, kind = Kind.MOVIE, remoteId = "tt1375666", name = "Inception",
            poster = null, year = 2010, rating = 8.8,
            categoryId = null, streamUrl = "stremio:movie/tt1375666", providerId = 2L,
        )

        // Stremio state still holds results from an earlier query ("matrix") while current query is "inception"
        val (withStaleStremio, _) = buildGlobalVodKindDisplay(
            localState = SearchSectionState(query = "inception", loading = false, data = Section(listOf(localMovie), 1)),
            stremioActive = true,
            stremioLoading = false,
            stremioQuery = "matrix",
            stremioSection = Section(listOf(staleStremioMovie), 1),
            stremioAvailable = true,
            merge = true,
            providers = providers,
        )
        assertEquals(listOf("Inception"), withStaleStremio.primary.items.map { it.name })
        assertTrue(withStaleStremio.stremioLoading)

        // Separate mode keeps IPTV in primary and Stremio in stremioSeparate
        val (separate, _) = buildGlobalVodKindDisplay(
            localState = SearchSectionState(query = "inception", loading = false, data = Section(listOf(localMovie), 1)),
            stremioActive = true,
            stremioLoading = false,
            stremioQuery = "inception",
            stremioSection = Section(listOf(freshStremioMovie), 1),
            stremioAvailable = true,
            merge = false,
            providers = providers,
        )
        assertEquals(listOf(11L), separate.primary.items.map { it.id })
        assertEquals(listOf(-200_002L), separate.stremioSeparate.items.map { it.id })
    }

    @Test
    fun largeCatalogueProgressiveSearchChannelsAndVodAreFastAndConsistent() = runTest {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        try {
            val pid = db.insertTestProvider()
            db.categoryDao().upsert(
                listOf(
                    CategoryEntity(providerId = pid, kind = Kind.LIVE, remoteId = "live_all", name = "Live"),
                    CategoryEntity(providerId = pid, kind = Kind.MOVIE, remoteId = "mov_all", name = "Movies"),
                    CategoryEntity(providerId = pid, kind = Kind.SERIES, remoteId = "ser_all", name = "Series"),
                ),
            )
            val liveCat = db.categoryDao().byRemoteIds(pid, Kind.LIVE).single().id
            val movCat = db.categoryDao().byRemoteIds(pid, Kind.MOVIE).single().id
            val serCat = db.categoryDao().byRemoteIds(pid, Kind.SERIES).single().id

            db.channelDao().upsert(
                (1..1_500).map { i ->
                    ChannelEntity(
                        providerId = pid,
                        categoryId = liveCat,
                        remoteId = "ch_$i",
                        name = if (i == 777) "Sky Cinema Matrix HD" else "Channel $i HD",
                        customName = null,
                        logo = null,
                        number = i,
                        hidden = false,
                        tvgId = null,
                        streamUrl = "http://x/ch/$i",
                    )
                },
            )
            db.movieDao().upsert(
                (1..2_500).map { i ->
                    MovieEntity(
                        providerId = pid,
                        categoryId = movCat,
                        remoteId = "m_$i",
                        name = if (i == 1_234) "The Matrix" else "Action Movie $i",
                        poster = null,
                        year = 1999,
                        rating = 8.7,
                        streamUrl = "http://x/m/$i",
                    )
                },
            )
            db.seriesDao().upsert(
                (1..1_500).map { i ->
                    SeriesEntity(
                        providerId = pid,
                        categoryId = serCat,
                        remoteId = "s_$i",
                        name = if (i == 999) "Matrix Chronicles" else "Drama Series $i",
                        poster = null,
                        year = 2020,
                        rating = 7.9,
                    )
                },
            )

            val repo = SearchRepository(db)
            val t0 = System.nanoTime()
            val chSection = repo.searchChannels(listOf(pid), emptyList(), "matrix", cap = 40)
            val movSection = repo.searchVod(listOf(pid), Kind.MOVIE, "matrix", cap = 40)
            val serSection = repo.searchVod(listOf(pid), Kind.SERIES, "matrix", cap = 40)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertEquals(listOf("Sky Cinema Matrix HD"), chSection.items.map { it.name })
            assertEquals(listOf("The Matrix"), movSection.items.map { it.name })
            assertEquals(listOf("Matrix Chronicles"), serSection.items.map { it.name })
            assertTrue("Expected fast indexed/cached global search (<2000ms), got ${elapsedMs}ms", elapsedMs < 2_000L)

            // Subsequent search hits warm in-memory index and vodQueryCache
            val combined = repo.universal(pid, emptyList(), "matrix", cap = 40)
            assertEquals(1, combined.channels.total)
            assertEquals(1, combined.movies.total)
            assertEquals(1, combined.series.total)
        } finally {
            db.close()
        }
    }
}
