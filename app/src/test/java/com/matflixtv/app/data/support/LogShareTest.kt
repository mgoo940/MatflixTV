package com.matflixtv.app.data.support

import org.junit.Assert.*
import org.junit.Test

class LogShareTest {
    private fun s(x: String, lit: List<String> = emptyList()) = scrubLog(x, lit)

    @Test fun userinfo() = assertEquals("GET http://***:***@h.tv/x", s("GET http://bob:pw@h.tv/x"))
    @Test fun xtreamPaths() {
        for (k in listOf("live", "movie", "series", "timeshift")) assertEquals("http://h/$k/***/***/1.ts", s("http://h/$k/bob/pw/1.ts"))
    }
    @Test fun queryParams() {
        assertEquals("http://h/player_api.php?username=***&password=***&action=x", s("http://h/player_api.php?username=bob&password=pw&action=x"))
        assertEquals("http://h/xmltv.php?username=***&password=***", s("http://h/xmltv.php?username=bob&password=pw"))
        assertEquals("http://h/p?a=1&token=***&api_key=***&mac=***", s("http://h/p?a=1&token=abc&api_key=k&mac=00%3A1A"))
    }
    @Test fun mac() = assertEquals("mac ***/***", s("mac 00:1A:79:AB:CD:EF/00-1a-79-ab-cd-ef"))
    @Test fun headers() = assertEquals("Authorization: ***\nCookie: ***\nX: ok", s("Authorization: Bearer abc\nCookie: a=b; c=d\nX: ok"))
    @Test fun literals() {
        assertEquals("u=*** p=*** x%20y=ok", s("u=secretuser p=p@ss word x%20y=ok".replace("p@ss word", "p@ssword"), listOf("secretuser", "p@ssword", "ab")))
        assertEquals("***", s("p%40ssword", listOf("p@ssword")))
        assertEquals("keep ab", s("keep ab", listOf("ab")))
    }
    @Test fun requestMatching() {
        val t = "abc123"
        assertTrue(logRequestMatches("GET /abc123/matflix-tv-log.txt HTTP/1.1", t))
        assertFalse(logRequestMatches("GET /abc123/matflix-tv-log.txt?x=1 HTTP/1.1", t))
        assertFalse(logRequestMatches("GET /abc124/matflix-tv-log.txt HTTP/1.1", t))
        assertFalse(logRequestMatches("GET / HTTP/1.1", t))
        assertFalse(logRequestMatches("POST /abc123/matflix-tv-log.txt HTTP/1.1", t))
        assertFalse(logRequestMatches("", t))
    }

    @Test fun stremioAuthKeysAndPrivateAddonConfigPathsAreRedacted() {
        val rawJson = """{"type":"AddonCollectionGet","authKey":"secret_stremio_token_999","password":"my_pw"}"""
        val scrubbedJson = s(rawJson)
        assertFalse(scrubbedJson.contains("secret_stremio_token_999"))
        assertFalse(scrubbedJson.contains("my_pw"))
        assertTrue(scrubbedJson.contains("\"authKey\":\"***\""))
        assertTrue(scrubbedJson.contains("\"password\":\"***\""))

        // Private Real-Debrid / Torrentio add-on config segment is scrubbed
        val addonUrl = "https://torrentio.strem.fun/providers=yts|realdebrid=MY_RD_API_KEY_123456/stream/movie/tt1375666.json"
        val scrubbedAddon = s(addonUrl)
        assertFalse(scrubbedAddon.contains("MY_RD_API_KEY_123456"))
        assertEquals("https://torrentio.strem.fun/***/stream/movie/tt1375666.json", scrubbedAddon)

        // Public Cinemeta endpoints have no private config segment and remain readable for debugging
        val cinemeta = "https://v3-cinemeta.strem.io/meta/movie/tt1375666.json"
        assertEquals(cinemeta, s(cinemeta))
    }

    @Test fun performanceDiagnosticsFormatsRedactedSummaryCleanly() {
        val snap = PerformanceSnapshot(
            heapUsedMb = 64,
            heapMaxMb = 256,
            ramAvailMb = 420,
            ramTotalMb = 1536,
            lowMemory = false,
            internalFreeMb = 1200,
            coilMemUsedMb = 12,
            coilMemMaxMb = 38,
            coilDiskUsedMb = 24,
            timeshiftCacheMb = 40,
            trimCount = 2,
            lastTrimLevel = 15,
            searchIndexEntries = 14000,
            searchVodQueries = 2,
            stremioAddonEntries = 5,
            stremioResultEntries = 8,
            unifiedVodGroups = 12,
            betterPostersImdb = 30,
            betterPostersUrls = 30,
            vodPosterFallback = 18,
            homeEpgResolutions = 20,
            homeEpgJsonEntries = 6,
            keptPreviewBitmaps = 2,
            catalogueSyncBusy = false,
            epgRefreshBusy = false,
            invalidatedStremioAccounts = 0,
            player = com.matflixtv.app.player.PlayerDiagnostics(
                active = true,
                vod = false,
                playbackState = "READY",
                videoDecoder = "OMX.MTK.VIDEO.DECODER.AVC",
                audioDecoder = "c2.android.aac.decoder",
                movableSurface = true,
                shifting = true,
                timeshiftMinutes = 30,
                timeshiftLowStorage = false,
                live4kRestricted = false,
                bufferSeconds = 0,
                shiftDirBytes = 40L * 1024L * 1024L,
            ),
            catchUp = com.matflixtv.app.data.repo.CatchUpDiagnostics(
                nativeChannels = 45,
                linkedChannels = 32,
                sameCategoryLinks = 8,
                crossCategoryLinks = 24,
                ukSkyTvLinkedChannels = 19,
            ),
        )
        val formatted = formatPerformanceDiagnostics(snap)
        assertTrue(formatted.contains("Memory: heap 64/256 MB"))
        assertTrue(formatted.contains("trims=2 (last=15)"))
        assertTrue(formatted.contains("Storage: internal 1200 MB free"))
        assertTrue(formatted.contains("search=14000idx/2q"))
        assertTrue(formatted.contains("previewBitmaps=2"))
        assertTrue(formatted.contains("vDec=OMX.MTK.VIDEO.DECODER.AVC"))
        assertTrue(formatted.contains("tsDirMb=40"))
        assertTrue(formatted.contains("Catch-up: native=45, linked=32 (sameCat=8, crossCat=24, ukSkyTv=19)"))
    }
}

