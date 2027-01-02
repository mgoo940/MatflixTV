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

    @Test fun v36ToV37PreservesAllMatflixDataAndCreatesNewTables() {
        val dbName = "migration-test-36-37-full"
        helper.createDatabase(dbName, 36).use { db ->
            // Playlists: active enabled Xtream + disabled backup playlist with encrypted credentials
            db.execSQL(
                "INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip,maxConnections,contentOff,enabled,catchUpOffsetMinutes) " +
                    "VALUES (1,'Matflix Main','XTREAM','https://matflixtv.xyz','alice','enc:v1:abc123','MatflixUA','TS','https://epg.example/custom.xml',1700000000000,'UK|','VIP|',2,'',1,-5)"
            )
            db.execSQL(
                "INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip,maxConnections,contentOff,enabled,catchUpOffsetMinutes) " +
                    "VALUES (2,'Disabled Backup','XTREAM','https://backup.example','bob','enc:v1:def456',NULL,'HLS','',1699000000000,'','',1,'SERIES',0,0)"
            )
            // Categories (Live, Movie, Series)
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,customName,sortOrder,hidden,locked,pinned,country,sortBy,parentalLock) VALUES (10,1,'LIVE','cat-live','UK Sports','My Sports',1,0,1,1,'GB','MANUAL',1)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,customName,sortOrder,hidden,locked,pinned,country,sortBy,parentalLock) VALUES (11,1,'MOVIE','cat-mov','Action',NULL,2,0,0,0,NULL,'PLAYLIST',0)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,customName,sortOrder,hidden,locked,pinned,country,sortBy,parentalLock) VALUES (12,1,'SERIES','cat-ser','Drama',NULL,3,0,0,0,NULL,'PLAYLIST',0)")
            // Live channels with user customisations (customName, customLogo, customNumber, hidden, parentalLock, epgOffsetMinutes, archiveDays)
            db.execSQL(
                "INSERT INTO channel (id,providerId,categoryId,remoteId,name,customName,logo,customLogo,packLogo,builtinLogo,epgLogo,number,customNumber,hidden,parentalLock,tvgId,epgChannelId,epgOffsetMinutes,streamUrl,drmType,drmKey,sortOrder,mergedInto,archiveDays,catchupSource) " +
                    "VALUES (101,1,10,'ch-101','BBC One','My BBC 1','https://img/bbc.png','https://custom/bbc.png',NULL,NULL,'https://epg/bbc.png',1,101,0,1,'bbc1.uk','bbc1.uk',30,'https://matflixtv.xyz/live/101.ts',NULL,NULL,0,NULL,7,NULL)"
            )
            db.execSQL(
                "INSERT INTO channel (id,providerId,categoryId,remoteId,name,customName,logo,customLogo,packLogo,builtinLogo,epgLogo,number,customNumber,hidden,parentalLock,tvgId,epgChannelId,epgOffsetMinutes,streamUrl,drmType,drmKey,sortOrder,mergedInto,archiveDays,catchupSource) " +
                    "VALUES (102,1,10,'ch-102','BBC One HD',NULL,'https://img/bbc-hd.png',NULL,NULL,NULL,NULL,2,NULL,0,0,'bbc1.uk',NULL,NULL,'https://matflixtv.xyz/live/102.ts',NULL,NULL,1,NULL,NULL,NULL)"
            )
            // Movies, Series, Episodes
            db.execSQL("INSERT INTO movie (id,providerId,categoryId,remoteId,name,poster,year,rating,streamUrl,addedAt) VALUES (201,1,11,'mov-1','Heat','https://img/heat.jpg',1995,8.3,'https://matflixtv.xyz/movie/201.mp4',1700000001000)")
            db.execSQL("INSERT INTO series (id,providerId,categoryId,remoteId,name,poster,year,rating,addedAt) VALUES (301,1,12,'ser-1','Severance','https://img/sev.jpg',2022,8.7,1700000002000)")
            db.execSQL("INSERT INTO episode (id,seriesId,remoteId,season,number,title,plot,thumb,durationSecs,streamUrl) VALUES (401,301,'ep-1',1,1,'Good News About Hell','Plot','https://img/ep1.jpg',3400,'https://matflixtv.xyz/series/401.mp4')")
            // Favourites & Custom Groups
            db.execSQL("INSERT INTO favourite (providerId,kind,itemId,addedAt,sortOrder) VALUES (1,'LIVE',101,1700000003000,1)")
            db.execSQL("INSERT INTO favourite (providerId,kind,itemId,addedAt,sortOrder) VALUES (1,'MOVIE',201,1700000004000,2)")
            db.execSQL("INSERT INTO custom_group (id,providerId,name,sortOrder,placement,sortBy) VALUES (50,1,'Weekend Sport',0,'PINNED','MANUAL')")
            db.execSQL("INSERT INTO custom_group_channel (groupId,channelId,sortOrder) VALUES (50,101,0)")
            // Continue Watching progress & recent channel history
            db.execSQL("INSERT INTO progress (providerId,kind,itemId,episode,positionMs,durationMs,updatedAt,completed) VALUES (1,'MOVIE',201,'',1850000,10200000,1700000005000,0)")
            db.execSQL("INSERT INTO progress (providerId,kind,itemId,episode,positionMs,durationMs,updatedAt,completed) VALUES (1,'SERIES',301,'ep-1',900000,3400000,1700000006000,0)")
            db.execSQL("INSERT INTO recent_channel (providerId,channelId,watchedAt) VALUES (1,101,1700000007000)")
            // Recordings, recording rules, seen episodes
            db.execSQL("INSERT INTO recording (id,providerId,channelId,channelName,title,scheduledStart,scheduledEnd,actualStart,actualEnd,location,status,bytes,positionMs,skipAsked,ruleId,episodeKey,serverId) VALUES (601,1,101,'BBC One','Match of the Day',1700000000000,1700003600000,1700000001000,1700003602000,'/rec/motd.ts','DONE',987654321,120000,0,701,'S01E01',42)")
            db.execSQL("INSERT INTO record_rule (id,providerId,text,keyword,channelId,anyChannel,categoryIds,server) VALUES (701,1,'Match of the Day',0,101,0,'10',0)")
            db.execSQL("INSERT INTO record_seen (ruleId,episode) VALUES (701,'S01E01')")
            // EPG sources, channels, links, catchup_link, reminders, rules, tmdb_score
            db.execSQL("INSERT INTO epg_source (id,providerId,url,priority,offsetMinutes,lastFetched,name,lastStatus,origin,gen) VALUES (801,1,'https://epg.example/guide.xml',0,0,1700000010000,'Main EPG','OK','PLAYLIST',4)")
            db.execSQL("INSERT INTO epg_channel (sourceId,xmltvId,displayName,normalisedName,icon,genre) VALUES (801,'bbc1.uk','BBC One','bbc one','https://epg/bbc.png','News')")
            db.execSQL("INSERT INTO epg_link (channelId,sourceId,xmltvId,manual,fillSourceId,fillXmltvId) VALUES (101,801,'bbc1.uk',1,NULL,NULL)")
            db.execSQL("INSERT INTO catchup_link (channelId,providerId,donorChannelId,donorArchiveDays,confidence,updatedAt) VALUES (102,1,101,7,190,1700000011000)")
            db.execSQL("INSERT INTO reminder (id,channelId,programmeStart,title) VALUES (901,101,1700009000000,'Evening News')")
            db.execSQL("INSERT INTO name_rule (id,providerId,ruleOrder,enabled,type,pattern,replacement) VALUES (951,1,0,1,'REGEX','^UK:\\s*','')")
            db.execSQL("INSERT INTO hide_rule (id,providerId,kind,regex) VALUES (961,1,'LIVE','^XXX')")
            db.execSQL("INSERT INTO tmdb_score (`key`,score,tmdbId,fetchedAt) VALUES ('MOVIE|heat|1995',8.3,949,1700000012000)")
        }

        helper.runMigrationsAndValidate(dbName, 37, true, AppDatabase.MIGRATION_36_37).use { db ->
            fun row(sql: String): List<String?> = db.query(sql).use { c ->
                assertEquals(sql, 1, c.count)
                c.moveToFirst()
                (0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) }
            }
            // Existing playlists, encrypted credentials, enabled/disabled states preserved
            assertEquals(listOf("Matflix Main", "alice", "enc:v1:abc123", "1", "2", "-5"), row("SELECT name, username, password, enabled, maxConnections, catchUpOffsetMinutes FROM provider WHERE id = 1"))
            assertEquals(listOf("Disabled Backup", "bob", "enc:v1:def456", "0", "1", "SERIES"), row("SELECT name, username, password, enabled, maxConnections, contentOff FROM provider WHERE id = 2"))
            // Categories, channels + user customisations, movies, series, episodes
            assertEquals(listOf("UK Sports", "My Sports", "1", "1", "GB", "MANUAL"), row("SELECT name, customName, locked, pinned, country, sortBy FROM category WHERE id = 10"))
            assertEquals(listOf("BBC One", "My BBC 1", "https://custom/bbc.png", "101", "1", "30", "7"), row("SELECT name, customName, customLogo, customNumber, parentalLock, epgOffsetMinutes, archiveDays FROM channel WHERE id = 101"))
            assertEquals(listOf("Heat", "1995"), row("SELECT name, year FROM movie WHERE id = 201"))
            assertEquals(listOf("Severance", "2022"), row("SELECT name, year FROM series WHERE id = 301"))
            assertEquals(listOf("Good News About Hell", "3400"), row("SELECT title, durationSecs FROM episode WHERE id = 401"))
            // Favourites, custom groups, Continue Watching, recent channels
            assertEquals(listOf("101", "1"), row("SELECT itemId, sortOrder FROM favourite WHERE providerId = 1 AND kind = 'LIVE'"))
            assertEquals(listOf("201", "2"), row("SELECT itemId, sortOrder FROM favourite WHERE providerId = 1 AND kind = 'MOVIE'"))
            assertEquals(listOf("Weekend Sport", "PINNED"), row("SELECT name, placement FROM custom_group WHERE id = 50"))
            assertEquals(listOf("101", "0"), row("SELECT channelId, sortOrder FROM custom_group_channel WHERE groupId = 50"))
            assertEquals(listOf("1850000", "10200000"), row("SELECT positionMs, durationMs FROM progress WHERE kind = 'MOVIE' AND itemId = 201"))
            assertEquals(listOf("ep-1", "900000"), row("SELECT episode, positionMs FROM progress WHERE kind = 'SERIES' AND itemId = 301"))
            assertEquals(listOf("101", "1700000007000"), row("SELECT channelId, watchedAt FROM recent_channel WHERE providerId = 1"))
            // Recordings, rules, EPG links, catch-up links, reminders, rules, TMDB cache
            assertEquals(listOf("Match of the Day", "DONE", "42", "120000"), row("SELECT title, status, serverId, positionMs FROM recording WHERE id = 601"))
            assertEquals(listOf("Match of the Day", "0"), row("SELECT text, server FROM record_rule WHERE id = 701"))
            assertEquals(listOf("S01E01"), row("SELECT episode FROM record_seen WHERE ruleId = 701"))
            assertEquals(listOf("Main EPG", "4"), row("SELECT name, gen FROM epg_source WHERE id = 801"))
            assertEquals(listOf("bbc1.uk", "1"), row("SELECT xmltvId, manual FROM epg_link WHERE channelId = 101"))
            assertEquals(listOf("101", "7", "190"), row("SELECT donorChannelId, donorArchiveDays, confidence FROM catchup_link WHERE channelId = 102"))
            assertEquals(listOf("Evening News"), row("SELECT title FROM reminder WHERE id = 901"))
            assertEquals(listOf("^UK:\\s*"), row("SELECT pattern FROM name_rule WHERE id = 951"))
            assertEquals(listOf("^XXX"), row("SELECT regex FROM hide_rule WHERE id = 961"))
            assertEquals(listOf("949"), row("SELECT tmdbId FROM tmdb_score WHERE `key` = 'MOVIE|heat|1995'"))

            // Verify all three new v37 indexes exist
            db.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND name IN (" +
                    "'index_catchup_progress_providerId'," +
                    "'index_catchup_progress_channelId'," +
                    "'index_catchup_progress_updatedAt'" +
                    ")"
            ).use { c -> assertEquals(3, c.count) }

            // Verify new catchup_progress and deleted_recording tables accept writes & FK cascade works
            db.execSQL("PRAGMA foreign_keys=ON")
            db.execSQL(
                "INSERT INTO catchup_progress (providerId,channelId,donorChannelId,programmeStart,programmeStop,title,channelName,positionMs,durationMs,updatedAt,completed) " +
                    "VALUES (1,101,101,1700000000000,1700003600000,'News at Ten','BBC One',1200000,3600000,1700005000000,0)"
            )
            db.execSQL(
                "INSERT INTO deleted_recording (fileKey,title,channelId,deletedAt) " +
                    "VALUES ('server:1:42','Match of the Day',101,1700006000000)"
            )
            assertEquals(listOf("News at Ten", "1200000"), row("SELECT title, positionMs FROM catchup_progress WHERE providerId = 1 AND channelId = 101"))
            assertEquals(listOf("server:1:42", "101"), row("SELECT fileKey, channelId FROM deleted_recording WHERE fileKey = 'server:1:42'"))

            // Deleting provider 1 cascades catchup_progress cleanly
            db.execSQL("DELETE FROM provider WHERE id = 1")
            db.query("SELECT count(*) FROM catchup_progress WHERE providerId = 1").use { c ->
                c.moveToFirst()
                assertEquals(0, c.getInt(0))
            }
        }
    }

    @Test fun multiHopMigrations28To37And35To37PreserveData() {
        val db28 = "migration-test-28-37"
        helper.createDatabase(db28, 28).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls) VALUES (1,'Legacy Matflix','XTREAM','https://legacy.example','user1','enc:legacy','TS','')")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned) VALUES (1,1,'LIVE','c1','UK News',0,0,0,1)")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl) VALUES (1,1,1,'ch1','BBC News',0,'https://legacy.example/1.ts')")
            db.execSQL("INSERT INTO favourite (providerId,kind,itemId,addedAt,sortOrder) VALUES (1,'LIVE',1,100,0)")
            db.execSQL("INSERT INTO progress (providerId,kind,itemId,positionMs,durationMs,updatedAt,completed) VALUES (1,'MOVIE',9,5000,90000,200,0)")
        }
        helper.runMigrationsAndValidate(
            db28, 37, true,
            AppDatabase.MIGRATION_11_14, AppDatabase.MIGRATION_35_36, AppDatabase.MIGRATION_36_37,
        ).use { db ->
            db.query("SELECT name, password FROM provider WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Legacy Matflix", c.getString(0))
                assertEquals("enc:legacy", c.getString(1))
            }
            db.query("SELECT name FROM channel WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("BBC News", c.getString(0))
            }
            db.query("SELECT count(*) FROM catchup_progress").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
            db.query("SELECT count(*) FROM deleted_recording").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }

        val db35 = "migration-test-35-37"
        helper.createDatabase(db35, 35).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls) VALUES (1,'V35 Matflix','XTREAM','https://v35.example','u35','p35','TS','')")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl,archiveDays) VALUES (1,1,NULL,'r1','ITV 1',0,'https://v35.example/1.ts',7)")
        }
        helper.runMigrationsAndValidate(
            db35, 37, true,
            AppDatabase.MIGRATION_35_36, AppDatabase.MIGRATION_36_37,
        ).use { db ->
            db.query("SELECT name, archiveDays FROM channel WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("ITV 1", c.getString(0))
                assertEquals(7, c.getInt(1))
            }
        }
    }

    @Test fun v36ToV37IsIdempotentAndFreshInstallWorksCleanly() {
        val dbName = "migration-test-36-37-idempotent"
        helper.createDatabase(dbName, 36).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls) VALUES (1,'Matflix','XTREAM','https://x','u','p','TS','')")
            db.execSQL("INSERT INTO channel (id,providerId,categoryId,remoteId,name,hidden,streamUrl) VALUES (10,1,NULL,'r10','Sky News',0,'https://x/10.ts')")
        }
        helper.runMigrationsAndValidate(dbName, 37, true, AppDatabase.MIGRATION_36_37).use { db ->
            db.execSQL(
                "INSERT INTO catchup_progress (providerId,channelId,donorChannelId,programmeStart,programmeStop,title,channelName,positionMs,durationMs,updatedAt,completed) " +
                    "VALUES (1,10,10,1000,4000,'Bulletin','Sky News',1500,3000,5000,0)"
            )
            // Re-executing MIGRATION_36_37 on an already-migrated DB must be a safe no-op (IF NOT EXISTS).
            AppDatabase.MIGRATION_36_37.migrate(db)
            db.query("SELECT title, positionMs FROM catchup_progress WHERE providerId = 1 AND channelId = 10").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Bulletin", c.getString(0))
                assertEquals(1500L, c.getLong(1))
            }
        }

        // Fresh v37 Room database creation
        val freshDb = inMemoryDb()
        try {
            kotlinx.coroutines.runBlocking {
                val pId = freshDb.insertTestProvider()
                freshDb.channelDao().upsert(
                    listOf(ChannelEntity(providerId = pId, categoryId = null, remoteId = "c1", name = "BBC", logo = null, number = 1, tvgId = null, streamUrl = "http://x/1"))
                )
                val chId = freshDb.channelDao().byProvider(pId).single().id
                freshDb.catchUpProgressDao().upsert(
                    CatchUpProgressEntity(
                        providerId = pId, channelId = chId, donorChannelId = chId, programmeStart = 10_000L, programmeStop = 46_000L,
                        title = "Show", channelName = "BBC", positionMs = 12_000L, durationMs = 36_000L, updatedAt = 50_000L,
                    )
                )
                freshDb.deletedRecordingDao().upsert(
                    DeletedRecordingEntity(fileKey = "server:$pId:1", title = "Show", channelId = chId, deletedAt = 55_000L)
                )
                assertEquals(1, freshDb.catchUpProgressDao().all(pId).size)
                assertEquals(1, freshDb.deletedRecordingDao().all().size)
            }
        } finally {
            freshDb.close()
        }
    }

    @Test fun v36ToV37InterruptedTransactionRollsBackCleanly() {
        val dbName = "migration-test-36-37-rollback"
        helper.createDatabase(dbName, 36).use { db ->
            db.execSQL("INSERT INTO provider (id,name,type,url,username,password,streamFormat,epgOverrideUrls) VALUES (1,'Matflix','XTREAM','https://x','u','p','TS','')")
            // Simulate an interrupted migration transaction that fails before setTransactionSuccessful()
            db.beginTransaction()
            try {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `catchup_progress` (`providerId` INTEGER NOT NULL, `channelId` INTEGER NOT NULL, `donorChannelId` INTEGER NOT NULL, `programmeStart` INTEGER NOT NULL, `programmeStop` INTEGER NOT NULL, `title` TEXT NOT NULL, `channelName` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `completed` INTEGER NOT NULL, PRIMARY KEY(`providerId`, `channelId`, `programmeStart`))"
                )
                // Do not call setTransactionSuccessful() -> forces rollback on endTransaction()
            } finally {
                db.endTransaction()
            }
            // Confirm rolled-back table does not exist and original data is untouched
            db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='catchup_progress'").use { c ->
                assertEquals(0, c.count)
            }
        }
        // Subsequent real migration must still succeed cleanly
        helper.runMigrationsAndValidate(dbName, 37, true, AppDatabase.MIGRATION_36_37).use { db ->
            db.query("SELECT name FROM provider WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Matflix", c.getString(0))
            }
        }
    }

    @Test fun v37ToV38CreatesStremioMembershipTablesBackfillsStremioAndPreservesAllData() {
        val dbName = "migration-test-37-38-stremio-memberships"
        helper.createDatabase(dbName, 37).use { db ->
            // Xtream IPTV provider + Stremio provider
            db.execSQL(
                "INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip,maxConnections,contentOff,enabled,catchUpOffsetMinutes) " +
                    "VALUES (1,'Matflix IPTV','XTREAM','https://matflixtv.xyz','alice','enc:v1:abc','MatflixUA','TS','',1700000000000,'','',2,'',1,0)"
            )
            db.execSQL(
                "INSERT INTO provider (id,name,type,url,username,password,userAgent,streamFormat,epgOverrideUrls,lastSync,nameStrip,categoryStrip,maxConnections,contentOff,enabled,catchUpOffsetMinutes) " +
                    "VALUES (2,'Matflix Premium','STREMIO','https://api.strem.io','alice@example.com','enc:v1:stremio',NULL,'TS','',1700000000000,'','',NULL,'',1,0)"
            )
            // Categories for Xtream and Stremio
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,sortBy,parentalLock) VALUES (10,1,'MOVIE','xt-mov','Action',0,0,0,0,'PLAYLIST',0)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,sortBy,parentalLock) VALUES (11,1,'SERIES','xt-ser','Drama',0,0,0,0,'PLAYLIST',0)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,sortBy,parentalLock) VALUES (20,2,'MOVIE','addon/movie/latest','Latest',0,0,0,0,'PLAYLIST',0)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,sortBy,parentalLock) VALUES (21,2,'MOVIE','addon/movie/top25','Top 25 Movies',1,0,0,0,'PLAYLIST',0)")
            db.execSQL("INSERT INTO category (id,providerId,kind,remoteId,name,sortOrder,hidden,locked,pinned,sortBy,parentalLock) VALUES (22,2,'SERIES','addon/series/latest','Latest Series',0,0,0,0,'PLAYLIST',0)")
            // Movies and Series (both Xtream and Stremio, plus one uncategorised Stremio movie)
            db.execSQL("INSERT INTO movie (id,providerId,categoryId,remoteId,name,poster,year,rating,streamUrl,addedAt) VALUES (101,1,10,'xt-m1','Heat','https://img/heat.jpg',1995,8.3,'https://matflixtv.xyz/movie/101.mp4',1700000001000)")
            db.execSQL("INSERT INTO series (id,providerId,categoryId,remoteId,name,poster,year,rating,addedAt) VALUES (102,1,11,'xt-s1','The Wire','https://img/wire.jpg',2002,9.3,1700000002000)")
            db.execSQL("INSERT INTO movie (id,providerId,categoryId,remoteId,name,poster,year,rating,streamUrl,addedAt) VALUES (201,2,20,'tt0113277','Heat','https://img/heat.jpg',1995,8.3,'stremio:movie/tt0113277',1700000003000)")
            db.execSQL("INSERT INTO movie (id,providerId,categoryId,remoteId,name,poster,year,rating,streamUrl,addedAt) VALUES (202,2,NULL,'tt0000001','Uncategorised',NULL,2020,7.0,'stremio:movie/tt0000001',1700000004000)")
            db.execSQL("INSERT INTO series (id,providerId,categoryId,remoteId,name,poster,year,rating,addedAt) VALUES (301,2,22,'tt11280740','Severance','https://img/sev.jpg',2022,8.7,1700000005000)")
            // Favourites & Continue Watching progress on Stremio items
            db.execSQL("INSERT INTO favourite (providerId,kind,itemId,addedAt,sortOrder) VALUES (2,'MOVIE',201,1700000006000,0)")
            db.execSQL("INSERT INTO progress (providerId,kind,itemId,episode,positionMs,durationMs,updatedAt,completed) VALUES (2,'SERIES',301,'tt11280740:1:1',900000,3400000,1700000007000,0)")
        }

        helper.runMigrationsAndValidate(dbName, 38, true, AppDatabase.MIGRATION_37_38).use { db ->
            // Verify all 6 new indexes exist
            db.query(
                "SELECT name FROM sqlite_master WHERE type='index' AND name IN (" +
                    "'index_movie_category_providerId_categoryId_position'," +
                    "'index_movie_category_categoryId_position'," +
                    "'index_movie_category_movieId'," +
                    "'index_series_category_providerId_categoryId_position'," +
                    "'index_series_category_categoryId_position'," +
                    "'index_series_category_seriesId'" +
                    ")"
            ).use { c -> assertEquals(6, c.count) }

            // Only Stremio rows with non-null categoryId were backfilled; Xtream rows were NOT inserted
            db.query("SELECT providerId, categoryId, movieId FROM movie_category").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals(2L, c.getLong(0))
                assertEquals(20L, c.getLong(1))
                assertEquals(201L, c.getLong(2))
            }
            db.query("SELECT providerId, categoryId, seriesId FROM series_category").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals(2L, c.getLong(0))
                assertEquals(22L, c.getLong(1))
                assertEquals(301L, c.getLong(2))
            }

            // All existing v37 rows (Xtream, Stremio, favourites, progress) preserved intact
            db.query("SELECT count(*) FROM movie").use { c -> c.moveToFirst(); assertEquals(3, c.getInt(0)) }
            db.query("SELECT count(*) FROM series").use { c -> c.moveToFirst(); assertEquals(2, c.getInt(0)) }
            db.query("SELECT itemId FROM favourite WHERE providerId = 2").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(201L, c.getLong(0))
            }
            db.query("SELECT positionMs FROM progress WHERE providerId = 2 AND itemId = 301").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(900000L, c.getLong(0))
            }

            // Re-running MIGRATION_37_38 is idempotent
            AppDatabase.MIGRATION_37_38.migrate(db)
            db.query("SELECT count(*) FROM movie_category").use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)) }
            db.query("SELECT count(*) FROM series_category").use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)) }

            // Multi-category membership insert + FK CASCADE on category delete
            db.execSQL("PRAGMA foreign_keys=ON")
            db.execSQL("INSERT INTO movie_category (providerId, categoryId, movieId, position) VALUES (2, 21, 201, 0)")
            db.query("SELECT count(*) FROM movie_category WHERE movieId = 201").use { c -> c.moveToFirst(); assertEquals(2, c.getInt(0)) }
            db.execSQL("DELETE FROM category WHERE id = 21")
            db.query("SELECT count(*) FROM movie_category WHERE movieId = 201").use { c -> c.moveToFirst(); assertEquals(1, c.getInt(0)) }
            // Deleting provider 2 cascades remaining Stremio memberships cleanly
            db.execSQL("DELETE FROM provider WHERE id = 2")
            db.query("SELECT count(*) FROM movie_category").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
            db.query("SELECT count(*) FROM series_category").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }
    }
}


