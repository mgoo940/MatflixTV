package com.matflixtv.app.data.backup

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.FavouriteEntity
import com.matflixtv.app.data.db.ProgressEntity
import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.db.inMemoryDb
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.repo.CatalogueSync
import com.matflixtv.app.data.repo.FakeSource
import com.matflixtv.app.data.repo.ProviderRepository
import com.matflixtv.app.data.repo.channel
import com.matflixtv.app.data.repo.live
import com.matflixtv.app.data.settings.HeaderSize
import com.matflixtv.app.data.sync.decodeHistory
import com.matflixtv.app.data.sync.encodeHistory
import com.matflixtv.app.data.settings.PlayerClock
import com.matflixtv.app.data.settings.SettingsRepository
import com.matflixtv.app.data.settings.ThemeId
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.settings.TopMenuStyle
import com.matflixtv.app.data.settings.TopMenuDim

@RunWith(RobolectricTestRunner::class)
class BackupTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dbs = mutableListOf<AppDatabase>()

    @After fun tearDown() { dbs.forEach { it.close() } }

    private val catalogue = FakeSource(
        movieList = listOf(com.matflixtv.app.data.model.Movie("m1", null, "Film", null, null, null, "http://h/movie/m1.mp4")),
        seriesList = listOf(com.matflixtv.app.data.model.Series("s1", null, "Show", null, null, null)),
        liveCats = listOf(live("5", "UK| News"), live("6", "UK| Sport")),
        channels = listOf(channel("1", "BBC One", cat = "5"), channel("2", "Sky News", cat = "5"), channel("3", "Sky Sports", cat = "6")),
        epg = listOf("http://h/xmltv.php?username=alice-user&password=s3cret-pw"),
    )

    private class Env(val db: AppDatabase, val providers: ProviderRepository, val settings: SettingsRepository, val backup: BackupRepository)

    private fun TestScope.env(source: FakeSource = catalogue): Env {
        val db = inMemoryDb().also { dbs += it }
        val prefs = PreferenceDataStoreFactory.create(scope = backgroundScope) { java.io.File(tmp.newFolder(), "s.preferences_pb") }
        val providers = ProviderRepository(db, CatalogueSync(db), { source }, prefs)
        val settings = SettingsRepository(prefs)
        return Env(db, providers, settings, BackupRepository(db, settings, providers))
    }

    private fun xtream() = ProviderEntity(
        name = "Main", type = ProviderType.XTREAM, url = "http://h", username = "alice-user", password = "s3cret-pw",
        userAgent = "UA", streamFormat = StreamFormat.TS, epgOverrideUrls = emptyList(), lastSync = null, nameStrip = "UK|",
    )

    /** Provider synced, News hidden and sorted after Sport, a group, a favourite, a user EPG source, custom settings. */
    private suspend fun Env.customise(): Long {
        val p = providers.add(xtream())
        providers.syncNow(p)
        val cats = db.categoryDao().all(p, Kind.LIVE).associateBy { it.remoteId }
        db.categoryDao().update(cats.getValue("5").copy(hidden = true, sortOrder = 2))
        db.categoryDao().update(cats.getValue("6").copy(sortOrder = 1, pinned = true))
        val ch = db.channelDao().byProvider(p).associateBy { it.remoteId }
        val g = db.customGroupDao().create(p, "Mine")
        db.customGroupDao().addChannel(g, ch.getValue("3").id)
        db.customGroupDao().addChannel(g, ch.getValue("1").id)
        db.customGroupDao().setPlacement(g, com.matflixtv.app.data.db.GroupPlacement.TOP)
        db.favouriteDao().add(FavouriteEntity(p, Kind.LIVE, ch.getValue("2").id, 1))
        val movie = db.movieDao().byProvider(p).single().id
        val show = db.seriesDao().byProvider(p).single().id
        db.progressDao().upsert(ProgressEntity(p, Kind.MOVIE, movie, 90_000, 7_200_000, 10, false))
        db.progressDao().upsert(ProgressEntity(p, Kind.SERIES, show, 0, 3_000_000, 20, true, "e1"))
        db.progressDao().upsert(ProgressEntity(p, Kind.SERIES, show, 45_000, 3_000_000, 30, false, "e2"))
        providers.addEpgSource(p, "http://guide/uk.xml", "UK guide")
        db.providerDao().setCategoryStrip(p, "UK|")
        db.epgDao().sources(p).first().let { db.epgDao().setOffset(it.id, 60) }
        settings.update { it.copy(theme = ThemeId.LIQUID_GLASS, confirmExit = false, epgDaysToKeep = 3, zapLeftRight = true, backToFullScreen = true, showChannelNumbers = true, themeDark = true, clock24h = false, playerClock = PlayerClock.LIVE, liveSubtitlesOn = true, headerSize = HeaderSize.SMALL, previewFade = false, vodTwoRows = true,
                showDate = false, themeLooks = mapOf("CELESTIAL_GLASS" to "TEAL;true;7;MEDIUM;false"), guidesOff = setOf("https://g/ie1.xml.gz")) }
        return p
    }

    private suspend fun Env.snapshot(p: Long): List<Any> {
        val ch = db.channelDao().byProvider(p).associate { it.id to it.remoteId }
        val groupId = db.customGroupDao().observe(p).first().single().id
        return listOf(
            db.categoryDao().all(p, Kind.LIVE).map { Triple(it.remoteId, it.hidden, it.sortOrder to it.pinned) },
            db.customGroupDao().observe(p).first().map { it.name to it.placement },
            db.customGroupDao().observeChannels(groupId).first().map { it.remoteId },
            db.favouriteDao().list(p, Kind.LIVE).map { ch[it.itemId] },
            db.epgDao().sources(p).map { Triple(it.url, it.name, it.offsetMinutes) },
            db.progressDao().all(p).map { r ->
                val remote = if (r.kind == Kind.MOVIE) db.movieDao().byProvider(p).single { it.id == r.itemId }.remoteId
                else db.seriesDao().byProvider(p).single { it.id == r.itemId }.remoteId
                listOf(r.kind, remote, r.episode, r.positionMs, r.durationMs, r.updatedAt, r.completed)
            },
            db.providerDao().get(p)!!.nameStrip,
            db.providerDao().get(p)!!.categoryStrip,
            settings.settings.first().copy(lastLiveChannelId = null),
        )
    }

    @Test fun roundTripKeepsEverything() = runTest {
        val a = env()
        val p = a.customise()
        a.settings.update { it.copy(lastLiveChannelId = 99, subtitlesOn = true, subtitleLanguage = "fr") }
        val json = encodeBackup(a.backup.create())

        val b = env()
        val decoded = decodeBackup(json)
        val result = b.backup.restorePlaylist(decoded.playlists.single(), "alice-user", "s3cret-pw") {}
        b.backup.restoreSettings(decoded.settings)

        val q = b.db.providerDao().all().single()
        assertEquals("alice-user", q.username)
        assertEquals(a.snapshot(p), b.snapshot(q.id))
        assertEquals(null, b.settings.settings.first().lastLiveChannelId)
        assertEquals(true, b.settings.settings.first().subtitlesOn)
        assertEquals("fr", b.settings.settings.first().subtitleLanguage)
        assertEquals(0, result.skipped)
        assertTrue(result.applied > 0)
    }

    @Test fun progressMapsToNewLocalIds() = runTest {
        val a = env()
        a.customise()
        val decoded = decodeBackup(encodeBackup(a.backup.create()))
        assertEquals(3, decoded.playlists.single().progress.size)

        val b = env()
        // A throwaway provider first, so the restored rows get different local ids from the original ones.
        b.providers.add(xtream().copy(name = "Other")).also { b.providers.syncNow(it) }
        b.backup.restorePlaylist(decoded.playlists.single(), "alice-user", "s3cret-pw") {}
        val q = b.db.providerDao().all().last().id
        val movie = b.db.movieDao().byProvider(q).single().id
        val show = b.db.seriesDao().byProvider(q).single().id
        val rows = b.db.progressDao().all(q).map { Triple(it.kind, it.itemId, it.episode) }.toSet()
        assertEquals(setOf(Triple(Kind.MOVIE, movie, ""), Triple(Kind.SERIES, show, "e1"), Triple(Kind.SERIES, show, "e2")), rows)
        assertTrue(b.db.progressDao().all(q).single { it.episode == "e2" }.let { it.positionMs == 45_000L && !it.completed })
    }

    @Test fun oldBackupWithoutProgressStillDecodes() {
        val json = """{"version": 1, "playlists": [{"name": "P", "type": "XTREAM", "url": "http://h", "userAgent": null, "streamFormat": "TS",
            "nameStrip": "", "epgSources": [], "categories": [], "groups": [], "favourites": []}], "settings": {}}"""
        assertEquals(emptyList<BProgress>(), decodeBackup(json).playlists.single().progress)
    }

    @Test fun channelOrderRoundTrips() = runTest {
        val a = env()
        val p = a.providers.add(xtream()).also { a.providers.syncNow(it) }
        val ch = a.db.channelDao().byProvider(p).associateBy { it.remoteId }
        a.db.channelDao().setSortOrder(ch.getValue("2").id, 0)
        a.db.channelDao().setSortOrder(ch.getValue("1").id, 1)
        val decoded = decodeBackup(encodeBackup(a.backup.create()))
        assertEquals(listOf(BChannelOrder("5", listOf("2", "1"))), decoded.playlists.single().channelOrder)

        val b = env()
        b.providers.add(xtream().copy(name = "Other")).also { b.providers.syncNow(it) }
        b.backup.restorePlaylist(decoded.playlists.single(), "alice-user", "s3cret-pw") {}
        val q = b.db.providerDao().all().last().id
        val cat = b.db.categoryDao().all(q, Kind.LIVE).first { it.remoteId == "5" }
        assertEquals(listOf("2", "1"), b.db.channelDao().allByCategory(cat.id).map { it.remoteId })
        assertEquals(listOf(0, 1), b.db.channelDao().allByCategory(cat.id).map { it.sortOrder })
        val sport = b.db.categoryDao().all(q, Kind.LIVE).first { it.remoteId == "6" }
        assertEquals(listOf<Int?>(null), b.db.channelDao().allByCategory(sport.id).map { it.sortOrder })
    }

    @Test fun topMenuRoundTrips() {
        val s = AppSettings(topMenuOrder = listOf("SETTINGS", "LIVE"), topMenuNames = mapOf("LIVE" to "TV Guide = now"), topMenuHidden = setOf("SPORTS"),
            topMenuStyle = TopMenuStyle.ICON, topMenuDim = TopMenuDim.STRONG, topMenuOpenOnHighlight = true, homeHidden = setOf("sport"), homeOrder = listOf("recent", "sport"))
        val back = decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null)
        assertEquals(listOf(s.topMenuOrder, s.topMenuNames, s.topMenuHidden, s.topMenuStyle, s.topMenuDim, s.topMenuOpenOnHighlight, s.homeHidden, s.homeOrder),
            listOf(back.topMenuOrder, back.topMenuNames, back.topMenuHidden, back.topMenuStyle, back.topMenuDim, back.topMenuOpenOnHighlight, back.homeHidden, back.homeOrder))
    }

    @Test fun oldBackupWithoutTopMenuStillDecodes() {
        val d = AppSettings()
        val back = decodeBackup("""{"version": 1, "playlists": [], "settings": {}}""").settings.toAppSettings(null)
        assertEquals(listOf(d.topMenuOrder, d.topMenuNames, d.topMenuHidden, d.topMenuStyle, d.topMenuDim, d.topMenuOpenOnHighlight, d.homeHidden),
            listOf(back.topMenuOrder, back.topMenuNames, back.topMenuHidden, back.topMenuStyle, back.topMenuDim, back.topMenuOpenOnHighlight, back.homeHidden))
    }

    @Test fun channelWidthRestoresAndOldWideNamesReadAsXLarge() {
        val s = AppSettings().copy(channelWidth = com.matflixtv.app.data.settings.ChannelWidth.SMALL)
        assertEquals(s.channelWidth, decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).channelWidth)
        val old = decodeBackup("""{"version": 1, "playlists": [], "settings": {"wideGuideNames": true}}""").settings.toAppSettings(null)
        assertEquals(com.matflixtv.app.data.settings.ChannelWidth.XLARGE, old.channelWidth)
    }

    @Test fun oldBackupWithoutChannelOrderStillDecodes() {
        val json = """{"version": 1, "playlists": [{"name": "P", "type": "XTREAM", "url": "http://h", "userAgent": null, "streamFormat": "TS",
            "nameStrip": "", "epgSources": [], "categories": [], "groups": [], "favourites": []}], "settings": {}}"""
        assertEquals(emptyList<BChannelOrder>(), decodeBackup(json).playlists.single().channelOrder)
    }

    @Test fun restoreOntoSameProviderUpdatesInPlace() = runTest {
        val a = env()
        val p = a.customise()
        val backup = a.backup.create()
        a.db.categoryDao().setHidden(a.db.categoryDao().all(p, Kind.LIVE).first { it.remoteId == "5" }.id, false)
        a.backup.restorePlaylist(backup.playlists.single(), "alice-user", "s3cret-pw") {}
        assertEquals(1, a.db.providerDao().all().size)
        assertTrue(a.db.categoryDao().all(p, Kind.LIVE).first { it.remoteId == "5" }.hidden)
        assertEquals(1, a.db.customGroupDao().observe(p).first().size)
    }

    @Test fun noCredentialsInJson() = runTest {
        val a = env()
        a.customise()
        val json = encodeBackup(a.backup.create())
        assertFalse(json, "alice-user" in json)
        assertFalse(json, "s3cret-pw" in json)
        assertFalse(json, "\"username\"" in json)
        assertFalse(json, "\"password\"" in json)
    }

    @Test fun m3uLoginStaysOutOfTheBackupAndComesBackOnRestore() = runTest {
        val m3u = "http://h/get.php?username=alice-user&password=s3cret-pw&type=m3u_plus"
        val a = env()
        a.providers.add(xtream().copy(type = ProviderType.M3U, url = m3u, username = null, password = null))
        val json = encodeBackup(a.backup.create())
        assertFalse(json, "alice-user" in json)
        assertFalse(json, "s3cret-pw" in json)
        val pl = a.backup.create().playlists.single()
        assertTrue(com.matflixtv.app.data.backup.needsLogin(pl))
        val b = env()
        b.backup.restorePlaylist(pl, "alice-user", "s3cret-pw") {}
        assertEquals(m3u, b.db.providerDao().all().single().url)
    }

    @Test fun newerVersionRejected() {
        val e = assertThrows(BackupException::class.java) {
            decodeBackup("""{"version": ${BACKUP_VERSION + 1}, "playlists": [], "settings": {}}""")
        }
        assertEquals("This backup was made by a newer version of the app", e.message)
    }

    @Test fun garbageRejected() {
        val e = assertThrows(BackupException::class.java) { decodeBackup("not json {") }
        assertEquals("Not a readable backup file", e.message)
        assertThrows(BackupException::class.java) { decodeBackup("""{"hello": 1}""") }
    }

    @Test fun restoreSkipsMissingRemoteIds() = runTest {
        val b = env()
        val playlist = BPlaylist(
            name = "Other", type = "XTREAM", url = "http://h", userAgent = null, streamFormat = "TS", nameStrip = "",
            epgSources = emptyList(),
            categories = listOf(BCategory("LIVE", "gone1", hidden = true, sortOrder = 1, pinned = false),
                BCategory("LIVE", "gone2", hidden = false, sortOrder = 2, pinned = true)),
            groups = listOf(BGroup("G", 0, listOf("gone3"))),
            favourites = listOf(BFavourite("LIVE", "gone4")),
        )
        val result = b.backup.restorePlaylist(playlist, "u", "p") {}
        assertEquals(RestoreResult(applied = 0, skipped = 4), result)
        val p = b.db.providerDao().all().single().id
        assertTrue(b.db.categoryDao().all(p, Kind.LIVE).none { it.hidden })
    }

    @Test fun guideSettingsSurviveBackup() {
        val s = com.matflixtv.app.data.settings.AppSettings(guideRows = 7, multiLineGuide = true, logoCountries = setOf("spain"))
        val back = decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null)
        assertEquals(7, back.guideRows); assertTrue(back.multiLineGuide); assertEquals(setOf("spain"), back.logoCountries)
    }

    @Test fun skipStepsSurviveBackup() { // #202
        val s = com.matflixtv.app.data.settings.AppSettings(skipForwardS = 10, skipBackS = 5, mediaKeysSkip = true)
        val back = decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null)
        assertEquals(Triple(10, 5, true), Triple(back.skipForwardS, back.skipBackS, back.mediaKeysSkip))
    }

    @Test fun liveBadgeSwitchSurvivesBackup() {
        val s = com.matflixtv.app.data.settings.AppSettings(showLiveBadge = false)
        assertFalse(decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).showLiveBadge)
    }

    @Test fun overlayRecentsSwitchSurvivesBackup() {
        val s = com.matflixtv.app.data.settings.AppSettings(showOverlayRecents = false)
        assertFalse(decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).showOverlayRecents)
    }

    @Test fun categoryCountsSwitchSurvivesBackup() {
        val s = com.matflixtv.app.data.settings.AppSettings(showCategoryCounts = false)
        assertFalse(decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).showCategoryCounts)
    }

    @Test fun navHintsSwitchSurvivesBackup() {
        val s = com.matflixtv.app.data.settings.AppSettings(showNavHints = false)
        assertFalse(decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).showNavHints)
    }

    @Test fun catchUpCategorySwitchSurvivesBackup() {
        val s = com.matflixtv.app.data.settings.AppSettings(showCatchUpCategory = false)
        assertFalse(decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).showCatchUpCategory)
    }

    @Test fun guideOrderWithoutUserSourcesSurvivesBackup() {
        val order = listOf(com.matflixtv.app.data.settings.GuideKind.OPEN_SOURCE, com.matflixtv.app.data.settings.GuideKind.PLAYLIST)
        val s = com.matflixtv.app.data.settings.AppSettings(guideOrder = order)
        assertEquals(order, decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null).guideOrder)
    }

    @Test fun oldBackupGuideOrderGainsUserSources() {
        val g = com.matflixtv.app.data.settings.GuideKind.entries.associateBy { it.name }
        val old = BSettings(guideOrder = listOf("PLAYLIST", "OPEN_SOURCE"), guideKinds = null)
        assertEquals(listOf(g["PLAYLIST"], g["USER"], g["OPEN_SOURCE"]), old.toAppSettings(null).guideOrder)
    }

    @Test fun backupHasRecordingSettingsButNoSmbPassword() {
        val s = com.matflixtv.app.data.settings.AppSettings(recordingOn = true, smbServer = "nas-box", smbUser = "me", smbPassword = "s3cretpw", endLateMin = 10)
        val json = encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))
        assertTrue("nas-box" in json); assertFalse("s3cretpw" in json)
        val back = decodeBackup(json).settings.toAppSettings(null)
        assertEquals(s.copy(smbPassword = ""), back)
    }

    @Test fun mirrorReplacesUserDataKeepsCatalogueAndLocalSettings() = runTest {
        val a = env()
        val p = a.customise()
        val snap = a.backup.syncSnapshot()
        assertEquals(listOf(com.matflixtv.app.data.sync.SLogin("alice-user", "s3cret-pw")), snap.logins)
        val wire = com.matflixtv.app.data.sync.decodeSnapshot(com.matflixtv.app.data.sync.encodeSnapshot(snap))

        val b = env()
        val q = b.providers.add(xtream().copy(password = "old-pw")).also { b.providers.syncNow(it) }
        val gone = b.providers.add(xtream().copy(name = "Gone", url = "http://g")).also { b.providers.syncNow(it) }
        val ch = b.db.channelDao().byProvider(q).associateBy { it.remoteId }
        b.db.favouriteDao().add(FavouriteEntity(q, Kind.LIVE, ch.getValue("3").id, 5))
        b.db.customGroupDao().create(q, "Old")
        b.db.channelDao().setSortOrder(ch.getValue("3").id, 0)
        b.settings.update { it.copy(backupFolder = "/x", lastLiveChannelId = 7) }
        val synced = b.db.providerDao().get(q)!!.lastSync

        b.backup.mirror(wire) {}

        assertEquals(listOf(q), b.db.providerDao().all().map { it.id })
        assertEquals("s3cret-pw", b.db.providerDao().get(q)!!.password)
        assertEquals(synced, b.db.providerDao().get(q)!!.lastSync) // no re-download
        assertTrue(b.db.providerDao().get(gone) == null)
        assertEquals(listOf<Int?>(null), b.db.channelDao().byProvider(q).filter { it.remoteId == "3" }.map { it.sortOrder })
        assertEquals("/x", b.settings.settings.first().backupFolder)
        assertEquals(7L, b.settings.settings.first().lastLiveChannelId)
        b.settings.update { it.copy(backupFolder = null) }
        assertEquals(a.snapshot(p), b.snapshot(q))
    }

    /** #22: a follower must hide, rename and merge channels as the master does, and drop its own such edits. */
    @Test fun mirrorCarriesPerChannelEditsAndMergeSettings() = runTest {
        val a = env()
        val p = a.providers.add(xtream()).also { a.providers.syncNow(it) }
        val ach = a.db.channelDao().byProvider(p).associateBy { it.remoteId }
        a.db.channelDao().setHidden(ach.getValue("2").id, true)
        a.db.channelDao().setCustomName(ach.getValue("1").id, "BBC 1")
        a.db.channelDao().setEpgOffset(ach.getValue("1").id, 30)
        com.matflixtv.app.data.repo.ChannelMerge.merge(a.db, ach.getValue("3"), ach.getValue("1"))
        a.settings.update { it.copy(mergeChannels = !it.mergeChannels, removeNameSymbols = !it.removeNameSymbols) }
        val snap = com.matflixtv.app.data.sync.decodeSnapshot(com.matflixtv.app.data.sync.encodeSnapshot(a.backup.syncSnapshot()))

        val b = env()
        val q = b.providers.add(xtream()).also { b.providers.syncNow(it) }
        b.db.channelDao().byProvider(q).single { it.remoteId == "3" }.let { b.db.channelDao().setHidden(it.id, true); b.db.channelDao().setCustomName(it.id, "Mine") }
        b.backup.mirror(snap) {}

        val bch = b.db.channelDao().byProvider(q).associateBy { it.remoteId }
        assertEquals(listOf("2"), bch.values.filter { it.hidden }.map { it.remoteId })
        assertEquals("BBC 1", bch.getValue("1").customName)
        assertEquals(30, bch.getValue("1").epgOffsetMinutes)
        assertEquals(null, bch.getValue("3").customName)
        assertEquals(bch.getValue("1").id, bch.getValue("3").mergedInto)
        assertTrue(bch.getValue("1").mergeHead)
        val sa = a.settings.settings.first(); val sb = b.settings.settings.first()
        assertEquals(sa.mergeChannels to sa.removeNameSymbols, sb.mergeChannels to sb.removeNameSymbols)
    }

    /** #62: a follower gets the master's web logos and hand-picked or removed guides (its own are replaced). */
    @Test fun mirrorCarriesLogosAndHandPickedGuides() = runTest {
        val a = env()
        val p = a.providers.add(xtream()).also { a.providers.syncNow(it) }
        a.providers.addEpgSource(p, "http://guide/uk.xml", "UK guide")
        val ach = a.db.channelDao().byProvider(p).associateBy { it.remoteId }
        val asrc = a.db.epgDao().sources(p).associateBy { it.url }
        a.db.channelDao().setCustomLogo(ach.getValue("1").id, "https://logos/bbc1.png")
        a.db.channelDao().setCustomLogo(ach.getValue("2").id, "/storage/emulated/0/Download/sky.png") // a file: stays home
        a.db.epgDao().upsertLinks(listOf(
            com.matflixtv.app.data.db.EpgLinkEntity(ach.getValue("1").id, asrc.getValue(catalogue.epg.single()).id, "bbc1.uk", manual = true),
            com.matflixtv.app.data.db.EpgLinkEntity(ach.getValue("2").id, asrc.getValue("http://guide/uk.xml").id, "sky.news", manual = true),
            com.matflixtv.app.data.db.EpgLinkEntity.noGuide(ach.getValue("3").id)))
        val json = com.matflixtv.app.data.sync.encodeSnapshot(a.backup.syncSnapshot())
        assertFalse(json.contains("s3cret-pw".let { "password=$it" })) // the own guide travels as own:0, not its address

        val b = env()
        val q = b.providers.add(xtream()).also { b.providers.syncNow(it) }
        b.db.channelDao().byProvider(q).single { it.remoteId == "3" }.let {
            b.db.epgDao().upsertLinks(listOf(com.matflixtv.app.data.db.EpgLinkEntity(it.id, b.db.epgDao().sources(q).first().id, "mine", manual = true)))
        }
        b.backup.mirror(com.matflixtv.app.data.sync.decodeSnapshot(json)) {}

        val bch = b.db.channelDao().byProvider(q).associateBy { it.remoteId }
        val bsrc = b.db.epgDao().sources(q).associate { it.id to it.url }
        assertEquals("https://logos/bbc1.png", bch.getValue("1").customLogo)
        assertEquals(null, bch.getValue("2").customLogo)
        val links = b.db.epgDao().links(q).filter { it.manual }.associateBy { it.channelId }
        assertEquals(catalogue.epg.single() to "bbc1.uk", links.getValue(bch.getValue("1").id).let { bsrc[it.sourceId] to it.xmltvId })
        assertEquals("http://guide/uk.xml" to "sky.news", links.getValue(bch.getValue("2").id).let { bsrc[it.sourceId] to it.xmltvId })
        assertTrue(links.getValue(bch.getValue("3").id).isNoGuide)
    }

    @Test fun mirrorAddsNewPlaylistWithItsLogin() = runTest {
        val a = env()
        a.customise()
        val b = env()
        b.backup.mirror(a.backup.syncSnapshot()) {}
        val q = b.db.providerDao().all().single()
        assertEquals("alice-user" to "s3cret-pw", q.username to q.password)
        assertTrue(q.lastSync != null)
    }

    /** A fresh box: the switched-off playlist comes first in the backup, but isn't the one in use afterwards. */
    @Test fun restoreReportsStagesAndNeverEndsOnASwitchedOffPlaylist() = runTest {
        val a = env()
        a.customise()
        val main = a.backup.create().playlists.single()
        val off = main.copy(name = "Off", url = "http://off", enabled = false)
        val broken = main.copy(name = "Broken", url = "http://localhost")
        val b = env()
        val prefs = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope = backgroundScope) { java.io.File(tmp.newFolder(), "r.preferences_pb") }
        val providers = ProviderRepository(b.db, CatalogueSync(b.db), { p -> if (p.url == "http://localhost") throw java.io.IOException("refused") else catalogue }, prefs)
        val names = mutableListOf<String>(); val stages = mutableListOf<com.matflixtv.app.data.repo.SyncStage>()
        val login = "u" to "p"
        val r = BackupRepository(b.db, b.settings, providers).restore(a.backup.create().copy(playlists = listOf(off, main, broken, main.copy(name = "Left out", url = "http://left"))),
            mapOf(0 to login, 1 to login, 2 to login), { false }, { it.message.orEmpty() }, { names += it.name }, { stages += it })
        assertEquals(listOf("Off", "Main", "Broken"), names)
        assertEquals(listOf("Broken (refused)"), r.failed)
        assertEquals("Main", b.db.providerDao().get(providers.activeProviderId.first()!!)!!.name)
        assertTrue(stages.any { it is com.matflixtv.app.data.repo.SyncStage.Loaded })
        assertEquals(ThemeId.LIQUID_GLASS, b.settings.settings.first().theme)
    }

    @Test fun countryCountsAreLiveChannelsPerCountry() = runTest {
        val a = env()
        val p = a.customise()
        val rows = a.db.categoryDao().countryCounts(p)
        assertEquals(a.db.channelDao().byProvider(p).count { it.categoryId != null }, rows.sumOf { it.channels })
        assertEquals(a.db.categoryDao().observeAllKinds(p).first().map { it.country }.toSet(), rows.map { it.country }.toSet())
        a.db.categoryDao().setHiddenForNoCountry(p, true)
        rows.mapNotNull { it.country }.takeIf { it.isNotEmpty() }?.let { a.db.categoryDao().setHiddenForCountries(p, it, true) }
        assertTrue(a.db.categoryDao().countryCounts(p).all { it.hidden })
    }

    @Test fun mirrorSkipsAPlaylistThatCantDownload() = runTest {
        val a = env()
        a.customise()
        val snap = a.backup.syncSnapshot()
        val broken = snap.backup.playlists.single().copy(name = "Local", url = "http://localhost")
        val two = snap.copy(backup = snap.backup.copy(playlists = listOf(broken) + snap.backup.playlists), logins = listOf(null) + snap.logins)
        val b = env()
        val prefs = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope = backgroundScope) { java.io.File(tmp.newFolder(), "f.preferences_pb") }
        val providers = ProviderRepository(b.db, CatalogueSync(b.db), { p -> if (p.url == "http://localhost") throw java.io.IOException("refused") else catalogue }, prefs)
        val r = BackupRepository(b.db, b.settings, providers).mirror(two) {}
        assertEquals(listOf("Main"), b.db.providerDao().all().map { it.name })
        assertEquals(1, r.added.size)
        assertTrue(r.failed.single(), r.failed.single().startsWith("Local"))
    }

    @Test fun mirrorMovesOffARemovedActivePlaylistToTheMastersOne() = runTest {
        val a = env()
        val main = a.customise()
        val other = a.providers.add(xtream().copy(name = "Other", url = "http://o")).also { a.providers.syncNow(it) }
        a.providers.setActive(main)
        val snap = a.backup.syncSnapshot()
        assertEquals(snap.backup.playlists.indexOfFirst { it.name == "Main" }, snap.active)

        val b = env()
        val gone = b.providers.add(xtream().copy(name = "Gone", url = "http://g")).also { b.providers.syncNow(it) }
        b.providers.setActive(gone)
        b.backup.mirror(snap) {}
        assertEquals("Main", b.db.providerDao().get(b.providers.activeProviderId.first()!!)!!.name)

        // A follower's own choice stands while that playlist is still there.
        val o = b.db.providerDao().all().first { it.name == "Other" }.id
        b.providers.setActive(o)
        b.backup.mirror(snap) {}
        assertEquals(o, b.providers.activeProviderId.first())
        assertTrue(other > 0)
    }

    @Test fun mirrorSaysWhetherTheGuideMatchingInputsChanged() = runTest {
        val a = env()
        a.customise()
        val snap = a.backup.syncSnapshot()
        val b = env()
        assertTrue(b.backup.mirror(snap) {}.guideChanged)
        assertFalse(b.backup.mirror(snap) {}.guideChanged)
        // A change that doesn't touch matching (theme) needs no rematch; the guide order does.
        val themed = snap.copy(backup = snap.backup.copy(settings = snap.backup.settings.copy(themeDark = false)))
        assertFalse(b.backup.mirror(themed) {}.guideChanged)
        val reordered = snap.copy(backup = snap.backup.copy(settings = snap.backup.settings.copy(guideKinds = snap.backup.settings.guideKinds!!.reversed())))
        assertTrue(b.backup.mirror(reordered) {}.guideChanged)
    }

    /** A follower and its master: what was watched goes both ways, and the newer position stands on both. */
    @Test fun watchHistoryGoesBothWaysAndTheNewerOneStands() = runTest {
        val master = env(); val p = master.customise()
        val follower = env(); follower.backup.mirror(master.backup.syncSnapshot()) {}
        val q = follower.db.providerDao().all().single().id
        suspend fun Env.channelId(p: Long, remote: String) = db.channelDao().byProvider(p).single { it.remoteId == remote }.id
        suspend fun Env.film(p: Long) = db.progressDao().all(p).single { it.kind == Kind.MOVIE }
        suspend fun Env.recents(p: Long) = db.recentDao().observe(p).first().map { it.remoteId }

        // Watched further on the follower, and two channels there; the master watched one later, and an episode.
        follower.db.progressDao().upsert(follower.film(q).copy(positionMs = 200_000, updatedAt = 100))
        follower.db.recentDao().record(q, follower.channelId(q, "3"), 100)
        follower.db.recentDao().record(q, follower.channelId(q, "1"), 110)
        master.db.recentDao().record(p, master.channelId(p, "1"), 50)
        master.db.recentDao().record(p, master.channelId(p, "2"), 120)
        master.db.progressDao().upsert(master.db.progressDao().all(p).single { it.episode == "e2" }.copy(positionMs = 60_000, updatedAt = 130))

        master.backup.mergeHistory(decodeHistory(encodeHistory(follower.backup.history(0))))
        follower.backup.mergeHistory(decodeHistory(encodeHistory(master.backup.history(0))))

        for ((e, id) in listOf(master to p, follower to q)) {
            assertEquals(200_000L, e.film(id).positionMs)
            assertEquals(60_000L, e.db.progressDao().all(id).single { it.episode == "e2" }.positionMs)
            assertEquals(listOf("2", "1", "3"), e.recents(id))
        }
        // An older master's snapshot (it knows nothing of history) no longer puts an old position back.
        follower.db.progressDao().upsert(follower.film(q).copy(positionMs = 300_000, updatedAt = 200))
        follower.backup.mirror(master.backup.syncSnapshot()) {}
        assertEquals(300_000L, follower.film(q).positionMs)
        // Only what is new since the last exchange is sent, so a title removed on the master isn't brought back by the follower.
        assertEquals(listOf(300_000L), follower.backup.history(150).flatMap { it.progress }.map { it.positionMs })
        // Watching alone leaves the rest of the snapshot as it was: no full copy on the follower.
        assertTrue(master.backup.syncSnapshot(withProgress = false).backup.playlists.all { it.progress.isEmpty() })
    }

    /** Two boxes over HTTP: paired, then a film watched on the follower is on the master as soon as the follower leaves the app. */
    @Test fun aFollowerSendsItsHistoryWhenTheAppIsLeft() = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        suspend fun until(what: String, ok: suspend () -> Boolean) = try { kotlinx.coroutines.withTimeout(15_000) { while (!ok()) kotlinx.coroutines.delay(20) } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("never: $what") }
        fun box(): Pair<Env, com.matflixtv.app.data.sync.SyncManager> {
            val db = inMemoryDb().also { dbs += it }
            val prefs = PreferenceDataStoreFactory.create(scope = scope) { java.io.File(tmp.newFolder(), "s.preferences_pb") }
            val providers = ProviderRepository(db, CatalogueSync(db), { catalogue }, prefs)
            val settings = SettingsRepository(prefs)
            val env = Env(db, providers, settings, BackupRepository(db, settings, providers))
            return env to com.matflixtv.app.data.sync.SyncManager(context, prefs, env.backup, {}, scope, lan = { java.net.InetAddress.getLoopbackAddress() })
        }
        try {
            val (master, m) = box(); val p = master.customise()
            val (follower, f) = box()
            m.setRole(com.matflixtv.app.data.sync.SyncRole.MASTER); m.start(); until("serving") { m.served != null }
            f.setRole(com.matflixtv.app.data.sync.SyncRole.FOLLOWER)
            assertTrue(f.hello(m.served!!)); until("code") { m.pairing.value != null }
            assertTrue(f.pair(m.served!!, m.pairing.value!!.code, pullNow = false))
            f.pull()
            assertEquals(null, f.problem.value)
            val q = follower.db.providerDao().all().single().id
            assertEquals("positions come with the history, not the snapshot", 3, follower.db.progressDao().all(q).size)

            val film = follower.db.progressDao().all(q).single { it.kind == Kind.MOVIE }
            val now = System.currentTimeMillis()
            follower.db.progressDao().upsert(film.copy(positionMs = 1_234_000, updatedAt = now))
            follower.db.recentDao().record(q, follower.db.channelDao().byProvider(q).single { it.remoteId == "3" }.id, now)
            f.onBackground(null)
            until("the master has the film") { master.db.progressDao().all(p).single { it.kind == Kind.MOVIE }.positionMs == 1_234_000L }
            until("the master has the channel") { master.db.recentDao().observe(p).first().map { it.remoteId } == listOf("3") }

            // Watched on the master: the next pull brings it, though nothing else changed.
            master.db.progressDao().upsert(master.db.progressDao().all(p).single { it.kind == Kind.MOVIE }.copy(positionMs = 2_000_000, updatedAt = now + 1_000))
            f.pull()
            assertEquals(2_000_000L, follower.db.progressDao().all(q).single { it.kind == Kind.MOVIE }.positionMs)

            // Removed on the follower: it stays removed, until it's watched again on the master.
            val old = follower.db.progressDao().all(q).single { it.kind == Kind.MOVIE }
            follower.db.progressDao().delete(q, old.kind, old.itemId, old.episode); follower.db.recentDao().deleteAll()
            f.pull()
            assertTrue(follower.db.progressDao().all(q).none { it.kind == Kind.MOVIE })
            assertTrue(follower.db.recentDao().all(q).isEmpty())
            master.db.progressDao().upsert(master.db.progressDao().all(p).single { it.kind == Kind.MOVIE }.copy(positionMs = 2_500_000, updatedAt = now + 2_000))
            f.pull()
            assertEquals(2_500_000L, follower.db.progressDao().all(q).single { it.kind == Kind.MOVIE }.positionMs)
            m.setRole(com.matflixtv.app.data.sync.SyncRole.OFF); until("stopped") { m.served == null }
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }

    @Test fun aRenamedCategoryKeepsItsNameThroughARefreshABackupAndASync() = runTest {
        val a = env(); val p = a.customise()
        val cat = a.db.categoryDao().allKinds(p).first { it.kind == Kind.LIVE && !it.hidden }
        suspend fun Env.shown() = categoryDaoRow(cat.remoteId).let { com.matflixtv.app.data.catalogue.categoryName(it, emptyList()) }
        a.db.categoryDao().setCustomName(cat.id, "Mine")
        a.providers.syncNow(p)
        assertEquals("Mine", a.shown())
        assertEquals("the provider's name stays, for languages and hide rules", cat.name, a.categoryDaoRow(cat.remoteId).name)
        val rail = com.matflixtv.app.data.repo.RailRepository(a.db).rail(p).first()
        assertTrue("$rail", rail.any { it.entry.title == "Mine" })

        val b = env(); b.backup.restore(decodeBackup(encodeBackup(a.backup.create())), mapOf(0 to ("alice-user" to "s3cret-pw")), { false }, { it.message.orEmpty() })
        assertEquals("Mine", b.shown())

        val f = env(); f.backup.mirror(a.backup.syncSnapshot()) {}
        assertEquals("Mine", f.shown())
        a.db.categoryDao().setCustomName(cat.id, null) // an empty name: the provider's again, here and on the follower
        f.backup.mirror(a.backup.syncSnapshot()) {}
        assertEquals(cat.name, a.shown()); assertEquals(cat.name, f.shown())
    }
    private suspend fun Env.categoryDaoRow(remoteId: String) =
        db.providerDao().all().flatMap { db.categoryDao().allKinds(it.id) }.single { it.kind == Kind.LIVE && it.remoteId == remoteId }

    @Test fun historyOfAnotherLoginOrAnUnknownPlaylistIsLeftOut() = runTest {
        val a = env(); a.customise()
        val b = env()
        b.providers.add(xtream().copy(username = "bob-user")).also { b.providers.syncNow(it) }
        b.backup.mergeHistory(a.backup.history(0))
        assertTrue(b.db.progressDao().all(b.db.providerDao().all().single().id).isEmpty())
    }

    /** #159: three logins on one Xtream server stayed one playlist after a restore or a sync. */
    @Test fun sameServerDifferentLoginsStaySeparate() = runTest {
        val a = env()
        a.providers.add(xtream())
        a.providers.add(xtream().copy(name = "Second", username = "bob-user", password = "pw2"))
        a.providers.add(xtream().copy(name = "Third", username = "cat-user", password = "pw3"))
        val backup = decodeBackup(encodeBackup(a.backup.create()))

        val b = env()
        b.backup.restore(backup, backup.playlists.indices.associateWith { i -> listOf("alice-user" to "s3cret-pw", "bob-user" to "pw2", "cat-user" to "pw3")[i] }, { false }, { it.message.orEmpty() })
        assertEquals(setOf("alice-user", "bob-user", "cat-user"), b.db.providerDao().all().mapNotNull { it.username }.toSet())

        val c = env()
        c.backup.mirror(a.backup.syncSnapshot()) {}
        assertEquals(listOf("Main", "Second", "Third"), c.db.providerDao().all().map { it.name }.sorted())
        c.backup.mirror(a.backup.syncSnapshot()) {}
        assertEquals(3, c.db.providerDao().all().size)
    }

    @Test fun autoLibrarySettingsRoundTrip() {
        val s = AppSettings().copy(vodTrending = false, vodAutoLibrary = true, vodAutoLibraryAll = false)
        val back = decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null)
        assertEquals(Triple(false, true, false), Triple(back.vodTrending, back.vodAutoLibrary, back.vodAutoLibraryAll))
    }

    @Test fun lastChannelOnStartModeRoundTripsAndLegacyBooleanRestores() {
        for (mode in com.matflixtv.app.data.settings.LastChannelOnStart.entries) {
            val s = AppSettings(lastChannelOnStart = mode)
            val back = decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null)
            assertEquals(mode, back.lastChannelOnStart)
        }
        val legacyOn = decodeBackup("""{"version": 1, "playlists": [], "settings": {"lastChannelOnStart": true}}""").settings.toAppSettings(null)
        val legacyOff = decodeBackup("""{"version": 1, "playlists": [], "settings": {"lastChannelOnStart": false}}""").settings.toAppSettings(null)
        val missingBoth = decodeBackup("""{"version": 1, "playlists": [], "settings": {}}""").settings.toAppSettings(null)
        assertEquals(com.matflixtv.app.data.settings.LastChannelOnStart.FULL_SCREEN, legacyOn.lastChannelOnStart)
        assertEquals(com.matflixtv.app.data.settings.LastChannelOnStart.OFF, legacyOff.lastChannelOnStart)
        assertEquals(com.matflixtv.app.data.settings.LastChannelOnStart.HOME_PREVIEW, missingBoth.lastChannelOnStart)
        assertEquals(com.matflixtv.app.data.settings.GuideChannelDisplay.BOTH, missingBoth.guideDisplay)
        assertFalse(missingBoth.showChannelNumbers)
        assertFalse(missingBoth.removeVodTitlePrefixes)
        assertFalse(missingBoth.mediaServerUpdateOnStart)
        assertTrue(missingBoth.numberKeysForChannels)
        assertTrue(missingBoth.remoteButtons.isEmpty())
    }

    @Test fun manualBackupOptInIncludesCredentialsWhileAutomaticBackupExcludesThem() = runTest {
        val m3u = "http://h/get.php?username=m3u-user&password=m3u-pw&type=m3u_plus"
        val a = env()
        a.customise()
        a.providers.add(xtream().copy(name = "M3U", type = ProviderType.M3U, url = m3u, username = null, password = null))

        // Default / automatic backup must NEVER include credentials
        val autoJson = encodeBackup(a.backup.create())
        assertFalse(autoJson, "alice-user" in autoJson)
        assertFalse(autoJson, "s3cret-pw" in autoJson)
        assertFalse(autoJson, "m3u-user" in autoJson)
        assertFalse(autoJson, "m3u-pw" in autoJson)
        assertTrue(decodeBackup(autoJson).playlists.none { hasEmbeddedLogin(it) })

        // Explicit manual opt-in includes Xtream and M3U logins and restores without manual login prompts
        val manualBackup = a.backup.create(includeCredentials = true)
        val manualJson = encodeBackup(manualBackup)
        assertTrue("alice-user" in manualJson)
        assertTrue("s3cret-pw" in manualJson)
        assertTrue("m3u-user" in manualJson)
        assertTrue("m3u-pw" in manualJson)

        val decoded = decodeBackup(manualJson)
        assertTrue(decoded.playlists.all { hasEmbeddedLogin(it) })
        val b = env()
        val res = b.backup.restore(decoded, emptyMap(), { false }, { it.message.orEmpty() })
        assertTrue("expected no restore failures: ${res.failed}", res.failed.isEmpty())
        val restoredXtream = b.db.providerDao().all().single { it.type == ProviderType.XTREAM }
        val restoredM3u = b.db.providerDao().all().single { it.type == ProviderType.M3U }
        assertEquals("alice-user" to "s3cret-pw", restoredXtream.username to restoredXtream.password)
        assertEquals(m3u, restoredM3u.url)
    }

    @Test fun v131SettingsRoundTripThroughBackup() {
        val s = AppSettings(
            showChannelNumbers = true,
            numberKeysForChannels = false,
            remoteButtons = "183=LAST_CHANNEL,8=MOVIES",
            removeVodTitlePrefixes = true,
            mediaServerUpdateOnStart = true,
        )
        val back = decodeBackup(encodeBackup(Backup(playlists = emptyList(), settings = BSettings.of(s)))).settings.toAppSettings(null)
        assertTrue(back.showChannelNumbers)
        assertFalse(back.numberKeysForChannels)
        assertEquals("183=LAST_CHANNEL,8=MOVIES", back.remoteButtons)
        assertTrue(back.removeVodTitlePrefixes)
        assertTrue(back.mediaServerUpdateOnStart)
    }
}
