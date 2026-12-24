package com.matflixtv.app.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.matflixtv.app.data.source.StreamRequest

/** A link another app can play: not a network share (our login) or a portal/add-on link still to be resolved. */
fun canOpenExternally(url: String) = url.startsWith("http://") || url.startsWith("https://")

/** Opens [req] in the user's own video player (#77); false when the box has none. Extras: MX Player / Just Player / mpv names. */
fun openExternally(context: Context, req: StreamRequest, title: String, startMs: Long = 0): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(req.url), "video/*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra("title", title).putExtra("position", startMs.toInt())
        .putExtra("headers", req.headers.flatMap { listOf(it.key, it.value) }.toTypedArray()))
    true
} catch (e: ActivityNotFoundException) { false }
