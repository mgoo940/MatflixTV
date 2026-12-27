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

    @Test
    fun matchesUkChannelAliasesAcrossSkyTvAndOtherUkCategories() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                // Real hardware case: UK | SKY TV "105 5 HD" linking to UK Entertainment "Channel 5 FHD"
                cand(105, "105 5 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(104, "104 4 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(101, "101 BBC 1 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(102, "102 BBC 2 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(115, "115 BBC 3 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(116, "116 BBC 4 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(103, "103 ITV HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(118, "118 ITV 2 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(119, "119 ITV 3 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(120, "120 ITV 4 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(128, "128 Five Star HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(141, "141 Five USA HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(137, "137 4 Seven HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(401, "401 Sky Sports ME FHD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(402, "402 Sky Sports PL FHD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(403, "403 Sky Sports FB HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(406, "406 Sky Sports Formula 1 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(155, "UK: Five HD", categoryName = "UK | RAW", categoryCountry = null, archiveDays = null),
                cand(153, "UK: ITV 1 FHD", categoryName = "UK | RAW", categoryCountry = null, archiveDays = null),

                // Donors in UK Entertainment / Sports categories with canonical names
                cand(2005, "Channel 5 FHD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2004, "Channel 4 FHD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2001, "BBC One FHD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2002, "BBC Two FHD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2015, "BBC Three HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2016, "BBC Four HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2003, "ITV1 FHD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2018, "ITV2 HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2019, "ITV3 HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2020, "ITV4 HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2028, "5STAR HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2041, "5USA HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2037, "4seven HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(2401, "Sky Sports Main Event FHD", categoryName = "UK | SKY SPORTS", categoryCountry = null, archiveDays = 5),
                cand(2402, "Sky Sports Premier League FHD", categoryName = "UK | SKY SPORTS", categoryCountry = null, archiveDays = 5),
                cand(2403, "Sky Sports Football FHD", categoryName = "UK | SKY SPORTS", categoryCountry = null, archiveDays = 5),
                cand(2406, "Sky Sports F1 FHD", categoryName = "UK | SKY SPORTS", categoryCountry = null, archiveDays = 5),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertEquals(2005L, byChannel[105L]?.donorChannelId)
        assertEquals(2004L, byChannel[104L]?.donorChannelId)
        assertEquals(2001L, byChannel[101L]?.donorChannelId)
        assertEquals(2002L, byChannel[102L]?.donorChannelId)
        assertEquals(2015L, byChannel[115L]?.donorChannelId)
        assertEquals(2016L, byChannel[116L]?.donorChannelId)
        assertEquals(2003L, byChannel[103L]?.donorChannelId)
        assertEquals(2018L, byChannel[118L]?.donorChannelId)
        assertEquals(2019L, byChannel[119L]?.donorChannelId)
        assertEquals(2020L, byChannel[120L]?.donorChannelId)
        assertEquals(2028L, byChannel[128L]?.donorChannelId)
        assertEquals(2041L, byChannel[141L]?.donorChannelId)
        assertEquals(2037L, byChannel[137L]?.donorChannelId)
        assertEquals(2401L, byChannel[401L]?.donorChannelId)
        assertEquals(2402L, byChannel[402L]?.donorChannelId)
        assertEquals(2403L, byChannel[403L]?.donorChannelId)
        assertEquals(2406L, byChannel[406L]?.donorChannelId)
        assertEquals(2005L, byChannel[155L]?.donorChannelId)
        assertEquals(2003L, byChannel[153L]?.donorChannelId)
    }

    @Test
    fun rejectsUnsafeUkAliasCollisionsAndNonUkStandaloneNumbers() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                // Channel 5 must NOT match 5USA or 5STAR
                cand(1, "105 5 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(2, "5USA HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(3, "5STAR HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),

                // Channel 4 must NOT match 4seven
                cand(4, "104 4 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(5, "4seven HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),

                // BBC One must NOT match BBC Two
                cand(6, "101 BBC 1 HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(7, "BBC Two HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),

                // ITV1 must NOT match ITV1 +1 or ITV2
                cand(8, "103 ITV HD", categoryName = "UK | SKY TV", categoryCountry = null, archiveDays = null),
                cand(9, "ITV1 +1 HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),
                cand(10, "ITV2 HD", categoryName = "UK Entertainment", categoryCountry = null, archiveDays = 7),

                // Standalone numeric aliases outside UK context must NOT match UK Channel 5 / Channel 4
                cand(11, "105 5 HD", categoryName = "FR | GENERAL", categoryCountry = "FR", archiveDays = null),
                cand(12, "5 HD", categoryName = "US | ENTERTAINMENT", categoryCountry = "US", archiveDays = null),
                cand(13, "Channel 5 FHD", categoryName = "UK Entertainment", categoryCountry = "UK", archiveDays = 7),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertNull("Channel 5 must not match 5USA/5STAR", byChannel[1L]?.takeIf { it.donorChannelId == 2L || it.donorChannelId == 3L })
        assertNull("Channel 4 must not match 4seven", byChannel[4L])
        assertNull("BBC 1 must not match BBC Two", byChannel[6L])
        assertNull("ITV must not match ITV1 +1 or ITV2", byChannel[8L])
        assertNull("Non-UK standalone 5 must not match UK Channel 5", byChannel[11L])
        assertNull("US standalone 5 must not match UK Channel 5", byChannel[12L])
    }

    @Test
    fun matcherVersion4RecomputesAndLinksUkAliasAndExceptionChannelsOnUpgrade() = runTest {
        assertEquals(4, CatchUpLinker.MATCHER_VERSION)
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tmp.newFolder(), "catchup_v4_upgrade.preferences_pb")
        }
        val upgradedLinker = CatchUpLinker(db, prefs = prefs, now = { 1_700_000_000_000L })

        val providerId = db.insertTestProvider("Matflix TV")
        db.categoryDao().upsert(
            listOf(
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "sky", name = "UK | SKY TV", country = null),
                CategoryEntity(providerId = providerId, kind = Kind.LIVE, remoteId = "ent", name = "UK Entertainment", country = null),
            ),
        )
        val cats = db.categoryDao().byRemoteIds(providerId, Kind.LIVE).associateBy { it.remoteId }
        db.channelDao().upsert(
            listOf(
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_105",
                    name = "105 5 HD",
                    logo = null,
                    number = 105,
                    tvgId = null,
                    streamUrl = "http://live/sky105",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_101_lon",
                    name = "101 BBC One HD London",
                    logo = "http://logo/101",
                    number = 101,
                    tvgId = "bbcone.london.uk",
                    streamUrl = "http://live/sky101",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_102_net",
                    name = "102 BBC Two Network (England & Scotland)",
                    logo = "http://logo/102",
                    number = 102,
                    tvgId = "bbctwo.england.uk",
                    streamUrl = "http://live/sky102",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("sky").id,
                    remoteId = "sky_103_lon",
                    name = "103 ITV 1 London",
                    logo = "http://logo/103",
                    number = 103,
                    tvgId = "itv1.london.uk",
                    streamUrl = "http://live/sky103",
                    archiveDays = null,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("ent").id,
                    remoteId = "ent_ch5",
                    name = "Channel 5 FHD",
                    logo = null,
                    number = 5,
                    tvgId = null,
                    streamUrl = "http://live/ch5",
                    archiveDays = 7,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("ent").id,
                    remoteId = "ent_bbc1",
                    name = "BBC One FHD",
                    logo = null,
                    number = 1,
                    tvgId = "bbcone.uk",
                    streamUrl = "http://live/bbc1",
                    archiveDays = 7,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("ent").id,
                    remoteId = "ent_bbc2",
                    name = "BBC Two FHD",
                    logo = null,
                    number = 2,
                    tvgId = "bbctwo.uk",
                    streamUrl = "http://live/bbc2",
                    archiveDays = 7,
                ),
                ChannelEntity(
                    providerId = providerId,
                    categoryId = cats.getValue("ent").id,
                    remoteId = "ent_itv1",
                    name = "ITV 1 FHD",
                    logo = null,
                    number = 3,
                    tvgId = "itv1.uk",
                    streamUrl = "http://live/itv1",
                    archiveDays = 7,
                ),
            ),
        )
        val channels = db.channelDao().byProvider(providerId).associateBy { it.remoteId }

        upgradedLinker.ensureLinked(providerId)

        assertEquals(
            channels.getValue("ent_ch5").id,
            upgradedLinker.resolveDonor(channels.getValue("sky_105"), autoLinkEnabled = true)?.id,
        )
        assertEquals(
            channels.getValue("ent_bbc1").id,
            upgradedLinker.resolveDonor(channels.getValue("sky_101_lon"), autoLinkEnabled = true)?.id,
        )
        assertEquals(
            channels.getValue("ent_bbc2").id,
            upgradedLinker.resolveDonor(channels.getValue("sky_102_net"), autoLinkEnabled = true)?.id,
        )
        assertEquals(
            channels.getValue("ent_itv1").id,
            upgradedLinker.resolveDonor(channels.getValue("sky_103_lon"), autoLinkEnabled = true)?.id,
        )
        // Auto-link toggle off disables exception links cleanly
        assertNull(upgradedLinker.resolveDonor(channels.getValue("sky_101_lon"), autoLinkEnabled = false))
        // Original channel metadata remains completely untouched
        val reloaded101 = db.channelDao().get(channels.getValue("sky_101_lon").id)!!
        assertEquals("101 BBC One HD London", reloaded101.name)
        assertEquals(101, reloaded101.number)
        assertEquals("http://live/sky101", reloaded101.streamUrl)
        assertEquals("http://logo/101", reloaded101.logo)
    }

    @Test
    fun matchesThreeExplicitUkSkyRegionalExceptionsIncludingFormattingAndDifferingEpgIds() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                // Exact three target names + minor formatting/case/quality variations
                cand(
                    101,
                    "101 BBC One HD London",
                    categoryName = "UK | SKY TV",
                    categoryCountry = null,
                    epgXmltvId = "bbcone.london.uk",
                    recentProgrammeTitles = setOf("bbc london news", "eastenders"),
                ),
                cand(
                    111,
                    "101 bbc 1 london fhd",
                    categoryName = "UK | SKY UK",
                    categoryCountry = null,
                    epgXmltvId = "bbc1lon.uk",
                ),
                cand(
                    102,
                    "102 BBC Two Network (England & Scotland)",
                    categoryName = "UK | SKY TV",
                    categoryCountry = null,
                    epgXmltvId = "bbctwo.england.uk",
                    recentProgrammeTitles = setOf("newsnight", "regional report"),
                ),
                cand(
                    112,
                    "102 BBC 2 HD Network (England and Scotland)",
                    categoryName = "UK | SKY TV",
                    categoryCountry = null,
                    epgXmltvId = "bbc2net.uk",
                ),
                cand(
                    103,
                    "103 ITV 1 London",
                    categoryName = "UK | SKY TV",
                    categoryCountry = null,
                    epgXmltvId = "itv1.london.uk",
                    recentProgrammeTitles = setOf("itv news london", "coronation street"),
                ),
                cand(
                    113,
                    "103 ITV1 HD London",
                    categoryName = "UK | SKY TV",
                    categoryCountry = null,
                    epgXmltvId = "itv1lon.uk",
                ),

                // National catch-up donors in UK Entertainment with differing national EPG IDs
                cand(
                    2001,
                    "BBC One FHD",
                    categoryName = "UK Entertainment",
                    categoryCountry = null,
                    archiveDays = 7,
                    epgXmltvId = "bbcone.uk",
                    recentProgrammeTitles = setOf("bbc news at six", "the one show"),
                ),
                cand(
                    2002,
                    "BBC Two FHD",
                    categoryName = "UK Entertainment",
                    categoryCountry = null,
                    archiveDays = 7,
                    epgXmltvId = "bbctwo.uk",
                    recentProgrammeTitles = setOf("university challenge", "only connect"),
                ),
                cand(
                    2003,
                    "ITV 1 FHD",
                    categoryName = "UK Entertainment",
                    categoryCountry = null,
                    archiveDays = 7,
                    epgXmltvId = "itv1.uk",
                    recentProgrammeTitles = setOf("itv evening news", "emmerdale"),
                ),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertEquals(2001L, byChannel[101L]?.donorChannelId)
        assertEquals(CatchUpMatcher.CONFIDENCE_EXPLICIT_UK_SKY_EXCEPTION, byChannel[101L]?.confidence)
        assertEquals(2001L, byChannel[111L]?.donorChannelId)
        assertEquals(2002L, byChannel[102L]?.donorChannelId)
        assertEquals(CatchUpMatcher.CONFIDENCE_EXPLICIT_UK_SKY_EXCEPTION, byChannel[102L]?.confidence)
        assertEquals(2002L, byChannel[112L]?.donorChannelId)
        assertEquals(2003L, byChannel[103L]?.donorChannelId)
        assertEquals(CatchUpMatcher.CONFIDENCE_EXPLICIT_UK_SKY_EXCEPTION, byChannel[103L]?.confidence)
        assertEquals(2003L, byChannel[113L]?.donorChannelId)
    }

    @Test
    fun explicitExceptionsPrioritiseNativeCatchUpExactRegionalMatchesAndKeepStrictSafeguards() {
        val decisions = CatchUpMatcher.computeLinks(
            listOf(
                // 1. Target with an exact regional donor available -> exact regional match MUST win even over Sky TV national donor
                cand(101, "101 BBC One HD London", categoryName = "UK | SKY TV", archiveDays = null),
                cand(201, "BBC One London HD", categoryName = "UK Entertainment", archiveDays = 5),
                cand(202, "BBC One FHD", categoryName = "UK | SKY TV", archiveDays = 7),

                // 2. Native catch-up channel is never overridden
                cand(103, "103 ITV 1 London", categoryName = "UK | SKY TV", archiveDays = 3),
                cand(203, "ITV 1 FHD", categoryName = "UK Entertainment", archiveDays = 7),

                // 3. Unrelated regional channels MUST stay strictly rejected
                cand(301, "101 BBC One Scotland HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(302, "101 BBC One Wales HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(303, "102 BBC Two Scotland HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(304, "102 BBC Two Wales HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(305, "103 ITV 1 Granada HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(306, "103 ITV 1 Meridian HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(307, "103 ITV 1 London +1 HD", categoryName = "UK | SKY TV", archiveDays = null),
                cand(308, "BBC One London HD", categoryName = "UK | GENERAL", archiveDays = null),
                cand(204, "BBC Two FHD", categoryName = "UK Entertainment", archiveDays = 7),

                // 4. Parental-locked national donor MUST NOT link to unlocked UK Sky TV exception channel (separate provider to isolate)
                cand(401, "101 BBC One HD London", providerId = 2L, categoryName = "UK | SKY TV", archiveDays = null, parentalLocked = false),
                cand(402, "BBC One FHD", providerId = 2L, categoryName = "UK Entertainment", archiveDays = 7, parentalLocked = true),

                // 5. Cross-playlist isolation: provider 3 target cannot borrow provider 1 national donor
                cand(501, "103 ITV 1 London", providerId = 3L, categoryName = "UK | SKY TV", archiveDays = null),
            ),
        )
        val byChannel = decisions.associateBy { it.channelId }
        assertEquals("Exact regional donor must take priority over exception donor", 201L, byChannel[101L]?.donorChannelId)
        assertTrue("Exact match must outscore exception confidence", (byChannel[101L]?.confidence ?: 0) > CatchUpMatcher.CONFIDENCE_EXPLICIT_UK_SKY_EXCEPTION)
        assertNull("Native catch-up channel must never be re-linked", byChannel[103L])
        assertNull("BBC One Scotland must remain strictly rejected", byChannel[301L])
        assertNull("BBC One Wales must remain strictly rejected", byChannel[302L])
        assertNull("BBC Two Scotland must remain strictly rejected", byChannel[303L])
        assertNull("BBC Two Wales must remain strictly rejected", byChannel[304L])
        assertNull("ITV 1 Granada must remain strictly rejected", byChannel[305L])
        assertNull("ITV 1 Meridian must remain strictly rejected", byChannel[306L])
        assertNull("ITV 1 London +1 timeshift must remain strictly rejected", byChannel[307L])
        assertNull("Non-Sky-TV BBC One London must not match generic BBC One", byChannel[308L]?.takeIf { it.donorChannelId == 202L })
        assertNull("Parental-locked donor must not link to unlocked exception target", byChannel[401L])
        assertNull("Cross-provider donor must not link", byChannel[501L])
    }
}
