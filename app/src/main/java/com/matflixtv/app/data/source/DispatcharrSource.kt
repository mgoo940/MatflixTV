package com.matflixtv.app.data.source

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import com.matflixtv.app.R
import java.io.IOException

/** A typed Dispatcharr address cut back to scheme://host[:port] (a pasted /output/m3u?… link, trailing slash or no scheme). */
fun dispatcharrBase(address: String): String {
    val a = address.trim().let { if ("://" in it) it else "http://$it" }
    val u = a.toHttpUrlOrNull() ?: return a.trimEnd('/')
    return u.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')
}

/** Dispatcharr's network access setting (M3U/EPG) refused this box: HTTP 403 from its outputs. */
class DispatcharrBlocked : IOException("Dispatcharr output: HTTP 403"), UiMessage {
    override val resId: Int? = R.string.dis_blocked
    override val args: List<Any> = emptyList()
}

/** Dispatcharr: channels and guide from the server's own M3U and XMLTV outputs (no login needed for either). */
class DispatcharrSource(server: String, http: OkHttpClient, userAgent: String?, private val base: String = dispatcharrBase(server),
                        private val m3u: M3uSource = M3uSource("$base/output/m3u", listOf("$base/output/epg"), http, userAgent)) : PlaylistSource by m3u {

    private suspend fun <T> output(f: suspend () -> T): T = try { f() } catch (e: UiIOException) {
        if (e.resId == R.string.set_b_m3u_request_failed && e.args.firstOrNull() == 403) throw DispatcharrBlocked() else throw e
    }

    override suspend fun liveCategories() = output { m3u.liveCategories() }
    override suspend fun liveChannels() = output { m3u.liveChannels() }
    override suspend fun vodCategories() = output { m3u.vodCategories() }
    override suspend fun movies() = output { m3u.movies() }
    override suspend fun seriesCategories() = output { m3u.seriesCategories() }
    override suspend fun series() = output { m3u.series() }
}
