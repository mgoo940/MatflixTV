package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.UnifiedEpisodeChoice
import com.matflixtv.app.data.search.UnifiedEpisodeSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextEpisodeSourceSelectionTest {
    private fun item(id: Long, providerId: Long, name: String) =
        VodItem(id, Kind.SERIES, "r$id", name, null, 2024, null, null, null, providerId)

    private fun ep(remoteId: String, url: String) =
        Episode(remoteId, season = 1, number = 2, title = "Episode 2", plot = null, thumb = null, durationSecs = 2700, streamUrl = url)

    @Test
    fun preservesStremioSourceWhenNextEpisodeIsAvailableOnSameStremioAccount() {
        val iptvItem = item(10L, 1L, "Show FHD")
        val stremioItem = item(20L, 2L, "Show")
        val iptvEp = ep("s1e2_iptv", "http://iptv/s1e2.ts")
        val stremioEp = ep("tt123:1:2", "stremio:series/tt123:1:2")
        val sources = UnifiedEpisodeSources(
            iptvChoices = listOf(UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, iptvItem, iptvEp, "FHD", "Matflix TV")),
            stremioChoice = UnifiedEpisodeChoice(PlaybackOrigin.STREMIO, stremioItem, stremioEp, null, "Stremio"),
        )

        val selected = selectNextEpisodePlayback(
            nextEpisode = iptvEp,
            availableSources = sources,
            preferredProviderId = 2L,
            preferredSourceItemId = 20L,
            preferredIsStremio = true,
        )
        assertEquals("stremio:series/tt123:1:2", selected.streamUrl)
        assertEquals(2L, selected.sourceProviderId)
        assertEquals(stremioItem, selected.sourceItem)
    }

    @Test
    fun preservesSelectedIptvQualityVariantWhenAvailableForNextEpisode() {
        val fhdItem = item(10L, 1L, "Show FHD")
        val uhdItem = item(11L, 1L, "Show 4K")
        val fhdEp = ep("s1e2_fhd", "http://iptv/fhd/s1e2.ts")
        val uhdEp = ep("s1e2_4k", "http://iptv/4k/s1e2.ts")
        val sources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, fhdItem, fhdEp, "FHD", "Matflix TV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, uhdItem, uhdEp, "4K", "Matflix TV"),
            ),
            stremioChoice = null,
        )

        val selected = selectNextEpisodePlayback(
            nextEpisode = fhdEp,
            availableSources = sources,
            preferredProviderId = 1L,
            preferredSourceItemId = 11L,
            preferredIsStremio = false,
        )
        assertEquals("http://iptv/4k/s1e2.ts", selected.streamUrl)
        assertEquals(uhdItem, selected.sourceItem)
    }

    @Test
    fun fallsBackCleanlyWhenPreferredSourceDoesNotHaveNextEpisodeOrNoUnifiedMapExists() {
        val iptvItem = item(10L, 1L, "Show FHD")
        val iptvEp = ep("s1e2_iptv", "http://iptv/s1e2.ts")
        val iptvOnly = UnifiedEpisodeSources(
            iptvChoices = listOf(UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, iptvItem, iptvEp, "FHD", "Matflix TV")),
            stremioChoice = null,
        )

        // Watching on Stremio, next episode only on IPTV -> falls back cleanly to IPTV
        val fallbackToIptv = selectNextEpisodePlayback(
            nextEpisode = iptvEp,
            availableSources = iptvOnly,
            preferredProviderId = 2L,
            preferredSourceItemId = 20L,
            preferredIsStremio = true,
        )
        assertEquals("http://iptv/s1e2.ts", fallbackToIptv.streamUrl)
        assertEquals(1L, fallbackToIptv.sourceProviderId)

        // Single-source series (no unified map) -> uses nextEpisode directly
        val direct = selectNextEpisodePlayback(
            nextEpisode = iptvEp,
            availableSources = null,
            preferredProviderId = 1L,
            preferredSourceItemId = 10L,
            preferredIsStremio = false,
        )
        assertEquals("http://iptv/s1e2.ts", direct.streamUrl)
        assertEquals(1L, direct.sourceProviderId)
        assertNull(direct.sourceItem)
    }
}
