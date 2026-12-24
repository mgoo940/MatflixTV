package com.matflixtv.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.ts.TsPayloadReader

/**
 * Some channels send video packets with no timestamp. Media3 before 1.9 throws IllegalArgumentException on them, so the channel
 * never played though VLC plays it (email 17 Dec; androidx/media #2764). shortcut: delete this file once Media3 is 1.9 or newer.
 */
@OptIn(UnstableApi::class)
internal class GuardedExtractors(private val captions: List<androidx.media3.common.Format>) : ExtractorsFactory {
    private val real = DefaultExtractorsFactory().setTsSubtitleFormats(captions)
    private var subtitles: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var transcode = true

    override fun setSubtitleParserFactory(f: SubtitleParser.Factory): ExtractorsFactory { subtitles = f; real.setSubtitleParserFactory(f); return this }
    @Deprecated("Media3's own") @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(on: Boolean): ExtractorsFactory { transcode = on; real.experimentalSetTextTrackTranscodingEnabled(on); return this }
    override fun createExtractors(): Array<Extractor> = guard(real.createExtractors())
    override fun createExtractors(uri: Uri, headers: Map<String, List<String>>): Array<Extractor> = guard(real.createExtractors(uri, headers))

    private fun guard(all: Array<Extractor>) = Array(all.size) { i -> all[i].let { if (it is TsExtractor) ts() else it } }

    private fun ts(): Extractor {
        val readers = DefaultTsPayloadReaderFactory(0, captions)
        return VideoPmtWait(TsExtractor(TsExtractor.MODE_SINGLE_PMT, if (transcode) 0 else TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA, subtitles, TimestampAdjuster(0), object : TsPayloadReader.Factory by readers {
            override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo) = readers.createPayloadReader(streamType, esInfo)
                // Rich (HDHomeRun, 21 Dec): a channel that never starts; its log should show what the stream holds.
                .also { r -> android.util.Log.i("MatflixTs", "stream type 0x%02x %s%s".format(streamType, esInfo.language ?: "", if (r == null) " (not played)" else "")) }
                ?.let { if (streamType == TsExtractor.TS_STREAM_TYPE_H264 || streamType == TsExtractor.TS_STREAM_TYPE_H265) TimestampGuard(it) else it }
        }, TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES))
    }
}

/** A PES packet with no timestamp goes on from the one before it (its header dropped); before the first timestamp nothing can be shown, so it's left out. */
@OptIn(UnstableApi::class)
internal class TimestampGuard(private val real: TsPayloadReader) : TsPayloadReader {
    private var timed = false

    override fun init(adjuster: TimestampAdjuster, output: ExtractorOutput, ids: TsPayloadReader.TrackIdGenerator) = real.init(adjuster, output, ids)
    override fun seek() { timed = false; real.seek() }
    override fun consume(data: ParsableByteArray, flags: Int) {
        val p = data.position; val b = data.data
        val start = flags and TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR != 0
        val untimed = start && data.bytesLeft() >= PES_HEADER && b[p].toInt() == 0 && b[p + 1].toInt() == 0 && b[p + 2].toInt() == 1 && b[p + 7].toInt() and 0x80 == 0
        if (start && !untimed) timed = true
        if (!timed) return
        if (untimed) data.position = minOf(data.limit(), p + PES_HEADER + (b[p + 8].toInt() and 0xFF))
        real.consume(data, if (untimed) flags and TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR.inv() else flags)
    }

    private companion object { const val PES_HEADER = 9 }
}

/**
 * Rich, beta email 14–21 Dec (HDHomeRun through Dispatcharr): a tuner that is still starting sends a programme table listing only the sound.
 * Media3 reads the table once, so the channel played with no picture; reconnecting met the same table or an HTTP 500.
 * When the first table lists no video, the packets up to one that does are dropped, so the extractor starts on a full table.
 * A first table with video (nearly every stream) costs nothing: it's only peeked at. Radio gives up after [WAIT_MS].
 */
@OptIn(UnstableApi::class)
internal class VideoPmtWait(private val real: Extractor, private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) : Extractor by real {
    private var waiting = true
    private var skipping = false
    private var deadline = 0L
    private var peeked = 0
    private val pmtPids = HashSet<Int>()
    private val p = ByteArray(TS)

    override fun read(input: androidx.media3.extractor.ExtractorInput, seekPosition: androidx.media3.extractor.PositionHolder): Int {
        if (!waiting) return real.read(input, seekPosition)
        if (!skipping) {
            while (peeked < MAX_PEEK && input.peekFully(p, 0, TS, true)) {
                peeked += TS
                when (table()) {
                    VIDEO, NOT_TS -> break
                    AUDIO -> { input.skipFully(peeked); skipping = true; deadline = clock() + WAIT_MS; return Extractor.RESULT_CONTINUE }
                }
            }
            input.resetPeekPosition(); waiting = false; return Extractor.RESULT_CONTINUE
        }
        if (clock() >= deadline) { waiting = false; return Extractor.RESULT_CONTINUE }
        if (!input.readFully(p, 0, TS, true)) return Extractor.RESULT_END_OF_INPUT
        val t = table()
        if (t == VIDEO || t == NOT_TS) waiting = false // the full table (or lost sync): the extractor takes over from the next packet
        return Extractor.RESULT_CONTINUE
    }

    /** What packet [p] is; PAT packets also note the programme tables' PIDs. Sections are read within the one packet. */
    private fun table(): Int {
        if (p[0] != SYNC) return NOT_TS
        val pid = (p[1].toInt() and 0x1F shl 8) or (p[2].toInt() and 0xFF)
        if (p[1].toInt() and 0x40 == 0 || pid != 0 && pid !in pmtPids) return OTHER
        var at = 4 + (if (p[3].toInt() and 0x20 != 0) 1 + (p[4].toInt() and 0xFF) else 0)
        if (at >= TS) return OTHER
        at += 1 + (p[at].toInt() and 0xFF) // pointer field
        if (at + 12 > TS) return OTHER
        val end = minOf(TS, at + 3 + ((p[at + 1].toInt() and 0x0F shl 8) or (p[at + 2].toInt() and 0xFF)) - 4) // CRC left out
        if (pid == 0) {
            var i = at + 8
            while (i + 4 <= end) { if (p[i].toInt() != 0 || p[i + 1].toInt() != 0) pmtPids += (p[i + 2].toInt() and 0x1F shl 8) or (p[i + 3].toInt() and 0xFF); i += 4 }
            return OTHER
        }
        var i = at + 12 + ((p[at + 10].toInt() and 0x0F shl 8) or (p[at + 11].toInt() and 0xFF))
        while (i + 5 <= end) {
            if ((p[i].toInt() and 0xFF) in VIDEO_TYPES) return VIDEO
            i += 5 + ((p[i + 3].toInt() and 0x0F shl 8) or (p[i + 4].toInt() and 0xFF))
        }
        return AUDIO
    }

    private companion object {
        const val TS = 188; const val SYNC = 0x47.toByte(); const val MAX_PEEK = 1 shl 20; const val WAIT_MS = 5_000L
        const val NOT_TS = 0; const val OTHER = 1; const val AUDIO = 2; const val VIDEO = 3
        /** MPEG-1/2, MPEG-4 part 2, H.264, H.265. */
        val VIDEO_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, 0x24)
    }
}
