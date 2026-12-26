package com.matflixtv.app.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.matflixtv.app.data.addons.TrailerKind
import com.matflixtv.app.data.addons.TrailerTarget

/**
 * Launches a movie or series trailer via an authorised external player (official YouTube TV/mobile app
 * or browser for YouTube trailers, or a system video player for direct trailer URLs).
 *
 * Intentionally does NOT touch [PlayerManager], [WatchProgress], Continue Watching, Play Next Episode,
 * or preferred movie/episode sources — exiting the trailer returns cleanly to the detail page.
 */
object TrailerLauncher {

    private val OFFICIAL_YOUTUBE_PACKAGES = listOf(
        "com.google.android.youtube.tv",
        "com.amazon.firetv.youtube",
        "com.google.android.youtube",
    )

    /**
     * Attempts to launch [target] on [context].
     * Returns `true` if a compatible app handled the intent, or `false` if none is installed.
     */
    fun launch(context: Context, target: TrailerTarget): Boolean {
        val pm = context.packageManager
        return when (target.kind) {
            TrailerKind.YOUTUBE -> {
                val watchUri = Uri.parse(target.url)
                // 1. Prefer official installed YouTube TV / Fire TV / mobile apps.
                for (pkg in OFFICIAL_YOUTUBE_PACKAGES) {
                    val pkgIntent = Intent(Intent.ACTION_VIEW, watchUri)
                        .setPackage(pkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pm.resolveActivity(pkgIntent, 0) != null && tryStart(context, pkgIntent)) {
                        return true
                    }
                }
                // 2. Try `vnd.youtube:<id>` scheme if handled by a YouTube client on the box.
                val ytId = target.youtubeId
                if (!ytId.isNullOrBlank()) {
                    val vndIntent = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$ytId"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (pm.resolveActivity(vndIntent, 0) != null && tryStart(context, vndIntent)) {
                        return true
                    }
                }
                // 3. Fall back to generic HTTPS ACTION_VIEW (browser or alternative YouTube handler).
                val webIntent = Intent(Intent.ACTION_VIEW, watchUri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                tryStart(context, webIntent)
            }
            TrailerKind.DIRECT_URL -> {
                val uri = Uri.parse(target.url)
                val videoIntent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "video/*")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pm.resolveActivity(videoIntent, 0) != null && tryStart(context, videoIntent)) {
                    return true
                }
                val fallbackIntent = Intent(Intent.ACTION_VIEW, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                tryStart(context, fallbackIntent)
            }
        }
    }

    private fun tryStart(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.onFailure {
        Log.w("TrailerLauncher", "Unable to launch trailer intent: ${it.javaClass.simpleName}")
    }.getOrDefault(false)
}
