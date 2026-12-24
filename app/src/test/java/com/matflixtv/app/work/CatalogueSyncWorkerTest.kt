package com.matflixtv.app.work

import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.settings.AppSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogueSyncWorkerTest {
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
}
