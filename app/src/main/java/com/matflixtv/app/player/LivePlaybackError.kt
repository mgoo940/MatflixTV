package com.matflixtv.app.player

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** User-facing category for live TV playback failures across preview windows and fullscreen playback. */
enum class LiveErrorCategory {
    /** Provider stream returned 404/410/5xx, empty/repeating/non-video payload, or bad HTTP status. */
    CHANNEL_OFFLINE,
    /** Provider rejected credentials or entitlement (HTTP 401/403/451). */
    AUTH_OR_SUBSCRIPTION,
    /** DNS, socket connection, or timeout failure reaching the server. */
    NETWORK_CONNECTION,
    /** Unsupported container, codec, or decoder failure. */
    FORMAT_OR_DECODER,
    /** DRM scheme or licence failure. */
    DRM,
    /** Any other playback failure without exposing raw ExoPlayer error codes. */
    GENERIC,
}

/**
 * Classified live TV playback failure retaining redacted technical diagnostics for logging while
 * exposing a clean [category] for user-friendly messaging.
 */
data class LivePlaybackError(
    val category: LiveErrorCategory,
    val httpStatusCode: Int? = null,
    val errorCode: Int = 0,
    val technicalCode: String = "",
    val customMessage: String? = null,
)

/**
 * Classifies an ExoPlayer [PlaybackException] into a user-friendly [LivePlaybackError] without
 * leaking raw technical codes such as `ERROR_CODE_IO_BAD_HTTP_STATUS` into UI surfaces.
 */
fun classifyLivePlaybackError(error: PlaybackException): LivePlaybackError {
    val causes = generateSequence<Throwable>(error) { it.cause }.toList()
    val httpCause = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
    val status = httpCause?.responseCode
    val techCode = runCatching { error.errorCodeName }.getOrDefault("ERROR_${error.errorCode}")

    if (status != null) {
        val category = when (status) {
            401, 403, 451 -> LiveErrorCategory.AUTH_OR_SUBSCRIPTION
            404, 408, 410, 429, in 500..599 -> LiveErrorCategory.CHANNEL_OFFLINE
            in 400..499 -> LiveErrorCategory.CHANNEL_OFFLINE
            else -> LiveErrorCategory.CHANNEL_OFFLINE
        }
        return LivePlaybackError(
            category = category,
            httpStatusCode = status,
            errorCode = error.errorCode,
            technicalCode = techCode,
        )
    }

    if (causes.any {
            it is UnknownHostException ||
                it is ConnectException ||
                it is NoRouteToHostException ||
                it is SocketTimeoutException
        } ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
    ) {
        return LivePlaybackError(
            category = LiveErrorCategory.NETWORK_CONNECTION,
            errorCode = error.errorCode,
            technicalCode = techCode,
        )
    }

    if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
        causes.any { it is NotTsException || it is RepeatingStreamException }
    ) {
        return LivePlaybackError(
            category = LiveErrorCategory.CHANNEL_OFFLINE,
            errorCode = error.errorCode,
            technicalCode = techCode,
        )
    }

    if (error.errorCode in 6000..6999) {
        return LivePlaybackError(
            category = LiveErrorCategory.DRM,
            errorCode = error.errorCode,
            technicalCode = techCode,
        )
    }

    if (error.errorCode in 3000..4999) {
        return LivePlaybackError(
            category = LiveErrorCategory.FORMAT_OR_DECODER,
            errorCode = error.errorCode,
            technicalCode = techCode,
        )
    }

    val problemMessage = causes.filterIsInstance<StreamProblem>()
        .firstOrNull()
        ?.message
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !it.startsWith("ERROR_CODE_") }

    return LivePlaybackError(
        category = LiveErrorCategory.GENERIC,
        errorCode = error.errorCode,
        technicalCode = techCode,
        customMessage = problemMessage,
    )
}
