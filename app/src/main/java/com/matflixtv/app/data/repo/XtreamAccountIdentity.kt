package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.ProviderEntity
import com.matflixtv.app.data.db.ProviderType
import com.matflixtv.app.data.security.Secrets
import java.net.URI

/**
 * Stable identity for an Xtream Codes account, independent of display name or minor URL formatting.
 *
 * - Distinguishes `http` vs `https`, non-default ports, distinct non-empty paths, and case-sensitive usernames.
 * - Normalises scheme/host casing, strips explicit default ports (`:80` for http, `:443` for https),
 *   and trims trailing `/` or `/player_api.php`.
 * - Never matches blank usernames or unresolved encrypted blobs.
 */
data class XtreamAccountKey(
    val type: ProviderType,
    val normalizedServer: String,
    val username: String,
) {
    /** Credential-free summary safe for diagnostic logs. */
    fun safeLogLabel(): String = "${type.name}@${safeLogHost(normalizedServer)}"
}

/**
 * Safely normalises an Xtream Codes server base URL for duplicate detection.
 *
 * Returns `null` if [rawUrl] is blank, appears encrypted, lacks an explicit `http`/`https` scheme,
 * or has no valid host. Never embeds or logs credentials.
 */
fun normalizeXtreamServerUrl(rawUrl: String?): String? {
    val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (Secrets.isEncrypted(trimmed)) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val host = uri.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val rawPort = uri.port
    val port = when {
        rawPort <= 0 -> null
        scheme == "http" && rawPort == 80 -> null
        scheme == "https" && rawPort == 443 -> null
        else -> rawPort
    }
    var path = uri.rawPath.orEmpty().replace(Regex("/+"), "/").trimEnd('/')
    if (path.lowercase().endsWith("/player_api.php")) {
        path = path.dropLast("/player_api.php".length).trimEnd('/')
    }
    val query = uri.rawQuery?.takeIf { it.isNotBlank() }
    return buildString {
        append(scheme).append("://").append(host)
        if (port != null) append(':').append(port)
        if (path.isNotEmpty()) append(path)
        if (query != null) append('?').append(query)
    }
}

/**
 * Computes the strict Xtream account identity for [type], [url], and [username].
 * Returns `null` for non-Xtream providers, invalid/ambiguous server URLs, blank usernames,
 * or values that appear still encrypted.
 */
fun xtreamAccountKey(type: ProviderType, url: String?, username: String?): XtreamAccountKey? {
    if (type != ProviderType.XTREAM) return null
    val server = normalizeXtreamServerUrl(url) ?: return null
    val user = username?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (Secrets.isEncrypted(user)) return null
    return XtreamAccountKey(type = type, normalizedServer = server, username = user)
}

/** Strict Xtream account identity for this provider, or `null` if non-Xtream or incomplete. */
fun ProviderEntity.xtreamAccountKey(): XtreamAccountKey? = xtreamAccountKey(type, url, username)

/**
 * Normalises an EPG source URL for matching/deduplication without stripping query parameters
 * (so distinct query-based feeds remain distinct). Returns `null` if blank or malformed.
 */
fun normalizeEpgUrl(rawUrl: String?): String? {
    val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed.trimEnd('/')
    val scheme = uri.scheme?.lowercase() ?: return trimmed.trimEnd('/')
    val host = uri.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return trimmed.trimEnd('/')
    val rawPort = uri.port
    val port = when {
        rawPort <= 0 -> null
        scheme == "http" && rawPort == 80 -> null
        scheme == "https" && rawPort == 443 -> null
        else -> rawPort
    }
    val path = uri.rawPath.orEmpty().replace(Regex("/+"), "/").trimEnd('/')
    val query = uri.rawQuery?.takeIf { it.isNotBlank() }
    return buildString {
        append(scheme).append("://").append(host)
        if (port != null) append(':').append(port)
        if (path.isNotEmpty()) append(path)
        if (query != null) append('?').append(query)
    }
}

/** Extracts only `scheme://host[:port]` (zero path, query, or userinfo) for safe diagnostic logging. */
fun safeLogHost(rawUrl: String?): String {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty() || Secrets.isEncrypted(trimmed)) return "<redacted>"
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return "<invalid-url>"
    val scheme = uri.scheme?.lowercase() ?: return "<invalid-url>"
    val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return "<invalid-url>"
    val port = uri.port.takeIf { it > 0 && !(scheme == "http" && it == 80) && !(scheme == "https" && it == 443) }
    return buildString {
        append(scheme).append("://").append(host)
        if (port != null) append(':').append(port)
    }
}
