package com.matflixtv.app.data.search

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.MovieEntity
import com.matflixtv.app.data.db.SeriesEntity
import com.matflixtv.app.data.db.insertTestProvider
import com.matflixtv.app.data.model.Kind

@RunWith(RobolectricTestRunner::class)
class SearchRepositoryTest {
    private lateinit var db: AppDatabase
    private lateinit var repo: SearchRepository
    private var p = 0L

    @Before fun setUp() = runTest {
        // Direct executors: Room's invalidation tracker then reports each write before the next line runs.
        db = androidx.room.Room.inMemoryDatabaseBuilder(androidx.test.core.app.ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor { it.run() }.setTransactionExecutor { it.run() }.build()
        repo = SearchRepository(db)
        p = db.insertTestProvider()
    }
    @After fun tearDown() { db.close() }

    private suspend fun cat(kind: Kind, remoteId: String, hidden: Boolean = false): Long {
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = p, kind = kind, remoteId = remoteId, name = remoteId, hidden = hidden)))
        return db.categoryDao().byRemoteIds(p, kind).single { it.remoteId == remoteId }.id
    }

    private suspend fun channels(cat: Long, vararg c: ChannelEntity) = db.channelDao().upsert(c.map { it.copy(providerId = p, categoryId = cat) })
    private fun ch(id: String, name: String, customName: String? = null, number: Int? = null, hidden: Boolean = false) =
        ChannelEntity(providerId = 0, categoryId = null, remoteId = id, name = name, customName = customName, logo = null,
            number = number, hidden = hidden, tvgId = null, streamUrl = "http://x/$id")
    private fun movie(cat: Long, id: String, name: String) =
        MovieEntity(providerId = p, categoryId = cat, remoteId = id, name = name, poster = null, year = null, rating = null, streamUrl = null)

    @Test fun guideSearch() = runTest {
        val news = cat(Kind.LIVE, "news")
        channels(news, ch("1", "BBC One HD"), ch("2", "BBC One SD"), ch("3", "Gone", hidden = true), ch("4", "ITV"))
        val ids = db.channelDao().searchable(p).associate { it.name to it.id }
        val all = db.channelDao().byIds(db.channelDao().searchable(p).map { it.id })
        val src = db.epgDao().insertSource(com.matflixtv.app.data.db.EpgSourceEntity(providerId = p, url = "u", priority = 0, offsetMinutes = 60))
        val itvCh = all.single { it.name == "ITV" }.id
        db.epgDao().upsertLinks(listOf(
            com.matflixtv.app.data.db.EpgLinkEntity(ids.getValue("BBC One HD"), src, "bbc1", false),
            com.matflixtv.app.data.db.EpgLinkEntity(ids.getValue("BBC One SD"), src, "bbc1", false), // same guide: listed once
            com.matflixtv.app.data.db.EpgLinkEntity(itvCh, src, "itv", false),
        ))
        val h = 3_600_000L
        val now = 100 * h
        fun prog(key: String, title: String, start: Long, stop: Long) = com.matflixtv.app.data.db.ProgrammeEntity(sourceId = src,
            epgChannelKey = com.matflixtv.app.data.db.ProgrammeEntity.key(src, key), start = start, stop = stop, title = title, desc = null, episodeNum = null, icon = null)
        db.programmeDao().insertAll(listOf(
            prog("bbc1", "Doctor Who", now + 5 * h, now + 6 * h),
            prog("bbc1", "Doctor Who", now - 3 * h, now - 2 * h), // ended (2 h ago, +1 h offset: still ended)
            prog("bbc1", "Doctor Who", now - h - h / 2, now - h / 2), // +1 h offset: on now
            prog("itv", "Doctor Foster", now + h, now + 2 * h),
            prog("itv", "100% Doctor Who", now + 2 * h, now + 3 * h),
        ))
        val r = repo.guide(p, emptyList(), "doctor who", now)
        assertEquals(listOf(now - h / 2 to "BBC One HD", now + 3 * h to "ITV", now + 6 * h to "BBC One HD"), r.map { it.p.start to it.ch.name })
        assertEquals(listOf("100% Doctor Who"), repo.guide(p, emptyList(), "100%", now).map { it.p.title }) // % is literal, not a wildcard
    }

    @Test fun hiddenExcluded() = runTest {
        val shown = cat(Kind.LIVE, "news")
        val gone = cat(Kind.LIVE, "gone", hidden = true)
        channels(shown, ch("1", "BBC News"), ch("2", "BBC Hidden", hidden = true), ch("4", "#### BBC ####"))
        channels(gone, ch("3", "BBC In Hidden Cat"))
        val mShown = cat(Kind.MOVIE, "films")
        val mGone = cat(Kind.MOVIE, "hiddenfilms", hidden = true)
        db.movieDao().upsert(listOf(movie(mShown, "m1", "BBC Film"), movie(mGone, "m2", "BBC Secret")))
        val r = repo.universal(p, emptyList(), "bbc")
        assertEquals(listOf("BBC News"), r.channels.items.map { it.name })
        assertEquals(listOf("BBC Film"), r.movies.items.map { it.name })
        assertEquals(0, r.series.total)
    }

    @Test fun eitherNameMatches() = runTest {
        channels(cat(Kind.LIVE, "uk"), ch("1", "UK: BBC ONE ᴴᴰ", customName = "Beeb"))
        assertEquals(1, repo.universal(p, listOf("UK:"), "beeb").channels.total)
        assertEquals(1, repo.universal(p, listOf("UK:"), "hd").channels.total)
        assertEquals(0, repo.universal(p, listOf("UK:"), "itv").channels.total)
    }

    @Test fun capAndTotal() = runTest {
        val c = cat(Kind.MOVIE, "all")
        db.movieDao().upsert((1..60).map { movie(c, "m$it", "Minecraft %02d".format(it)) })
        val r = repo.universal(p, emptyList(), "minecraft")
        assertEquals(50, r.movies.items.size)
        assertEquals(60, r.movies.total)
        assertEquals("Minecraft 01", r.movies.items.first().name)
        assertTrue(repo.universal(p, emptyList(), "   ").movies.items.isEmpty())
    }

    @Test fun moviesFromEveryPlaylistGiven() = runTest {
        val q = db.insertTestProvider("plex")
        db.categoryDao().upsert(listOf(CategoryEntity(providerId = q, kind = Kind.MOVIE, remoteId = "1", name = "Films")))
        val qc = db.categoryDao().byRemoteIds(q, Kind.MOVIE).single().id
        db.movieDao().upsert(listOf(movie(cat(Kind.MOVIE, "all"), "m1", "Alien"), movie(qc, "x1", "Aliens").copy(providerId = q)))
        assertEquals(listOf("Alien"), repo.universal(p, emptyList(), "alien").movies.items.map { it.name }) // default: this playlist only
        assertEquals(listOf("Alien", "Aliens"), repo.universal(p, emptyList(), "alien", vod = { listOf(p, q) }).movies.items.map { it.name })
    }

    @Test fun inCategoryScoped() = runTest {
        val a = cat(Kind.SERIES, "a")
        val b = cat(Kind.SERIES, "b")
        db.seriesDao().upsert(listOf(
            SeriesEntity(providerId = p, categoryId = a, remoteId = "s1", name = "Doctor Who", poster = null, year = null, rating = null),
            SeriesEntity(providerId = p, categoryId = b, remoteId = "s2", name = "Doctor Foster", poster = null, year = null, rating = null),
        ))
        assertEquals(listOf("Doctor Who"), repo.inCategory(p, Kind.SERIES, a, "doctor").map { it.name })
        assertEquals(listOf("Doctor Foster", "Doctor Who"), repo.inCategory(p, Kind.SERIES, null, "doctor").map { it.name })
        assertTrue(repo.inCategory(p, Kind.SERIES, null, "").isEmpty())
    }

    @Test fun cacheRebuildsWhenStripOrSyncChanges() = runTest {
        val c = cat(Kind.LIVE, "uk")
        channels(c, ch("1", "UK: Sky News"), ch("2", "UK: Sky Sports"))
        assertEquals(2, repo.universal(p, emptyList(), "sky").channels.total)
        val sports = db.channelDao().byProvider(p).single { it.remoteId == "2" }.id
        db.channelDao().setHidden(sports, true)
        assertEquals(listOf("UK: Sky News"), repo.universal(p, emptyList(), "sky").channels.items.map { it.name })
        // Rename: the new shown name is found at once.
        db.channelDao().setCustomName(db.channelDao().byProvider(p).single { it.remoteId == "1" }.id, "Rolling")
        assertEquals(1, repo.universal(p, emptyList(), "rolling").channels.total)
        // Strip "UK:": the shown names now start with "sky", so they rank alphabetically with "Sky Zebra".
        db.channelDao().setCustomName(db.channelDao().byProvider(p).single { it.remoteId == "1" }.id, null)
        db.channelDao().setHidden(sports, false)
        channels(c, ch("3", "Sky Zebra"))
        db.providerDao().setLastSync(p, 1) // a new channel only arrives by a sync
        assertEquals(listOf("3", "1", "2"), repo.universal(p, emptyList(), "sky").channels.items.map { it.remoteId })
        assertEquals(listOf("1", "2", "3"), repo.universal(p, listOf("UK:"), "sky").channels.items.map { it.remoteId })
    }

    @Test fun catchUpSearch() = runTest { // #75
        val c = cat(Kind.LIVE, "news")
        channels(c, ch("1", "One HD"), ch("2", "One SD").copy(archiveDays = 2), ch("3", "Two"))
        val ids = db.channelDao().searchable(p).associate { it.name to it.id }
        val src = db.epgDao().insertSource(com.matflixtv.app.data.db.EpgSourceEntity(providerId = p, url = "u", priority = 0))
        fun link(n: String, x: String) = com.matflixtv.app.data.db.EpgLinkEntity(ids.getValue(n), src, x, false)
        db.epgDao().upsertLinks(listOf(link("One HD", "one"), link("One SD", "one"), link("Two", "two")))
        assertEquals(listOf("one" to 2), db.epgDao().archiveDays(src).map { it.id to it.days })
        val h = 3_600_000L
        val now = 1000 * h
        fun prog(key: String, start: Long) = com.matflixtv.app.data.db.ProgrammeEntity(sourceId = src, epgChannelKey = com.matflixtv.app.data.db.ProgrammeEntity.key(src, key),
            start = start, stop = start + h, title = "Doctor Who", desc = null, episodeNum = null, icon = null)
        // Over and in the archive; on now; too old for 2 days; on a channel without catch-up.
        db.programmeDao().insertAll(listOf(prog("one", now - 5 * h), prog("one", now - 3 * h), prog("one", now - h / 2), prog("one", now - 60 * h), prog("two", now - 5 * h)))
        assertEquals(listOf(now - 3 * h to "One SD", now - 5 * h to "One SD"), repo.past(p, emptyList(), "doctor", now).map { it.p.start to it.ch.name })
    }

    @Test fun inCategoryPageHydratesProgressivelyWithoutPermanentTruncation() = runTest {
        val action = cat(Kind.MOVIE, "action")
        val drama = cat(Kind.MOVIE, "drama")
        db.movieDao().upsert(
            (1..120).map { i ->
                movie(if (i <= 90) action else drama, "m$i", "Batman %03d".format(i))
            }
        )

        val page1 = repo.inCategoryPage(listOf(p), Kind.MOVIE, null, "batman", limit = 50)
        assertEquals(50, page1.items.size)
        assertEquals(120, page1.total)
        assertEquals("Batman 001", page1.items.first().name)
        assertEquals("Batman 050", page1.items.last().name)

        // Growing the limit hydrates only the newly requested batch while preserving exact ranked prefix order.
        val page2 = repo.inCategoryPage(listOf(p), Kind.MOVIE, null, "batman", limit = 100)
        assertEquals(100, page2.items.size)
        assertEquals(120, page2.total)
        assertEquals(page1.items.map { it.id }, page2.items.take(50).map { it.id })
        assertEquals("Batman 100", page2.items.last().name)

        // All 120 matches remain reachable (no permanent truncation).
        val page3 = repo.inCategoryPage(listOf(p), Kind.MOVIE, null, "batman", limit = 150)
        assertEquals(120, page3.items.size)
        assertEquals(120, page3.total)
        assertEquals("Batman 120", page3.items.last().name)

        // Category-scoped search stays strictly limited to that category and also supports paging.
        val scopedPage1 = repo.inCategoryPage(listOf(p), Kind.MOVIE, drama, "batman", limit = 10)
        assertEquals(10, scopedPage1.items.size)
        assertEquals(30, scopedPage1.total)
        assertTrue(scopedPage1.items.all { it.categoryId == drama })

        // Inserting a new movie invalidates both the index and the cached paged query immediately.
        db.movieDao().upsert(listOf(movie(action, "m0", "Batman 000")))
        val refreshed = repo.inCategoryPage(listOf(p), Kind.MOVIE, null, "batman", limit = 50)
        assertEquals(121, refreshed.total)
        assertEquals("Batman 000", refreshed.items.first().name)
    }
}

