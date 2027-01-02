package com.matflixtv.app.data.repo

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import com.matflixtv.app.data.catalogue.cleaned
import com.matflixtv.app.data.catalogue.parseStripList
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.Kind

/** A playlist other than the active one with its visible, non-empty categories of one kind: a section of the rails. */
data class OtherPlaylist(val provider: ProviderEntity, val categories: List<Pair<CategoryEntity, Int>>)

/**
 * The other playlists for the category rails, in name order. A playlist switched off ("Use this playlist") or with [kind] switched off (0.5.1 per-playlist
 * switches) or with nothing to show is left out; hidden categories stay hidden.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun otherPlaylists(db: AppDatabase, activeId: Flow<Long?>, kind: Flow<Kind>, order: Flow<String> = kotlinx.coroutines.flow.flowOf("")): Flow<List<OtherPlaylist>> =
    combine(
        activeId, kind,
        // Only what the sections show: the provider row also changes on every sync (lastSync).
        db.providerDao().observeAll().distinctUntilChanged { a, b -> a.map(::sectionKey) == b.map(::sectionKey) }, order,
    ) { active, k, providers, o -> k to providers.inPlaylistOrder(o).filter { it.id != active && it.enabled && it.loads(k) } }
        .flatMapLatest { (k, list) ->
            if (list.isEmpty()) flowOf(emptyList())
            else combine(list.map { p -> section(db, p, k) }) { s -> s.filter { it.categories.isNotEmpty() } }
        }

private fun sectionKey(p: ProviderEntity) = listOf(p.id, p.name, p.type, p.contentOff, p.categoryStrip, p.enabled)

private fun section(db: AppDatabase, p: ProviderEntity, k: Kind): Flow<OtherPlaylist> {
    val isStremio = p.type == ProviderType.STREMIO
    val counts = when (k) {
        Kind.LIVE -> db.channelDao().observeCounts(p.id)
        Kind.MOVIE -> if (isStremio) db.movieDao().observeMembershipCounts(p.id) else db.movieDao().observeCounts(p.id)
        Kind.SERIES -> if (isStremio) db.seriesDao().observeMembershipCounts(p.id) else db.seriesDao().observeCounts(p.id)
    }
    val strip = parseStripList(p.categoryStrip)
    return combine(db.categoryDao().observeVisible(p.id, k), counts.map { n -> n.associate { it.categoryId to it.n } }) { cats, n ->
        OtherPlaylist(p, cats.map { it.cleaned(strip) to (n[it.id] ?: 0) }.filter { it.second > 0 })
    }
}

/** #176: [order] (Settings › Playlists › Move up/down: ids, comma-separated) first; the rest keep their order (by name). */
fun List<ProviderEntity>.inPlaylistOrder(order: String): List<ProviderEntity> {
    if (order.isEmpty()) return this
    val ids = order.split(',').mapNotNull { it.toLongOrNull() }
    return sortedBy { p -> ids.indexOf(p.id).let { if (it < 0) Int.MAX_VALUE else it } }
}
