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
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.data.source.StremioAuth
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import com.matflixtv.app.ui.vod.evaluateVodParentalLock
import com.matflixtv.app.ui.vod.formatUnifiedDirectOptionLabel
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

    private fun testProvider(
        id: Long,
        name: String,
        type: ProviderType,
        url: String = "https://example.invalid",
        enabled: Boolean = true,
        password: String? = "secret",
    ) = ProviderEntity(
        id = id,
        name = name,
        type = type,
        url = url,
        username = "user",
        password = password,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        enabled = enabled,
    )

    @Test
    fun unifiedSourceRegistryInvalidatesOnMergeDisableStremioDisconnectAndProviderRemoval() {
        val matflix = testProvider(1L, MatflixConfig.XTREAM_PLAYLIST_NAME, ProviderType.XTREAM, MatflixConfig.XTREAM_SERVER_URL)
        val plex = testProvider(2L, "Home", ProviderType.PLEX, "http://192.168.1.20:32400")
        val stremio = testProvider(3L, "Stremio", ProviderType.STREMIO, "https://api.strem.io", password = "AUTH")

        val providers = mapOf(1L to matflix, 2L to plex, 3L to stremio)
        val iptvDune = movieItem(101L, "UK | Dune 4K (2021)", year = 2021, providerId = 1L)
        val plexDune = movieItem(102L, "Dune (2021)", year = 2021, providerId = 2L, remoteId = "plex-1")
        val stremioDune = stremioMovie(-501L, "Dune", "tt1160419", year = 2021, providerId = 3L)

        val merged = mergeUnifiedVodResults(
            localItems = listOf(iptvDune, plexDune),
            stremioItems = listOf(stremioDune),
            providers = providers,
        )

        val registry = UnifiedVodSourceRegistry()
        val sigEnabled = unifiedSearchConfigSignature(mergeEnabled = true, providers = providers.values)
        assertTrue(registry.invalidateForConfig(sigEnabled))
        val gen1 = registry.generation.value
        registry.registerAll(merged.groupsByKey, configSignature = sigEnabled)
        assertNotNull(registry.get(iptvDune))

        // 1. Disabling merge search invalidates cached groups and rejects stale async registrations.
        val sigDisabled = unifiedSearchConfigSignature(mergeEnabled = false, providers = providers.values)
        assertTrue(registry.invalidateForConfig(sigDisabled))
        assertTrue(registry.generation.value > gen1)
        assertNull(registry.get(iptvDune))
        registry.registerAll(merged.groupsByKey, configSignature = sigEnabled)
        assertNull(registry.get(iptvDune))

        // 2. Disconnecting Stremio changes signature and invalidates cache.
        val sigReenabled = unifiedSearchConfigSignature(mergeEnabled = true, providers = providers.values)
        assertTrue(registry.invalidateForConfig(sigReenabled))
        registry.registerAll(merged.groupsByKey, configSignature = sigReenabled)
        assertNotNull(registry.get(iptvDune))

        val sigNoStremio = unifiedSearchConfigSignature(mergeEnabled = true, providers = listOf(matflix, plex))
        assertTrue(registry.invalidateForConfig(sigNoStremio))
        assertNull(registry.get(iptvDune))

        // 3. Removing a provider or disabling Stremio filters active sources cleanly via filterActive.
        val group = merged.groupsByKey[iptvDune.detailKey]!!
        val withoutStremio = group.filterActive(validProviderIds = setOf(1L, 2L), validStremioProviderIds = emptySet())
        assertNotNull(withoutStremio)
        assertFalse(withoutStremio!!.hasStremio)
        assertEquals(listOf(1L, 2L), withoutStremio.iptvSources.map { it.item.providerId })

        val onlyPlex = group.filterActive(validProviderIds = setOf(2L), validStremioProviderIds = emptySet())
        assertNotNull(onlyPlex)
        assertEquals(2L, onlyPlex!!.primary.providerId)

        val noneLeft = group.filterActive(validProviderIds = emptySet(), validStremioProviderIds = emptySet())
        assertNull(noneLeft)
    }

    @Test
    fun providerClassificationAndLabelsPreservePlexJellyfinEmbySmbAndCustomIptv() {
        val matflix = testProvider(1L, "Matflix TV", ProviderType.XTREAM, MatflixConfig.XTREAM_SERVER_URL)
        val otherXtream = testProvider(2L, "UK Backup IPTV", ProviderType.XTREAM, "https://other-iptv.example")
        val m3u = testProvider(3L, "Freeview M3U", ProviderType.M3U, "https://m3u.example/list.m3u")
        val plexHome = testProvider(4L, "Home", ProviderType.PLEX, "http://192.168.1.10:32400")
        val plexDefault = testProvider(5L, "Plex", ProviderType.PLEX, "http://192.168.1.11:32400")
        val jellyfin = testProvider(6L, "Living Room", ProviderType.JELLYFIN, "http://192.168.1.12:8096")
        val emby = testProvider(7L, "NAS", ProviderType.EMBY, "http://192.168.1.13:8096")
        val smb = testProvider(8L, "Shared Movies", ProviderType.SMB, "smb://nas/movies")
        val stremio = testProvider(9L, "Stremio", ProviderType.STREMIO, "https://api.strem.io")

        assertTrue(isMatflixIptvProvider(matflix))
        assertFalse(isMatflixIptvProvider(otherXtream))
        assertFalse(isMatflixIptvProvider(m3u))
        assertFalse(isMatflixIptvProvider(plexHome))
        assertFalse(isMatflixIptvProvider(jellyfin))
        assertFalse(isMatflixIptvProvider(emby))
        assertFalse(isMatflixIptvProvider(smb))
        assertFalse(isMatflixIptvProvider(stremio))

        assertEquals(PlaybackOrigin.MATFLIX_TV, classifyPlaybackOrigin(matflix))
        assertEquals(PlaybackOrigin.IPTV, classifyPlaybackOrigin(otherXtream))
        assertEquals(PlaybackOrigin.IPTV, classifyPlaybackOrigin(m3u))
        assertEquals(PlaybackOrigin.PLEX, classifyPlaybackOrigin(plexHome))
        assertEquals(PlaybackOrigin.JELLYFIN, classifyPlaybackOrigin(jellyfin))
        assertEquals(PlaybackOrigin.EMBY, classifyPlaybackOrigin(emby))
        assertEquals(PlaybackOrigin.SMB, classifyPlaybackOrigin(smb))
        assertEquals(PlaybackOrigin.STREMIO, classifyPlaybackOrigin(stremio))

        assertEquals("MatflixTV", sourceDisplayName(PlaybackOrigin.MATFLIX_TV, matflix.name))
        assertEquals("UK Backup IPTV", sourceDisplayName(PlaybackOrigin.IPTV, otherXtream.name))
        assertEquals("Plex (Home)", sourceDisplayName(PlaybackOrigin.PLEX, plexHome.name))
        assertEquals("Plex", sourceDisplayName(PlaybackOrigin.PLEX, plexDefault.name))
        assertEquals("Jellyfin (Living Room)", sourceDisplayName(PlaybackOrigin.JELLYFIN, jellyfin.name))
        assertEquals("Emby (NAS)", sourceDisplayName(PlaybackOrigin.EMBY, emby.name))
        assertEquals("SMB (Shared Movies)", sourceDisplayName(PlaybackOrigin.SMB, smb.name))
        assertEquals("Stremio", sourceDisplayName(PlaybackOrigin.STREMIO, stremio.name))

        // Verify direct option label formatting keeps Plex/Jellyfin/custom IPTV accurate and only uses MatflixTV for Matflix.
        val fmt: (String, String) -> String = { b, s -> "$b · $s" }
        assertEquals("Plex (Home)", formatUnifiedDirectOptionLabel(PlaybackOrigin.PLEX, "4K", "Home", "Dune 4K", 1, 1, "MatflixTV", fmt))
        assertEquals("Plex (Home) · 4K", formatUnifiedDirectOptionLabel(PlaybackOrigin.PLEX, "4K", "Home", "Dune 4K", 2, 1, "MatflixTV", fmt))
        assertEquals("MatflixTV · 4K", formatUnifiedDirectOptionLabel(PlaybackOrigin.MATFLIX_TV, "4K", "Matflix TV", "UK | Dune 4K", 2, 1, "MatflixTV", fmt))
        assertEquals("UK Backup IPTV", formatUnifiedDirectOptionLabel(PlaybackOrigin.IPTV, "FHD", "UK Backup IPTV", "Dune FHD", 1, 1, "MatflixTV", fmt))

        // Merge across MatflixTV, Plex, Jellyfin, and Stremio preserves MatflixTV as primary & accurate origins for all others.
        val providers = listOf(matflix, otherXtream, plexHome, jellyfin, stremio).associateBy { it.id }
        val res = mergeUnifiedVodResults(
            localItems = listOf(
                movieItem(10L, "Dune (2021)", year = 2021, providerId = plexHome.id, remoteId = "p1"),
                movieItem(11L, "Dune (2021)", year = 2021, providerId = jellyfin.id, remoteId = "j1"),
                movieItem(12L, "UK | Dune 4K (2021)", year = 2021, providerId = matflix.id, remoteId = "m1"),
                movieItem(13L, "Dune FHD (2021)", year = 2021, providerId = otherXtream.id, remoteId = "o1"),
            ),
            stremioItems = listOf(stremioMovie(-99L, "Dune", "tt1160419", year = 2021, providerId = stremio.id)),
            providers = providers,
        )
        assertEquals(1, res.section.items.size)
        val group = res.groupsByKey[res.section.items.first().detailKey]!!
        assertEquals(matflix.id, group.primary.providerId)
        assertEquals(
            listOf(PlaybackOrigin.MATFLIX_TV, PlaybackOrigin.IPTV, PlaybackOrigin.PLEX, PlaybackOrigin.JELLYFIN),
            group.iptvSources.map { it.origin },
        )
        assertEquals(1, group.stremioSources.size)
        assertEquals(PlaybackOrigin.STREMIO, group.stremioSources.first().origin)
    }

    @Test
    fun indexedUnifiedMatchingHandlesLargeCataloguesAccuratelyAndPreservesOrder() {
        val matflix = testProvider(1L, "Matflix TV", ProviderType.XTREAM, MatflixConfig.XTREAM_SERVER_URL)
        val stremio = testProvider(2L, "Stremio", ProviderType.STREMIO, "https://api.strem.io")
        val providers = mapOf(1L to matflix, 2L to stremio)

        val local = mutableListOf<VodItem>()
        for (i in 1..300) {
            val year = 1990 + (i % 35)
            local += movieItem(i * 2L - 1L, "UK | Sample Film $i HD ($year)", year = year, remoteId = "hd-$i", providerId = 1L)
            local += movieItem(i * 2L, "UK | Sample Film $i 4K ($year)", year = year, remoteId = "4k-$i", providerId = 1L)
        }
        val remote = mutableListOf<VodItem>()
        for (i in 1..150) {
            val year = 1990 + (i % 35)
            remote += stremioMovie(-i.toLong(), "Sample Film $i", "tt${1000000 + i}", year = year, providerId = 2L)
        }
        for (i in 301..400) {
            remote += stremioMovie(-i.toLong(), "Stremio Exclusive $i", "tt${2000000 + i}", year = 2023, providerId = 2L)
        }

        val merged = mergeUnifiedVodResults(localItems = local, stremioItems = remote, providers = providers)

        // 300 deduplicated IPTV films (each collapsing HD + 4K + optional Stremio) + 100 Stremio-only films = 400 total.
        assertEquals(400, merged.section.total)
        assertEquals(400, merged.section.items.size)
        // Stable IPTV discovery order preserved, with 4K variant promoted as primary for each film.
        assertEquals("UK | Sample Film 1 4K (1991)", merged.section.items[0].name)
        assertEquals("UK | Sample Film 2 4K (1992)", merged.section.items[1].name)
        assertEquals("Stremio Exclusive 301", merged.section.items[300].name)
        // First 150 films have both 4K + HD IPTV sources AND linked Stremio source.
        val firstGroup = merged.groupsByKey[merged.section.items[0].detailKey]!!
        assertEquals(listOf("4K", "HD"), firstGroup.iptvSources.map { it.variantLabel })
        assertEquals("tt1000001", firstGroup.stremioSources.single().item.remoteId)
        // Films 151..300 have both IPTV variants and no Stremio source.
        val laterGroup = merged.groupsByKey[merged.section.items[150].detailKey]!!
        assertEquals(2, laterGroup.iptvSources.size)
        assertTrue(laterGroup.stremioSources.isEmpty())
    }

    @Test
    fun parentalControlsValidateSelectedSourceItemAndCategoryRestrictions(): Unit = runBlocking {
        val lockedCatId = 99L
        val unlockedCatId = 10L
        val isLocked: suspend (Long) -> Boolean = { it == lockedCatId }

        val unlockedPrimary = movieItem(1L, "Movie HD", year = 2022, providerId = 1L).copy(categoryId = unlockedCatId)
        val lockedVariant4k = movieItem(2L, "Movie 4K", year = 2022, providerId = 1L).copy(categoryId = lockedCatId)
        val lockedPrimary = movieItem(3L, "Adult Title", year = 2022, providerId = 1L).copy(categoryId = lockedCatId)
        val stremioAlt = stremioMovie(-10L, "Adult Title", "tt9999999", year = 2022, providerId = 2L) // categoryId = null
        val unlockedPlex = movieItem(4L, "Movie", year = 2022, providerId = 3L).copy(categoryId = unlockedCatId)

        val parentalEnabled = AppSettings(parentalOn = true, parentalPin = "salt:hash", lockUnrated = false)
        val parentalLockUnrated = AppSettings(parentalOn = true, parentalPin = "salt:hash", lockUnrated = true)
        val parentalOff = AppSettings(parentalOn = false, parentalPin = "salt:hash", lockUnrated = true)

        // 1. Selecting a parental-locked alternative IPTV quality variant MUST require the PIN even if primary is unlocked.
        assertTrue(evaluateVodParentalLock(parentalEnabled, unlockedPrimary, lockedVariant4k, isLocked))

        // 2. Selecting Stremio alternative MUST NOT bypass a parental-locked primary item.
        assertTrue(evaluateVodParentalLock(parentalEnabled, lockedPrimary, stremioAlt, isLocked))

        // 3. Stremio-only item (categoryId == null) MUST obey lockUnrated when enabled.
        assertTrue(evaluateVodParentalLock(parentalLockUnrated, stremioAlt, stremioAlt, isLocked))
        assertFalse(evaluateVodParentalLock(parentalEnabled, stremioAlt, stremioAlt, isLocked))

        // 4. Unlocked primary + unlocked Plex alternative plays freely when lockUnrated is off.
        assertFalse(evaluateVodParentalLock(parentalEnabled, unlockedPrimary, unlockedPlex, isLocked))

        // 5. Parental controls disabled allows playback.
        assertFalse(evaluateVodParentalLock(parentalOff, lockedPrimary, lockedVariant4k, isLocked))
    }
}
