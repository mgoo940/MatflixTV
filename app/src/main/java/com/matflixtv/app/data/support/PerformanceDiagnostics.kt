package com.matflixtv.app.data.support

import android.app.ActivityManager
import android.content.Context
import com.matflixtv.app.AppContainer
import com.matflixtv.app.IptvApp
import com.matflixtv.app.data.repo.CatchUpDiagnostics
import com.matflixtv.app.player.PlayerDiagnostics
import com.matflixtv.app.ui.live.keptBitmapCount
import com.matflixtv.app.work.CatalogueSyncWorker
import com.matflixtv.app.work.EpgRefreshWorker
import java.io.File
import java.util.Locale
import kotlinx.coroutines.flow.first

/**
 * Lightweight, redacted runtime resource snapshot attached to Send Logs diagnostics.
 * Contains strictly numeric counters, decoder names, and storage/cache sizes — never URLs,
 * usernames, passwords, Stremio auth keys, or private add-on config paths.
 */
data class PerformanceSnapshot(
    val heapUsedMb: Long,
    val heapMaxMb: Long,
    val ramAvailMb: Long,
    val ramTotalMb: Long,
    val lowMemory: Boolean,
    val internalFreeMb: Long,
    val coilMemUsedMb: Long,
    val coilMemMaxMb: Long,
    val coilDiskUsedMb: Long,
    val timeshiftCacheMb: Long,
    val trimCount: Int,
    val lastTrimLevel: Int?,
    val searchIndexEntries: Int,
    val searchVodQueries: Int,
    val stremioAddonEntries: Int,
    val stremioResultEntries: Int,
    val unifiedVodGroups: Int,
    val betterPostersImdb: Int,
    val betterPostersUrls: Int,
    val vodPosterFallback: Int,
    val homeEpgResolutions: Int,
    val homeEpgJsonEntries: Int,
    val keptPreviewBitmaps: Int,
    val catalogueSyncBusy: Boolean,
    val epgRefreshBusy: Boolean,
    val invalidatedStremioAccounts: Int,
    val player: PlayerDiagnostics?,
    val catchUp: CatchUpDiagnostics? = null,
    val stremioDiagnostics: List<String> = emptyList(),
    val playlistRecoveryStatus: String = "OK",
)

/** Formats [snapshot] into a compact, redacted diagnostics section for Send Logs. */
fun formatPerformanceDiagnostics(snapshot: PerformanceSnapshot): String = buildString {
    append("Diagnostics:\n")
    append("  Memory: heap ${snapshot.heapUsedMb}/${snapshot.heapMaxMb} MB, ")
    append("system RAM ${snapshot.ramAvailMb}/${snapshot.ramTotalMb} MB free")
    if (snapshot.lowMemory) append(" [LOW MEMORY]")
    append(", trims=${snapshot.trimCount}")
    snapshot.lastTrimLevel?.let { append(" (last=$it)") }
    append('\n')
    append("  Storage: internal ${snapshot.internalFreeMb} MB free, ")
    append("image cache ${snapshot.coilDiskUsedMb} MB disk / ${snapshot.coilMemUsedMb}/${snapshot.coilMemMaxMb} MB mem, ")
    append("timeshift ${snapshot.timeshiftCacheMb} MB\n")
    append("  Caches: search=${snapshot.searchIndexEntries}idx/${snapshot.searchVodQueries}q, ")
    append("stremio=${snapshot.stremioAddonEntries}addons/${snapshot.stremioResultEntries}res, ")
    append("unified=${snapshot.unifiedVodGroups}, ")
    append("posters=bp(${snapshot.betterPostersImdb}/${snapshot.betterPostersUrls})/fb(${snapshot.vodPosterFallback}), ")
    append("homeArt=${snapshot.homeEpgResolutions}/${snapshot.homeEpgJsonEntries}json, ")
    append("previewBitmaps=${snapshot.keptPreviewBitmaps}\n")
    append("  Work: catalogueSyncBusy=${snapshot.catalogueSyncBusy}, ")
    append("epgRefreshBusy=${snapshot.epgRefreshBusy}, ")
    append("invalidatedStremio=${snapshot.invalidatedStremioAccounts}\n")
    val p = snapshot.player
    if (p == null) {
        append("  Player: uninitialised\n")
    } else {
        val shiftMb = p.shiftDirBytes / (1024L * 1024L)
        append(
            String.format(
                Locale.ROOT,
                "  Player: active=%s, vod=%s, state=%s, vDec=%s, aDec=%s, movableSurface=%s, shifting=%s, tsMin=%d, tsLowStorage=%s, live4k=%s, bufSec=%d, tsDirMb=%d\n",
                p.active,
                p.vod,
                p.playbackState,
                p.videoDecoder ?: "none",
                p.audioDecoder ?: "none",
                p.movableSurface,
                p.shifting,
                p.timeshiftMinutes,
                p.timeshiftLowStorage,
                p.live4kRestricted,
                p.bufferSeconds,
                shiftMb,
            ),
        )
    }
    snapshot.catchUp?.let { cu ->
        append(
            String.format(
                Locale.ROOT,
                "  Catch-up: native=%d, linked=%d (sameCat=%d, crossCat=%d, ukSkyTv=%d)\n",
                cu.nativeChannels,
                cu.linkedChannels,
                cu.sameCategoryLinks,
                cu.crossCategoryLinks,
                cu.ukSkyTvLinkedChannels,
            ),
        )
    }
    if (snapshot.stremioDiagnostics.isNotEmpty()) {
        snapshot.stremioDiagnostics.forEach { line ->
            append("  ").append(line).append('\n')
        }
    }
    append("  Playlist recovery: ").append(snapshot.playlistRecoveryStatus).append('\n')
}

/** Collects a single on-demand [PerformanceSnapshot] off the main thread when Send Logs is opened. */
suspend fun collectPerformanceSnapshot(app: IptvApp, container: AppContainer): PerformanceSnapshot {
    val rt = Runtime.getRuntime()
    val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / MB
    val heapMaxMb = rt.maxMemory() / MB

    val memInfo = ActivityManager.MemoryInfo()
    runCatching {
        (app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memInfo)
    }
    val ramAvailMb = memInfo.availMem / MB
    val ramTotalMb = memInfo.totalMem / MB

    val internalFreeMb = runCatching { app.cacheDir.usableSpace / MB }.getOrDefault(0L)
    val coilMem = runCatching { coil.Coil.imageLoader(app).memoryCache }.getOrNull()
    val coilMemUsedMb = (coilMem?.size?.toLong() ?: 0L) / MB
    val coilMemMaxMb = (coilMem?.maxSize?.toLong() ?: 0L) / MB
    val coilDiskUsedMb = dirBytes(File(app.cacheDir, IptvApp.COIL_DISK_CACHE_DIR)) / MB
    val timeshiftCacheMb = dirBytes(File(app.cacheDir, "timeshift")) / MB

    val caches = container.cacheDiagnostics()
    val playerDiag = container.playerDiagnostics()
    val catchUpDiag = runCatching { container.catchUpLinker.diagnosticsSummary() }.getOrNull()
    val stremioDiag = runCatching {
        container.stremioSession.ensureLoaded()
        val providers = container.db.providerDao().all()
        val fallbackOn = container.settings.settings.first().allowStremioAddonFallback
        container.stremioSession.diagnosticsLines(providers, fallbackOn)
    }.getOrDefault(emptyList())

    val recoveryStatus = runCatching {
        container.duplicatePlaylistRecovery.diagnosticsStatus()
    }.getOrDefault("UNKNOWN")

    return PerformanceSnapshot(
        heapUsedMb = heapUsedMb,
        heapMaxMb = heapMaxMb,
        ramAvailMb = ramAvailMb,
        ramTotalMb = ramTotalMb,
        lowMemory = memInfo.lowMemory,
        internalFreeMb = internalFreeMb,
        coilMemUsedMb = coilMemUsedMb,
        coilMemMaxMb = coilMemMaxMb,
        coilDiskUsedMb = coilDiskUsedMb,
        timeshiftCacheMb = timeshiftCacheMb,
        trimCount = app.memoryTrimCount,
        lastTrimLevel = app.lastMemoryTrimLevel,
        searchIndexEntries = caches.searchIndexEntries,
        searchVodQueries = caches.searchVodQueryEntries,
        stremioAddonEntries = caches.stremioAddonEntries,
        stremioResultEntries = caches.stremioResultEntries,
        unifiedVodGroups = caches.unifiedVodGroups,
        betterPostersImdb = caches.betterPostersImdb,
        betterPostersUrls = caches.betterPostersUrls,
        vodPosterFallback = caches.vodPosterFallback,
        homeEpgResolutions = caches.homeEpgResolutions,
        homeEpgJsonEntries = caches.homeEpgJsonEntries,
        keptPreviewBitmaps = keptBitmapCount(),
        catalogueSyncBusy = CatalogueSyncWorker.isBusy(),
        epgRefreshBusy = EpgRefreshWorker.isBusy(),
        invalidatedStremioAccounts = container.stremioSession.invalidatedCount(),
        player = playerDiag,
        catchUp = catchUpDiag,
        stremioDiagnostics = stremioDiag,
        playlistRecoveryStatus = recoveryStatus,
    )
}

private const val MB = 1024L * 1024L

private fun dirBytes(dir: File): Long = runCatching {
    if (!dir.exists()) 0L
    else dir.walkBottomUp().sumOf { if (it.isFile) it.length() else 0L }
}.getOrDefault(0L)
