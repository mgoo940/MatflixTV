package com.matflixtv.app.data.addons

import com.matflixtv.app.data.db.VodMatchRow
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodTmdbMatcherTest {

    private fun movieRow(
        id: Long,
        name: String,
        year: Int? = null,
        providerId: Long = 1L,
        categoryId: Long? = 10L,
        remoteId: String = "m$id",
        addedAt: Long = 1_000L,
    ) = VodMatchRow(
        id = id,
        providerId = providerId,
        categoryId = categoryId,
        remoteId = remoteId,
        name = name,
        year = year,
        addedAt = addedAt,
    )

    private fun scope(
        kind: Kind,
        providers: List<Long> = listOf(1L),
        stremio: Set<Long> = emptySet(),
        lockUnrated: Boolean = false,
        fp: String = "${kind.name}|v1",
    ) = VodLibraryScope(
        kind = kind,
        orderedProviderIds = providers,
        stremioProviderIds = stremio,
        lockUnrated = lockUnrated,
        fingerprint = fp,
    )

    @Test
    fun matchesIptvQualityMarkersPrefixesAndYearsAndDeduplicatesVariants() = runTest {
        val movies = listOf(
            movieRow(1, "The Truman Show (1998)", year = null),
            movieRow(2, "The Truman Show 1998 FHD", year = null),
            movieRow(3, "4K - The Truman Show (1998)", year = null),
            movieRow(4, "UK | The Mask", year = null),
            movieRow(5, "UK | Bruce Almighty (2003) 1080p", year = 2003),
            movieRow(6, "Unrelated Action Movie (2022)", year = 2022),
        )
        val matcher = VodTmdbMatcher(
            readRowsAfter = { k, _, afterId, limit ->
                if (k == Kind.MOVIE) movies.filter { it.id > afterId }.take(limit) else emptyList()
            },
            lookupTmdbScoresByIds = { emptyList() },
        )

        val candidates = listOf(
            TmdbMatchCandidate(tmdbId = 37165L, series = false, title = "The Truman Show", year = 1998),
            TmdbMatchCandidate(tmdbId = 854L, series = false, title = "The Mask", year = 1994),
            TmdbMatchCandidate(tmdbId = 310L, series = false, title = "Bruce Almighty", year = 2003),
        )

        val matched = matcher.matchBatches(
            batches = listOf(CandidateBatch(candidates)),
            movieScope = scope(Kind.MOVIE),
            seriesScope = scope(Kind.SERIES),
        ).first()

        // 4K variant (id=3) wins for The Truman Show; all three quality variants deduplicate into one entry.
        assertEquals(listOf(Kind.MOVIE to 3L, Kind.MOVIE to 4L, Kind.MOVIE to 5L), matched)
    }

    @Test
    fun protectsAgainstRemakeMismatchesWhilePreservingDistinctRemakes() = runTest {
        val movies = listOf(
            movieRow(10, "The Mummy (1932)", year = 1932),
            movieRow(11, "The Mummy (1999)", year = 1999),
            movieRow(12, "UK | The Mummy", year = null), // unyeared copy
            movieRow(20, "Total Recall (1990)", year = 1990),
        )
        val matcher = VodTmdbMatcher(
            readRowsAfter = { k, _, afterId, limit ->
                if (k == Kind.MOVIE) movies.filter { it.id > afterId }.take(limit) else emptyList()
            },
            lookupTmdbScoresByIds = { emptyList() },
        )

        // Searching for The Mummy (2017) & Total Recall (2012) must NOT match 1932/1999/1990 or ambiguous unyeared copy!
        val wrongRemakes = matcher.matchBatches(
            batches = listOf(
                CandidateBatch(
                    listOf(
                        TmdbMatchCandidate(tmdbId = 282035L, series = false, title = "The Mummy", year = 2017),
                        TmdbMatchCandidate(tmdbId = 64635L, series = false, title = "Total Recall", year = 2012),
                    ),
                ),
            ),
            movieScope = scope(Kind.MOVIE),
            seriesScope = scope(Kind.SERIES),
        ).first()
        assertTrue("Remake mismatches must be rejected", wrongRemakes.isEmpty())

        // When both 1932 and 1999 are genuinely requested, BOTH are matched to their exact year without collapsing!
        val bothLegit = matcher.matchBatches(
            batches = listOf(
                CandidateBatch(
                    listOf(
                        TmdbMatchCandidate(tmdbId = 564L, series = false, title = "The Mummy", year = 1999),
                        TmdbMatchCandidate(tmdbId = 15849L, series = false, title = "The Mummy", year = 1932),
                    ),
                ),
            ),
            movieScope = scope(Kind.MOVIE),
            seriesScope = scope(Kind.SERIES),
        ).first()
        assertEquals(listOf(Kind.MOVIE to 11L, Kind.MOVIE to 10L), bothLegit)
    }

    @Test
    fun respectsFourTierPriorityConfirmedTmdbIdImdbIdTitleYearAndOriginalTitle() = runTest {
        val movies = listOf(
            // Tier 1: confirmed TMDB ID in tmdb_score under localized/playlist title
            movieRow(1, "EN | Spirited Away Special", year = 2001),
            // Tier 2: verified IMDb ID in remoteId
            movieRow(2, "Parasite Korean Edition", year = 2019, remoteId = "tt6751668"),
            // Tier 4: original_title match ("La Casa de Papel" -> "Money Heist" alt title)
            movieRow(3, "INT | La Haine (1995)", year = 1995),
        )
        val tmdbScores = listOf(
            TmdbScoreEntity(
                key = tmdbKey(false, "EN | Spirited Away Special", 2001)!!,
                score = 8.5,
                tmdbId = 129L,
                fetchedAt = 1_000L,
            ),
        )
        val matcher = VodTmdbMatcher(
            readRowsAfter = { k, _, afterId, limit ->
                if (k == Kind.MOVIE) movies.filter { it.id > afterId }.take(limit) else emptyList()
            },
            lookupTmdbScoresByIds = { ids -> tmdbScores.filter { it.tmdbId in ids } },
        )

        val matched = matcher.matchBatches(
            batches = listOf(
                CandidateBatch(
                    listOf(
                        TmdbMatchCandidate(tmdbId = 129L, series = false, title = "Spirited Away", year = 2001),
                        TmdbMatchCandidate(tmdbId = 496243L, series = false, title = "Parasite", year = 2019, imdbId = "tt6751668"),
                        TmdbMatchCandidate(tmdbId = 406L, series = false, title = "Hate", originalTitle = "La Haine", year = 1995),
                    ),
                ),
            ),
            movieScope = scope(Kind.MOVIE),
            seriesScope = scope(Kind.SERIES),
        ).first()

        assertEquals(listOf(Kind.MOVIE to 1L, Kind.MOVIE to 2L, Kind.MOVIE to 3L), matched)
    }

    @Test
    fun prioritisesMatflixIptvOverStremioAndExcludesCurrentTitleVariants() = runTest {
        val movies = listOf(
            // Current title in 3 variants (IPTV HD, IPTV 4K, Stremio)
            movieRow(1, "The Truman Show (1998) HD", year = 1998, providerId = 1L),
            movieRow(2, "4K - The Truman Show (1998)", year = 1998, providerId = 1L),
            movieRow(3, "The Truman Show", year = 1998, providerId = 2L, categoryId = null, remoteId = "tt0120382"),
            // Recommendation #1 present on BOTH IPTV and Stremio -> IPTV must win!
            movieRow(10, "UK | Eternal Sunshine of the Spotless Mind (2004)", year = 2004, providerId = 1L),
            movieRow(11, "Eternal Sunshine of the Spotless Mind", year = 2004, providerId = 2L, categoryId = null, remoteId = "tt0338013"),
            // Recommendation #2 present ONLY on Stremio -> Stremio included!
            movieRow(12, "Stranger Than Fiction", year = 2006, providerId = 2L, categoryId = null, remoteId = "tt0420223"),
        )
        val matcher = VodTmdbMatcher(
            readRowsAfter = { k, _, afterId, limit ->
                if (k == Kind.MOVIE) movies.filter { it.id > afterId }.take(limit) else emptyList()
            },
            lookupTmdbScoresByIds = { emptyList() },
        )

        val exclude = ExcludeTitleSpec(
            detailKey = Kind.MOVIE to 1L,
            tmdbId = 37165L,
            imdbId = "tt0120382",
            normalizedTitle = "the truman show",
            noArticleTitle = "truman show",
            year = 1998,
        )

        val matched = matcher.matchBatches(
            batches = listOf(
                CandidateBatch(
                    candidates = listOf(
                        TmdbMatchCandidate(tmdbId = 37165L, series = false, title = "The Truman Show", year = 1998),
                        TmdbMatchCandidate(tmdbId = 38L, series = false, title = "Eternal Sunshine of the Spotless Mind", year = 2004),
                        TmdbMatchCandidate(tmdbId = 1262L, series = false, title = "Stranger Than Fiction", year = 2006),
                    ),
                    exclude = exclude,
                ),
            ),
            movieScope = scope(Kind.MOVIE, providers = listOf(1L, 2L), stremio = setOf(2L)),
            seriesScope = scope(Kind.SERIES),
        ).first()

        assertEquals(listOf(Kind.MOVIE to 10L, Kind.MOVIE to 12L), matched)
    }

    @Test
    fun largePlaylistSinglePassStreamingAndCachedIndexPerformFastWithoutDuplicateScans() = runTest {
        val totalRows = 12_000
        val movies = ArrayList<VodMatchRow>(totalRows)
        for (i in 1..totalRows) {
            val name = when (i) {
                3_500 -> "4K - The Truman Show (1998)"
                7_800 -> "UK | The Mask 1994 FHD"
                11_950 -> "Bruce Almighty (2003)"
                else -> "EN | Filler Catalogue Title $i (20${10 + (i % 15)}) HD"
            }
            movies += movieRow(i.toLong(), name, year = null)
        }

        // 1) Streaming path (maxCachedIndexRows = 2_000 < 12_000): starring + crew run in ONE single keyset pass!
        var streamingScanStarts = 0
        val streamingMatcher = VodTmdbMatcher(
            readRowsAfter = { k, _, afterId, limit ->
                if (k == Kind.MOVIE) {
                    if (afterId == 0L) streamingScanStarts++
                    val startIdx = afterId.toInt()
                    if (startIdx >= movies.size) emptyList()
                    else movies.subList(startIdx, minOf(movies.size, startIdx + limit))
                } else {
                    emptyList()
                }
            },
            lookupTmdbScoresByIds = { emptyList() },
            maxCachedIndexRows = 2_000,
            pageSize = 2_000,
        )

        val t0 = System.nanoTime()
        val streamingResult = streamingMatcher.matchBatches(
            batches = listOf(
                CandidateBatch(
                    listOf(
                        TmdbMatchCandidate(37165L, false, "The Truman Show", year = 1998),
                        TmdbMatchCandidate(854L, false, "The Mask", year = 1994),
                    ),
                ),
                CandidateBatch(
                    listOf(
                        TmdbMatchCandidate(310L, false, "Bruce Almighty", year = 2003),
                    ),
                ),
            ),
            movieScope = scope(Kind.MOVIE),
            seriesScope = scope(Kind.SERIES),
        )
        val streamingMs = (System.nanoTime() - t0) / 1_000_000L

        assertEquals(1, streamingScanStarts) // BOTH batches completed in a single pass!
        assertEquals(listOf(Kind.MOVIE to 3_500L, Kind.MOVIE to 7_800L), streamingResult[0])
        assertEquals(listOf(Kind.MOVIE to 11_950L), streamingResult[1])
        assertTrue("Expected fast single-pass scan over 12k rows, took ${streamingMs}ms", streamingMs < 5_000L)

        // 2) Cached index path (maxCachedIndexRows = 35_000 >= 12_000): 2nd lookup performs 0 DB scans!
        var cachedScanStarts = 0
        val cachedMatcher = VodTmdbMatcher(
            readRowsAfter = { k, _, afterId, limit ->
                if (k == Kind.MOVIE) {
                    if (afterId == 0L) cachedScanStarts++
                    val startIdx = afterId.toInt()
                    if (startIdx >= movies.size) emptyList()
                    else movies.subList(startIdx, minOf(movies.size, startIdx + limit))
                } else {
                    emptyList()
                }
            },
            lookupTmdbScoresByIds = { emptyList() },
            maxCachedIndexRows = 35_000,
            pageSize = 2_000,
        )

        val first = cachedMatcher.matchBatches(
            batches = listOf(CandidateBatch(listOf(TmdbMatchCandidate(37165L, false, "The Truman Show", year = 1998)))),
            movieScope = scope(Kind.MOVIE, fp = "MOVIE|v1"),
            seriesScope = scope(Kind.SERIES),
        )
        val second = cachedMatcher.matchBatches(
            batches = listOf(CandidateBatch(listOf(TmdbMatchCandidate(310L, false, "Bruce Almighty", year = 2003)))),
            movieScope = scope(Kind.MOVIE, fp = "MOVIE|v1"),
            seriesScope = scope(Kind.SERIES),
        )
        assertEquals(1, cachedScanStarts) // Second lookup reused cached index with 0 DB reads!
        assertEquals(listOf(Kind.MOVIE to 3_500L), first[0])
        assertEquals(listOf(Kind.MOVIE to 11_950L), second[0])

        // Fingerprint change invalidates cached index immediately.
        cachedMatcher.matchBatches(
            batches = listOf(CandidateBatch(listOf(TmdbMatchCandidate(854L, false, "The Mask", year = 1994)))),
            movieScope = scope(Kind.MOVIE, fp = "MOVIE|v2"),
            seriesScope = scope(Kind.SERIES),
        )
        assertEquals(2, cachedScanStarts)
    }
}
