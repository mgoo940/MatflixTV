package com.matflixtv.app.player

import com.matflixtv.app.data.db.ChannelEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** Canonical stored reason & fallback notice for blocked 4K live channel recordings. */
const val REC_4K_UNAVAILABLE_REASON = "Recording is unavailable on 4K channels."

/** Canonical fallback notice when local Live Pause & Rewind is attempted on a 4K live channel. */
const val LIVE_4K_TIMESHIFT_UNAVAILABLE_MSG = "Live pause and rewind are unavailable on 4K channels."

/**
 * Matches standalone 4K / UHD / 2160p quality markers bounded by start/end or non-alphanumeric delimiters
 * so names like "Channel 4", "4Kids", "HD", and "FHD" are never misclassified as 4K.
 */
private val LIVE_4K_NAME_REGEX = Regex(
    """(?i)(?:^|[\s\[\(\|\-–—/_.:•·+])(?:4K(?:\s*UHD)?|UHD|2160P|ULTRA\s*HD)(?=$|[\s\]\)\|\-–—/_.:•·+])""",
)

/** True when [name] contains an explicit 4K / UHD / 2160p channel quality marker. */
fun is4kChannelName(name: String?): Boolean {
    val text = name?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return LIVE_4K_NAME_REGEX.containsMatchIn(text)
}

/** True when [channel] metadata (provider name, custom name, display name, or TVG/EPG id) marks it as a 4K/UHD channel. */
fun is4kChannelMetadata(
    channel: ChannelEntity,
    displayName: String? = null,
): Boolean =
    is4kChannelName(channel.name) ||
        is4kChannelName(channel.customName) ||
        is4kChannelName(displayName) ||
        is4kChannelName(channel.tvgId) ||
        is4kChannelName(channel.epgChannelId)

/**
 * True when decoded/manifest video dimensions represent a 4K / UHD stream
 * (catches 3840x2160, 4096x2160, and widescreen 3840x1600 without matching 1080p or 1440p).
 */
fun is4kVideoDimensions(width: Int?, height: Int?): Boolean =
    (height != null && height >= 2000) || (width != null && width >= 3800)

/**
 * In-memory session registry tracking live channels dynamically detected as 4K/UHD from decoded
 * video formats (even when their channel names omit 4K/UHD labels).
 */
class Live4kRegistry {
    private val ids = ConcurrentHashMap.newKeySet<Long>()
    private val _detectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val detectedIds: StateFlow<Set<Long>> = _detectedIds.asStateFlow()

    /** Records [channelId] as a 4K live channel for the current session; returns true if newly added. */
    fun markDetected4k(channelId: Long): Boolean {
        if (channelId <= 0L) return false
        val added = ids.add(channelId)
        if (added) _detectedIds.value = ids.toSet()
        return added
    }

    fun isDetected4k(channelId: Long): Boolean = channelId > 0L && channelId in ids

    /** True if [channel] is known to be 4K/UHD from either metadata or prior runtime detection. */
    fun is4kLiveChannel(channel: ChannelEntity, displayName: String? = null): Boolean =
        isDetected4k(channel.id) || is4kChannelMetadata(channel, displayName)

    fun clear() {
        ids.clear()
        _detectedIds.value = emptySet()
    }
}
