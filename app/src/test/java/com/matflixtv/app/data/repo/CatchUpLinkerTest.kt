package com.matflixtv.app.data.repo

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CatchUpLinkEntity
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class CatchUpLinkerTest {
    @get:Rule val tmp = TemporaryFolder()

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
        channelNumber: Int? = null,
        categoryId: Long? = null,
        parentalLocked: Boolean = false,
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
        channelNumber = channelNumber,
        categoryId = categoryId,
        parentalLocked = parentalLocked,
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

    @Test
    fun stripsSkyEpgChannelNumberPrefixesWhilePreservingChannelNameNumbers() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                // Recipients in main UK Sky TV category with leading Sky EPG channel numbers
                cand(101, "101 BBC One FHD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(102, "102 BBC Two HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(104, "104 Channel 4 HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(106, "106 Sky Showcase FHD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(401, "401 Sky Sports Main Event HD", categoryName = "UK | SKY UK", archiveDays = null),
                cand(203, "203 ITV1 +1 HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(109, "UK: 101 BBC One FHD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(110, "104: Channel 4 HD", categoryName = "UK | SKY TV", archiveDays = null),

                // Catch-up donors in other categories without Sky number prefixes
                cand(1001, "UK: BBC One HD", categoryName = "UK | CATCH UP", archiveDays = 7),
                cand(1002, "UK: BBC Two FHD", categoryName = "UK | CATCH UP", archiveDays = 7),
                cand(1004, "UK: Channel 4 FHD", categoryName = "UK | ENTERTAINMENT", archiveDays = 7),
                cand(1006, "UK: Sky Showcase HD", categoryName = "UK | ENTERTAINMENT", archiveDays = 5),
                cand(1401, "UK: Sky Sports Main Event FHD", categoryName = "UK | SKY SPORTS", archiveDays = 3),
                cand(1203, "UK: ITV1 +1 FHD", categoryName = "UK | GENERAL", archiveDays = 7),
                cand(1200, "UK: ITV1 FHD", categoryName = "UK | GENERAL", archiveDays = 7),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertEquals(1001L, byChannel[101L]?.donorChannelId)
        assertEquals(1002L, byChannel[102L]?.donorChannelId)
        assertEquals(1004L, byChannel[104L]?.donorChannelId)
        assertEquals(1006L, byChannel[106L]?.donorChannelId)
        assertEquals(1401L, byChannel[401L]?.donorChannelId)
        assertEquals(1203L, byChannel[203L]?.donorChannelId)
        assertEquals(1001L, byChannel[109L]?.donorChannelId)
        assertEquals(1004L, byChannel[110L]?.donorChannelId)
    }

    @Test
    fun preservesNumericBrandNamesAndRejectsChannelNumberAndTimeshiftMismatches() {
        // Verify numeric brand prefixes are never stripped
        assertEquals("4Music HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("4Music HD"))
        assertEquals("5Star HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("5Star HD"))
        assertEquals("5USA", CatchUpMatcher.stripLeadingChannelNumberPrefix("5USA"))
        assertEquals("4Seven", CatchUpMatcher.stripLeadingChannelNumberPrefix("4Seven"))
        assertEquals("5 Star HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("5 Star HD"))
        assertEquals("24/7 Comedy HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("24/7 Comedy HD"))
        assertEquals("2024 Olympics HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("2024 Olympics HD"))

        // Verify genuine prefixes ARE stripped
        assertEquals("BBC One FHD", CatchUpMatcher.stripLeadingChannelNumberPrefix("101 BBC One FHD"))
        assertEquals("Sky Sports Main Event HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("401 Sky Sports Main Event HD"))
        assertEquals("ITV1 +1 HD", CatchUpMatcher.stripLeadingChannelNumberPrefix("203 ITV1 +1 HD"))

        // Verify mismatched numbers / timeshifts / regions remain rejected
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                cand(1, "101 BBC One FHD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(2, "UK: BBC Two HD", categoryName = "UK | CATCH UP", archiveDays = 7),
                cand(3, "104 Channel 4 HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(4, "UK: Channel 5 HD", categoryName = "UK | CATCH UP", archiveDays = 7),
                cand(5, "203 ITV1 +1 HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(6, "UK: ITV1 HD", categoryName = "UK | CATCH UP", archiveDays = 7),
                cand(7, "401 Sky Sports 1 HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(8, "UK: Sky Sports 2 HD", categoryName = "UK | SKY SPORTS", archiveDays = 7),
                cand(9, "101 BBC One Scotland HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(10, "UK: BBC One HD", categoryName = "UK | CATCH UP", archiveDays = 7),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertNull("BBC One must not match BBC Two", byChannel[1L]?.takeIf { it.donorChannelId == 2L })
        assertNull("Channel 4 must not match Channel 5", byChannel[3L])
        assertNull("ITV1 +1 must not match ITV1", byChannel[5L])
        assertNull("Sky Sports 1 must not match Sky Sports 2", byChannel[7L])
        assertNull("BBC One Scotland must not match generic BBC One", byChannel[9L])
    }

    @Test
    fun recognisesUkSkyTvCategoryVariationsWithoutMisclassifyingSpecialtySkyCategories() {
        assertTrue(CatchUpMatcher.isUkSkyTvCategory("UK | SKY TV"))
        assertTrue(CatchUpMatcher.isUkSkyTvCategory("UK | SKY UK"))
        assertTrue(CatchUpMatcher.isUkSkyTvCategory("uk - sky   tv"))
        assertTrue(CatchUpMatcher.isUkSkyTvCategory("UK : Sky UK FHD"))
        assertTrue(CatchUpMatcher.isUkSkyTvCategory("SKY UK"))
        assertTrue(CatchUpMatcher.isUkSkyTvCategory("UK | SKY"))

        assertFalse(CatchUpMatcher.isUkSkyTvCategory("UK | SKY SPORTS"))
        assertFalse(CatchUpMatcher.isUkSkyTvCategory("UK | SKY CINEMA"))
        assertFalse(CatchUpMatcher.isUkSkyTvCategory("UK | SKY MOVIES"))
        assertFalse(CatchUpMatcher.isUkSkyTvCategory("UK | SKY BOX OFFICE"))
        assertFalse(CatchUpMatcher.isUkSkyTvCategory("UK | ENTERTAINMENT"))
        assertFalse(CatchUpMatcher.isUkSkyTvCategory(null))
    }

    @Test
    fun supportsHiddenCategoryDonorsBlocksParentalLockedDonorsAndReportsDiagnostics() = runTest {
        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = "UK"),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "hidden_cu", name = "UK | CATCH UP ARCHIVE", country = "UK", hidden = true),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "locked_cu", name = "UK | ADULT LOCKED", country = "UK", parentalLock = true),
            ),
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_101",
                    name = "101 BBC One FHD",
                    logo = null,
                    number = 101,
                    tvgId = "bbcone.uk",
                    streamUrl = "http://live/sky101",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_106",
                    name = "106 Sky Showcase FHD",
                    logo = null,
                    number = 106,
                    tvgId = "skyshowcase.uk",
                    streamUrl = "http://live/sky106",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_locked_test",
                    name = "108 Private Channel HD",
                    logo = null,
                    number = 108,
                    tvgId = "priv.uk",
                    streamUrl = "http://live/sky108",
                    archiveDays = null,
                ),
                // Donor in a hidden category -> eligible cross-category donor!
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("hidden_cu").id,
                    remoteId = "donor_bbc1",
                    name = "UK: BBC One HD",
                    logo = null,
                    number = 1,
                    tvgId = "bbcone.uk",
                    streamUrl = "http://live/donor_bbc1",
                    archiveDays = 7,
                ),
                // Same-category donor in UK | SKY TV
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "donor_showcase",
                    name = "UK: Sky Showcase HD",
                    logo = null,
                    number = 2,
                    tvgId = "skyshowcase.uk",
                    streamUrl = "http://live/donor_showcase",
                    archiveDays = 5,
                ),
                // Donor inside a parental-locked category -> MUST NOT link to unlocked recipient!
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("locked_cu").id,
                    remoteId = "donor_locked",
                    name = "UK: Private Channel HD",
                    logo = null,
                    number = 3,
                    tvgId = "priv.uk",
                    streamUrl = "http://live/donor_locked",
                    archiveDays = 7,
                ),
            ),
        )
        val channels = db.channelDao().byProvider(providerId).associateBy { it.remoteId }

        val linked = linker.relink(providerId)
        assertEquals(2, linked)
        assertEquals(channels.getValue("donor_bbc1").id, linker.resolveDonor(channels.getValue("sky_101"), autoLinkEnabled = true)?.id)
        assertEquals(channels.getValue("donor_showcase").id, linker.resolveDonor(channels.getValue("sky_106"), autoLinkEnabled = true)?.id)
        assertNull("Parental-locked donor must never link to unlocked recipient", linker.resolveDonor(channels.getValue("sky_locked_test"), autoLinkEnabled = true))

        val diag = linker.diagnosticsSummary(providerId)
        assertEquals(3, diag.nativeChannels)
        assertEquals(2, diag.linkedChannels)
        assertEquals(1, diag.sameCategoryLinks)
        assertEquals(1, diag.crossCategoryLinks)
        assertEquals(2, diag.ukSkyTvLinkedChannels)
    }

    @Test
    fun ensureLinkedAutomaticallyInvalidatesStaleLinksOnMatcherVersionUpgrade() = runTest {
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tmp.newFolder(), "catchup_upgrade.preferences_pb")
        }
        val upgradedLinker = CatchUpLinker(db, prefs = prefs, now = { 1_700_000_000_000L })

        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = "UK"),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "cu", name = "UK | CATCH UP", country = "UK"),
            ),
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_101",
                    name = "101 BBC One FHD",
                    logo = null,
                    number = 101,
                    tvgId = "bbcone.uk",
                    streamUrl = "http://live/sky101",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("cu").id,
                    remoteId = "cu_bbc1",
                    name = "UK: BBC One HD",
                    logo = null,
                    number = 1,
                    tvgId = "bbcone.uk",
                    streamUrl = "http://live/cu_bbc1",
                    archiveDays = 7,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("cu").id,
                    remoteId = "cu_other",
                    name = "UK: ITV1 HD",
                    logo = null,
                    number = 2,
                    tvgId = "itv1.uk",
                    streamUrl = "http://live/cu_itv1",
                    archiveDays = 7,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_itv",
                    name = "UK: ITV1 FHD",
                    logo = null,
                    number = 3,
                    tvgId = "itv1.uk",
                    streamUrl = "http://live/sky_itv",
                    archiveDays = null,
                ),
            ),
        )
        val channels = db.channelDao().byProvider(providerId).associateBy { it.remoteId }
        // Simulate pre-upgrade v1 cache: only ITV1 was linked, 101 BBC One was missed, and no v2 pref key exists yet.
        db.catchUpLinkDao().replaceForProvider(
            providerId,
            listOf(
                CatchUpLinkEntity(
                    channelId = channels.getValue("sky_itv").id,
                    providerId = providerId,
                    donorChannelId = channels.getValue("cu_other").id,
                    donorArchiveDays = 7,
                    confidence = 100,
                    updatedAt = 1_699_000_000_000L,
                ),
            ),
        )

        // First call on upgrade detects missing/older MATCHER_VERSION and recomputes automatically.
        upgradedLinker.ensureLinked(providerId)

        assertEquals(2, db.catchUpLinkDao().countForProvider(providerId))
        assertEquals(
            channels.getValue("cu_bbc1").id,
            upgradedLinker.resolveDonor(channels.getValue("sky_101"), autoLinkEnabled = true)?.id,
        )
    }
}
