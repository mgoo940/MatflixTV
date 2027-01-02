package com.matflixtv.app.data.search

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.matflixtv.app.data.backup.BSettings
import com.matflixtv.app.data.backup.Backup
import com.matflixtv.app.data.backup.decodeBackup
import com.matflixtv.app.data.backup.encodeBackup
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.PreferredPlaybackQuality
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.source.MatflixConfig
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.detailKey
import com.matflixtv.app.ui.vod.selectNextEpisodePlayback
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class VodPlaybackQualityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun matflixProvider(id: Long = 1L) = ProviderEntity(
        id = id,
        name = MatflixConfig.XTREAM_PLAYLIST_NAME,
        type = ProviderType.XTREAM,
        url = MatflixConfig.XTREAM_SERVER_URL,
        username = "billy",
        password = "secret",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        enabled = true,
    )

    private fun stremioProvider(id: Long = 2L) = ProviderEntity(
        id = id,
        name = "Stremio",
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = "billy@matflixstreaming.co.uk",
        password = "token",
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        enabled = true,
    )

    private fun movie(
        id: Long,
        name: String,
        year: Int? = 2021,
        providerId: Long = 1L,
        categoryId: Long? = 10L,
        streamUrl: String? = "http://iptv.example/movie/$id.mkv",
    ) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = "m-$id",
        name = name,
        poster = null,
        year = year,
        rating = 8.0,
        categoryId = categoryId,
        streamUrl = streamUrl,
        providerId = providerId,
    )

    private fun series(
        id: Long,
        name: String,
        year: Int? = 2022,
        providerId: Long = 1L,
        categoryId: Long? = 20L,
    ) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = "s-$id",
        name = name,
        poster = null,
        year = year,
        rating = 8.5,
        categoryId = categoryId,
        streamUrl = null,
        providerId = providerId,
    )

    @Test
    fun classifyVodQualityRecognisesAllRequiredMarkersAndKeepsHdrDistinctFromDolbyVision() {
        assertEquals(VodQualityTier.HD, classifyVodQuality("UK | Dune HD (2021)"))
        assertEquals(VodQualityTier.HD, classifyVodQuality("Dune (2021) [720p]"))
        assertEquals(VodQualityTier.FULL_HD, classifyVodQuality("UK | Dune FHD (2021)"))
        assertEquals(VodQualityTier.FULL_HD, classifyVodQuality("Dune Full HD (2021)"))
        assertEquals(VodQualityTier.FULL_HD, classifyVodQuality("Dune (2021) 1080p"))
        assertEquals(VodQualityTier.UHD_4K, classifyVodQuality("4K | Dune (2021)"))
        assertEquals(VodQualityTier.UHD_4K, classifyVodQuality("Dune UHD (2021)"))
        assertEquals(VodQualityTier.UHD_4K, classifyVodQuality("Dune (2021) 2160p"))
        assertEquals(VodQualityTier.UHD_4K_DV, classifyVodQuality("4KDV | Dune (2021)"))
        assertEquals(VodQualityTier.UHD_4K_DV, classifyVodQuality("Dune 4K DV (2021)"))
        assertEquals(VodQualityTier.UHD_4K_DV, classifyVodQuality("Dune (2021) [4K Dolby Vision]"))
        assertEquals(VodQualityTier.UHD_4K_DV, classifyVodQuality("UHD DV - Dune (2021)"))
        assertEquals(VodQualityTier.UHD_4K_HDR, classifyVodQuality("Dune 4K HDR (2021)"))
        assertEquals(VodQualityTier.UHD_4K_HDR, classifyVodQuality("Dune [4K UHD HDR10] (2021)"))
        assertEquals(VodQualityTier.UHD_4K_HDR10_PLUS, classifyVodQuality("Dune 4K HDR10+ (2021)"))
        assertEquals(VodQualityTier.DOLBY_VISION, classifyVodQuality("Dune [Dolby Vision] (2021)"))
        assertEquals(VodQualityTier.HDR, classifyVodQuality("Dune HDR (2021)"))
        assertEquals(VodQualityTier.HDR10_PLUS, classifyVodQuality("Dune HDR10+ (2021)"))
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("Dune (2021)"))

        // HDR and Dolby Vision must NEVER collapse into the same tier.
        assertFalse(classifyVodQuality("Dune 4K HDR (2021)") == classifyVodQuality("Dune 4K DV (2021)"))
        assertFalse(classifyVodQuality("Dune 4K HDR10+ (2021)") == classifyVodQuality("Dune 4K Dolby Vision (2021)"))
    }

    @Test
    fun qualityVariantsGroupAcrossFormatsWhileProtectingEditionsRemakesAndSequels() {
        val providers = mapOf(1L to matflixProvider())

        val fhd = movie(1L, "UK | Dune FHD (2021)", year = 2021, categoryId = 10L)
        val uhd = movie(2L, "4K | Dune 2160p (2021)", year = 2021, categoryId = 11L)
        val uhdDv = movie(3L, "4KDV | Dune (2021)", year = 2021, categoryId = 12L)
        val uhdHdr = movie(4L, "Dune [4K HDR] (2021)", year = 2021, categoryId = 13L)
        val hd = movie(5L, "Dune 720p (2021)", year = 2021, categoryId = 14L)
        val fhdDup = movie(6L, "EN | Dune 1080p (2021)", year = 2021, categoryId = 15L)

        // Must NOT merge with Dune (2021):
        val remake1984 = movie(7L, "Dune 4K (1984)", year = 1984, categoryId = 11L)
        val sequel = movie(8L, "Dune: Part Two 4K (2024)", year = 2024, categoryId = 11L)
        val directorsCut = movie(9L, "Dune Director's Cut 4K (2021)", year = 2021, categoryId = 11L)
        val extended = movie(10L, "Dune Extended Edition 4K (2021)", year = 2021, categoryId = 11L)
        val imax = movie(11L, "Dune IMAX 4K (2021)", year = 2021, categoryId = 11L)

        val matched = matchLocalQualityVariants(
            anchor = fhd,
            candidates = listOf(uhd, uhdDv, uhdHdr, hd, fhdDup, remake1984, sequel, directorsCut, extended, imax),
            providers = providers,
        )
        assertNotNull(matched)
        // Primary remains anchored to the opened item for consistent Continue Watching / Favourites.
        assertEquals(fhd.id, matched!!.primary.id)
        val matchedIds = matched.iptvSources.map { it.item.id }.toSet()
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L, 6L), matchedIds)

        // Deduplicated playback options collapse fhd + fhdDup (both FULL_HD) into a single Full HD option
        // while keeping 4K UHD, 4K HDR, 4K Dolby Vision, and HD distinct.
        val options = buildMovieQualityOptions(matched.iptvSources)
        assertEquals(
            listOf(
                VodQualityTier.FULL_HD,
                VodQualityTier.UHD_4K,
                VodQualityTier.UHD_4K_HDR,
                VodQualityTier.UHD_4K_DV,
                VodQualityTier.HD,
            ),
            options.map { it.tier },
        )
        assertEquals(
            listOf(
                "Full HD — 1080p",
                "4K UHD — 2160p",
                "4K HDR — 2160p",
                "4K Dolby Vision — 2160p",
                "HD — 720p",
            ),
            options.map { it.label },
        )
    }

    @Test
    fun deduplicateCatalogueQualityVariantsPreservesOrderAndNeverAltersStremioRows() {
        val providers = mapOf(1L to matflixProvider(1L), 2L to stremioProvider(2L))

        val localCatalogue = listOf(
            movie(10L, "Arrival (2016)", year = 2016),
            movie(11L, "UK | Dune FHD (2021)", year = 2021),
            movie(12L, "Interstellar 4K (2014)", year = 2014),
            movie(13L, "4KDV | Dune (2021)", year = 2021),
            movie(14L, "Dune 4K (2021)", year = 2021),
        )
        val (deduped, groups) = deduplicateCatalogueQualityVariants(localCatalogue, providers)
        // Order of first appearances is preserved; Dune's 3 variants collapse into 1 displayed card.
        assertEquals(listOf(10L, 11L, 12L), deduped.map { it.id })
        val duneGroup = groups[localCatalogue[1].detailKey]
        assertNotNull(duneGroup)
        assertEquals(3, duneGroup!!.iptvSources.size)

        // Stremio catalogue rows are strictly untouched.
        val stremioCatalogue = listOf(
            movie(20L, "Dune", year = 2021, providerId = 2L, streamUrl = "${STREMIO_PLAY}movie/tt1160419"),
            movie(21L, "Dune", year = 2021, providerId = 2L, streamUrl = "${STREMIO_PLAY}movie/tt1160419"),
        )
        val (stremioOut, stremioGroups) = deduplicateCatalogueQualityVariants(stremioCatalogue, providers)
        assertEquals(listOf(20L, 21L), stremioOut.map { it.id })
        assertTrue(stremioGroups.isEmpty())
    }

    @Test
    fun selectPreferredQualityIndexHonoursAllFiveModesAndFallbacks() {
        val optsAll = listOf(
            PlaybackQualityOption(VodQualityTier.FULL_HD, VodQualityTier.FULL_HD.displayLabel, "u-fhd", 1L, movie(1L, "M FHD")),
            PlaybackQualityOption(VodQualityTier.UHD_4K, VodQualityTier.UHD_4K.displayLabel, "u-4k", 1L, movie(2L, "M 4K")),
            PlaybackQualityOption(VodQualityTier.UHD_4K_HDR, VodQualityTier.UHD_4K_HDR.displayLabel, "u-hdr", 1L, movie(3L, "M 4K HDR")),
            PlaybackQualityOption(VodQualityTier.UHD_4K_DV, VodQualityTier.UHD_4K_DV.displayLabel, "u-dv", 1L, movie(4L, "M 4KDV")),
            PlaybackQualityOption(VodQualityTier.HD, VodQualityTier.HD.displayLabel, "u-hd", 1L, movie(5L, "M HD")),
        )

        assertEquals(0, selectPreferredQualityIndex(optsAll, PreferredPlaybackQuality.FULL_HD))
        assertEquals(1, selectPreferredQualityIndex(optsAll, PreferredPlaybackQuality.UHD_4K))
        assertEquals(3, selectPreferredQualityIndex(optsAll, PreferredPlaybackQuality.DOLBY_VISION_4K))
        assertEquals(4, selectPreferredQualityIndex(optsAll, PreferredPlaybackQuality.HD))
        assertEquals(3, selectPreferredQualityIndex(optsAll, PreferredPlaybackQuality.HIGHEST))

        // Fallback when FULL_HD is unavailable: prefers HD over demanding 4K formats.
        val noFhd = optsAll.filterNot { it.tier == VodQualityTier.FULL_HD }
        val fallbackFhdIdx = selectPreferredQualityIndex(noFhd, PreferredPlaybackQuality.FULL_HD)
        assertEquals(VodQualityTier.HD, noFhd[fallbackFhdIdx].tier)

        // Fallback when 4K Dolby Vision is unavailable: picks 4K HDR before plain 4K.
        val noDv = optsAll.filterNot { it.tier == VodQualityTier.UHD_4K_DV }
        val fallbackDvIdx = selectPreferredQualityIndex(noDv, PreferredPlaybackQuality.DOLBY_VISION_4K)
        assertEquals(VodQualityTier.UHD_4K_HDR, noDv[fallbackDvIdx].tier)
    }

    @Test
    fun nextEpisodeRetainsSelectedQualityTierAndFallsBackGracefullyWhenUnavailable() {
        val showFhd = series(100L, "Severance FHD (2022)", providerId = 1L)
        val show4k = series(101L, "Severance 4K (2022)", providerId = 1L)
        val show4kDv = series(102L, "Severance 4K DV (2022)", providerId = 1L)
        val showStremio = series(200L, "Severance", providerId = 2L)

        val ep2Fhd = Episode("ep2-fhd", 1, 2, "Half Loop", null, null, null, "http://iptv/fhd/s01e02.mkv")
        val ep24k = Episode("ep2-4k", 1, 2, "Half Loop", null, null, null, "http://iptv/4k/s01e02.mkv")
        val ep2Dv = Episode("ep2-dv", 1, 2, "Half Loop", null, null, null, "http://iptv/dv/s01e02.mkv")
        val ep2Stremio = Episode("tt11280740:1:2", 1, 2, "Half Loop", null, null, null, "${STREMIO_PLAY}series/tt11280740:1:2")

        val ep2AllSources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, showFhd, ep2Fhd, "FHD", "Matflix TV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, show4k, ep24k, "4K", "Matflix TV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, show4kDv, ep2Dv, "4K DV", "Matflix TV"),
            ),
            stremioChoice = UnifiedEpisodeChoice(PlaybackOrigin.STREMIO, showStremio, ep2Stremio, null, "Stremio"),
        )

        // 1. User picked 4K on E01 -> E02 retains 4K automatically even though global preference is FULL_HD.
        val retained4k = selectNextEpisodePlayback(
            nextEpisode = ep2Fhd,
            availableSources = ep2AllSources,
            preferredProviderId = 1L,
            preferredSourceItemId = show4k.id,
            preferredIsStremio = false,
            preferredQualityTier = VodQualityTier.UHD_4K,
            preferredPlaybackQuality = PreferredPlaybackQuality.FULL_HD,
        )
        assertEquals(ep24k.streamUrl, retained4k.streamUrl)
        assertEquals(VodQualityTier.UHD_4K, retained4k.qualityTier)

        // 2. User picked 4K DV on E01, but E03 only has FHD and 4K -> falls back to user's preferredPlaybackQuality.
        val ep3NoDv = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, showFhd, ep2Fhd, "FHD", "Matflix TV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, show4k, ep24k, "4K", "Matflix TV"),
            ),
            stremioChoice = null,
        )
        val fallbackToFullHd = selectNextEpisodePlayback(
            nextEpisode = ep2Fhd,
            availableSources = ep3NoDv,
            preferredProviderId = 1L,
            preferredSourceItemId = show4kDv.id,
            preferredIsStremio = false,
            preferredQualityTier = VodQualityTier.UHD_4K_DV,
            preferredPlaybackQuality = PreferredPlaybackQuality.FULL_HD,
        )
        assertEquals(ep2Fhd.streamUrl, fallbackToFullHd.streamUrl)
        assertEquals(VodQualityTier.FULL_HD, fallbackToFullHd.qualityTier)

        val fallbackToHighest = selectNextEpisodePlayback(
            nextEpisode = ep2Fhd,
            availableSources = ep3NoDv,
            preferredProviderId = 1L,
            preferredSourceItemId = show4kDv.id,
            preferredIsStremio = false,
            preferredQualityTier = VodQualityTier.UHD_4K_DV,
            preferredPlaybackQuality = PreferredPlaybackQuality.HIGHEST,
        )
        assertEquals(ep24k.streamUrl, fallbackToHighest.streamUrl)
        assertEquals(VodQualityTier.UHD_4K, fallbackToHighest.qualityTier)

        // 3. Playing via Stremio preserves Stremio on Next Episode.
        val keptStremio = selectNextEpisodePlayback(
            nextEpisode = ep2Fhd,
            availableSources = ep2AllSources,
            preferredProviderId = 2L,
            preferredSourceItemId = showStremio.id,
            preferredIsStremio = true,
            preferredQualityTier = null,
            preferredPlaybackQuality = PreferredPlaybackQuality.FULL_HD,
        )
        assertEquals(ep2Stremio.streamUrl, keptStremio.streamUrl)
        assertNull(keptStremio.qualityTier)
    }

    @Test
    fun preferredPlaybackQualityPersistsInSettingsAndBackup() = runTest {
        assertEquals(PreferredPlaybackQuality.FULL_HD, AppSettings().preferredPlaybackQuality)

        val store = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tmp.root, "pref_quality.preferences_pb") },
        )
        val repo = SettingsRepository(store)
        assertEquals(PreferredPlaybackQuality.FULL_HD, repo.settings.first().preferredPlaybackQuality)

        for (quality in PreferredPlaybackQuality.entries) {
            repo.update { it.copy(preferredPlaybackQuality = quality) }
            assertEquals(quality, SettingsRepository(store).settings.first().preferredPlaybackQuality)
        }

        // Backup round-trip preserves preferredPlaybackQuality and defaults gracefully on legacy backups.
        val encoded = encodeBackup(
            Backup(playlists = emptyList(), settings = BSettings.of(AppSettings(preferredPlaybackQuality = PreferredPlaybackQuality.DOLBY_VISION_4K))),
        )
        val restored = decodeBackup(encoded).settings.toAppSettings(AppSettings())
        assertEquals(PreferredPlaybackQuality.DOLBY_VISION_4K, restored.preferredPlaybackQuality)

        val legacyJson = """{"version":1,"playlists":[],"settings":{"vodTabs":true}}"""
        val restoredLegacy = decodeBackup(legacyJson).settings.toAppSettings(AppSettings(preferredPlaybackQuality = PreferredPlaybackQuality.UHD_4K))
        assertEquals(PreferredPlaybackQuality.UHD_4K, restoredLegacy.preferredPlaybackQuality)
    }

    @Test
    fun stremioMatchedTitleExpandsWithCrossCategoryLocalQualityVariantsPreservingStremioSource() {
        val providers = mapOf(1L to matflixProvider(1L), 2L to stremioProvider(2L))
        val stremioMovie = movie(
            id = 500L,
            name = "Dune (2021)",
            year = 2021,
            providerId = 2L,
            categoryId = 90L,
            streamUrl = "${STREMIO_PLAY}movie:tt1160419",
        )
        val localFhd = movie(id = 10L, name = "EN - Dune (2021) FHD", year = 2021, providerId = 1L, categoryId = 10L)
        val local4k = movie(id = 11L, name = "4K - Dune (2021)", year = 2021, providerId = 1L, categoryId = 11L)
        val local4kDv = movie(id = 12L, name = "4KDV - Dune (2021)", year = 2021, providerId = 1L, categoryId = 12L)

        // 1. Initial Stremio browse match links the Stremio item to the local Full HD playlist title.
        val initialMatch = matchStremioTitleToLocalCandidates(
            stremioItem = stremioMovie,
            localCandidates = listOf(localFhd),
            providers = providers,
        )
        assertNotNull(initialMatch)
        assertEquals(localFhd.id, initialMatch!!.primary.id)
        assertEquals(1, initialMatch.iptvSources.size)
        assertEquals(1, initialMatch.stremioSources.size)

        // 2. Follow-up local quality variant discovery on matched.primary discovers 4K and 4K DV across categories.
        val expandedLocal = matchLocalQualityVariants(
            anchor = initialMatch.primary,
            candidates = listOf(local4k, local4kDv),
            providers = providers,
        )
        assertNotNull(expandedLocal)

        val unified = mergeLocalVariantsIntoUnifiedGroup(
            localGroup = expandedLocal!!,
            existingGroup = initialMatch,
            includeStremio = true,
        )
        assertEquals(localFhd.detailKey, unified.primary.detailKey)
        assertEquals(3, unified.iptvSources.size)
        assertEquals(1, unified.stremioSources.size)
        assertTrue(unified.iptvSources.all { it.origin == PlaybackOrigin.MATFLIX_TV })

        val movieOptions = buildMovieQualityOptions(unified.iptvSources)
        assertEquals(
            listOf(VodQualityTier.FULL_HD, VodQualityTier.UHD_4K, VodQualityTier.UHD_4K_DV),
            movieOptions.map { it.tier },
        )

        // 3. Disabling merge search strips Stremio sources while keeping all local playlist quality variants intact.
        val localOnly = mergeLocalVariantsIntoUnifiedGroup(
            localGroup = expandedLocal,
            existingGroup = initialMatch,
            includeStremio = false,
        )
        assertEquals(3, localOnly.iptvSources.size)
        assertTrue(localOnly.stremioSources.isEmpty())
    }

    @Test
    fun mergedSeriesEpisodesPreserveCanonicalPrimaryEpisodeIdsAndMatchStrictlyBySeasonNumber() {
        val showFhd = series(id = 100L, name = "The Last of Us (2023) FHD", year = 2023, providerId = 1L, categoryId = 20L)
        val show4k = series(id = 101L, name = "4K - The Last of Us (2023)", year = 2023, providerId = 1L, categoryId = 21L)

        val fhdEp1 = Episode("ep_fhd_1", 1, 1, "When You're Lost in the Darkness", null, null, null, "http://iptv/tlou/fhd/s01e01.mkv")
        val fhdEp2 = Episode("ep_fhd_2", 1, 2, "Infected", null, null, null, "http://iptv/tlou/fhd/s01e02.mkv")
        val uhdEp1 = Episode("ep_4k_1", 1, 1, "When You're Lost in the Darkness", null, null, null, "http://iptv/tlou/4k/s01e01.mkv")
        // Secondary 4K variant lacks S01E02 (simulating missing/unavailable episode in an alternative quality).

        val fhdOpt = UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, showFhd, "FHD", 40, "Matflix TV")
        val uhdOpt = UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, show4k, "4K", 50, "Matflix TV")

        // Canonical primary series (showFhd) placed first preserves canonical remoteIds for Continue Watching / resume.
        val merged = mergeSeriesEpisodes(
            iptvSources = listOf(
                fhdOpt to listOf(fhdEp1, fhdEp2),
                uhdOpt to listOf(uhdEp1),
            ),
            stremioSource = null,
        )

        assertEquals(listOf("ep_fhd_1", "ep_fhd_2"), merged.episodes.map { it.remoteId })

        val ep1Options = buildEpisodeQualityOptions(merged.sourcesByEpisode[1 to 1]!!.iptvChoices)
        assertEquals(listOf(VodQualityTier.FULL_HD, VodQualityTier.UHD_4K), ep1Options.map { it.tier })

        val ep2Options = buildEpisodeQualityOptions(merged.sourcesByEpisode[1 to 2]!!.iptvChoices)
        assertEquals(listOf(VodQualityTier.FULL_HD), ep2Options.map { it.tier })
        assertEquals(fhdEp2.streamUrl, ep2Options.single().url)
    }

    @Test
    fun unmarkedMatflixPlaylistTitlesClassifyAsFullHdWithoutDuplicatesOrAffectingOtherServers() {
        val unmarked = movie(301L, "The Race (2025)", year = 2025, providerId = 1L, streamUrl = "http://matflix/movie/301.mkv")
        val explicitFhd = movie(302L, "FHD: The Race (2025)", year = 2025, providerId = 1L, streamUrl = "http://matflix/movie/302.mkv")
        val uhd4k = movie(303L, "4K: The Race (2025)", year = 2025, providerId = 1L, streamUrl = "http://matflix/movie/303.mkv")
        val uhd4kDv = movie(304L, "4KDV: The Race (2025)", year = 2025, providerId = 1L, streamUrl = "http://matflix/movie/304.mkv")

        // Unmarked Matflix TV movie + 4K + 4K DV -> Full HD — 1080p, 4K UHD — 2160p, 4K Dolby Vision — 2160p.
        val optsUnmarkedAnd4k = buildMovieQualityOptions(
            sources = listOf(
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, unmarked, null, 0, "Matflix TV"),
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, uhd4k, "4K", 50, "Matflix TV"),
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, uhd4kDv, "4K DV", 58, "Matflix TV"),
            ),
        )
        assertEquals(
            listOf(VodQualityTier.FULL_HD, VodQualityTier.UHD_4K, VodQualityTier.UHD_4K_DV),
            optsUnmarkedAnd4k.map { it.tier },
        )
        assertEquals(
            listOf("Full HD — 1080p", "4K UHD — 2160p", "4K Dolby Vision — 2160p"),
            optsUnmarkedAnd4k.map { it.label },
        )
        assertEquals(0, selectPreferredQualityIndex(optsUnmarkedAnd4k, PreferredPlaybackQuality.FULL_HD))

        // Explicit FHD + unmarked Matflix TV movie in the same provider deduplicate to a single Full HD option.
        val optsNoDupFhd = buildMovieQualityOptions(
            sources = listOf(
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, unmarked, null, 0, "Matflix TV"),
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, explicitFhd, "FHD", 40, "Matflix TV"),
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, uhd4k, "4K", 50, "Matflix TV"),
            ),
        )
        assertEquals(
            listOf(VodQualityTier.FULL_HD, VodQualityTier.UHD_4K),
            optsNoDupFhd.map { it.tier },
        )
        assertEquals(1, optsNoDupFhd.count { it.tier == VodQualityTier.FULL_HD })

        // Known stream resolution overrides the unmarked Matflix TV Full HD convention.
        assertEquals(VodQualityTier.HD, classifyVodQuality("The Race (2025)", PlaybackOrigin.MATFLIX_TV, knownHeight = 720))
        assertEquals(VodQualityTier.SD, classifyVodQuality("The Race (2025)", PlaybackOrigin.MATFLIX_TV, knownHeight = 480))
        assertEquals(VodQualityTier.FULL_HD, classifyVodQuality("The Race (2025)", PlaybackOrigin.MATFLIX_TV, knownHeight = 1080))
        assertEquals(VodQualityTier.FULL_HD, classifyVodQuality("The Race (2025)", PlaybackOrigin.MATFLIX_TV, knownHeight = 800))
        assertEquals(VodQualityTier.UHD_4K, classifyVodQuality("The Race (2025)", PlaybackOrigin.MATFLIX_TV, knownHeight = 2160))

        // Do NOT apply the Full HD assumption to Stremio, Plex/Jellyfin/Emby/SMB, or unrelated IPTV playlists.
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("The Race (2025)", PlaybackOrigin.PLEX))
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("The Race (2025)", PlaybackOrigin.JELLYFIN))
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("The Race (2025)", PlaybackOrigin.EMBY))
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("The Race (2025)", PlaybackOrigin.SMB))
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("The Race (2025)", PlaybackOrigin.STREMIO))
        assertEquals(VodQualityTier.STANDARD, classifyVodQuality("The Race (2025)", PlaybackOrigin.IPTV))

        // Series episodes: unmarked Matflix TV series defaults to Full HD, explicit episode marker overrides, and explicit+unmarked deduplicate.
        val unmarkedShow = series(401L, "The Race (2025)", year = 2025, providerId = 1L)
        val explicitFhdShow = series(402L, "FHD: The Race (2025)", year = 2025, providerId = 1L)
        val uhdShow = series(403L, "4K: The Race (2025)", year = 2025, providerId = 1L)
        val epUnmarked = Episode("ep-u", 1, 1, "Pilot", null, null, null, "http://matflix/s/401/e1.mkv")
        val epExplicitFhd = Episode("ep-f", 1, 1, "Pilot", null, null, null, "http://matflix/s/402/e1.mkv")
        val ep4k = Episode("ep-4k", 1, 1, "Pilot", null, null, null, "http://matflix/s/403/e1.mkv")
        val ep720 = Episode("ep-hd", 1, 1, "Pilot 720p", null, null, null, "http://matflix/s/401/e1-hd.mkv")

        val epOpts = buildEpisodeQualityOptions(
            listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, unmarkedShow, epUnmarked, null, "Matflix TV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, explicitFhdShow, epExplicitFhd, "FHD", "Matflix TV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, uhdShow, ep4k, "4K", "Matflix TV"),
            ),
        )
        assertEquals(listOf(VodQualityTier.FULL_HD, VodQualityTier.UHD_4K), epOpts.map { it.tier })
        assertEquals(listOf("Full HD — 1080p", "4K UHD — 2160p"), epOpts.map { it.label })

        val epKnownHd = classifyEpisodeChoiceQuality(
            UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, unmarkedShow, ep720, null, "Matflix TV"),
        )
        assertEquals(VodQualityTier.HD, epKnownHd)
    }
}
