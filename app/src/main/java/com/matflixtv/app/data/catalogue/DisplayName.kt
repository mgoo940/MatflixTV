package com.matflixtv.app.data.catalogue

import com.matflixtv.app.data.db.CategoryEntity
import com.matflixtv.app.data.db.ChannelEntity

/** Channel display name (spec §2.3): computed when shown, never stored. */

private const val SEP = " \t|:-_"

/**
 * Comma-separated user list. "X" removes X at either end; "X=Y" replaces X there with Y ("3840P=4K", "RAW=" removes).
 * Entries made only of separators would strip nothing meaningful, so they're dropped.
 */
fun parseStripList(s: String): List<String> = s.split(',').map { it.trim() }.filter { e -> e.substringBefore('=').any { it !in SEP } }

/** Small letters ("ᴿᴬᵂ", "³⁸⁴⁰ᴾ") as plain ones, one char for one char, so matches on it cut the original at the same place. */
private fun fold(s: String): String = if (s.all { it < '\u00A0' }) s else String(CharArray(s.length) { i ->
    java.text.Normalizer.normalize(s[i].toString(), java.text.Normalizer.Form.NFKC).singleOrNull() ?: s[i]
})

/** Remove special characters: rides in the channel clean-up list as this marker (no one can type \u0001). */
const val STRIP_SYMBOLS = "\u0001symbols"

/** #216 Capitalise names: rides in the clean-up list as this marker too. */
const val STRIP_CAPS = "\u0001caps"

/** A playlist's channel clean-up list, plus the Remove special characters marker when [symbols] and Capitalise names when [caps]. */
fun channelStrip(nameStrip: String?, symbols: Boolean, caps: Boolean = false): List<String> =
    parseStripList(nameStrip.orEmpty()).let { if (symbols) it + STRIP_SYMBOLS else it }.let { if (caps) it + STRIP_CAPS else it }

// Words left in capitals: channel and network initials that read as words, and sizes.
private val KEEP_CAPS = setOf("ITV", "STV", "UTV", "HBO", "ESPN", "AMC", "ABC", "MTV", "RTE", "RTÉ", "UHD", "FHD", "USA", "VIP", "NFL", "NBA", "NHL",
    "MLB", "UFC", "WWE", "EPL", "PPV", "DAZN", "TVE", "RAI", "ORF", "ARD", "ZDF", "RTL", "SBS", "AXN", "CNBC", "HGTV", "TLC", "QVC", "CBC", "CTV",
    "PBS", "EWTN", "BEIN", "TUDN", "NOS", "RAW", "UEFA", "FIFA", "AFC", "NCAA", "ATP", "WTA", "TNT", "TV", "HD", "SD", "UK", "US", "EU")
private val SMALL = setOf("OF", "IN", "ON", "AT", "TO", "BY", "MY", "GO", "IS", "IT", "AN", "OR")

private val SIZE = Regex("\\p{L}*\\d[\\p{L}\\d]*")

/** #216: "SKY MOVIES ACTION" → "Sky Movies Action". Only a name with no small letters, sizes (1080p, 50fps, x265) aside; initials (BBC, ITV, HD) stay. */
fun capitalise(name: String): String = if (SIZE.replace(name, "").any { it.isLowerCase() }) name else Regex("\\p{L}+").replace(name) { m ->
    val w = m.value
    val initials = w.length <= 2 && w !in SMALL || w in KEEP_CAPS || w.none { it in "AEIOUYÁÉÍÓÚÀÈÌÒÙÄËÏÖÜ" }
    if (initials) w else w.first() + w.substring(1).lowercase()
}

// Superscript and small letters (ᴿᴬᵂ, ⁴ᴷ, ᵛᶦᵖ), circled and boxed letters (ⓋⒾⓅ, 🅷🅳), symbols and emoji (◉, ★); a "/" between two runs goes too.
private const val SYM = """[\u00B2\u00B3\u00B9\u02B0-\u02FF\u1D00-\u1DBF\u2070-\u209F\u2460-\u24FF\x{1F100}-\x{1F1FF}\p{So}]"""
private val SYMBOLS = Regex("$SYM+(?:/$SYM+)*")

fun removeSymbols(name: String): String = SYMBOLS.replace(name, " ").replace(Regex(" {2,}"), " ").trim { it in SEP }

fun displayName(name: String, customName: String?, strip: List<String>): String {
    if (!customName.isNullOrBlank()) return customName
    val (renames, removes) = strip.filter { it != STRIP_SYMBOLS && it != STRIP_CAPS }.partition { '=' in it }
    var s = (if (STRIP_SYMBOLS in strip) removeSymbols(name) else name).trim()
    var f = fold(s)
    fun startsWithWord(e: String) = f.length > e.length && f.startsWith(e, ignoreCase = true) && boundary(e.last(), f[e.length])
    fun endsWithWord(e: String) = f.length > e.length && f.endsWith(e, ignoreCase = true) && boundary(e.first(), f[f.length - e.length - 1])
    var changed = true
    while (changed) { // repeat so "4K: … HD" loses both ends
        changed = false
        for (e in removes) {
            if (startsWithWord(e)) { s = s.substring(e.length).trimStart { it in SEP }; f = fold(s); changed = true }
            if (endsWithWord(e)) { s = s.dropLast(e.length).trimEnd { it in SEP }; f = fold(s); changed = true }
        }
    }
    for (r in renames) { // once each: "HD=HD" mustn't loop
        val find = r.substringBefore('=').trim(); val to = r.substringAfter('=').trim()
        if (find.isEmpty()) continue
        if (startsWithWord(find)) { s = to + s.substring(find.length); if (to.isEmpty()) s = s.trimStart { it in SEP }; f = fold(s) }
        if (endsWithWord(find)) { s = s.dropLast(find.length) + to; if (to.isEmpty()) s = s.trimEnd { it in SEP }; f = fold(s) }
    }
    return s.ifBlank { name }.let { if (STRIP_CAPS in strip) capitalise(it) else it }
}

/** Whole words only: "UK" mustn't eat the start of "UKTV". */
private fun boundary(entryEdge: Char, neighbour: Char) = !entryEdge.isLetterOrDigit() || !neighbour.isLetterOrDigit()

fun ChannelEntity.displayName(strip: List<String>) =
    displayName(if (mergeHead) com.matflixtv.app.data.repo.baseName(name) else name, customName, strip)

/** Provider divider rows such as "#### SKY CINEMA HD/4K ####" (two to five hashes in practice): any name starting with #. */
fun isHeaderChannel(name: String): Boolean = name.trimStart().startsWith('#')

/** A category's name as shown: the user's own, else the provider's through the channel clean-up rules; never empty. Country detection and search use the raw name. */
fun categoryName(c: CategoryEntity, strip: List<String>): String = displayName(c.name, c.customName, strip).ifEmpty { "Uncategorised" }

/** A display copy with the cleaned name (never written back: category writes re-read their rows). */
fun CategoryEntity.cleaned(strip: List<String>): CategoryEntity =
    if (strip.isEmpty() && customName.isNullOrBlank()) this else copy(name = categoryName(this, strip))
