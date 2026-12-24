package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.model.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

class CategoriesAzTest {
    private fun cat(name: String) = RailItem(RailEntry.Provider(CategoryEntity(providerId = 1, kind = Kind.LIVE, remoteId = name, name = name)), 1)

    @Test fun sortsOnlyPlaylistCategoriesAndKeepsTheOthersInPlace() {
        val items = listOf(RailItem(RailEntry.Favourites, 2), RailItem(RailEntry.Recent, 1), cat("UK Sports"), cat("bbc"), cat("Albania"))
        val out = providerCategoriesAz(items).map { (it.entry as? RailEntry.Provider)?.category?.name ?: it.entry.key }
        assertEquals(listOf("fav", "recent", "Albania", "bbc", "UK Sports"), out)
    }
}
