package com.matflixtv.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/** What [PlayerManager] needs of a live pause buffer, whatever the stream's form. */
interface LiveBuffer {
    /** This stream can't be kept (storage full, or a form of HLS that isn't handled): it must be played without it. */
    val broken: Boolean
    /** The thread whose end means the provider's connection is closed. */
    fun close(): Thread
}

/**
 * Live pause on HLS channels (#79): one thread follows the channel's playlist and saves its segments in [files]; the player is
 * given a playlist of everything kept ([ROOT]/index.m3u8), so pausing and rewinding are plain seeks in a long live window and
 * the provider only ever sees this thread. Segments are listed as soon as they are known and read while they arrive.
 *
 * shortcut: one quality for the whole stream, chosen at the start; follow several playlists if channels with separate audio
 * or a changing connection need live pause (those with separate audio or subtitles, or DRM, play without it: [broken]).
 */
@OptIn(UnstableApi::class)
class HlsShift(private val files: ShiftFiles, private val http: DataSource.Factory, private val url: Uri, private val maxMs: Long, private val maxBytes: Long,
               private val bandwidth: () -> Long, private val onBroken: () -> Unit, private val clock: () -> Long = System::currentTimeMillis) : LiveBuffer {
    private class Segment(val n: Long, ext: String, val durationUs: Long, val discontinuity: Boolean, val keys: String) {
        val name = "s$n$ext"
        var written = 0L
        var done = false
        var failed = false
    }

    private class Unsupported(why: String) : IOException(why)

    private val lock = Object()
    private val segments = ArrayDeque<Segment>()
    private val blobs = HashMap<String, ByteArray>() // keys and init segments, by the name the player asks for
    private val names = HashMap<String, String>() // what they were fetched from -> that name
    private var discontinuities = 0 // dropped off the front
    private var next = 0L
    private var version = 0
    private var served = -1
    private var targetUs = 0L
    private var failure: IOException? = null
    @Volatile private var closed = false
    @Volatile private var current: DataSource? = null
    @Volatile override var broken = false
        private set

    /** The channel's segment length, and when the newest segment was listed (0 = none yet). */
    @Volatile var targetMs = 0L
        private set
    @Volatile var edgeAt = 0L
        private set

    private val pump = Thread({
        try { follow() } catch (e: InterruptedException) { fail(IOException("closed")) } catch (e: IOException) {
            if (e is Unsupported) broken = true
            fail(e)
            if (broken && !closed) onBroken()
        } catch (e: RuntimeException) { fail(IOException(e)) }
    }, "hls-shift").apply { isDaemon = true }

    fun start() = apply { pump.start() }

    private fun fail(e: IOException) = synchronized(lock) { failure = e; lock.notifyAll() }

    private fun follow() {
        val parser = HlsPlaylistParser()
        var address = url
        var last = -1L // the newest upstream segment taken
        var misses = 0
        var first = true
        while (!closed) {
            val loadedAt = System.nanoTime()
            val list = try {
                fetchPlaylist(parser, address)
            } catch (e: IOException) {
                if (first || closed || e is Unsupported || ++misses > MAX_MISSES) throw e
                Thread.sleep(1_000L * misses)
                continue
            }
            misses = 0
            if (first) address = Uri.parse(list.baseUri) // past a redirect, as the player does it
            if (list.hasEndTag) throw Unsupported("not a live stream")
            if (list.protectionSchemes != null) throw Unsupported("DRM")
            val end = list.mediaSequence + list.segments.size - 1
            if (end < last - list.segments.size) last = -1 // the numbering started again
            // The player starts three target durations from the end; what is before that isn't waited for.
            var from = 0
            if (last < 0) { var tail = 0L; from = list.segments.size; while (from > 0 && tail < 3 * list.targetDurationUs) tail += list.segments[--from].durationUs }
            val fresh = list.segments.withIndex().filter { (i, _) -> i >= from && list.mediaSequence + i > last }
            var previous = last
            val queue = ArrayList<Pair<Segment, HlsMediaPlaylist.Segment>>()
            for ((i, s) in fresh) {
                val seq = list.mediaSequence + i
                val before = list.segments.getOrNull(i - 1)
                val disc = next > 0 && (previous < 0 || seq != previous + 1 || s.hasGapTag
                    || before != null && before.relativeDiscontinuitySequence != s.relativeDiscontinuitySequence
                    || before == null && s.relativeDiscontinuitySequence > 0)
                previous = seq
                val keys = keys(list.baseUri, s)
                val ext = Uri.parse(s.url).lastPathSegment.orEmpty().substringAfterLast('.', "").takeIf { it.length in 1..4 && it.all(Char::isLetterOrDigit) }?.let { ".$it" } ?: ""
                val seg = Segment(next++, ext, s.durationUs, disc, keys)
                if (s.hasGapTag) seg.failed = true
                queue += seg to s
            }
            if (queue.isNotEmpty()) {
                last = previous
                synchronized(lock) {
                    targetUs = maxOf(targetUs, list.targetDurationUs, queue.maxOf { it.first.durationUs }); targetMs = targetUs / 1000
                    segments += queue.map { it.first }
                    edgeAt = clock(); version++
                    evict()
                    lock.notifyAll()
                }
                queue.forEach { (seg, s) -> if (!seg.failed) save(seg, list.baseUri, s) }
            }
            first = false
            val wait = (if (queue.isEmpty()) list.targetDurationUs / 2 else list.targetDurationUs) / 1000 - (System.nanoTime() - loadedAt) / 1_000_000
            if (wait > 0 && !closed) Thread.sleep(wait)
        }
    }

    private fun fetchPlaylist(parser: HlsPlaylistParser, address: Uri): HlsMediaPlaylist {
        val (bytes, at) = fetch(DataSpec(address))
        // SAMPLE-AES without DRM isn't reported by the parser.
        if (String(bytes).contains("METHOD=SAMPLE-AES")) throw Unsupported("SAMPLE-AES")
        return when (val p = parser.parse(at, bytes.inputStream())) {
            is HlsMediaPlaylist -> p
            is HlsMultivariantPlaylist -> {
                if ((p.audios + p.subtitles + p.videos).any { it.url != null }) throw Unsupported("separate audio or subtitles")
                val v = pickVariant(p.variants, bandwidth()) ?: throw Unsupported("no variant")
                // A playlist of playlists naming another one isn't a channel.
                val (b, a) = fetch(DataSpec(v.url))
                if (String(b).contains("METHOD=SAMPLE-AES")) throw Unsupported("SAMPLE-AES")
                HlsPlaylistParser(p, null).parse(a, b.inputStream()) as? HlsMediaPlaylist ?: throw Unsupported("nested playlist")
            }
            else -> throw Unsupported("unknown playlist")
        }
    }

    /** The EXT-X-KEY and EXT-X-MAP lines of [s], with what they name fetched. */
    private fun keys(base: String, s: HlsMediaPlaylist.Segment): String {
        val map = s.initializationSegment ?: return keyLine(base, s)
        val uri = androidx.media3.common.util.UriUtil.resolveToUri(base, map.url)
        val name = blob(uri, map.byteRangeOffset, map.byteRangeLength, ".mp4")
        return keyLine(base, map) + "#EXT-X-MAP:URI=\"$name\"\n" + keyLine(base, s)
    }

    private fun keyLine(base: String, s: HlsMediaPlaylist.SegmentBase): String {
        val key = s.fullSegmentEncryptionKeyUri ?: return "#EXT-X-KEY:METHOD=NONE\n"
        val name = blob(androidx.media3.common.util.UriUtil.resolveToUri(base, key), 0, C.LENGTH_UNSET.toLong(), ".key")
        return "#EXT-X-KEY:METHOD=AES-128,URI=\"$name\",IV=0x${s.encryptionIV.orEmpty().removePrefix("0x").removePrefix("0X")}\n"
    }

    private fun blob(uri: Uri, offset: Long, length: Long, ext: String): String {
        val id = "$uri@$offset+$length"
        names[id]?.let { return it }
        val bytes = retrying { fetch(DataSpec(uri, offset, length)).first }
        val name = "b${names.size}$ext"
        names[id] = name
        synchronized(lock) { blobs[name] = bytes }
        return name
    }

    private fun <T> retrying(block: () -> T): T {
        for (i in 1 until TRIES) try { return block() } catch (e: IOException) { if (closed) throw e; Thread.sleep(1_000) }
        return block()
    }

    private fun fetch(spec: DataSpec): Pair<ByteArray, Uri> = reading(spec) { source ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = source.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            if (out.size() + n > MAX_BLOB) throw Unsupported("not a playlist")
            out.write(buf, 0, n)
        }
        out.toByteArray() to (source.uri ?: spec.uri)
    }

    private inline fun <T> reading(spec: DataSpec, block: (DataSource) -> T): T {
        val source = http.createDataSource()
        current = source
        try {
            if (closed) throw IOException("closed")
            source.open(spec)
            return block(source)
        } finally { current = null; runCatching { source.close() } }
    }

    private fun save(seg: Segment, base: String, s: HlsMediaPlaylist.Segment) {
        if (closed) return
        val uri = androidx.media3.common.util.UriUtil.resolveToUri(base, s.url)
        try {
            retrying {
                // A retry goes on where the last one stopped: the player may already have read the rest.
                val left = if (s.byteRangeLength == C.LENGTH_UNSET.toLong()) s.byteRangeLength else s.byteRangeLength - seg.written
                if (left == 0L) return@retrying
                reading(DataSpec(uri, s.byteRangeOffset + seg.written, left)) { source ->
                    val out = try { files.writer(seg.name) } catch (e: IOException) { throw storage(e) }
                    out.use {
                        val buf = ByteArray(maxOf(64 * 1024, files.chunk))
                        val reader = ChunkReader(source, files.chunk)
                        while (!closed) {
                            val n = reader.read(buf)
                            if (n == C.RESULT_END_OF_INPUT) break
                            try { out.write(seg.written, buf, 0, n) } catch (e: IOException) { throw storage(e) }
                            synchronized(lock) { seg.written += n; lock.notifyAll() }
                        }
                    }
                }
            }
        } catch (e: IOException) {
            if (closed || broken) throw e
            synchronized(lock) { seg.failed = true; version++; lock.notifyAll() } // listed as a gap: the rest goes on
            return
        }
        synchronized(lock) { seg.done = true; evict(); lock.notifyAll() }
    }

    private fun storage(e: IOException) = e.also { broken = true }

    private fun evict() {
        while (segments.size > MIN_SEGMENTS) {
            val first = segments.first()
            if (!first.done && !first.failed) return
            if (segments.sumOf { it.durationUs } - first.durationUs < maxMs * 1000 && segments.sumOf { it.written } <= maxBytes) return
            segments.removeFirst()
            files.delete(first.name)
            if (first.discontinuity) discontinuities++
        }
    }

    /** The playlist of what is kept; asked again, it waits up to a segment for something new, so that the player learns of it at once. */
    private fun playlist(): ByteArray = synchronized(lock) {
        val until = System.nanoTime() + targetUs * 1000
        while (!closed && failure == null && (segments.isEmpty() || version == served)) {
            if (segments.isEmpty()) lock.wait() else {
                val ms = (until - System.nanoTime()) / 1_000_000
                if (ms <= 0) break
                lock.wait(ms)
            }
        }
        failure?.let { throw it }
        if (closed) throw IOException("closed")
        served = version
        buildString {
            append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:${(targetUs + 999_999) / 1_000_000}\n")
            append("#EXT-X-MEDIA-SEQUENCE:${segments.first().n}\n#EXT-X-DISCONTINUITY-SEQUENCE:$discontinuities\n")
            var keys = ""
            for (s in segments) {
                if (s.discontinuity) append("#EXT-X-DISCONTINUITY\n")
                if (s.keys != keys) { append(s.keys); keys = s.keys }
                if (s.failed) append("#EXT-X-GAP\n")
                append("#EXTINF:${"%.6f".format(java.util.Locale.ROOT, s.durationUs / 1e6)},\n${s.name}\n")
            }
        }.toByteArray()
    }

    fun source(): DataSource = Source()

    private inner class Source : DataSource {
        private var uri: Uri? = null
        private var pos = 0L
        private var bytes: ByteArray? = null
        private var seg: Segment? = null
        private var file: ShiftFiles.Reader? = null

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long = interruptible {
            uri = dataSpec.uri
            pos = dataSpec.position
            val name = dataSpec.uri.lastPathSegment.orEmpty()
            bytes = if (name == "index.m3u8") playlist() else synchronized(lock) { blobs[name] }
            if (bytes == null) seg = synchronized(lock) { segments.firstOrNull { it.name == name } } ?: throw IOException("no longer kept: $name")
            bytes?.let { it.size - pos } ?: C.LENGTH_UNSET.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = interruptible {
            if (length == 0) return@interruptible 0
            bytes?.let { b ->
                val n = minOf(length.toLong(), b.size - pos).toInt()
                if (n <= 0) return@interruptible C.RESULT_END_OF_INPUT
                b.copyInto(buffer, offset, pos.toInt(), pos.toInt() + n)
                pos += n
                return@interruptible n
            }
            val s = seg ?: throw IOException("not open")
            val n = synchronized(lock) {
                while (s.written <= pos) {
                    if (s.done) return@interruptible C.RESULT_END_OF_INPUT
                    if (s.failed) throw IOException("segment not received")
                    failure?.let { throw it }
                    if (closed) throw IOException("closed")
                    lock.wait()
                }
                minOf(length.toLong(), s.written - pos).toInt()
            }
            val f = file ?: files.reader(s.name).also { file = it }
            f.read(pos, buffer, offset, n)
            pos += n
            n
        }

        /** The player interrupts its loading thread to stop it. */
        private inline fun <T> interruptible(block: () -> T): T =
            try { block() } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException() }

        override fun getUri(): Uri? = uri

        override fun close() { uri = null; bytes = null; seg = null; file?.close(); file = null }
    }

    override fun close(): Thread {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        pump.interrupt()
        // As Timeshift: the interrupt doesn't end a read blocked in the socket, and the account may allow only one connection.
        Thread({
            pump.join(100)
            if (pump.isAlive) { runCatching { current?.close() }; pump.join(5_000) }
            runCatching { files.deleteAll() }
        }, "hls-shift-close").apply { isDaemon = true }.start()
        return pump
    }

    companion object {
        const val ROOT = "timeshift://live"
        private const val MAX_MISSES = 5
        private const val TRIES = 3
        private const val MIN_SEGMENTS = 4
        private const val MAX_BLOB = 4 shl 20
    }
}

/** The best quality the connection allows; the codecs every box plays first. */
@OptIn(UnstableApi::class)
internal fun pickVariant(all: List<HlsMultivariantPlaylist.Variant>, bitsPerSecond: Long): HlsMultivariantPlaylist.Variant? {
    fun odd(v: HlsMultivariantPlaylist.Variant) = v.format.codecs?.let { c -> listOf("hvc1", "hev1", "dvh", "av01", "vp09").any { it in c } } == true
    val usual = all.filterNot(::odd).ifEmpty { all }.let { l -> l.filter { it.format.height <= 1080 }.ifEmpty { l } }
    return usual.filter { it.format.bitrate <= bitsPerSecond * 7 / 10 }.maxByOrNull { it.format.bitrate } ?: usual.minByOrNull { it.format.bitrate }
}
