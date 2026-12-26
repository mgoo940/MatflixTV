package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CatchUpLinkerTest {
    private lateinit var db: AppDatabase
    private lateinit var linker: CatchUpLinker

    @Before fun setUp() {
        db = inMemoryDb()
        linker = CatchUpLinker(db, now = { 1_700_000_000_000L })
    }

    @After fun tearDown() {
        db.close()
    }

    private fun cand(
        id: Long,
        name: String,
        providerId: Long = 1L,
        tvgId: String? = null,
        categoryName: String? = "UK | ENTERTAINMENT",
        categoryCountry: String? = "UK",
        archiveDays: Int? = null,
        streamUrl: String = "http://s/$id",
        hidden: Boolean = false,
        epgXmltvId: String? = null,
        recentProgrammeTitles: Set<String> = emptySet(),
    ) = CatchUpMatcher.Candidate(
        id = id,
        providerId = providerId,
        name = name,
        tvgId = tvgId,
        categoryName = categoryName,
        categoryCountry = categoryCountry,
        archiveDays = archiveDays,
        streamUrl = streamUrl,
        hidden = hidden,
        epgXmltvId = epgXmltvId,
        recentProgrammeTitles = recentProgrammeTitles,
    )

    @Test
    fun prioritisesUkSkyTvDonorAndSupportsOtherCategoriesWithinSamePlaylist() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                cand(1, "UK: Sky Atlantic FHD", categoryName = "UK | RAW", archiveDays = null, tvgId = "skyatlantic.uk"),
                cand(2, "UK: Sky Atlantic HD", categoryName = "UK | ENTERTAINMENT", archiveDays = 7, tvgId = "skyatlantic.uk"),
                cand(3, "UK: Sky Atlantic FHD", categoryName = "UK | SKY TV", archiveDays = 7, tvgId = "skyatlantic.uk"),
                cand(4, "UK: ITV1 FHD", categoryName = "UK | RAW", archiveDays = null, tvgId = "itv1.uk"),
                cand(5, "UK: ITV1 HD", categoryName = "UK | GENERAL", archiveDays = 5, tvgId = "itv1.uk"),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertEquals(3L, byChannel[1L]?.donorChannelId)
        assertEquals(7, byChannel[1L]?.donorArchiveDays)
        assertEquals(5L, byChannel[4L]?.donorChannelId)
        assertEquals(5, byChannel[4L]?.donorArchiveDays)
        assertNull("Channels with native catch-up must not be re-linked", byChannel[2L])
    }

    @Test
    fun rejectsTimeshiftRegionNumberCountryScheduleAndCrossProviderMismatches() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                // +1 mismatch
                cand(10, "UK: Channel 4 HD", archiveDays = null),
                cand(11, "UK: Channel 4 +1 HD", categoryName = "UK | SKY TV", archiveDays = 7),
                // Regional mismatch
                cand(20, "UK: BBC One Scotland HD", archiveDays = null),
                cand(21, "UK: BBC One London HD", categoryName = "UK | SKY TV", archiveDays = 7),
                cand(22, "UK: BBC One HD", categoryName = "UK | SKY TV", archiveDays = 7),
                // Number mismatch
                cand(30, "UK: BBC Two HD", archiveDays = null),
                // Country mismatch
                cand(40, "US: Discovery Channel HD", categoryCountry = "US", archiveDays = null),
                cand(41, "UK: Discovery Channel HD", categoryCountry = "UK", categoryName = "UK | SKY TV", archiveDays = 7),
                // Conflicting EPG schedule
                cand(
                    50,
                    "UK: Comedy Central HD",
                    archiveDays = null,
                    epgXmltvId = "cc.uk",
                    recentProgrammeTitles = setOf("friends", "seinfeld"),
                ),
                cand(
                    51,
                    "UK: Comedy Central HD",
                    categoryName = "UK | SKY TV",
                    archiveDays = 7,
                    epgXmltvId = "cc.extra.uk",
                    recentProgrammeTitles = setOf("south park", "futurama"),
                ),
                // Cross-provider isolation
                cand(60, "UK: Dave HD", providerId = 1L, archiveDays = null),
                cand(61, "UK: Dave HD", providerId = 2L, categoryName = "UK | SKY TV", archiveDays = 7),
            ),
        )
        assertTrue("All mismatched candidates must be rejected, got: $decisions", decisions.isEmpty())
    }

    @Test
    fun relinkAndResolveDonorRespectAutoLinkSettingAndNativeCatchUpPriority() = runTest {
        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "raw", name = "UK | RAW", country = "UK"),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = "UK"),
            ),
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("raw").id,
                    remoteId = "ch_no_cu",
                    name = "UK: Sky Sports Main Event FHD",
                    logo = null,
                    number = 1,
                    tvgId = "skysportsme.uk",
                    streamUrl = "http://live/raw",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "ch_donor",
                    name = "UK: Sky Sports Main Event HD",
                    logo = null,
                    number = 2,
                    tvgId = "skysportsme.uk",
                    streamUrl = "http://live/donor",
                    archiveDays = 7,
                ),
            ),
        )
        val channels = db.channelDao().byProvider(providerId).associateBy { it.remoteId }
        val target = channels.getValue("ch_no_cu")
        val donor = channels.getValue("ch_donor")

        val linked = linker.relink(providerId)
        assertEquals(1, linked)

        // Enabled -> resolves donor channel
        assertEquals(donor.id, linker.resolveDonor(target, autoLinkEnabled = true)?.id)
        // Disabled -> returns null for channel without native catch-up
        assertNull(linker.resolveDonor(target, autoLinkEnabled = false))
        // Native catch-up channel always resolves itself regardless of toggle
        assertEquals(donor.id, linker.resolveDonor(donor, autoLinkEnabled = false)?.id)

        // Second relink with unchanged playlist/EPG inputs reuses existing links without rebuilding
        assertEquals(1, linker.relink(providerId))
        assertEquals(1, linker.relink(providerId, force = true))
    }

    @Test
    fun relinkUsesProgrammeWindowToRejectConflictingEpgSchedules() = runTest {
        val nowMs = 1_700_000_000_000L
        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "raw", name = "UK | RAW", country = "UK"),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = "UK"),
            ),
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("raw").id,
                    remoteId = "ch_a",
                    name = "UK: Comedy Central FHD",
                    logo = null,
                    number = 10,
                    tvgId = null,
                    streamUrl = "http://live/a",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "ch_b",
                    name = "UK: Comedy Central HD",
                    logo = null,
                    number = 11,
                    tvgId = null,
                    streamUrl = "http://live/b",
                    archiveDays = 7,
                ),
            ),
        )
        val channels = db.channelDao().byProvider(providerId).associateBy { it.remoteId }
        val target = channels.getValue("ch_a")
        val donor = channels.getValue("ch_b")

        val sourceId = db.epgDao().insertSource(
            com.matflixtv.app.data.db.EpgSourceEntity(
                providerId = providerId,
                url = "http://epg/uk.xml",
                priority = 0,
            ),
        )
        db.epgDao().upsertLinks(
            listOf(
                com.matflixtv.app.data.db.EpgLinkEntity(target.id, sourceId, "cc.main.uk", manual = false),
                com.matflixtv.app.data.db.EpgLinkEntity(donor.id, sourceId, "cc.extra.uk", manual = false),
            ),
        )
        db.programmeDao().insertAll(
            listOf(
                com.matflixtv.app.data.db.ProgrammeEntity(
                    sourceId = sourceId,
                    epgChannelKey = com.matflixtv.app.data.db.ProgrammeEntity.key(sourceId, "cc.main.uk"),
                    start = nowMs - 3_600_000L,
                    stop = nowMs + 3_600_000L,
                    title = "Friends",
                    desc = null,
                    episodeNum = null,
                    icon = null,
                ),
                com.matflixtv.app.data.db.ProgrammeEntity(
                    sourceId = sourceId,
                    epgChannelKey = com.matflixtv.app.data.db.ProgrammeEntity.key(sourceId, "cc.extra.uk"),
                    start = nowMs - 3_600_000L,
                    stop = nowMs + 3_600_000L,
                    title = "South Park",
                    desc = null,
                    episodeNum = null,
                    icon = null,
                ),
            ),
        )

        val linked = linker.relink(providerId)
        assertEquals(0, linked)
        assertNull(linker.resolveDonor(target, autoLinkEnabled = true))
    }

    @Test
    fun relinkSkipsWorkWhenPlaylistHasNoCatchUpDonors() = runTest {
        val providerId = db.insertTestProvider("No Archive")
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = null,
                    remoteId = "ch1",
                    name = "UK: BBC One HD",
                    logo = null,
                    number = 1,
                    tvgId = null,
                    streamUrl = "http://live/1",
                    archiveDays = null,
                ),
            ),
        )
        assertEquals(0, linker.relink(providerId))
    }
}
