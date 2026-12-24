package com.matflixtv.app.recording

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The guide's details of a recording, kept in a small text file beside it (#219) so they travel with the file. */
@Serializable
data class RecordingInfo(val title: String, val channel: String, val episode: String? = null, val description: String? = null, val start: Long, val end: Long)

private val JSON = Json { ignoreUnknownKeys = true; prettyPrint = true }

/** "….ts" → "….info". */
fun infoName(recording: String) = recording.removeSuffix(".ts") + ".info"

fun infoText(r: RecordingEntity) = JSON.encodeToString(RecordingInfo(r.title, r.channelName, r.episodeNum, r.description, r.scheduledStart, r.scheduledEnd))

/** Null for a file that isn't ours or is cut short. */
fun parseInfo(text: String): RecordingInfo? = runCatching { JSON.decodeFromString<RecordingInfo>(text) }.getOrNull()
