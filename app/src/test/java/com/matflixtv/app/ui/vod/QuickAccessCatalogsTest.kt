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
    ) = CategoryEntity(
        id = id,
        providerId = providerId,
        kind = kind,
        remoteId = remoteId,
        name = name,
        sortOrder = sortOrder,
        hidden = hidden,
        locked = locked,
    )

    @Test
    fun resolvesAllFourTilesForMoviesAndSeriesPrefersMatflixPremiumOverCinemeta() {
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
    fun hidesUnavailableHiddenLockedSkippedOrEmptyTilesAndHidesRowWhenNoneMatch() {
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

        val partial = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(
                provider.id to listOf(
                    cat(30, remoteId = "uk.co.matflix.premium/movie/netflix_movies", name = "Netflix") to 18,
                    cat(31, remoteId = "uk.co.matflix.premium/movie/disney_plus", name = "Disney+") to 12,
                ),
            ),
        )
        assertEquals(
            listOf(QuickAccessTileType.NETFLIX, QuickAccessTileType.DISNEY_PLUS),
            partial.map { it.type },
        )
    }

    @Test
    fun supportsDirectAddonFallbackAndRespectsDisabledProviderOrContentKind() {
        val directFallbackProvider = stremioProvider(
            id = 5L,
            username = "",
            password = "${STREMIO_ADDONS}https://premium.matflix.example/manifest.json",
            enabled = true,
            contentOff = Kind.LIVE.name,
        )
        val cats = listOf(
            cat(40, providerId = 5L, remoteId = "matflix.catalogs/movie/latest", name = "Latest Movies") to 20,
            cat(41, providerId = 5L, remoteId = "matflix.catalogs/movie/trending", name = "Trending Movies") to 20,
        )

        val active = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(directFallbackProvider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(5L to cats),
        )
        assertEquals(listOf(QuickAccessTileType.LATEST, QuickAccessTileType.TRENDING), active.map { it.type })

        // Disabled provider must not surface tiles.
        val disabled = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(directFallbackProvider.copy(enabled = false)),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(5L to cats),
        )
        assertTrue(disabled.isEmpty())

        // Provider with MOVIE disabled in contentOff must not surface Movie tiles.
        val movieOff = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(directFallbackProvider.copy(contentOff = "${Kind.LIVE.name},${Kind.MOVIE.name}")),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(5L to cats),
        )
        assertTrue(movieOff.isEmpty())
    }

    @Test
    fun rejectsOppositeKindCatalogKeys() {
        val provider = stremioProvider()
        val mismatchedKey = listOf(
            // Even if stored under Kind.MOVIE, remoteId explicitly encodes "series" type.
            cat(50, kind = Kind.MOVIE, remoteId = "matflix/series/netflix", name = "Netflix") to 40,
            // Name explicitly says Series while querying Movie.
            cat(51, kind = Kind.MOVIE, remoteId = "matflix/movie/cat1", name = "Disney+ Series") to 40,
        )

        val resolved = resolveQuickAccessTiles(
            kind = Kind.MOVIE,
            providers = listOf(provider),
            activeProviderId = 1L,
            categoriesByProvider = mapOf(provider.id to mismatchedKey),
        )
        assertTrue(resolved.isEmpty())
    }
}
