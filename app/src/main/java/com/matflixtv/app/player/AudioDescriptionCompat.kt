package com.matflixtv.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import java.util.Locale

/**
 * Compatibility helpers for MPEG-TS broadcasts that advertise an audio description (AD) audio track
 * alongside the primary audio track.
 *
 * Some IPTV restreams keep the DVB PMT entry for the visually-impaired / narration track even when
 * that PID carries no audio packets. Selecting such an empty AD track leaves ExoPlayer stalled in
 * BUFFERING. These helpers:
 * - Identify audio description tracks via Media3 role flags, ISO 639-2 AD tags (`nar`, `qad`), or labels.
 * - Respect explicit user track choices and system accessibility preferences for audio description.
 * - Provide a safe fallback to a supported non-AD track (matching language first) when AD is
 *   auto-selected unintentionally or stalls with zero audio packets.
 */
internal data class AudioTrackCandidate(
    val groupIndex: Int,
    val trackIndex: Int,
    val language: String?,
    val label: String?,
    val roleFlags: Int,
    val selectionFlags: Int,
    val supported: Boolean,
    val selected: Boolean,
)

internal fun isAudioDescriptionFormat(
    language: String?,
    label: String?,
    roleFlags: Int,
): Boolean {
    if ((roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) return true
    val lang = language?.trim()?.lowercase(Locale.ROOT)
    if (lang == "nar" || lang == "qad") return true
    val lbl = label?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (lbl.isNotEmpty()) {
        if (lbl.contains("audio description") || lbl.contains("audiodescription") || lbl.contains("narration") || lbl.contains("visually impaired")) {
            return true
        }
        if (AD_LABEL_TOKEN_RE.containsMatchIn(lbl)) return true
    }
    return false
}

internal fun isAudioDescriptionFormat(format: Format): Boolean =
    isAudioDescriptionFormat(format.language, format.label, format.roleFlags)

internal fun accessibilityPrefersAudioDescription(params: TrackSelectionParameters): Boolean =
    (params.preferredAudioRoleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0

/**
 * Finds the best supported non-AD audio track to switch to when the currently selected audio track
 * is an audio description track.
 *
 * Returns null if:
 * - no audio track is selected,
 * - the selected audio track is not an audio description track,
 * - no supported non-AD alternative exists, or
 * - [forceOnStall] is false and either the user explicitly selected an audio track or system
 *   accessibility requests audio description.
 */
internal fun selectNonAdAudioFallback(
    candidates: List<AudioTrackCandidate>,
    preferredLanguages: List<String>,
    userPickedAudio: Boolean,
    accessibilityPrefersAd: Boolean,
    forceOnStall: Boolean,
): AudioTrackCandidate? {
    val selected = candidates.firstOrNull { it.selected } ?: return null
    if (!isAudioDescriptionFormat(selected.language, selected.label, selected.roleFlags)) return null
    if (!forceOnStall && (userPickedAudio || accessibilityPrefersAd)) return null

    val alternatives = candidates.filter {
        it.supported && !isAudioDescriptionFormat(it.language, it.label, it.roleFlags)
    }
    if (alternatives.isEmpty()) return null

    val normalizedPrefs = preferredLanguages
        .mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty) }
        .distinct()
    val selectedLang = selected.language?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && it != "und" && it != "nar" && it != "qad" }

    return alternatives.minByOrNull { c ->
        val cLang = c.language?.trim()?.lowercase(Locale.ROOT)
        val prefRank = when {
            cLang != null && normalizedPrefs.any { langMatches(cLang, it) } -> 0
            selectedLang != null && cLang != null && langMatches(cLang, selectedLang) -> 1
            (c.roleFlags and C.ROLE_FLAG_MAIN) != 0 -> 2
            (c.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 -> 3
            else -> 4
        }
        prefRank * 1000 + c.groupIndex * 10 + c.trackIndex
    }
}

/**
 * Returns true when an active audio description track appears empty/stalled (zero audio input or
 * output buffers while video is active or buffered) so playback should fall back to primary audio.
 */
internal fun isStalledEmptyAudioDescriptionTrack(
    selectedAudioIsAd: Boolean,
    audioQueuedInputBuffers: Int,
    audioRenderedOutputBuffers: Int,
    videoQueuedInputBuffers: Int,
    videoRenderedOutputBuffers: Int,
    totalBufferedMs: Long,
): Boolean {
    if (!selectedAudioIsAd) return false
    if (audioRenderedOutputBuffers > 0) return false
    // Either no audio packets arrived at all, or input never produced output while video/stream data is flowing.
    val audioEmpty = audioQueuedInputBuffers == 0
    val streamHasData = videoQueuedInputBuffers > 0 || videoRenderedOutputBuffers > 0 || totalBufferedMs > 0L
    return audioEmpty && streamHasData
}

internal fun extractAudioTrackCandidates(tracks: Tracks): List<AudioTrackCandidate> {
    val out = mutableListOf<AudioTrackCandidate>()
    tracks.groups.forEachIndexed { groupIdx, group ->
        if (group.type != C.TRACK_TYPE_AUDIO) return@forEachIndexed
        for (i in 0 until group.length) {
            val f = group.getTrackFormat(i)
            out += AudioTrackCandidate(
                groupIndex = groupIdx,
                trackIndex = i,
                language = f.language,
                label = f.label,
                roleFlags = f.roleFlags,
                selectionFlags = f.selectionFlags,
                supported = group.isTrackSupported(i),
                selected = group.isTrackSelected(i),
            )
        }
    }
    return out
}

internal fun buildAudioTrackOverride(tracks: Tracks, target: AudioTrackCandidate): TrackSelectionOverride? {
    val group = tracks.groups.getOrNull(target.groupIndex) ?: return null
    if (group.type != C.TRACK_TYPE_AUDIO || target.trackIndex !in 0 until group.length) return null
    return TrackSelectionOverride(group.mediaTrackGroup, target.trackIndex)
}

private fun langMatches(a: String, b: String): Boolean {
    val aBase = a.substringBefore('-').substringBefore('_')
    val bBase = b.substringBefore('-').substringBefore('_')
    return aBase == bBase || (aBase == "eng" && bBase == "en") || (aBase == "en" && bBase == "eng")
}

private val AD_LABEL_TOKEN_RE = Regex("""(^|[\s(\[\-_/|·])(ad|nar|qad)($|[\s)\]\-_/|·])""")
