package com.matflixtv.app.data.repo

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import com.matflixtv.app.data.catalogue.cleaned
import com.matflixtv.app.data.catalogue.parseStripList
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.CustomGroupEntity
import com.matflixtv.app.data.db.GroupPlacement
import com.matflixtv.app.data.model.Kind

/** One entry of the live guide's category rail (spec §4.3). */
sealed interface RailEntry {
    val key: String
    val title: String
    /** String resource for a fixed, app-defined title (0 = [title] is data: a category or group name). */
    @get:androidx.annotation.StringRes val titleRes: Int get() = 0

    data object Favourites : RailEntry { override val key = "fav"; override val title = "★ Favourites"; override val titleRes = com.matflixtv.app.R.string.live_rail_favourites }
    data object Recent : RailEntry { override val key = "recent"; override val title = "Recently watched"; override val titleRes = com.matflixtv.app.R.string.live_rail_recent }
    /** Every channel with catch-up (#75), whatever its category. */
    data object CatchUp : RailEntry { override val key = "catchup"; override val title = "Catch-up"; override val titleRes = com.matflixtv.app.R.string.live_menu_catchup }
    data class Custom(val group: CustomGroupEntity) : RailEntry {
        override val key get() = "g${group.id}"
        override val title get() = group.name
    }
    /** #124: every playlist category of one [genre] together; or the automatic guide's own [channelIds], in order. */
    data class Genres(val genre: Genre, val categoryIds: List<Long>, val channelIds: List<Long>? = null) : RailEntry {
        override val key get() = "genre:${genre.name}"
        override val title get() = genre.name
        override val titleRes get() = genre.titleRes
    }
    data class Provider(
        val category: CategoryEntity,
        val originalName: String = category.name,
    ) : RailEntry {
        override val key get() = "c${category.id}"
        override val title get() = category.name.ifEmpty { "Uncategorised" }
        override val titleRes get() = if (category.name.isEmpty()) com.matflixtv.app.R.string.live_uncategorised else 0
    }
}

data class RailItem(val entry: RailEntry, val count: Int)

class RailRepository(
    private val db: AppDatabase,
    /** #190 Favourites per playlist. */
    private val ownFavourites: Flow<Boolean> = kotlinx.coroutines.flow.flowOf(false),
    /** Channels › Automatically link catch-up sources. */
    private val autoLinkCatchUp: Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true),
) {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun favourites(providerId: Long) = ownFavourites.flatMapLatest { db.channelDao().observeFavourites(providerId, it) }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun catchUpCount(providerId: Long) = autoLinkCatchUp.distinctUntilChanged().flatMapLatest { linked ->
        if (linked) db.channelDao().observeCatchUpCountWithLinked(providerId) else db.channelDao().observeCatchUpCount(providerId)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun catchUpChannels(providerId: Long) = autoLinkCatchUp.distinctUntilChanged().flatMapLatest { linked ->
        if (linked) db.channelDao().observeCatchUpWithLinked(providerId) else db.channelDao().observeCatchUp(providerId)
    }
    /**
     * Top user categories, Favourites, Recently watched, Catch-up, normal user categories, visible provider categories, bottom
     * user categories (each set in sortOrder, then name); empty entries are left out.
     */
    fun rail(providerId: Long, globalGroups: Boolean = false): Flow<List<RailItem>> = combine(
        db.providerDao().observe(providerId).map { parseStripList(it?.categoryStrip.orEmpty()) }.distinctUntilChanged(),
        railRaw(providerId, globalGroups),
    ) { strip, items ->
        items.map { i ->
            (i.entry as? RailEntry.Provider)?.let {
                RailItem(RailEntry.Provider(it.category.cleaned(strip), originalName = it.category.name), i.count)
            } ?: i
        }
    }

    private fun railRaw(providerId: Long, globalGroups: Boolean): Flow<List<RailItem>> = combine(
        combine(favourites(providerId), db.recentDao().observe(providerId), catchUpCount(providerId).distinctUntilChanged(), ::Triple),
        if (globalGroups) db.customGroupDao().observeGlobal(providerId) else db.customGroupDao().observe(providerId),
        if (globalGroups) db.customGroupDao().observeCountsAll() else db.customGroupDao().observeCounts(providerId),
        db.categoryDao().observeVisible(providerId, Kind.LIVE),
        db.channelDao().observeCounts(providerId),
    ) { (favs, recents, catchUp), groups, groupCounts, cats, catCounts ->
        val gn = groupCounts.associate { it.groupId to it.n }
        val cn = catCounts.associate { it.categoryId to it.n }
        buildList {
            fun groupsAt(p: GroupPlacement) = groups.filter { it.placement == p }.forEach { add(RailItem(RailEntry.Custom(it), gn[it.id] ?: 0)) }
            groupsAt(GroupPlacement.TOP)
            add(RailItem(RailEntry.Favourites, favs.size))
            add(RailItem(RailEntry.Recent, recents.size))
            add(RailItem(RailEntry.CatchUp, catchUp))
            groupsAt(GroupPlacement.NORMAL)
            cats.forEach { add(RailItem(RailEntry.Provider(it), cn[it.id] ?: 0)) }
            groupsAt(GroupPlacement.BOTTOM)
        }.filter { it.count > 0 }
    }

    private fun inOrder(ids: List<Long>): Flow<List<ChannelEntity>> {
        if (ids.isEmpty()) return kotlinx.coroutines.flow.flowOf(emptyList())
        val at = ids.withIndex().associate { (i, id) -> id to i }
        return combine(ids.chunked(com.matflixtv.app.data.db.SQL_CHUNK).map { db.channelDao().observeShown(it) }) { it.toList().flatten().sortedBy { c -> at[c.id] } }
    }

    /** The automatic guide's categories ([autoGenres]); worked out off the main thread, again only when a channel's details change. */
    fun autoGuide(providerId: Long, country: String): Flow<List<RailItem>> = db.channelDao().observeAutoRows(providerId).distinctUntilChanged()
        .conflate().map { autoGenres(it, country, com.matflixtv.app.data.catalogue.tvCountry()) }.flowOn(kotlinx.coroutines.Dispatchers.Default)

    fun channels(providerId: Long, entry: RailEntry): Flow<List<ChannelEntity>> = when (entry) {
        RailEntry.Favourites -> favourites(providerId)
        RailEntry.Recent -> db.recentDao().observe(providerId)
        RailEntry.CatchUp -> catchUpChannels(providerId)
        is RailEntry.Custom -> db.customGroupDao().observeChannels(entry.group.id)
        is RailEntry.Provider -> db.channelDao().observeByCategory(entry.category.id)
        is RailEntry.Genres -> if (entry.channelIds != null) inOrder(entry.channelIds)
            else if (entry.categoryIds.isEmpty()) kotlinx.coroutines.flow.flowOf(emptyList())
            else combine(entry.categoryIds.map { db.channelDao().observeByCategory(it) }) { it.toList().flatten() }
    }
}

/** #136: the playlist's categories in A–Z order; your categories, Favourites, Recents and Catch-up keep their places. */
fun providerCategoriesAz(items: List<RailItem>): List<RailItem> {
    val az = items.filter { it.entry is RailEntry.Provider }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { (it.entry as RailEntry.Provider).category.name }).iterator()
    return items.map { if (it.entry is RailEntry.Provider) az.next() else it }
}
