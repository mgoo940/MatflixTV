package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.UnifiedSourceOption
import com.matflixtv.app.data.search.mergeSeriesEpisodes
import com.matflixtv.app.data.source.STREMIO_PLAY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for Fix 1: Series episode source selection across ALL episodes and ALL seasons.
 */
class SeriesEpisodeSourceSelectionTest {

    private fun seriesItem(
        id: Long,
        providerId: Long,
        remoteId: String,
        name: String,
    ) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = remoteId,
        name = name,
        poster = "https://img.example/$id.jpg",
        year = 2020,
        rating = 8.4,
        categoryId = 10L,
        streamUrl = null,
        providerId = providerId,
    )

    private fun ep(
        remoteId: String,
        season: Int,
        number: Int,
        streamUrl: String,
        title: String = "Episode $number",
        plot: String? = null,
        thumb: String? = null,
    ) = Episode(
        remoteId = remoteId,
        season = season,
        number = number,
        title = title,
        plot = plot,
        thumb = thumb,
        durationSecs = 3000,
        streamUrl = streamUrl,
    )

    @Test
    fun mergeSeriesEpisodesMatchesEveryEpisodeAcrossAllSeasonsAndPreservesSourceSpecificUrlsAndIds() {
        val iptvFhd = UnifiedSourceOption(
            origin = PlaybackOrigin.MATFLIX_IPTV,
            item = seriesItem(1L, 1L, "xt-series-fhd", "Dark [FHD]"),
            variantLabel = "FHD",
            qualityRank = 20,
            providerName = "MatflixTV",
        )
        val iptv4k = UnifiedSourceOption(
            origin = PlaybackOrigin.MATFLIX_IPTV,
            item = seriesItem(2L, 1L, "xt-series-4k", "Dark [4K]"),
            variantLabel = "4K",
            qualityRank = 30,
            providerName = "MatflixTV",
        )
        val stremioItem = seriesItem(-50L, 99L, "tt5753856", "Dark")

        val merged = mergeSeriesEpisodes(
            iptvSources = listOf(
                iptv4k to listOf(
                    ep("4k-s1e1", 1, 1, "http://iptv.example/4k/s1e1.mkv"),
                    ep("4k-s2e3", 2, 3, "http://iptv.example/4k/s2e3.mkv"),
                ),
                iptvFhd to listOf(
                    ep("fhd-s1e1", 1, 1, "http://iptv.example/fhd/s1e1.mkv"),
                    ep("fhd-s1e2", 1, 2, "http://iptv.example/fhd/s1e2.mkv"),
                    ep("fhd-s2e3", 2, 3, "http://iptv.example/fhd/s2e3.mkv"),
                    // Blank streamUrl must never be offered as a selectable source
                    ep("fhd-s2e4-empty", 2, 4, "   "),
                ),
            ),
            stremioSource = stremioItem to listOf(
                ep("tt5753856:1:1", 1, 1, "${STREMIO_PLAY}series/tt5753856:1:1", plot = "Pilot", thumb = "https://stremio.example/s1e1.jpg"),
                ep("tt5753856:1:2", 1, 2, "${STREMIO_PLAY}series/tt5753856:1:2", plot = "Second"),
                ep("tt5753856:2:3", 2, 3, "${STREMIO_PLAY}series/tt5753856:2:3", plot = "Season 2 Ep 3"),
                ep("tt5753856:3:1", 3, 1, "${STREMIO_PLAY}series/tt5753856:3:1", plot = "Stremio-only season 3"),
            ),
        )

        // All episodes across seasons 1, 2, and 3 are present and sorted; blank S2E4 is excluded
        assertEquals(listOf(1 to 1, 1 to 2, 2 to 3, 3 to 1), merged.episodes.map { it.season to it.number })

        // S1E1: 4K MatflixTV + FHD MatflixTV + Stremio
        val s1e1 = merged.sourcesByEpisode[1 to 1]
        assertNotNull(s1e1)
        assertEquals(2, s1e1!!.iptvChoices.size)
        assertEquals("4k-s1e1", s1e1.iptvChoices[0].episode.remoteId)
        assertEquals("http://iptv.example/4k/s1e1.mkv", s1e1.iptvChoices[0].episode.streamUrl)
        assertEquals("fhd-s1e1", s1e1.iptvChoices[1].episode.remoteId)
        assertEquals("http://iptv.example/fhd/s1e1.mkv", s1e1.iptvChoices[1].episode.streamUrl)
        assertEquals("tt5753856:1:1", s1e1.stremioChoice?.episode?.remoteId)
        assertEquals("${STREMIO_PLAY}series/tt5753856:1:1", s1e1.stremioChoice?.episode?.streamUrl)
        assertTrue(s1e1.hasMultipleSources)

        // S1E2: only FHD MatflixTV + Stremio (4K source does NOT contain S1E2 and must not be offered)
        val s1e2 = merged.sourcesByEpisode[1 to 2]!!
        assertEquals(1, s1e2.iptvChoices.size)
        assertEquals("fhd-s1e2", s1e2.iptvChoices[0].episode.remoteId)
        assertEquals("http://iptv.example/fhd/s1e2.mkv", s1e2.iptvChoices[0].episode.streamUrl)
        assertEquals("${STREMIO_PLAY}series/tt5753856:1:2", s1e2.stremioChoice?.episode?.streamUrl)
        assertTrue(s1e2.hasMultipleSources)

        // S2E3 (later season): both IPTV variants + Stremio with exact season 2 episode 3 URLs
        val s2e3 = merged.sourcesByEpisode[2 to 3]!!
        assertEquals(2, s2e3.iptvChoices.size)
        assertEquals("http://iptv.example/4k/s2e3.mkv", s2e3.iptvChoices[0].episode.streamUrl)
        assertEquals("http://iptv.example/fhd/s2e3.mkv", s2e3.iptvChoices[1].episode.streamUrl)
        assertEquals("tt5753856:2:3", s2e3.stremioChoice?.episode?.remoteId)
        assertEquals("${STREMIO_PLAY}series/tt5753856:2:3", s2e3.stremioChoice?.episode?.streamUrl)
        assertTrue(s2e3.hasMultipleSources)

        // S3E1: Stremio-only episode in season 3
        val s3e1 = merged.sourcesByEpisode[3 to 1]!!
        assertTrue(s3e1.iptvChoices.isEmpty())
        assertNotNull(s3e1.stremioChoice)
        assertEquals("${STREMIO_PLAY}series/tt5753856:3:1", s3e1.stremioChoice!!.episode.streamUrl)
        assertTrue(s3e1.hasMultipleSources)

        // S2E4 with blank streamUrl must not exist in merged output
        assertNull(merged.sourcesByEpisode[2 to 4])
    }

    @Test
    fun resolveActiveSourceEpisodeTracksBrowsedEpisodeAcrossSeasonsWhileFallingBackCleanly() {
        val s1e1 = ep("s1e1", 1, 1, "http://iptv/s1e1.mkv")
        val s1e2 = ep("s1e2", 1, 2, "http://iptv/s1e2.mkv")
        val s2e1 = ep("s2e1", 2, 1, "http://iptv/s2e1.mkv")
        val s2e5 = ep("s2e5", 2, 5, "http://iptv/s2e5.mkv")
        val all = listOf(s1e1, s1e2, s2e1, s2e5)

        // Initially on Season 1 with no episode focused -> falls back to next unwatched episode (S1E2)
        assertEquals(s1e2, resolveActiveSourceEpisode(all, selectedSeason = 1, focusedEpisode = null, nextEpisode = s1e2))

        // User focuses S1E1 -> Choose Source targets S1E1 even though next unwatched is S1E2
        assertEquals(s1e1, resolveActiveSourceEpisode(all, selectedSeason = 1, focusedEpisode = s1e1, nextEpisode = s1e2))

        // User switches to Season 2 (before focusing a card in Season 2) -> targets first episode of Season 2 (S2E1)
        assertEquals(s2e1, resolveActiveSourceEpisode(all, selectedSeason = 2, focusedEpisode = s1e1, nextEpisode = s1e2))

        // User focuses S2E5 in Season 2 -> Choose Source targets S2E5
        assertEquals(s2e5, resolveActiveSourceEpisode(all, selectedSeason = 2, focusedEpisode = s2e5, nextEpisode = s1e2))

        // Unified detail refreshes episodes with enriched metadata -> returns refreshed instance for S2E5
        val s2e5Refreshed = s2e5.copy(plot = "Enriched plot")
        val refreshed = resolveActiveSourceEpisode(
            episodes = listOf(s1e1, s1e2, s2e1, s2e5Refreshed),
            selectedSeason = 2,
            focusedEpisode = s2e5,
            nextEpisode = s1e2,
        )
        assertEquals("Enriched plot", refreshed?.plot)
        assertEquals(2, refreshed?.season)
        assertEquals(5, refreshed?.number)
    }

    @Test
    fun singleIptvOnlyEpisodeDoesNotAdvertiseFakeAlternativeSources() {
        val iptvOnly = UnifiedSourceOption(
            origin = PlaybackOrigin.MATFLIX_IPTV,
            item = seriesItem(10L, 1L, "xt-10", "Local Show"),
            providerName = "MatflixTV",
        )
        val merged = mergeSeriesEpisodes(
            iptvSources = listOf(iptvOnly to listOf(ep("e1", 1, 1, "http://iptv/e1.mkv"))),
            stremioSource = null,
        )
        val sources = merged.sourcesByEpisode[1 to 1]!!
        assertFalse(sources.hasMultipleSources)
    }
}
