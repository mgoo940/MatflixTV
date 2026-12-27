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

    @Test fun ukSkyTvWithLeadingNumbersAliasesAndRegionalExceptionsBeatsUkEntertainment() {
        val playlist = listOf(
            // UK Entertainment appears earlier in playlist order with FHD copies
            PopularRow(100L, "BBC One FHD", "GB", "UK Entertainment"),
            PopularRow(101L, "BBC Two FHD", "GB", "UK Entertainment"),
            PopularRow(102L, "ITV 1 FHD", "GB", "UK Entertainment"),
            PopularRow(103L, "Channel 4 FHD", "GB", "UK Entertainment"),
            PopularRow(104L, "Channel 5 FHD", "GB", "UK Entertainment"),
            PopularRow(105L, "U&Dave FHD", "GB", "UK Entertainment"),
            PopularRow(106L, "5USA FHD", "GB", "UK Entertainment"),
            PopularRow(107L, "5 Star FHD", "GB", "UK Entertainment"),
            PopularRow(108L, "ITV 2 FHD", "GB", "UK Entertainment"),
            // UK | SKY TV copies with Sky EPG prefixes, regional descriptions, and numeric aliases
            PopularRow(200L, "101 BBC One HD London", "GB", "UK | SKY TV"),
            PopularRow(201L, "102 BBC Two Network (England & Scotland)", "GB", "UK | SKY TV"),
            PopularRow(202L, "103 ITV 1 London", "GB", "UK | SKY TV"),
            PopularRow(203L, "104 Channel 4 HD", "GB", "UK | SKY TV"),
            PopularRow(204L, "105 5 HD", "GB", "UK | SKY TV"),
            PopularRow(205L, "111 U&Dave HD", "GB", "UK | SKY TV"),
            PopularRow(206L, "141 5USA HD", "GB", "UK | SKY TV"),
            PopularRow(207L, "128 Five Star HD", "GB", "UK | SKY TV"),
            PopularRow(208L, "118 ITV 2 HD", "GB", "UK | SKY TV"),
        )
        val picks = findPopular(playlist, table, "GB").single().picks
        val byName = picks.associateBy { it.name }

        // Exactly one pick per popular channel identity, with actual UK | SKY TV channelId saved
        assertEquals(picks.size, byName.size)
        assertEquals(200L, byName.getValue("BBC One").channelId)
        assertEquals(201L, byName.getValue("BBC Two").channelId)
        assertEquals(202L, byName.getValue("ITV1").channelId)
        assertEquals(203L, byName.getValue("Channel 4").channelId)
        assertEquals(204L, byName.getValue("Channel 5").channelId)
        assertEquals(205L, byName.getValue("Dave").channelId)
        assertEquals(206L, byName.getValue("5USA").channelId)
        assertEquals(207L, byName.getValue("5 Star").channelId)
        assertEquals(208L, byName.getValue("ITV2").channelId)
    }

    @Test fun rejectsPlusOneUnrelatedRegionalVariantsAndCrossNumberConfusion() {
        val candidates = listOf(
            // Timeshift variants must never match primary channels
            PopularRow(300L, "104 Channel 4 +1 HD", "GB", "UK | SKY TV"),
            PopularRow(301L, "203 ITV 1 +1 HD", "GB", "UK | SKY TV"),
            PopularRow(302L, "105 5 +1 HD", "GB", "UK | SKY TV"),
            // Unrelated regional channels must never collapse into national BBC One / ITV1
            PopularRow(303L, "101 BBC One Scotland HD", "GB", "UK | SKY TV"),
            PopularRow(304L, "101 BBC One Wales HD", "GB", "UK | SKY TV"),
            PopularRow(305L, "103 ITV 1 Granada HD", "GB", "UK | SKY TV"),
            // Unrelated international channel with numeric alias must never match UK Channel 5
            PopularRow(306L, "105 5 HD", "FR", "FR | Cinema"),
        )
        assertTrue(findPopular(candidates, table, "GB").isEmpty())

        // Recognised UK | SKY UK variation still wins over UK Entertainment when category country is null
        val skyUkVariation = listOf(
            PopularRow(400L, "Channel 5 FHD", "GB", "UK Entertainment"),
            PopularRow(401L, "105 5 HD", null, "UK | SKY UK"),
        )
        val pick = findPopular(skyUkVariation, table, "GB").single().picks.single { it.name == "Channel 5" }
        assertEquals(401L, pick.channelId)
    }

    @Test fun enforcesExactFiveTierSelectionPriority() {
        // Tier 1 (UK Sky HD/FHD) > Tier 2 (UK Sky non-4K) > Tier 3 (Other HD/FHD) > Tier 4 (Other non-4K) > Tier 5 (4K)
        val allFiveTiers = listOf(
            PopularRow(501L, "BBC One 4K", "GB", "UK | Entertainment"),
            PopularRow(502L, "101 BBC One 4K London", "GB", "UK | SKY TV"),
            PopularRow(503L, "BBC One SD", "GB", "UK | Entertainment"),
            PopularRow(504L, "BBC One FHD", "GB", "UK | Entertainment"),
            PopularRow(505L, "101 BBC One London", "GB", "UK | SKY TV"),
            PopularRow(506L, "101 BBC One HD London", "GB", "UK | SKY TV"),
        )
        assertEquals(506L, findPopular(allFiveTiers, table, "GB").single().picks.single { it.name == "BBC One" }.channelId)
        assertEquals(505L, findPopular(allFiveTiers.filter { it.id != 506L }, table, "GB").single().picks.single { it.name == "BBC One" }.channelId)
        assertEquals(504L, findPopular(allFiveTiers.filter { it.id !in setOf(505L, 506L) }, table, "GB").single().picks.single { it.name == "BBC One" }.channelId)
        assertEquals(503L, findPopular(allFiveTiers.filter { it.id !in setOf(504L, 505L, 506L) }, table, "GB").single().picks.single { it.name == "BBC One" }.channelId)
        assertEquals(502L, findPopular(allFiveTiers.filter { it.id in setOf(501L, 502L) }, table, "GB").single().picks.single { it.name == "BBC One" }.channelId)
        assertEquals(501L, findPopular(allFiveTiers.filter { it.id == 501L }, table, "GB").single().picks.single { it.name == "BBC One" }.channelId)
    }
}


