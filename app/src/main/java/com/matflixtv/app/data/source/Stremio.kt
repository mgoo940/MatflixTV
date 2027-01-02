package com.matflixtv.app.data.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.matflixtv.app.R
import com.matflixtv.app.data.model.Category
import com.matflixtv.app.data.model.Channel
import com.matflixtv.app.data.model.Episode
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.model.Movie
import com.matflixtv.app.data.model.MovieDetail
import com.matflixtv.app.data.model.Series
import com.matflixtv.app.data.model.SeriesDetail
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** [code] is the API's error code (3 = wrong password); [text] its message. */
class StremioException(val code: Int, val text: String) : java.io.IOException("Stremio: $code $text"), UiMessage {
    override val resId: Int? get() = if (code == 3) R.string.set_b_stremio_wrong_login else R.string.set_b_stremio_failed
    override val args: List<Any> get() = if (code == 3) emptyList() else listOf(text)
}

/** Raised when a confirmed-expired Stremio session cannot be used and direct add-on fallback is disabled or unavailable. */
class StremioSessionExpiredException(
    val providerId: Long,
    message: String = "Stremio session expired",
) : java.io.IOException(message)

/**
 * Raised when Stremio returns a missing, malformed, or partially corrupted `addonCollectionGet` payload.
 * Never classified as an expired session and never allowed to overwrite or clear cached fallback add-ons.
 */
class StremioMalformedResponseException(message: String) : java.io.IOException(message)

/**
 * Raised internally when an in-flight Stremio request is superseded by a session reconnect, account
 * replacement, add-on/credential change, or provider removal. Extends [CancellationException] so callers
 * treat the obsolete result as cancelled rather than a playback or session-expiry error.
 */
class StremioStaleSessionException(
    val providerId: Long,
) : CancellationException("Stremio session superseded for provider $providerId")

/** Classified failure reasons for Stremio playback resolution so users see accurate, actionable messages. */
enum class StremioStreamFailureReason {
    SESSION_EXPIRED,
    AUTH_UNAVAILABLE,
    ADDON_UNAVAILABLE,
    ADDON_TIMEOUT,
    NO_PLAYABLE_STREAMS,
    SOURCE_PLAYBACK_FAILED,
}

/** Result of resolving playable streams from Stremio add-ons for a title or episode. */
sealed interface StremioStreamResult {
    data class Success(
        val streams: List<Pair<String, String>>,
        val fallbackActive: Boolean = false,
    ) : StremioStreamResult

    data class Failure(
        val reason: StremioStreamFailureReason,
        val fallbackActive: Boolean = false,
    ) : StremioStreamResult
}

private val STREMIO_SESSION_EXPIRED_PHRASES = listOf(
    "session does not exist",
    "user does not exist",
    "invalid session",
    "session expired",
    "session has expired",
    "invalid authkey",
    "invalid auth key",
    "authkey does not exist",
    "auth key does not exist",
    "not authenticated",
    "unauthenticated",
)

/**
 * Returns `true` ONLY when [error] (or its cause chain) is an explicit Stremio invalid/expired session
 * error: Stremio API error code `1` whose message confirms that the session/user/authKey is invalid or
 * no longer exists.
 *
 * Generic code 1 errors, network timeouts, HTTP 5xx/404 responses, add-on errors, and empty/torrent-only
 * stream responses return `false`.
 */
fun isStremioSessionExpiredError(error: Throwable?): Boolean {
    var cur = error
    var depth = 0
    while (cur != null && depth < 6) {
        if (cur is StremioSessionExpiredException) return true
        if (cur is StremioException) {
            if (cur.code != 1) return false
            val msg = cur.text.trim().lowercase(java.util.Locale.ROOT)
            if (msg.isEmpty()) return false
            return STREMIO_SESSION_EXPIRED_PHRASES.any { phrase -> msg.contains(phrase) }
        }
        cur = cur.cause
        depth++
    }
    return false
}

internal fun isTimeoutError(error: Throwable?): Boolean {
    var cur = error
    var depth = 0
    while (cur != null && depth < 6) {
        if (cur is SocketTimeoutException || cur is InterruptedIOException) return true
        val msg = cur.message?.lowercase(java.util.Locale.ROOT).orEmpty()
        if ("timeout" in msg || "timed out" in msg) return true
        cur = cur.cause
        depth++
    }
    return false
}

/** Saved instead of a stream link: the stream is looked up when it plays (add-ons answer per title). "stremio:movie/tt123". */
const val STREMIO_PLAY = "stremio:"

private fun JsonElement?.str(key: String) = (this as? JsonObject)?.get(key)?.let { it as? JsonPrimitive }?.contentOrNull
private fun JsonElement?.arr(key: String) = ((this as? JsonObject)?.get(key) as? JsonArray).orEmpty()

private suspend fun OkHttpClient.json(json: Json, r: Request): JsonElement = withContext(Dispatchers.IO) {
    newCall(r).execute().use { resp ->
        if (!resp.isSuccessful) throw StremioException(resp.code, "HTTP ${resp.code} ${r.url.host}")
        json.parseToJsonElement(resp.body!!.string())
    }
}

/**
 * Sign-in and account API client for Stremio (`api.strem.io` / `link.stremio.com`).
 *
 * Note on Stremio session lifetime: Stremio's public API issues a static `authKey` via `login` or
 * `link.stremio.com/api/v2/read` and does not expose an official refresh/renewal token endpoint.
 * Callers should never store raw passwords or invent undocumented renewal endpoints; instead,
 * [StremioSessionManager] confirms explicit invalid-session responses before invalidating and can
 * activate direct add-on fallback using encrypted cached manifest URLs when enabled.
 */
class StremioAuth(private val http: OkHttpClient, private val json: Json, private val api: String = "https://api.strem.io", private val link: String = "https://link.stremio.com") {
    private val manifestPermits = Semaphore(4)
    private val inFlightAddons = ConcurrentHashMap<String, CompletableDeferred<List<StremioAddon>>>()

    private val probeHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .build()
    }

    /** The result object, or throws the API's error. */
    private suspend fun call(r: Request): JsonElement {
        val e = http.json(json, r)
        (e as? JsonObject)?.get("error")?.takeIf { it is JsonObject }?.let { throw StremioException(it.jsonObject["code"]?.jsonPrimitive?.intOrNull ?: 0, it.str("message").orEmpty()) }
        return (e as? JsonObject)?.get("result") ?: e
    }
    private fun post(path: String, vararg kv: Pair<String, Any>) = Request.Builder().url("$api/api/$path")
        .post(JsonObject(kv.associate { (k, v) -> k to when (v) { is JsonElement -> v; is Boolean -> JsonPrimitive(v); else -> JsonPrimitive(v.toString()) } }).toString().toRequestBody("application/json".toMediaType())).build()

    /** A code to enter (or a QR to scan) at [StremioLink.url]. */
    suspend fun createLink(): StremioLink = call(Request.Builder().url("$link/api/v2/create?type=Create").build()).let { res ->
        val code = res.str("code")?.trim().orEmpty()
        if (code.isEmpty()) throw StremioException(0, "Invalid link code response")
        val url = res.str("link")?.trim().orEmpty().ifEmpty { "$link/?code=$code" }
        StremioLink(code, url)
    }

    // shortcut: the read reply before approval wasn't seen (it errors "Invalid or expired token"), so any error means "not yet"; the caller makes a new code after a while.
    /** The account's key once [code] was approved; null while waiting. */
    suspend fun readLink(code: String): String? =
        runCatching { call(Request.Builder().url("$link/api/v2/read?type=Read&code=$code").build()).str("authKey") }.getOrNull()

    suspend fun withPassword(email: String, password: String): String =
        call(post("login", "type" to "Login", "email" to email, "password" to password, "facebook" to false)).str("authKey")
            ?: throw StremioException(0, "no authKey")

    /**
     * The add-ons installed on the account (or direct add-on URLs), in order.
     * Deduplicates simultaneous identical in-flight requests and bounds concurrent manifest fetches.
     */
    suspend fun addons(authKey: String): List<StremioAddon> {
        val key = StremioSessionManager.tokenDigest(authKey)
        val candidate = CompletableDeferred<List<StremioAddon>>()
        val existing = inFlightAddons.putIfAbsent(key, candidate)
        if (existing != null) return existing.await()
        return try {
            val result = addonUrls(authKey)?.let { urls ->
                coroutineScope {
                    urls.map { u ->
                        async {
                            manifestPermits.withPermit {
                                runCatching { addon(u) }.onFailure {
                                    android.util.Log.w("Stremio", "Add-on not loaded: ${u.substringAfter("://").substringBefore('/')} (${it.javaClass.simpleName})")
                                }.getOrNull()
                            }
                        }
                    }.awaitAll()
                }.filterNotNull().ifEmpty { throw StremioException(0, "no add-on answered") }
            } ?: account(authKey)
            candidate.complete(result)
            result
        } catch (t: Throwable) {
            candidate.completeExceptionally(t)
            throw t
        } finally {
            inFlightAddons.remove(key, candidate)
        }
    }

    /** One add-on, from its manifest's address (#42). */
    suspend fun addon(url: String): StremioAddon = StremioAddon.of(url, http.json(json, Request.Builder().url(url).header("Accept", "application/json").build()))
        .also { if (it.id.isEmpty()) throw StremioException(0, "not an add-on") }

    /** Performs a single manual availability check for an add-on manifest URL without logging the URL. */
    suspend fun testAddon(url: String): StremioAddonHealth = try {
        val parsed = StremioAddon.of(url, probeHttp.json(json, Request.Builder().url(url).header("Accept", "application/json").build()))
        if (parsed.id.isNotEmpty()) StremioAddonHealth.AVAILABLE else StremioAddonHealth.UNAVAILABLE
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        if (isTimeoutError(t)) StremioAddonHealth.TIMEOUT else StremioAddonHealth.UNAVAILABLE
    }

    private suspend fun account(authKey: String): List<StremioAddon> =
        parseAccountAddonsResponse(
            call(post("addonCollectionGet", "type" to "AddonCollectionGet", "authKey" to authKey, "update" to true)),
        )

    /**
     * Fetches the normalized Stremio account identifier (email or user ID) for [authKey] during sign-in/reconnect
     * so reconnecting can verify same-account continuity without transferring data across different accounts.
     */
    suspend fun userIdentity(authKey: String): String? {
        if (addonUrls(authKey) != null || authKey.isBlank()) return null
        val res = call(post("getUser", "type" to "GetUser", "authKey" to authKey))
        val userObj = (res as? JsonObject)?.get("user") as? JsonObject ?: res as? JsonObject
        val email = userObj?.str("email")?.trim()?.takeIf { it.isNotEmpty() }
        if (email != null) return email.lowercase(java.util.Locale.ROOT)
        return userObj?.str("_id")?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * The account's Continue watching, from its library: as Stremio's own rule, an item with a position that's still in the
     * library or only watched (temp). A series' position is on its last video ("tt…:season:episode").
     */
    suspend fun continueWatching(authKey: String): List<ResumePoint> = if (addonUrls(authKey) != null) emptyList() else
        call(post("datastoreGet", "type" to "DatastoreGet", "authKey" to authKey, "collection" to "libraryItem", "ids" to JsonArray(emptyList()), "all" to true))
            .let { it as? JsonArray ?: JsonArray(emptyList()) }.mapNotNull { i ->
                val o = i as? JsonObject ?: return@mapNotNull null
                val st = o["state"] as? JsonObject ?: return@mapNotNull null
                val off = st["timeOffset"]?.jsonPrimitive?.longOrNull ?: 0
                val removed = o["removed"]?.jsonPrimitive?.booleanOrNull == true
                if (off <= 0 || (removed && o["temp"]?.jsonPrimitive?.booleanOrNull != true)) return@mapNotNull null
                val id = o.str("_id") ?: return@mapNotNull null
                val at = st.str("lastWatched")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
                val dur = st["duration"]?.jsonPrimitive?.longOrNull ?: 0
                when (o.str("type")) {
                    "movie" -> ResumePoint(Kind.MOVIE, id, "", off, dur, at)
                    "series" -> st.str("video_id")?.let { ResumePoint(Kind.SERIES, id, it, off, dur, at) }
                    else -> null
                }
            }

    /**
     * Saves where [p] was left in the account's library, as Stremio's apps do: the existing item with its state updated, or
     * a new temp item (watched, not added to the library) with every field Stremio's apps expect.
     */
    suspend fun saveProgress(authKey: String, p: ProgressReport, now: Long = System.currentTimeMillis()) {
        if (addonUrls(authKey) != null) return // no account to save to
        val old = call(post("datastoreGet", "type" to "DatastoreGet", "authKey" to authKey, "collection" to "libraryItem",
            "ids" to JsonArray(listOf(JsonPrimitive(p.remoteId))), "all" to false)).let { (it as? JsonArray)?.firstOrNull() as? JsonObject }
        val iso = java.time.Instant.ofEpochMilli(now).toString()
        val was = old?.get("state") as? JsonObject
        fun n(k: String) = was?.get(k)?.jsonPrimitive?.longOrNull ?: 0
        val state = JsonObject((was ?: JsonObject(mapOf("timeWatched" to JsonPrimitive(0), "overallTimeWatched" to JsonPrimitive(0),
            "watched" to kotlinx.serialization.json.JsonNull, "noNotif" to JsonPrimitive(false)))) + mapOf(
            "lastWatched" to JsonPrimitive(iso),
            "timeOffset" to JsonPrimitive(if (p.watched) 0 else p.positionMs),
            "duration" to JsonPrimitive(p.durationMs.takeIf { it > 0 } ?: n("duration")),
            "video_id" to JsonPrimitive(p.episode.ifEmpty { p.remoteId }),
            "timesWatched" to JsonPrimitive(n("timesWatched") + if (p.watched) 1 else 0),
            "flaggedWatched" to JsonPrimitive(if (p.watched) 1 else if (p.positionMs == 0L) 0 else n("flaggedWatched")),
        ))
        val item = JsonObject((old ?: JsonObject(mapOf(
            "_id" to JsonPrimitive(p.remoteId), "name" to JsonPrimitive(p.title), "type" to JsonPrimitive(if (p.kind == Kind.MOVIE) "movie" else "series"),
            "poster" to (p.poster?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull), "posterShape" to JsonPrimitive("poster"),
            "removed" to JsonPrimitive(true), "temp" to JsonPrimitive(true), "_ctime" to JsonPrimitive(iso),
            "behaviorHints" to JsonObject(mapOf("defaultVideoId" to kotlinx.serialization.json.JsonNull, "featuredVideoId" to kotlinx.serialization.json.JsonNull,
                "hasScheduledVideos" to JsonPrimitive(false))),
        ))) + mapOf("_mtime" to JsonPrimitive(iso), "state" to state))
        call(post("datastorePut", "type" to "DatastorePut", "authKey" to authKey, "collection" to "libraryItem", "changes" to JsonArray(listOf(item))))
    }

    /** Movie and series catalogs as (key, "Catalog · Add-on", kind): one needing a search or genre to answer is left out. */
    fun catalogs(addons: List<StremioAddon>): List<Triple<String, String, Kind>> = addons.flatMap { a -> a.catalogs.map { Triple(it.key, "${it.name} · ${a.name}", it.kind) } }
}

/**
 * Strictly validates the `result` payload of Stremio's `addonCollectionGet` API.
 *
 * Only a JSON object containing a valid `addons` JSON array where every element is a well-formed
 * add-on object (valid HTTP(S) `transportUrl` + JSON object `manifest` with a non-blank `id`) is
 * accepted as authoritative — including a genuine empty `addons: []` array.
 *
 * Missing, `null`, non-array, or partially corrupted responses throw [StremioMalformedResponseException]
 * so the encrypted fallback cache is never overwritten or wiped by a broken API response.
 */
internal fun parseAccountAddonsResponse(result: JsonElement): List<StremioAddon> {
    val root = result as? JsonObject
        ?: throw StremioMalformedResponseException("Stremio addonCollectionGet result is not a JSON object")
    val addonsEl = root["addons"]
        ?: throw StremioMalformedResponseException("Stremio addonCollectionGet response is missing addons field")
    val addonsArr = addonsEl as? JsonArray
        ?: throw StremioMalformedResponseException("Stremio addonCollectionGet addons field is not a JSON array")
    if (addonsArr.isEmpty()) return emptyList()
    val parsed = ArrayList<StremioAddon>(addonsArr.size)
    for ((index, element) in addonsArr.withIndex()) {
        val obj = element as? JsonObject
            ?: throw StremioMalformedResponseException("Stremio add-on entry[$index] is not a JSON object")
        val rawUrl = (obj["transportUrl"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
        if (rawUrl.isNullOrEmpty() || rawUrl.toHttpUrlOrNull() == null) {
            throw StremioMalformedResponseException("Stremio add-on entry[$index] has missing or invalid transportUrl")
        }
        val manifest = obj["manifest"] as? JsonObject
            ?: throw StremioMalformedResponseException("Stremio add-on entry[$index] has missing or invalid manifest")
        val manifestId = (manifest["id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
        if (manifestId.isNullOrEmpty()) {
            throw StremioMalformedResponseException("Stremio add-on entry[$index] manifest is missing id")
        }
        parsed += StremioAddon.of(rawUrl, manifest)
    }
    return parsed
}

/** Saved in place of an account key: add-ons added by their addresses (#42, for Nuvio users), which may hold keys of their own. */
const val STREMIO_ADDONS = "addons:"
fun addonUrls(authKey: String): List<String>? = authKey.takeIf { it.startsWith(STREMIO_ADDONS) }?.removePrefix(STREMIO_ADDONS)?.lines()?.filter { it.isNotBlank() }

/** Stremio's own title catalog: with stream add-ons only there would be nothing to list. */
const val CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

/** "stremio://host/…/manifest.json", a host or a configure page → its manifest's address; null if it can't be one. */
fun addonManifest(typed: String): String? {
    val t = typed.trim().replace(Regex("^stremio://"), "https://").let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
    val base = t.substringBefore('#').trimEnd('/').removeSuffix("/configure")
    val u = if (base.substringBefore('?').endsWith("/manifest.json")) base else "$base/manifest.json"
    return u.takeIf { it.toHttpUrlOrNull() != null && ' ' !in it }
}

data class StremioLink(val code: String, val url: String)

data class StremioCatalog(
    val key: String,
    val type: String,
    val id: String,
    val name: String,
    val kind: Kind,
    val supportsSkip: Boolean = false,
)

/** One add-on: where it lives, what it lists and whether it answers streams / details for a type and id. */
data class StremioAddon(
    val base: String,
    val id: String,
    val name: String,
    val catalogs: List<StremioCatalog>,
    private val resources: List<Triple<String, Set<String>?, List<String>?>>,
    val version: String = "",
    val manifestUrl: String = "$base/manifest.json",
    val configurationRequired: Boolean = false,
    val searchCatalogs: List<StremioCatalog> = emptyList(),
) {
    /** Answers [resource] ("stream", "meta") for [type] and [id] (its idPrefixes, when it lists any). */
    fun serves(resource: String, type: String, id: String) = resources.any { (name, types, prefixes) ->
        name == resource && (types == null || type in types) && (prefixes == null || prefixes.any { id.startsWith(it) })
    }

    /** True if this add-on declares [resource] (e.g. `"stream"`, `"meta"`, `"catalog"`). */
    fun supportsResource(resource: String): Boolean = resources.any { it.first == resource }

    /** Distinct content types declared across catalogues and resources (e.g. `"movie"`, `"series"`). */
    fun supportedContentTypes(): List<String> {
        val out = LinkedHashSet<String>()
        catalogs.forEach { out += it.type }
        searchCatalogs.forEach { out += it.type }
        resources.forEach { (_, types, _) -> types?.forEach { if (it == "movie" || it == "series") out += it } }
        return out.toList()
    }

    companion object {
        fun of(transportUrl: String, m: JsonElement): StremioAddon {
            val types = m.arr("types").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet().ifEmpty { null }
            val prefixes = m.arr("idPrefixes").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.ifEmpty { null }
            // A resource is "stream", or {name, types, idPrefixes} narrowing the manifest's own.
            val res = m.arr("resources").mapNotNull { r ->
                if (r is JsonPrimitive) Triple(r.content, types, prefixes)
                else r.str("name")?.let { n -> Triple(n, r.arr("types").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet().ifEmpty { types }, r.arr("idPrefixes").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.ifEmpty { prefixes }) }
            }
            val id = m.str("id").orEmpty()
            val version = m.str("version").orEmpty()
            val configReq = ((m as? JsonObject)?.get("behaviorHints") as? JsonObject)?.get("configurationRequired")?.jsonPrimitive?.booleanOrNull == true
            val searchCats = ArrayList<StremioCatalog>()
            val cats = m.arr("catalogs").mapNotNull { c ->
                val typeStr = c.str("type") ?: return@mapNotNull null
                val kind = when (typeStr) { "movie" -> Kind.MOVIE; "series" -> Kind.SERIES; else -> return@mapNotNull null }
                val cid = c.str("id") ?: return@mapNotNull null
                val supportsSkip = c.arr("extra").any { e -> (e as? JsonObject)?.str("name") == "skip" } ||
                    c.arr("extraSupported").any { (it as? JsonPrimitive)?.contentOrNull == "skip" }
                val catObj = StremioCatalog("$id/$typeStr/$cid", typeStr, cid, c.str("name") ?: cid, kind, supportsSkip = supportsSkip)
                val supportsSearch = c.arr("extra").any { e -> (e as? JsonObject)?.str("name") == "search" } ||
                    c.arr("extraSupported").any { (it as? JsonPrimitive)?.contentOrNull == "search" } ||
                    c.arr("extraRequired").any { (it as? JsonPrimitive)?.contentOrNull == "search" }
                if (supportsSearch) searchCats += catObj
                val required = c.arr("extra").any { e -> (e as? JsonObject)?.get("isRequired")?.jsonPrimitive?.contentOrNull == "true" } || c.arr("extraRequired").isNotEmpty()
                if (required) return@mapNotNull null
                catObj
            }
            return StremioAddon(
                base = transportUrl.removeSuffix("/manifest.json").trimEnd('/'),
                id = id,
                name = m.str("name") ?: id,
                catalogs = cats,
                resources = res,
                version = version,
                manifestUrl = transportUrl,
                configurationRequired = configReq,
                searchCatalogs = searchCats,
            )
        }
    }
}

/**
 * A Stremio account's add-ons as a playlist's VOD (no live): their movie and series catalogs (capped, they are open-ended)
 * as categories. Links are [STREMIO_PLAY] ids; [stream] / [streamsResult] asks the stream add-ons at play time with
 * bounded concurrency, in-flight deduplication, and optional direct add-on fallback when a session expires.
 */
class StremioSource(
    private val authKey: String,
    private val skip: Set<String>,
    private val auth: StremioAuth,
    private val http: OkHttpClient,
    private val json: Json,
    private val cinemetaBase: String = CINEMETA.removeSuffix("/manifest.json"),
    private val providerId: Long = 0L,
    private val providerName: String = "Stremio",
    private val sessionManager: StremioSessionManager? = null,
    private val allowAddonFallback: suspend () -> Boolean = { true },
    private val resolveAuthKey: (suspend () -> String?)? = null,
) : PlaylistSource {
    private val requestPermits = Semaphore(4)
    private val inFlightMeta = ConcurrentHashMap<String, CompletableDeferred<JsonElement?>>()
    private val inFlightStreams = ConcurrentHashMap<String, CompletableDeferred<StremioStreamResult>>()

    @Volatile private var activeAuthKey: String = authKey
    @Volatile private var addonCache: List<StremioAddon>? = null
    @Volatile private var usingFallbackAddons: Boolean = false
    @Volatile private var cachedSessionRevision: Long = -1L
    private val failedCatalogCount = java.util.concurrent.atomic.AtomicInteger(0)

    override suspend fun skipped(): Int = failedCatalogCount.get()

    private suspend fun refreshActiveAuthKey(): String {
        val resolved = resolveAuthKey?.invoke()?.takeIf { it.isNotBlank() }
        if (resolved != null) {
            activeAuthKey = resolved
        }
        return activeAuthKey
    }

    private fun syncRevisionAndClearIfChanged(sm: StremioSessionManager): Boolean {
        val currentRevision = sm.sessionRevision.value
        if (cachedSessionRevision != currentRevision) {
            addonCache = null
            usingFallbackAddons = false
            cachedSessionRevision = currentRevision
            val metas = inFlightMeta.values.toList()
            inFlightMeta.clear()
            metas.forEach { it.cancel() }
            val streams = inFlightStreams.values.toList()
            inFlightStreams.clear()
            streams.forEach { it.cancel() }
            return true
        }
        return false
    }

    private fun checkSessionCurrent(session: StremioSessionHandle?, key: String = activeAuthKey) {
        val sm = sessionManager ?: return
        if (providerId <= 0L || session == null) return
        if (sm.isStaleSession(providerId, key, session.generation)) {
            throw StremioStaleSessionException(providerId)
        }
    }

    private suspend fun addons(
        userInitiated: Boolean = false,
        allowBackgroundPrompt: Boolean = true,
    ): List<StremioAddon> {
        val sm = sessionManager
        if (sm == null || providerId <= 0L) {
            val key = activeAuthKey
            return addonCache ?: auth.addons(key).also { addonCache = it }
        }
        sm.ensureLoaded()
        if (syncRevisionAndClearIfChanged(sm)) {
            refreshActiveAuthKey()
        }
        val key = activeAuthKey
        val directOnly = addonUrls(key) != null
        val session = sm.captureSession(providerId, key)
        checkSessionCurrent(session, key)
        if (directOnly) {
            addonCache?.let { return it }
            val loaded = auth.addons(key)
            val accepted = sm.recordDirectAddons(
                providerId = providerId,
                addons = loaded,
                expectedGeneration = session.generation,
            )
            if (!accepted || sm.isStaleSession(providerId, key, session.generation)) {
                throw StremioStaleSessionException(providerId)
            }
            usingFallbackAddons = false
            addonCache = loaded
            cachedSessionRevision = sm.sessionRevision.value
            return loaded
        }
        val fallbackOn = allowAddonFallback()
        if (sm.isInvalidated(providerId, key)) {
            if (fallbackOn) {
                addonCache?.takeIf { usingFallbackAddons }?.let { return it }
                val cachedUrls = sm.getCachedAddonUrls(providerId)
                if (cachedUrls.isNotEmpty()) {
                    val directLoaded = auth.addons(STREMIO_ADDONS + cachedUrls.joinToString("\n"))
                    checkSessionCurrent(session, key)
                    val applied = sm.setFallbackActive(providerId, true, expectedGeneration = session.generation)
                    if (!applied || sm.isStaleSession(providerId, key, session.generation)) {
                        throw StremioStaleSessionException(providerId)
                    }
                    usingFallbackAddons = true
                    addonCache = directLoaded
                    cachedSessionRevision = sm.sessionRevision.value
                    return directLoaded
                }
            }
            checkSessionCurrent(session, key)
            sm.setFallbackActive(providerId, false, expectedGeneration = session.generation)
            if (userInitiated) {
                sm.notifyAlreadyInvalidated(
                    providerId = providerId,
                    providerName = providerName,
                    authKey = key,
                    userInitiated = true,
                    fallbackActive = false,
                    expectedGeneration = session.generation,
                )
            }
            throw StremioSessionExpiredException(providerId)
        }

        addonCache?.takeIf { !usingFallbackAddons }?.let { return it }
        return try {
            val loaded = auth.addons(key)
            val accepted = sm.recordAuthSuccess(
                providerId = providerId,
                authKey = key,
                addons = loaded,
                expectedGeneration = session.generation,
            )
            if (!accepted || sm.isStaleSession(providerId, key, session.generation)) {
                throw StremioStaleSessionException(providerId)
            }
            usingFallbackAddons = false
            addonCache = loaded
            cachedSessionRevision = sm.sessionRevision.value
            loaded
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val outcome = sm.confirmAndReportError(
                providerId = providerId,
                providerName = providerName,
                authKey = key,
                operation = "addonCollectionGet",
                error = t,
                userInitiated = userInitiated,
                fallbackAllowed = fallbackOn,
                expectedGeneration = session.generation,
                allowBackgroundPrompt = allowBackgroundPrompt,
                confirmAuth = { candidateKey -> auth.userIdentity(candidateKey) },
            )
            when (outcome) {
                StremioAuthConfirmOutcome.IGNORED_STALE_TOKEN -> {
                    throw StremioStaleSessionException(providerId)
                }
                StremioAuthConfirmOutcome.AUTO_RECONNECTED -> {
                    val freshKey = refreshActiveAuthKey()
                    if (freshKey.isBlank()) throw StremioSessionExpiredException(providerId)
                    val newSession = sm.captureSession(providerId, freshKey)
                    checkSessionCurrent(newSession, freshKey)
                    val retried = auth.addons(freshKey)
                    val accepted = sm.recordAuthSuccess(
                        providerId = providerId,
                        authKey = freshKey,
                        addons = retried,
                        expectedGeneration = newSession.generation,
                    )
                    if (!accepted || sm.isStaleSession(providerId, freshKey, newSession.generation)) {
                        throw StremioStaleSessionException(providerId)
                    }
                    usingFallbackAddons = false
                    addonCache = retried
                    cachedSessionRevision = sm.sessionRevision.value
                    retried
                }
                StremioAuthConfirmOutcome.CONFIRMED_EXPIRED -> {
                    checkSessionCurrent(session, key)
                    if (fallbackOn) {
                        val cachedUrls = sm.getCachedAddonUrls(providerId)
                        if (cachedUrls.isNotEmpty()) {
                            val directLoaded = auth.addons(STREMIO_ADDONS + cachedUrls.joinToString("\n"))
                            checkSessionCurrent(session, key)
                            val applied = sm.setFallbackActive(providerId, true, expectedGeneration = session.generation)
                            if (!applied || sm.isStaleSession(providerId, key, session.generation)) {
                                throw StremioStaleSessionException(providerId)
                            }
                            usingFallbackAddons = true
                            addonCache = directLoaded
                            cachedSessionRevision = sm.sessionRevision.value
                            return directLoaded
                        }
                    }
                    throw StremioSessionExpiredException(providerId)
                }
                StremioAuthConfirmOutcome.RECOVERED_VALID -> {
                    checkSessionCurrent(session, key)
                    val retried = auth.addons(key)
                    val accepted = sm.recordAuthSuccess(
                        providerId = providerId,
                        authKey = key,
                        addons = retried,
                        expectedGeneration = session.generation,
                    )
                    if (!accepted || sm.isStaleSession(providerId, key, session.generation)) {
                        throw StremioStaleSessionException(providerId)
                    }
                    usingFallbackAddons = false
                    addonCache = retried
                    cachedSessionRevision = sm.sessionRevision.value
                    retried
                }
                else -> {
                    checkSessionCurrent(session, key)
                    throw t
                }
            }
        }
    }

    private suspend fun catalogs(kind: Kind) = addons().flatMap { a -> a.catalogs.filter { it.kind == kind && it.key !in skip }.map { a to it } }

    private suspend fun get(url: String) = http.json(json, Request.Builder().url(url).header("Accept", "application/json").build())

    private fun JsonElement.requireMetasArray(): JsonArray {
        val obj = this as? JsonObject
            ?: throw StremioMalformedResponseException("Stremio catalog response is not a JSON object")
        val metas = obj["metas"] as? JsonArray
            ?: throw StremioMalformedResponseException("Stremio catalog response missing or malformed 'metas' array")
        return metas
    }

    private data class CatalogItemsResult(
        val metas: List<JsonElement>,
        val partial: Boolean,
    )

    /**
     * Fetches a Stremio catalogue up to [MAX] unique titles in add-on ranking order.
     *
     * - Validates that every response contains a JSON `metas` array so missing or malformed payloads
     *   are never treated as confirmed empty catalogues.
     * - Respects [StremioCatalog.supportsSkip] advertised by the manifest so fixed-length catalogues
     *   that do not declare `skip` finish after the first response without requesting `/skip=...`.
     * - Deduplicates items within the same catalogue while preserving ranking order.
     * - Stops cleanly on empty, short, repeated/stalled, or [MAX_CATALOG_PAGES]-bounded pages.
     * - Marks the result [CatalogItemsResult.partial] = true when a subsequent pagination page (`skip > 0`)
     *   fails or returns malformed data, while retaining already-fetched pages; first-page failures propagate
     *   so previously cached catalogue memberships remain untouched.
     */
    private suspend fun items(a: StremioAddon, c: StremioCatalog, fetched: (Int, Int?) -> Unit = { _, _ -> }): CatalogItemsResult {
        val out = ArrayList<JsonElement>()
        val seenIds = HashSet<String>()
        var rawSkip = 0
        var pageIndex = 0
        var partial = false
        while (out.size < MAX && pageIndex < MAX_CATALOG_PAGES) {
            val url = "${a.base}/catalog/${c.type}/${c.id}" + (if (pageIndex == 0) "" else "/skip=$rawSkip") + ".json"
            val page = try {
                get(url).requireMetasArray()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (pageIndex == 0) throw t
                partial = true
                runCatching {
                    android.util.Log.w("Stremio", "${a.name} ${c.name} page skip=$rawSkip failed (${t.javaClass.simpleName}); keeping ${out.size} fetched titles as partial")
                }
                break
            }
            if (page.isEmpty()) break
            var addedThisPage = 0
            for (el in page) {
                val id = el.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (seenIds.add(id)) {
                    out += el
                    addedThisPage++
                    if (out.size >= MAX) break
                }
            }
            fetched(minOf(out.size, MAX), null)
            rawSkip += page.size
            pageIndex++
            if (!c.supportsSkip) break
            if (addedThisPage == 0) break // repeated or stalled page: prevent infinite pagination
            if (page.size < 10) break // short page is the last
        }
        return CatalogItemsResult(out.take(MAX), partial)
    }

    private fun year(m: JsonElement?) = (m.str("releaseInfo") ?: m.str("year"))?.take(4)?.toIntOrNull()
    private fun rating(m: JsonElement?) = (m as? JsonObject)?.get("imdbRating")?.let { (it as? JsonPrimitive)?.doubleOrNull ?: it.jsonPrimitive.contentOrNull?.toDoubleOrNull() }
    private fun movie(m: JsonElement, cat: String?) = Movie(m.str("id")!!, cat, m.str("name").orEmpty(), m.str("poster"), year(m), rating(m), "${STREMIO_PLAY}movie/${m.str("id")}")
    private fun series(m: JsonElement, cat: String?) = Series(m.str("id")!!, cat, m.str("name").orEmpty(), m.str("poster"), year(m), rating(m))

    private data class CatalogFetchOutcome<T>(
        val key: String,
        val items: List<T>,
        val failed: Boolean,
        val partial: Boolean,
    )

    /**
     * Fetches all catalogues for [kind], preserving per-catalogue memberships across overlapping catalogues
     * (deduplication is per-catalogue inside [items]) and reporting failed ([CatalogueFetch.keepCategories])
     * and partially paginated ([CatalogueFetch.partialCategories]) catalogues accurately.
     */
    private suspend fun <T> fetchAllCatalogs(kind: Kind, make: (JsonElement, String) -> T): CatalogueFetch<T> = coroutineScope {
        val cats = catalogs(kind)
        val session = sessionManager?.takeIf { providerId > 0L }?.captureSession(providerId, activeAuthKey)
        val outcomes = cats.map { (a, c) ->
            async {
                requestPermits.withPermit {
                    try {
                        val result = items(a, c)
                        checkSessionCurrent(session)
                        if (result.partial) {
                            failedCatalogCount.incrementAndGet()
                            sessionManager?.takeIf { providerId > 0L }?.recordTransientError(
                                providerId = providerId,
                                operation = "catalog",
                                isAddon = true,
                                expectedGeneration = session?.generation,
                            )
                        }
                        val mapped = result.metas.filter { it.str("id") != null }.map { make(it, c.key) }
                        CatalogFetchOutcome(c.key, mapped, failed = false, partial = result.partial)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (it: Throwable) {
                        failedCatalogCount.incrementAndGet()
                        runCatching { android.util.Log.w("Stremio", "${a.name} ${c.name} failed (${it.javaClass.simpleName})") }
                        sessionManager?.takeIf { providerId > 0L }?.recordTransientError(
                            providerId = providerId,
                            operation = "catalog",
                            isAddon = true,
                            expectedGeneration = session?.generation,
                        )
                        CatalogFetchOutcome<T>(c.key, emptyList(), failed = true, partial = false)
                    }
                }
            }
        }.awaitAll()
        checkSessionCurrent(session)
        val keepCats = outcomes.filter { it.failed }.mapTo(LinkedHashSet()) { it.key }
        val partialCats = outcomes.filter { it.partial }.mapTo(LinkedHashSet()) { it.key }
        CatalogueFetch(
            items = outcomes.flatMap { it.items },
            partial = keepCats.isNotEmpty() || partialCats.isNotEmpty(),
            keepCategories = keepCats,
            partialCategories = partialCats,
        )
    }

    override suspend fun liveCategories(): List<Category> = emptyList()
    override suspend fun liveChannels(): List<Channel> = emptyList()
    override fun epgUrls(): List<String> = emptyList()
    override suspend fun vodCategories() = catalogs(Kind.MOVIE).map { (a, c) -> Category(c.key, "${c.name} · ${a.name}", Kind.MOVIE) }
    override suspend fun seriesCategories() = catalogs(Kind.SERIES).map { (a, c) -> Category(c.key, "${c.name} · ${a.name}", Kind.SERIES) }
    override suspend fun movies() = fetchAllCatalogs(Kind.MOVIE) { m, cat -> movie(m, cat) }.items
    override suspend fun series() = fetchAllCatalogs(Kind.SERIES) { m, cat -> series(m, cat) }.items
    override suspend fun fetchMovies(categories: List<Category>): CatalogueFetch<Movie> =
        fetchAllCatalogs(Kind.MOVIE) { m, cat -> movie(m, cat) }
    override suspend fun fetchSeries(categories: List<Category>): CatalogueFetch<Series> =
        fetchAllCatalogs(Kind.SERIES) { m, cat -> series(m, cat) }
    // Catalogs are rankings (Popular, New…) with no "changed since": always the whole catalog (up to MAX).
    override suspend fun moviesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit) = catalog(Kind.MOVIE, cat, fetched) { m, c -> movie(m, c) }
    override suspend fun seriesIn(cat: String, since: Long?, fetched: (Int, Int?) -> Unit) = catalog(Kind.SERIES, cat, fetched) { m, c -> series(m, c) }
    private suspend fun <T> catalog(kind: Kind, cat: String, fetched: (Int, Int?) -> Unit, make: (JsonElement, String) -> T): LibraryPage<T> {
        val (a, c) = catalogs(kind).first { it.second.key == cat }
        val session = sessionManager?.takeIf { providerId > 0L }?.captureSession(providerId, activeAuthKey)
        var failed = false
        var partial = false
        val metas = requestPermits.withPermit {
            try {
                val result = items(a, c, fetched)
                partial = result.partial
                if (partial) {
                    failedCatalogCount.incrementAndGet()
                    sessionManager?.takeIf { providerId > 0L }?.recordTransientError(
                        providerId = providerId,
                        operation = "catalog",
                        isAddon = true,
                        expectedGeneration = session?.generation,
                    )
                }
                result.metas
            } catch (ce: CancellationException) {
                throw ce
            } catch (it: Throwable) {
                failed = true
                failedCatalogCount.incrementAndGet()
                runCatching { android.util.Log.w("Stremio", "${a.name} ${c.name} failed (${it.javaClass.simpleName})") }
                sessionManager?.takeIf { providerId > 0L }?.recordTransientError(
                    providerId = providerId,
                    operation = "catalog",
                    isAddon = true,
                    expectedGeneration = session?.generation,
                )
                emptyList()
            }
        }
        checkSessionCurrent(session)
        return metas.filter { it.str("id") != null }.map { make(it, cat) }.let {
            LibraryPage(it, it.size, changesOnly = false, failed = failed, partial = partial)
        }
    }

    private suspend fun meta(type: String, id: String, allowBackgroundPrompt: Boolean = true): JsonElement? {
        sessionManager?.takeIf { providerId > 0L }?.let { sm ->
            if (syncRevisionAndClearIfChanged(sm)) refreshActiveAuthKey()
        }
        val key = "$type:$id"
        val candidate = CompletableDeferred<JsonElement?>()
        val existing = inFlightMeta.putIfAbsent(key, candidate)
        if (existing != null) return existing.await()
        return try {
            val result = fetchMeta(type, id, allowBackgroundPrompt = allowBackgroundPrompt)
            candidate.complete(result)
            result
        } catch (t: Throwable) {
            candidate.completeExceptionally(t)
            throw t
        } finally {
            inFlightMeta.remove(key, candidate)
        }
    }

    private suspend fun fetchMeta(type: String, id: String, allowBackgroundPrompt: Boolean = true): JsonElement? {
        val list = addons(userInitiated = false, allowBackgroundPrompt = allowBackgroundPrompt)
        val session = sessionManager?.takeIf { providerId > 0L }?.captureSession(providerId, activeAuthKey)
        val found = list.filter { it.serves("meta", type, id) }.firstNotNullOfOrNull { a ->
            requestPermits.withPermit {
                try {
                    (get("${a.base}/meta/$type/$id.json") as? JsonObject)?.get("meta")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
        }
        checkSessionCurrent(session)
        if (found != null) return found
        // Remote search titles discovered via Cinemeta fallback may not have Cinemeta in an addons:-only list.
        val hasCinemeta = list.any { it.base.equals(cinemetaBase, ignoreCase = true) || it.id.contains("cinemeta", ignoreCase = true) }
        if (!hasCinemeta && id.startsWith("tt", ignoreCase = true)) {
            val fallbackMeta = requestPermits.withPermit {
                try {
                    (get("$cinemetaBase/meta/$type/$id.json") as? JsonObject)?.get("meta")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            checkSessionCurrent(session)
            return fallbackMeta
        }
        return null
    }

    private fun List<JsonElement>.names() = mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString().ifEmpty { null }

    override suspend fun movieDetail(id: String): MovieDetail {
        val m = meta("movie", id) ?: throw StremioException(404, "no details for $id")
        val mins = m.str("runtime")?.takeWhile { it.isDigit() }?.toIntOrNull()
        return MovieDetail(
            movie = movie(m, null),
            backdrop = m.str("background"),
            plot = m.str("description"),
            genre = m.arr("genres").names(),
            director = m.arr("director").names(),
            cast = m.arr("cast").take(6).names(),
            durationSecs = mins?.times(60),
            trailer = extractStremioMetaTrailer(m),
        )
    }

    override suspend fun seriesDetail(id: String): SeriesDetail =
        parseSeriesDetail(meta("series", id, allowBackgroundPrompt = true) ?: throw StremioException(404, "no details for $id"))

    /** Fetches series metadata/episodes for background unified enrichment without popping a Stremio reconnect modal. */
    suspend fun seriesDetailForEnrichment(id: String): SeriesDetail =
        parseSeriesDetail(meta("series", id, allowBackgroundPrompt = false) ?: throw StremioException(404, "no details for $id"))

    private fun parseSeriesDetail(m: JsonElement): SeriesDetail {
        val eps = m.arr("videos").mapNotNull { v ->
            val vid = v.str("id") ?: return@mapNotNull null
            val season = (v as JsonObject)["season"]?.jsonPrimitive?.intOrNull ?: 0
            val number = (v["episode"] ?: v["number"])?.jsonPrimitive?.intOrNull ?: 0
            Episode(vid, season, number, v.str("name") ?: v.str("title").orEmpty(), v.str("overview") ?: v.str("description"), v.str("thumbnail"), null, "${STREMIO_PLAY}series/$vid")
        }.filter { it.season > 0 }.sortedWith(compareBy({ it.season }, { it.number })) // season 0: specials and trailers
        return SeriesDetail(
            series = series(m, null),
            backdrop = m.str("background"),
            plot = m.str("description"),
            genre = m.arr("genres").names(),
            episodes = eps,
            trailer = extractStremioMetaTrailer(m),
        )
    }

    /**
     * Resolves all playable direct HTTP(S) links across matching stream add-ons with bounded concurrency,
     * in-flight deduplication, and accurate failure classification (session expired, auth unavailable,
     * add-on timeout, add-on unavailable, or no playable direct streams).
     */
    suspend fun streamsResult(play: String, userInitiated: Boolean = true): StremioStreamResult {
        sessionManager?.takeIf { providerId > 0L }?.let { sm ->
            if (syncRevisionAndClearIfChanged(sm)) refreshActiveAuthKey()
        }
        val candidate = CompletableDeferred<StremioStreamResult>()
        val existing = inFlightStreams.putIfAbsent(play, candidate)
        if (existing != null) return existing.await()
        return try {
            val result = resolveStreamsUncached(play, userInitiated)
            candidate.complete(result)
            result
        } catch (t: Throwable) {
            candidate.completeExceptionally(t)
            throw t
        } finally {
            inFlightStreams.remove(play, candidate)
        }
    }

    private suspend fun resolveStreamsUncached(play: String, userInitiated: Boolean): StremioStreamResult {
        val (type, id) = play.removePrefix(STREMIO_PLAY).split('/', limit = 2).takeIf { it.size == 2 }
            ?: return StremioStreamResult.Failure(StremioStreamFailureReason.NO_PLAYABLE_STREAMS)
        val preSession = sessionManager?.takeIf { providerId > 0L }?.captureSession(providerId, activeAuthKey)
        checkSessionCurrent(preSession)
        val loadedAddons = try {
            addons(userInitiated = userInitiated)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: StremioSessionExpiredException) {
            checkSessionCurrent(preSession)
            return StremioStreamResult.Failure(StremioStreamFailureReason.SESSION_EXPIRED, fallbackActive = false)
        } catch (t: Throwable) {
            checkSessionCurrent(preSession)
            val reason = if (isStremioSessionExpiredError(t)) {
                StremioStreamFailureReason.SESSION_EXPIRED
            } else {
                StremioStreamFailureReason.AUTH_UNAVAILABLE
            }
            return StremioStreamResult.Failure(reason, fallbackActive = usingFallbackAddons)
        }

        // Capture post-addon session handle so seamless automatic recovery does not look stale during stream fetches.
        val session = sessionManager?.takeIf { providerId > 0L }?.captureSession(providerId, activeAuthKey)
        val matching = loadedAddons.filter { it.serves("stream", type, id) }
        if (matching.isEmpty()) {
            checkSessionCurrent(session)
            return StremioStreamResult.Failure(StremioStreamFailureReason.NO_PLAYABLE_STREAMS, fallbackActive = usingFallbackAddons)
        }

        data class AddonStreamOutcome(
            val links: List<Pair<String, String>>,
            val timedOut: Boolean = false,
            val failed: Boolean = false,
        )

        val outcomes = coroutineScope {
            matching.map { a ->
                async {
                    requestPermits.withPermit {
                        try {
                            val streams = get("${a.base}/stream/$type/$id.json").arr("streams")
                            val direct = streams.mapNotNull { s ->
                                val url = s.str("url")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                                val label = listOfNotNull(s.str("name"), s.str("title") ?: s.str("description"))
                                    .joinToString(" · ")
                                    .replace(Regex("""\s*\n\s*"""), " ")
                                    .trim()
                                label.ifEmpty { a.name }.take(140) to url
                            }
                            AddonStreamOutcome(links = direct)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            runCatching { android.util.Log.w("Stremio", "${a.name} streams failed (${t.javaClass.simpleName})") }
                            AddonStreamOutcome(links = emptyList(), timedOut = isTimeoutError(t), failed = true)
                        }
                    }
                }
            }.awaitAll()
        }

        checkSessionCurrent(session)
        val allLinks = outcomes.flatMap { it.links }
        if (allLinks.isNotEmpty()) {
            return StremioStreamResult.Success(allLinks, fallbackActive = usingFallbackAddons)
        }
        val anyTimedOut = outcomes.any { it.timedOut }
        val anyFailed = outcomes.any { it.failed }
        val reason = when {
            anyTimedOut -> StremioStreamFailureReason.ADDON_TIMEOUT
            anyFailed -> StremioStreamFailureReason.ADDON_UNAVAILABLE
            else -> StremioStreamFailureReason.NO_PLAYABLE_STREAMS
        }
        if (anyFailed && sessionManager != null && providerId > 0L) {
            sessionManager.recordTransientError(providerId, "stream", isAddon = true, expectedGeneration = session?.generation)
        }
        return StremioStreamResult.Failure(reason, fallbackActive = usingFallbackAddons)
    }

    /** The first direct link the account's stream add-ons give for [play] (a [STREMIO_PLAY] link), in add-on order; null if none. */
    suspend fun stream(play: String): String? = when (val res = streamsResult(play, userInitiated = true)) {
        is StremioStreamResult.Success -> res.streams.firstOrNull()?.second
        is StremioStreamResult.Failure -> null
    }

    /** #41: every direct link for [play] across the stream add-ons, as (label, url) in add-on order; the label is the add-on's own name and title lines. */
    suspend fun streams(play: String): List<Pair<String, String>> = when (val res = streamsResult(play, userInitiated = true)) {
        is StremioStreamResult.Success -> res.streams
        is StremioStreamResult.Failure -> emptyList()
    }

    // Account-authenticated watch-history sync is suspended while direct add-on fallback is active (or session expired).
    override suspend fun resumePoints(): List<ResumePoint> {
        val sm = sessionManager
        if (sm != null && providerId > 0L) {
            sm.ensureLoaded()
            if (syncRevisionAndClearIfChanged(sm)) refreshActiveAuthKey()
        }
        val key = activeAuthKey
        val session = sm?.takeIf { providerId > 0L }?.captureSession(providerId, key)
        if (sm != null && providerId > 0L && (sm.isStaleSession(providerId, key, session?.generation) || sm.isFallbackActive(providerId) || sm.isInvalidated(providerId, key))) {
            return emptyList()
        }
        return try {
            val points = auth.continueWatching(key)
            if (sm != null && providerId > 0L && sm.isStaleSession(providerId, key, session?.generation)) {
                return emptyList()
            }
            points
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (sm != null && providerId > 0L) {
                val outcome = sm.confirmAndReportError(
                    providerId = providerId,
                    providerName = providerName,
                    authKey = key,
                    operation = "datastoreGet",
                    error = t,
                    userInitiated = false,
                    fallbackAllowed = allowAddonFallback(),
                    expectedGeneration = session?.generation,
                    confirmAuth = { candidateKey -> auth.userIdentity(candidateKey) },
                )
                if (outcome == StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                    val freshKey = refreshActiveAuthKey()
                    if (freshKey.isNotBlank()) {
                        val newSession = sm.captureSession(providerId, freshKey)
                        return try {
                            val retried = auth.continueWatching(freshKey)
                            if (sm.isStaleSession(providerId, freshKey, newSession.generation)) emptyList() else retried
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            emptyList()
                        }
                    }
                }
            }
            emptyList()
        }
    }

    override suspend fun reportProgress(p: ProgressReport) {
        val sm = sessionManager
        if (sm != null && providerId > 0L) {
            sm.ensureLoaded()
            if (syncRevisionAndClearIfChanged(sm)) refreshActiveAuthKey()
        }
        val key = activeAuthKey
        val session = sm?.takeIf { providerId > 0L }?.captureSession(providerId, key)
        if (sm != null && providerId > 0L && (sm.isStaleSession(providerId, key, session?.generation) || sm.isFallbackActive(providerId) || sm.isInvalidated(providerId, key))) {
            return
        }
        try {
            auth.saveProgress(key, p)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (sm != null && providerId > 0L) {
                val outcome = sm.confirmAndReportError(
                    providerId = providerId,
                    providerName = providerName,
                    authKey = key,
                    operation = "datastorePut",
                    error = t,
                    userInitiated = false,
                    fallbackAllowed = allowAddonFallback(),
                    expectedGeneration = session?.generation,
                    confirmAuth = { candidateKey -> auth.userIdentity(candidateKey) },
                )
                if (outcome == StremioAuthConfirmOutcome.AUTO_RECONNECTED) {
                    val freshKey = refreshActiveAuthKey()
                    if (freshKey.isNotBlank()) {
                        try {
                            auth.saveProgress(freshKey, p)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Single retry only; never loop.
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val MAX = 500
        internal const val MAX_CATALOG_PAGES = 50
    }
}

/**
 * Extracts the best trailer specifier (YouTube ID or direct URL) from a Stremio / Cinemeta `meta` JSON object.
 * Prioritises official `trailers` of type `"Trailer"`, then `trailerStreams` (preferring official/trailer titles),
 * then teaser/clip fallback entries, and finally any flat `trailer` string.
 */
internal fun extractStremioMetaTrailer(meta: JsonElement?): String? {
    val obj = meta as? JsonObject ?: return null

    // 1. Standard Stremio/Cinemeta `trailers`: [{ "source": "<ytId>", "type": "Trailer" }]
    val trailers = obj.arr("trailers").mapNotNull { el ->
        val tObj = el as? JsonObject ?: return@mapNotNull null
        val src = tObj.str("source")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val type = tObj.str("type")?.trim().orEmpty()
        src to type
    }
    trailers.firstOrNull { (_, type) -> type.equals("Trailer", ignoreCase = true) }?.first?.let { return it }

    // 2. Cinemeta `trailerStreams`: [{ "title": "Official Trailer", "ytId": "<ytId>" }] or direct `url`
    val streams = obj.arr("trailerStreams").mapNotNull { el ->
        val sObj = el as? JsonObject ?: return@mapNotNull null
        val ytId = sObj.str("ytId")?.trim()?.takeIf { it.isNotEmpty() }
        val url = sObj.str("url")?.trim()?.takeIf { it.isNotEmpty() }
        val spec = ytId ?: url ?: return@mapNotNull null
        val title = sObj.str("title")?.trim().orEmpty().lowercase()
        spec to title
    }
    streams.firstOrNull { (_, title) -> title.contains("official") && title.contains("trailer") }?.first?.let { return it }
    streams.firstOrNull { (_, title) -> title.contains("trailer") }?.first?.let { return it }

    // 3. Teaser or untyped trailer entry from `trailers`, then remaining `trailerStreams`, then flat `trailer` field
    trailers.firstOrNull { (_, type) -> type.equals("Teaser", ignoreCase = true) }?.first?.let { return it }
    trailers.firstOrNull()?.first?.let { return it }
    streams.firstOrNull()?.first?.let { return it }
    return obj.str("trailer")?.trim()?.takeIf { it.isNotEmpty() }
}
