package com.matflixtv.app.player

import androidx.media3.datasource.DefaultHttpDataSource
import com.matflixtv.app.BuildConfig

/**
 * Builds the dynamic Matflix TV Media3 User-Agent string (`"MatflixTV/<versionName>"`),
 * derived from [BuildConfig.VERSION_NAME] rather than hardcoding a release version.
 */
fun matflixMedia3UserAgent(versionName: String = BuildConfig.VERSION_NAME): String {
    val clean = versionName.trim().ifEmpty { "0.0.0" }
    return "MatflixTV/$clean"
}

/**
 * Resolves the effective HTTP `User-Agent` header for Media3 playback requests:
 * 1. Explicit per-stream `User-Agent` header (e.g. Stremio stream headers, Kodi `url|User-Agent=...`,
 *    or M3U `#EXTVLCOPT` overrides) — case-insensitive match — always wins.
 * 2. Explicit provider-level [explicitUserAgent] override (when non-blank).
 * 3. Default dynamic Matflix TV User-Agent (`MatflixTV/<versionName>`), replacing Android's
 *    default Dalvik User-Agent.
 */
fun resolvePlaybackUserAgent(
    headers: Map<String, String> = emptyMap(),
    explicitUserAgent: String? = null,
    defaultUserAgent: String = matflixMedia3UserAgent(),
): String {
    val headerUa = headers.entries
        .firstOrNull { (k, v) -> k.equals("User-Agent", ignoreCase = true) && v.isNotBlank() }
        ?.value
        ?.trim()
    if (!headerUa.isNullOrEmpty()) return headerUa
    val providerUa = explicitUserAgent?.trim()?.takeIf { it.isNotEmpty() }
    if (providerUa != null) return providerUa
    return defaultUserAgent
}

/**
 * Returns [headers] with any case-insensitive `User-Agent` entry removed so [DefaultHttpDataSource]
 * sends the single resolved User-Agent via `setUserAgent(...)` while preserving all other headers
 * (such as `Referer`, `Authorization`, `Cookie`, and custom Stremio/provider headers) intact.
 */
fun nonUserAgentHeaders(headers: Map<String, String>): Map<String, String> {
    if (headers.isEmpty()) return emptyMap()
    return headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
}

/**
 * Creates a configured Media3 [DefaultHttpDataSource.Factory] with the Matflix TV User-Agent
 * default and full preservation of explicit source-specific `User-Agent` and auxiliary headers.
 */
fun createPlaybackHttpDataSourceFactory(
    headers: Map<String, String> = emptyMap(),
    explicitUserAgent: String? = null,
    allowCrossProtocolRedirects: Boolean = true,
    defaultUserAgent: String = matflixMedia3UserAgent(),
): DefaultHttpDataSource.Factory {
    val resolvedUa = resolvePlaybackUserAgent(
        headers = headers,
        explicitUserAgent = explicitUserAgent,
        defaultUserAgent = defaultUserAgent,
    )
    val otherHeaders = nonUserAgentHeaders(headers)
    return DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(allowCrossProtocolRedirects)
        .setUserAgent(resolvedUa)
        .apply {
            if (otherHeaders.isNotEmpty()) {
                setDefaultRequestProperties(otherHeaders)
            }
        }
}
