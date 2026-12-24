package com.matflixtv.app.data.addons

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.matflixtv.app.data.db.TitleRow
import com.matflixtv.app.data.model.Kind

/**
 * Automatic library and Trending (Settings › Movies & Series): fills [TmdbTitleDao] from TMDB only, never the playlist's
 * provider. TMDB's popular titles per genre first (a day apart), then each title it didn't cover, a few a second. Runs while
 * the app is open; what it stored stays, so later runs only look up new titles.
 */
class AutoLibrary(
    private val client: TmdbClient,
    private val titles: TmdbTitleDao,
    /** A kind's titles of these playlists, in shown and unlocked categories, newest first. */
    private val rows: suspend (Kind, List<Long>) -> List<TitleRow>,
    /** The playlists in use for a kind. */
    private val inUse: suspend (Kind) -> List<Long>,
    private val prefs: android.content.SharedPreferences? = null,
    private val language: () -> String = { java.util.Locale.getDefault().language },
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    /** This week's trending keys per kind, in TMDB's order. */
    val trending: StateFlow<Map<Kind, List<String>>> get() = _trending
    private val _trending = MutableStateFlow(Kind.entries.associateWith { k -> prefs?.getString("trending_$k", null)?.split('\n')?.filter(String::isNotEmpty).orEmpty() })
    /** Genre id → name in the app's language, per kind. */
    val genreNames: StateFlow<Map<Kind, Map<Int, String>>> get() = _names
    private val _names = MutableStateFlow<Map<Kind, Map<Int, String>>>(emptyMap())
    /** Goes up after each batch is stored, so the categories are worked out again. */
    val version: StateFlow<Int> get() = _version
    private val _version = MutableStateFlow(0)

    private var job: Job? = null

    /** One run in [scope], unless one is going; does nothing without a key or with both switches off. */
    fun start(scope: CoroutineScope, key: String, library: Boolean, trending: Boolean) {
        if (key.isBlank() || !(library || trending) || job?.isActive == true) return
        job = scope.launch { runOnce(key, listOf(Kind.MOVIE, Kind.SERIES), library, trending) }
    }

    /** One whole run. A refused key or no network ends it; "too many requests" waits a minute and goes on. */
    suspend fun runOnce(key: String, kinds: List<Kind>, library: Boolean, trending: Boolean) {
        try {
            for (k in kinds) {
                val series = k == Kind.SERIES
                if (library && _names.value[k].isNullOrEmpty()) _names.value = _names.value + (k to call { client.genres(key, series, language()) })
                if (trending && now() - (prefs?.getLong("trending_at_$k", 0) ?: lastTrending[k] ?: 0) > TRENDING_MS) {
                    val keys = (1..3).flatMap { p -> call { client.trending(key, series, p) } }.map { it.key }.distinct()
                    lastTrending[k] = now(); _trending.value = _trending.value + (k to keys)
                    prefs?.edit()?.putString("trending_$k", keys.joinToString("\n"))?.putLong("trending_at_$k", now())?.apply()
                }
            }
            if (!library) return
            for (k in kinds) {
                val series = k == Kind.SERIES
                if (now() - (prefs?.getLong("lists_at_$k", 0) ?: lastLists[k] ?: 0) > LISTS_MS) {
                    for (g in _names.value[k].orEmpty().keys) {
                        titles.put((1..PAGES).flatMap { p -> call { client.discover(key, series, g, p) } }.map { it.entity(now()) }); _version.value++
                    }
                    lastLists[k] = now(); prefs?.edit()?.putLong("lists_at_$k", now())?.apply()
                }
            }
            for (k in kinds) lookUpTheRest(key, k)
        } catch (e: TmdbRefused) {
            Log.i("MatflixTmdb", "Automatic library stopped: ${e.status}")
        } catch (e: java.io.IOException) {
            Log.i("MatflixTmdb", "Automatic library stopped: ${e.javaClass.simpleName}")
        }
    }

    private val lastTrending = HashMap<Kind, Long>()
    private val lastLists = HashMap<Kind, Long>()

    private suspend fun lookUpTheRest(key: String, k: Kind) {
        val series = k == Kind.SERIES
        val have = titles.keys().toHashSet()
        val haveName = have.mapTo(HashSet()) { it.substringBeforeLast('|') }
        val batch = ArrayList<TmdbTitleEntity>()
        suspend fun flush() { if (batch.isNotEmpty()) { titles.put(batch.toList()); batch.clear(); _version.value++ } }
        for (r in rows(k, inUse(k))) {
            val t = tmdbKey(series, r.name, r.year) ?: continue
            // A title the library gives no year matches a listed one by name (as the categories do).
            if (t in have || (t.endsWith('|') && t.dropLast(1) in haveName)) continue
            have += t
            batch += call { client.lookup(key, series, r.name, r.year) }?.entity(now()) ?: TmdbTitleEntity(t, "", 0.0, now())
            if (batch.size >= BATCH) flush()
            pause(GAP_MS)
        }
        flush()
    }

    /** Waits a minute and tries again on "too many requests" (3 times); a refused key or no network ends the run. */
    private suspend fun <T> call(block: suspend () -> T): T {
        repeat(3) { try { return block() } catch (e: TmdbRefused) { if (e.status != TmdbStatus.BUSY) throw e; pause(BUSY_MS) } }
        return block()
    }

    companion object {
        const val PAGES = 5
        const val GAP_MS = 250L // about 4 a second
        const val BUSY_MS = 60_000L
        const val BATCH = 50
        const val TRENDING_MS = 6 * 3_600_000L
        const val LISTS_MS = 24 * 3_600_000L
    }
}
