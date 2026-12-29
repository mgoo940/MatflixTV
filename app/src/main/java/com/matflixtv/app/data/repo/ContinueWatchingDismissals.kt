package com.matflixtv.app.data.repo

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.matflixtv.app.data.model.Kind
import com.matflixtv.app.data.search.foldForSearch

/**
 * Persists user-initiated "Remove from Continue Watching" dismissals in DataStore without deleting
 * saved playback positions or watched episode status in Room (`ProgressEntity`).
 *
 * Each dismissal records a timestamp (`dismissedAtMs`) against the title's local item key, remote
 * provider key (resilient across playlist refreshes), and normalized title key (covering merged or
 * multi-source titles across IPTV, Stremio, and media servers).
 *
 * A dismissed title stays hidden across app restarts and playlist refreshes as long as its latest
 * watch progress timestamp is `<= dismissedAtMs`. When the user resumes watching that movie or any
 * episode of that series in the future, playback clears the dismissal and/or writes a newer
 * `updatedAt > dismissedAtMs`, causing the title to reappear automatically.
 */
class ContinueWatchingDismissals(private val prefs: DataStore<Preferences>) {

    data class Target(
        val providerId: Long,
        val kind: Kind,
        val itemId: Long,
        val remoteId: String? = null,
        val name: String? = null,
        val year: Int? = null,
        val latestProgressUpdatedAt: Long = 0L,
    )

    val dismissed: Flow<Map<String, Long>> = prefs.data
        .map { parse(it[KEY_DISMISSED]) }
        .distinctUntilChanged()

    suspend fun dismiss(targets: Collection<Target>, atMs: Long = System.currentTimeMillis()) {
        if (targets.isEmpty()) return
        prefs.edit { p ->
            val current = parse(p[KEY_DISMISSED]).toMutableMap()
            for (t in targets) {
                val stamp = maxOf(atMs, t.latestProgressUpdatedAt)
                for (k in keysFor(t.providerId, t.kind, t.itemId, t.remoteId, t.name, t.year)) {
                    val prev = current[k]
                    if (prev == null || stamp > prev) current[k] = stamp
                }
            }
            if (current.isEmpty()) p.remove(KEY_DISMISSED) else p[KEY_DISMISSED] = encode(current)
        }
    }

    suspend fun clearFor(targets: Collection<Target>) {
        if (targets.isEmpty()) return
        prefs.edit { p ->
            val raw = p[KEY_DISMISSED] ?: return@edit
            val current = parse(raw).toMutableMap()
            var changed = false
            for (t in targets) {
                for (k in keysFor(t.providerId, t.kind, t.itemId, t.remoteId, t.name, t.year)) {
                    if (current.remove(k) != null) changed = true
                }
            }
            if (changed) {
                if (current.isEmpty()) p.remove(KEY_DISMISSED) else p[KEY_DISMISSED] = encode(current)
            }
        }
    }

    suspend fun clearAll() {
        prefs.edit { it.remove(KEY_DISMISSED) }
    }

    companion object {
        internal val KEY_DISMISSED = stringPreferencesKey("continue_watching_dismissed")
        private val TITLE_TAG = Regex("^[\\[(|]?[A-Z0-9+]{2,5}[\\])|]?\\s*[-|:]\\s+")
        private val TITLE_YEAR = Regex("[(\\[]((?:19|20)\\d{2})[)\\]]")

        internal fun normalizedTitleAndYear(name: String, year: Int?): Pair<String, Int?> {
            val folded = foldForSearch(name.replace(TITLE_TAG, "").replace(TITLE_YEAR, " ")).trim()
            val resolvedYear = TITLE_YEAR.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: year
            return folded to resolvedYear
        }

        internal fun sameContinueTitle(aName: String, aYear: Int?, bName: String, bYear: Int?): Boolean {
            val (at, ay) = normalizedTitleAndYear(aName, aYear)
            val (bt, by) = normalizedTitleAndYear(bName, bYear)
            if (at.isEmpty() || at != bt) return false
            return ay == null || by == null || ay == by
        }

        fun itemKey(providerId: Long, kind: Kind, itemId: Long): String =
            "id:$providerId:${kind.name}:$itemId"

        fun remoteKey(providerId: Long, kind: Kind, remoteId: String?): String? =
            remoteId?.trim()?.takeIf { it.isNotEmpty() }?.let { "rem:$providerId:${kind.name}:$it" }

        fun titleKey(kind: Kind, name: String?, year: Int?): String? {
            if (name.isNullOrBlank()) return null
            val (folded, resolvedYear) = normalizedTitleAndYear(name, year)
            if (folded.isEmpty()) return null
            return "title:${kind.name}:$folded:${resolvedYear?.toString().orEmpty()}"
        }

        fun keysFor(
            providerId: Long,
            kind: Kind,
            itemId: Long,
            remoteId: String? = null,
            name: String? = null,
            year: Int? = null,
        ): List<String> = buildList(3) {
            if (itemId > 0L) add(itemKey(providerId, kind, itemId))
            remoteKey(providerId, kind, remoteId)?.let { add(it) }
            titleKey(kind, name, year)?.let { add(it) }
        }

        /**
         * Returns `true` when this title has been dismissed from Continue Watching at or after its
         * [latestUpdatedAt] progress timestamp. A newer watch event (`latestUpdatedAt > dismissedAt`)
         * automatically restores it to Continue Watching.
         */
        fun isDismissed(
            dismissed: Map<String, Long>,
            providerId: Long,
            kind: Kind,
            itemId: Long,
            remoteId: String?,
            name: String?,
            year: Int?,
            latestUpdatedAt: Long,
        ): Boolean {
            if (dismissed.isEmpty()) return false
            val matchingStamp = keysFor(providerId, kind, itemId, remoteId, name, year)
                .mapNotNull { dismissed[it] }
                .maxOrNull() ?: return false
            return latestUpdatedAt <= matchingStamp
        }

        internal fun parse(raw: String?): Map<String, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, Long>()
            for (line in raw.split('\n')) {
                val eq = line.lastIndexOf('=')
                if (eq <= 0 || eq >= line.lastIndex) continue
                val key = line.substring(0, eq)
                val ts = line.substring(eq + 1).toLongOrNull() ?: continue
                out[key] = ts
            }
            return out
        }

        internal fun encode(map: Map<String, Long>): String =
            map.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }
}
