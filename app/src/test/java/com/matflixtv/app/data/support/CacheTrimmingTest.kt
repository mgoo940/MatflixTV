package com.matflixtv.app.data.support

import com.matflixtv.app.data.addons.TmdbClient
import com.matflixtv.app.data.addons.VodPosterFallbackRepository
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.epg.HomeEpgArtworkRepository
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.SearchRepository
import com.matflixtv.app.data.search.UnifiedSourceOption
import com.matflixtv.app.data.search.UnifiedVodGroup
import com.matflixtv.app.data.search.UnifiedVodSourceRegistry
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CacheTrimmingTest {
    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope
    private val http = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Before fun setUp() {
        db = inMemoryDb()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After fun tearDown() {
        scope.cancel()
        db.close()
    }

    @Test
    fun unifiedVodSourceRegistryTrimsOnlyUnderAggressivePressure() {
        val registry = UnifiedVodSourceRegistry()
        val item = VodItem(1L, Kind.MOVIE, "m1", "Inception", null, 2010, null, null, null, 1L)
        val group = UnifiedVodGroup(
            primary = item,
            iptvSources = listOf(UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, item)),
            stremioSources = emptyList(),
        )
        registry.registerAll(mapOf(item.detailKey to group))
        assertEquals(1, registry.cacheStats())

        registry.trimMemory(aggressive = false)
        assertEquals(1, registry.cacheStats())

        registry.trimMemory(aggressive = true)
        assertEquals(0, registry.cacheStats())
    }

    @Test
    fun posterAndHomeEpgArtworkRepositoriesTrimFailedAndCachedEntries() {
        val registry = UnifiedVodSourceRegistry()
        val posterRepo = VodPosterFallbackRepository(http, json, scope, registry)
        posterRepo.markImageFailed("https://img.example.com/broken.jpg")
        assertEquals(1, posterRepo.cacheStats().third)
        posterRepo.trimMemory(aggressive = false)
        assertEquals(0, posterRepo.cacheStats().third)

        val homeArt = HomeEpgArtworkRepository(
            http = http,
            json = json,
            scope = scope,
            betterPostersBackground = { _, _ -> null },
            tmdbClient = TmdbClient(http),
            tmdbConfig = { false to "" },
        )
        homeArt.recordAspect("https://img.example.com/wide.jpg", 1280, 720)
        homeArt.markImageFailed("https://img.example.com/bad.jpg")
        assertEquals(1, homeArt.cacheStats().third)
        homeArt.trimMemory(aggressive = false)
        assertEquals(1, homeArt.cacheStats().third)
        homeArt.trimMemory(aggressive = true)
        assertEquals(0, homeArt.cacheStats().third)
    }

    @Test
    fun searchRepositoryTrimsVodQueriesAndAggressivelyClearsFoldedIndexes() = runTest {
        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = providerId, kind = Kind.MOVIE, remoteId = "c1", name = "Movies")))
        val catId = db.categoryDao().byRemoteIds(providerId, Kind.MOVIE).single().id
        db.movieDao().upsert(
            listOf(
                MovieEntity(
                    providerId = providerId,
                    categoryId = catId,
                    remoteId = "m1",
                    name = "The Matrix",
                    poster = null,
                    year = 1999,
                    rating = 8.7,
                    streamUrl = "http://vod/1.mkv",
                ),
            ),
        )
        val search = SearchRepository(db)
        val res = search.inCategoryPage(listOf(providerId), Kind.MOVIE, null, "matrix", limit = 50)
        assertEquals(1, res.total)
        val (indexedBefore, queriesBefore) = search.cacheStats()
        assertTrue(indexedBefore >= 1)
        assertEquals(1, queriesBefore)

        // Moderate trim drops cached VOD queries while retaining folded search index
        search.trimMemory(aggressive = false)
        assertEquals(0, search.cacheStats().second)
        assertTrue(search.cacheStats().first >= 1)

        // Aggressive trim releases folded search indexes too
        search.trimMemory(aggressive = true)
        assertEquals(0, search.cacheStats().first)
        assertEquals(0, search.cacheStats().second)
    }
}
