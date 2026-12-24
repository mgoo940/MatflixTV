package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistOrderTest {
    private fun p(id: Long, name: String) = ProviderEntity(id = id, name = name, type = ProviderType.M3U, url = "", username = null, password = null, userAgent = null, streamFormat = com.matflixtv.app.data.model.StreamFormat.TS, epgOverrideUrls = emptyList(), lastSync = null)

    @Test fun userOrderFirstThenByName() { // #176
        val byName = listOf(p(1, "A"), p(2, "B"), p(3, "C"), p(4, "D"))
        assertEquals(listOf(3L, 1L, 2L, 4L), byName.inPlaylistOrder("3,1").map { it.id })
        assertEquals(listOf(1L, 2L, 3L, 4L), byName.inPlaylistOrder("").map { it.id })
        assertEquals(listOf(2L, 1L, 3L, 4L), byName.inPlaylistOrder("9,2").map { it.id }) // a deleted playlist's id is ignored
    }
}
