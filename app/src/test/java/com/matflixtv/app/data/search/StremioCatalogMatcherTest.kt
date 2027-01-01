package com.matflixtv.app.data.search

import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StremioCatalogMatcherTest {

    private val matflixProvider = ProviderEntity(
        id = 1L,
        name = MatflixConfig.XTREAM_PLAYLIST_NAME,
        type = ProviderType.XTREAM,
        url = MatflixConfig.XTREAM_SERVER_URL,
        username = "billy",
        password = "secret",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
    )

    private val secondaryIptv = ProviderEntity(
        id = 3L,
        name = "Backup IPTV",
        type = ProviderType.XTREAM,
        url = "http://other.iptv.example",
        username = "u",
        password = "p",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
    )

    private val stremioProvider = ProviderEntity(
        id = 2L,
        name = "Stremio",
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = "billy@matflixstreaming.co.uk",
        password = "token",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
    )

    private val providers = mapOf(
        matflixProvider.id to matflixProvider,
        secondaryIptv.id to secondaryIptv,
        stremioProvider.id to stremioProvider,
    )

    private fun localMovie(
        id: Long,
        name: String,
        year: Int? = null,
        remoteId: String = "m$id",
        providerId: Long = matflixProvider.id,
    ) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = remoteId,
        name = name,
        poster = "https://iptv.example/poster/$id.jpg",
        year = year,
        rating = 8.0,
        categoryId = 10L,
        streamUrl = "http://iptv.example/movie/$id.mkv",
        providerId = providerId,
    )

    private fun localSeries(
        id: Long,
        name: String,
        year: Int? = null,
        remoteId: String = "s$id",
        providerId: Long = matflixProvider.id,
    ) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = remoteId,
        name = name,
        poster = "https://iptv.example/series/$id.jpg",
        year = year,
        rating = 8.8,
        categoryId = 20L,
        streamUrl = null,
        providerId = providerId,
    )

    private fun stremioMovie(id: Long, name: String, remoteId: String, year: Int? = null) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = remoteId,
        name = name,
        poster = "https://stremio.example/$remoteId.jpg",
        year = year,
        rating = 8.4,
        categoryId = 99L,
        streamUrl = "${STREMIO_PLAY}movie/$remoteId",
        providerId = stremioProvider.id,
    )

    private fun stremioSeries(id: Long, name: String, remoteId: String, year: Int? = null) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = remoteId,
        name = name,
        poster = "https://stremio.example/$remoteId.jpg",
        year = year,
        rating = 9.1,
        categoryId = 100L,
        streamUrl = null,
        providerId = stremioProvider.id,
    )

    @Test
    fun tier1MatchesByVerifiedImdbOrTmdbIdAndPrioritisesMatflixIptvPreservingOriginalTitle() {
        val stremio = stremioMovie(900L, "Inception", "tt1375666", 2010)
        val hd = localMovie(10L, "UK - Inception (2010) HD", 2010, providerId = matflixProvider.id)
        val uhd = localMovie(11L, "4K - Inception (2010) UHD HDR", 2010, providerId = matflixProvider.id)
        val other = localMovie(12L, "Inception 4K", 2010, providerId = secondaryIptv.id)

        val group = matchStremioTitleToLocalCandidates(
            stremioItem = stremio,
            localCandidates = listOf(other, hd, uhd),
            providers = providers,
            imdbLookup = { item -> if (item.id in setOf(10L, 11L, 12L)) "tt1375666" else null },
        )

        assertNotNull(group)
        // Highest quality Matflix TV IPTV variant wins as primary and keeps its exact playlist title.
        assertEquals(uhd.id, group!!.primary.id)
        assertEquals("4K - Inception (2010) UHD HDR", group.primary.name)
        assertEquals(listOf(uhd.id, hd.id, other.id), group.iptvSources.map { it.item.id })
        assertEquals(listOf(stremio.id), group.stremioSources.map { it.item.id })

        // Verify local TMDB ID matching works when IMDb ID is absent.
        val stremioTmdb = stremioMovie(901L, "Spirited Away", "tmdb:129", 2001)
        val localTmdb = localMovie(20L, "Sen to Chihiro", 2001)
        val tmdbGroup = matchStremioTitleToLocalCandidates(
            stremioItem = stremioTmdb,
            localCandidates = listOf(localTmdb),
            providers = providers,
            tmdbLookup = { item -> if (item.id == 20L) 129L else null },
        )
        assertNotNull(tmdbGroup)
        assertEquals(localTmdb.id, tmdbGroup!!.primary.id)
    }

    @Test
    fun tier2MatchesNormalisedTitleAndYearAcrossQualityAndCountryPrefixesWithoutAlteringDisplayTitle() {
        val stremio = stremioMovie(902L, "The Batman", "tt1877830", 2022)
        val local = localMovie(30L, "UK | The Batman (2022) 4K FHD", 2022)

        val group = matchStremioTitleToLocalCandidates(
            stremioItem = stremio,
            localCandidates = listOf(local),
            providers = providers,
        )

        assertNotNull(group)
        assertEquals(local.id, group!!.primary.id)
        assertEquals("UK | The Batman (2022) 4K FHD", group.primary.name)
        assertTrue(group.hasIptv)
        assertTrue(group.hasStremio)
    }

    @Test
    fun tier3MatchesConservativeUnambiguousAlternativeTitles() {
        val stremioAmp = stremioMovie(903L, "Fast & Furious", "tt1013752", 2009)
        val localAnd = localMovie(40L, "Fast and Furious (2009) FHD", 2009)
        val ampMatch = matchStremioTitleToLocalCandidates(
            stremioItem = stremioAmp,
            localCandidates = listOf(localAnd),
            providers = providers,
        )
        assertNotNull(ampMatch)
        assertEquals(localAnd.id, ampMatch!!.primary.id)

        val stremioRoman = stremioMovie(904L, "Gladiator II", "tt9218128", 2024)
        val localArabic = localMovie(41L, "Gladiator 2 (2024) 4K", 2024)
        val romanMatch = matchStremioTitleToLocalCandidates(
            stremioItem = stremioRoman,
            localCandidates = listOf(localArabic),
            providers = providers,
        )
        assertNotNull(romanMatch)
        assertEquals(localArabic.id, romanMatch!!.primary.id)
    }

    @Test
    fun rejectsRemakesWithDifferentYearsMovieSeriesCrossMatchesAndConflictingIds() {
        // Remake protection: Dune (2021) must NEVER match Dune (1984).
        val dune2021 = stremioMovie(905L, "Dune", "tt1160419", 2021)
        val dune1984 = localMovie(50L, "Dune (1984) FHD", 1984)
        assertNull(
            matchStremioTitleToLocalCandidates(
                stremioItem = dune2021,
                localCandidates = listOf(dune1984),
                providers = providers,
            ),
        )

        // Ambiguous yearless Stremio entry when pool contains both 1984 and 2021 remakes.
        val duneYearless = stremioMovie(906L, "Dune", "tt0000001", null)
        val dune2021Local = localMovie(51L, "Dune (2021) 4K", 2021)
        assertNull(
            matchStremioTitleToLocalCandidates(
                stremioItem = duneYearless,
                localCandidates = listOf(dune1984, dune2021Local),
                providers = providers,
            ),
        )

        // Movie <-> Series cross-match protection.
        val seriesFargo = stremioSeries(907L, "Fargo", "tt2802850", 2014)
        val movieFargo = localMovie(52L, "Fargo (2014)", 2014)
        assertNull(
            matchStremioTitleToLocalCandidates(
                stremioItem = seriesFargo,
                localCandidates = listOf(movieFargo),
                providers = providers,
            ),
        )

        // Conflicting verified IMDb IDs must never merge even with matching title and year.
        val stremioMovie = stremioMovie(908L, "Frozen", "tt2294629", 2013)
        val otherFrozen = localMovie(53L, "Frozen (2013)", 2013)
        assertNull(
            matchStremioTitleToLocalCandidates(
                stremioItem = stremioMovie,
                localCandidates = listOf(otherFrozen),
                providers = providers,
                imdbLookup = { item -> if (item.id == 53L) "tt1323045" else null },
            ),
        )
    }

    @Test
    fun matchedSeriesUsesPlaylistFirstEpisodesAndFallsBackToStremioForMissingEpisodes() {
        val stremio = stremioSeries(910L, "Severance", "tt11280740", 2022)
        val local = localSeries(60L, "UK - Severance (2022)", 2022)

        val group = matchStremioTitleToLocalCandidates(
            stremioItem = stremio,
            localCandidates = listOf(local),
            providers = providers,
        )
        assertNotNull(group)
        assertEquals(local.id, group!!.primary.id)

        val iptvEp1 = Episode("iptv-101", 1, 1, "Good News About Hell", null, null, null, "http://iptv.example/s1e1.mkv")
        val stremioEp1 = Episode("tt11280740:1:1", 1, 1, "Good News About Hell", "Pilot plot", "https://stremio/thumb1.jpg", 3400, "${STREMIO_PLAY}series/tt11280740:1:1")
        val stremioEp2 = Episode("tt11280740:1:2", 1, 2, "Half Loop", "Episode 2 plot", "https://stremio/thumb2.jpg", 3300, "${STREMIO_PLAY}series/tt11280740:1:2")

        val merged = mergeSeriesEpisodes(
            iptvSources = listOf(group.iptvSources.first() to listOf(iptvEp1)),
            stremioSource = stremio to listOf(stremioEp1, stremioEp2),
        )

        assertEquals(2, merged.episodes.size)
        // Episode 1 defaults to local playlist stream while retaining Stremio as alternate source.
        assertEquals("http://iptv.example/s1e1.mkv", merged.episodes[0].streamUrl)
        val ep1Sources = merged.sourcesByEpisode[1 to 1]
        assertNotNull(ep1Sources)
        assertEquals(1, ep1Sources!!.iptvChoices.size)
        assertNotNull(ep1Sources.stremioChoice)

        // Episode 2 is missing from playlist and falls back automatically to Stremio.
        assertEquals("${STREMIO_PLAY}series/tt11280740:1:2", merged.episodes[1].streamUrl)
        val ep2Sources = merged.sourcesByEpisode[1 to 2]
        assertNotNull(ep2Sources)
        assertTrue(ep2Sources!!.iptvChoices.isEmpty())
        assertNotNull(ep2Sources.stremioChoice)
    }

    @Test
    fun browseMatchCacheEnforcesBoundAndClearsOnConfigSignatureChange() {
        val cache = StremioBrowseMatchCache(maxEntries = 2)
        val k1 = Kind.MOVIE to 1L
        val k2 = Kind.MOVIE to 2L
        val k3 = Kind.MOVIE to 3L

        cache.put(k1, "sigA", null)
        cache.put(k2, "sigA", null)
        assertEquals(2, cache.size())
        assertTrue(cache.get(k1, "sigA").first)

        // Inserting k3 evicts least-recently-used entry (k2).
        cache.put(k3, "sigA", null)
        assertEquals(2, cache.size())
        assertFalse(cache.get(k2, "sigA").first)
        assertTrue(cache.get(k1, "sigA").first)
        assertTrue(cache.get(k3, "sigA").first)

        // Changing config signature invalidates all cached entries immediately.
        assertFalse(cache.get(k1, "sigB").first)
        assertEquals(0, cache.size())
    }
}
