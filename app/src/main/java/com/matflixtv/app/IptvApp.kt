package com.matflixtv.app

import android.app.Application
import android.content.ComponentCallbacks2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.matflixtv.app.data.db.login

class IptvApp : Application(), coil.ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    @Volatile var memoryTrimCount: Int = 0
        private set
    @Volatile var lastMemoryTrimLevel: Int? = null
        private set

    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(com.matflixtv.app.ui.AppLanguage.wrap(base))

    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startupLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var postMaintenanceStarted = false

    override fun onCreate() {
        super.onCreate()
        com.matflixtv.app.data.support.CrashReport.install(this)
        container = AppContainer(this)
        container.retryStartupMaintenance = { launchStartupMaintenance() }
        // Start log capture independently so spawning logcat never delays startup maintenance or fresh-install defaults.
        startupScope.launch {
            runCatching { com.matflixtv.app.data.support.LogCollector.start(this@IptvApp) }
                .onFailure { android.util.Log.w("MatflixApp", "Log capture startup failed", it) }
        }
        launchStartupMaintenance()
    }

    internal fun launchStartupMaintenance() {
        startupScope.launch {
            runStartupMaintenance()
        }
    }

    private suspend fun runStartupMaintenance() {
        if (!startupLock.tryLock()) return
        try {
            if (container.startupState.value.phase == com.matflixtv.app.ui.StartupMaintenancePhase.READY ||
                container.startupState.value.phase == com.matflixtv.app.ui.StartupMaintenancePhase.OPENING
            ) {
                return
            }
            val pkgUpdated = runCatching {
                val info = packageManager.getPackageInfo(packageName, 0)
                com.matflixtv.app.ui.isPackageUpdatedSinceInstall(info.firstInstallTime, info.lastUpdateTime)
            }.getOrDefault(false)

            val snap = runCatching { container.prefs.data.first() }.getOrNull()
            val storedVersion = snap?.get(androidx.datastore.preferences.core.stringPreferencesKey("last_installed_version"))
            val storedVersionCode = snap?.get(androidx.datastore.preferences.core.intPreferencesKey("last_installed_version_code"))
            val recoveryDone = snap?.get(androidx.datastore.preferences.core.booleanPreferencesKey(com.matflixtv.app.data.repo.DuplicatePlaylistRecovery.RECOVERY_COMPLETED_KEY)) == true
            val hasStoredData = (snap?.asMap()?.isNotEmpty() == true)
            val pendingJournalBefore = runCatching { container.duplicatePlaylistRecovery.hasPendingJournal() }.getOrDefault(false)
            val isPostUpdate = com.matflixtv.app.ui.detectPostUpdateMaintenance(
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
                storedVersionName = storedVersion,
                storedVersionCode = storedVersionCode,
                packageUpdated = pkgUpdated,
                hasPendingRecoveryJournal = pendingJournalBefore,
                hasExistingData = hasStoredData,
                recoveryDone = recoveryDone,
            )

            container.updateStartupState(
                com.matflixtv.app.ui.StartupMaintenanceState(
                    phase = com.matflixtv.app.ui.StartupMaintenancePhase.UPDATING_SETTINGS,
                    isPostUpdate = isPostUpdate,
                ),
            )

            // 1. Fresh-install Menu shortcut initialisation MUST run before any other startup DataStore writes.
            runCatching {
                container.settings.initializeFreshInstallRemoteButtons(
                    hasExistingProviders = { container.db.providerDao().all().isNotEmpty() },
                    packageWasUpdated = { pkgUpdated },
                    currentVersionName = BuildConfig.VERSION_NAME,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                )
            }.onFailure { android.util.Log.w("MatflixApp", "Fresh install remote button init failed", it) }

            runCatching { container.settings.migratePosterSourceDefaultV132() }
                .onFailure { android.util.Log.w("MatflixApp", "Poster source migration failed", it) }

            runCatching { container.settings.migrateRandomisePlaylistCataloguesV141() }
                .onFailure { android.util.Log.w("MatflixApp", "Playlist catalogue randomisation migration failed", it) }

            // 2. Seal any legacy plaintext playlist rows.
            container.updateStartupState(
                com.matflixtv.app.ui.StartupMaintenanceState(
                    phase = com.matflixtv.app.ui.StartupMaintenancePhase.SECURING_PLAYLISTS,
                    isPostUpdate = isPostUpdate,
                ),
            )
            runCatching { container.providerRepository.sealOldRows() }
                .onFailure { android.util.Log.e("MatflixApp", "Sealing logins failed", it) }

            // 3. Run or resume transactional duplicate playlist consolidation without ever bypassing incomplete recovery.
            container.updateStartupState(
                com.matflixtv.app.ui.StartupMaintenanceState(
                    phase = com.matflixtv.app.ui.StartupMaintenancePhase.CONSOLIDATING_PLAYLISTS,
                    isPostUpdate = isPostUpdate,
                ),
            )
            var recoveryFatalError: Throwable? = null
            try {
                container.duplicatePlaylistRecovery.runOnce()
                if (container.duplicatePlaylistRecovery.hasPendingJournal() && !container.duplicatePlaylistRecovery.corruptJournalDetected.value) {
                    container.duplicatePlaylistRecovery.runOnce()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.e("MatflixApp", "Duplicate playlist recovery failed", t)
                recoveryFatalError = t
            }
            if (recoveryFatalError != null) {
                val stillNeedsRecovery = runCatching {
                    container.duplicatePlaylistRecovery.hasPendingJournal() && !container.duplicatePlaylistRecovery.corruptJournalDetected.value
                }.getOrDefault(true)
                if (stillNeedsRecovery) {
                    container.updateStartupState(
                        com.matflixtv.app.ui.StartupMaintenanceState(
                            phase = com.matflixtv.app.ui.StartupMaintenancePhase.FAILED,
                            isPostUpdate = isPostUpdate,
                            errorDetail = recoveryFatalError::class.simpleName,
                            canRetry = true,
                        ),
                    )
                    return
                }
            }

            // 4. Repair active provider reference if needed.
            container.updateStartupState(
                com.matflixtv.app.ui.StartupMaintenanceState(
                    phase = com.matflixtv.app.ui.StartupMaintenancePhase.VERIFYING_PLAYLISTS,
                    isPostUpdate = isPostUpdate,
                ),
            )
            runCatching { container.providerRepository.repairActiveProviderIfNeeded() }
                .onFailure { android.util.Log.w("MatflixApp", "Active provider repair failed", it) }

            container.updateStartupState(
                com.matflixtv.app.ui.StartupMaintenanceState(
                    phase = com.matflixtv.app.ui.StartupMaintenancePhase.OPENING,
                    isPostUpdate = isPostUpdate,
                ),
            )
            container.markStartupMaintenanceComplete()

            if (!postMaintenanceStarted) {
                postMaintenanceStarted = true
                val recoveryPending = runCatching { container.duplicatePlaylistRecovery.hasPendingJournal() }.getOrDefault(false)
                if (recoveryPending) {
                    android.util.Log.w("MatflixApp", "Deferring background sync and rule jobs while duplicate playlist recovery journal remains pending")
                } else {
                    container.sync.start()
                }
                container.search // created here, not lazily on the main thread (it registers a Room observer)
                runCatching {
                    if (container.settings.settings.first().posterSource == com.matflixtv.app.data.settings.PosterSource.BETTER_POSTERS_FIRST) {
                        container.betterPosters
                    }
                }.onFailure { android.util.Log.w("MatflixApp", "BetterPosters warm-up failed", it) }
                // A fresh process runs no recording: alarms are set again (boot and updates clear them) and cut-off rows closed.
                runCatching { container.recordingScheduler.rearm { container.recordings.running.value.keys } }
                    .onFailure { android.util.Log.e("MatflixApp", "Setting recording alarms failed", it) }
                if (!recoveryPending) {
                    runCatching { container.recordRules.apply() }.onFailure { android.util.Log.e("MatflixApp", "Recording rules failed", it) }
                    runCatching { container.recordings.server?.syncAll() }.onFailure { android.util.Log.e("MatflixApp", "Dispatcharr recordings failed", it) }
                }
            }
        } finally {
            startupLock.unlock()
        }
    }

    /** Coil's loader with explicit Fire TV–safe memory/disk bounds and Plex token injection (saved with PASS_TOKEN, see PlexSource). */
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this)
        .memoryCache {
            coil.memory.MemoryCache.Builder(this)
                .maxSizePercent(COIL_MEMORY_CACHE_PERCENT)
                .build()
        }
        .diskCache {
            coil.disk.DiskCache.Builder()
                .directory(java.io.File(cacheDir, COIL_DISK_CACHE_DIR))
                .maxSizeBytes(COIL_DISK_CACHE_BYTES)
                .build()
        }
        .okHttpClient {
            okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                val r = chain.request()
                if (r.url.queryParameter("X-Plex-Token") != com.matflixtv.app.data.security.PASS_TOKEN) return@addInterceptor chain.proceed(r)
                val login = plexLogins(r.url.host)
                chain.proceed(r.newBuilder().url(com.matflixtv.app.data.security.withLogin(r.url.toString(), login)).build())
            }.build()
        }
        .build()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        memoryTrimCount++
        lastMemoryTrimLevel = level
        val aggressive = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        runCatching {
            val mem = coil.Coil.imageLoader(this).memoryCache
            mem?.trimMemory(level)
            if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                mem?.clear()
            }
        }
        com.matflixtv.app.ui.live.clearKeptBitmaps()
        if (::container.isInitialized) {
            runCatching { container.trimMemory(aggressive = aggressive) }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    @Volatile private var plexByHost: Map<String, com.matflixtv.app.data.security.Login> = emptyMap()
    /** On Coil's IO thread; re-reads the Plex playlists when a host is new (a server just added). */
    private fun plexLogins(host: String) = plexByHost[host] ?: kotlinx.coroutines.runBlocking {
        container.db.providerDao().all().filter { it.type == com.matflixtv.app.data.db.ProviderType.PLEX }
            .mapNotNull { p -> p.login()?.let { (p.url.toHttpUrlOrNull()?.host ?: return@mapNotNull null) to it } }.toMap()
    }.also { plexByHost = it }[host]

    companion object {
        /** Bounded bitmap memory cache (15% of app heap) to prevent memory growth on 1.5–2 GB Fire TV sticks. */
        internal const val COIL_MEMORY_CACHE_PERCENT = 0.15
        /** Bounded Coil disk image cache (80 MB) inside app cacheDir. */
        internal const val COIL_DISK_CACHE_BYTES = 80L * 1024L * 1024L
        internal const val COIL_DISK_CACHE_DIR = "image_cache"
    }
}
