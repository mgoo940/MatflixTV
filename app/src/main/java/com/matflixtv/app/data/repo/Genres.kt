package com.matflixtv.app.data.repo

import com.matflixtv.app.R

private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

/** #124: kinds of channel, found from words in the playlist's category names (any language the words cover). */
enum class Genre(@get:androidx.annotation.StringRes val titleRes: Int, private vararg val words: String) {
    ENTERTAINMENT(R.string.live_genre_entertainment, "ENTERTAIN", "GENERAL", "VARIETY", "REALITY", "COMEDY", "24/7"),
    MOVIES(R.string.live_genre_movies, "MOVIE", "CINEMA", "FILM", "KINO", "PELICUL"),
    SPORTS(R.string.live_genre_sports, "SPORT", "FOOTBALL", "SOCCER", "NFL", "NBA", "NHL", "MLB", "UFC", "PPV", "F1", "CRICKET", "RUGBY", "GOLF", "TENNIS", "BOXING", "WWE", "DAZN", "FUTBOL"),
    NEWS(R.string.live_genre_news, "NEWS", "NOTICIAS", "NACHRICHTEN", "ACTUALIT"),
    DOCUMENTARIES(R.string.live_genre_documentaries, "DOCU", "DOKU", "DOCS", "NATURE", "HISTORY", "SCIENCE"),
    KIDS(R.string.live_genre_kids, "KID", "CHILD", "CARTOON", "JUNIOR", "KINDER", "ENFANT", "INFANTIL"),
    MUSIC(R.string.live_genre_music, "MUSIC", "MUSIK", "MUSIQUE"),
    RELIGION(R.string.live_genre_religion, "RELIGIO", "FAITH", "CHRISTIAN", "ISLAM", "GOSPEL", "CHURCH"),
    SHOPPING(R.string.live_genre_shopping, "SHOP");

    /** A word of [name] starts with one of this genre's words ("UK| SPORTS HD", "Kids & Family"); 24/7 anywhere. */
    fun matches(name: String): Boolean = name.uppercase().let { matches(it, it.split(NOT_WORD)) }

    internal fun matches(up: String, tokens: List<String>): Boolean {
        return words.any { w -> if ('/' in w) w in up else tokens.any { it.startsWith(w) && (w.length > 3 || it.length <= w.length + 1) } }
    }
}

/** The genres found in [items]' playlist categories, after Catch-up (or first), each holding every matching category's channels. */
fun withGenres(items: List<RailItem>): List<RailItem> {
    val cats = items.mapNotNull { i -> (i.entry as? RailEntry.Provider)?.let { it to i.count } }
    val genres = Genre.entries.mapNotNull { g ->
        val hit = cats.filter { (e, _) -> g.matches(e.category.name) }
        if (hit.isEmpty()) null else RailItem(RailEntry.Genres(g, hit.map { it.first.category.id }), hit.sumOf { it.second })
    }
    return withAutoGenres(items, genres)
}

// The narrow kinds first: "Kids Movies" is for kids, "Sports News" is sport, and general entertainment is what's left.
private val NARROW_FIRST = listOf(Genre.KIDS, Genre.SPORTS, Genre.NEWS, Genre.DOCUMENTARIES, Genre.MUSIC, Genre.RELIGION, Genre.SHOPPING, Genre.MOVIES, Genre.ENTERTAINMENT)

/** The one genre a channel's or category's [name] tells, or null. */
fun genreOf(name: String): Genre? = name.uppercase().let { up -> val tokens = up.split(NOT_WORD); NARROW_FIRST.firstOrNull { it.matches(up, tokens) } }

private val SHOWS = Regex("\\b(SERIES|SERIE|SERIEN|DRAMA|SOAP|SITCOM|SHOW|TALK|QUIZ|TELENOVELA)", RegexOption.IGNORE_CASE)

/** A programme's genre from its guide categories ("Sports event", "Movie / Drama", "Series"). */
fun programmeGenre(categories: List<String>): Genre? = categories.joinToString(" / ").let { all -> genreOf(all) ?: Genre.ENTERTAINMENT.takeIf { SHOWS.containsMatchIn(all) } }

/** A channel's genre from its programmes ([counts] by Genre): the one most of them have, else a general channel. Too few = unknown. */
fun mainGenre(counts: IntArray): Genre? {
    val all = counts.sum()
    if (all < 5) return null
    val top = counts.indices.maxBy { counts[it] }
    return if (counts[top] * 10 >= all * 6) Genre.entries[top] else Genre.ENTERTAINMENT
}

/** A channel for the automatic guide: [guideGenre] from its guide's programmes, [category] and [country] from its playlist category. */
data class AutoRow(val id: Long, val name: String, val category: String?, val country: String?, val guideGenre: String?)

/**
 * The automatic guide: every channel under the genre its own name tells, else what its guide mostly shows, else its playlist
 * category's. A channel none of them tells stays out (its own category still has it). [country] "" = all, the TV's own first.
 */
fun autoGenres(rows: List<AutoRow>, country: String, home: String?): List<RailItem> {
    val byCategory = HashMap<String, Genre?>()
    val found = HashMap<Genre, MutableList<Pair<Long, String?>>>()
    for (r in rows) {
        val from = r.country ?: com.matflixtv.app.data.catalogue.detectCountry(r.name)
        if (country.isNotEmpty() && from != country) continue
        val guide = r.guideGenre?.let { g -> Genre.entries.find { it.name == g } }
        val genre = genreOf(r.name) ?: guide?.takeIf { it != Genre.ENTERTAINMENT } ?: r.category?.let { c -> byCategory.getOrPut(c) { genreOf(c) } } ?: guide ?: continue
        found.getOrPut(genre) { ArrayList() } += r.id to from
    }
    return Genre.entries.mapNotNull { g -> found[g]?.let { l -> l.sortedBy { it.second != home }.map { it.first } }?.let { RailItem(RailEntry.Genres(g, emptyList(), it), it.size) } }
}

/** [genres] after Catch-up (or first), above the playlist's own categories. */
fun withAutoGenres(items: List<RailItem>, genres: List<RailItem>): List<RailItem> {
    val at = items.indexOfLast { it.entry == RailEntry.CatchUp || it.entry == RailEntry.Recent || it.entry == RailEntry.Favourites } + 1
    return items.take(at) + genres + items.drop(at)
}
