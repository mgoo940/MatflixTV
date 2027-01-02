package com.matflixtv.app.ui.vod

import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.source.STREMIO_ADDONS
import com.matflixtv.app.data.source.StremioAccountMeta
import com.matflixtv.app.data.source.StremioAddonSummary
import com.matflixtv.app.data.source.StremioAuthMethod
import com.matflixtv.app.data.source.StremioSessionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAccessCatalogsTest {

    private fun stremioProvider(
        id: Long = 2L,
        name: String = "Stremio",
        username: String? = "billy@matflixstreaming.co.uk",
        password: String? = "auth-token-123",
        enabled: Boolean = true,
        contentOff: String = Kind.LIVE.name,
        skipLibraries: String = "",
    ) = ProviderEntity(
        id = id,
        name = name,
        type = ProviderType.STREMIO,
        url = "https://api.strem.io",
        username = username,
        password = password,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = null,
        enabled = enabled,
        contentOff = contentOff,
        skipLibraries = skipLibraries,
    )

    private fun cat(
        id: Long,
        providerId: Long = 2L,
        kind: Kind = Kind.MOVIE,
        remoteId: String,
        name: String,
        sortOrder: Int = 0,
        hidden: Boolean = false,
        locked: Boolean = false,
        parentalLock: Boolean = false,
    ) = CategoryEntity(
        id = id,
        providerId = providerId,
        kind = kind,
        remoteId = remoteId,
        name = name,
        sortOrder = sortOrder,
        hidden = hidden,
        locked = locked,
        parentalLock = parentalLock,
    )

    @Test
    fun resolvesAllFourTilesForMoviesAndSeriesExclusivelyFromMatflixPremium() {
        val provider = stremioProvider()
        val meta = StremioAccountMeta(
            providerId = provider.id,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            autoLinked = true,
            addons = listOf(
                StremioAddonSummary(id = "com.linvo.cinemeta", name = "Cinemeta", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "uk.co.matflix.premium", name = "Matflix Premium", types = listOf("movie", "series"), hasCatalog = true),
            ),
        )

        val movieCategories = listOf(
            cat(10, remoteId = "com.linvo.cinemeta/movie/top", name = "Trending · Cinemeta", sortOrder = 0) to 100,
            cat(11, remoteId = "com.linvo.cinemeta/movie/latest", name = "Latest · Cinemeta", sortOrder = 1) to 100,
            cat(12, remoteId = "uk.co.matflix.premium/movie/latest_movies", name = "Latest Movies · Matflix Premium", sortOrder = 2) to 40,
            cat(13, remoteId = "uk.co.matflix.premium/movie/trending_movies", name = "Trending Movies · Matflix Premium", sortOrder = 3) to 45,
            cat(14, remoteId = "uk.co.matflix.premium/movie/netflix_movies", name = "Netflix · Matflix Premium", sortOrder = 4) to 60,
            cat(15, remoteId = "uk.co.matflix.premium/movie/disney_plus_movies", name = "Disney+ · Matflix Premium", sortOrder = 5) to 55,
            // Series catalogue must never match Movies tab even if present in same map.
            cat(16, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/netflix_series", name = "Netflix · Matflix Premium", sortOrder = 0) to 80,
        )

        val movieTiles = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to movieCategories),
            metaByProvider = mapOf(provider.id to meta),
        )

        assertEquals(
            listOf(
                QuickAccessTileType.LATEST,
                QuickAccessTileType.TRENDING,
                QuickAccessTileType.NETFLIX,
                QuickAccessTileType.DISNEY_PLUS,
            ),
            movieTiles.map { it.type },
        )
        assertEquals(listOf(12L, 13L, 14L, 15L), movieTiles.map { it.category.id })

        val seriesCategories = listOf(
            cat(20, kind = Kind.SERIES, remoteId = "com.linvo.cinemeta/series/trending", name = "Trending · Cinemeta", sortOrder = 0) to 90,
            cat(21, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/latest", name = "Latest Series · Matflix Premium", sortOrder = 1) to 30,
            cat(22, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/trending", name = "Trending Series · Matflix Premium", sortOrder = 2) to 35,
            cat(23, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/nfx", name = "Netflix Series · Matflix Premium", sortOrder = 3) to 50,
            cat(24, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/dnp", name = "Disney+ Series · Matflix Premium", sortOrder = 4) to 25,
        )

        val seriesTiles = resolveQuickAccessTiles(
            kind = Kind.SERIES,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to seriesCategories),
            metaByProvider = mapOf(provider.id to meta),
        )

        assertEquals(listOf(21L, 22L, 23L, 24L), seriesTiles.map { it.category.id })
    }

    @Test
    fun neverFallsBackToUnrelatedThirdPartyAddonsEvenOnMatflixLinkedAccount() {
        // User has a Matflix-linked Stremio account, but Matflix Premium is NOT installed —
        // only Cinemeta, Cyberflix, AIOMetadata, Trakt, TMDB, StreamingCatalogs, and an unknown add-on.
        val provider = stremioProvider(username = "billy@matflixstreaming.co.uk")
        val meta = StremioAccountMeta(
            providerId = provider.id,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            autoLinked = true,
            addons = listOf(
                StremioAddonSummary(id = "com.linvo.cinemeta", name = "Cinemeta", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "org.cyberflix.catalogs", name = "Cyberflix Catalogs", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "com.aiometadata.addon", name = "AIOMetadata", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "com.trakt.tv", name = "Trakt TV", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "com.tmdb.catalog", name = "TMDB Catalogs", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "com.streamingcatalogs.addon", name = "Streaming Catalogs", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "org.random.premium", name = "Generic Premium Catalogs", types = listOf("movie", "series"), hasCatalog = true),
            ),
        )

        val movieCategories = listOf(
            cat(100, remoteId = "com.linvo.cinemeta/movie/latest", name = "Latest · Cinemeta") to 100,
            cat(101, remoteId = "com.trakt.tv/movie/trending", name = "Trending · Trakt TV") to 100,
            cat(102, remoteId = "org.cyberflix.catalogs/movie/netflix", name = "Netflix · Cyberflix Catalogs") to 100,
            cat(103, remoteId = "com.aiometadata.addon/movie/disney_plus", name = "Disney+ · AIOMetadata") to 100,
            cat(104, remoteId = "com.tmdb.catalog/movie/trending", name = "Trending Movies · TMDB Catalogs") to 100,
            cat(105, remoteId = "com.streamingcatalogs.addon/movie/nfx", name = "Netflix · Streaming Catalogs") to 100,
            cat(106, remoteId = "org.random.premium/movie/netflix", name = "Netflix · Generic Premium Catalogs") to 100,
        )
        val seriesCategories = listOf(
            cat(200, kind = Kind.SERIES, remoteId = "com.linvo.cinemeta/series/latest", name = "Latest · Cinemeta") to 100,
            cat(201, kind = Kind.SERIES, remoteId = "com.trakt.tv/series/trending", name = "Trending · Trakt TV") to 100,
            cat(202, kind = Kind.SERIES, remoteId = "org.cyberflix.catalogs/series/netflix", name = "Netflix · Cyberflix Catalogs") to 100,
            cat(203, kind = Kind.SERIES, remoteId = "com.aiometadata.addon/series/disney_plus", name = "Disney+ · AIOMetadata") to 100,
        )

        assertTrue(
            resolveQuickAccessTiles(
                kind = Kind.MOVIE,
                providers = listOf(provider),
                activeProviderId = 1L,
                categoriesByProvider = mapOf(provider.id to movieCategories),
                metaByProvider = mapOf(provider.id to meta),
            ).isEmpty(),
        )
        assertTrue(
            resolveQuickAccessTiles(
                kind = Kind.SERIES,
                providers = listOf(provider),
                activeProviderId = 1L,
                categoriesByProvider = mapOf(provider.id to seriesCategories),
                metaByProvider = mapOf(provider.id to meta),
            ).isEmpty(),
        )
    }

    @Test
    fun hidesMissingIndividualMatflixPremiumTileWithoutFallingBackToThirdParty() {
        val provider = stremioProvider()
        val meta = StremioAccountMeta(
            providerId = provider.id,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            autoLinked = true,
            addons = listOf(
                StremioAddonSummary(id = "uk.co.matflix.premium", name = "Matflix Premium", types = listOf("movie"), hasCatalog = true),
                StremioAddonSummary(id = "org.cyberflix.catalogs", name = "Cyberflix", types = listOf("movie"), hasCatalog = true),
                StremioAddonSummary(id = "com.aiometadata.addon", name = "AIOMetadata", types = listOf("movie"), hasCatalog = true),
            ),
        )

        // Matflix Premium only exposes Latest and Netflix; Cyberflix/AIOMetadata expose Trending and Disney+.
        val categories = listOf(
            cat(1, remoteId = "uk.co.matflix.premium/movie/latest", name = "Latest · Matflix Premium") to 40,
            cat(2, remoteId = "uk.co.matflix.premium/movie/netflix", name = "Netflix · Matflix Premium") to 35,
            cat(3, remoteId = "org.cyberflix.catalogs/movie/trending", name = "Trending · Cyberflix") to 90,
            cat(4, remoteId = "com.aiometadata.addon/movie/disney_plus", name = "Disney+ · AIOMetadata") to 90,
        )

        val tiles = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to categories),
            metaByProvider = mapOf(provider.id to meta),
        )

        // Missing Trending & Disney+ shortcuts must be hidden, NEVER substituted from Cyberflix/AIOMetadata.
        assertEquals(listOf(QuickAccessTileType.LATEST, QuickAccessTileType.NETFLIX), tiles.map { it.type })
        assertEquals(listOf(1L, 2L), tiles.map { it.category.id })
    }

    @Test
    fun hidesUnavailableHiddenLockedParentalLockedSkippedOrEmptyTilesAndHidesRowWhenNoneMatch() {
        val provider = stremioProvider(
            skipLibraries = "uk.co.matflix.premium/movie/trending_movies",
        )
        val categories = listOf(
            cat(1, remoteId = "uk.co.matflix.premium/movie/latest_movies", name = "Latest", hidden = true) to 25,
            cat(2, remoteId = "uk.co.matflix.premium/movie/trending_movies", name = "Trending") to 25,
            cat(3, remoteId = "uk.co.matflix.premium/movie/netflix_movies", name = "Netflix", locked = true) to 25,
            cat(4, remoteId = "uk.co.matflix.premium/movie/disney_plus", name = "Disney+") to 0,
        )

        val none = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to categories),
        )
        assertTrue(none.isEmpty())

        val parentalCategories = listOf(
            cat(30, remoteId = "uk.co.matflix.premium/movie/netflix_movies", name = "Netflix", parentalLock = true) to 18,
            cat(31, remoteId = "uk.co.matflix.premium/movie/disney_plus", name = "Disney+") to 12,
        )
        val withParentalOff = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to parentalCategories),
            parentalOn = false,
        )
        assertEquals(
            listOf(QuickAccessTileType.NETFLIX, QuickAccessTileType.DISNEY_PLUS),
            withParentalOff.map { it.type },
        )

        val withParentalOn = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to parentalCategories),
            parentalOn = true,
        )
        assertEquals(listOf(QuickAccessTileType.DISNEY_PLUS), withParentalOn.map { it.type })
    }

    @Test
    fun supportsVerifiedMatflixDirectAddonFallbackAndRejectsNonMatflixDirectAddons() {
        val matflixUrl = "https://premium.matflixstreaming.co.uk/manifest.json"
        val cyberflixUrl = "https://cyberflix.elfhosted.com/manifest.json"

        // Multi-URL direct fallback provider: ONLY the add-on matching Matflix manifest URL digest is accepted.
        val multiDirectProvider = stremioProvider(
            id = 5L,
            username = "",
            password = "$STREMIO_ADDONS$matflixUrl\n$cyberflixUrl",
            enabled = true,
            contentOff = Kind.LIVE.name,
        )
        val meta = StremioAccountMeta(
            providerId = 5L,
            addons = listOf(
                StremioAddonSummary(
                    id = "custom.catalog.id",
                    name = "Catalogs",
                    types = listOf("movie"),
                    hasCatalog = true,
                    urlDigest = StremioSessionManager.tokenDigest(matflixUrl),
                ),
                StremioAddonSummary(
                    id = "other.catalog.id",
                    name = "Other Catalogs",
                    types = listOf("movie"),
                    hasCatalog = true,
                    urlDigest = StremioSessionManager.tokenDigest(cyberflixUrl),
                ),
            ),
        )
        val cats = listOf(
            cat(40, providerId = 5L, remoteId = "custom.catalog.id/movie/latest", name = "Latest Movies") to 20,
            cat(41, providerId = 5L, remoteId = "other.catalog.id/movie/netflix", name = "Netflix") to 20,
        )

        val active = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(multiDirectProvider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(5L to cats),
            metaByProvider = mapOf(5L to meta),
        )
        assertEquals(listOf(QuickAccessTileType.LATEST), active.map { it.type })
        assertEquals(listOf(40L), active.map { it.category.id })

        // Non-Matflix-only direct fallback provider must never surface quick-access tiles.
        val thirdPartyOnlyDirect = multiDirectProvider.copy(
            id = 6L,
            password = "$STREMIO_ADDONS$cyberflixUrl",
        )
        val thirdPartyTiles = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(thirdPartyOnlyDirect),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(
                6L to listOf(
                    cat(42, providerId = 6L, remoteId = "other.catalog.id/movie/latest", name = "Latest") to 20,
                    cat(43, providerId = 6L, remoteId = "other.catalog.id/movie/netflix", name = "Netflix") to 20,
                ),
            ),
        )
        assertTrue(thirdPartyTiles.isEmpty())

        // Disabled provider must not surface tiles.
        val disabled = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(multiDirectProvider.copy(enabled = false)),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(5L to cats),
            metaByProvider = mapOf(5L to meta),
        )
        assertTrue(disabled.isEmpty())

        // Provider with MOVIE disabled in contentOff must not surface Movie tiles.
        val movieOff = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(multiDirectProvider.copy(contentOff = "${Kind.LIVE.name},${Kind.MOVIE.name}")),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(5L to cats),
            metaByProvider = mapOf(5L to meta),
        )
        assertTrue(movieOff.isEmpty())
    }

    @Test
    fun rejectsOppositeKindCatalogKeys() {
        val provider = stremioProvider()
        val mismatchedKey = listOf(
            // Even if stored under Kind.MOVIE, remoteId explicitly encodes "series" type.
            cat(50, kind = Kind.MOVIE, remoteId = "uk.co.matflix.premium/series/netflix", name = "Netflix") to 40,
            // Name explicitly says Series while querying Movie.
            cat(51, kind = Kind.MOVIE, remoteId = "uk.co.matflix.premium/movie/cat1", name = "Disney+ Series") to 40,
        )

        val resolved = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to mismatchedKey),
        )
        assertTrue(resolved.isEmpty())
    }

    @Test
    fun resolvesAllSevenTilesInExactOrderWithLogosIncludingTop25AppleTvAndPrimeVideo() {
        val provider = stremioProvider()
        val meta = StremioAccountMeta(
            providerId = provider.id,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            autoLinked = true,
            addons = listOf(
                StremioAddonSummary(id = "com.linvo.cinemeta", name = "Cinemeta", types = listOf("movie", "series"), hasCatalog = true),
                StremioAddonSummary(id = "uk.co.matflix.premium", name = "Matflix Premium", types = listOf("movie", "series"), hasCatalog = true),
            ),
        )

        val movieCategories = listOf(
            cat(99, remoteId = "uk.co.matflix.premium/movie/amazon_prime_movies", name = "Amazon Prime Movies · Matflix Premium", sortOrder = 6) to 42,
            cat(100, remoteId = "uk.co.matflix.premium/movie/apple_tv_movies", name = "Apple TV Movies · Matflix Premium", sortOrder = 5) to 30,
            cat(101, remoteId = "uk.co.matflix.premium/movie/disney_plus_movies", name = "Disney+ Movies · Matflix Premium", sortOrder = 4) to 55,
            cat(102, remoteId = "uk.co.matflix.premium/movie/netflix_movies", name = "Netflix Movies · Matflix Premium", sortOrder = 3) to 60,
            cat(103, remoteId = "uk.co.matflix.premium/movie/top_25_movies", name = "Top 25 Movies · Matflix Premium", sortOrder = 2) to 25,
            cat(104, remoteId = "uk.co.matflix.premium/movie/trending_movies", name = "Trending Movies · Matflix Premium", sortOrder = 1) to 45,
            cat(105, remoteId = "uk.co.matflix.premium/movie/latest_movies", name = "Latest Movies · Matflix Premium", sortOrder = 0) to 40,
        )

        val movieTiles = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to movieCategories),
            metaByProvider = mapOf(provider.id to meta),
        )

        assertEquals(
            listOf(
                QuickAccessTileType.LATEST,
                QuickAccessTileType.TRENDING,
                QuickAccessTileType.TOP_TODAY,
                QuickAccessTileType.NETFLIX,
                QuickAccessTileType.DISNEY_PLUS,
                QuickAccessTileType.APPLE_TV,
                QuickAccessTileType.PRIME_VIDEO,
            ),
            movieTiles.map { it.type },
        )
        assertEquals(listOf(105L, 104L, 103L, 102L, 101L, 100L, 99L), movieTiles.map { it.category.id })

        // Text-only shortcuts have null logoRes; brand shortcuts carry bundled drawable logoRes.
        assertEquals(null, QuickAccessTileType.LATEST.logoRes)
        assertEquals(null, QuickAccessTileType.TRENDING.logoRes)
        assertEquals(null, QuickAccessTileType.TOP_TODAY.logoRes)
        assertTrue(QuickAccessTileType.NETFLIX.logoRes != null)
        assertTrue(QuickAccessTileType.DISNEY_PLUS.logoRes != null)
        assertTrue(QuickAccessTileType.APPLE_TV.logoRes != null)
        assertTrue(QuickAccessTileType.PRIME_VIDEO.logoRes != null)

        val seriesCategories = listOf(
            cat(201, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/latest_tv_shows", name = "Latest TV Shows · Matflix Premium") to 30,
            cat(202, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/trending_series", name = "Trending Series · Matflix Premium") to 35,
            cat(203, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/top_25_series", name = "Top 25 Series · Matflix Premium") to 25,
            cat(204, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/netflix_series", name = "Netflix Series · Matflix Premium") to 50,
            cat(205, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/disney_plus_series", name = "Disney+ Series · Matflix Premium") to 40,
            cat(206, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/apple_tv_plus_series", name = "Apple TV+ Series · Matflix Premium") to 20,
            cat(207, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/amazon_prime_tv_shows", name = "Amazon Prime TV Shows · Matflix Premium") to 28,
        )

        val seriesTiles = resolveQuickAccessTiles(
            kind = Kind.SERIES,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to seriesCategories),
            metaByProvider = mapOf(provider.id to meta),
        )

        assertEquals(
            listOf(
                QuickAccessTileType.LATEST,
                QuickAccessTileType.TRENDING,
                QuickAccessTileType.TOP_TODAY,
                QuickAccessTileType.NETFLIX,
                QuickAccessTileType.DISNEY_PLUS,
                QuickAccessTileType.APPLE_TV,
                QuickAccessTileType.PRIME_VIDEO,
            ),
            seriesTiles.map { it.type },
        )
        assertEquals(listOf(201L, 202L, 203L, 204L, 205L, 206L, 207L), seriesTiles.map { it.category.id })

        // Plain "Amazon Prime" series naming variation also resolves cleanly.
        val plainSeriesCategories = listOf(
            cat(210, kind = Kind.SERIES, remoteId = "uk.co.matflix.premium/series/amazon_prime", name = "Amazon Prime · Matflix Premium") to 24,
        )
        val plainSeriesTiles = resolveQuickAccessTiles(
            kind = Kind.SERIES,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to plainSeriesCategories),
            metaByProvider = mapOf(provider.id to meta),
        )
        assertEquals(listOf(QuickAccessTileType.PRIME_VIDEO), plainSeriesTiles.map { it.type })
        assertEquals(listOf(210L), plainSeriesTiles.map { it.category.id })
    }

    @Test
    fun neverFallsBackToThirdPartyForTopTodayAppleTvOrPrimeVideo() {
        val provider = stremioProvider()
        val meta = StremioAccountMeta(
            providerId = provider.id,
            email = "billy@matflixstreaming.co.uk",
            authMethod = StremioAuthMethod.MATFLIX_AUTO,
            autoLinked = true,
            addons = listOf(
                StremioAddonSummary(id = "uk.co.matflix.premium", name = "Matflix Premium", types = listOf("movie"), hasCatalog = true),
                StremioAddonSummary(id = "org.cyberflix.catalogs", name = "Cyberflix", types = listOf("movie"), hasCatalog = true),
                StremioAddonSummary(id = "com.aiometadata.addon", name = "AIOMetadata", types = listOf("movie"), hasCatalog = true),
            ),
        )

        // Matflix Premium omits Top 25, Apple TV, and Amazon Prime; third-party add-ons expose all three.
        val categories = listOf(
            cat(1, remoteId = "uk.co.matflix.premium/movie/latest", name = "Latest · Matflix Premium") to 30,
            cat(2, remoteId = "uk.co.matflix.premium/movie/netflix", name = "Netflix · Matflix Premium") to 30,
            cat(3, remoteId = "org.cyberflix.catalogs/movie/top_25_movies", name = "Top 25 Movies · Cyberflix") to 25,
            cat(4, remoteId = "com.aiometadata.addon/movie/apple_tv_movies", name = "Apple TV+ Movies · AIOMetadata") to 25,
            cat(5, remoteId = "org.cyberflix.catalogs/movie/amazon_prime_movies", name = "Amazon Prime Movies · Cyberflix") to 25,
        )

        val tiles = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to categories),
            metaByProvider = mapOf(provider.id to meta),
        )

        assertEquals(listOf(QuickAccessTileType.LATEST, QuickAccessTileType.NETFLIX), tiles.map { it.type })
        assertEquals(listOf(1L, 2L), tiles.map { it.category.id })
    }
}
