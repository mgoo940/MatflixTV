package com.matflixtv.app.data.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    version = 38,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9), AutoMigration(from = 9, to = 10), AutoMigration(from = 10, to = 11), AutoMigration(from = 11, to = 12), AutoMigration(from = 12, to = 13), AutoMigration(from = 13, to = 14), AutoMigration(from = 14, to = 15), AutoMigration(from = 15, to = 16), AutoMigration(from = 16, to = 17), AutoMigration(from = 17, to = 18), AutoMigration(from = 18, to = 19), AutoMigration(from = 19, to = 20, spec = AppDatabase.MergeSettingsGlobal::class), AutoMigration(from = 20, to = 21), AutoMigration(from = 21, to = 22), AutoMigration(from = 22, to = 23), AutoMigration(from = 23, to = 24, spec = AppDatabase.SortByColumn::class), AutoMigration(from = 24, to = 25), AutoMigration(from = 25, to = 26), AutoMigration(from = 26, to = 27), AutoMigration(from = 27, to = 28), AutoMigration(from = 28, to = 29), AutoMigration(from = 29, to = 30), AutoMigration(from = 30, to = 31), AutoMigration(from = 31, to = 32), AutoMigration(from = 32, to = 33), AutoMigration(from = 33, to = 34), AutoMigration(from = 34, to = 35)] /* 13 (a programme index) was never released: 11 -> 14 skips it, see MIGRATION_11_14 */, // 4: (providerId, categoryId) on movie/series for fast category counts
    entities = [
        ProviderEntity::class, CategoryEntity::class, ChannelEntity::class, MovieEntity::class,
        SeriesEntity::class, MovieCategoryEntity::class, SeriesCategoryEntity::class,
        EpisodeEntity::class, EpgSourceEntity::class, EpgChannelEntity::class,
        ProgrammeEntity::class, EpgLinkEntity::class, NameRuleEntity::class, HideRuleEntity::class,
        FavouriteEntity::class, ProgressEntity::class, RecentChannelEntity::class, ReminderEntity::class,
        CustomGroupEntity::class, CustomGroupChannelEntity::class, CatchUpLinkEntity::class,
        CatchUpProgressEntity::class, DeletedRecordingEntity::class,
        com.matflixtv.app.recording.RecordingEntity::class,
        com.matflixtv.app.recording.RecordRuleEntity::class, com.matflixtv.app.recording.RecordSeenEntity::class,
        com.matflixtv.app.data.addons.TmdbScoreEntity::class, com.matflixtv.app.data.addons.TmdbTitleEntity::class,
    ],
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    /** 18–19 (never released) kept merge settings per playlist; they moved to the app settings, leaving one switch per playlist. */
    @androidx.room.DeleteColumn.Entries(
        androidx.room.DeleteColumn(tableName = "provider", columnName = "mergeDuplicates"),
        androidx.room.DeleteColumn(tableName = "provider", columnName = "mergeBy"),
        androidx.room.DeleteColumn(tableName = "provider", columnName = "mergeAcross"),
    )
    class MergeSettingsGlobal : androidx.room.migration.AutoMigrationSpec
    /** 22–23 (never released) had A–Z / Playlist switches; one sortBy replaces them. A category whose channels were moved,
     *  and every one of your categories (always listed in their own order before), start as MANUAL. */
    @androidx.room.DeleteColumn.Entries(
        androidx.room.DeleteColumn(tableName = "category", columnName = "sortAZ"),
        androidx.room.DeleteColumn(tableName = "category", columnName = "sortPlaylist"),
        androidx.room.DeleteColumn(tableName = "custom_group", columnName = "sortAZ"),
        androidx.room.DeleteColumn(tableName = "custom_group", columnName = "sortPlaylist"),
    )
    class SortByColumn : androidx.room.migration.AutoMigrationSpec {
        override fun onPostMigrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            db.execSQL("UPDATE category SET sortBy = 'MANUAL' WHERE id IN (SELECT categoryId FROM channel WHERE sortOrder IS NOT NULL)")
            db.execSQL("UPDATE custom_group SET sortBy = 'MANUAL'")
        }
    }
    abstract fun providerDao(): ProviderDao
    abstract fun categoryDao(): CategoryDao
    abstract fun channelDao(): ChannelDao
    abstract fun movieDao(): MovieDao
    abstract fun seriesDao(): SeriesDao
    abstract fun programmeDao(): ProgrammeDao
    abstract fun epgDao(): EpgDao
    abstract fun ruleDao(): RuleDao
    abstract fun favouriteDao(): FavouriteDao
    abstract fun progressDao(): ProgressDao
    abstract fun customGroupDao(): CustomGroupDao
    abstract fun recentDao(): RecentDao
    abstract fun reminderDao(): ReminderDao
    abstract fun catchUpLinkDao(): CatchUpLinkDao
    abstract fun catchUpProgressDao(): CatchUpProgressDao
    abstract fun deletedRecordingDao(): DeletedRecordingDao
    abstract fun recordingDao(): com.matflixtv.app.recording.RecordingDao
    abstract fun recordRuleDao(): com.matflixtv.app.recording.RecordRuleDao
    abstract fun tmdbDao(): com.matflixtv.app.data.addons.TmdbDao
    abstract fun tmdbTitleDao(): com.matflixtv.app.data.addons.TmdbTitleDao

    companion object {
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "iptv.db")
                .addMigrations(MIGRATION_11_14, MIGRATION_35_36, MIGRATION_36_37, MIGRATION_37_38)
                .build()

        /** 0.5.0 -> 0.5.1: only the playlist's contentOff. Room takes this longest step, so released installs never
         *  build v13's programme index (a minute and a half of black screen on a big guide). */
        val MIGRATION_11_14 = object : androidx.room.migration.Migration(11, 14) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) =
                db.execSQL("ALTER TABLE `provider` ADD COLUMN `contentOff` TEXT NOT NULL DEFAULT ''")
        }

        /** 35 -> 36: adds the `catchup_link` cache table for automatic same-playlist catch-up source linking. */
        val MIGRATION_35_36 = object : androidx.room.migration.Migration(35, 36) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `catchup_link` (
                        `channelId` INTEGER NOT NULL,
                        `providerId` INTEGER NOT NULL,
                        `donorChannelId` INTEGER NOT NULL,
                        `donorArchiveDays` INTEGER NOT NULL,
                        `confidence` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`channelId`),
                        FOREIGN KEY(`channelId`) REFERENCES `channel`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`donorChannelId`) REFERENCES `channel`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )""".trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catchup_link_providerId` ON `catchup_link` (`providerId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catchup_link_donorChannelId` ON `catchup_link` (`donorChannelId`)")
            }
        }

        /** 36 -> 37: adds `catchup_progress` (Continue Watching for catch-up) and `deleted_recording` (deletion tombstones). */
        val MIGRATION_36_37 = object : androidx.room.migration.Migration(36, 37) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `catchup_progress` (
                        `providerId` INTEGER NOT NULL,
                        `channelId` INTEGER NOT NULL,
                        `donorChannelId` INTEGER NOT NULL,
                        `programmeStart` INTEGER NOT NULL,
                        `programmeStop` INTEGER NOT NULL,
                        `title` TEXT NOT NULL,
                        `description` TEXT,
                        `channelName` TEXT NOT NULL,
                        `channelLogo` TEXT,
                        `programmeIcon` TEXT,
                        `positionMs` INTEGER NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `completed` INTEGER NOT NULL,
                        `dismissedAt` INTEGER,
                        PRIMARY KEY(`providerId`, `channelId`, `programmeStart`),
                        FOREIGN KEY(`providerId`) REFERENCES `provider`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`channelId`) REFERENCES `channel`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )""".trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catchup_progress_providerId` ON `catchup_progress` (`providerId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catchup_progress_channelId` ON `catchup_progress` (`channelId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_catchup_progress_updatedAt` ON `catchup_progress` (`updatedAt`)")

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `deleted_recording` (
                        `fileKey` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `channelId` INTEGER,
                        `deletedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`fileKey`)
                    )""".trimIndent(),
                )
            }
        }

        /**
         * 37 -> 38: adds `movie_category` and `series_category` many-to-many membership tables for
         * Stremio catalogues and backfills existing Stremio `movie.categoryId` / `series.categoryId`
         * rows without modifying IPTV playlists, favourites, progress, EPG, or recordings.
         */
        val MIGRATION_37_38 = object : androidx.room.migration.Migration(37, 38) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `movie_category` (
                        `providerId` INTEGER NOT NULL,
                        `categoryId` INTEGER NOT NULL,
                        `movieId` INTEGER NOT NULL,
                        `position` INTEGER NOT NULL,
                        PRIMARY KEY(`categoryId`, `movieId`),
                        FOREIGN KEY(`providerId`) REFERENCES `provider`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`categoryId`) REFERENCES `category`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`movieId`) REFERENCES `movie`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )""".trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_movie_category_providerId_categoryId_position` ON `movie_category` (`providerId`, `categoryId`, `position`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_movie_category_categoryId_position` ON `movie_category` (`categoryId`, `position`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_movie_category_movieId` ON `movie_category` (`movieId`)")

                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `series_category` (
                        `providerId` INTEGER NOT NULL,
                        `categoryId` INTEGER NOT NULL,
                        `seriesId` INTEGER NOT NULL,
                        `position` INTEGER NOT NULL,
                        PRIMARY KEY(`categoryId`, `seriesId`),
                        FOREIGN KEY(`providerId`) REFERENCES `provider`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`categoryId`) REFERENCES `category`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`seriesId`) REFERENCES `series`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )""".trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_category_providerId_categoryId_position` ON `series_category` (`providerId`, `categoryId`, `position`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_category_categoryId_position` ON `series_category` (`categoryId`, `position`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_series_category_seriesId` ON `series_category` (`seriesId`)")

                // Backfill existing Stremio memberships using SQLite 3.9-compatible SQL (Fire OS 6 / API 25 safe).
                db.execSQL(
                    """INSERT OR IGNORE INTO `movie_category` (`providerId`, `categoryId`, `movieId`, `position`)
                       SELECT m.`providerId`, m.`categoryId`, m.`id`,
                              CASE WHEN m.`id` > 2147483647 THEN 2147483647 ELSE m.`id` END
                       FROM `movie` m
                       JOIN `provider` p ON p.`id` = m.`providerId`
                       JOIN `category` c ON c.`id` = m.`categoryId`
                       WHERE p.`type` = 'STREMIO' AND m.`categoryId` IS NOT NULL""".trimIndent(),
                )
                db.execSQL(
                    """INSERT OR IGNORE INTO `series_category` (`providerId`, `categoryId`, `seriesId`, `position`)
                       SELECT s.`providerId`, s.`categoryId`, s.`id`,
                              CASE WHEN s.`id` > 2147483647 THEN 2147483647 ELSE s.`id` END
                       FROM `series` s
                       JOIN `provider` p ON p.`id` = s.`providerId`
                       JOIN `category` c ON c.`id` = s.`categoryId`
                       WHERE p.`type` = 'STREMIO' AND s.`categoryId` IS NOT NULL""".trimIndent(),
                )
            }
        }
    }
}
