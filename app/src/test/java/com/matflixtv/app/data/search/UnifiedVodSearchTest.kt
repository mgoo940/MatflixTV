package com.matflixtv.app.data.search

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.matflixtv.app.data.backup.BSettings
import com.matflixtv.app.data.backup.Backup
import com.matflixtv.app.data.backup.decodeBackup
import com.matflixtv.app.data.backup.encodeBackup
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
class UnifiedVodSearchTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()
    private val recordedPaths = Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        server = MockWebServer()
        recordedPaths.clear()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        db.close()
    }

    private fun movieItem(
        id: Long,
        name: String,
        year: Int? = null,
        remoteId: String = "$id",
        providerId: Long = 1L,
        streamUrl: String? = "http://iptv.example/movie/$id.mkv",
    ) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = remoteId,
        name = name,
        poster = "https://img.example/$id.jpg",
        year = year,
        rating = 8.1,
        categoryId = 10L,
        streamUrl = streamUrl,
        providerId = providerId,
    )

    private fun seriesItem(
        id: Long,
        name: String,
        year: Int? = null,
        remoteId: String = "$id",
        providerId: Long = 1L,
    ) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = remoteId,
        name = name,
        poster = "https://img.example/s$id.jpg",
        year = year,
        rating = 8.9,
        categoryId = 20L,
        streamUrl = null,
        providerId = providerId,
    )

    private fun stremioMovie(id: Long, name: String, imdbId: String, year: Int? = null, providerId: Long = 2L) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = imdbId,
        name = name,
        poster = "https://stremio.example/$imdbId.jpg",
        year = year,
        rating = 8.3,
        categoryId = null,
        streamUrl = "${STREMIO_PLAY}movie/$imdbId",
        providerId = providerId,
    )

    private fun stremioSeries(id: Long, name: String, imdbId: String, year: Int? = null, providerId: Long = 2L) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = imdbId,
        name = name,
        poster = "https://stremio.example/$imdbId.jpg",
        year = year,
        rating = 9.0,
        categoryId = null,
        streamUrl = null,
        providerId = providerId,
    )

    @Test
    fun stremioSearchScopesStrictlyToMoviesOrSeriesWhenKindSpecified(): Unit = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedPaths += path
                val base = server.url("/").toString().trimEnd('/')
                return when {
                    path == "/api/addonCollectionGet" -> MockResponse().setBody(
                        """
                        {
                          "result": {
                            "addons": [
                              {
                                "transportUrl": "$base/cinemeta/manifest.json",
                                "manifest": {
                                  "id": "com.linvo.cinemeta",
                                  "name": "Cinemeta",
                                  "types": ["movie", "series"],
                                  "resources": ["catalog", "meta"],
                                  "catalogs": [
                                    { "type": "movie", "id": "top", "name": "Popular", "extra": [{"name": "search"}] },
                                    { "type": "series", "id": "top", "name": "Popular", "extra": [{"name": "search"}] }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                        """.trimIndent(),
                    )
                    path.startsWith("/cinemeta/catalog/movie/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt1160419","type":"movie","name":"Dune","releaseInfo":"2021"}]}""",
                    )
                    path.startsWith("/cinemeta/catalog/series/top/search=") -> MockResponse().setBody(
                        """{"metas":[{"id":"tt10466872","type":"series","name":"Dune: Prophecy","releaseInfo":"2024"}]}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        db.providerDao().insert(
            ProviderEntity(
                name = "Stremio",
                type = ProviderType.STREMIO,
                url = "https://api.strem.io",
                username = "user@example.com",
                password = "AUTH_KEY",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
                enabled = true,
            ),
        )

        val auth = StremioAuth(http, json, api = server.url("/").toString().trimEnd('/'), link = server.url("/link").toString())
        val repo = StremioSearchRepository(db, auth, http, json)

        // Movies-only search must query ONLY movie catalogs and return ONLY movies.
        recordedPaths.clear()
        val moviesOnly = repo.search("Dune", activeProviderId = null, kinds = setOf(Kind.MOVIE))
        assertEquals(1, moviesOnly.movies.items.size)
        assertEquals("Dune", moviesOnly.movies.items[0].name)
        assertTrue(moviesOnly.series.items.isEmpty())
        assertTrue(recordedPaths.any { it.contains("/catalog/movie/") })
        assertFalse(recordedPaths.any { it.contains("/catalog/series/") })

        // Series-only search must query ONLY series catalogs and return ONLY series.
        recordedPaths.clear()
        val seriesOnly = repo.search("Dune", activeProviderId = null, kinds = setOf(Kind.SERIES))
        assertTrue(seriesOnly.movies.items.isEmpty())
        assertEquals(1, seriesOnly.series.items.size)
        assertEquals("Dune: Prophecy", seriesOnly.series.items[0].name)
        assertTrue(recordedPaths.any { it.contains("/catalog/series/") })
        assertFalse(recordedPaths.any { it.contains("/catalog/movie/") })
    }

    @Test
    fun mergeUnifiedVodResultsMatchesByImdbOrNormalisedTitleAndYearAndPreservesOriginalIptvTitle() {
        val providerTypes = mapOf(1L to ProviderType.XTREAM, 2L to ProviderType.STREMIO)
        val iptvDune4k = movieItem(101L, "UK | Dune 4K (2021)", year = 2021)
        val iptvDuneFhd = movieItem(102L, "UK | Dune FHD (2021)", year = 2021)
        val iptvDuneHd = movieItem(103L, "UK | Dune HD (2021)", year = 2021)
        val stremioDune2021 = stremioMovie(-501L, "Dune", "tt1160419", year = 2021)
        val stremioOnly = stremioMovie(-502L, "Dune: Part Two", "tt15239678", year = 2024)

        val result = mergeUnifiedVodResults(
            localItems = listOf(iptvDuneHd, iptvDune4k, iptvDuneFhd),
            stremioItems = listOf(stremioDune2021, stremioOnly),
            providerTypes = providerTypes,
        )

        // IPTV Dune variants + Stremio Dune (2021) collapse into 1 card; Stremio-only stays visible after IPTV.
        assertEquals(2, result.section.items.size)
        assertEquals("UK | Dune 4K (2021)", result.section.items[0].name)
        assertEquals(101L, result.section.items[0].id)
        assertEquals("Dune: Part Two", result.section.items[1].name)

        val duneGroup = result.groupsByKey[iptvDune4k.detailKey]
        assertNotNull(duneGroup)
        assertEquals(listOf("4K", "FHD", "HD"), duneGroup!!.iptvSources.map { it.variantLabel })
        assertEquals(1, duneGroup.stremioSources.size)
        assertEquals("tt1160419", duneGroup.stremioSources[0].item.remoteId)
        assertTrue(duneGroup.hasIptv)
        assertTrue(duneGroup.hasStremio)
    }

    @Test
    fun mergeUnifiedVodResultsDoesNotMergeRemakesDifferentKindsOrAmbiguousYearlessTitles() {
        val providerTypes = mapOf(1L to ProviderType.XTREAM, 2L to ProviderType.STREMIO)

        // Remakes with different years must stay separate.
        val iptv1984 = movieItem(1L, "Dune (1984)", year = 1984)
        val iptv2021 = movieItem(2L, "Dune (2021)", year = 2021)
        val stremio1984 = stremioMovie(-1L, "Dune", "tt0087182", year = 1984)
        val stremio2021 = stremioMovie(-2L, "Dune", "tt1160419", year = 2021)

        val remakes = mergeUnifiedVodResults(
            localItems = listOf(iptv1984, iptv2021),
            stremioItems = listOf(stremio1984, stremio2021),
            providerTypes = providerTypes,
        )
        assertEquals(2, remakes.section.items.size)
        assertEquals("tt0087182", remakes.groupsByKey[iptv1984.detailKey]?.stremioSources?.single()?.item?.remoteId)
        assertEquals("tt1160419", remakes.groupsByKey[iptv2021.detailKey]?.stremioSources?.single()?.item?.remoteId)

        // Yearless IPTV title must NOT ambiguously merge when both 1984 and 2021 exist.
        val iptvNoYear = movieItem(3L, "UK | Dune", year = null)
        val ambiguous = mergeUnifiedVodResults(
            localItems = listOf(iptvNoYear),
            stremioItems = listOf(stremio1984, stremio2021),
            providerTypes = providerTypes,
        )
        assertEquals(3, ambiguous.section.items.size)
        assertTrue(ambiguous.groupsByKey[iptvNoYear.detailKey]?.stremioSources?.isEmpty() == true)

        // Movie and Series with identical name/year must never merge.
        val movieKey = buildVodMatchKey(movieItem(10L, "Fargo", year = 1996))
        val seriesKey = buildVodMatchKey(seriesItem(11L, "Fargo", year = 1996))
        assertFalse(isConfidentVodMatch(movieKey, seriesKey))
    }

    @Test
    fun mergeUnifiedVodResultsMergesByCachedImdbIdEvenWhenTitlesDiffer() {
        val providerTypes = mapOf(1L to ProviderType.XTREAM, 2L to ProviderType.STREMIO)
        val iptv = movieItem(44L, "FR | La Casa De Papel", year = 2017)
        val stremio = stremioMovie(-44L, "Money Heist", "tt6468322", year = 2017)

        val result = mergeUnifiedVodResults(
            localItems = listOf(iptv),
            stremioItems = listOf(stremio),
            providerTypes = providerTypes,
            imdbLookup = { item -> if (item.id == 44L) "tt6468322" else null },
        )
        assertEquals(1, result.section.items.size)
        assertEquals("FR | La Casa De Papel", result.section.items[0].name)
        assertEquals("tt6468322", result.groupsByKey[iptv.detailKey]?.stremioSources?.single()?.item?.remoteId)
    }

    @Test
    fun mergeSeriesEpisodesMatchesBySeasonAndEpisodeNumberAndExcludesMissingSources() {
        val iptv4k = seriesItem(10L, "UK | Breaking Bad 4K", year = 2008, remoteId = "iptv-4k")
        val iptvHd = seriesItem(11L, "UK | Breaking Bad HD", year = 2008, remoteId = "iptv-hd")
        val stremio = stremioSeries(-99L, "Breaking Bad", "tt0903747", year = 2008)

        val ep1Iptv4k = Episode("xc-101", 1, 1, "Pilot", null, null, null, "http://iptv/4k/s1e1.mkv")
        val ep2Iptv4k = Episode("xc-102", 1, 2, "Cat's in the Bag...", "IPTV plot", null, 2800, "http://iptv/4k/s1e2.mkv")
        val ep1IptvHd = Episode("xc-201", 1, 1, "Pilot", null, null, null, "http://iptv/hd/s1e1.mkv")

        val ep1Stremio = Episode("tt0903747:1:1", 1, 1, "Pilot", "Walter White", "https://thumb/s1e1.jpg", 3480, "${STREMIO_PLAY}series/tt0903747:1:1")
        val ep3Stremio = Episode("tt0903747:1:3", 1, 3, "...And the Bag's in the River", "Stremio only ep", "https://thumb/s1e3.jpg", 2900, "${STREMIO_PLAY}series/tt0903747:1:3")

        val merged = mergeSeriesEpisodes(
            iptvSources = listOf(
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, iptv4k, variantLabel = "4K", qualityRank = 50) to listOf(ep1Iptv4k, ep2Iptv4k),
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, iptvHd, variantLabel = "HD", qualityRank = 30) to listOf(ep1IptvHd),
            ),
            stremioSource = stremio to listOf(ep1Stremio, ep3Stremio),
        )

        assertEquals(listOf(1 to 1, 1 to 2, 1 to 3), merged.episodes.map { it.season to it.number })

        // S1E1: both IPTV variants + Stremio, enriched with missing Stremio metadata while keeping IPTV streamUrl.
        val s1e1 = merged.sourcesByEpisode[1 to 1]!!
        assertEquals(listOf("4K", "HD"), s1e1.iptvChoices.map { it.variantLabel })
        assertEquals("tt0903747:1:1", s1e1.stremioChoice?.episode?.remoteId)
        assertEquals("http://iptv/4k/s1e1.mkv", merged.episodes[0].streamUrl)
        assertEquals("https://thumb/s1e1.jpg", merged.episodes[0].thumb)

        // S1E2: IPTV 4K only (Stremio does not have S1E2 here -> stremioChoice must be null).
        val s1e2 = merged.sourcesByEpisode[1 to 2]!!
        assertEquals(1, s1e2.iptvChoices.size)
        assertNull(s1e2.stremioChoice)

        // S1E3: Stremio only (neither IPTV variant has S1E3).
        val s1e3 = merged.sourcesByEpisode[1 to 3]!!
        assertTrue(s1e3.iptvChoices.isEmpty())
        assertEquals("tt0903747:1:3", s1e3.stremioChoice?.episode?.remoteId)
    }

    @Test
    fun mergeIptvStremioSearchSettingDefaultsTruePersistsAndRoundTripsInBackup(): Unit = runBlocking {
        // Default must be enabled.
        assertTrue(AppSettings().mergeIptvStremioSearch)

        val store = PreferenceDataStoreFactory.create { File(tmp.root, "settings.preferences_pb") }
        val repo = SettingsRepository(store)
        assertTrue(repo.settings.first().mergeIptvStremioSearch)

        repo.update { it.copy(mergeIptvStremioSearch = false) }
        assertFalse(repo.settings.first().mergeIptvStremioSearch)

        repo.update { it.copy(mergeIptvStremioSearch = true) }
        assertTrue(repo.settings.first().mergeIptvStremioSearch)

        // Backup & restore round-trip for false and true.
        val offBackup = Backup(playlists = emptyList(), settings = BSettings.of(AppSettings(mergeIptvStremioSearch = false)))
        val decodedOff = decodeBackup(encodeBackup(offBackup))
        assertFalse(decodedOff.settings.mergeIptvStremioSearch)
        assertFalse(decodedOff.settings.toAppSettings(null).mergeIptvStremioSearch)

        val onBackup = Backup(playlists = emptyList(), settings = BSettings.of(AppSettings(mergeIptvStremioSearch = true)))
        val decodedOn = decodeBackup(encodeBackup(onBackup))
        assertTrue(decodedOn.settings.mergeIptvStremioSearch)
        assertTrue(decodedOn.settings.toAppSettings(null).mergeIptvStremioSearch)

        // Backwards compatibility: older backups missing mergeIptvStremioSearch default cleanly to true.
        val legacyJson = """{"version":1,"playlists":[],"settings":{}}"""
        val decodedLegacy = decodeBackup(legacyJson)
        assertTrue(decodedLegacy.settings.mergeIptvStremioSearch)
        assertTrue(decodedLegacy.settings.toAppSettings(null).mergeIptvStremioSearch)
    }
}
