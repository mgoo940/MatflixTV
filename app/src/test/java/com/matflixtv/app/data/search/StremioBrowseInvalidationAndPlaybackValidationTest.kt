package com.matflixtv.app.data.search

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
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.isLocalPlaybackTargetStillValid
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StremioBrowseInvalidationAndPlaybackValidationTest {

    private lateinit var db: AppDatabase
    private lateinit var searchRepo: SearchRepository
    private var providerId = 0L

    @Before
    fun setUp() = runTest {
        // Direct executors guarantee Room's InvalidationTracker notifies observers synchronously.
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        )
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        searchRepo = SearchRepository(db)
        providerId = db.insertTestProvider("Matflix TV")
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun searchRepositoryVodRevisionsIgnoreLiveChannelWritesAndTargetMovieOrSeriesWrites() = runTest {
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "live-1", name = "Live"),
                CategoryEntity(providerId = providerId, kind = Kind.MOVIE, remoteId = "mov-1", name = "Movies"),
                CategoryEntity(providerId = providerId, kind = Kind.SERIES, remoteId = "ser-1", name = "Series"),
            ),
        )
        val cats = db.categoryDao().allKinds(providerId)
        val liveCat = cats.first { it.remoteId == "live-1" }.id
        val movieCat = cats.first { it.remoteId == "mov-1" }.id
        val seriesCat = cats.first { it.remoteId == "ser-1" }.id

        val movieRevBeforeLive = searchRepo.vodMovieRevision.value
        val seriesRevBeforeLive = searchRepo.vodSeriesRevision.value
        val versionBeforeLive = searchRepo.version.value

        // Unrelated live channel writes must bump overall version WITHOUT touching VOD movie/series revisions.
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = liveCat,
                    remoteId = "ch-1",
                    name = "BBC One",
                    logo = null,
                    number = 1,
                    tvgId = null,
                    streamUrl = "http://iptv.example/live/1.ts",
                ),
            ),
        )
        assertTrue(searchRepo.version.value > versionBeforeLive)
        assertEquals(movieRevBeforeLive, searchRepo.vodMovieRevision.value)
        assertEquals(seriesRevBeforeLive, searchRepo.vodSeriesRevision.value)

        // Writing movies bumps only vodMovieRevision, leaving vodSeriesRevision untouched.
        db.movieDao().upsert(
            listOf(
                MovieEntity(
                    providerId = providerId,
                    categoryId = movieCat,
                    remoteId = "m-1",
                    name = "Inception (2010)",
                    poster = null,
                    year = 2010,
                    rating = 8.8,
                    streamUrl = "http://iptv.example/movie/1.mkv",
                ),
            ),
        )
        assertTrue(searchRepo.vodMovieRevision.value > movieRevBeforeLive)
        assertEquals(seriesRevBeforeLive, searchRepo.vodSeriesRevision.value)

        // Writing series bumps only vodSeriesRevision, leaving vodMovieRevision untouched.
        val movieRevBeforeSeries = searchRepo.vodMovieRevision.value
        db.seriesDao().upsert(
            listOf(
                SeriesEntity(
                    providerId = providerId,
                    categoryId = seriesCat,
                    remoteId = "s-1",
                    name = "Severance (2022)",
                    poster = null,
                    year = 2022,
                    rating = 8.7,
                ),
            ),
        )
        assertEquals(movieRevBeforeSeries, searchRepo.vodMovieRevision.value)
        assertTrue(searchRepo.vodSeriesRevision.value > seriesRevBeforeLive)
    }

    @Test
    fun isLocalPlaybackTargetStillValidRejectsDeletedDisabledHiddenLockedOrStremioTargets() = runTest {
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.MOVIE, remoteId = "m-cat", name = "Action"),
                CategoryEntity(providerId = providerId, kind = Kind.SERIES, remoteId = "s-cat", name = "Drama"),
            ),
        )
        val cats = db.categoryDao().allKinds(providerId)
        val movieCat = cats.first { it.remoteId == "m-cat" }
        val seriesCat = cats.first { it.remoteId == "s-cat" }

        db.movieDao().upsert(
            listOf(
                MovieEntity(
                    providerId = providerId,
                    categoryId = movieCat.id,
                    remoteId = "mv-1",
                    name = "The Matrix (1999)",
                    poster = null,
                    year = 1999,
                    rating = 8.7,
                    streamUrl = "http://iptv.example/matrix.mkv",
                ),
            ),
        )
        db.seriesDao().upsert(
            listOf(
                SeriesEntity(
                    providerId = providerId,
                    categoryId = seriesCat.id,
                    remoteId = "sr-1",
                    name = "Andor (2022)",
                    poster = null,
                    year = 2022,
                    rating = 8.4,
                ),
            ),
        )

        val movieRow = db.movieDao().inCategory(movieCat.id, 10, "AZ").single()
        val seriesRow = db.seriesDao().inCategory(seriesCat.id, 10, "AZ").single()
        val movieItem = VodItem(
            id = movieRow.id,
            kind = Kind.MOVIE,
            remoteId = movieRow.remoteId,
            name = movieRow.name,
            poster = movieRow.poster,
            year = movieRow.year,
            rating = movieRow.rating,
            categoryId = movieRow.categoryId,
            streamUrl = movieRow.streamUrl,
            providerId = providerId,
        )
        val seriesItem = VodItem(
            id = seriesRow.id,
            kind = Kind.SERIES,
            remoteId = seriesRow.remoteId,
            name = seriesRow.name,
            poster = seriesRow.poster,
            year = seriesRow.year,
            rating = seriesRow.rating,
            categoryId = seriesRow.categoryId,
            streamUrl = null,
            providerId = providerId,
        )

        // Valid local targets pass revalidation.
        assertTrue(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))
        assertTrue(isLocalPlaybackTargetStillValid(db, seriesItem, activeProviderId = providerId))

        // Hidden category invalidates target.
        db.categoryDao().setHidden(movieCat.id, true)
        assertFalse(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))
        db.categoryDao().setHidden(movieCat.id, false)
        assertTrue(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))

        // Locked category invalidates target.
        db.categoryDao().update(movieCat.copy(locked = true))
        assertFalse(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))
        db.categoryDao().update(movieCat.copy(locked = false))
        assertTrue(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))

        // Disabled provider (not active) invalidates target.
        db.providerDao().setEnabled(providerId, false)
        assertFalse(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = 999L))
        db.providerDao().setEnabled(providerId, true)

        // Disabled content kind (contentOff) invalidates that kind only.
        db.providerDao().setContentOff(providerId, Kind.MOVIE.name)
        assertFalse(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))
        assertTrue(isLocalPlaybackTargetStillValid(db, seriesItem, activeProviderId = providerId))
        db.providerDao().setContentOff(providerId, "")

        // Deleted movie row invalidates target.
        db.movieDao().deleteIds(listOf(movieRow.id))
        assertFalse(isLocalPlaybackTargetStillValid(db, movieItem, activeProviderId = providerId))

        // Stremio provider is never validated as a local IPTV target.
        val stremioId = db.providerDao().insert(
            ProviderEntity(
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "u",
                password = "tok",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            ),
        )
        assertFalse(isLocalPlaybackTargetStillValid(db, seriesItem.copy(providerId = stremioId), activeProviderId = stremioId))

        // Removed provider invalidates remaining local series target.
        db.providerDao().delete(db.providerDao().get(providerId)!!)
        assertFalse(isLocalPlaybackTargetStillValid(db, seriesItem, activeProviderId = providerId))
    }
}
