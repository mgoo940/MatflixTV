package com.matflixtv.app.data.repo

import android.util.Log
import com.matflixtv.app.data.db.AppDatabase
import com.matflixtv.app.data.db.CatchUpLinkEntity
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.db.SQL_CHUNK
import com.matflixtv.app.data.model.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Automatic Catch-up Source Linking.
 *
 * Allows live channels without native provider catch-up (`archiveDays == null`) to use the catch-up
 * archive of a high-confidence equivalent channel within the **same playlist**, while keeping live
 * playback, category, logo, name, number, favourites, and parental controls strictly on the original channel.
 *
 * Matching is intentionally conservative:
 * - Never links across different providers/playlists.
 * - Never links channels with conflicting time-shift markers (`+1`, `+2`, `+24`).
 * - Never links channels with conflicting channel numbers (e.g. `BBC One` vs `BBC Two`, `Sky Sports 1` vs `2`).
 * - Never links channels with conflicting regional/local tags (e.g. `BBC One Scotland` vs `BBC One London` or generic `BBC One`).
 * - Never links channels with conflicting country codes (`UK` vs `US` / `IE`).
 * - Never links channels whose resolved EPG IDs or current/recent EPG schedules conflict.
 * - Prioritises donors in `UK | SKY TV` categories while supporting eligible catch-up donors across all categories.
 */
object CatchUpMatcher {

    /** Minimal channel metadata needed for pure, deterministic catch-up source matching. */
    data class Candidate(
        val id: Long,
        val providerId: Long,
        val name: String,
        val tvgId: String?,
        val categoryName: String?,
        val categoryCountry: String?,
        val archiveDays: Int?,
        val streamUrl: String,
        val hidden: Boolean = false,
        val epgXmltvId: String? = null,
        val recentProgrammeTitles: Set<String> = emptySet(),
    )

    data class MatchDecision(
        val channelId: Long,
        val donorChannelId: Long,
        val donorArchiveDays: Int,
        val confidence: Int,
    )

    internal data class ChannelProfile(
        val candidate: Candidate,
        val baseKey: String,
        val country: String?,
        val region: String?,
        val timeshift: String?,
        val numbers: List<String>,
        val tvgKey: String?,
        val epgKey: String?,
        val isUkSkyTvCategory: Boolean,
        val qualityScore: Int,
    )

    private val PREFIX_COUNTRY_RX = Regex("""^\s*[\[(|]?\s*(UK|GB|US|USA|IE|IRE|ROI|CA|CAN|AU|AUS|DE|FR|ES|IT|NL|PT|BE|SE|NO|DK|FI|PL|TR|IN|ZA|NZ)\s*[\])|:\-]+\s*""", RegexOption.IGNORE_CASE)
    private val TIMESHIFT_RX = Regex("""(?:\+\s*(1|2|3|4|12|24)|plus\s*(1|2|24))\b""", RegexOption.IGNORE_CASE)
    private val QUALITY_TOKENS = setOf(
        "uhd", "4k", "fhd", "hd", "sd", "hevc", "h265", "265", "h264", "264", "raw",
        "50fps", "60fps", "30fps", "fps", "hdr", "hdr10", "dv", "dolby", "1080p", "720p", "2160p",
        "vip", "low", "lq", "hq", "backup", "bk", "bu", "s1", "s2", "s3", "multi", "audio",
        "amz", "sky", "now", // NOTE: never strip sky/now globally! Removed below; keep only technical noise.
    ) - setOf("amz", "sky", "now")

    // Multi-word regional markers checked before single-word markers.
    private val MULTI_WORD_REGIONS = listOf(
        "northern ireland" to "ni",
        "north west" to "north_west",
        "north east" to "north_east",
        "south west" to "south_west",
        "south east" to "south_east",
        "west midlands" to "west_midlands",
        "east midlands" to "east_midlands",
        "tyne tees" to "tyne_tees",
        "east yorkshire" to "yorkshire",
        "west country" to "west_country",
        "channel islands" to "channel_islands",
        "isle of man" to "isle_of_man",
        "east anglia" to "anglia",
    )

    private val SINGLE_WORD_REGIONS = mapOf(
        "scotland" to "scotland",
        "scottish" to "scotland",
        "stv" to "stv",
        "alba" to "alba",
        "wales" to "wales",
        "welsh" to "wales",
        "cymru" to "wales",
        "ni" to "ni",
        "ulster" to "ni",
        "utv" to "utv",
        "ireland" to "ireland",
        "irish" to "ireland",
        "eire" to "ireland",
        "roi" to "ireland",
        "london" to "london",
        "granada" to "granada",
        "yorkshire" to "yorkshire",
        "meridian" to "meridian",
        "anglia" to "anglia",
        "central" to "central",
        "border" to "border",
        "midlands" to "midlands",
        "oxford" to "oxford",
        "cambridge" to "cambridge",
        "wessex" to "wessex",
        "west" to "west",
        "east" to "east",
        "north" to "north",
        "south" to "south",
        "pacific" to "pacific",
        "mountain" to "mountain",
        "atlantic" to "atlantic",
    )

    // Channels whose canonical brand name legitimately contains a directional word (not a regional feed).
    private val BRAND_DIRECTION_WHITELIST = setOf(
        "sky atlantic",
        "comedy central",
        "central news",
    )

    private val WORD_NUMBER_MAP = mapOf(
        "one" to "1",
        "two" to "2",
        "three" to "3",
        "four" to "4",
        "five" to "5",
    )

    private val NUMBER_TOKEN_RX = Regex("""\b(\d{1,3})\b""")
    private val NON_ALNUM_RX = Regex("""[^a-z0-9+]+""")
    private val QUALITY_4K_RX = Regex("""(?i)\b(4k|uhd|2160p)\b""")
    private val QUALITY_FHD_RX = Regex("""(?i)\b(fhd|1080p)\b""")
    private val QUALITY_HD_RX = Regex("""(?i)\b(hd|720p)\b""")
    private val QUALITY_SD_RX = Regex("""(?i)\b(sd|480p)\b""")

    private fun normaliseCountry(code: String?): String? = when (code?.trim()?.uppercase()) {
        "UK", "GB", "ENG", "GBR" -> "UK"
        "US", "USA" -> "US"
        "IE", "IRE", "ROI", "IRL" -> "IE"
        "CA", "CAN" -> "CA"
        "AU", "AUS" -> "AU"
        null, "" -> null
        else -> code.trim().uppercase()
    }

    private fun normaliseId(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { it.length >= 3 && it != "none" && it != "n/a" && it != "null" }

    private fun isUkSkyTvCategory(categoryName: String?): Boolean {
        val cat = categoryName?.trim()?.uppercase() ?: return false
        return (cat.contains("UK") || cat.contains("GB")) && cat.contains("SKY TV")
    }

    private fun qualityScore(name: String): Int = when {
        QUALITY_FHD_RX.containsMatchIn(name) -> 40
        QUALITY_HD_RX.containsMatchIn(name) -> 30
        QUALITY_4K_RX.containsMatchIn(name) -> 25 // Catch-up donors are typically HD/FHD; avoid preferring fragile 4K streams
        QUALITY_SD_RX.containsMatchIn(name) -> 10
        else -> 20
    }

    internal fun profileOf(c: Candidate): ChannelProfile {
        var working = c.name.trim()
        var prefixCountry: String? = null
        val prefixMatch = PREFIX_COUNTRY_RX.find(working)
        if (prefixMatch != null) {
            prefixCountry = normaliseCountry(prefixMatch.groupValues[1])
            working = working.substring(prefixMatch.range.last + 1).trim()
        }

        val country = prefixCountry ?: normaliseCountry(c.categoryCountry)

        // Extract explicit time-shift suffix (+1, +2, +24) before cleaning.
        val tsMatch = TIMESHIFT_RX.find(working)
        val timeshift = tsMatch?.let { m ->
            val digits = m.groupValues[1].ifEmpty { m.groupValues[2] }
            "+$digits"
        }
        if (tsMatch != null) {
            working = working.removeRange(tsMatch.range).trim()
        }

        // Fold using shared EPG normaliser base plus explicit preservation of numbers and regions.
        val lowered = working.lowercase()
            .replace('&', ' ')
            .replace('\'', ' ')
            .replace('.', ' ')
        var cleaned = NON_ALNUM_RX.replace(lowered, " ").trim()

        // Strip trailing/inline technical quality tags only (never strip channel numbers or regions).
        val tokens = cleaned.split(' ').filter { it.isNotEmpty() }.mapNotNull { tok ->
            when {
                tok in QUALITY_TOKENS -> null
                tok == "uk" || tok == "gb" -> null
                else -> tok
            }
        }
        val rejoined = tokens.joinToString(" ")

        // Detect regional variant (skipping brand-name directional words like "Sky Atlantic", "Comedy Central").
        var region: String? = null
        val isWhitelistedBrand = BRAND_DIRECTION_WHITELIST.any { rejoined.contains(it) }
        var withoutRegion = rejoined
        if (!isWhitelistedBrand) {
            for ((phrase, canonical) in MULTI_WORD_REGIONS) {
                val rx = Regex("""\b${Regex.escape(phrase)}\b""")
                if (rx.containsMatchIn(withoutRegion)) {
                    region = canonical
                    withoutRegion = rx.replace(withoutRegion, " ").trim()
                    break
                }
            }
            if (region == null) {
                val remTokens = withoutRegion.split(' ').filter { it.isNotEmpty() }
                // Only treat a single-word region as a regional tag if there is a base channel name alongside it.
                if (remTokens.size >= 2) {
                    val foundIdx = remTokens.indexOfLast { it in SINGLE_WORD_REGIONS }
                    if (foundIdx > 0) {
                        region = SINGLE_WORD_REGIONS[remTokens[foundIdx]]
                        withoutRegion = remTokens.filterIndexed { idx, _ -> idx != foundIdx }.joinToString(" ")
                    }
                }
            }
        }

        // Canonicalise spoken small numbers (BBC One -> bbc 1, ITV Two -> itv 2) while keeping digits distinct.
        val canonicalTokens = withoutRegion.split(' ').filter { it.isNotEmpty() }.map { tok ->
            WORD_NUMBER_MAP[tok] ?: tok
        }
        val baseKey = canonicalTokens.joinToString(" ").trim()
        val numbers = NUMBER_TOKEN_RX.findAll(baseKey).map { it.groupValues[1] }.toList()

        return ChannelProfile(
            candidate = c,
            baseKey = baseKey.ifEmpty { fallbackBaseKey(c.name) },
            country = country,
            region = region,
            timeshift = timeshift,
            numbers = numbers,
            tvgKey = normaliseId(c.tvgId),
            epgKey = normaliseId(c.epgXmltvId),
            isUkSkyTvCategory = isUkSkyTvCategory(c.categoryName),
            qualityScore = qualityScore(c.name),
        )
    }

    /** Conservative local fallback when stripping quality/country tokens leaves no base name. */
    private fun fallbackBaseKey(name: String): String =
        NON_ALNUM_RX.replace(name.trim().lowercase(Locale.ROOT), " ").trim()

    /**
     * Evaluates whether [donor] is a high-confidence catch-up source for [target].
     * Returns confidence score (80..100) or `null` if rejected.
     */
    internal fun matchConfidence(target: ChannelProfile, donor: ChannelProfile): Int? {
        if (target.candidate.id == donor.candidate.id) return null
        if (target.candidate.providerId != donor.candidate.providerId) return null
        if (target.candidate.archiveDays != null && target.candidate.archiveDays > 0) return null
        if (donor.candidate.archiveDays == null || donor.candidate.archiveDays <= 0) return null
        if (donor.candidate.hidden || donor.candidate.streamUrl.isBlank()) return null

        // Hard structural guards — never mismatch time-shift, region, country, or channel numbers.
        if (target.timeshift != donor.timeshift) return null
        if (target.region != donor.region) return null
        if (target.numbers != donor.numbers) return null
        if (target.country != null && donor.country != null && target.country != donor.country) return null

        // EPG identity conflict check: if both have explicit resolved EPG IDs and they differ, reject.
        val epgExact = target.epgKey != null && donor.epgKey != null && target.epgKey == donor.epgKey
        if (target.epgKey != null && donor.epgKey != null && !epgExact) return null

        val tvgExact = target.tvgKey != null && donor.tvgKey != null && target.tvgKey == donor.tvgKey
        val nameExact = target.baseKey.length >= 2 && target.baseKey == donor.baseKey

        // Require at least nameExact OR an explicit ID match whose base names are not contradictory.
        if (!nameExact && !epgExact && !tvgExact) return null
        if (!nameExact) {
            // Even when tvg/epg IDs match, verify names share significant overlap so misassigned EPG IDs never cross-link unrelated channels.
            val tWords = target.baseKey.split(' ').filter { it.length >= 2 }.toSet()
            val dWords = donor.baseKey.split(' ').filter { it.length >= 2 }.toSet()
            if (tWords.isEmpty() || dWords.isEmpty() || tWords.intersect(dWords).isEmpty()) return null
        }

        // Schedule compatibility check when both channels have programme titles in the same window.
        val tProgs = target.candidate.recentProgrammeTitles
        val dProgs = donor.candidate.recentProgrammeTitles
        if (tProgs.size >= 2 && dProgs.size >= 2 && tProgs.intersect(dProgs).isEmpty()) {
            return null
        }

        return when {
            nameExact && (epgExact || tvgExact) -> 100
            nameExact && target.country != null && target.country == donor.country -> 92
            nameExact -> 86
            epgExact || tvgExact -> 82
            else -> null
        }
    }

    /**
     * Computes high-confidence catch-up links for all non-catch-up channels of a single provider using
     * O(1)-amortised hash indices by normalised base name, TVG ID, and EPG ID.
     */
    fun computeLinks(candidates: List<Candidate>): List<MatchDecision> {
        if (candidates.isEmpty()) return emptyList()
        val profiles = candidates.map(::profileOf)
        val donors = profiles.filter {
            !it.candidate.hidden &&
                it.candidate.streamUrl.isNotBlank() &&
                (it.candidate.archiveDays ?: 0) > 0
        }
        if (donors.isEmpty()) return emptyList()

        val byBaseKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byTvgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byEpgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)

        for (d in donors) {
            if (d.baseKey.length >= 2) {
                byBaseKey.getOrPut(d.baseKey) { ArrayList(2) }.add(d)
            }
            d.tvgKey?.let { byTvgKey.getOrPut(it) { ArrayList(2) }.add(d) }
            d.epgKey?.let { byEpgKey.getOrPut(it) { ArrayList(2) }.add(d) }
        }

        val results = ArrayList<MatchDecision>()
        for (target in profiles) {
            if (target.candidate.hidden) continue
            if ((target.candidate.archiveDays ?: 0) > 0) continue

            val pool = LinkedHashSet<ChannelProfile>(4)
            if (target.baseKey.length >= 2) byBaseKey[target.baseKey]?.let(pool::addAll)
            target.tvgKey?.let { byTvgKey[it]?.let(pool::addAll) }
            target.epgKey?.let { byEpgKey[it]?.let(pool::addAll) }
            if (pool.isEmpty()) continue

            var bestDonor: ChannelProfile? = null
            var bestConfidence = -1
            for (donor in pool) {
                val conf = matchConfidence(target, donor) ?: continue
                if (bestDonor == null || isBetterDonor(donor, conf, bestDonor, bestConfidence)) {
                    bestDonor = donor
                    bestConfidence = conf
                }
            }
            if (bestDonor != null) {
                results += MatchDecision(
                    channelId = target.candidate.id,
                    donorChannelId = bestDonor.candidate.id,
                    donorArchiveDays = bestDonor.candidate.archiveDays!!,
                    confidence = bestConfidence,
                )
            }
        }
        return results
    }

    /**
     * Returns the subset of channel IDs that participate in at least one structurally compatible
     * `(target, donor)` candidate pair, so SQLite programme-window queries only inspect channels
     * that actually need schedule-conflict verification.
     */
    internal fun candidateChannelIdsForScheduleCheck(candidates: List<Candidate>): Set<Long> {
        if (candidates.isEmpty()) return emptySet()
        val profiles = candidates.map(::profileOf)
        val donors = profiles.filter {
            !it.candidate.hidden &&
                it.candidate.streamUrl.isNotBlank() &&
                (it.candidate.archiveDays ?: 0) > 0
        }
        if (donors.isEmpty()) return emptySet()

        val byBaseKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byTvgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        val byEpgKey = HashMap<String, MutableList<ChannelProfile>>(donors.size)
        for (d in donors) {
            if (d.baseKey.length >= 2) byBaseKey.getOrPut(d.baseKey) { ArrayList(2) }.add(d)
            d.tvgKey?.let { byTvgKey.getOrPut(it) { ArrayList(2) }.add(d) }
            d.epgKey?.let { byEpgKey.getOrPut(it) { ArrayList(2) }.add(d) }
        }

        val needed = HashSet<Long>()
        for (target in profiles) {
            if (target.candidate.hidden || (target.candidate.archiveDays ?: 0) > 0) continue
            val pool = LinkedHashSet<ChannelProfile>(4)
            if (target.baseKey.length >= 2) byBaseKey[target.baseKey]?.let(pool::addAll)
            target.tvgKey?.let { byTvgKey[it]?.let(pool::addAll) }
            target.epgKey?.let { byEpgKey[it]?.let(pool::addAll) }
            for (donor in pool) {
                if (matchConfidence(target, donor) != null) {
                    needed.add(target.candidate.id)
                    needed.add(donor.candidate.id)
                }
            }
        }
        return needed
    }

    private fun isBetterDonor(
        candidate: ChannelProfile,
        candidateConfidence: Int,
        currentBest: ChannelProfile,
        currentBestConfidence: Int,
    ): Boolean {
        // 1. Strongly prioritise UK | SKY TV donors whenever both are high-confidence matches.
        if (candidate.isUkSkyTvCategory != currentBest.isUkSkyTvCategory) {
            return candidate.isUkSkyTvCategory
        }
        // 2. Higher matching confidence.
        if (candidateConfidence != currentBestConfidence) {
            return candidateConfidence > currentBestConfidence
        }
        // 3. Longer catch-up archive window.
        val cDays = candidate.candidate.archiveDays ?: 0
        val bDays = currentBest.candidate.archiveDays ?: 0
        if (cDays != bDays) return cDays > bDays
        // 4. Higher stream quality score (FHD > HD > SD).
        if (candidate.qualityScore != currentBest.qualityScore) {
            return candidate.qualityScore > currentBest.qualityScore
        }
        // 5. Deterministic tie-break by lowest channel id.
        return candidate.candidate.id < currentBest.candidate.id
    }
}

/**
 * Coordinates computing, caching, and invalidating automatic catch-up donor links per playlist.
 *
 * Workload safeguards for low-powered Fire TV devices:
 * - Runs off the main thread and serialises heavy linking across providers via [workMutex] so
 *   playlist sync, EPG refresh, and manual toggles never pile up concurrently.
 * - Bails out immediately (zero EPG/programme queries) when a playlist has no eligible catch-up
 *   donors or no non-catch-up targets.
 * - Skips redundant recomputation when the structural channel + EPG-link fingerprint is unchanged.
 * - Queries `programmeDao().window(...)` ONLY for channels that actually participate in a
 *   candidate `(target, donor)` match rather than scanning the entire playlist's EPG history.
 */
class CatchUpLinker(
    private val db: AppDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val workMutex = Mutex()
    private val checkedProviders = ConcurrentHashMap.newKeySet<Long>()
    private val lastFingerprints = ConcurrentHashMap<Long, Long>()

    /** Recomputes and caches catch-up donor links for [providerId]. */
    suspend fun relink(providerId: Long, force: Boolean = false): Int = withContext(Dispatchers.Default) {
        workMutex.withLock {
            val channels = db.channelDao().byProvider(providerId)
            val hasEligibleDonor = channels.any { !it.hidden && (it.archiveDays ?: 0) > 0 && it.streamUrl.isNotBlank() }
            val hasEligibleTarget = channels.any { !it.hidden && (it.archiveDays ?: 0) <= 0 }
            if (!hasEligibleDonor || !hasEligibleTarget) {
                if (db.catchUpLinkDao().countForProvider(providerId) > 0) {
                    db.catchUpLinkDao().replaceForProvider(providerId, emptyList())
                }
                lastFingerprints[providerId] = 0L
                checkedProviders.add(providerId)
                return@withLock 0
            }

            val categoriesById = db.categoryDao().all(providerId, Kind.LIVE).associateBy { it.id }
            val linksByChannel = channels.map { it.id }.chunked(SQL_CHUNK)
                .flatMap { db.epgDao().linksFor(it) }
                .filter { !it.isNoGuide }
                .associateBy { it.channelId }

            val fingerprint = computeInputFingerprint(channels, linksByChannel)
            if (!force && lastFingerprints[providerId] == fingerprint) {
                checkedProviders.add(providerId)
                return@withLock db.catchUpLinkDao().countForProvider(providerId)
            }

            // Pass 1: build structural candidates without programme titles and identify only the channels
            // that actually have a structurally compatible donor/target match.
            val baseCandidates = channels.map { ch ->
                val cat = ch.categoryId?.let(categoriesById::get)
                val epgLink = linksByChannel[ch.id]
                CatchUpMatcher.Candidate(
                    id = ch.id,
                    providerId = ch.providerId,
                    name = ch.name,
                    tvgId = ch.tvgId,
                    categoryName = cat?.name,
                    categoryCountry = cat?.country,
                    archiveDays = ch.archiveDays,
                    streamUrl = ch.streamUrl,
                    hidden = ch.hidden,
                    epgXmltvId = epgLink?.xmltvId,
                )
            }

            val scheduleCheckIds = CatchUpMatcher.candidateChannelIdsForScheduleCheck(baseCandidates)

            // Pass 2: fetch a compact current/recent programme sample (last 6h to +2h) ONLY for candidate-matched channels.
            val titlesByEpgKey = HashMap<String, MutableSet<String>>()
            if (scheduleCheckIds.isNotEmpty()) {
                val epgKeys = scheduleCheckIds.mapNotNull { chId ->
                    linksByChannel[chId]?.let { com.matflixtv.app.data.db.ProgrammeEntity.key(it.sourceId, it.xmltvId) }
                }.distinct()
                if (epgKeys.isNotEmpty()) {
                    val currentMs = now()
                    val sampleStart = currentMs - 6 * 3_600_000L
                    val sampleEnd = currentMs + 2 * 3_600_000L
                    for (chunk in epgKeys.chunked(SQL_CHUNK)) {
                        for (p in db.programmeDao().window(chunk, sampleStart, sampleEnd)) {
                            val normTitle = p.title.trim().lowercase(Locale.ROOT)
                            if (normTitle.length >= 3) {
                                titlesByEpgKey.getOrPut(p.epgChannelKey) { HashSet(4) }.add(normTitle)
                            }
                        }
                    }
                }
            }

            val candidates = if (titlesByEpgKey.isEmpty()) {
                baseCandidates
            } else {
                baseCandidates.map { cand ->
                    val epgLink = linksByChannel[cand.id]
                    val epgKey = epgLink?.let { com.matflixtv.app.data.db.ProgrammeEntity.key(it.sourceId, it.xmltvId) }
                    val titles = epgKey?.let(titlesByEpgKey::get)
                    if (titles.isNullOrEmpty()) cand else cand.copy(recentProgrammeTitles = titles)
                }
            }

            val decisions = CatchUpMatcher.computeLinks(candidates)
            val stamp = now()
            val entities = decisions.map {
                CatchUpLinkEntity(
                    channelId = it.channelId,
                    providerId = providerId,
                    donorChannelId = it.donorChannelId,
                    donorArchiveDays = it.donorArchiveDays,
                    confidence = it.confidence,
                    updatedAt = stamp,
                )
            }
            db.catchUpLinkDao().replaceForProvider(providerId, entities)
            lastFingerprints[providerId] = fingerprint
            checkedProviders.add(providerId)
            runCatching { Log.i("CatchUpLinker", "Linked ${entities.size} catch-up sources for provider=$providerId") }
            entities.size
        }
    }

    /**
     * Ensures an existing installation has computed catch-up links at least once for [providerId]
     * without repeating work on every launch once populated.
     */
    suspend fun ensureLinked(providerId: Long) {
        if (providerId in checkedProviders) return
        val existingCount = withContext(Dispatchers.IO) { db.catchUpLinkDao().countForProvider(providerId) }
        if (existingCount > 0) {
            checkedProviders.add(providerId)
            return
        }
        relink(providerId)
    }

    /** Resolves a validated catch-up donor channel for [ch], prioritising native catch-up first. */
    suspend fun resolveDonor(ch: ChannelEntity, autoLinkEnabled: Boolean): ChannelEntity? {
        if ((ch.archiveDays ?: 0) > 0) return ch
        if (!autoLinkEnabled) return null
        val donorId = withContext(Dispatchers.IO) { db.catchUpLinkDao().donorIdFor(ch.id) } ?: return null
        val donor = withContext(Dispatchers.IO) { db.channelDao().get(donorId) }
        val valid = donor != null &&
            donor.providerId == ch.providerId &&
            !donor.hidden &&
            (donor.archiveDays ?: 0) > 0 &&
            donor.streamUrl.isNotBlank()
        if (!valid) {
            // Donor disappeared or lost catch-up: invalidate stale link immediately.
            withContext(Dispatchers.IO) { db.catchUpLinkDao().deleteForChannel(ch.id) }
            lastFingerprints.remove(ch.providerId)
            return null
        }
        return donor
    }

    private fun computeInputFingerprint(
        channels: List<ChannelEntity>,
        linksByChannel: Map<Long, com.matflixtv.app.data.db.EpgLinkEntity>,
    ): Long {
        var h = 1125899906842597L
        for (ch in channels) {
            h = h * 31L + ch.id
            h = h * 31L + ch.name.hashCode()
            h = h * 31L + (ch.archiveDays ?: -1)
            h = h * 31L + if (ch.hidden) 1 else 0
            h = h * 31L + (ch.categoryId ?: -1L)
            h = h * 31L + (ch.tvgId?.hashCode() ?: 0)
            val link = linksByChannel[ch.id]
            if (link != null) {
                h = h * 31L + link.sourceId
                h = h * 31L + link.xmltvId.hashCode()
            }
        }
        return h
    }
}
