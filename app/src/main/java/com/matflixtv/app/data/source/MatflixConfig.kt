package com.matflixtv.app.data.source

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Central configuration for the dedicated Matflix TV Xtream Codes server and branding.
 * Update these constants if the Matflix TV backend URL or default playlist name changes.
 */
object MatflixConfig {
    const val APP_NAME = "Matflix TV"
    const val XTREAM_SERVER_URL = "https://matflixtv.xyz"
    const val XTREAM_PLAYLIST_NAME = "Matflix TV"
    /** Centralised domain appended to a Matflix TV Xtream username to construct the associated Stremio email. */
    const val STREMIO_EMAIL_DOMAIN = "matflixstreaming.co.uk"

    /**
     * Constructs the associated Stremio account email from a Matflix TV Xtream username
     * (e.g. `"billy"` → `"billy@matflixstreaming.co.uk"`), leaving the original playlist
     * username untouched. Returns `null` if [username] is blank or contains invalid email
     * local-part characters such as whitespace, control characters, or `@`.
     */
    fun buildStremioEmail(username: String?): String? {
        val trimmed = username?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        if ('@' in trimmed) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        return "${trimmed.lowercase(java.util.Locale.ROOT)}@$STREMIO_EMAIL_DOMAIN"
    }

    /**
     * Returns true when [email] belongs to the centralised Matflix TV Stremio domain
     * (e.g. `"billy@matflixstreaming.co.uk"`), without performing any network calls.
     */
    fun isMatflixStremioEmail(email: String?): Boolean {
        val trimmed = email?.trim() ?: return false
        val at = trimmed.indexOf('@')
        if (at <= 0 || at != trimmed.lastIndexOf('@')) return false
        return trimmed.substring(at + 1).equals(STREMIO_EMAIL_DOMAIN, ignoreCase = true)
    }

    fun isMatflixServer(url: String?): Boolean {
        val normalized = normalizeUrl(url) ?: return false
        return normalized.equals(XTREAM_SERVER_URL.trimEnd('/'), ignoreCase = true)
    }

    /** Trims whitespace and trailing slashes from a server URL. */
    fun normalizeUrl(url: String?): String? =
        url?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    /**
     * Validates and normalizes an alternative Matflix TV Xtream server URL.
     * Requires HTTPS with a valid public-style host, no embedded credentials, and no query or fragment.
     * Returns the normalized URL if valid, or null otherwise.
     */
    fun validateAlternativeServerUrl(raw: String?): String? {
        val trimmed = normalizeUrl(raw) ?: return null
        if (trimmed.any { it.isWhitespace() }) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null
        val host = parsed.host
        if (host.isBlank()) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.query != null || parsed.fragment != null) return null
        if (isDisallowedHost(host)) return null
        if ('.' !in host && ':' !in host) return null
        return parsed.toString().trimEnd('/')
    }

    private fun isDisallowedHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "localhost" ||
            h.endsWith(".localhost") ||
            h == "0.0.0.0" ||
            h == "::1" ||
            h == "[::1]" ||
            h.startsWith("127.") ||
            h.startsWith("169.254.")
    }
}
