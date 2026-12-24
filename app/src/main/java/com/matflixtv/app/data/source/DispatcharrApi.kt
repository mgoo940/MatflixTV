package com.matflixtv.app.data.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime

/** What a Dispatcharr API key may do: [OK] = record on the server. */
enum class DispatcharrAccess { OK, KEY_REFUSED, NO_RECORDINGS, UNREACHABLE }

/** A recording on the Dispatcharr server; times epoch ms. */
data class ServerRecording(val id: Int, val channelId: Int, val start: Long, val end: Long, val status: String?,
                           val title: String?, val description: String?, val channelName: String?)

/** A Dispatcharr channel as the API knows it: [tvgId] is its guide id (the M3U output may number channels instead). */
data class DispatcharrChannel(val id: Int, val tvgId: String?)

/** Any other non-2xx answer from the Dispatcharr API. */
class DispatcharrHttp(val code: Int) : IOException("Dispatcharr API: HTTP $code")

/** Dispatcharr's REST API, for recordings only (channels and guide come from its outputs). The key goes in a header, never a URL or log. */
class DispatcharrApi(private val base: String, private val key: String, http: OkHttpClient, private val json: Json) {
    // No redirects: OkHttp would carry X-API-Key to wherever one points.
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    private suspend fun call(method: String, path: String, body: JsonObject? = null, query: Map<String, String> = emptyMap()): JsonElement? = withContext(Dispatchers.IO) {
        val url = "$base/api/$path".toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val req = Request.Builder().url(url).header("X-API-Key", key).header("Accept", "application/json")
            .method(method, body?.toString()?.toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { resp ->
            android.util.Log.i("Dispatcharr", "$method /api/$path → ${resp.code}")
            if (!resp.isSuccessful) throw DispatcharrHttp(resp.code)
            resp.body?.string()?.takeIf { it.isNotBlank() }?.let(json::parseToJsonElement)
        }
    }

    /** A list answer, paged ({"results": […]}) or plain. */
    private fun list(e: JsonElement?): List<JsonObject> =
        ((e as? JsonObject)?.get("results") ?: e as? JsonArray)?.let { it as? JsonArray }?.mapNotNull { it as? JsonObject }.orEmpty()

    private fun JsonObject.str(k: String) = (get(k) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(k: String) = (get(k) as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
    private fun time(s: String?) = s?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

    suspend fun check(): DispatcharrAccess = try {
        call("GET", "accounts/users/me/")
        try { call("GET", "channels/recordings/"); DispatcharrAccess.OK }
        catch (e: DispatcharrHttp) { if (e.code == 403 || e.code == 401) DispatcharrAccess.NO_RECORDINGS else throw e }
    } catch (e: DispatcharrHttp) {
        if (e.code == 401 || e.code == 403) DispatcharrAccess.KEY_REFUSED else DispatcharrAccess.UNREACHABLE
    } catch (e: IOException) { DispatcharrAccess.UNREACHABLE }

    /** Channel uuid (the last part of its M3U stream link) → the API's channel. */
    suspend fun channelIds(): Map<String, DispatcharrChannel> = list(call("GET", "channels/channels/"))
        .mapNotNull { c -> c.str("uuid")?.let { u -> c.int("id")?.let { u to DispatcharrChannel(it, c.str("tvg_id")) } } }.toMap()

    suspend fun record(channelId: Int, startUtc: Long, endUtc: Long): Int = (call("POST", "channels/recordings/", buildJsonObject {
        put("channel", channelId); put("start_time", Instant.ofEpochMilli(startUtc).toString()); put("end_time", Instant.ofEpochMilli(endUtc).toString())
    }) as? JsonObject)?.int("id") ?: throw IOException("Dispatcharr API: no recording id")

    suspend fun recordings(): List<ServerRecording> = list(call("GET", "channels/recordings/")).mapNotNull { r ->
        val cp = r["custom_properties"] as? JsonObject
        val prog = cp?.get("program") as? JsonObject
        ServerRecording(r.int("id") ?: return@mapNotNull null, r.int("channel") ?: return@mapNotNull null,
            time(r.str("start_time")) ?: return@mapNotNull null, time(r.str("end_time")) ?: return@mapNotNull null,
            cp?.str("status"), prog?.str("title"), prog?.str("description"), (cp?.get("channel") as? JsonObject)?.str("name") ?: cp?.str("channel_name"))
    }

    suspend fun delete(id: Int) { call("DELETE", "channels/recordings/$id/") }

    /** Ends a running recording early; the server keeps what it saved. */
    suspend fun stop(id: Int) { call("POST", "channels/recordings/$id/stop/", buildJsonObject { }) }

    suspend fun seriesRule(tvgId: String, title: String, channelId: Int) {
        call("POST", "channels/series-rules/", buildJsonObject {
            put("tvg_id", tvgId); put("title", title); put("title_mode", "exact"); put("mode", "all"); put("channel_id", channelId)
        })
        call("POST", "channels/series-rules/evaluate/", buildJsonObject { })
    }

    suspend fun removeSeriesRule(tvgId: String, title: String) {
        call("DELETE", "channels/series-rules/", query = mapOf("tvg_id" to tvgId, "title" to title))
    }

    fun fileUrl(id: Int) = "$base/api/channels/recordings/$id/file/"
}
