package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.ChooseSourceDecision
import com.matflixtv.app.data.search.PlaybackActionDecision
import com.matflixtv.app.data.search.PlaybackOrigin
import com.matflixtv.app.data.search.PlaybackUnavailableReason
import com.matflixtv.app.data.search.SourceInvalidationKind
import com.matflixtv.app.data.search.UnifiedEpisodeChoice
import com.matflixtv.app.data.search.UnifiedEpisodeSources
import com.matflixtv.app.data.search.UnifiedSourceOption
import com.matflixtv.app.data.search.UnifiedVodGroup
import com.matflixtv.app.data.search.VodQualityTier
import com.matflixtv.app.data.search.buildEpisodeQualityOptions
import com.matflixtv.app.data.search.buildMovieQualityOptions
import com.matflixtv.app.data.search.mergeSeriesEpisodes
import com.matflixtv.app.data.search.resolveEpisodeChooseSourceDecision
import com.matflixtv.app.data.search.resolveEpisodePlayDecision
import com.matflixtv.app.data.search.resolveMovieChooseSourceDecision
import com.matflixtv.app.data.search.resolveMoviePlayDecision
import com.matflixtv.app.data.search.resolveRawSeriesVariantEpisodes
import com.matflixtv.app.data.search.selectPreferredQualityIndex
import com.matflixtv.app.data.search.shouldCancelPendingPlaybackForInvalidation
import com.matflixtv.app.data.settings.PreferredPlaybackQuality
import com.matflixtv.app.data.source.STREMIO_PLAY
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for series (and equivalent movie) Play and Choose Source lifecycles:
 * prevents silent cancellations, silent no-ops, merged-detail cache pollution, and blocked retries.
 */
class SeriesPlaybackLifecycleRegressionTest {

    private fun seriesItem(
        id: Long,
        name: String,
        providerId: Long = 1L,
        remoteId: String = "series-$id",
    ) = VodItem(
        id = id,
        kind = Kind.SERIES,
        remoteId = remoteId,
        name = name,
        poster = null,
        year = 2023,
        rating = 8.5,
        categoryId = 10L,
        streamUrl = null,
        providerId = providerId,
    )

    private fun movieItem(
        id: Long,
        name: String,
        providerId: Long = 1L,
        streamUrl: String? = "http://iptv.example/movie/$id.mkv",
        remoteId: String = "movie-$id",
    ) = VodItem(
        id = id,
        kind = Kind.MOVIE,
        remoteId = remoteId,
        name = name,
        poster = null,
        year = 2023,
        rating = 8.1,
        categoryId = 10L,
        streamUrl = streamUrl,
        providerId = providerId,
    )

    private fun ep(
        remoteId: String,
        season: Int,
        number: Int,
        streamUrl: String,
        title: String = "Episode $number",
    ) = Episode(
        remoteId = remoteId,
        season = season,
        number = number,
        title = title,
        plot = null,
        thumb = null,
        durationSecs = 3000,
        streamUrl = streamUrl,
    )

    @Test
    fun seriesWithSingleAvailableQualityStartsDirectPlaybackImmediately() {
        val primary = seriesItem(1L, "Severance")
        val episode = ep("ep-s1e1", 1, 1, "http://iptv.example/sev/s1e1.mkv")
        val epSources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(
                    origin = PlaybackOrigin.MATFLIX_TV,
                    sourceItem = primary,
                    episode = episode,
                    providerName = "MatflixTV",
                ),
            ),
            stremioChoice = null,
        )

        val qualityOptions = buildEpisodeQualityOptions(epSources.iptvChoices)
        assertEquals(1, qualityOptions.size)
        assertEquals(VodQualityTier.FULL_HD, qualityOptions.first().tier)

        val decision = resolveEpisodePlayDecision(
            episode = episode,
            qualityOptions = qualityOptions,
            preferredIndex = 0,
            episodeSources = epSources,
            fallbackSourceItem = primary,
        )

        assertTrue(decision is PlaybackActionDecision.PlayDirect)
        val play = decision as PlaybackActionDecision.PlayDirect
        assertEquals("http://iptv.example/sev/s1e1.mkv", play.url)
        assertEquals("ep-s1e1", play.episodeRemoteId)
        assertEquals(1L, play.sourceProviderId)
        assertEquals(primary, play.sourceItem)
    }

    @Test
    fun seriesWithMultipleQualityVariantsOpensQualitySelectorWithPreferredIndex() {
        val fhdSeries = seriesItem(1L, "Severance")
        val uhdSeries = seriesItem(2L, "4K | Severance")
        val dvSeries = seriesItem(3L, "4KDV | Severance")
        val canonicalEp = ep("fhd-s1e1", 1, 1, "http://iptv.example/fhd/s1e1.mkv")

        val epSources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, fhdSeries, canonicalEp, providerName = "MatflixTV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, uhdSeries, ep("4k-s1e1", 1, 1, "http://iptv.example/4k/s1e1.mkv"), providerName = "MatflixTV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, dvSeries, ep("dv-s1e1", 1, 1, "http://iptv.example/dv/s1e1.mkv"), providerName = "MatflixTV"),
            ),
            stremioChoice = null,
        )

        val qualityOptions = buildEpisodeQualityOptions(epSources.iptvChoices)
        val preferredIdx = selectPreferredQualityIndex(qualityOptions, PreferredPlaybackQuality.UHD_4K)
        val decision = resolveEpisodePlayDecision(
            episode = canonicalEp,
            qualityOptions = qualityOptions,
            preferredIndex = preferredIdx,
            episodeSources = epSources,
            fallbackSourceItem = fhdSeries,
        )

        assertTrue(decision is PlaybackActionDecision.ShowQualitySelector)
        val selector = decision as PlaybackActionDecision.ShowQualitySelector
        assertEquals(listOf(VodQualityTier.FULL_HD, VodQualityTier.UHD_4K, VodQualityTier.UHD_4K_DV), selector.options.map { it.tier })
        assertEquals(VodQualityTier.UHD_4K, selector.options[selector.preferredIndex].tier)
    }

    @Test
    fun seriesWithBothIptvAndStremioShowsBothInChooseSourceWhilePlayStaysOnIptv() {
        val fhdSeries = seriesItem(1L, "Dark", providerId = 1L)
        val uhdSeries = seriesItem(2L, "4K | Dark", providerId = 1L)
        val stremioSeries = seriesItem(-50L, "Dark", providerId = 99L, remoteId = "tt5753856")
        val canonicalEp = ep("fhd-s1e2", 1, 2, "http://iptv.example/fhd/s1e2.mkv")
        val stremioEp = ep("tt5753856:1:2", 1, 2, "${STREMIO_PLAY}series/tt5753856:1:2")

        val epSources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, fhdSeries, canonicalEp, providerName = "MatflixTV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, uhdSeries, ep("4k-s1e2", 1, 2, "http://iptv.example/4k/s1e2.mkv"), providerName = "MatflixTV"),
            ),
            stremioChoice = UnifiedEpisodeChoice(PlaybackOrigin.STREMIO, stremioSeries, stremioEp, providerName = "Stremio"),
        )
        val qualityOptions = buildEpisodeQualityOptions(epSources.iptvChoices)
        val preferredIdx = selectPreferredQualityIndex(qualityOptions, PreferredPlaybackQuality.FULL_HD)

        // Play opens playlist quality selector without Stremio interfering
        val playDecision = resolveEpisodePlayDecision(
            episode = canonicalEp,
            qualityOptions = qualityOptions,
            preferredIndex = preferredIdx,
            episodeSources = epSources,
            fallbackSourceItem = fhdSeries,
        )
        assertTrue(playDecision is PlaybackActionDecision.ShowQualitySelector)
        assertEquals(2, (playDecision as PlaybackActionDecision.ShowQualitySelector).options.size)

        // Choose Source shows both Matflix TV and Stremio
        val unifiedOptions = listOf(
            VodViewModel.UnifiedPlayOption("Matflix TV ›", canonicalEp.streamUrl, 1L, isStremioBrowser = false, opensQualityPicker = true, sourceItem = fhdSeries),
            VodViewModel.UnifiedPlayOption("Stremio ›", stremioEp.streamUrl, 99L, isStremioBrowser = true, opensQualityPicker = false, sourceItem = stremioSeries),
        )
        val chooseDecision = resolveEpisodeChooseSourceDecision(
            episode = canonicalEp,
            unifiedOptions = unifiedOptions,
            qualityOptions = qualityOptions,
            preferredIndex = preferredIdx,
            episodeSources = epSources,
            fallbackSourceItem = fhdSeries,
        )
        assertTrue(chooseDecision is ChooseSourceDecision.ShowSourceMenu)
        val menu = chooseDecision as ChooseSourceDecision.ShowSourceMenu
        assertEquals(2, menu.options.size)
        assertTrue(menu.options[0].opensQualityPicker)
        assertTrue(menu.options[1].isStremioBrowser)
    }

    @Test
    fun pressingPlayBeforeEpisodeDiscoveryCompletesAwaitsDiscoveryAndNeverNoOps() = runTest {
        val primary = seriesItem(10L, "Andor")
        val discoveryGate = CompletableDeferred<List<Episode>>()

        // Before discovery finishes, calling decision with null episode reports EPISODES_UNAVAILABLE (not a silent no-op)
        val unavailableBeforeLoad = resolveEpisodePlayDecision(
            episode = null,
            qualityOptions = emptyList(),
            preferredIndex = -1,
            episodeSources = null,
            fallbackSourceItem = primary,
        )
        assertEquals(
            PlaybackActionDecision.Unavailable(PlaybackUnavailableReason.EPISODES_UNAVAILABLE),
            unavailableBeforeLoad,
        )

        // Pressing Play awaits the in-flight discovery job and plays as soon as episodes arrive
        var resolvedDecision: PlaybackActionDecision? = null
        val playJob = launch {
            val loaded = discoveryGate.await()
            val target = loaded.firstOrNull()
            resolvedDecision = resolveEpisodePlayDecision(
                episode = target,
                qualityOptions = emptyList(),
                preferredIndex = -1,
                episodeSources = null,
                fallbackSourceItem = primary,
            )
        }
        assertTrue(playJob.isActive)
        discoveryGate.complete(listOf(ep("andor-s1e1", 1, 1, "http://iptv.example/andor/s1e1.mkv")))
        playJob.join()

        assertTrue(resolvedDecision is PlaybackActionDecision.PlayDirect)
        assertEquals("http://iptv.example/andor/s1e1.mkv", (resolvedDecision as PlaybackActionDecision.PlayDirect).url)
    }

    @Test
    fun chooseSourceWhileDiscoveryPendingNeverSilentlyNoOpsAcrossAllFallbacks() {
        val primary = seriesItem(11L, "Silo")
        val uhd = seriesItem(12L, "4K | Silo")
        val s2e3 = ep("silo-s2e3", 2, 3, "http://iptv.example/silo/s2e3.mkv")
        val blankEp = ep("silo-empty", 2, 4, "   ")

        // Case 1: Only 1 local provider remains after discovery, with 2 qualities -> opens quality selector (previously silent no-op!)
        val twoQualitiesSources = UnifiedEpisodeSources(
            iptvChoices = listOf(
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, primary, s2e3, providerName = "MatflixTV"),
                UnifiedEpisodeChoice(PlaybackOrigin.MATFLIX_TV, uhd, ep("silo-4k-s2e3", 2, 3, "http://iptv.example/silo4k/s2e3.mkv"), providerName = "MatflixTV"),
            ),
            stremioChoice = null,
        )
        val qOpts = buildEpisodeQualityOptions(twoQualitiesSources.iptvChoices)
        val multiQualityDecision = resolveEpisodeChooseSourceDecision<VodViewModel.UnifiedPlayOption>(
            episode = s2e3,
            unifiedOptions = emptyList(),
            qualityOptions = qOpts,
            preferredIndex = 0,
            episodeSources = twoQualitiesSources,
            fallbackSourceItem = primary,
        )
        assertTrue(multiQualityDecision is ChooseSourceDecision.ShowQualitySelector)

        // Case 2: Only 1 playable IPTV stream remains -> plays directly instead of silent no-op
        val singleStreamDecision = resolveEpisodeChooseSourceDecision<VodViewModel.UnifiedPlayOption>(
            episode = s2e3,
            unifiedOptions = emptyList(),
            qualityOptions = qOpts.take(1),
            preferredIndex = 0,
            episodeSources = null,
            fallbackSourceItem = primary,
        )
        assertTrue(singleStreamDecision is ChooseSourceDecision.PlayDirect)
        assertEquals("http://iptv.example/silo/s2e3.mkv", (singleStreamDecision as ChooseSourceDecision.PlayDirect).url)

        // Case 3: Stremio-only episode -> opens Stremio streams
        val stremioItem = seriesItem(-90L, "Silo", providerId = 99L, remoteId = "tt14688458")
        val stremioEp = ep("tt14688458:2:3", 2, 3, "${STREMIO_PLAY}series/tt14688458:2:3")
        val stremioOnlyDecision = resolveEpisodeChooseSourceDecision<VodViewModel.UnifiedPlayOption>(
            episode = stremioEp,
            unifiedOptions = emptyList(),
            qualityOptions = emptyList(),
            preferredIndex = -1,
            episodeSources = UnifiedEpisodeSources(
                iptvChoices = emptyList(),
                stremioChoice = UnifiedEpisodeChoice(PlaybackOrigin.STREMIO, stremioItem, stremioEp, providerName = "Stremio"),
            ),
            fallbackSourceItem = primary,
        )
        assertTrue(stremioOnlyDecision is ChooseSourceDecision.OpenStremioStreams)
        assertEquals(99L, (stremioOnlyDecision as ChooseSourceDecision.OpenStremioStreams).sourceProviderId)

        // Case 4: No playable stream at all -> explicit Unavailable (triggers error + retry dialog)
        val unavailableDecision = resolveEpisodeChooseSourceDecision<VodViewModel.UnifiedPlayOption>(
            episode = blankEp,
            unifiedOptions = emptyList(),
            qualityOptions = emptyList(),
            preferredIndex = -1,
            episodeSources = null,
            fallbackSourceItem = primary,
        )
        assertEquals(
            ChooseSourceDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM),
            unavailableDecision,
        )
    }

    @Test
    fun catalogueInvalidationsDoNotCancelActivePlaybackWhileStructuralInvalidationsDo() {
        // Unrelated movie catalogue update must never cancel series playback
        assertFalse(shouldCancelPendingPlaybackForInvalidation(Kind.SERIES, SourceInvalidationKind.MOVIE_CATALOGUE_REVISION))
        // Background series catalogue update must never silently cancel active series playback
        assertFalse(shouldCancelPendingPlaybackForInvalidation(Kind.SERIES, SourceInvalidationKind.SERIES_CATALOGUE_REVISION))
        // Same for movies
        assertFalse(shouldCancelPendingPlaybackForInvalidation(Kind.MOVIE, SourceInvalidationKind.SERIES_CATALOGUE_REVISION))
        assertFalse(shouldCancelPendingPlaybackForInvalidation(Kind.MOVIE, SourceInvalidationKind.MOVIE_CATALOGUE_REVISION))
        // Genuine structural changes (provider removed/disabled, merge toggled, parental policy changed) DO invalidate
        assertTrue(shouldCancelPendingPlaybackForInvalidation(Kind.SERIES, SourceInvalidationKind.STRUCTURAL))
        assertTrue(shouldCancelPendingPlaybackForInvalidation(Kind.MOVIE, SourceInvalidationKind.STRUCTURAL))
    }

    @Test
    fun failedSecondaryVariantNeverBlocksPrimaryPlaybackAndMergedDetailsNeverPolluteRawCache() = runTest {
        val primary = seriesItem(20L, "Fallout")
        val secondary4k = seriesItem(21L, "4K | Fallout")
        val primaryEp = ep("fallout-fhd-s1e1", 1, 1, "http://iptv.example/fallout/fhd/s1e1.mkv")
        val leakedStremioEp = ep("tt12637874:1:9", 1, 9, "${STREMIO_PLAY}series/tt12637874:1:9")

        // Raw per-variant cache stays completely isolated from merged UI details containing Stremio episodes
        val rawCache = mutableMapOf<Pair<Kind, Long>, List<Episode>>()
        val primaryRaw = resolveRawSeriesVariantEpisodes(primary.detailKey, rawCache) {
            listOf(primaryEp, leakedStremioEp)
        }
        // Stremio URLs are stripped from raw IPTV variant lists
        assertEquals(listOf(primaryEp), primaryRaw)
        assertEquals(listOf(primaryEp), rawCache[primary.detailKey])

        // Secondary variant fails (returns empty list) -> primary still merges and plays cleanly
        val secondaryRaw = resolveRawSeriesVariantEpisodes(secondary4k.detailKey, rawCache) {
            emptyList()
        }
        assertTrue(secondaryRaw.isEmpty())
        assertFalse(rawCache.containsKey(secondary4k.detailKey))

        val merged = mergeSeriesEpisodes(
            iptvSources = listOfNotNull(
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, primary, providerName = "MatflixTV") to primaryRaw,
                secondaryRaw.takeIf { it.isNotEmpty() }?.let {
                    UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, secondary4k, providerName = "MatflixTV") to it
                },
            ),
            stremioSource = null,
        )
        val s1e1Sources = merged.sourcesByEpisode[1 to 1]
        val opts = buildEpisodeQualityOptions(s1e1Sources?.iptvChoices.orEmpty())
        val decision = resolveEpisodePlayDecision(
            episode = merged.episodes.first(),
            qualityOptions = opts,
            preferredIndex = 0,
            episodeSources = s1e1Sources,
            fallbackSourceItem = primary,
        )
        assertTrue(decision is PlaybackActionDecision.PlayDirect)
        assertEquals("http://iptv.example/fallout/fhd/s1e1.mkv", (decision as PlaybackActionDecision.PlayDirect).url)
    }

    @Test
    fun retryingPlaybackAfterCancellationOrTimeoutResetsCleanlyAndSucceeds() = runTest {
        val primary = seriesItem(30L, "Shogun")
        val targetEp = ep("shogun-s1e1", 1, 1, "http://iptv.example/shogun/s1e1.mkv")

        var pendingJob: Job? = null
        var checking = false
        var playedUrl: String? = null

        // Attempt 1: cancelled while awaiting slow discovery (e.g. Back pressed)
        val slowGate = CompletableDeferred<Unit>()
        val job1 = launch {
            val self = coroutineContext[Job]
            checking = true
            try {
                withTimeoutOrNull(5_000L) { slowGate.await() }
            } finally {
                if (pendingJob === self) {
                    checking = false
                    pendingJob = null
                }
            }
        }
        pendingJob = job1
        testScheduler.runCurrent()
        assertTrue(checking)

        // Cancel attempt 1 (Back press) and immediately launch attempt 2 before job1's finally finishes
        job1.cancel()
        pendingJob = null
        checking = false

        val job2 = launch {
            val self = coroutineContext[Job]
            checking = true
            try {
                val decision = resolveEpisodePlayDecision(
                    episode = targetEp,
                    qualityOptions = emptyList(),
                    preferredIndex = -1,
                    episodeSources = null,
                    fallbackSourceItem = primary,
                )
                if (decision is PlaybackActionDecision.PlayDirect) {
                    playedUrl = decision.url
                }
            } finally {
                if (pendingJob === self) {
                    checking = false
                    pendingJob = null
                }
            }
        }
        pendingJob = job2
        testScheduler.advanceUntilIdle()

        assertEquals("http://iptv.example/shogun/s1e1.mkv", playedUrl)
        assertFalse(checking)
        assertEquals(null, pendingJob)
    }

    @Test
    fun movieChooseSourceNeverDispatchesIptvUrlToStremioAndNeverSilentlyNoOps() {
        val iptvMovie = movieItem(40L, "Dune", streamUrl = "http://iptv.example/dune.mkv")
        val uhdMovie = movieItem(41L, "4K | Dune", streamUrl = "http://iptv.example/dune4k.mkv")
        val group = UnifiedVodGroup(
            primary = iptvMovie,
            iptvSources = listOf(
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, iptvMovie, providerName = "MatflixTV"),
                UnifiedSourceOption(PlaybackOrigin.MATFLIX_TV, uhdMovie, providerName = "MatflixTV"),
            ),
            stremioSources = emptyList(),
        )

        // When unifiedOptions is empty (only 1 provider) but 2 local qualities exist -> ShowQualitySelector (NOT OpenStremioStreams!)
        val movieQualities = buildMovieQualityOptions(group.iptvSources)
        val multiQualityChoose = resolveMovieChooseSourceDecision<VodViewModel.UnifiedPlayOption>(
            resolvedItem = iptvMovie,
            unifiedOptions = emptyList(),
            qualityOptions = movieQualities,
            preferredIndex = 0,
            group = group,
        )
        assertTrue(multiQualityChoose is ChooseSourceDecision.ShowQualitySelector)

        // Single IPTV movie with no Stremio source -> PlayDirect (NEVER OpenStremioStreams!)
        val singleChoose = resolveMovieChooseSourceDecision<VodViewModel.UnifiedPlayOption>(
            resolvedItem = iptvMovie,
            unifiedOptions = emptyList(),
            qualityOptions = emptyList(),
            preferredIndex = -1,
            group = null,
        )
        assertTrue(singleChoose is ChooseSourceDecision.PlayDirect)
        assertEquals("http://iptv.example/dune.mkv", (singleChoose as ChooseSourceDecision.PlayDirect).url)

        // Missing movie stream URL -> explicit Unavailable instead of silent no-op
        val brokenMovie = movieItem(42L, "Broken", streamUrl = null)
        assertEquals(
            PlaybackActionDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM),
            resolveMoviePlayDecision(brokenMovie, emptyList(), -1, group = null),
        )
        assertEquals(
            ChooseSourceDecision.Unavailable(PlaybackUnavailableReason.NO_PLAYABLE_STREAM),
            resolveMovieChooseSourceDecision<VodViewModel.UnifiedPlayOption>(brokenMovie, emptyList(), emptyList(), -1, group = null),
        )
    }
}
