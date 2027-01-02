package com.matflixtv.app.work

import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogueSyncWorkerTest {
    private fun provider(
        id: Long,
        type: ProviderType,
        enabled: Boolean = true,
        lastSync: Long? = null,
    ) = ProviderEntity(
        id = id,
        name = "P$id",
        type = type,
        url = "https://example.com/$id",
        username = null,
        password = null,
        userAgent = null,
        streamFormat = StreamFormat.TS,
        epgOverrideUrls = emptyList(),
        lastSync = lastSync,
        enabled = enabled,
    )

    @Test fun mediaServerRefreshOnStartDefaultsOffAndAppliesOnlyToMediaServersOnLaunch() {
        assertFalse(AppSettings().mediaServerUpdateOnStart)

        // When setting is OFF, neither media servers nor IPTV providers force-refresh on launch
        assertFalse(CatalogueSyncWorker.shouldForceMediaServerSyncOnLaunch(isMediaServer = true, isLaunch = true, mediaServerUpdateOnStart = false))
        assertFalse(CatalogueSyncWorker.shouldForceMediaServerSyncOnLaunch(isMediaServer = false, isLaunch = true, mediaServerUpdateOnStart = false))

        // When setting is ON, only media servers force-refresh on app launch, never periodic runs or IPTV playlists
        assertTrue(CatalogueSyncWorker.shouldForceMediaServerSyncOnLaunch(isMediaServer = true, isLaunch = true, mediaServerUpdateOnStart = true))
        assertFalse(CatalogueSyncWorker.shouldForceMediaServerSyncOnLaunch(isMediaServer = true, isLaunch = false, mediaServerUpdateOnStart = true))
        assertFalse(CatalogueSyncWorker.shouldForceMediaServerSyncOnLaunch(isMediaServer = false, isLaunch = true, mediaServerUpdateOnStart = true))

        // Verify provider type classification matches expected media server vs IPTV split
        for (type in listOf(ProviderType.PLEX, ProviderType.JELLYFIN, ProviderType.EMBY, ProviderType.SMB, ProviderType.STREMIO)) {
            assertTrue("$type should be a media server", type.mediaServer)
        }
        for (type in listOf(ProviderType.XTREAM, ProviderType.M3U, ProviderType.STALKER, ProviderType.DISPATCHARR)) {
            assertFalse("$type should not be a media server", type.mediaServer)
        }
    }

    @Test fun providersDueForSyncReturnsEmptyWhenNothingDueSoNoForegroundServiceStarts() {
        val now = 1_000_000_000L
        val recent = now - 60_000L // synced 1 minute ago
        val providers = listOf(
            provider(1L, ProviderType.XTREAM, enabled = true, lastSync = recent),
            provider(2L, ProviderType.STREMIO, enabled = true, lastSync = recent),
            provider(3L, ProviderType.PLEX, enabled = false, lastSync = null),
        )
        val due = CatalogueSyncWorker.providersDueForSync(
            providers = providers,
            isLaunch = false,
            mediaServerUpdateOnStart = false,
            playlistUpdateHours = 24,
            serverUpdateHours = 24,
            nowMs = now,
            isSyncing = { false },
        )
        assertTrue("No providers due -> worker must skip setForeground", due.isEmpty())
    }

    @Test fun providersDueForSyncSkipsSyncingAndAuthInvalidatedProvidersAndIncludesStaleOrLaunchForced() {
        val now = 1_000_000_000L
        val recent = now - 60_000L
        val stale = now - 25 * 3_600_000L
        val xtreamStale = provider(1L, ProviderType.XTREAM, lastSync = stale)
        val xtreamSyncing = provider(2L, ProviderType.XTREAM, lastSync = stale)
        val stremioExpired = provider(3L, ProviderType.STREMIO, lastSync = stale)
        val plexRecent = provider(4L, ProviderType.PLEX, lastSync = recent)

        val due = CatalogueSyncWorker.providersDueForSync(
            providers = listOf(xtreamStale, xtreamSyncing, stremioExpired, plexRecent),
            isLaunch = true,
            mediaServerUpdateOnStart = true,
            playlistUpdateHours = 24,
            serverUpdateHours = 24,
            nowMs = now,
            isSyncing = { it == 2L },
            isAuthInvalidated = { it.id == 3L },
        )
        assertEquals(listOf(1L, 4L), due.map { it.provider.id })
        assertFalse(due.first { it.provider.id == 1L }.forceOnLaunch)
        assertTrue(due.first { it.provider.id == 4L }.forceOnLaunch)
    }

    @Test fun providersDueForSyncForceStremioRefreshOnlyTargetsStremio() {
        val now = 1_000_000_000L
        val recent = now - 60_000L // all synced 1 minute ago
        val xtream = provider(1L, ProviderType.XTREAM, enabled = true, lastSync = recent)
        val plex = provider(2L, ProviderType.PLEX, enabled = true, lastSync = recent)
        val stremioEnabled = provider(3L, ProviderType.STREMIO, enabled = true, lastSync = recent)
        val stremioDisabled = provider(4L, ProviderType.STREMIO, enabled = false, lastSync = recent)
        val stremioExpired = provider(5L, ProviderType.STREMIO, enabled = true, lastSync = recent)

        val due = CatalogueSyncWorker.providersDueForSync(
            providers = listOf(xtream, plex, stremioEnabled, stremioDisabled, stremioExpired),
            isLaunch = true,
            mediaServerUpdateOnStart = false,
            playlistUpdateHours = 24,
            serverUpdateHours = 24,
            nowMs = now,
            isSyncing = { false },
            isAuthInvalidated = { it.id == 5L },
            forceStremioRefresh = true,
        )
        assertEquals(listOf(3L), due.map { it.provider.id })
        assertTrue(due.single().forceOnLaunch)
    }
}
