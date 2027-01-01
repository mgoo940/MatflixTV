package com.matflixtv.app.data.db

import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.VodSort
import kotlin.random.Random

/**
 * Effective catalogue ordering resolved for a VOD category query.
 * - [RANDOM]: session-seeded deterministic SQLite ordering (IPTV playlist catalogues only).
 * - [AZ]: alphabetical ordering by title.
 * - [PLAYLIST]: original provider/add-on ordering (always used for Stremio catalogues).
 * - [ADDED]: most recently added first.
 */
enum class VodEffectiveOrder {
    RANDOM,
    AZ,
    PLAYLIST,
    ADDED,
}

/**
 * Session-scoped seed pair `(seedA, seedB)` used in SQLite deterministic ordering expressions:
 * `ORDER BY ((id * :seedA + :seedB) & 2147483647), id`.
 *
 * - Consistent across the entire app session (identical order across rows, full category grids,
 *   Back navigation, and paginated `LIMIT`/`OFFSET` queries with zero duplicates or gaps).
 * - Freshly generated on each new app session.
 * - Bounded multiplier (`seedA` odd in `[1_000_003, 1_999_999_999]`, `seedB` in `[1, 2_147_483_647]`)
 *   avoids 64-bit signed integer overflow in SQLite across large libraries and Fire OS 6/7 SQLite builds.
 */
data class SessionVodRandomSeed(
    val seedA: Long,
    val seedB: Long,
) {
    init {
        require(seedA > 0L && (seedA and 1L) == 1L) { "seedA must be a positive odd integer" }
        require(seedB in 1L..2_147_483_647L) { "seedB must be in 1..2147483647" }
    }

    /** Matches the exact SQLite expression `((id * seedA + seedB) & 2147483647)` for verification/tests. */
    fun scoreForId(id: Long): Long = (id * seedA + seedB) and 2_147_483_647L

    companion object {
        fun generate(random: Random = Random.Default): SessionVodRandomSeed {
            // Ensure odd multiplier coprime to 2^31 for uniform dispersion over sequential Room row IDs.
            val rawA = random.nextLong(500_001L, 999_999_999L)
            val oddA = (rawA * 2L) + 1L
            val b = random.nextLong(1L, 2_147_483_647L)
            return SessionVodRandomSeed(seedA = oddA, seedB = b)
        }
    }
}

/** Returns true strictly for IPTV playlist providers (never Stremio or media servers). */
fun isPlaylistCatalogueProvider(providerType: ProviderType?): Boolean =
    providerType != null && !providerType.mediaServer

/**
 * Resolves the effective ordering for a VOD category based on its provider type, user's [vodSort]
 * setting, and [randomisePlaylistCatalogues] toggle:
 * - **Stremio** catalogues ALWAYS keep [VodEffectiveOrder.PLAYLIST] (preserves Latest, Trending,
 *   Netflix, Disney+, and other intentionally ranked Stremio results).
 * - **Media servers** (Plex, Jellyfin, Emby, SMB) respect [vodSort] and are never randomised.
 * - **IPTV playlists** (Xtream, M3U, Stalker, Dispatcharr):
 *   - When [randomisePlaylistCatalogues] is enabled, uses [VodEffectiveOrder.RANDOM].
 *   - When [randomisePlaylistCatalogues] is disabled, respects [vodSort] ([VodEffectiveOrder.ADDED],
 *     [VodEffectiveOrder.PLAYLIST], or [VodEffectiveOrder.AZ]).
 */
fun resolveEffectiveVodOrder(
    providerType: ProviderType?,
    vodSort: VodSort,
    randomisePlaylistCatalogues: Boolean,
): VodEffectiveOrder {
    if (providerType == ProviderType.STREMIO) return VodEffectiveOrder.PLAYLIST
    if (!isPlaylistCatalogueProvider(providerType)) {
        return when (vodSort) {
            VodSort.PLAYLIST -> VodEffectiveOrder.PLAYLIST
            VodSort.AZ -> VodEffectiveOrder.AZ
            VodSort.ADDED -> VodEffectiveOrder.ADDED
        }
    }
    return when {
        randomisePlaylistCatalogues -> VodEffectiveOrder.RANDOM
        vodSort == VodSort.ADDED -> VodEffectiveOrder.ADDED
        vodSort == VodSort.PLAYLIST -> VodEffectiveOrder.PLAYLIST
        else -> VodEffectiveOrder.AZ
    }
}

/**
 * Applies an explicit manual VOD sort selection, turning off playlist catalogue randomisation so
 * the Settings UI and effective catalogue ordering remain strictly consistent for all [VodSort] modes.
 */
fun applyManualVodSort(settings: AppSettings, sort: VodSort): AppSettings =
    settings.copy(
        vodSort = sort,
        randomisePlaylistCatalogues = false,
    )

/**
 * Applies a change to the "Randomise playlist catalogues" toggle:
 * - Turning off reverts IPTV playlist catalogues to alphabetical ([VodSort.AZ]).
 * - Turning on immediately activates session-seeded randomisation for IPTV playlist catalogues.
 */
fun applyRandomisePlaylistCatalogues(settings: AppSettings, enabled: Boolean): AppSettings =
    settings.copy(
        randomisePlaylistCatalogues = enabled,
        vodSort = if (!enabled) VodSort.AZ else settings.vodSort,
    )
