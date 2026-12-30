package com.matflixtv.app.data.epg

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneOffset

data class XChannel(val id: String, val displayNames: List<String>, val icon: String?)

data class XProgramme(
    val channelId: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val desc: String?,
    val episodeNum: String?,
    val icon: String?,
    val ageRating: Int? = null,
    val categories: List<String> = emptyList(),
)

object XmltvTime {
    private const val DAY_MS = 86_400_000L

    // Single-entry thread-local cache for (year, month, day) -> epochDay: XMLTV feeds group programmes by day.
    private val lastDate = ThreadLocal<LongArray>()

    private fun digits2(s: String, i: Int): Int {
        val d1 = s[i] - '0'
        val d2 = s[i + 1] - '0'
        if ((d1 or d2) < 0 || d1 > 9 || d2 > 9) return -1
        return d1 * 10 + d2
    }

    private fun digits4(s: String, i: Int): Int {
        val hi = digits2(s, i)
        val lo = digits2(s, i + 2)
        if (hi < 0 || lo < 0) return -1
        return hi * 100 + lo
    }

    private fun epochDayOf(year: Int, month: Int, day: Int): Long {
        val packed = (year.toLong() shl 16) or (month.toLong() shl 8) or day.toLong()
        var slot = lastDate.get()
        if (slot != null && slot[0] == packed) return slot[1]
        val epochDay = java.time.LocalDate.of(year, month, day).toEpochDay()
        if (slot == null) {
            slot = LongArray(2)
            lastDate.set(slot)
        }
        slot[0] = packed
        slot[1] = epochDay
        return epochDay
    }

    /** `yyyyMMddHHmm[ss][ ±HHMM]` → epoch millis; a missing offset means UTC. */
    fun parse(s: String): Long? {
        val len = s.length
        var i = 0
        while (i < len && s[i] <= ' ') i++
        if (i + 12 > len) return null

        val year = digits4(s, i)
        val month = digits2(s, i + 4)
        val day = digits2(s, i + 6)
        val hour = digits2(s, i + 8)
        val minute = digits2(s, i + 10)
        if (year < 0 || month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
        i += 12

        var second = 0
        if (i + 2 <= len) {
            val sec = digits2(s, i)
            if (sec >= 0) {
                if (sec > 59) return null
                second = sec
                i += 2
            }
        }

        while (i < len && s[i] <= ' ') i++
        var offsetSeconds = 0
        if (i < len && (s[i] == '+' || s[i] == '-')) {
            val sign = if (s[i] == '-') -1 else 1
            i++
            if (i + 2 <= len) {
                val offH = digits2(s, i)
                var mIdx = i + 2
                if (mIdx < len && s[mIdx] == ':') mIdx++
                if (offH >= 0 && mIdx + 2 <= len) {
                    val offM = digits2(s, mIdx)
                    if (offM in 0..59 && offH <= 18 && (offH < 18 || offM == 0)) {
                        offsetSeconds = sign * (offH * 3600 + offM * 60)
                    } else if (offM >= 0) {
                        return null
                    }
                }
            }
        }

        return try {
            val epochDay = epochDayOf(year, month, day)
            val secsOfDay = hour * 3600L + minute * 60L + second - offsetSeconds
            epochDay * DAY_MS + secsOfDay * 1000L
        } catch (_: java.time.DateTimeException) {
            null
        }
    }
}

/** Streaming XMLTV reader: memory use is independent of document size. */
class XmltvParser {

    /** Returns the number of programmes skipped as malformed. */
    fun parse(input: InputStream, onChannel: (XChannel) -> Unit, onProgramme: (XProgramme) -> Unit): Int {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // Real feeds contain bare '&' and HTML entities; relaxed mode keeps them as text instead of failing.
        p.setFeature(RELAXED, true)
        p.setInput(input, null)
        var skipped = 0
        var sawRootEnd = false
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && p.depth == 1) sawRootEnd = true
            if (event == XmlPullParser.START_TAG) {
                when (p.name) {
                    "channel" -> readChannel(p)?.let(onChannel)
                    "programme" -> readProgramme(p)?.let(onProgramme) ?: skipped++
                }
            }
            event = p.next()
        }
        // Relaxed mode tolerates EOF anywhere; a missing root end tag means a truncated download.
        if (!sawRootEnd) throw org.xmlpull.v1.XmlPullParserException("Truncated XMLTV document")
        return skipped
    }

    private companion object {
        const val RELAXED = "http://xmlpull.org/v1/doc/features.html#relaxed"

        /** Fast-path title whitespace normaliser avoiding regex allocations on ordinary single-line titles. */
        fun cleanTitle(raw: String): String {
            var needsCollapse = false
            var prevSpace = false
            for (idx in 0 until raw.length) {
                val c = raw[idx]
                if (c == '\n' || c == '\r' || c == '\t') {
                    needsCollapse = true
                    break
                }
                if (c == ' ') {
                    if (prevSpace) {
                        needsCollapse = true
                        break
                    }
                    prevSpace = true
                } else {
                    prevSpace = false
                }
            }
            return if (needsCollapse) raw.replace(SPACES, " ").trim() else raw.trim()
        }
    }

    private fun readChannel(p: XmlPullParser): XChannel? {
        val id = p.getAttributeValue(null, "id")?.trim()
        val names = ArrayList<String>(2)
        var icon: String? = null
        children(p) { name ->
            when (name) {
                "display-name" -> p.nextText().trim().takeIf { it.isNotEmpty() }?.let(names::add)
                "icon" -> { icon = icon ?: p.getAttributeValue(null, "src"); skip(p) }
                else -> skip(p)
            }
        }
        return id?.takeIf { it.isNotEmpty() }?.let { XChannel(it, names, icon) }
    }

    private fun readProgramme(p: XmlPullParser): XProgramme? {
        val start = p.getAttributeValue(null, "start")?.let(XmltvTime::parse)
        val stop = p.getAttributeValue(null, "stop")?.let(XmltvTime::parse)
        val channel = p.getAttributeValue(null, "channel")?.trim()
        var title: String? = null
        var desc: String? = null
        var subTitle: String? = null
        var episode: String? = null
        var onscreen: String? = null
        var icon: String? = null
        var age: Int? = null
        var categories: ArrayList<String>? = null
        children(p) { name ->
            when (name) {
                "rating" -> children(p) { v -> if (v == "value") com.matflixtv.app.data.parental.ageOf(p.nextText()).let { a -> if (age == null) age = a } else skip(p) }
                "category" -> p.nextText().trim().let {
                    if (it.isNotEmpty()) {
                        val list = categories ?: ArrayList<String>(2).also { l -> categories = l }
                        list.add(it)
                    }
                }
                "title" -> cleanTitle(p.nextText()).let { if (title == null) title = it } // a line break in a title hides the rest in a one-line cell
                "desc" -> p.nextText().trim().let { if (desc == null && it.isNotEmpty()) desc = it }
                "sub-title" -> p.nextText().trim().let { if (subTitle == null && it.isNotEmpty()) subTitle = it }
                "episode-num" -> {
                    val system = p.getAttributeValue(null, "system")
                    val text = p.nextText().trim().takeIf { it.isNotEmpty() }
                    if (system == "onscreen") onscreen = onscreen ?: text else episode = episode ?: text
                }
                "icon" -> { icon = icon ?: p.getAttributeValue(null, "src"); skip(p) }
                else -> skip(p)
            }
        }
        if (start == null || stop == null || channel.isNullOrEmpty()) return null
        // No desc: the sub-title stands in (some guides name a game's teams only there, e.g. "Galatasaray v Aston Villa").
        return XProgramme(channel, start, stop, title.orEmpty(), desc ?: subTitle, onscreen ?: episode, icon, age, categories ?: emptyList())
    }

    /** Calls [onChild] for each direct child start tag; [onChild] must consume the child up to its end tag. */
    private inline fun children(p: XmlPullParser, onChild: (String) -> Unit) {
        val depth = p.depth
        while (true) {
            val e = p.next()
            if (e == XmlPullParser.END_DOCUMENT) throw org.xmlpull.v1.XmlPullParserException("Unexpected end of document")
            if (e == XmlPullParser.END_TAG && p.depth == depth) return
            if (e == XmlPullParser.START_TAG) onChild(p.name)
        }
    }

    private fun skip(p: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> throw org.xmlpull.v1.XmlPullParserException("Unexpected end of document")
            }
        }
    }
}

private val SPACES = Regex("\\s+")
