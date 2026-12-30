package com.matflixtv.app.data.epg

import androidx.room.withTransaction
import com.matflixtv.app.data.logos.compactKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.matflixtv.app.data.settings.GuideKind
import com.matflixtv.app.data.settings.AppSettings
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.ProgrammeEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.EpgLinkEntity
import com.matflixtv.app.data.db.EpgSourceEntity

/** [matched] includes [borrowed]. */
data class MatchResult(val matched: Int, val unmatched: Int, val borrowed: Int = 0)

/** Channel override if set, otherwise its EPG source's offset (spec §4.4). */
fun effectiveOffsetMinutes(channel: ChannelEntity, source: EpgSourceEntity): Int =
    channel.epgOffsetMinutes ?: source.offsetMinutes

/**
 * Resolves each channel's EPG link (spec §4.4), first hit wins: manual link (never touched) →
 * per source by priority: exact tvg-id, then normalised name equality → near names across sources.
 * Auto links are rewritten on every run.
 */
/**
 * A name's words for abbreviation matching: camel case split ("SkySp" → sky sp), country prefix, brackets and quality tags
 * dropped as for logos (a playlist's trailing country too, [playlist]).
 */
internal fun matchWords(name: String, playlist: Boolean): List<String>? = keysOf(name, playlist).second

/** [compactKey] and [matchWords] from one logo-key pass (two passes per name made a rematch ~35 s slower on a Chromecast). */
private fun keysOf(name: String, playlist: Boolean): Pair<String?, List<String>?> {
    val key = com.matflixtv.app.data.logos.logoKey(name, dropCountry = playlist)?.key
    val wordsKey = if (hasCamelBoundary(name)) com.matflixtv.app.data.logos.logoKey(splitCamelCase(name), dropCountry = playlist)?.key else key
    val compact = key?.replace("-", "")?.takeIf { it.isNotEmpty() }
    val words = wordsKey?.split('-')?.filter { it.isNotEmpty() }?.takeIf { it.size >= 2 }
    return compact to words
}

/** Fast zero-regex check for ASCII camelCase boundary ("SkySp"). */
private fun hasCamelBoundary(s: String): Boolean {
    for (i in 1 until s.length) {
        val prev = s[i - 1]
        val cur = s[i]
        if (prev in 'a'..'z' && cur in 'A'..'Z') return true
    }
    return false
}

private fun splitCamelCase(s: String): String {
    val sb = StringBuilder(s.length + 4)
    for (i in 0 until s.length) {
        val cur = s[i]
        if (i > 0 && s[i - 1] in 'a'..'z' && cur in 'A'..'Z') sb.append(' ')
        sb.append(cur)
    }
    return sb.toString()
}

/**
 * Guides shorten words ("SkySp Action" for Sky Sports Action, user 18 Dec): as many words, the first the same, and each other
 * the start of its counterpart (2+ letters); numbers only equal, so "Sky Sports 1" never takes "Sky Sports 10".
 */
internal fun wordsFit(a: List<String>, b: List<String>): Boolean = a.size == b.size && a[0] == b[0] && a.indices.all { i ->
    val (x, y) = a[i] to b[i]
    x == y || x.none(Char::isDigit) && y.none(Char::isDigit) && minOf(x.length, y.length) >= 2 && (x.startsWith(y) || y.startsWith(x))
}

class EpgMatcher(
    private val db: AppDatabase,
    /** Guide source and borrowing settings; read on each rematch so every caller follows them. */
    private val settings: suspend () -> AppSettings = { AppSettings() },
    private val now: () -> Long = System::currentTimeMillis,
    /** The guide URLs the playlist supplies, which tell Playlist from Your EPG sources; null = not known (all Playlist). */
    private val ownUrls: suspend (Long) -> Set<String>? = { null },
) {
    private val lastInputFingerprints = java.util.concurrent.ConcurrentHashMap<Long, Pair<Long, MatchResult>>()
    private val _cacheHits = java.util.concurrent.atomic.AtomicInteger(0)
    private val _fullRuns = java.util.concurrent.atomic.AtomicInteger(0)

    @androidx.annotation.VisibleForTesting
    internal val cacheHits: Int get() = _cacheHits.get()

    @androidx.annotation.VisibleForTesting
    internal val fullRuns: Int get() = _fullRuns.get()

    /** Clears cached fingerprint for [providerId] so the next rematch runs unconditionally. */
    fun invalidate(providerId: Long) {
        lastInputFingerprints.remove(providerId)
    }

    /** Clears cached fingerprints for every provider (e.g. after clearing guide data). */
    fun invalidateAll() {
        lastInputFingerprints.clear()
    }

    suspend fun rematch(providerId: Long, mode: List<GuideKind>? = null, borrow: Boolean? = null, force: Boolean = false): MatchResult {
        val s = settings()
        return rematchWith(providerId, mode ?: s.guideOrder, borrow ?: s.borrowSiblingGuide, s.guidesOff, force)
    }

    /**
     * Matching (~46k channels, tens of seconds on a TV box) runs outside any transaction, so user writes (favourites,
     * rename, manual links) aren't queued behind it; only writing changed automatic links is one short transaction.
     */
    private suspend fun rematchWith(
        providerId: Long,
        mode: List<GuideKind>,
        borrow: Boolean,
        off: Set<String>,
        force: Boolean,
    ): MatchResult = withContext(GuideWork) {
        val epg = db.epgDao()
        val clock = System.currentTimeMillis(); val phases = StringBuilder()
        fun phase(name: String) { phases.append(" $name=${System.currentTimeMillis() - clock}") }
        val rules = db.ruleDao().nameRules(providerId)
        val own = ownUrls(providerId)
        val allSources = epg.sources(providerId)
        val sources = selectSources(allSources, mode, own, off)
        val sourceChannels = sources.map { s ->
            currentCoroutineContext().ensureActive()
            s to epg.channels(s.id)
        }
        val existingLinks = epg.links(providerId)
        val channels = db.channelDao().byProvider(providerId)
        val categories = db.categoryDao().allKinds(providerId)
        // A guide that has run out (provider feeds sometimes stop hours early) gives way to a later source that still has one.
        val live = db.programmeDao().liveKeys(now()).toHashSet()

        val fp = computeFingerprint(
            channels = channels,
            categories = categories,
            allSources = allSources,
            sources = sources,
            sourceChannels = sourceChannels,
            own = own,
            rules = rules,
            links = existingLinks,
            mode = mode,
            borrow = borrow,
            off = off,
            live = live,
        )
        if (!force) {
            val cached = lastInputFingerprints[providerId]
            if (cached != null && cached.first == fp) {
                _cacheHits.incrementAndGet()
                android.util.Log.i(EpgImporter.TAG, "rematch $providerId skipped (inputs unchanged, matched=${cached.second.matched})")
                return@withContext cached.second
            }
        }
        _fullRuns.incrementAndGet()

        val normaliser = NameNormaliser(rules)
        val openSource = sources.indices.filter { guideKindOf(sources[it], own) == GuideKind.OPEN_SOURCE }.toSet()
        val sortedOpenSource = openSource.sorted()
        val openSourceIds = openSource.mapTo(HashSet()) { sources[it].id }

        // Per source, in priority order: xmltv ids, exact (lightly normalised) names, and rule-normalised names.
        val ids = ArrayList<Pair<Long, Set<String>>>(sources.size)
        val names = ArrayList<NameIndex>(sources.size)
        val guideNames = HashMap<String, MutableList<String>>() // what the other guides call their channels, by programme key
        for ((s, rows) in sourceChannels) {
            currentCoroutineContext().ensureActive()
            ids += s.id to rows.mapTo(HashSet(rows.size * 4 / 3 + 1)) { it.xmltvId }
            names += indexOf(s.id, rows.map { it.xmltvId to it.displayName }, normaliser)
            if (openSource.isNotEmpty() && names.lastIndex !in openSource) {
                for (r in rows) {
                    guideNames.getOrPut(ProgrammeEntity.key(s.id, r.xmltvId)) { ArrayList(1) } += r.displayName
                }
            }
        }
        // A playlist name with a typo ("SKY SPORT CKRECKT") finds its pictures by the name its own guide has for it; once per guide channel.
        val byGuideName = HashMap<String, Pair<Long, String>?>()
        val nameKeysCache = HashMap<String, NameKeys>(minOf(channels.size, 8192))
        fun keysFor(name: String): NameKeys = nameKeysCache.getOrPut(name) { NameKeys(name, normaliser) }
        fun fillByGuideName(l: EpgLinkEntity): Pair<Long, String>? {
            val key = ProgrammeEntity.key(l.sourceId, l.xmltvId)
            if (key !in byGuideName) byGuideName[key] = guideNames[key].orEmpty().firstNotNullOfOrNull { n ->
                val k = keysFor(n)
                sortedOpenSource.firstNotNullOfOrNull { i -> nameId(k, names[i], live)?.let { names[i].sourceId to it } }
            }
            return byGuideName[key]
        }

        phase("index")
        val manualLinks = existingLinks.filter { it.manual }
        val manual = manualLinks.mapTo(HashSet(manualLinks.size * 4 / 3 + 1)) { it.channelId }
        val links = ArrayList<EpgLinkEntity>(channels.size)
        var processed = 0
        for (c in channels) {
            if (c.id in manual) continue
            if ((++processed and 0x3FF) == 0) currentCoroutineContext().ensureActive()
            // Source by source in priority order, its ids then its names (user, 18 Dec: with the open-source guide first, a
            // tvg-id in the playlist's own guide still beat it, so its pictures never showed). The first one still on air wins.
            val keys = keysFor(c.name)  // cached per channel name, not recomputed per source or duplicate name
            var first: EpgLinkEntity? = null
            var foundLive = false
            for (i in ids.indices) {
                val idMatch = byIdIn(c, ids[i])
                if (idMatch != null) {
                    if (first == null) first = idMatch
                    if (ProgrammeEntity.key(idMatch.sourceId, idMatch.xmltvId) in live) { first = idMatch; foundLive = true; break }
                }
                val nameMatch = byName(c, keys, names[i], live)
                if (nameMatch != null) {
                    if (first == null) first = nameMatch
                    if (ProgrammeEntity.key(nameMatch.sourceId, nameMatch.xmltvId) in live) { first = nameMatch; foundLive = true; break }
                }
            }
            // Last: a one-letter spelling difference ("Sky Cinema Premier" / "Premiere", #19), only after every exact key.
            if (!foundLive) {
                keys.compact?.let { k ->
                    for (n in names) {
                        val nearId = n.near.find(k) ?: continue
                        val nearLink = EpgLinkEntity(c.id, n.sourceId, nearId, manual = false)
                        if (first == null) first = nearLink
                        if (ProgrammeEntity.key(nearLink.sourceId, nearLink.xmltvId) in live) { first = nearLink; break }
                    }
                }
            }
            // Not the open-source guide but it's enabled: its match too, to fill missing pictures and gaps.
            val chosen = first ?: continue
            val chosenIsOpen = chosen.sourceId in openSourceIds
            val fill = if (chosenIsOpen || sortedOpenSource.isEmpty()) null
                else sortedOpenSource.firstNotNullOfOrNull { i -> byIdIn(c, ids[i]) ?: byName(c, keys, names[i], live) }
            val from = fill?.let { it.sourceId to it.xmltvId } ?: if (!chosenIsOpen && sortedOpenSource.isNotEmpty()) fillByGuideName(chosen) else null
            links += if (from == null) chosen else chosen.copy(fillSourceId = from.first, fillXmltvId = from.second)
        }
        phase("match")
        val borrowed = if (!borrow) emptyList() else {
            val country = categories.associate { it.id to it.country }
            borrowSiblings(channels, { ch -> ch.categoryId?.let(country::get) }, links + manualLinks)
        }
        links += borrowed

        // Write ONLY automatic links that were added, changed, or removed — avoiding 46k full-table rewrites when unchanged.
        var upsertedCount = 0
        var deletedCount = 0
        db.withTransaction {
            val currentLinks = epg.links(providerId)
            val manualNow = HashSet<Long>()
            val existingAuto = HashMap<Long, EpgLinkEntity>(currentLinks.size)
            for (l in currentLinks) {
                if (l.manual) manualNow.add(l.channelId) else existingAuto[l.channelId] = l
            }
            // A playlist sync during the match can replace channels: skip links to ids gone since (FK crash, 1.3.0).
            val exists = db.channelDao().remoteIds(providerId).mapTo(HashSet()) { it.id }
            val desired = HashMap<Long, EpgLinkEntity>(links.size * 4 / 3 + 1)
            for (l in links) {
                if (l.channelId !in manualNow && l.channelId in exists) {
                    desired[l.channelId] = l
                }
            }
            val toDelete = ArrayList<Long>()
            for (oldId in existingAuto.keys) {
                if (oldId !in desired) toDelete += oldId
            }
            val toUpsert = ArrayList<EpgLinkEntity>()
            for ((chId, nextLink) in desired) {
                if (existingAuto[chId] != nextLink) toUpsert += nextLink
            }
            if (toDelete.isNotEmpty()) {
                deletedCount = toDelete.size
                toDelete.chunked(com.matflixtv.app.data.db.SQL_CHUNK).forEach { epg.deleteAutoLinksByChannelIds(it) }
            }
            if (toUpsert.isNotEmpty()) {
                upsertedCount = toUpsert.size
                toUpsert.chunked(500).forEach { epg.upsertLinks(it) }
            }
            // Always refresh EPG artwork so icon updates on unchanged (sourceId, xmltvId) links propagate;
            // SQL filters WHERE epgLogo IS NOT (...) so unchanged channels perform zero writes.
            epg.refreshEpgLogos(providerId)
        }
        phase("write")
        android.util.Log.i(EpgImporter.TAG, "rematch $providerId phases (ms, cumulative):$phases (upserted=$upsertedCount, deleted=$deletedCount)")
        val matched = links.size + manual.size
        val result = MatchResult(matched = matched, unmatched = channels.size - matched, borrowed = borrowed.size)
        // Recompute fingerprint against post-write links so consecutive identical rematch calls skip cleanly.
        val postLinks = epg.links(providerId)
        val postFp = computeFingerprint(
            channels = channels,
            categories = categories,
            allSources = allSources,
            sources = sources,
            sourceChannels = sourceChannels,
            own = own,
            rules = rules,
            links = postLinks,
            mode = mode,
            borrow = borrow,
            off = off,
            live = live,
        )
        lastInputFingerprints[providerId] = postFp to result
        result
    }

    private fun fnv64(s: String): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (i in 0 until s.length) {
            h = (h xor s[i].code.toLong()) * 1099511628211L
        }
        return h
    }

    private fun computeFingerprint(
        channels: List<ChannelEntity>,
        categories: List<com.matflixtv.app.data.db.CategoryEntity>,
        allSources: List<EpgSourceEntity>,
        sources: List<EpgSourceEntity>,
        sourceChannels: List<Pair<EpgSourceEntity, List<com.matflixtv.app.data.db.EpgChannelEntity>>>,
        own: Set<String>?,
        rules: List<com.matflixtv.app.data.db.NameRuleEntity>,
        links: List<EpgLinkEntity>,
        mode: List<GuideKind>,
        borrow: Boolean,
        off: Set<String>,
        live: Set<String>,
    ): Long {
        var h = -3750763034362895579L
        fun mix(v: Long) { h = (h xor v) * 1099511628211L }
        fun mixStr(s: String?) {
            if (s == null) {
                mix(-1L)
            } else {
                mix(s.length.toLong())
                mix(fnv64(s))
            }
        }
        mix(channels.size.toLong())
        for (c in channels) {
            mix(c.id); mixStr(c.name); mixStr(c.tvgId); mix(c.categoryId ?: -1L); mix(if (c.hidden) 1L else 0L)
        }
        mix(categories.size.toLong())
        for (cat in categories) {
            mix(cat.id); mixStr(cat.country); mix(if (cat.hidden) 1L else 0L)
        }
        if (own == null) {
            mix(-1L)
        } else {
            mix(own.size.toLong())
            for (u in own.sorted()) mixStr(u)
        }
        mix(allSources.size.toLong())
        for (s in allSources) {
            mix(s.id); mix(s.priority.toLong()); mix(s.gen.toLong()); mix(s.lastFetched ?: -1L); mixStr(s.url); mixStr(s.origin)
        }
        mix(sources.size.toLong())
        for (s in sources) {
            mix(s.id); mix(s.priority.toLong()); mix(s.gen.toLong()); mix(s.lastFetched ?: -1L); mixStr(s.url); mixStr(s.origin)
        }
        mix(sourceChannels.size.toLong())
        for ((s, rows) in sourceChannels) {
            mix(s.id)
            mix(rows.size.toLong())
            for (r in rows) {
                mixStr(r.xmltvId); mixStr(r.displayName); mixStr(r.icon)
            }
        }
        mix(rules.size.toLong())
        for (r in rules) {
            mix(r.id); mix(r.order.toLong()); mix(if (r.enabled) 1L else 0L); mix(r.type.ordinal.toLong()); mixStr(r.pattern); mixStr(r.replacement)
        }
        val sortedLinks = links.sortedBy { it.channelId }
        mix(sortedLinks.size.toLong())
        for (l in sortedLinks) {
            mix(l.channelId); mix(l.sourceId); mixStr(l.xmltvId)
            mix(if (l.manual) 1L else 0L)
            mix(l.fillSourceId ?: -1L); mixStr(l.fillXmltvId)
        }
        mix(mode.size.toLong())
        for (g in mode) mix(g.ordinal.toLong())
        mix(if (borrow) 1L else 0L)
        mix(off.size.toLong())
        for (o in off.sorted()) mixStr(o)
        mix(live.size.toLong())
        var liveSum = 0L
        var liveXor = 0L
        var liveSq = 0L
        for (k in live) {
            val kh = fnv64(k)
            liveSum += kh
            liveXor = liveXor xor kh
            liveSq += kh * kh
        }
        mix(liveSum); mix(liveXor); mix(liveSq)
        return h
    }

    private fun indexOf(sourceId: Long, rows: List<Pair<String, String>>, normaliser: NameNormaliser) = NameIndex(sourceId).also { index ->
        for ((xmltvId, displayName) in rows) {
            val name = displayName
            index.exact.putIfAbsent(EpgImporter.simpleNormalise(name), xmltvId)
            index.ruled.getOrPut(normaliser.normalise(name)) { ArrayList() } += Candidate(xmltvId, PLUS_ONE.containsMatchIn(name))
            val (compact, words) = keysOf(name, playlist = false)
            compact?.let { index.compact.putIfAbsent(it, xmltvId) }
            words?.let { w -> index.short.getOrPut(w[0] to w.size) { ArrayList() } += w to xmltvId }
        }
    }

    /**
     * For importing one of [providerId]'s guides: given its channels (xmltv id → display name), the ids a shown channel of the
     * playlist could be matched to (tvg-id, name, near name, or an existing automatic/manual/borrowed/fill link). Other channels'
     * programmes aren't stored (user, 18 Dec: a 64 MB guide took 3 min to import, for channels never shown).
     * shortcut: a channel shown again later (category unhidden) gets its guide at the next update or Update now.
     */
    suspend fun wanted(providerId: Long): (List<Pair<String, String>>) -> Set<String> {
        val normaliser = NameNormaliser(db.ruleDao().nameRules(providerId))
        val shown = db.channelDao().shownForGuide(providerId)
        if (shown.isEmpty()) return { rows -> rows.mapTo(HashSet()) { it.first } } // channels not loaded yet: keep everything
        val shownIds = shown.mapTo(HashSet(shown.size * 4 / 3 + 1)) { it.id }
        val allLinks = db.epgDao().links(providerId)
        // Also the names their guides have for them, as [rematch] looks pictures up by those too.
        val keys = (shown.map { it.name } + db.epgDao().linkedGuideNames(providerId)).distinct().map { NameKeys(it, normaliser) }
        val direct = shown.mapNotNullTo(HashSet()) { it.tvgId?.takeIf(String::isNotBlank) }
        for (l in allLinks) {
            if (l.manual || l.channelId in shownIds) {
                if (l.xmltvId.isNotEmpty()) direct.add(l.xmltvId)
                l.fillXmltvId?.takeIf { it.isNotEmpty() }?.let(direct::add)
            }
        }
        return { rows ->
            val index = indexOf(0, rows, normaliser)
            rows.mapTo(HashSet()) { it.first }.filterTo(HashSet()) { it in direct }.also { out ->
                for (k in keys) { (nameId(k, index) ?: k.compact?.let { index.near.find(it) })?.let(out::add); out += shortIds(k, index) }
            }
        }
    }

    private class Candidate(val xmltvId: String, val plusOne: Boolean)
    private class NameIndex(val sourceId: Long) {
        val exact = HashMap<String, String>()
        val ruled = HashMap<String, MutableList<Candidate>>()
        /** Last resort: number words as digits, tags and spacing ignored (open-source files name channels differently). */
        val compact = HashMap<String, String>()
        /** (first word, word count) → names' words and id, for shortened words ([wordsFit]). */
        val short = HashMap<Pair<String, Int>, MutableList<Pair<List<String>, String>>>()
        /** Built on first use: most channels match before it. */
        val near by lazy { com.matflixtv.app.data.logos.NearKeys(compact) }
    }

    /**
     * Per source by priority: an exact name match first, then rule-normalised equality. Rules strip "+1",
     * so "Channel 4" and "Channel 4 +1" share a key; prefer the candidate whose +1-ness matches the channel,
     * falling back to the other (a +1 channel with no +1 guide uses the main guide).
     */
    private fun byIdIn(c: ChannelEntity, ids: Pair<Long, Set<String>>): EpgLinkEntity? =
        c.tvgId?.takeIf { it.isNotBlank() && it in ids.second }?.let { EpgLinkEntity(c.id, ids.first, it, manual = false) }

    private class NameKeys(name: String, normaliser: NameNormaliser) {
        val exact = EpgImporter.simpleNormalise(name)
        val ruled = normaliser.normalise(name).takeIf { it.isNotEmpty() }
        val plusOne = PLUS_ONE.containsMatchIn(name)
        private val keys = keysOf(name, playlist = true)
        val compact = keys.first
        val words = keys.second
    }

    private fun byName(c: ChannelEntity, k: NameKeys, n: NameIndex, live: Set<String>): EpgLinkEntity? =
        nameId(k, n, live)?.let { EpgLinkEntity(c.id, n.sourceId, it, manual = false) }

    /** [live]: programme keys on air now; of one name's variants the first on air wins (UK1's "SkySp Racing" is empty, "… HD" isn't). */
    private fun nameId(k: NameKeys, n: NameIndex, live: Set<String> = emptySet()): String? {
        val ruled = k.ruled ?: return null
        return n.exact[k.exact]
            ?: n.ruled[ruled]?.let { cands -> (cands.firstOrNull { it.plusOne == k.plusOne } ?: cands.first()).xmltvId }
            ?: k.compact?.let { n.compact[it] }
            // Last for this source: shortened words, when exactly one guide name fits ("SkySp Golf" and "SkySp Golf HD" are one name).
            ?: shortIds(k, n).let { ids -> ids.firstOrNull { ProgrammeEntity.key(n.sourceId, it) in live } ?: ids.firstOrNull() }
    }

    /** Shortened words: the guide channels that fit, when they're all one name ("SkySp Golf" and "SkySp Golf HD"); else none. */
    private fun shortIds(k: NameKeys, n: NameIndex): List<String> =
        k.words?.let { w -> n.short[w[0] to w.size]?.filter { wordsFit(it.first, w) }?.takeIf { f -> f.distinctBy { it.first }.size == 1 }?.map { it.second } }.orEmpty()

    private companion object {
        val PLUS_ONE = Regex("""\+\s*1(?!\d)""")
    }
}
