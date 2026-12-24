package com.matflixtv.app.data.catalogue

import com.matflixtv.app.data.db.PopularRow
import com.matflixtv.app.data.logos.logoFolderOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PopularChannelsTest {
    private val table = parsePopular(File("src/main/assets/popular_channels.txt").readText())
    private var id = 0L
    private fun rows(vararg names: Pair<String, String?>) = names.map { PopularRow(++id, it.first, it.second) }

    @Test fun tableIsSound() {
        table.groupBy { it.country }.forEach { (country, cs) ->
            assertTrue(country, logoFolderOf(country) != null)
            val keys = cs.flatMap { it.keys }
            assertEquals("$country: ${keys.groupBy { it }.filter { it.value.size > 1 }.keys}", keys.size, keys.toSet().size) // no channel twice
        }
        assertTrue(table.all { it.keys.isNotEmpty() && (it.logo == null || Regex("countries/[a-z-]+/.+\\.png").matches(it.logo!!)) })
        assertTrue(listOf("GB", "US", "IE", "CA", "AU", "FR", "ES", "PL", "NL", "DE", "IT", "PT", "TR", "RO", "GR", "SE", "AL").all { c -> table.any { it.country == c } })
    }

    @Test fun oneGoodCopyOfEach() {
        val r = rows("UK: BBC ONE FHD" to "GB", "UK: BBC One 4K" to "GB", "UK: BBC ONE LONDON HD" to "GB", "UK: BBC One SD" to "GB", "##### BBC One #####" to "GB")
        val picks = findPopular(r, table, "GB").single().picks
        assertEquals(listOf("BBC One"), picks.map { it.name })
        assertEquals(1L, picks.single().channelId) // the first HD one
        val only4k = rows("UK: Sky Sports F1 UHD" to "GB")
        assertEquals(only4k[0].id, findPopular(only4k, table, "GB").single().picks.single().channelId)
    }

    @Test fun plusOneIsNotTheChannel() = assertTrue(findPopular(rows("UK: Channel 4 +1" to "GB"), table, "GB").isEmpty())

    @Test fun byCountryTheTvsFirst() {
        val r = rows("DE: ZDF HD" to "DE", "DE: RTL" to "DE", "Das Erste" to "DE", "UK: ITV 1" to "GB", "PK: Some Channel" to "PK")
        assertEquals(listOf("DE", "GB"), findPopular(r, table, null).map { it.country })
        assertEquals(listOf("GB", "DE"), findPopular(r, table, "GB").map { it.country })
        assertEquals(listOf("Das Erste", "ZDF", "RTL"), findPopular(r, table, "GB").last().picks.map { it.name }) // the table's order
    }

    /** The channel's own prefix counts before its category's country; another country's channel of the same name isn't taken. */
    @Test fun countryOfAChannel() {
        assertEquals("IE", findPopular(rows("IE: TG4" to "GB"), table, "GB").single().country)
        assertTrue(findPopular(rows("BBC One" to "FR"), table, "GB").isEmpty())
    }

    @Test fun noCountryAtAll() {
        assertEquals("GB", findPopular(rows("BBC One" to null), table, "GB").single().country)
        assertEquals("GB", findPopular(rows("BBC One" to "lang:English"), table, "US").single().country) // only the UK has one
        assertTrue(findPopular(rows("5" to null), table, "DE").isEmpty()) // too short to tell
        assertTrue(findPopular(rows("MTV" to null), table, "ZZ").isEmpty()) // every country has one
    }

    @Test fun ukSkyTvHdPreferredOverOtherCategoriesAndNon4kInUkSkyTv() {
        val candidates = listOf(
            PopularRow(10L, "UK: BBC One FHD", "GB", "UK | Entertainment"),
            PopularRow(11L, "UK: BBC One", "GB", "UK | SKY TV"),
            PopularRow(12L, "UK: BBC One HD", "GB", "UK | SKY TV"),
            PopularRow(13L, "UK: BBC One 4K", "GB", "UK | SKY TV"),
        )
        val pick = findPopular(candidates, table, "GB").single().picks.single { it.name == "BBC One" }
        assertEquals(12L, pick.channelId)
    }

    @Test fun ukSkyTvNon4kPreferredOverOtherCategoryHdWhile4kStaysLowestPriority() {
        // Non-4K copy inside UK | SKY TV beats an HD copy from another category.
        val non4kSky = listOf(
            PopularRow(20L, "UK: ITV 1 FHD", "GB", "UK | General"),
            PopularRow(21L, "UK: ITV 1", "GB", "UK | SKY TV"),
        )
        val non4kPick = findPopular(non4kSky, table, "GB").single().picks.single { it.name == "ITV1" }
        assertEquals(21L, non4kPick.channelId)

        // A 4K-only copy in UK | SKY TV must NOT beat a standard HD/non-4K copy in another eligible category.
        val only4kInSky = listOf(
            PopularRow(30L, "UK: BBC Two 4K", "GB", "UK | SKY TV"),
            PopularRow(31L, "UK: BBC Two HD", "GB", "UK | General"),
        )
        val fallbackPick = findPopular(only4kInSky, table, "GB").single().picks.single { it.name == "BBC Two" }
        assertEquals(31L, fallbackPick.channelId)
    }

    @Test fun ukSkyTvDynamicNameVariationsNeverMatchUnrelatedCategoriesAndFallBackCleanly() {
        // Category name variations match dynamically without hardcoded IDs; UK | Sky Sports is NOT UK | SKY TV.
        val variations = listOf(
            PopularRow(40L, "UK: Sky Sports Main Event HD", "GB", "UK | Sky Sports"),
            PopularRow(41L, "UK: Sky Sports Main Event HD", "GB", "UK - Sky TV"),
            PopularRow(42L, "UK: Random Unlisted Channel HD", "GB", "UK | SKY TV"),
        )
        val picks = findPopular(variations, table, "GB").single().picks
        assertEquals(listOf("Sky Sports Main Event"), picks.map { it.name })
        assertEquals(41L, picks.single().channelId)

        // When UK | SKY TV is absent, falls back to the best matching copy from another eligible category.
        val noSkyCategory = listOf(
            PopularRow(50L, "UK: Channel 4", "GB", "UK | General"),
            PopularRow(51L, "UK: Channel 4 FHD", "GB", "UK | Entertainment"),
        )
        val fallback = findPopular(noSkyCategory, table, "GB").single().picks.single { it.name == "Channel 4" }
        assertEquals(51L, fallback.channelId)
    }
}

