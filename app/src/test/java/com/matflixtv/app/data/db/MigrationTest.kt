package com.matflixtv.app.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    private val DB = "migration-test"

    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    @Test fun v11ToV14AddsContentOffWithoutTheV13Index() {
        helper.createDatabase(DB, 11).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip) VALUES (1,'p','XTREAM','http://x','u','pw',NULL,'TS','',NULL,'','')")
        }
        helper.runMigrationsAndValidate(DB, 14, true, AppDatabase.MIGRATION_11_14).use { db ->
            db.query("SELECT name, contentOff FROM provider").use { c -> c.moveToFirst(); assertEquals("p", c.getString(0)); assertEquals("", c.getString(1)) }
        }
    }

    @Test fun v1ToV2KeepsRowsAndAddsColumns() {
        helper.createDatabase(DB, 1).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync) VALUES (1,'p','XTREAM','http://x','u','pw',NULL,'TS','',NULL)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned) VALUES (1,1,'LIVE','10','UK| News',3,1,0,0)")
            db.execSQL("INSERT INTO epg_source (id,providerId,url,priority,offsetMinutes,lastFetched) VALUES (1,1,'http://e',0,60,NULL)")
        }
        helper.runMigrationsAndValidate(DB, 2, true).use { db ->
            db.query("SELECT hidden, sortOrder, country FROM category").use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)); assertEquals(3, c.getInt(1)); assertTrue(c.isNull(2)) }
            db.query("SELECT nameStrip, username FROM provider").use { c -> c.moveToFirst(); assertEquals("", c.getString(0)); assertEquals("u", c.getString(1)) }
            db.query("SELECT offsetMinutes, name, lastStatus FROM epg_source").use { c -> c.moveToFirst(); assertEquals(60, c.getInt(0)); assertTrue(c.isNull(1)); assertTrue(c.isNull(2)) }
        }
    }

    @Test fun v2ToV3KeepsRowsAndAddsColumns() {
        helper.createDatabase(DB, 2).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip) VALUES (1,'p','XTREAM','http://x','u','pw',NULL,'TS','',NULL,'')")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,country) VALUES (1,1,'LIVE','10','UK| News',3,1,0,0,'GB')")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,customName,logo,customLogo,number,customNumber,hidden,tvgId,epgChannelId,epgOffsetMinutes,streamUrl) VALUES (1,1,1,'101','BBC',NULL,'l.png','mine.png',1,NULL,0,NULL,NULL,NULL,'http://s')")
            db.execSQL("INSERT INTO epg_source (id,providerId,url,priority,offsetMinutes,lastFetched,name,lastStatus) VALUES (1,1,'http://e',0,60,NULL,NULL,NULL)")
        }
        helper.runMigrationsAndValidate(DB, 3, true).use { db ->
            db.query("SELECT customLogo, packLogo, builtinLogo FROM channel").use { c -> c.moveToFirst(); assertEquals("mine.png", c.getString(0)); assertTrue(c.isNull(1)); assertTrue(c.isNull(2)) }
            db.query("SELECT origin, offsetMinutes FROM epg_source").use { c -> c.moveToFirst(); assertEquals("PLAYLIST", c.getString(0)); assertEquals(60, c.getInt(1)) }
        }
    }

    @Test fun v4ToV5AddsColumns() {
        helper.createDatabase(DB, 4).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip) VALUES (1,'p','XTREAM','http://x','u','pw',NULL,'TS','',NULL,'UK|')")
            db.execSQL("INSERT INTO custom_group (id,providerId,name,sortOrder) VALUES (1,1,'Mine',0)")
        }
        helper.runMigrationsAndValidate(DB, 5, true).use { db ->
            db.query("SELECT name, placement FROM custom_group").use { c -> c.moveToFirst(); assertEquals("Mine", c.getString(0)); assertEquals("NORMAL", c.getString(1)) }
            db.query("SELECT nameStrip, categoryStrip FROM provider").use { c -> c.moveToFirst(); assertEquals("UK|", c.getString(0)); assertEquals("", c.getString(1)) }
        }
    }

    @Test fun v3ToV4AddsCountIndexesAndKeepsRows() {
        helper.createDatabase(DB, 3).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip) VALUES (1,'p','XTREAM','http://x','u','pw',NULL,'TS','',NULL,'')")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,country) VALUES (1,1,'MOVIE','10','Films',0,0,0,0,NULL)")
            db.execSQL("INSERT INTO movie (id,providerId,categoryId,remoteId,name,streamUrl,addedAt) VALUES (1,1,1,'5','Film','http://m',0)")
        }
        helper.runMigrationsAndValidate(DB, 4, true).use { db ->
            db.query("SELECT count(*) FROM movie").use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)) }
            db.query("SELECT name FROM sqlite_master WHERE type='index' AND name IN ('index_movie_providerId_categoryId','index_series_providerId_categoryId')")
                .use { c -> assertEquals(2, c.count) }
        }
    }

    @Test fun v6ToV7AddsRecordingTableAndMaxConnections() {
        helper.createDatabase(DB, 6).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip) VALUES (1,'p','XTREAM','http://x','u','pw',NULL,'TS','',NULL,'','')")
        }
        helper.runMigrationsAndValidate(DB, 7, true).use { db ->
            db.query("SELECT name, maxConnections FROM provider").use { c -> c.moveToFirst(); assertEquals("p", c.getString(0)); assertTrue(c.isNull(1)) }
            db.query("SELECT count(*) FROM recording").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }
    }

    @Test fun v8ToV9AddsFavouriteSortOrder() {
        helper.createDatabase(DB, 8).use { db ->
            db.execSQL("INSERT INTO favourite (providerId,kind,itemId,addedAt) VALUES (1,'LIVE',5,100)")
        }
        helper.runMigrationsAndValidate(DB, 9, true).use { db ->
            db.query("SELECT itemId, addedAt, sortOrder FROM favourite").use { c -> c.moveToFirst(); assertEquals(5, c.getInt(0)); assertEquals(100, c.getInt(1)); assertEquals(0, c.getInt(2)) }
        }
    }

    @Test fun v9ToV10AddsProgressEpisode() {
        helper.createDatabase(DB, 9).use { db ->
            db.execSQL("INSERT INTO progress (providerId,kind,itemId,positionMs,durationMs,updatedAt,completed) VALUES (1,'MOVIE',5,60000,7200000,100,0)")
        }
        helper.runMigrationsAndValidate(DB, 10, true).use { db ->
            db.query("SELECT itemId, positionMs, durationMs, updatedAt, completed, episode FROM progress").use { c ->
                c.moveToFirst(); assertEquals(5, c.getInt(0)); assertEquals(60000, c.getLong(1)); assertEquals(7200000, c.getLong(2))
                assertEquals(100, c.getLong(3)); assertEquals(0, c.getInt(4)); assertEquals("", c.getString(5))
            }
        }
    }

    @Test fun v7ToV8AddsChannelDrm() {
        helper.createDatabase(DB, 7).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip) VALUES (1,'p','M3U','http://x',NULL,NULL,NULL,'TS','',NULL,'','')")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,logo,number,hidden,tvgId,streamUrl) VALUES (1,1,NULL,'r','BBC',NULL,NULL,0,NULL,'http://s')")
        }
        helper.runMigrationsAndValidate(DB, 8, true).use { db ->
            db.query("SELECT name, drmType, drmKey FROM channel").use { c -> c.moveToFirst(); assertEquals("BBC", c.getString(0)); assertTrue(c.isNull(1)); assertTrue(c.isNull(2)) }
        }
    }

    @Test fun v10ToV11AddsChannelSortOrder() {
        helper.createDatabase(DB, 10).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip) VALUES (1,'p','M3U','http://x',NULL,NULL,NULL,'TS','',NULL,'','')")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,logo,number,hidden,tvgId,streamUrl) VALUES (1,1,NULL,'r','BBC',NULL,7,1,NULL,'http://s')")
        }
        helper.runMigrationsAndValidate(DB, 11, true).use { db ->
            db.query("SELECT name, number, hidden, sortOrder FROM channel").use { c ->
                c.moveToFirst(); assertEquals("BBC", c.getString(0)); assertEquals(7, c.getInt(1)); assertEquals(1, c.getInt(2)); assertTrue(c.isNull(3))
            }
        }
    }

    @Test fun v20ToV24SortByIsManualOnlyWhereChannelsWereMoved() {
        helper.createDatabase(DB, 20).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,streamFormat,epgOverrideUrls) VALUES (1,'p','M3U','http://x','TS','')")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned) VALUES (1,1,'LIVE','a','Moved',0,0,0,0)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned) VALUES (2,1,'LIVE','b','Untouched',1,0,0,0)")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl,sortOrder) VALUES (1,1,1,'r1','A',0,'http://s',0)")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl) VALUES (2,1,2,'r2','B',0,'http://s')")
            db.execSQL("INSERT INTO custom_group (id,providerId,name,sortOrder) VALUES (1,1,'Mine',0)")
        }
        helper.runMigrationsAndValidate(DB, 24, true, AppDatabase.MIGRATION_11_14).use { db ->
            db.query("SELECT id, sortBy FROM category ORDER BY id").use { c ->
                c.moveToFirst(); assertEquals("MANUAL", c.getString(1))
                c.moveToNext(); assertEquals("PLAYLIST", c.getString(1))
            }
            db.query("SELECT sortBy FROM custom_group").use { c -> c.moveToFirst(); assertEquals("MANUAL", c.getString(0)) }
        }
    }

    @Test fun v28ToV32KeepsWhatTheUserSetUp() {
        helper.createDatabase(DB, 28).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls) VALUES (1,'p','XTREAM','http://x','u','pw','TS','')")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned) VALUES (1,1,'LIVE','a','News',0,1,0,1)")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl) VALUES (1,1,1,'r1','BBC',0,'http://s')")
            db.execSQL("INSERT INTO favourite (providerId,kind,itemId,addedAt,sortOrder) VALUES (1,'LIVE',1,9,3)")
            db.execSQL("INSERT INTO epg_channel (sourceId,xmltvId,displayName,normalisedName) VALUES (1,'bbc.uk','BBC','bbc')")
            db.execSQL("INSERT INTO epg_link (channelId,sourceId,xmltvId,manual) VALUES (1,1,'bbc.uk',1)")
            db.execSQL("INSERT INTO progress (providerId,kind,itemId,positionMs,durationMs,updatedAt,completed) VALUES (1,'MOVIE',7,1234,9999,1,0)")
            db.execSQL("INSERT INTO recording (id,providerId,channelName,title,scheduledStart,scheduledEnd,status,bytes,positionMs,skipAsked) VALUES (1,1,'BBC','News',1,2,'DONE',5,0,0)")
        }
        helper.runMigrationsAndValidate(DB, 32, true, AppDatabase.MIGRATION_11_14).use { db ->
            fun row(sql: String) = db.query(sql).use { c -> assertEquals(sql, 1, c.count); c.moveToFirst(); (0 until c.columnCount).map { c.getString(it) } }
            assertEquals(listOf("p", "u", "pw"), row("SELECT name, username, password FROM provider"))
            assertEquals(listOf("News", "1", "1", null), row("SELECT name, hidden, pinned, customName FROM category"))
            assertEquals(listOf("BBC", "1"), row("SELECT name, categoryId FROM channel"))
            assertEquals(listOf("1", "3"), row("SELECT itemId, sortOrder FROM favourite"))
            assertEquals(listOf("BBC", null), row("SELECT displayName, genre FROM epg_channel"))
            assertEquals(listOf("bbc.uk", "1", null), row("SELECT xmltvId, manual, fillSourceId FROM epg_link"))
            assertEquals(listOf("1234"), row("SELECT positionMs FROM progress"))
            assertEquals(listOf("News", null, null), row("SELECT title, ruleId, episodeKey FROM recording"))
        }
    }

    @Test fun v32ToV33AddsServerColumns() {
        helper.createDatabase(DB, 32).use { db ->
            db.execSQL("INSERT INTO recording (id,providerId,channelName,title,scheduledStart,scheduledEnd,status,bytes,positionMs,skipAsked) VALUES (1,1,'BBC','News',1,2,'DONE',5,0,0)")
            db.execSQL("INSERT INTO record_rule (id,providerId,text,keyword,channelId,anyChannel,categoryIds) VALUES (1,1,'News',0,1,0,'')")
        }
        helper.runMigrationsAndValidate(DB, 33, true).use { db ->
            db.query("SELECT serverId FROM recording").use { c -> c.moveToFirst(); assertTrue(c.isNull(0)) }
            db.query("SELECT server FROM record_rule").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }
    }

    @Test fun v33ToV34AddsTheTmdbCache() {
        helper.createDatabase(DB, 33).close()
        helper.runMigrationsAndValidate(DB, 34, true).use { db ->
            db.execSQL("INSERT INTO tmdb_score (`key`,score,tmdbId,fetchedAt) VALUES ('MOVIE|heat|1995',8.3,949,1)")
            db.query("SELECT score FROM tmdb_score").use { c -> c.moveToFirst(); assertEquals(8.3, c.getDouble(0), 0.0) }
        }
    }

    @Test fun v35ToV36AddsCatchUpLinkTable() {
        helper.createDatabase(DB, 35).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls) VALUES (1,'p','XTREAM','http://x','u','pw','TS','')")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl,archiveDays) VALUES (1,1,NULL,'r1','BBC One',0,'http://s/1',NULL)")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl,archiveDays) VALUES (2,1,NULL,'r2','BBC One HD',0,'http://s/2',7)")
        }
        helper.runMigrationsAndValidate(DB, 36, true, AppDatabase.MIGRATION_35_36).use { db ->
            db.query("SELECT name FROM provider WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("p", c.getString(0))
            }
            db.query("SELECT count(*) FROM channel").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(2, c.getInt(0))
            }
            db.execSQL("INSERT INTO catchup_link (channelId,providerId,donorChannelId,donorArchiveDays,confidence,updatedAt) VALUES (1,1,2,7,180,1000)")
            db.query("SELECT donorChannelId, donorArchiveDays, confidence FROM catchup_link WHERE channelId = 1").use { c ->
                c.moveToFirst()
                assertEquals(2L, c.getLong(0))
                assertEquals(7, c.getInt(1))
                assertEquals(180, c.getInt(2))
            }
            db.query("SELECT name FROM sqlite_master WHERE type='index' AND name IN ('index_catchup_link_providerId','index_catchup_link_donorChannelId')").use { c ->
                assertEquals(2, c.count)
            }
        }
    }
}

