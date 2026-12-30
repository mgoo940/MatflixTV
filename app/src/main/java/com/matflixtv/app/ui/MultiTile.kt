package com.matflixtv.app.ui

import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.source.STREMIO_PLAY
import com.matflixtv.app.ui.vod.VodItem

/**
 * A single tile inside Multi-Watch: either a Live TV channel or a VOD item (Movie or Series Episode).
 * Each tile has a stable [tileKey] so its [com.matflixtv.app.player.PlayerManager] survives layout changes
 * and is released cleanly when removed.
 */
sealed interface MultiTile {
    val tileKey: String

    data class Live(val channel: ChannelEntity) : MultiTile {
        override val tileKey: String get() = "live:${channel.id}"
    }

    data class Vod(
        val item: VodItem,
        val episode: Episode? = null,
        val streamUrl: String,
        val displayTitle: String,
        val subtitle: String? = null,
        val sourceProviderId: Long? = null,
        val sourceItem: VodItem? = null,
        val startMs: Long = 0L,
    ) : MultiTile {
        override val tileKey: String get() = "vod:${item.kind.name}:${item.id}:${episode?.remoteId.orEmpty()}"
        val isStremio: Boolean get() = streamUrl.startsWith(STREMIO_PLAY)
    }
}

/** Adds [tile] to [list] once; a tile beyond [maxTiles] replaces the last tile. */
internal fun withMultiTile(list: List<MultiTile>, tile: MultiTile, maxTiles: Int = MULTI_MAX): List<MultiTile> =
    if (list.any { it.tileKey == tile.tileKey }) list
    else (if (list.size >= maxTiles) list.dropLast(1) else list) + tile
