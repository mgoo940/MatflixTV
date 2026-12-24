package com.matflixtv.app

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.matflixtv.app.data.db.login

class IptvApp : Application(), coil.ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(com.matflixtv.app.ui.AppLanguage.wrap(base))

    override fun onCreate() {
        super.onCreate()
        com.matflixtv.app.data.support.CrashReport.install(this)
        container = AppContainer(this)
        // Once per old playlist: encrypt its login and take it out of saved links (no-op afterwards).
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            com.matflixtv.app.data.support.LogCollector.start(this@IptvApp)
            container.sync.start()
            container.search // created here, not lazily on the main thread (it registers a Room observer)
            runCatching { container.betterPosters }.onFailure { android.util.Log.w("MatflixApp", "BetterPosters warm-up failed", it) }
            runCatching { container.providerRepository.sealOldRows() }.onFailure { android.util.Log.e("MatflixApp", "Sealing logins failed", it) }
            // A fresh process runs no recording: alarms are set again (boot and updates clear them) and cut-off rows closed.
            runCatching { container.recordingScheduler.rearm { container.recordings.running.value.keys } }
                .onFailure { android.util.Log.e("MatflixApp", "Setting recording alarms failed", it) }
            runCatching { container.recordRules.apply() }.onFailure { android.util.Log.e("MatflixApp", "Recording rules failed", it) }
            runCatching { container.recordings.server?.syncAll() }.onFailure { android.util.Log.e("MatflixApp", "Dispatcharr recordings failed", it) }
        }
    }

    /** Coil's loader with one change: Plex image links get their server's token back (saved with PASS_TOKEN, see PlexSource). */
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this).okHttpClient {
        okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            if (r.url.queryParameter("X-Plex-Token") != com.matflixtv.app.data.security.PASS_TOKEN) return@addInterceptor chain.proceed(r)
            val login = plexLogins(r.url.host)
            chain.proceed(r.newBuilder().url(com.matflixtv.app.data.security.withLogin(r.url.toString(), login)).build())
        }.build()
    }.build()

    @Volatile private var plexByHost: Map<String, com.matflixtv.app.data.security.Login> = emptyMap()
    /** On Coil's IO thread; re-reads the Plex playlists when a host is new (a server just added). */
    private fun plexLogins(host: String) = plexByHost[host] ?: kotlinx.coroutines.runBlocking {
        container.db.providerDao().all().filter { it.type == com.matflixtv.app.data.db.ProviderType.PLEX }
            .mapNotNull { p -> p.login()?.let { (p.url.toHttpUrlOrNull()?.host ?: return@mapNotNull null) to it } }.toMap()
    }.also { plexByHost = it }[host]
}
