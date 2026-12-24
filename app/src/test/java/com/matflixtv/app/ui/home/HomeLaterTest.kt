package com.matflixtv.app.ui.home

import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.ui.vod.VodItem
import com.matflixtv.app.ui.vod.oncePerTitle
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class HomeLaterTest {
    private val min = 60_000L
    private fun ch(id: Long) = ChannelEntity(id = id, providerId = 1, categoryId = null, remoteId = "$id", name = "c$id", logo = null, number = null, tvgId = null, streamUrl = "")
    private fun p(title: String, from: Long, length: Long = 30) = GuideProgramme(title, null, null, from * min, (from + length) * min)

    @Test fun oneProgrammePerChannelSoonestFirstWithoutShortOnes() {
        val progs = mapOf(1L to listOf(p("on", 0), p("trailer", 30, 5), p("later", 35), p("last", 65)), 2L to listOf(p("first", 20)), 3L to listOf(p("too late", 61)))
        assertEquals(listOf("first", "later"), startingIn(progs, listOf(ch(1), ch(2), ch(3), ch(1)), 10 * min, 60 * min).map { it.p.title })
    }

    @Test fun eveningIsTheTvsOwn() {
        val z = ZoneId.of("Europe/London")
        fun at(h: Int, d: Int = 10) = ZonedDateTime.of(2026, 6, d, h, 0, 0, 0, z).toInstant().toEpochMilli()
        assertEquals(at(19) to at(0, 11), evening(at(9), z))
    }

    @Test fun oneFilmOnceInContinueWatching() {
        fun v(id: Long, name: String, year: Int? = null) = VodItem(id, Kind.MOVIE, "$id", name, null, year, null, null, null, id)
        assertEquals(listOf(1L, 4L, 5L), oncePerTitle(listOf(v(1, "EN - GoodFellas (1990)"), v(2, "Goodfellas", 1990), v(3, "GoodFellas"), v(4, "Dune (1984)"), v(5, "Dune (2021)"), v(6, "4K: Dune", 2021))).map { it.id })
    }
}
