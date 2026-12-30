package com.matflixtv.app.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.matflixtv.app.data.backup.BackupRepository
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CatchUpLinkEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.HideRuleEntity
import com.matflixtv.app.data.db.NameRuleEntity
import com.matflixtv.app.data.db.NameRuleType
import com.matflixtv.app.data.db.ORIGIN_PLAYLIST
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.ReminderEntity
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.logos.LogoPackRepository
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.settings.channelDelayKey
import com.matflixtv.app.data.settings.encodeChannelDelays
import com.matflixtv.app.data.settings.parseChannelDelays
import com.matflixtv.app.data.source.XUserInfo
import com.matflixtv.app.data.subscription.ExpiryKind
import com.matflixtv.app.data.subscription.SubscriptionRepository
import com.matflixtv.app.data.subscription.XtreamAccountSnapshot
import com.matflixtv.app.recording.RecStatus
import com.matflixtv.app.recording.RecordRuleEntity
import com.matflixtv.app.recording.RecordingEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PlaylistDuplicationAndRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    private val dbs = mutableListOf<AppDatabase>()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val activeKey = longPreferencesKey("active_provider_id")

    @After
    fun tearDown() {
        dbs.forEach { it.close() }
    }

    private data class Env(
        val db: AppDatabase,
        val prefs: DataStore<Preferences>,
        val settings: SettingsRepository,
        val providers: ProviderRepository,
        val subscriptions: SubscriptionRepository,
        val logoPack: LogoPackRepository,
        val logoRoot: File,
        val backup: BackupRepository,
        val recovery: DuplicatePlaylistRecovery,
    )

    private val defaultSource = FakeSource(
        liveCats = listOf(live("10", "UK Entertainment"), live("20", "UK Sports")),
        channels = listOf(
            channel("101", "BBC One FHD", cat = "10"),
            channel("102", "Sky Sports Main Event", cat = "20"),
        ),
        movieList = listOf(Movie("m1", null, "Heat", null, null, null, "https://matflixtv.xyz/movie/m1.mp4")),
        seriesList = listOf(Series("s1", null, "Sherlock", null, null, null)),
        epg = listOf("https://matflixtv.xyz/xmltv.php?username=alice&password=pw1"),
    )

    private fun TestScope.newEnv(
        source: FakeSource = defaultSource,
        nowMs: Long = 1_770_000_000_000L,
        onStageCheckpoint: suspend (RecoveryStage) -> Unit = {},
    ): Env {
        val db = inMemoryDb().also { dbs += it }
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tmp.newFolder(), "prefs.preferences_pb")
        }
        val settings = SettingsRepository(prefs)
        val providers = ProviderRepository(
            db = db,
            sync = CatalogueSync(db),
            sourceFor = { source },
            prefs = prefs,
        )
        val subscriptions = SubscriptionRepository(
            prefs = prefs,
            json = json,
            sourceFor = { source },
            scope = backgroundScope,
            now = { nowMs },
        )
        val logoRoot = tmp.newFolder()
        val logoPack = LogoPackRepository(db, logoRoot)
        val backup = BackupRepository(db, settings, providers)
        val recovery = DuplicatePlaylistRecovery(
            db = db,
            prefs = prefs,
            settings = settings,
            providers = providers,
            subscriptions = subscriptions,
            logoPack = logoPack,
            onStageCheckpoint = onStageCheckpoint,
        )
        return Env(db, prefs, settings, providers, subscriptions, logoPack, logoRoot, backup, recovery)
    }

    private fun xtreamProvider(
        name: String = "Matflix TV",
        url: String = "https://matflixtv.xyz",
        username: String = "alice",
        password: String = "pw1",
        enabled: Boolean = true,
        lastSync: Long? = 1_000_000L,
    ) = ProviderEntity(
        name = name,
        type = ProviderType.XTREAM,
        url = url,
        username = username,
        password = password,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = lastSync,
        enabled = enabled,
    )

    // 1. Upgrading from 1.3.1 (Room v35 -> v36) preserves existing Xtream playlist ID without duplication
    @Test
    fun upgradeFrom131PreservesExistingXtreamPlaylistIdWithoutDuplication() = runTest {
        val dbName = "upgrade-131-test"
        migrationHelper.createDatabase(dbName, 35).use { v35 ->
            v35.execSQL(
                "INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls,enabled,lastSync) " +
                    "VALUES (7,'Matflix TV','XTREAM','https://matflixtv.xyz','alice','pw1','TS','',1,1700000000000)"
            )
            v35.execSQL(
                "INSERT INTO epg_source (id,providerId,url,priority,offsetMinutes,origin) " +
                    "VALUES (11,7,'https://matflixtv.xyz/xmltv.php?username=alice&password=pw1',0,0,'PLAYLIST')"
            )
        }
        migrationHelper.runMigrationsAndValidate(dbName, 36, true, AppDatabase.MIGRATION_35_36).use { v36 ->
            v36.query("SELECT id, name, url, username FROM provider").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals(7L, c.getLong(0))
                assertEquals("Matflix TV", c.getString(1))
                assertEquals("https://matflixtv.xyz", c.getString(2))
                assertEquals("alice", c.getString(3))
            }
        }

        // Running startup recovery and active repair on a clean single-playlist DB keeps the exact same ID
        val env = newEnv()
        val existingId = env.db.providerDao().insert(xtreamProvider())
        env.prefs.edit { it[activeKey] = existingId }
        val report = env.recovery.runOnce()
        val activeAfter = env.providers.repairActiveProviderIfNeeded()

        assertEquals(0, report.groupsFound)
        assertEquals(0, report.duplicatesRemoved)
        assertEquals(listOf(existingId), env.db.providerDao().all().map { it.id })
        assertEquals(existingId, activeAfter)
    }

    // 2. In-app updater pre-update backup + upgrade preserves existing Xtream playlist ID without duplication
    @Test
    fun updaterPreUpdateBackupAndRestorePreservesSinglePlaylistId() = runTest {
        val env = newEnv()
        val id = env.providers.add(xtreamProvider(url = "https://matflixtv.xyz"))
        env.providers.syncNow(id)

        // Updater takes a backup before PackageInstaller commit
        val preUpdateBackup = env.backup.create()
        // Startup after upgrade runs recovery + active repair
        env.recovery.runOnce()
        env.providers.repairActiveProviderIfNeeded()

        // Even if the backup is later restored on the upgraded device, it updates in place and keeps the same ID
        val restoreResult = env.backup.restore(
            b = preUpdateBackup,
            logins = emptyMap(),
            hasLogin = { true },
            message = { it.message ?: "" },
        )
        assertTrue(restoreResult.applied > 0)
        assertEquals(0, restoreResult.skipped)
        assertTrue(restoreResult.failed.isEmpty())
        assertEquals(listOf(id), env.db.providerDao().all().map { it.id })
        assertEquals(1, env.db.epgDao().sources(id).size)
    }

    // 3. Existing installation with two identical Matflix TV Xtream playlists consolidates to one
    @Test
    fun existingDuplicateMatflixXtreamPlaylistsConsolidateToOne() = runTest {
        val env = newEnv()
        // Simulate affected device: two identical Xtream accounts (even with minor URL formatting variation)
        val p1 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice", lastSync = 1_000_000L))
        val p2 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "HTTPS://MATFLIXTV.XYZ:443/", username = " alice ", lastSync = 1_060_000L))
        env.providers.syncNow(p1)
        env.providers.syncNow(p2)
        env.prefs.edit { it[activeKey] = p2 }

        val report = env.recovery.runOnce()
        env.providers.repairActiveProviderIfNeeded()

        assertFalse(report.alreadyCompleted)
        assertEquals(1, report.groupsFound)
        assertEquals(1, report.groupsConsolidated)
        assertEquals(1, report.duplicatesRemoved)
        val remaining = env.db.providerDao().all()
        assertEquals(1, remaining.size)
        val canonical = remaining.single()
        assertEquals(canonical.id, env.providers.activeProviderId.first())
    }

    // 4. Consolidation preserves favourites, watch history, progress, recordings, rules, reminders, channel edits, custom groups, and settings
    @Test
    fun consolidationPreservesAllUserDataAcrossBothCopies() = runTest {
        val env = newEnv()
        // Insert two identical Xtream playlists directly to simulate an affected device
        val p1 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice", lastSync = 1_000_000L))
        val p2 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV (2)", url = "https://matflixtv.xyz/", username = "alice", lastSync = 1_060_000L))
        env.providers.syncNow(p1)
        env.providers.syncNow(p2)

        val p2Cats = env.db.categoryDao().all(p2, Kind.LIVE).associateBy { it.remoteId }
        val p1Ch = env.db.channelDao().byProvider(p1).associateBy { it.remoteId }
        val p2Ch = env.db.channelDao().byProvider(p2).associateBy { it.remoteId }
        val p1Movie = env.db.movieDao().byProvider(p1).single()
        val p2Movie = env.db.movieDao().byProvider(p2).single()

        // Put user data on p1 AND unique user data on p2 (both must survive on canonical!)
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Ch.getValue("101").id, addedAt = 100))
        env.db.favouriteDao().add(FavouriteEntity(p2, Kind.LIVE, p2Ch.getValue("102").id, addedAt = 200))

        // Watch progress: p2 has NEWER movie progress -> must win
        env.db.progressDao().upsert(ProgressEntity(p1, Kind.MOVIE, p1Movie.id, 30_000, 3_600_000, updatedAt = 1000, completed = false))
        env.db.progressDao().upsert(ProgressEntity(p2, Kind.MOVIE, p2Movie.id, 95_000, 3_600_000, updatedAt = 5000, completed = false))

        // Recent watch history on p2
        env.db.recentDao().record(p2, p2Ch.getValue("102").id, 9_999L)

        // Channel edits on p2 (customName, customNumber, customLogo, epgOffset, parentalLock)
        val p2EditedCh = p2Ch.getValue("102").copy(
            customName = "Sky Main HD",
            customLogo = "https://logos/sky.png",
            customNumber = 401,
            epgOffsetMinutes = 30,
            parentalLock = true,
        )
        env.db.channelDao().upsert(listOf(p2EditedCh))

        // Category pinned on p2
        env.db.categoryDao().update(p2Cats.getValue("20").copy(pinned = true))

        // Custom group on p2
        val dupGroup = env.db.customGroupDao().create(p2, "Weekend Sports")
        env.db.customGroupDao().addChannel(dupGroup, p2Ch.getValue("102").id)

        // Completed recording + record rule + seen episode + reminder + catch-up link + rules on p2
        val recId = env.db.recordingDao().insert(
            RecordingEntity(
                providerId = p2,
                channelId = p2Ch.getValue("102").id,
                channelName = "Sky Sports Main Event",
                channelLogo = null,
                title = "Match of the Day",
                description = null,
                scheduledStart = 10_000L,
                scheduledEnd = 13_600L,
                programmeStart = 10_000L,
                status = RecStatus.DONE,
            )
        )
        val ruleId = env.db.recordRuleDao().upsert(
            RecordRuleEntity(
                providerId = p2,
                text = "Match of the Day",
                keyword = false,
                channelId = p2Ch.getValue("102").id,
                anyChannel = false,
                categoryIds = p2Cats.getValue("20").id.toString(),
            )
        )
        env.db.recordRuleDao().markSeen(ruleId, "S01E01")
        env.db.reminderDao().insert(ReminderEntity(channelId = p2Ch.getValue("102").id, programmeStart = 50_000L, title = "Kickoff"))
        env.db.catchUpLinkDao().upsertAll(
            listOf(
                CatchUpLinkEntity(
                    channelId = p2Ch.getValue("101").id,
                    providerId = p2,
                    donorChannelId = p2Ch.getValue("102").id,
                    donorArchiveDays = 7,
                    confidence = 180,
                    updatedAt = 2_000L,
                )
            )
        )
        env.db.ruleDao().insertNameRules(
            listOf(NameRuleEntity(providerId = p2, order = 0, enabled = true, type = NameRuleType.FIND_REPLACE, pattern = "FHD", replacement = "HD"))
        )
        env.db.ruleDao().insertHideRule(HideRuleEntity(providerId = p2, kind = Kind.LIVE, regex = "Adult.*"))

        // DataStore references pointing at p2 IDs (lastLiveChannelId, lastGuideCategories, channelAudioDelays, nameGuideChannels, playlistOrder)
        env.prefs.edit { it[activeKey] = p2 }
        env.settings.update {
            it.copy(
                playlistOrder = "$p2,$p1",
                lastLiveChannelId = p2Ch.getValue("102").id,
                lastLiveEntryKey = "c${p2Cats.getValue("20").id}",
                lastGuideCategories = mapOf(p2 to "c${p2Cats.getValue("20").id}"),
                channelAudioDelays = mapOf(channelDelayKey(p2, "102") to -120).encodeChannelDelays(),
                nameGuideChannels = setOf("$p2:102"),
            )
        }

        // Run recovery
        val report = env.recovery.runOnce()
        assertEquals(1, report.groupsConsolidated)
        assertEquals(1, report.duplicatesRemoved)

        val canonicalId = env.db.providerDao().all().single().id
        val finalCh = env.db.channelDao().byProvider(canonicalId).associateBy { it.remoteId }
        val finalCats = env.db.categoryDao().all(canonicalId, Kind.LIVE).associateBy { it.remoteId }
        val ch101 = finalCh.getValue("101")
        val ch102 = finalCh.getValue("102")

        // Favourites from BOTH playlists preserved
        assertEquals(setOf(ch101.id, ch102.id), env.db.favouriteDao().list(canonicalId, Kind.LIVE).map { it.itemId }.toSet())
        // Progress preserved with newer positionMs
        val prog = env.db.progressDao().all(canonicalId).single()
        assertEquals(95_000L, prog.positionMs)
        // Recent watch history preserved on canonical channel
        assertEquals(listOf(ch102.id), env.db.recentDao().observe(canonicalId).first().map { it.id })
        // Channel customisations preserved
        assertEquals("Sky Main HD", ch102.customName)
        assertEquals("https://logos/sky.png", ch102.customLogo)
        assertEquals(401, ch102.customNumber)
        assertEquals(30, ch102.epgOffsetMinutes)
        assertTrue(ch102.parentalLock)
        // Category pinned preserved
        assertTrue(finalCats.getValue("20").pinned)
        // Custom group & members preserved
        val groups = env.db.customGroupDao().all(canonicalId)
        assertEquals(listOf("Weekend Sports"), groups.map { it.name })
        assertEquals(listOf(ch102.id), env.db.customGroupDao().members(groups.single().id).map { it.channelId })
        // Recording & rule & seen episode & reminder & catch-up link & name/hide rules preserved
        val rec = env.db.recordingDao().get(recId)!!
        assertEquals(canonicalId, rec.providerId)
        assertEquals(ch102.id, rec.channelId)
        val rules = env.db.recordRuleDao().byProvider(canonicalId)
        assertEquals(1, rules.size)
        assertEquals(ch102.id, rules.single().channelId)
        assertEquals(finalCats.getValue("20").id.toString(), rules.single().categoryIds)
        assertEquals(listOf("S01E01"), env.db.recordRuleDao().seen(rules.single().id))
        val reminders = env.db.reminderDao().byProvider(canonicalId)
        assertEquals(1, reminders.size)
        assertEquals(ch102.id, reminders.single().channelId)
        val catchUp = env.db.catchUpLinkDao().byProvider(canonicalId)
        assertEquals(1, catchUp.size)
        assertEquals(ch101.id, catchUp.single().channelId)
        assertEquals(ch102.id, catchUp.single().donorChannelId)
        assertEquals(1, env.db.ruleDao().nameRules(canonicalId).size)
        assertEquals(1, env.db.ruleDao().allHideRules(canonicalId).size)

        // Settings references remapped cleanly to canonical IDs
        val finalSettings = env.settings.settings.first()
        assertEquals(ch102.id, finalSettings.lastLiveChannelId)
        assertEquals("c${finalCats.getValue("20").id}", finalSettings.lastLiveEntryKey)
        assertEquals("c${finalCats.getValue("20").id}", finalSettings.lastGuideCategories[canonicalId])
        assertEquals(-120, parseChannelDelays(finalSettings.channelAudioDelays)[channelDelayKey(canonicalId, "102")])
        assertTrue("$canonicalId:102" in finalSettings.nameGuideChannels)
        assertEquals(canonicalId.toString(), finalSettings.playlistOrder)
        assertEquals(canonicalId, env.providers.activeProviderId.first())
    }

    // 5. Distinct usernames on same server and differing schemes/ports/paths remain separate playlists
    @Test
    fun distinctAccountsSchemesPortsAndPathsRemainSeparate() = runTest {
        val env = newEnv()
        val a = env.providers.addOrUpdate(xtreamProvider(name = "Matflix Alice", url = "https://matflixtv.xyz", username = "alice"))
        val b = env.providers.addOrUpdate(xtreamProvider(name = "Matflix Bob", url = "https://matflixtv.xyz", username = "bob"))
        val c = env.providers.addOrUpdate(xtreamProvider(name = "Matflix HTTP", url = "http://matflixtv.xyz", username = "alice"))
        val d = env.providers.addOrUpdate(xtreamProvider(name = "Matflix Port", url = "https://matflixtv.xyz:8443", username = "alice"))
        val e = env.providers.addOrUpdate(xtreamProvider(name = "Matflix Path", url = "https://matflixtv.xyz/portal", username = "alice"))

        assertTrue(a.createdNew && b.createdNew && c.createdNew && d.createdNew && e.createdNew)
        assertEquals(5, setOf(a.id, b.id, c.id, d.id, e.id).size)

        // Recovery must NOT merge any of these distinct accounts
        val report = env.recovery.runOnce()
        assertEquals(0, report.groupsFound)
        assertEquals(0, report.duplicatesRemoved)
        assertEquals(5, env.db.providerDao().all().size)
    }

    // 6. Concurrent creation requests do not create duplicate playlists
    @Test
    fun concurrentAddOrUpdateDoesNotCreateDuplicates() = runTest {
        val env = newEnv()
        val results = (1..8).map { idx ->
            async(Dispatchers.Default) {
                env.providers.addOrUpdate(
                    xtreamProvider(
                        name = "Matflix TV #$idx",
                        url = if (idx % 2 == 0) "https://matflixtv.xyz/" else "HTTPS://matflixtv.xyz:443",
                        username = "alice",
                        password = "pw1",
                    )
                )
            }
        }.awaitAll()

        val uniqueIds = results.map { it.id }.toSet()
        assertEquals(1, uniqueIds.size)
        assertEquals(1, results.count { it.createdNew })
        assertEquals(1, env.db.providerDao().all().size)
    }

    // 7. Repeated backup restore and LAN sync mirror do not create duplicates or duplicate EPG sources
    @Test
    fun repeatedBackupRestoreAndMirrorDoNotCreateDuplicatesOrDuplicateEpgSources() = runTest {
        val env = newEnv()
        val originalId = env.providers.add(xtreamProvider(url = "https://matflixtv.xyz", username = "alice"))
        env.providers.syncNow(originalId)
        env.providers.addEpgSource(originalId, "https://guide.example/uk.xml", "UK Guide")

        // Create backup and sync snapshot with URL variation (trailing slash + uppercase host + default port)
        val baseBackup = env.backup.create()
        val variedBackup = baseBackup.copy(
            playlists = baseBackup.playlists.map { it.copy(url = "HTTPS://MATFLIXTV.XYZ:443/") }
        )
        val baseSnapshot = env.backup.syncSnapshot()
        val variedSnapshot = baseSnapshot.copy(
            backup = baseSnapshot.backup.copy(
                playlists = baseSnapshot.backup.playlists.map { it.copy(url = "HTTPS://MATFLIXTV.XYZ:443/") }
            )
        )

        // Restore twice and mirror twice
        repeat(2) {
            val r = env.backup.restore(
                b = variedBackup,
                logins = emptyMap(),
                hasLogin = { true },
                message = { it.message ?: "" },
            )
            assertTrue(r.applied > 0)
            assertEquals(0, r.skipped)
            assertTrue(r.failed.isEmpty())
        }
        repeat(2) {
            val m = env.backup.mirror(variedSnapshot) {}
            assertTrue(m.failed.isEmpty())
            assertTrue(m.added.isEmpty())
        }

        val allProviders = env.db.providerDao().all()
        assertEquals(1, allProviders.size)
        assertEquals(originalId, allProviders.single().id)
        // Exactly 2 EPG sources (provider EPG + extra UK guide), never duplicated
        assertEquals(2, env.db.epgDao().sources(originalId).size)
    }

    // 8. Disabling a non-active playlist leaves the active playlist untouched and usable
    @Test
    fun disablingInactivePlaylistLeavesActivePlaylistUntouched() = runTest {
        val env = newEnv()
        val activeId = env.providers.add(xtreamProvider(name = "Primary", username = "alice"))
        val secondId = env.providers.add(xtreamProvider(name = "Secondary", username = "bob"))
        env.providers.setActive(activeId)
        assertEquals(activeId, env.providers.activeProviderId.first())

        val res = env.providers.setEnabled(secondId, enabled = false)
        assertTrue(res.changed)
        assertFalse(res.switchedActive)
        assertEquals(activeId, res.activeProviderId)
        assertEquals(activeId, env.providers.activeProviderId.first())
        assertTrue(env.db.providerDao().get(activeId)!!.enabled)
        assertFalse(env.db.providerDao().get(secondId)!!.enabled)
    }

    // 9. Disabling active playlist switches cleanly to another enabled IPTV playlist (preferring IPTV over media server)
    //    and preserves safeguard against disabling the last enabled IPTV playlist
    @Test
    fun disablingActivePlaylistSwitchesToEnabledIptvAndProtectsLastEnabledIptv() = runTest {
        val env = newEnv()
        val iptv1 = env.providers.add(xtreamProvider(name = "IPTV 1", username = "alice"))
        env.providers.add(
            ProviderEntity(
                name = "Home Plex",
                type = ProviderType.PLEX,
                url = "http://192.168.1.5:32400",
                username = null,
                password = "tok",
                userAgent = null,
                streamFormat = StreamFormat.TS,
                epgOverrideUrls = emptyList(),
                lastSync = null,
            )
        )
        val iptv2 = env.providers.add(xtreamProvider(name = "IPTV 2", username = "bob"))
        env.providers.setActive(iptv1)

        // Disabling iptv1 must switch to iptv2 (NOT Plex)
        val firstDisable = env.providers.setEnabled(iptv1, enabled = false)
        assertTrue(firstDisable.changed)
        assertTrue(firstDisable.switchedActive)
        assertEquals(iptv2, firstDisable.activeProviderId)
        assertEquals(iptv2, env.providers.activeProviderId.first())
        assertFalse(env.db.providerDao().get(iptv1)!!.enabled)
        assertTrue(env.db.providerDao().get(iptv2)!!.enabled)

        // Attempting to disable iptv2 (now the last enabled IPTV playlist, even though Plex is enabled) must be refused
        val blockedDisable = env.providers.setEnabled(iptv2, enabled = false)
        assertFalse(blockedDisable.changed)
        assertFalse(blockedDisable.switchedActive)
        assertEquals(iptv2, blockedDisable.activeProviderId)
        assertTrue(env.db.providerDao().get(iptv2)!!.enabled)
        assertEquals(iptv2, env.providers.activeProviderId.first())
    }

    // 10. Stale, deleted, or disabled active_provider_id is repaired cleanly
    @Test
    fun staleDeletedOrDisabledActiveProviderIdIsRepairedCleanly() = runTest {
        val env = newEnv()
        val p1 = env.providers.add(xtreamProvider(name = "Disabled", username = "alice", enabled = false))
        val p2 = env.providers.add(xtreamProvider(name = "Enabled", username = "bob", enabled = true))

        // Case A: stored active ID points to a deleted provider (9999)
        env.prefs.edit { it[activeKey] = 9999L }
        assertEquals(p2, env.providers.activeProviderId.first())
        assertEquals(p2, env.providers.repairActiveProviderIfNeeded())
        assertEquals(p2, env.prefs.data.first()[activeKey])

        // Case B: stored active ID points to a disabled provider (p1)
        env.prefs.edit { it[activeKey] = p1 }
        assertEquals(p2, env.providers.activeProviderId.first())
        assertEquals(p2, env.providers.repairActiveProviderIfNeeded())
        assertEquals(p2, env.prefs.data.first()[activeKey])

        // setActive on a disabled provider must be ignored
        env.providers.setActive(p1)
        assertEquals(p2, env.providers.activeProviderId.first())
    }

    // 11. Subscription cache and EPG sources consolidate cleanly without false alerts while preserving manual links & extra EPG sources
    @Test
    fun subscriptionAndEpgSourcesConsolidateWithoutFalseAlerts() = runTest {
        val nowMs = 1_770_000_000_000L
        val expMs = nowMs + 60L * 86_400_000L // expires in 60 days
        val env = newEnv(nowMs = nowMs)

        val p1 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice", lastSync = 1_000_000L))
        val p2 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz/", username = "alice", lastSync = 1_060_000L))
        env.providers.syncNow(p1)
        env.providers.syncNow(p2)
        // Give p1 favourites + watch progress + active status so p1 is deterministically canonical and p2 is the duplicate
        val p1Channels = env.db.channelDao().byProvider(p1)
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Channels[0].id, 100))
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Channels[1].id, 200))
        env.db.progressDao().upsert(ProgressEntity(p1, Kind.LIVE, p1Channels[0].id, 5_000L, 10_000L, updatedAt = 1_000L, completed = false))
        env.prefs.edit { it[activeKey] = p1 }

        // Add provider EPG source on both + a legitimate extra EPG source on p2 + manual EPG link & offset on p2
        env.db.epgDao().insertSource(EpgSourceEntity(providerId = p1, url = "https://matflixtv.xyz/xmltv.php?username=alice&password=pw1", priority = 0, origin = ORIGIN_PLAYLIST))
        val s2 = env.db.epgDao().insertSource(EpgSourceEntity(providerId = p2, url = "https://matflixtv.xyz/xmltv.php?username=alice&password=pw1", priority = 0, offsetMinutes = 60, origin = ORIGIN_PLAYLIST))
        env.db.epgDao().insertSource(EpgSourceEntity(providerId = p2, url = "https://extra.epg.org/uk.xml", priority = 1, name = "Custom UK XML", offsetMinutes = 15, origin = ORIGIN_PLAYLIST))
        val p2Ch101 = env.db.channelDao().byProvider(p2).single { it.remoteId == "101" }
        env.db.epgDao().upsertLinks(listOf(EpgLinkEntity(channelId = p2Ch101.id, sourceId = s2, xmltvId = "bbc1.uk", manual = true)))
        env.db.programmeDao().insertAll(
            listOf(
                ProgrammeEntity(sourceId = s2, epgChannelKey = ProgrammeEntity.key(s2, "bbc1.uk"), start = 100, stop = 200, title = "News", desc = null, episodeNum = null, icon = null)
            )
        )

        // Cache subscription records on BOTH providers (same expiry)
        val snap = XtreamAccountSnapshot(
            userInfo = XUserInfo(
                username = "alice",
                status = "Active",
                auth = 1,
                expDate = (expMs / 1000L).toString(),
                activeConnections = 1,
                maxConnections = 2,
            ),
            expiryKind = ExpiryKind.TIMESTAMP,
            expiryEpochMs = expMs,
        )
        env.subscriptions.recordServerAccount(p1, "Matflix TV", "alice", snap, serverUrl = "https://matflixtv.xyz")
        env.subscriptions.recordServerAccount(p2, "Matflix TV", "alice", snap, serverUrl = "https://matflixtv.xyz/")
        assertEquals(2, env.subscriptions.accounts.first().size)

        val report = env.recovery.runOnce()
        assertEquals(1, report.groupsConsolidated)
        val canonicalId = env.db.providerDao().all().single().id

        // Subscription consolidated to a single record, preserving expiry with NO false renewal notification
        val subsAfter = env.subscriptions.accounts.first()
        assertEquals(setOf(canonicalId), subsAfter.keys)
        assertEquals(expMs, subsAfter.getValue(canonicalId).expiryEpochMs)
        assertTrue(env.subscriptions.pendingRenewals.first().isEmpty())

        // EPG sources: redundant provider XMLTV removed, legitimate extra XMLTV preserved, offset preserved, manual link remapped
        val sourcesAfter = env.db.epgDao().sources(canonicalId)
        assertEquals(2, sourcesAfter.size)
        val providerSrc = sourcesAfter.single { it.url.contains("xmltv.php") }
        val extraSrc = sourcesAfter.single { it.url == "https://extra.epg.org/uk.xml" }
        assertEquals(60, providerSrc.offsetMinutes)
        assertEquals("Custom UK XML", extraSrc.name)
        assertEquals(15, extraSrc.offsetMinutes)

        val canonicalCh101 = env.db.channelDao().byProvider(canonicalId).single { it.remoteId == "101" }
        val linksAfter = env.db.epgDao().links(canonicalId)
        assertTrue(linksAfter.any { it.channelId == canonicalCh101.id && it.sourceId == providerSrc.id && it.xmltvId == "bbc1.uk" && it.manual })
        // Duplicate source's programmes were cleaned up
        assertTrue(env.db.programmeDao().window(listOf(ProgrammeEntity.key(s2, "bbc1.uk")), 0, 500).isEmpty())
    }

    // 12. Interrupted or deferred recovery (active recording on duplicate) retains data safely and succeeds on retry
    @Test
    fun deferredRecoveryDuringActiveRecordingRetainsRecordsAndSucceedsOnRetry() = runTest {
        val env = newEnv()
        val p1 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice", lastSync = 1_000_000L))
        val p2 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz/", username = "alice", lastSync = 1_060_000L))
        env.providers.syncNow(p1)
        env.providers.syncNow(p2)
        val p1Channels = env.db.channelDao().byProvider(p1)
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Channels[0].id, 100))
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Channels[1].id, 200))
        env.db.progressDao().upsert(ProgressEntity(p1, Kind.LIVE, p1Channels[0].id, 5_000L, 10_000L, updatedAt = 1_000L, completed = false))
        env.db.progressDao().upsert(ProgressEntity(p1, Kind.LIVE, p1Channels[1].id, 5_000L, 10_000L, updatedAt = 2_000L, completed = false))
        env.prefs.edit { it[activeKey] = p1 }

        // Active recording currently running on p2 (the duplicate)
        val activeRecId = env.db.recordingDao().insert(
            RecordingEntity(
                providerId = p2,
                channelId = env.db.channelDao().byProvider(p2).first().id,
                channelName = "BBC One FHD",
                channelLogo = null,
                title = "Live Broadcast",
                description = null,
                scheduledStart = 1_000L,
                scheduledEnd = 5_000L,
                programmeStart = 1_000L,
                status = RecStatus.RECORDING,
            )
        )

        // First recovery attempt must defer safely and NOT mark recovery complete
        val firstPass = env.recovery.runOnce()
        assertEquals(1, firstPass.deferredGroups)
        assertEquals(0, firstPass.duplicatesRemoved)
        assertEquals(2, env.db.providerDao().all().size)

        // Recording finishes -> next launch retries recovery and consolidates cleanly
        val doneRec = env.db.recordingDao().get(activeRecId)!!.copy(status = RecStatus.DONE)
        env.db.recordingDao().update(doneRec)

        val retryPass = env.recovery.runOnce()
        assertFalse(retryPass.alreadyCompleted)
        assertEquals(0, retryPass.deferredGroups)
        assertEquals(1, retryPass.groupsConsolidated)
        assertEquals(1, retryPass.duplicatesRemoved)
        val canonicalId = env.db.providerDao().all().single().id
        assertEquals(canonicalId, env.db.recordingDao().get(activeRecId)!!.providerId)
    }

    // 13. Repeated app launches after recovery do not re-run destructive changes
    @Test
    fun repeatedLaunchesAfterRecoveryAreNoOp() = runTest {
        val env = newEnv()
        val p1 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice"))
        val p2 = env.db.providerDao().insert(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz/", username = "alice"))
        env.providers.syncNow(p1)
        env.providers.syncNow(p2)

        val first = env.recovery.runOnce()
        assertEquals(1, first.groupsConsolidated)
        val remainingId = env.db.providerDao().all().single().id

        // Subsequent app launches skip recovery immediately via completion marker
        val second = env.recovery.runOnce()
        val third = env.recovery.runOnce()
        assertTrue(second.alreadyCompleted)
        assertTrue(third.alreadyCompleted)
        assertEquals(listOf(remainingId), env.db.providerDao().all().map { it.id })
    }

    // 14. Future upgrades (re-running startup maintenance, backup/sync, and Xtream re-add) preserve single playlist ID
    @Test
    fun futureUpgradesAndReAddsPreserveSinglePlaylistId() = runTest {
        val env = newEnv()
        val p1 = env.providers.add(xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice", password = "pw1"))
        env.providers.syncNow(p1)
        val snapshotBackup = env.backup.create()
        val syncSnap = env.backup.syncSnapshot()

        // Simulate future upgrade lifecycle: recovery + active repair + re-add same account + mirror + restore
        env.recovery.runOnce()
        env.providers.repairActiveProviderIfNeeded()

        val reAdd = env.providers.addOrUpdate(
            xtreamProvider(name = "Matflix TV Updated", url = "https://matflixtv.xyz/player_api.php", username = " alice ", password = "pw2")
        )
        assertFalse(reAdd.createdNew)
        assertEquals(p1, reAdd.id)
        assertNotEquals("pw1", env.db.providerDao().get(p1)!!.password)
        assertEquals("pw2", env.db.providerDao().get(p1)!!.password)

        env.backup.mirror(syncSnap) {}
        env.backup.restore(
            b = snapshotBackup,
            logins = emptyMap(),
            hasLogin = { true },
            message = { it.message ?: "" },
        )

        assertEquals(listOf(p1), env.db.providerDao().all().map { it.id })
        assertEquals(p1, env.providers.activeProviderId.first())
    }

    private class SimulatedProcessCrash(val stage: RecoveryStage) : RuntimeException("Simulated process termination at $stage")

    private suspend fun setupRichDuplicateState(
        env: Env,
        nowMs: Long = 1_770_000_000_000L,
    ): RichDuplicateFixture {
        val expMs = nowMs + 90L * 86_400_000L
        val p1 = env.db.providerDao().insert(
            xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz", username = "alice", password = "secret-password-123", lastSync = 1_000_000L)
        )
        val p2 = env.db.providerDao().insert(
            xtreamProvider(name = "Matflix TV", url = "https://matflixtv.xyz/", username = "alice", password = "secret-password-123", lastSync = 1_060_000L)
        )
        env.providers.syncNow(p1)
        env.providers.syncNow(p2)

        val p1Cats = env.db.categoryDao().allKinds(p1).associateBy { it.remoteId }
        val p2Cats = env.db.categoryDao().allKinds(p2).associateBy { it.remoteId }
        val p1Ch = env.db.channelDao().byProvider(p1).associateBy { it.remoteId }
        val p2Ch = env.db.channelDao().byProvider(p2).associateBy { it.remoteId }

        // Ensure p1 is deterministically selected as canonical via richer user data
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Ch.getValue("101").id, 100L))
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Ch.getValue("102").id, 200L))
        env.db.progressDao().upsert(ProgressEntity(p1, Kind.LIVE, p1Ch.getValue("101").id, 10_000L, 60_000L, updatedAt = 1_000L, completed = false))
        env.db.progressDao().upsert(ProgressEntity(p1, Kind.LIVE, p1Ch.getValue("102").id, 20_000L, 60_000L, updatedAt = 2_000L, completed = false))

        // Duplicate-specific group + settings references + active_provider_id pointing to p2
        val dupGroupId = env.db.customGroupDao().create(p2, "Crash Resume Group")
        env.db.customGroupDao().addChannel(dupGroupId, p2Ch.getValue("102").id)
        env.prefs.edit { it[activeKey] = p2 }
        env.settings.update {
            it.copy(
                playlistOrder = "$p2,$p1",
                lastLiveChannelId = p2Ch.getValue("102").id,
                lastLiveEntryKey = "g$dupGroupId",
                lastGuideCategories = mapOf(p2 to "c${p2Cats.getValue("20").id}"),
                channelAudioDelays = mapOf(channelDelayKey(p2, "102") to 150).encodeChannelDelays(),
                nameGuideChannels = setOf("$p2:102"),
            )
        }

        // Subscriptions on BOTH providers
        val snap = XtreamAccountSnapshot(
            userInfo = XUserInfo(
                username = "alice",
                status = "Active",
                auth = 1,
                expDate = (expMs / 1000L).toString(),
                activeConnections = 1,
                maxConnections = 2,
            ),
            expiryKind = ExpiryKind.TIMESTAMP,
            expiryEpochMs = expMs,
        )
        env.subscriptions.recordServerAccount(p1, "Matflix TV", "alice", snap, serverUrl = "https://matflixtv.xyz")
        env.subscriptions.recordServerAccount(p2, "Matflix TV", "alice", snap, serverUrl = "https://matflixtv.xyz/")

        // Unpacked logo pack ONLY on duplicate p2 (must be preserved onto canonical p1 and matched to p1's channels)
        val dupPackDir = File(env.logoRoot, "$p2/pack1").apply { mkdirs() }
        File(dupPackDir, "BBC One FHD.png").writeBytes(byteArrayOf(1, 2, 3, 4))

        return RichDuplicateFixture(
            canonicalId = p1,
            duplicateId = p2,
            canonicalCh102Id = p1Ch.getValue("102").id,
            canonicalCat20Id = p1Cats.getValue("20").id,
            expMs = expMs,
        )
    }

    private data class RichDuplicateFixture(
        val canonicalId: Long,
        val duplicateId: Long,
        val canonicalCh102Id: Long,
        val canonicalCat20Id: Long,
        val expMs: Long,
    )

    private suspend fun assertFullyReconciled(env: Env, fx: RichDuplicateFixture) {
        val completedKey = booleanPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)
        val journalKey = stringPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_JOURNAL_KEY)

        assertEquals(listOf(fx.canonicalId), env.db.providerDao().all().map { it.id })
        assertEquals(fx.canonicalId, env.prefs.data.first()[activeKey])
        assertEquals(fx.canonicalId, env.providers.activeProviderId.first())

        val s = env.settings.settings.first()
        assertEquals(fx.canonicalId.toString(), s.playlistOrder)
        assertEquals(fx.canonicalCh102Id, s.lastLiveChannelId)
        val migratedGroup = env.db.customGroupDao().all(fx.canonicalId).single { it.name == "Crash Resume Group" }
        assertEquals("g${migratedGroup.id}", s.lastLiveEntryKey)
        assertEquals(mapOf(fx.canonicalId to "c${fx.canonicalCat20Id}"), s.lastGuideCategories)
        assertEquals(mapOf(channelDelayKey(fx.canonicalId, "102") to 150), parseChannelDelays(s.channelAudioDelays))
        assertEquals(setOf("${fx.canonicalId}:102"), s.nameGuideChannels)

        val subs = env.subscriptions.accounts.first()
        assertEquals(setOf(fx.canonicalId), subs.keys)
        assertEquals(fx.expMs, subs.getValue(fx.canonicalId).expiryEpochMs)
        assertTrue(env.subscriptions.pendingRenewals.first().isEmpty())

        // Logo pack moved to canonical, matched to canonical channel, duplicate folder deleted
        assertFalse(File(env.logoRoot, fx.duplicateId.toString()).exists())
        assertTrue(File(env.logoRoot, "${fx.canonicalId}/pack1/BBC One FHD.png").exists())
        val bbcCanonical = env.db.channelDao().byProvider(fx.canonicalId).single { it.remoteId == "101" }
        assertTrue(bbcCanonical.packLogo?.endsWith("BBC One FHD.png") == true)

        // Journal cleared and completion marker written ONLY at the end
        assertFalse(env.recovery.hasPendingJournal())
        assertNull(env.prefs.data.first()[journalKey])
        assertEquals(true, env.prefs.data.first()[completedKey])
    }

    // 15. Crash after writing journal BEFORE Room transaction commits rolls back DB cleanly and recovers on next launch
    @Test
    fun crashAfterJournalWriteBeforeDbCommitRollsBackAndRecoversOnNextLaunch() = runTest {
        var crashOnNext = true
        val env = newEnv(onStageCheckpoint = { stage ->
            if (crashOnNext && stage == RecoveryStage.AFTER_JOURNAL_WRITE_BEFORE_DB_COMMIT) {
                throw SimulatedProcessCrash(stage)
            }
        })
        val fx = setupRichDuplicateState(env)

        // First launch crashes inside Room transaction right after journal write -> Room rolls back, duplicates stay intact
        val firstPass = env.recovery.runOnce()
        assertEquals(1, firstPass.skippedConflicts)
        assertEquals(0, firstPass.groupsConsolidated)
        assertEquals(2, env.db.providerDao().all().size)
        val completedKey = booleanPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)
        assertNotEquals(true, env.prefs.data.first()[completedKey])

        // Simulate next launch with no crash -> consolidates cleanly end-to-end
        crashOnNext = false
        val secondPass = env.recovery.runOnce()
        assertFalse(secondPass.alreadyCompleted)
        assertEquals(1, secondPass.groupsConsolidated)
        assertEquals(1, secondPass.duplicatesRemoved)
        assertFullyReconciled(env, fx)
    }

    // 16. Crash at EVERY post-transaction stage retains durable credential-free journal and resumes idempotently on next launch
    @Test
    fun crashAtEveryPostTransactionStageResumesIdempotentlyOnNextLaunch() = runTest {
        val postTxStages = listOf(
            RecoveryStage.AFTER_DB_COMMIT_BEFORE_POST_TX,
            RecoveryStage.AFTER_ACTIVE_PROVIDER_REMAP,
            RecoveryStage.AFTER_SETTINGS_REMAP,
            RecoveryStage.AFTER_SUBSCRIPTIONS_CONSOLIDATE,
            RecoveryStage.AFTER_LOGO_PACK_CONSOLIDATE,
            RecoveryStage.BEFORE_JOURNAL_CLEAR,
            RecoveryStage.BEFORE_COMPLETION_MARKER,
        )
        val completedKey = booleanPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)
        val journalKey = stringPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_JOURNAL_KEY)

        for (crashStage in postTxStages) {
            val env = newEnv(onStageCheckpoint = { stage ->
                if (stage == crashStage) throw SimulatedProcessCrash(stage)
            })
            val fx = setupRichDuplicateState(env)

            // Launch 1: Room transaction commits (duplicate deleted), then process crashes at crashStage
            var caught: SimulatedProcessCrash? = null
            try {
                env.recovery.runOnce()
            } catch (e: SimulatedProcessCrash) {
                caught = e
            }
            assertEquals("Expected simulated crash at $crashStage", crashStage, caught?.stage)

            // Completion marker MUST NOT be set yet at any pre-completion crash stage
            assertNotEquals("Completion marker prematurely set at $crashStage", true, env.prefs.data.first()[completedKey])

            // Duplicate provider row is already deleted in Room, yet journal preserves all needed mappings without credentials
            assertEquals(listOf(fx.canonicalId), env.db.providerDao().all().map { it.id })
            if (crashStage != RecoveryStage.BEFORE_COMPLETION_MARKER) {
                assertTrue("Pending journal must exist after crash at $crashStage", env.recovery.hasPendingJournal())
                val rawJournal = env.prefs.data.first()[journalKey].orEmpty()
                assertFalse("Journal must NEVER store passwords", rawJournal.contains("secret-password-123"))
                assertFalse("Journal must NEVER store usernames", rawJournal.contains("alice"))
                assertFalse("Journal must NEVER store server URLs", rawJournal.contains("matflixtv.xyz"))
            }

            // Launch 2: Fresh DuplicatePlaylistRecovery instance (simulating new process) resumes and completes reconciliation
            val resumedRecovery = DuplicatePlaylistRecovery(
                db = env.db,
                prefs = env.prefs,
                settings = env.settings,
                providers = env.providers,
                subscriptions = env.subscriptions,
                logoPack = env.logoPack,
            )
            val resumeReport = resumedRecovery.runOnce()
            assertFalse("Resume run at $crashStage must not be skipped as alreadyCompleted", resumeReport.alreadyCompleted)
            if (crashStage != RecoveryStage.BEFORE_COMPLETION_MARKER) {
                assertEquals("Expected 1 resumed journal entry after crash at $crashStage", 1, resumeReport.resumedJournalEntries)
            }
            assertEquals(0, resumeReport.pendingJournalEntries)
            assertFullyReconciled(env, fx)

            // Launch 3: Subsequent launch is a strict no-op
            val thirdReport = resumedRecovery.runOnce()
            assertTrue(thirdReport.alreadyCompleted)
            assertFullyReconciled(env, fx)
        }
    }

    // 17. Replaying unflagged post-transaction steps (e.g., crash after mutation before step flag write) is strictly idempotent
    @Test
    fun replayingUnflaggedPostTransactionStepsIsStrictlyIdempotent() = runTest {
        val env = newEnv()
        val fx = setupRichDuplicateState(env)

        // Complete a normal consolidation first
        val first = env.recovery.runOnce()
        assertEquals(1, first.groupsConsolidated)
        assertFullyReconciled(env, fx)

        // Simulate crash occurring right after all external-state mutations completed, BEFORE step flags or journal clear persisted
        val journalKey = stringPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_JOURNAL_KEY)
        val completedKey = booleanPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)
        val replayEntry = PendingRecoveryJournalEntry(
            canonicalId = fx.canonicalId,
            canonicalName = "Matflix TV",
            duplicateIds = listOf(fx.duplicateId),
            categoryIdMap = mapOf(999L to fx.canonicalCat20Id),
            channelIdMap = mapOf(888L to fx.canonicalCh102Id),
            groupIdMap = emptyMap(),
            activeProviderDone = false,
            settingsDone = false,
            subscriptionsDone = false,
            logoPackDone = false,
        )
        env.prefs.edit { p ->
            p.remove(completedKey)
            p[journalKey] = json.encodeToString(RecoveryJournal.serializer(), RecoveryJournal(pending = listOf(replayEntry)))
        }
        assertTrue(env.recovery.hasPendingJournal())

        val replayReport = env.recovery.runOnce()
        assertEquals(1, replayReport.resumedJournalEntries)
        assertEquals(0, replayReport.pendingJournalEntries)
        assertFullyReconciled(env, fx)
    }

    // 18. Corrupt or unreadable recovery journal is preserved untouched, blocks background work, and never marks complete
    @Test
    fun corruptRecoveryJournalIsPreservedUntouchedBlocksBackgroundWorkAndNeverMarksComplete() = runTest {
        val env = newEnv()
        val journalKey = stringPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_JOURNAL_KEY)
        val completedKey = booleanPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)
        val corruptPayload = """{"pending":[{"canonicalId":42,"broken_truncated_json":"""

        env.prefs.edit { p ->
            p.remove(completedKey)
            p[journalKey] = corruptPayload
        }

        // Fail-closed: background sync, EPG refresh, and recording rules see recovery as pending
        assertTrue("Corrupt journal must be reported as pending", env.recovery.hasPendingJournal())

        val report = env.recovery.runOnce()
        assertTrue("Report must flag corruptJournal", report.corruptJournal)
        assertFalse("Corrupt journal must not report alreadyCompleted", report.alreadyCompleted)
        assertTrue("Corrupt journal must report pendingJournalEntries > 0", report.pendingJournalEntries > 0)

        // Raw corrupt journal must be preserved byte-for-byte untouched and completion marker must NEVER be written
        val prefsAfter = env.prefs.data.first()
        assertEquals(corruptPayload, prefsAfter[journalKey])
        assertNull("Completion marker must never be set while journal is corrupt", prefsAfter[completedKey])
        assertTrue("hasPendingJournal must remain true after halted runOnce", env.recovery.hasPendingJournal())

        // Blank journal string is also treated as corrupt (never silently treated as empty)
        env.prefs.edit { p ->
            p[journalKey] = "   "
        }
        assertTrue("Blank persisted journal must be treated as pending/corrupt", env.recovery.hasPendingJournal())
        val blankReport = env.recovery.runOnce()
        assertTrue(blankReport.corruptJournal)
        assertEquals("   ", env.prefs.data.first()[journalKey])
        assertNull(env.prefs.data.first()[completedKey])
    }

    // 19. Corrupt recovery journal exposes warning state, diagnostics status, and single-session dismissal without altering journal
    @Test
    fun corruptJournalSetsWarningStateDiagnosticsStatusAndSingleSessionDismissalWithoutModifyingJournal() = runTest {
        val env = newEnv()
        val journalKey = stringPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_JOURNAL_KEY)
        val completedKey = booleanPreferencesKey(DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)
        val corruptPayload = """{"pending":[not_valid_json"""

        env.prefs.edit { p ->
            p.remove(completedKey)
            p[journalKey] = corruptPayload
        }

        // Initially clean before runOnce / check
        assertEquals("CORRUPT_JOURNAL_ATTENTION_REQUIRED", env.recovery.diagnosticsStatus())
        assertTrue(env.recovery.corruptJournalDetected.value)
        assertFalse(env.recovery.warningDismissedThisSession.value)

        // Diagnostics formatting includes the redacted maintenance status
        val diagText = com.matflixtv.app.data.support.formatPerformanceDiagnostics(
            com.matflixtv.app.data.support.PerformanceSnapshot(
                heapUsedMb = 64,
                heapMaxMb = 256,
                ramAvailMb = 512,
                ramTotalMb = 2048,
                lowMemory = false,
                internalFreeMb = 1024,
                coilMemUsedMb = 8,
                coilMemMaxMb = 64,
                coilDiskUsedMb = 12,
                timeshiftCacheMb = 0,
                trimCount = 0,
                lastTrimLevel = null,
                searchIndexEntries = 0,
                searchVodQueries = 0,
                stremioAddonEntries = 0,
                stremioResultEntries = 0,
                unifiedVodGroups = 0,
                betterPostersImdb = 0,
                betterPostersUrls = 0,
                vodPosterFallback = 0,
                homeEpgResolutions = 0,
                homeEpgJsonEntries = 0,
                keptPreviewBitmaps = 0,
                catalogueSyncBusy = false,
                epgRefreshBusy = false,
                invalidatedStremioAccounts = 0,
                player = null,
                playlistRecoveryStatus = env.recovery.diagnosticsStatus(),
            ),
        )
        assertTrue(
            "Expected diagnostics output to include CORRUPT_JOURNAL_ATTENTION_REQUIRED, got:\n$diagText",
            diagText.contains("Playlist recovery: CORRUPT_JOURNAL_ATTENTION_REQUIRED"),
        )

        // Dismissing the session modal prevents repeat display within the session while keeping corrupt status visible
        env.recovery.dismissCorruptJournalWarning()
        assertTrue(env.recovery.warningDismissedThisSession.value)
        assertTrue(env.recovery.corruptJournalDetected.value)

        // Raw corrupt journal remains byte-for-byte untouched and completion marker is still absent
        assertEquals(corruptPayload, env.prefs.data.first()[journalKey])
        assertNull(env.prefs.data.first()[completedKey])
    }

    @Test
    fun recoveryConsolidatesCatchUpProgressAndRemapsDeletedRecordingTombstones() = runTest {
        val env = newEnv()
        val p1 = env.db.providerDao().insert(xtreamProvider(name = "Matflix Primary", lastSync = 2_000_000L))
        val p2 = env.db.providerDao().insert(xtreamProvider(name = "Matflix Duplicate", lastSync = 1_500_000L))
        env.providers.setActive(p1)
        CatalogueSync(env.db).sync(p1, defaultSource)
        CatalogueSync(env.db).sync(p2, defaultSource)

        val p1Ch1 = env.db.channelDao().byProvider(p1).single { it.remoteId == "101" }.id
        val p1Ch2 = env.db.channelDao().byProvider(p1).single { it.remoteId == "102" }.id
        val p2Ch1 = env.db.channelDao().byProvider(p2).single { it.remoteId == "101" }.id
        val p2Ch2 = env.db.channelDao().byProvider(p2).single { it.remoteId == "102" }.id

        // Give p1 richer user state (favourites) so p1 is deterministically chosen as canonical
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Ch1, addedAt = 1_000L))
        env.db.favouriteDao().add(FavouriteEntity(p1, Kind.LIVE, p1Ch2, addedAt = 1_000L))

        // p1 has older catch-up progress on ch101; p2 has newer catch-up progress on ch101 AND unique catch-up progress on ch102
        env.db.catchUpProgressDao().upsert(
            com.matflixtv.app.data.db.CatchUpProgressEntity(
                providerId = p1, channelId = p1Ch1, donorChannelId = p1Ch1, programmeStart = 10_000L, programmeStop = 46_000L,
                title = "News", channelName = "BBC One FHD", positionMs = 5_000L, durationMs = 36_000L, updatedAt = 1_000L,
            )
        )
        env.db.catchUpProgressDao().upsert(
            com.matflixtv.app.data.db.CatchUpProgressEntity(
                providerId = p2, channelId = p2Ch1, donorChannelId = p2Ch1, programmeStart = 10_000L, programmeStop = 46_000L,
                title = "News", channelName = "BBC One FHD", positionMs = 22_000L, durationMs = 36_000L, updatedAt = 5_000L,
            )
        )
        env.db.catchUpProgressDao().upsert(
            com.matflixtv.app.data.db.CatchUpProgressEntity(
                providerId = p2, channelId = p2Ch2, donorChannelId = p2Ch2, programmeStart = 50_000L, programmeStop = 86_000L,
                title = "Premier League", channelName = "Sky Sports Main Event", positionMs = 18_000L, durationMs = 36_000L, updatedAt = 6_000L,
            )
        )

        // Deleted recording tombstones referencing duplicate provider ID and duplicate channel ID
        env.db.deletedRecordingDao().upsert(
            com.matflixtv.app.data.db.DeletedRecordingEntity(
                fileKey = "server:$p2:99",
                title = "Deleted Server Rec",
                channelId = p2Ch1,
                deletedAt = 7_000L,
            )
        )
        env.db.deletedRecordingDao().upsert(
            com.matflixtv.app.data.db.DeletedRecordingEntity(
                fileKey = "loc:/rec/42.ts",
                title = "Deleted Local Rec",
                channelId = p2Ch2,
                deletedAt = 8_000L,
            )
        )

        val report = env.recovery.runOnce()
        assertEquals(1, report.duplicatesRemoved)
        assertEquals(listOf(p1), env.db.providerDao().all().map { it.id })

        // Verify catch-up progress rows were consolidated onto p1 with newest updatedAt winning and remapped channel IDs
        val mergedProgress = env.db.catchUpProgressDao().all(p1).associateBy { it.channelId to it.programmeStart }
        assertEquals(2, mergedProgress.size)
        assertEquals(22_000L, mergedProgress[p1Ch1 to 10_000L]?.positionMs)
        assertEquals(18_000L, mergedProgress[p1Ch2 to 50_000L]?.positionMs)

        // Verify deleted recording tombstones were preserved and remapped to canonical provider & channel IDs
        val tombstones = env.db.deletedRecordingDao().all().associateBy { it.fileKey }
        assertEquals(p1Ch1, tombstones["server:$p1:99"]?.channelId)
        assertEquals(p1Ch2, tombstones["loc:/rec/42.ts"]?.channelId)
    }
}

