package com.matflixtv.app.data.epg

import com.matflixtv.app.data.security.withLogin
import com.matflixtv.app.data.db.login

import android.util.Log
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.EpgChannelEntity
import com.matflixtv.app.data.db.EpgSourceEntity
import com.matflixtv.app.data.db.ProgrammeEntity
import okio.buffer
import okio.sink
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Runs [block], twice more after a momentary network failure (a DNS miss, "Unable to resolve host epgshare01.online" and fine
 * seconds later; a refused or timed-out connection). HTTP errors aren't retried.
 */
suspend fun <T> retryNetwork(what: String, waits: List<Long> = listOf(2_000L, 5_000L), block: () -> T): T {
    for (wait in waits) {
        try { return block() } catch (e: IOException) {
            if (e !is java.net.UnknownHostException && e !is java.net.SocketException && e !is java.net.SocketTimeoutException && e !is javax.net.ssl.SSLException) throw e
            Log.w(EpgImporter.TAG, "$what: $e, retrying in ${wait / 1000} s")
            kotlinx.coroutines.delay(wait)
        }
    }
    return block()
}

/**
 * Downloads one XMLTV source and replaces its channels and programmes in a single transaction,
 * so a failed or truncated download leaves the previous guide intact. Streams end to end.
 */
class EpgImporter(
    private val db: AppDatabase,
    private val http: OkHttpClient,
    private val parser: XmltvParser,
    private val now: () -> Long = System::currentTimeMillis,
    /** Test seam: receives each programme batch. Defaults to inserting it. */
    programmeSink: ((List<ProgrammeEntity>) -> Unit)? = null,
    /** Given a source's playlist, which of the guide's channels (id → name) may be shown ([EpgMatcher.wanted]); null = all. */
    private val wanted: (suspend (Long) -> (List<Pair<String, String>>) -> Set<String>)? = null,
) {
    private val sink: (List<ProgrammeEntity>) -> Unit = programmeSink?.let { custom -> { batch -> custom(ArrayList(batch)) } }
        ?: { db.programmeDao().insertAllBlocking(it) }

    /** Returns the number of programmes stored. */
    suspend fun import(source: EpgSourceEntity, daysToKeep: Int, pastDays: Int, batchSize: Int = 4000, /** Keep catch-up channels' programmes as far back as their archive goes (#75). */ catchUp: Boolean = false,
               /** Called once the file is downloaded, before it is read and saved (#162's progress). */ onSaving: suspend () -> Unit = {}): Int =
        withContext(GuideWork) {
            val t = now()
            val from = t - pastDays * DAY
            val to = t + daysToKeep * DAY
            // Spool to a temp file first so the DB write lock is never held during network I/O.
            val file = File.createTempFile("epg-${source.id}-", ".xml")
            try {
                val provider = db.providerDao().get(source.providerId)
                val url = withLogin(source.url, provider?.login())
                // The playlist's own user agent on its own server only; no-cache: a cache in between may hold an old guide (#76, not proven).
                val agent = provider?.userAgent?.takeIf { hostOf(source.url) == hostOf(provider.url) }
                val request = Request.Builder().url(url).header("Cache-Control", "no-cache").apply { agent?.let { header("User-Agent", it) } }.build()
                retryNetwork(logUrl(source.url)) {
                    http.newCall(request).execute().use { resp ->
                        if (!resp.isSuccessful) throw IOException("EPG request failed: HTTP ${resp.code} ${resp.message}")
                        // For Send logs (#76): an old guide, from the provider or a cache on the way?
                        Log.i(TAG, "Guide answer ${logUrl(source.url)}: agent ${if (agent == null) "default" else "playlist's"}, " +
                            listOf("Date", "Last-Modified", "Age", "Cache-Control", "CF-Cache-Status", "Server").mapNotNull { h -> resp.header(h)?.let { "$h: $it" } }.joinToString("; "))
                        file.sink().buffer().use { it.writeAll(resp.body!!.source()) }
                    }
                }
                Log.i(TAG, "Downloaded ${logUrl(source.url)}: ${file.length() / 1024} KB in ${now() - t} ms")
                onSaving()
                // The generation from the database: a caller's copy of the source may be older than the last import.
                val shown = db.epgDao().source(source.id)?.gen ?: return@withContext 0
                val archive = if (!catchUp) emptyMap() else db.epgDao().archiveDays(source.id).associate { it.id to t - minOf(it.days, MAX_ARCHIVE_DAYS) * DAY }
                // Preserve programmes for channels already matched to this source (automatic, manual, borrowed, or supplementary fill).
                val preservedXmltvIds = db.epgDao().linkedXmltvIdsForSource(source.id).toHashSet()
                importFile(source, shown, file, from, to, t, batchSize, archive, wanted?.invoke(source.providerId), preservedXmltvIds)
            } finally {
                file.delete()
            }
        }

    /**
     * Writes the next programme generation in [batchSize] batches, each its own short transaction, then switches the
     * source to it in one tiny transaction and drops the old one in small deletes: user writes (favourites, hides…)
     * never wait behind a whole import, and the guide never shows a half-imported source.
     */
    private fun importFile(source: EpgSourceEntity, shown: Int, file: File, from: Long, to: Long, t: Long, batchSize: Int, archiveFrom: Map<String, Long>,
                           wanted: ((List<Pair<String, String>>) -> Set<String>)? = null,
                           preservedXmltvIds: Set<String> = emptySet()): Int =
        maybeGunzip(file.inputStream()).use { body ->
            val started = System.currentTimeMillis()
            val gen = shown + 1
            dropOtherGens(source.id, shown) // leftovers of an import that failed half-way
            var stored = 0
            var latest = 0L
            val batch = ArrayList<ProgrammeEntity>(batchSize)
            val channels = ArrayList<EpgChannelEntity>() // a few thousand at most: written with the switch
            var keep: Set<String>? = null
            val genres = HashMap<String, IntArray>() // per channel, its programmes by Genre
            val known = HashMap<List<String>, com.matflixtv.app.data.repo.Genre?>() // a guide repeats a few hundred sets of categories
            val channelKeys = HashMap<String, String>(512)
            val skipped = parser.parse(
                body,
                onChannel = { c ->
                    // A channel after the first programme: this guide puts each channel's programmes after it (1.3 dropped every
                    // channel but the first), so it is stored whole, as before 1.3.
                    if (keep != null && keep !== ALL) { keep = ALL; Log.i(TAG, "${logUrl(source.url)}: channels and programmes interleaved, keeping all") }
                    // A channel with no display-name is still matchable by id.
                    val names = c.displayNames
                    if (names.isEmpty()) {
                        channels += EpgChannelEntity(source.id, c.id, c.id, simpleNormalise(c.id), c.icon)
                    } else if (names.size == 1) {
                        val n = names[0]
                        channels += EpgChannelEntity(source.id, c.id, n, simpleNormalise(n), c.icon)
                    } else {
                        names.distinct().forEach { n ->
                            channels += EpgChannelEntity(source.id, c.id, n, simpleNormalise(n), c.icon)
                        }
                    }
                },
                onProgramme = { p ->
                    if (p.stop > latest) latest = p.stop
                    // At the first programme every channel has been read (XMLTV lists them first): only those a shown channel may use,
                    // plus any channels already linked to this source (automatic, manual, borrowed, or fill).
                    if (keep == null && wanted != null && channels.isNotEmpty()) {
                        val computed = wanted(channels.map { it.xmltvId to it.displayName })
                        keep = if (preservedXmltvIds.isEmpty()) {
                            computed
                        } else {
                            HashSet<String>(computed.size + preservedXmltvIds.size).apply {
                                addAll(computed)
                                addAll(preservedXmltvIds)
                            }
                        }
                        Log.i(TAG, "${logUrl(source.url)}: ${keep!!.size} of ${channels.distinctBy { c -> c.xmltvId }.size} channels may be shown")
                    }
                    if ((keep === ALL || keep?.contains(p.channelId) != false) && p.stop >= minOf(from, archiveFrom[p.channelId] ?: from) && p.start <= to) {
                        if (p.categories.isNotEmpty()) known.getOrPut(p.categories) { com.matflixtv.app.data.repo.programmeGenre(p.categories) }
                            ?.let { genres.getOrPut(p.channelId) { IntArray(com.matflixtv.app.data.repo.Genre.entries.size) }[it.ordinal]++ }
                        val chKey = channelKeys.getOrPut(p.channelId) { ProgrammeEntity.key(source.id, p.channelId) }
                        batch += ProgrammeEntity(
                            sourceId = source.id, epgChannelKey = chKey,
                            start = p.start, stop = p.stop, title = p.title, desc = p.desc,
                            episodeNum = p.episodeNum, icon = p.icon, gen = gen, ageRating = p.ageRating,
                        )
                        if (batch.size >= batchSize) { sink(batch); stored += batch.size; batch.clear() }
                    }
                },
            )
            if (batch.isNotEmpty()) { sink(batch); stored += batch.size; batch.clear() }
            db.runInTransaction {
                db.epgDao().deleteChannelsBlocking(source.id)
                channels.map { c -> genres[c.xmltvId]?.let { c.copy(genre = com.matflixtv.app.data.repo.mainGenre(it)?.name) } ?: c }.chunked(batchSize).forEach { db.epgDao().insertChannelsBlocking(it) }
                db.epgDao().setGenBlocking(source.id, gen, t)
            }
            dropOtherGens(source.id, gen)
            Log.i(TAG, "Imported ${logUrl(source.url)}: $stored programmes, $skipped skipped in ${System.currentTimeMillis() - started} ms, " +
                "guide runs to ${if (latest == 0L) "-" else java.time.Instant.ofEpochMilli(latest)}")
            stored
        }

    private fun dropOtherGens(sourceId: Long, keep: Int) {
        while (db.programmeDao().deleteOtherGensBlocking(sourceId, keep, 5_000) > 0) Unit
    }

    companion object {
        const val TAG = "MatflixEpg"
        /** Xtream EPG URLs carry the username and password in the query. */
        fun logUrl(url: String) = url.substringBefore('?')
        private fun hostOf(url: String) = runCatching { java.net.URI(url).host }.getOrNull()
        private const val MAX_ARCHIVE_DAYS = 7
        /** [importFile]'s keep set once a guide turns out interleaved: every channel. */
        private val ALL: Set<String> = HashSet()
        private const val DAY = 86_400_000L

        /** Gzip is detected by magic bytes, not by URL or headers. */
        internal fun maybeGunzip(input: InputStream): InputStream {
            val buffered = BufferedInputStream(input, 64 * 1024)
            buffered.mark(2)
            val b1 = buffered.read()
            val b2 = buffered.read()
            buffered.reset()
            return if (b1 == 0x1F && b2 == 0x8B) BufferedInputStream(GZIPInputStream(buffered, 64 * 1024)) else buffered
        }

        /** Rule-free normalisation stored on `epg_channel`; EpgMatcher applies the provider's rules itself. */
        internal fun simpleNormalise(name: String) = name.lowercase().replace(WHITESPACE, " ").trim()
        private val WHITESPACE = Regex("""[\s\p{Z}]+""")
    }
}
