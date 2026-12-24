package com.matflixtv.app.data.repo

import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.SQL_CHUNK
import com.matflixtv.app.data.epg.effectiveOffsetMinutes

/** A programme on a channel's own clock (EPG offset already applied). */
data class GuideProgramme(val title: String, val desc: String?, val episodeNum: String?, val start: Long, val stop: Long, val ageRating: Int? = null,
                          /** Made from the channel's name (name as guide): no real times or description to show. */ val fromName: Boolean = false,
                          /** The guide's picture for it (XMLTV <icon>), when the guide has one. */ val icon: String? = null)

/**
 * Channel name as guide (flchamp89, 8 Dec): event channels (ESPN+, Big Ten+, …) carry the event in their name and have no guide.
 * The event part: what follows the first ':' or '|' (the name itself when there's none).
 */
fun nameGuideTitle(name: String): String {
    val i = name.indexOfFirst { it == ':' || it == '|' }
    return name.substring(i + 1).trim().ifEmpty { name.trim() }.takeIf { i in 1..24 } ?: name.trim()
}

// A time, a date, "vs"/"v"/"@", or the words PPV or Event, anywhere in the name.
private val EVENT_HINT = Regex("""\b\d{1,2}[:.]\d{2}\b|\b\d{1,2}\s?(am|pm)\b|\b\d{1,2}/\d{1,2}\b| (vs?\.?|@) |\b(ppv|event)\b""", RegexOption.IGNORE_CASE)

/** The programme title for a channel without a guide whose name looks like an event ("ESPN+ 07: Duke vs UNC", "DAZN PPV 1"), or null. */
fun eventTitle(name: String): String? = nameGuideTitle(name).takeIf { EVENT_HINT.containsMatchIn(name) }

/**
 * [main] (the guide used) with [fill]'s help (the open-source guide): a programme without a picture takes the picture of
 * the fill programme covering at least half of it, and fill programmes in [main]'s gaps (overlapping none of it) are added.
 */
fun fillIn(main: List<GuideProgramme>, fill: List<GuideProgramme>): List<GuideProgramme> {
    if (fill.isEmpty()) return main.sortedBy { it.start }
    fun overlap(a: GuideProgramme, b: GuideProgramme) = minOf(a.stop, b.stop) - maxOf(a.start, b.start)
    val pictured = main.map { p ->
        if (p.icon != null) p
        else fill.filter { it.icon != null }.maxByOrNull { overlap(p, it) }?.takeIf { overlap(p, it) * 2 >= p.stop - p.start }?.let { p.copy(icon = it.icon) } ?: p
    }
    return (pictured + fill.filter { f -> main.none { overlap(it, f) > 0 } }).sortedBy { it.start }
}

class GuideRepository(private val db: AppDatabase,
                      /** A channel without guide data shown with its name as the programme, or null for none. */
                      private val nameGuide: suspend (ChannelEntity) -> String? = { null }) {
    /** Programmes overlapping [from, to) per channel id, in start order. Unlinked channels are absent. */
    suspend fun programmes(channels: List<ChannelEntity>, from: Long, to: Long): Map<Long, List<GuideProgramme>> {
        val links = channels.map { it.id }.chunked(SQL_CHUNK).flatMap { db.epgDao().linksFor(it) }.associateBy { it.channelId }
        // Each channel's own playlist: Favourites hold other playlists' channels too.
        val sources = channels.map { it.providerId }.distinct().flatMap { db.epgDao().sources(it) }.associateBy { it.id }
        val offsets = channels.mapNotNull { c ->
            val l = links[c.id] ?: return@mapNotNull null
            val s = sources[l.sourceId] ?: return@mapNotNull null
            c.id to (ProgrammeEntity.key(l.sourceId, l.xmltvId) to effectiveOffsetMinutes(c, s) * MIN)
        }.toMap()
        // The open-source guide's match, where it isn't the guide used: fills missing pictures and gaps.
        val fills = channels.mapNotNull { c ->
            val l = links[c.id] ?: return@mapNotNull null
            val s = sources[l.fillSourceId ?: return@mapNotNull null] ?: return@mapNotNull null
            c.id to (ProgrammeEntity.key(s.id, l.fillXmltvId ?: return@mapNotNull null) to effectiveOffsetMinutes(c, s) * MIN)
        }.toMap()
        if (offsets.isEmpty()) return withNames(channels, emptyMap(), from, to)
        val slack = (offsets.values + fills.values).maxOf { kotlin.math.abs(it.second) }
        val byKey = (offsets.values + fills.values).map { it.first }.distinct().chunked(SQL_CHUNK)
            .flatMap { db.programmeDao().window(it, from - slack, to + slack) }
            .groupBy { it.epgChannelKey }
        fun of(ko: Pair<String, Long>?) = ko?.let { (key, off) ->
            byKey[key].orEmpty().map { GuideProgramme(it.title, it.desc, it.episodeNum, it.start + off, it.stop + off, it.ageRating, icon = it.icon) }
                .filter { it.stop > from && it.start < to }
        }.orEmpty()
        return withNames(channels, offsets.mapValues { (id, ko) -> fillIn(of(ko), of(fills[id])) }, from, to)
    }

    /** Channels with nothing in the window that use their name as guide: one programme per day, so the header has a title. */
    private suspend fun withNames(channels: List<ChannelEntity>, found: Map<Long, List<GuideProgramme>>, from: Long, to: Long): Map<Long, List<GuideProgramme>> {
        val extra = channels.filter { found[it.id].isNullOrEmpty() }.mapNotNull { ch ->
            val title = nameGuide(ch) ?: return@mapNotNull null
            val day0 = java.util.Calendar.getInstance().apply { timeInMillis = from; set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
            ch.id to generateSequence(day0) { it + DAY }.takeWhile { it < to }.map { GuideProgramme(title, null, null, it, it + DAY, fromName = true) }.toList()
        }
        return if (extra.isEmpty()) found else found + extra
    }

    private companion object { const val MIN = 60_000L; const val DAY = 24 * 60 * MIN }
}
