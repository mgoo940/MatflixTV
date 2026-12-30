package com.matflixtv.app.data.source

import com.matflixtv.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail
import com.matflixtv.app.data.model.StreamFormat
import com.matflixtv.app.data.security.PASS_TOKEN
import com.matflixtv.app.data.security.USER_TOKEN
import com.matflixtv.app.data.subscription.ExpiryKind
import com.matflixtv.app.data.subscription.XtreamAccountSnapshot
import java.io.IOException

class XtreamAuthException(message: String, @androidx.annotation.StringRes override val resId: Int? = null, override val args: List<Any> = emptyList()) : Exception(message), UiMessage

/**
 * Server connectivity, availability, or unexpected-response failure when communicating with an Xtream server.
 * Extends [IOException] so existing transport error handling stays compatible while setup flows can distinguish
 * server/network problems from explicit credential rejections ([XtreamAuthException]).
 */
class XtreamConnectionException(
    message: String,
    @androidx.annotation.StringRes override val resId: Int? = null,
    override val args: List<Any> = emptyList(),
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : IOException(message, cause), UiMessage

/** True when [e] represents a connectivity, server availability, or unexpected-response failure rather than bad credentials. */
fun isXtreamConnectionFailure(e: Throwable): Boolean {
    if (e is XtreamAuthException) return false
    var cur: Throwable? = e
    while (cur != null) {
        if (cur is XtreamAuthException) return false
        if (cur is XtreamConnectionException || cur is IOException || cur is SerializationException) return true
        cur = cur.cause
    }
    return false
}

/**
 * Inspects an HTTP 401/403 response body before classifying it as an authentication failure.
 * HTML error/WAF pages, empty responses, and generic proxy/CDN blocks return null so they are treated
 * as server connectivity/availability failures instead of incorrect username/password.
 */
internal fun classifyHttp401Or403AsAuth(
    code: Int,
    contentType: String?,
    body: String,
    json: Json,
): XtreamAuthException? {
    val trimmed = body.trim()
    if (trimmed.isEmpty()) return null
    if (contentType?.contains("text/html", ignoreCase = true) == true || trimmed.startsWith("<")) return null
    if (trimmed.startsWith("{")) {
        val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
        val userInfoEl = obj["user_info"] as? JsonObject
        if (userInfoEl != null) {
            val info = runCatching { json.decodeFromJsonElement(XUserInfo.serializer(), userInfoEl) }.getOrNull()
            return info?.message?.let { XtreamAuthException(it) }
                ?: info?.status?.takeIf { info.auth != 1 }?.let { XtreamAuthException("Account $it", R.string.set_b_xt_account, listOf(it)) }
                ?: XtreamAuthException("Login rejected by server (HTTP $code)", R.string.set_b_xt_rejected, listOf(code))
        }
        val textValues = obj.values.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        if (textValues.isNotEmpty() && looksLikeExplicitCredentialRejection(textValues.joinToString(" "))) {
            return XtreamAuthException("Login rejected by server (HTTP $code)", R.string.set_b_xt_rejected, listOf(code))
        }
        return null
    }
    return if (looksLikeExplicitCredentialRejection(trimmed)) {
        XtreamAuthException("Login rejected by server (HTTP $code)", R.string.set_b_xt_rejected, listOf(code))
    } else {
        null
    }
}

private val PROXY_OR_SERVER_BLOCK_MARKERS = listOf(
    "cloudflare", "cf-ray", "attention required", "captcha", "ddos",
    "bad gateway", "service unavailable", "gateway timeout", "maintenance",
    "temporarily unavailable", "upstream", "origin", "geo-blocked", "geoblocked",
    "country blocked", "ip blocked", "ip banned", "security policy", "firewall",
    "waf", "mod_security", "nginx/", "apache/", "openresty", "litespeed",
)

private val EXPLICIT_CREDENTIAL_REJECTION_MARKERS = listOf(
    "invalid username", "invalid password", "wrong username", "wrong password",
    "incorrect username", "incorrect password", "invalid credentials", "wrong credentials",
    "incorrect credentials", "bad credentials", "invalid login", "login failed",
    "authentication failed", "auth failed", "account expired", "account disabled",
    "account banned", "account suspended", "user expired", "user disabled",
    "user not found", "subscription expired", "invalid user", "login rejected",
)

private fun looksLikeExplicitCredentialRejection(text: String): Boolean {
    val lower = text.lowercase()
    if (PROXY_OR_SERVER_BLOCK_MARKERS.any { it in lower }) return false
    return EXPLICIT_CREDENTIAL_REJECTION_MARKERS.any { it in lower }
}

/** Parses `exp_date` from a `user_info` JSON object, distinguishing valid timestamps, explicit no-expiry, and missing/malformed values. */
internal fun parseExpiryField(userInfoObj: JsonObject): Pair<ExpiryKind, Long?> {
    if (!userInfoObj.containsKey("exp_date")) return ExpiryKind.UNKNOWN to null
    val el = userInfoObj["exp_date"]
    if (el == null || el is JsonNull) return ExpiryKind.NO_EXPIRY to null
    val prim = el as? JsonPrimitive ?: return ExpiryKind.UNKNOWN to null
    val raw = prim.content.trim()
    if (raw.isEmpty() || raw.equals("null", ignoreCase = true) || raw.equals("unlimited", ignoreCase = true) || raw == "0") {
        return ExpiryKind.NO_EXPIRY to null
    }
    val seconds = raw.toLongOrNull() ?: return ExpiryKind.UNKNOWN to null
    if (seconds < 0L) return ExpiryKind.UNKNOWN to null
    // Guard against bogus out-of-range timestamps (e.g. millisecond vs second mixup or absurd years).
    val epochMs = if (seconds >= 1_000_000_000_000L) seconds else seconds * 1000L
    if (epochMs < 946_684_800_000L || epochMs > 4_102_444_800_000L) return ExpiryKind.UNKNOWN to null
    return ExpiryKind.TIMESTAMP to epochMs
}

internal fun parseXtreamAccountSnapshot(raw: String, json: Json): XtreamAccountSnapshot {
    val root = try {
        json.parseToJsonElement(raw)
    } catch (e: SerializationException) {
        throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response, cause = e)
    }
    val obj = root as? JsonObject
        ?: throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
    val userInfoEl = obj["user_info"] as? JsonObject
        ?: throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
    val info = try {
        json.decodeFromJsonElement(XUserInfo.serializer(), userInfoEl)
    } catch (e: SerializationException) {
        throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response, cause = e)
    }
    val (expiryKind, expiryMs) = parseExpiryField(userInfoEl)
    return XtreamAccountSnapshot(info, expiryKind, expiryMs)
}

/** Xtream Codes `player_api.php` source (spec §4.1). Credentials are checked once, on first use. */
class XtreamSource(
    baseUrl: String,
    private val username: String,
    private val password: String,
    private val streamFormat: StreamFormat,
    private val http: OkHttpClient,
    private val json: Json,
    private val userAgent: String?,
    /** Optional hook notified whenever an existing auth or account request receives `user_info`. */
    private val onAccountInfo: (suspend (XtreamAccountSnapshot) -> Unit)? = null,
    /** Upper bound on per-category fallback requests when a full list returns empty. */
    private val maxFallbackCategories: Int = DEFAULT_MAX_FALLBACK_CATEGORIES,
    /** Stop probing further fallback categories after this many consecutive failures. */
    private val maxConsecutiveFallbackFailures: Int = DEFAULT_MAX_CONSECUTIVE_FALLBACK_FAILURES,
) : PlaylistSource {

    companion object {
        const val DEFAULT_MAX_FALLBACK_CATEGORIES = 40
        const val DEFAULT_MAX_CONSECUTIVE_FALLBACK_FAILURES = 3
    }

    private val base = baseUrl.trim().trimEnd('/')
    private val baseHttpUrl by lazy { base.toHttpUrl() }

    /** `$base/<kind>/<user>/<pass>/<file>` with every segment percent-encoded. */
    private fun streamUrl(kind: String, file: String): String =
        // Saved without the login (placeholders); the player fills it in, so the database never holds it.
        baseHttpUrl.newBuilder().addPathSegment(kind).addPathSegment(USER_TOKEN).addPathSegment(PASS_TOKEN)
            .addPathSegment(file).build().toString()
    private val authMutex = Mutex()
    private var authenticated = false

    private suspend fun get(action: String?, vararg params: Pair<String, String>): String =
        withBody(action, *params) { it.readUtf8() }

    /** Runs [read] on the response body stream, so large lists are decoded without a full String copy. */
    private suspend fun <T> withBody(action: String?, vararg params: Pair<String, String>, read: (BufferedSource) -> T): T =
        withContext(Dispatchers.IO) {
            coroutineContext.ensureActive()
            val url = "$base/player_api.php".toHttpUrl().newBuilder()
                .addQueryParameter("username", username)
                .addQueryParameter("password", password)
                .apply {
                    action?.let { addQueryParameter("action", it) }
                    params.forEach { (k, v) -> addQueryParameter(k, v) }
                }.build()
            val req = Request.Builder().url(url).apply { userAgent?.let { header("User-Agent", it) } }.build()
            val call = http.newCall(req)
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) call.cancel()
            }
            try {
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    throw XtreamConnectionException(e.message ?: "Unable to connect to server", cause = e)
                }
                response.use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        val snippet = runCatching { resp.peekBody(8 * 1024L).string() }.getOrDefault("")
                        val authError = classifyHttp401Or403AsAuth(resp.code, resp.header("Content-Type"), snippet, json)
                        if (authError != null) throw authError
                        logRefusal(url, req, resp)
                        throw XtreamConnectionException(
                            message = "Xtream request failed: HTTP ${resp.code} ${resp.message}",
                            resId = R.string.set_b_xt_request_failed,
                            args = listOf(resp.code, resp.message),
                            httpCode = resp.code,
                        )
                    }
                    if (!resp.isSuccessful) {
                        logRefusal(url, req, resp)
                        throw XtreamConnectionException(
                            message = "Xtream request failed: HTTP ${resp.code} ${resp.message}",
                            resId = R.string.set_b_xt_request_failed,
                            args = listOf(resp.code, resp.message),
                            httpCode = resp.code,
                        )
                    }
                    val body = resp.body ?: throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
                    val source = body.source()
                    val first = try {
                        firstNonBlankByte(source)
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        throw XtreamConnectionException(e.message ?: "Connection interrupted", cause = e)
                    }
                    if (first == null) {
                        throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
                    }
                    // A web page (wrong address, or a network/provider block page) instead of JSON: say so, not "unexpected JSON token".
                    if (first == '<'.code.toByte()) {
                        logRefusal(url, req, resp)
                        throw XtreamConnectionException("The server sent a web page instead of the playlist", R.string.set_b_web_page)
                    }
                    try {
                        read(source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: XtreamConnectionException) {
                        throw e
                    } catch (e: XtreamAuthException) {
                        throw e
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        throw XtreamConnectionException(e.message ?: "Connection interrupted while reading response", cause = e)
                    }
                }
            } finally {
                cancelHandle?.dispose()
            }
        }

    /**
     * For Send logs: what the panel answered and how it could be reached. A playlist refused on one network but not another
     * (issue: HTTP 512 on a 5G router) points at IPv6 or the user agent. No login: the URL isn't logged.
     */
    private fun logRefusal(url: okhttp3.HttpUrl, req: Request, resp: okhttp3.Response) {
        val body = runCatching { resp.peekBody(300).string() }.getOrDefault("").replace(Regex("\\s+"), " ")
            .let { if (username.isNotEmpty()) it.replace(username, "<user>") else it }.let { if (password.isNotEmpty()) it.replace(password, "<pass>") else it }
        val server = runCatching { java.net.InetAddress.getAllByName(url.host).joinToString { it.hostAddress.orEmpty() } }.getOrDefault("?")
        val boxV6 = runCatching { java.net.NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .any { it is java.net.Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress } }.getOrDefault(false)
        android.util.Log.w("Xtream", "HTTP ${resp.code} '${resp.message}' from ${url.host}:${url.port} [$server], box IPv6 ${if (boxV6) "yes" else "no"}, " +
            "${resp.protocol}, server '${resp.header("Server")}', agent '${req.header("User-Agent") ?: "default"}', body: $body")
    }

    private val knownAccountStatuses = setOf(
        "active", "expired", "disabled", "banned", "suspended", "inactive", "cancelled", "canceled",
    )

    private suspend fun notifyAccountIfRelevant(snapshot: XtreamAccountSnapshot) {
        val info = snapshot.userInfo
        val status = info.status?.trim()?.lowercase()
        val hasAccountState = info.auth == 1 || status in knownAccountStatuses
        if (hasAccountState) {
            try {
                onAccountInfo?.invoke(snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun ensureAuth() = authMutex.withLock {
        if (authenticated) return@withLock
        val snapshot = parseXtreamAccountSnapshot(get(null), json)
        notifyAccountIfRelevant(snapshot)
        val info = snapshot.userInfo
        if (info.auth != 1) {
            throw info.message?.let { XtreamAuthException(it) }
                ?: info.status?.let { XtreamAuthException("Account $it", R.string.set_b_xt_account, listOf(it)) }
                ?: XtreamAuthException("Invalid username or password", R.string.set_b_xt_invalid)
        }
        authenticated = true
    }

    /**
     * Lightweight account verification request (`player_api.php` only; never syncs channels, movies, series, or EPG).
     * Throws [XtreamConnectionException] on connectivity/unexpected-response issues and [XtreamAuthException] when
     * the server rejects invalid credentials without an account status.
     */
    suspend fun fetchAccountDetails(): XtreamAccountSnapshot {
        val snapshot = parseXtreamAccountSnapshot(get(null), json)
        val info = snapshot.userInfo
        val status = info.status?.trim()?.lowercase()
        val knownAccountStatus = status in knownAccountStatuses
        if (info.auth != 1 && !knownAccountStatus) {
            throw info.message?.let { XtreamAuthException(it) }
                ?: XtreamAuthException("Invalid username or password", R.string.set_b_xt_invalid)
        }
        return snapshot
    }

    /** The login's user_info (status, expiry, connections); null when the call fails. */
    suspend fun account(): XUserInfo? = try {
        val snapshot = parseXtreamAccountSnapshot(get(null), json)
        notifyAccountIfRelevant(snapshot)
        snapshot.userInfo
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }

    /** The login's stream limit (user_info.max_connections); null when unknown, 0 or the call fails. */
    suspend fun maxConnections(): Int? = account()?.maxConnections?.takeIf { it > 0 }

    /** The server's time zone (server_info.timezone), which catch-up start times are in; null when unknown or the call fails. */
    suspend fun serverTimeZone(): java.util.TimeZone? = try {
        json.decodeFromString(XAuthResponse.serializer(), get(null)).serverInfo?.let { i ->
            serverZone(i.timezone, i.timeNow, i.timestampNow?.toLongOrNull()).also {
                android.util.Log.i("Xtream", "server time zone ${i.timezone}, clock ${i.timeNow} at ${i.timestampNow}: using ${it?.id} (${it?.rawOffset?.div(60_000)} min)")
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }

    private suspend fun <T> call(action: String, strategy: DeserializationStrategy<T>, vararg params: Pair<String, String>): T {
        ensureAuth()
        return try {
            json.decodeFromString(strategy, get(action, *params))
        } catch (e: SerializationException) {
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response, cause = e)
        }
    }

    private val skippedCount = java.util.concurrent.atomic.AtomicInteger(0)
    /** Kinds whose most recent category response had malformed records skipped, making pruning unsafe. */
    private val partialCategoryKinds = java.util.concurrent.ConcurrentHashMap.newKeySet<Kind>()

    override suspend fun skipped(): Int = skippedCount.get()

    private data class ListDecodeResult<T>(
        val items: List<T>,
        val skipped: Int,
    )

    /**
     * Decodes a list endpoint response:
     * - JSON array `[...]` is streamed directly via [android.util.JsonReader] (`[]` = genuinely empty catalogue),
     *   avoiding intermediate `JsonObject` AST allocations and full-string buffering. Individual malformed records
     *   are skipped instead of discarding valid records; if ALL elements are malformed, throws
     *   [XtreamConnectionException] rather than treating the response as an empty catalogue.
     * - Literal `null` or empty `{}` = genuinely empty catalogue.
     * - PHP associative/sparse object of item objects (`{"0": {...}, "2": {...}}`) is decoded cleanly into items;
     *   if ALL values are malformed, throws [XtreamConnectionException].
     * - Auth rejection objects (`user_info` with `auth != 1`) throw [XtreamAuthException].
     * - Any error object, unexpected JSON structure, or plain text throws [XtreamConnectionException] instead of
     *   silently wiping cached data as an empty list.
     */
    private suspend fun <T> listResult(
        action: String,
        item: KSerializer<T>,
        vararg params: Pair<String, String>,
        streamElement: ((android.util.JsonReader) -> T)? = null,
    ): ListDecodeResult<T> {
        ensureAuth()
        val activeJob = currentCoroutineContext()[kotlinx.coroutines.Job]
        return withBody(action, *params) { body ->
            if (firstNonBlankByte(body) == '['.code.toByte() && streamElement != null) {
                streamJsonArray(action, body, streamElement, activeJob)
            } else {
                decodeNonArrayListResponse(action, body.readUtf8(), item)
            }
        }
    }

    private fun <T> streamJsonArray(
        action: String,
        body: BufferedSource,
        readElement: (android.util.JsonReader) -> T,
        activeJob: kotlinx.coroutines.Job?,
    ): ListDecodeResult<T> {
        val out = ArrayList<T>(256)
        var badElements = 0
        var processed = 0
        val reader = android.util.JsonReader(java.io.BufferedReader(java.io.InputStreamReader(body.inputStream(), Charsets.UTF_8), 32 * 1024))
        reader.isLenient = false
        try {
            reader.beginArray()
            while (reader.hasNext()) {
                if ((++processed and 0xFF) == 0) activeJob?.ensureActive()
                if (reader.peek() == android.util.JsonToken.BEGIN_OBJECT) {
                    try {
                        out += readElement(reader)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalStateException) {
                        badElements++
                        throw e
                    } catch (_: NumberFormatException) {
                        badElements++
                    }
                } else {
                    reader.skipValue()
                    badElements++
                }
            }
            reader.endArray()
            activeJob?.ensureActive()
            if (reader.peek() != android.util.JsonToken.END_DOCUMENT) {
                android.util.Log.w("Xtream", "Unexpected trailing content after JSON array for action=$action")
                throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: XtreamConnectionException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Xtream", "Malformed JSON array for action=$action (${e::class.simpleName})")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response, cause = e)
        } finally {
            runCatching { reader.close() }
        }
        if (out.isEmpty() && badElements > 0) {
            android.util.Log.w("Xtream", "All JSON array elements malformed for action=$action (skipped=$badElements)")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
        }
        if (badElements > 0) {
            skippedCount.addAndGet(badElements)
            android.util.Log.w("Xtream", "Skipped malformed JSON elements for action=$action (decoded=${out.size}, skipped=$badElements)")
        }
        return ListDecodeResult(out, badElements)
    }

    private fun readLenientString(r: android.util.JsonReader): String? = when (r.peek()) {
        android.util.JsonToken.NULL -> { r.nextNull(); null }
        android.util.JsonToken.STRING -> r.nextString().trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        android.util.JsonToken.NUMBER -> r.nextString().trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        android.util.JsonToken.BOOLEAN -> r.nextBoolean().toString()
        else -> { r.skipValue(); null }
    }

    /** Rejects blank, placeholder, non-positive numeric, and path/query-unsafe record IDs. */
    private fun sanitizeRecordId(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        if (lower == "null" || lower == "undefined" || lower == "nan") return null
        val numeric = trimmed.toLongOrNull()
        if (numeric != null && numeric <= 0L) return null
        for (ch in trimmed) {
            if (ch.isISOControl() || ch == '/' || ch == '\\' || ch == '?' || ch == '#') return null
        }
        return trimmed
    }

    private fun readLenientInt(r: android.util.JsonReader): Int? =
        readLenientString(r)?.let { s -> s.toIntOrNull() ?: s.toDoubleOrNull()?.toInt() }

    private fun readLenientDouble(r: android.util.JsonReader): Double? =
        readLenientString(r)?.toDoubleOrNull()

    /** Reads `category_ids` (array or scalar) directly into a lightweight first-usable-id without JsonElement ASTs. */
    private fun readCategoryIdsRaw(r: android.util.JsonReader): JsonElement? = when (r.peek()) {
        android.util.JsonToken.NULL -> { r.nextNull(); null }
        android.util.JsonToken.BEGIN_ARRAY -> {
            val items = ArrayList<JsonElement>(2)
            r.beginArray()
            while (r.hasNext()) {
                readLenientString(r)?.let { items += kotlinx.serialization.json.JsonPrimitive(it) }
            }
            r.endArray()
            if (items.isEmpty()) null else JsonArray(items)
        }
        android.util.JsonToken.STRING, android.util.JsonToken.NUMBER ->
            readLenientString(r)?.let { kotlinx.serialization.json.JsonPrimitive(it) }
        else -> { r.skipValue(); null }
    }

    private fun readXCategory(r: android.util.JsonReader): XCategory {
        var id: String? = null
        var name: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "category_id" -> id = readLenientString(r)
                "category_name" -> name = readLenientString(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return XCategory(categoryId = id, categoryName = name)
    }

    private fun readXLiveStream(r: android.util.JsonReader): XLiveStream {
        var num: Int? = null
        var name: String? = null
        var streamId: String? = null
        var streamIcon: String? = null
        var epgChannelId: String? = null
        var categoryId: String? = null
        var categoryIds: JsonElement? = null
        var tvArchive: Int? = null
        var tvArchiveDuration: Int? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "num" -> num = readLenientInt(r)
                "name" -> name = readLenientString(r)
                "stream_id" -> streamId = readLenientString(r)
                "stream_icon" -> streamIcon = readLenientString(r)
                "epg_channel_id" -> epgChannelId = readLenientString(r)
                "category_id" -> categoryId = readLenientString(r)
                "category_ids" -> categoryIds = readCategoryIdsRaw(r)
                "tv_archive" -> tvArchive = readLenientInt(r)
                "tv_archive_duration" -> tvArchiveDuration = readLenientInt(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return XLiveStream(num, name, streamId, streamIcon, epgChannelId, categoryId, categoryIds, tvArchive, tvArchiveDuration)
    }

    private fun readXVodStream(r: android.util.JsonReader): XVodStream {
        var name: String? = null
        var streamId: String? = null
        var streamIcon: String? = null
        var rating: Double? = null
        var year: Int? = null
        var categoryId: String? = null
        var categoryIds: JsonElement? = null
        var ext: String? = null
        var added: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "name" -> name = readLenientString(r)
                "stream_id" -> streamId = readLenientString(r)
                "stream_icon" -> streamIcon = readLenientString(r)
                "rating" -> rating = readLenientDouble(r)
                "year" -> year = readLenientInt(r)
                "category_id" -> categoryId = readLenientString(r)
                "category_ids" -> categoryIds = readCategoryIdsRaw(r)
                "container_extension" -> ext = readLenientString(r)
                "added" -> added = readLenientString(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return XVodStream(name, streamId, streamIcon, rating, year, categoryId, categoryIds, ext, added)
    }

    private fun readXSeries(r: android.util.JsonReader): XSeries {
        var seriesId: String? = null
        var id: String? = null
        var name: String? = null
        var cover: String? = null
        var rating: Double? = null
        var releaseDate: String? = null
        var releaseDateSnake: String? = null
        var year: Int? = null
        var categoryId: String? = null
        var categoryIds: JsonElement? = null
        var lastModified: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "series_id" -> seriesId = readLenientString(r)
                "id" -> id = readLenientString(r)
                "name" -> name = readLenientString(r)
                "cover" -> cover = readLenientString(r)
                "rating" -> rating = readLenientDouble(r)
                "releaseDate" -> releaseDate = readLenientString(r)
                "release_date" -> releaseDateSnake = readLenientString(r)
                "year" -> year = readLenientInt(r)
                "category_id" -> categoryId = readLenientString(r)
                "category_ids" -> categoryIds = readCategoryIdsRaw(r)
                "last_modified" -> lastModified = readLenientString(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return XSeries(seriesId, id, name, cover, rating, releaseDate, releaseDateSnake, year, categoryId, categoryIds, lastModified)
    }

    private fun <T> decodeNonArrayListResponse(action: String, raw: String, item: KSerializer<T>): ListDecodeResult<T> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            android.util.Log.w("Xtream", "Empty body for list action=$action")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
        }
        if (trimmed.equals("null", ignoreCase = true)) return ListDecodeResult(emptyList(), 0)
        val parsed = try {
            json.parseToJsonElement(trimmed)
        } catch (e: SerializationException) {
            android.util.Log.w("Xtream", "Non-JSON response for list action=$action (${e::class.simpleName})")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response, cause = e)
        }
        if (parsed is JsonNull) return ListDecodeResult(emptyList(), 0)
        if (parsed is JsonArray) {
            val decoded = ArrayList<T>(parsed.size)
            var bad = 0
            for (el in parsed) {
                if (el is JsonObject) {
                    try {
                        decoded += json.decodeFromJsonElement(item, el)
                    } catch (_: SerializationException) {
                        bad++
                    }
                } else {
                    bad++
                }
            }
            if (decoded.isEmpty() && bad > 0) {
                android.util.Log.w("Xtream", "All JSON array elements malformed for action=$action (skipped=$bad)")
                throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
            }
            if (bad > 0) {
                skippedCount.addAndGet(bad)
                android.util.Log.w("Xtream", "Skipped malformed JSON elements for action=$action (decoded=${decoded.size}, skipped=$bad)")
            }
            return ListDecodeResult(decoded, bad)
        }
        val obj = parsed as? JsonObject ?: run {
            android.util.Log.w("Xtream", "Unexpected JSON primitive for list action=$action")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
        }
        if (obj.isEmpty()) return ListDecodeResult(emptyList(), 0)

        // Explicit auth rejection returned instead of a list.
        val userInfoEl = obj["user_info"] as? JsonObject
        if (userInfoEl != null) {
            val info = runCatching { json.decodeFromJsonElement(XUserInfo.serializer(), userInfoEl) }.getOrNull()
            if (info != null && info.auth != 1) {
                throw info.message?.let { XtreamAuthException(it) }
                    ?: info.status?.let { XtreamAuthException("Account $it", R.string.set_b_xt_account, listOf(it)) }
                    ?: XtreamAuthException("Invalid username or password", R.string.set_b_xt_invalid)
            }
            android.util.Log.w("Xtream", "Server returned auth envelope for list action=$action")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
        }

        // Some PHP/XUI panels encode filtered arrays as {"0": {...}, "2": {...}}; accept only when every value is a JSON object
        // and no top-level error envelope keys are present.
        val errorKeys = setOf("error", "errors", "message", "msg", "status", "success", "detail", "server_info")
        val looksLikeItemMap = obj.keys.none { it.lowercase() in errorKeys } && obj.values.all { it is JsonObject }
        if (looksLikeItemMap) {
            val decoded = ArrayList<T>(obj.size)
            var bad = 0
            for (v in obj.values) {
                try {
                    decoded += json.decodeFromJsonElement(item, v)
                } catch (_: SerializationException) {
                    bad++
                }
            }
            if (decoded.isEmpty() && bad > 0) {
                android.util.Log.w("Xtream", "Failed decoding all object-map entries for action=$action (skipped=$bad)")
                throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
            }
            if (bad > 0) {
                skippedCount.addAndGet(bad)
                android.util.Log.w("Xtream", "Skipped malformed object-map entries for action=$action (decoded=${decoded.size}, skipped=$bad)")
            }
            android.util.Log.i("Xtream", "Decoded object-map response for action=$action (count=${decoded.size})")
            return ListDecodeResult(decoded, bad)
        }

        android.util.Log.w("Xtream", "Unexpected JSON object for list action=$action (keys=${obj.keys.size})")
        throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
    }

    /** Peeks past leading whitespace without consuming the body. */
    private fun firstNonBlankByte(body: BufferedSource): Byte? {
        val peek = body.peek()
        while (!peek.exhausted()) {
            val b = peek.readByte()
            if (!b.toInt().toChar().isWhitespace()) return b
        }
        return null
    }

    /**
     * Maps decoded DTO records to domain items, counting items missing required IDs.
     * Throws [XtreamConnectionException] when the response contained records (or skipped malformed JSON elements)
     * yet zero valid domain items could be produced.
     */
    private fun <D, M> mapValidated(
        action: String,
        decoded: ListDecodeResult<D>,
        mapper: (D) -> M?,
    ): Pair<List<M>, Int> {
        var missingId = 0
        val out = ArrayList<M>(decoded.items.size)
        for (item in decoded.items) {
            val mapped = mapper(item)
            if (mapped == null) missingId++ else out += mapped
        }
        if (missingId > 0) skippedCount.addAndGet(missingId)
        val totalSkipped = decoded.skipped + missingId
        if (out.isEmpty() && (decoded.items.isNotEmpty() || decoded.skipped > 0)) {
            android.util.Log.w("Xtream", "All records malformed for action=$action (raw=${decoded.items.size}, skipped=$totalSkipped)")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
        }
        return out to totalSkipped
    }

    private suspend fun categories(action: String, kind: Kind): List<Category> {
        partialCategoryKinds.remove(kind)
        val res = listResult(action, XCategory.serializer(), streamElement = ::readXCategory)
        val (out, totalSkipped) = mapValidated(action, res) { c ->
            val id = sanitizeRecordId(c.categoryId) ?: return@mapValidated null
            Category(id, c.categoryName ?: id, kind)
        }
        if (totalSkipped > 0) partialCategoryKinds.add(kind)
        android.util.Log.i("Xtream", "Categories received for $kind: raw=${res.items.size}, valid=${out.size}, skipped=$totalSkipped")
        return out
    }

    override suspend fun liveCategories() = categories("get_live_categories", Kind.LIVE)
    override suspend fun vodCategories() = categories("get_vod_categories", Kind.MOVIE)
    override suspend fun seriesCategories() = categories("get_series_categories", Kind.SERIES)

    private val liveExt get() = if (streamFormat == StreamFormat.HLS) "m3u8" else "ts"

    private fun XLiveStream.toChannel(): Channel? {
        val id = sanitizeRecordId(streamId) ?: return null
        return Channel(
            remoteId = id,
            categoryRemoteId = resolveCategoryId(categoryId, categoryIds),
            name = name ?: id,
            logo = streamIcon,
            number = num,
            tvgId = epgChannelId,
            streamUrl = streamUrl("live", "$id.$liveExt"),
            // Archive on with no length (#75): offered for a week, as for an M3U channel that doesn't say.
            archiveDays = if (tvArchive == 1) tvArchiveDuration?.takeIf { it > 0 } ?: 7 else null,
        )
    }

    override suspend fun liveChannels(): List<Channel> = fetchLiveChannelsInternal(null).items

    override suspend fun fetchLiveChannels(categories: List<Category>): CatalogueFetch<Channel> =
        fetchLiveChannelsInternal(categories)

    private suspend fun fetchLiveChannelsInternal(knownCategories: List<Category>?): CatalogueFetch<Channel> {
        val fullRes = listResult("get_live_streams", XLiveStream.serializer(), streamElement = ::readXLiveStream)
        val rawSize = fullRes.items.size
        var archiveCount = 0
        var archiveNoLen = 0
        val haveCategories = HashSet<String>(128)
        val seenIds = HashSet<String>(rawSize)
        val fullChannels = ArrayList<Channel>(rawSize)
        var missingId = 0
        for (stream in fullRes.items) {
            if (stream.tvArchive == 1) {
                archiveCount++
                if ((stream.tvArchiveDuration ?: 0) <= 0) archiveNoLen++
            }
            val ch = stream.toChannel()
            if (ch == null) {
                missingId++
            } else {
                ch.categoryRemoteId?.let(haveCategories::add)
                seenIds.add(ch.remoteId)
                fullChannels += ch
            }
        }
        if (missingId > 0) skippedCount.addAndGet(missingId)
        val fullSkipped = fullRes.skipped + missingId
        if (fullChannels.isEmpty() && (rawSize > 0 || fullRes.skipped > 0)) {
            android.util.Log.w("Xtream", "All records malformed for action=get_live_streams (raw=$rawSize, skipped=$fullSkipped)")
            throw XtreamConnectionException("Unexpected response from server", R.string.set_b_xt_unexpected_response)
        }
        val (extraChannels, extraPartial, failedCats) = leftOut(haveCategories, seenIds, knownCategories)
        val merged = if (extraChannels.isEmpty()) fullChannels else {
            fullChannels.ensureCapacity(fullChannels.size + extraChannels.size)
            fullChannels.addAll(extraChannels)
            fullChannels
        }
        android.util.Log.i(
            "Xtream",
            "Live items received: raw=$rawSize, decoded=${merged.size}, skipped=$fullSkipped, " +
                "partial=${fullSkipped > 0 || extraPartial || Kind.LIVE in partialCategoryKinds}, " +
                "catchUp=$archiveCount ($archiveNoLen without a length)",
        )
        return CatalogueFetch(
            items = merged,
            partial = fullSkipped > 0 || extraPartial || Kind.LIVE in partialCategoryKinds,
            keepCategories = failedCats,
        )
    }

    /**
     * Some panels leave a category's channels (often adult ones) out of the full list and only give them when asked for
     * that category (email 11 Dec: "For Adults", 0 channels here, full in other players). Each empty category is asked once,
     * bounded by [maxFallbackCategories] and [maxConsecutiveFallbackFailures].
     */
    private suspend fun leftOut(
        have: Set<String>,
        seen: MutableSet<String>,
        knownCategories: List<Category>?,
    ): Triple<List<Channel>, Boolean, Set<String>> {
        val cats = knownCategories ?: try {
            liveCategories()
        } catch (e: CancellationException) {
            throw e
        } catch (e: XtreamAuthException) {
            throw e
        } catch (_: Exception) {
            return Triple(emptyList(), true, emptySet())
        }
        val allEmpty = cats.map { it.remoteId.trim() }
            .filter { it.isNotEmpty() && it !in have }
            .distinct()
        if (allEmpty.isEmpty()) return Triple(emptyList(), false, emptySet())

        val cap = maxFallbackCategories.coerceAtLeast(0)
        val toQuery = allEmpty.take(cap)
        val unqueried = allEmpty.drop(cap)

        val extra = ArrayList<Channel>()
        val failed = LinkedHashSet<String>(unqueried)
        var consecutiveFailures = 0
        var anySkipped = false
        val failureLimit = maxConsecutiveFallbackFailures.coerceAtLeast(1)

        for ((index, id) in toQuery.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (consecutiveFailures >= failureLimit) {
                failed.addAll(toQuery.subList(index, toQuery.size))
                break
            }
            try {
                val res = listResult("get_live_streams", XLiveStream.serializer(), "category_id" to id, streamElement = ::readXLiveStream)
                val (mapped, skipped) = mapValidated("get_live_streams", res) { stream ->
                    val fixed = if (resolveCategoryId(stream.categoryId, stream.categoryIds) == null) stream.copy(categoryId = id) else stream
                    fixed.toChannel()
                }
                consecutiveFailures = 0
                if (skipped > 0) anySkipped = true
                for (ch in mapped) {
                    if (seen.add(ch.remoteId)) extra += ch
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: XtreamAuthException) {
                throw e
            } catch (_: Exception) {
                failed += id
                consecutiveFailures++
            }
        }
        if (extra.isNotEmpty()) {
            android.util.Log.i("Xtream", "${extra.size} live channels only given per category (${toQuery.size} asked, failed=${failed.size})")
        }
        return Triple(extra, failed.isNotEmpty() || anySkipped, failed)
    }

    /** Xtream dates are unix seconds as text; 0 or junk = none. */
    private fun unixMs(s: String?): Long? = s?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.times(1000)

    private fun XVodStream.toMovie(): Movie? {
        val id = sanitizeRecordId(streamId) ?: return null
        return Movie(
            remoteId = id,
            categoryRemoteId = resolveCategoryId(categoryId, categoryIds),
            name = name ?: id,
            poster = streamIcon,
            year = year,
            rating = rating,
            streamUrl = streamUrl("movie", "$id.${containerExtension ?: "mp4"}"),
            added = unixMs(added),
        )
    }

    private fun XSeries.toSeries(): Series? {
        val sid = sanitizeRecordId(seriesId) ?: sanitizeRecordId(id) ?: return null
        val catId = resolveCategoryId(categoryId, categoryIds)
        val year = yearOf(releaseDate ?: releaseDateSnake) ?: year
        return Series(sid, catId, name ?: sid, cover, year, rating, unixMs(lastModified))
    }

    override suspend fun movies(): List<Movie> = fetchMoviesInternal(null).items

    override suspend fun fetchMovies(categories: List<Category>): CatalogueFetch<Movie> =
        fetchMoviesInternal(categories)

    private suspend fun fetchMoviesInternal(knownCategories: List<Category>?): CatalogueFetch<Movie> =
        fetchVodOrSeries(
            kind = Kind.MOVIE,
            action = "get_vod_streams",
            serializer = XVodStream.serializer(),
            streamElement = ::readXVodStream,
            knownCategories = knownCategories,
            loadCategories = { vodCategories() },
            remoteIdOf = { it.remoteId },
            withFallbackCategory = { dto, catId ->
                if (resolveCategoryId(dto.categoryId, dto.categoryIds) == null) dto.copy(categoryId = catId) else dto
            },
            toModel = { it.toMovie() },
        )

    override suspend fun movieDetail(id: String): MovieDetail {
        val r = call("get_vod_info", XVodInfo.serializer(), "vod_id" to id)
        val info = r.info.asObjectOrNull()?.let { json.decodeFromJsonElement(XVodInfoInfo.serializer(), it) }
        val movie = (r.movieData ?: XVodStream(streamId = id)).let { it.copy(streamId = it.streamId ?: id) }.toMovie()!!
            .let { m ->
                m.copy(
                    name = if (m.name == id) info?.name ?: m.name else m.name,
                    poster = m.poster ?: info?.movieImage,
                    year = m.year ?: yearOf(info?.releasedate),
                    rating = m.rating ?: info?.rating,
                )
            }
        return MovieDetail(
            movie = movie,
            backdrop = firstUrl(info?.backdropPath),
            plot = info?.plot,
            genre = info?.genre,
            director = info?.director,
            cast = info?.cast ?: info?.actors,
            durationSecs = info?.durationSecs,
            height = videoHeight(info?.video),
            trailer = info?.youtubeTrailer?.trim()?.takeIf { it.isNotEmpty() }
                ?: info?.trailer?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    override suspend fun series(): List<Series> = fetchSeriesInternal(null).items

    override suspend fun fetchSeries(categories: List<Category>): CatalogueFetch<Series> =
        fetchSeriesInternal(categories)

    private suspend fun fetchSeriesInternal(knownCategories: List<Category>?): CatalogueFetch<Series> =
        fetchVodOrSeries(
            kind = Kind.SERIES,
            action = "get_series",
            serializer = XSeries.serializer(),
            streamElement = ::readXSeries,
            knownCategories = knownCategories,
            loadCategories = { seriesCategories() },
            remoteIdOf = { it.remoteId },
            withFallbackCategory = { dto, catId ->
                if (resolveCategoryId(dto.categoryId, dto.categoryIds) == null) dto.copy(categoryId = catId) else dto
            },
            toModel = { it.toSeries() },
        )

    /**
     * Fetches movies or series from the full list endpoint; when the full endpoint returns a genuinely
     * empty response (`[]`, `null`, `{}` with 0 malformed records), performs a single bounded per-category
     * fallback pass.
     *
     * Data-protection guarantees:
     * - Responses where all records are malformed throw [XtreamConnectionException].
     * - If all attempted per-category fallback requests fail, throws [XtreamConnectionException].
     * - If any records were skipped or any category failed/was omitted due to bounds or consecutive failures,
     *   marks [CatalogueFetch.partial] = true and reports [CatalogueFetch.keepCategories] so existing entries,
     *   favourites, and watch history are never deleted.
     * - Legitimately empty catalogues (all categories queried and succeeded with 0 records) return `partial = false`.
     * - [CancellationException] and [XtreamAuthException] always propagate immediately.
     */
    private suspend fun <D, M> fetchVodOrSeries(
        kind: Kind,
        action: String,
        serializer: KSerializer<D>,
        streamElement: (android.util.JsonReader) -> D,
        knownCategories: List<Category>?,
        loadCategories: suspend () -> List<Category>,
        remoteIdOf: (M) -> String,
        withFallbackCategory: (D, String) -> D,
        toModel: (D) -> M?,
    ): CatalogueFetch<M> {
        val catPartial = kind in partialCategoryKinds
        val fullRes = listResult(action, serializer, streamElement = streamElement)
        val (fullItems, fullSkipped) = mapValidated(action, fullRes, toModel)
        if (fullItems.isNotEmpty()) {
            android.util.Log.i(
                "Xtream",
                "$kind items received: raw=${fullRes.items.size}, decoded=${fullItems.size}, skipped=$fullSkipped, partial=${fullSkipped > 0 || catPartial}",
            )
            return CatalogueFetch(items = fullItems, partial = fullSkipped > 0 || catPartial)
        }

        // Full list was genuinely empty (0 raw records, 0 skipped): try bounded per-category fallback once.
        val cats = knownCategories ?: loadCategories()
        val distinctCatIds = cats.map { it.remoteId.trim() }.filter { it.isNotEmpty() }.distinct()
        if (distinctCatIds.isEmpty()) {
            android.util.Log.i("Xtream", "$kind catalogue is empty (0 categories)")
            return CatalogueFetch(items = emptyList(), partial = catPartial)
        }

        val cap = maxFallbackCategories.coerceAtLeast(0)
        val failureLimit = maxConsecutiveFallbackFailures.coerceAtLeast(1)
        val toQuery = distinctCatIds.take(cap)
        val unqueriedCatIds = LinkedHashSet(distinctCatIds.drop(cap))
        val failedCatIds = LinkedHashSet<String>()
        val seen = HashSet<String>()
        val recovered = ArrayList<M>()
        var succeededCats = 0
        var consecutiveFailures = 0
        var anySkipped = false
        var firstError: Throwable? = null

        for ((index, catId) in toQuery.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (consecutiveFailures >= failureLimit) {
                unqueriedCatIds.addAll(toQuery.subList(index, toQuery.size))
                android.util.Log.w(
                    "Xtream",
                    "Stopping $kind per-category fallback after $consecutiveFailures consecutive failures (probed=$index, unqueried=${unqueriedCatIds.size})",
                )
                break
            }
            try {
                val res = listResult(action, serializer, "category_id" to catId, streamElement = streamElement)
                val (mapped, skipped) = mapValidated(action, res) { dto ->
                    toModel(withFallbackCategory(dto, catId))
                }
                succeededCats++
                consecutiveFailures = 0
                if (skipped > 0) anySkipped = true
                for (item in mapped) {
                    if (seen.add(remoteIdOf(item))) recovered += item
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: XtreamAuthException) {
                throw e
            } catch (e: Exception) {
                failedCatIds += catId
                consecutiveFailures++
                if (firstError == null) firstError = e
                android.util.Log.w(
                    "Xtream",
                    "Per-category fallback failed for kind=$kind categoryId=$catId error=${e::class.simpleName}",
                )
            }
        }

        if (succeededCats == 0 && failedCatIds.isNotEmpty()) {
            val err = firstError
            if (err is XtreamConnectionException) throw err
            throw XtreamConnectionException(
                message = err?.message ?: "All $kind category fallback requests failed",
                resId = R.string.set_b_xt_unexpected_response,
                cause = err,
            )
        }

        val keepCats = failedCatIds + unqueriedCatIds
        val partial = keepCats.isNotEmpty() || anySkipped || catPartial
        android.util.Log.i(
            "Xtream",
            "$kind per-category fallback complete: count=${recovered.size}, succeededCats=$succeededCats, " +
                "failedCats=${failedCatIds.size}, unqueriedCats=${unqueriedCatIds.size}, partial=$partial",
        )
        return CatalogueFetch(items = recovered, partial = partial, keepCategories = keepCats)
    }

    override suspend fun seriesDetail(id: String): SeriesDetail {
        val r = call("get_series_info", XSeriesInfo.serializer(), "series_id" to id)
        val info = r.info.asObjectOrNull()?.let { json.decodeFromJsonElement(XSeriesInfoInfo.serializer(), it) }
        // `episodes` is normally {"1":[…],"2":[…]} but may be a flat array or [] when empty.
        val groups: List<Pair<Int?, JsonElement>> = when (val e = r.episodes) {
            is JsonObject -> e.entries.map { (season, eps) -> season.toIntOrNull() to eps }
            is JsonArray -> listOf(null to e)
            else -> emptyList()
        }
        val episodes = groups.flatMap { (seasonKey, eps) ->
            (eps as? JsonArray).orEmpty().mapNotNull { el ->
                val ep = (el as? JsonObject)?.let { json.decodeFromJsonElement(XEpisode.serializer(), it) } ?: return@mapNotNull null
                val epId = ep.id ?: return@mapNotNull null
                val epInfo = ep.info.asObjectOrNull()?.let { json.decodeFromJsonElement(XEpisodeInfo.serializer(), it) }
                Episode(
                    remoteId = epId,
                    season = ep.season ?: seasonKey ?: 1,
                    number = ep.episodeNum ?: 0,
                    title = ep.title ?: "Episode ${ep.episodeNum ?: ""}".trim(),
                    plot = epInfo?.plot,
                    thumb = epInfo?.movieImage,
                    durationSecs = epInfo?.durationSecs,
                    streamUrl = streamUrl("series", "$epId.${ep.containerExtension ?: "mp4"}"),
                )
            }
        }.sortedWith(compareBy({ it.season }, { it.number }))
        val series = Series(
            remoteId = id,
            categoryRemoteId = info?.categoryId,
            name = info?.name ?: id,
            poster = info?.cover,
            year = yearOf(info?.releaseDate),
            rating = info?.rating,
        )
        // Providers sometimes repeat an episode id; duplicate list keys crash the detail screen.
        return SeriesDetail(
            series = series,
            backdrop = firstUrl(info?.backdropPath),
            plot = info?.plot,
            genre = info?.genre,
            episodes = episodes.distinctBy { it.remoteId },
            trailer = info?.youtubeTrailer?.trim()?.takeIf { it.isNotEmpty() }
                ?: info?.trailer?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    override fun epgUrls() = listOf(
        baseHttpUrl.newBuilder().addPathSegment("xmltv.php")
            .addQueryParameter("username", USER_TOKEN).addQueryParameter("password", PASS_TOKEN).build().toString()
    )
}
