package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.ChannelEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelMergeQualityTest {
    private fun ch(id: Long, name: String) = ChannelEntity(id = id, providerId = 1, categoryId = null, remoteId = "$id", name = name, logo = null,
        number = null, tvgId = null, streamUrl = "http://x/$id")

    // #147: HEVC 1080p ~5000, H264 1080p ~11000, H264 720p ~4500: the 1080p with the higher bitrate, not the 720p.
    @Test fun measuredHeightThenBitrate() {
        val all = listOf(ch(3, "Sport"), ch(1, "Sport"), ch(2, "Sport"))
        val q = mapOf(1L to Quality(1080, 5_000_000), 2L to Quality(1080, 11_000_000), 3L to Quality(720, 4_500_000))
        assertEquals(2L, bestByQuality(all, q).id)
    }

    @Test fun unknownFallsBackToNameTags() = assertEquals(2L, bestByQuality(listOf(ch(1, "UK HD"), ch(2, "UK FHD")), emptyMap()).id)

    @Test fun tieKeepsHead() = assertEquals(1L, bestByQuality(listOf(ch(1, "A"), ch(2, "B")), emptyMap()).id)

    // A measured 720p beats an untagged name, but loses to a name tagged FHD that couldn't be probed.
    @Test fun measuredAndTaggedMix() = assertEquals(2L, bestByQuality(listOf(ch(1, "A"), ch(2, "A FHD")), mapOf(1L to Quality(720, 3_000_000))).id)

    // Beta, 20 Dec: an untagged source (really 1080p) gets played once after the measured 720p, instead of never.
    @Test fun unmeasuredUntaggedIsTriedOnce() {
        val all = listOf(ch(1, "BBC One 720p"), ch(2, "BBC One"))
        assertEquals(1L, bestByQuality(all, emptyMap()).id)
        assertEquals(2L, bestByQuality(all, mapOf(1L to Quality(720, 0))).id)
        assertEquals(2L, bestByQuality(all, mapOf(1L to Quality(720, 0), 2L to Quality(1080, 0))).id)
        assertEquals(1L, bestByQuality(all, mapOf(1L to Quality(720, 0), 2L to Quality(576, 0))).id)
    }

    // A name that says worse (SD under a measured 720p) isn't tried.
    @Test fun unmeasuredWorseTagIsSkipped() = assertEquals(1L, bestByQuality(listOf(ch(1, "A"), ch(2, "A SD")), mapOf(1L to Quality(720, 0))).id)

    // #258 (Matt): at the same height 1080p50 wins over 1080p25, even with less bitrate; a taller picture still comes first.
    @Test fun frameRateAfterHeight() {
        val all = listOf(ch(1, "Sport"), ch(2, "Sport"), ch(3, "Sport"))
        assertEquals(2L, bestByQuality(all, mapOf(1L to Quality(1080, 11_000_000, 25), 2L to Quality(1080, 5_000_000, 50), 3L to Quality(720, 0, 60))).id)
        assertEquals(1L, bestByQuality(all, mapOf(1L to Quality(2160, 0, 25), 2L to Quality(1080, 0, 50), 3L to Quality(720, 0, 60))).id)
    }

    // Before anything is measured, a name saying 50fps / ⁶⁰ᶠᵖˢ counts.
    @Test fun frameRateTagCounts() {
        assertEquals(2L, bestByQuality(listOf(ch(1, "Sky Sports FHD"), ch(2, "Sky Sports FHD 50fps")), emptyMap()).id)
        assertEquals(2L, bestByQuality(listOf(ch(1, "Sky Sports FHD"), ch(2, "Sky Sports FHD ⁶⁰ᶠᵖˢ")), emptyMap()).id)
    }

    // The rate is learned with its height: a later lower rate at that height, or one at a lower height, changes nothing.
    @Test fun learnKeepsTheFrameRate() {
        val url = "http://x/learn"
        ChannelMerge.learn(url, 1080, 0); ChannelMerge.learn(url, 1080, 50); ChannelMerge.learn(url, 1080, 25); ChannelMerge.learn(url, 720, 60)
        assertEquals(Quality(1080, 0, 50), ChannelMerge.measured[url])
        ChannelMerge.learn(url, 2160, 25)
        assertEquals(Quality(2160, 0, 25), ChannelMerge.measured[url])
        ChannelMerge.measured.remove(url)
    }
}
