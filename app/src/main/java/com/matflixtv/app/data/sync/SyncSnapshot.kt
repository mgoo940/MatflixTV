package com.matflixtv.app.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import com.matflixtv.app.data.backup.Backup

/** One login per playlist, by [Backup.playlists] index; null = the playlist has none. */
@Serializable
data class SLogin(val username: String, val password: String)

/** What a master sends a follower: the backup plus the logins a backup never holds, and [active] = the playlist in use (index). Only ever sent encrypted. */
@Serializable
data class SyncSnapshot(val backup: Backup, val logins: List<SLogin?>, val active: Int? = null)

/** A live channel under Recently watched. */
@Serializable
data class SRecent(val channel: String, val at: Long)

/** One playlist's watch history, sent both ways between a follower and its master; the playlist is known by [type], [url] and [username]. Only ever sent encrypted. */
@Serializable
data class SHistory(val type: String, val url: String, val username: String?, val progress: List<com.matflixtv.app.data.backup.BProgress>, val recents: List<SRecent>)

private val syncJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

fun encodeSnapshot(s: SyncSnapshot): String = syncJson.encodeToString(SyncSnapshot.serializer(), s)
private val historyList = kotlinx.serialization.builtins.ListSerializer(SHistory.serializer())
fun encodeHistory(h: List<SHistory>): String = syncJson.encodeToString(historyList, h)
fun decodeHistory(s: String): List<SHistory> = syncJson.decodeFromString(historyList, s)
fun decodeSnapshot(s: String): SyncSnapshot {
    val tree = syncJson.parseToJsonElement(s).let { it as? kotlinx.serialization.json.JsonObject }
        ?: return syncJson.decodeFromString(SyncSnapshot.serializer(), s)
    val decoded = syncJson.decodeFromJsonElement(SyncSnapshot.serializer(), tree)
    val settingsKeys = (tree["backup"] as? kotlinx.serialization.json.JsonObject)
        ?.get("settings")
        ?.let { it as? kotlinx.serialization.json.JsonObject }
        ?.keys
    return if (settingsKeys != null) {
        decoded.copy(backup = decoded.backup.copy(settings = decoded.backup.settings.copy(presentKeys = settingsKeys)))
    } else {
        decoded
    }
}
