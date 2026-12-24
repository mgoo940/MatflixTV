package com.matflixtv.app.data.logos

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import com.matflixtv.app.data.db.AppDatabase
import java.io.File
import java.io.InputStream
import com.matflixtv.app.data.db.ChannelEntity

const val TREE_URL = "https://api.github.com/repos/tv-logo/tv-logos/git/trees/main"
/** Above this many lists to fetch, the whole tree (about 500 kB) in one request: GitHub allows 60 an hour. */
private const val WHOLE_TREE_FROM = 9
private const val WEEK_MS = 7 * 24 * 3600_000L
private const val TAG = "LogoRepository"

/** tv-logos file lists of the chosen countries (each cached for a week in [dir]) and the per-channel built-in logo match. */
class LogoRepository(
    private val db: AppDatabase,
    private val http: OkHttpClient,
    private val dir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val treeUrl: String = TREE_URL,
    private val tvCountry: () -> String? = { null },
    /** Settings › Open-source logos: the chosen folders; null = [automaticFolders]. */
    private val chosen: suspend () -> Set<String>? = { null },
) {
    /** One list per folder: `lists/<folder>.txt`. */
    private val lists get() = File(dir, "lists")
    private fun listFile(folder: String) = File(lists, "$folder.txt")
    /** Before countries could be chosen: every country in one list. */
    private val oldList get() = File(dir, "tvlogos-paths.txt")
    /** Left when that list is split up, so Automatic knows to keep what it covered. */
    private val upgraded get() = File(dir, "tvlogos-upgraded")
    @Volatile private var memo: Pair<Map<String, Long>, TvLogoIndex>? = null
    private val lock = Mutex()

    /** A failure (full storage) leaves the old list for the next time. */
    private fun splitOldList() = try { oldList.takeIf { it.exists() }?.let { old ->
        lists.mkdirs()
        old.readLines().groupBy { it.split('/').getOrNull(1).orEmpty() }.forEach { (f, paths) ->
            if (f.isNotEmpty()) listFile(f).run { writeText(paths.joinToString("\n")); setLastModified(old.lastModified()) }
        }
        upgraded.createNewFile()
        old.delete()
    } } catch (e: java.io.IOException) { Log.w(TAG, "tv-logos list: $e, try next time") }

    /** The folders in use: the ones picked in Settings, or [automaticFolders]. */
    suspend fun folders(): Set<String> = withContext(Dispatchers.IO) {
        lock.withLock { splitOldList() }
        chosen()?.filterTo(LinkedHashSet()) { it in LOGO_FOLDERS } ?: upgraded.exists().let { up ->
            automaticFolders(db.categoryDao().liveCountries(includeHidden = up), tvCountry(), up)
        }
    }

    /** Logos in each list downloaded so far. */
    suspend fun counts(): Map<String, Int> = withContext(Dispatchers.IO) {
        lists.listFiles().orEmpty().associate { f -> f.nameWithoutExtension to f.useLines { l -> l.count { it.isNotBlank() } } }
    }

    /** The lists of [folders] (so only chosen ones are downloaded), refetched when a week old; a failed fetch (403 rate limit, no network) keeps the stale one. */
    suspend fun index(folders: Set<String>): TvLogoIndex = withContext(Dispatchers.IO) {
        lock.withLock {
            splitOldList()
            val stale = folders.filter { f -> listFile(f).let { !it.exists() || now() - it.lastModified() >= WEEK_MS } }
            if (stale.size >= WHOLE_TREE_FROM) fetch("$treeUrl?recursive=1", "")?.groupBy { it.split('/')[1] }?.let { all -> stale.forEach { save(it, all[it].orEmpty()) } }
            else for (f in stale) save(f, fetch("$treeUrl:countries/$f?recursive=1", "countries/$f/") ?: break) // no network or rate limited: the next would fail too
            val have = folders.map(::listFile).filter { it.exists() }
            val key = have.associate { it.name to it.lastModified() }
            memo?.takeIf { it.first == key }?.second
                ?: TvLogoIndex(have.flatMap { f -> f.readLines().filter { it.isNotBlank() } }).also { memo = key to it }
        }
    }

    private fun save(folder: String, paths: List<String>) {
        lists.mkdirs()
        val tmp = File(lists, "$folder.tmp")
        tmp.writeText(paths.joinToString("\n"))
        tmp.renameTo(listFile(folder))
        listFile(folder).setLastModified(now())
    }

    /** The .png paths at [url]; [prefix] is put back in front of a folder's own (relative) paths. */
    private fun fetch(url: String, prefix: String): List<String>? = try {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (r.code == 404 && prefix.isNotEmpty()) emptyList() // a folder renamed or gone
            else if (!r.isSuccessful) { Log.w(TAG, "tv-logos list: HTTP ${r.code}, try next time"); null }
            else parseTree(r.body!!.string(), prefix).takeIf { it.isNotEmpty() }?.also { Log.i(TAG, "tv-logos list: ${it.size} files") }
        }
    } catch (e: Exception) {
        Log.w(TAG, "tv-logos list: $e, try next time"); null
    }

    private val customDir get() = File(dir, "custom")

    /** A hand-picked file: copied to `custom/<channelId>-<now>.<ext>` (a new name, so Coil never shows the old image). */
    suspend fun setCustomFromFile(channelId: Long, open: () -> InputStream, ext: String) {
        val target = withContext(Dispatchers.IO) {
            customDir.mkdirs()
            val f = File(customDir, "$channelId-${now()}.$ext")
            open().use { input -> f.outputStream().use { input.copyTo(it) } }
            f
        }
        db.channelDao().setCustomLogo(channelId, target.absolutePath)
        deleteOldCustom(channelId, keep = target)
    }

    suspend fun setCustomUrl(channelId: Long, url: String) {
        db.channelDao().setCustomLogo(channelId, url)
        deleteOldCustom(channelId, keep = null)
    }

    /** "Use automatic logo". */
    suspend fun clearCustom(channelId: Long) {
        db.channelDao().setCustomLogo(channelId, null)
        deleteOldCustom(channelId, keep = null)
    }

    /** Hand-picked logo files no channel uses any more (its channel or playlist was deleted). A minute's grace: a file being
     *  picked is written before its channel row points at it. */
    suspend fun pruneCustom() {
        val used = db.channelDao().customLogos().toHashSet()
        withContext(Dispatchers.IO) { customDir.listFiles()?.filter { it.absolutePath !in used && now() - it.lastModified() > 60_000 }?.forEach { it.delete() } }
    }

    private suspend fun deleteOldCustom(channelId: Long, keep: File?) = withContext(Dispatchers.IO) {
        customDir.listFiles()?.filter { it.name.startsWith("$channelId-") && it != keep }?.forEach { it.delete() }
    }

    /** Up to 8 tv-logos URLs for "Change logo…"; empty when no list is available. */
    suspend fun candidatesFor(ch: ChannelEntity): List<String> {
        val index = index(folders())
        // The user's rename first ("True Crime" for CBS Reality, #43), then the playlist's name.
        val keys = listOfNotNull(ch.customName, ch.name).mapNotNull { logoKey(it) }.distinct().ifEmpty { return emptyList() }
        val folders = countryFolders(ch.categoryId?.let { db.categoryDao().get(it)?.country }, index, tvCountry())
        return keys.flatMap { index.candidates(it, folders) }.distinct().map { TV_LOGOS_RAW + it }
    }

    /** Matches every channel of the provider; returns how many have a tv-logos file. A list that isn't available changes nothing. */
    suspend fun refreshBuiltin(providerId: Long): Int {
        val want = folders()
        val index = index(want)
        val country = db.categoryDao().allKinds(providerId).associate { it.id to it.country }
        val channels = db.channelDao().byProvider(providerId)
        // ~46k channels: off the main thread, or the TV reports "not responding" and closes the app.
        val matched = withContext(Dispatchers.Default) {
            val tv = tvCountry()
            val all = country.values.none { logoFolderOf(it) != null }
            val folders = HashMap<String?, List<String>>() // per country, not per channel
            channels.associate { ch ->
                ch.id to logoKey(ch.name)?.let { k -> index.match(k, folders.getOrPut(ch.categoryId?.let(country::get)) { countryFolders(ch.categoryId?.let(country::get), index, tv, all) }) }
            }
        }
        db.withTransaction {
            channels.forEach { ch ->
                // Its list couldn't be downloaded (chosen, but not in the index): the logo it had stays.
                val logo = matched[ch.id] ?: ch.builtinLogo?.takeIf { val f = it.split('/').getOrNull(1); f == null || f in want && f !in index.folders }
                if (logo != ch.builtinLogo) db.channelDao().setBuiltinLogo(ch.id, logo)
            }
        }
        return matched.values.count { it != null }.also { Log.i(TAG, "tv-logos: $it of ${channels.size} channels matched") }
    }
}
