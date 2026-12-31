package com.matflixtv.app.data.addons

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Add-ons › TMDB: a movie's or series' own TMDB score, looked up with the user's own key. */
@Entity(tableName = "tmdb_score")
data class TmdbScoreEntity(
    /** "MOVIE|title|year" (year may be empty). */
    @PrimaryKey val key: String,
    /** null = TMDB has no match or too few votes. */
    val score: Double?,
    val tmdbId: Long?,
    val fetchedAt: Long,
)

@Dao
interface TmdbDao {
    @Query("SELECT * FROM tmdb_score WHERE `key` = :key") suspend fun get(key: String): TmdbScoreEntity?
    @Query("SELECT * FROM tmdb_score WHERE tmdbId IN (:tmdbIds)") suspend fun byTmdbIds(tmdbIds: List<Long>): List<TmdbScoreEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(row: TmdbScoreEntity)
}

/** Automatic library: a title's TMDB genres and popularity, by the same key as [TmdbScoreEntity]. Kept for good. */
@Entity(tableName = "tmdb_title")
data class TmdbTitleEntity(
    @PrimaryKey val key: String,
    /** Comma-separated TMDB genre ids; "" = looked up, none (or no match). */
    val genres: String,
    val popularity: Double,
    val fetchedAt: Long,
)

@Dao
interface TmdbTitleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(rows: List<TmdbTitleEntity>)
    @Query("SELECT * FROM tmdb_title") suspend fun all(): List<TmdbTitleEntity>
    @Query("SELECT `key` FROM tmdb_title") suspend fun keys(): List<String>
}

data class TmdbTitle(val key: String, val genres: List<Int>, val popularity: Double) {
    fun entity(now: Long) = TmdbTitleEntity(key, genres.joinToString(","), popularity, now)
}

private val YEAR_IN_NAME = Regex("[(\\[]((?:19|20)\\d{2})[)\\]]")
private val LEADING_ARTICLE = Regex("^(?:the|a|an)\\s+")

/** "MOVIE|title|year" for a playlist [name] (its tags and year cleaned off; the year in the name first, else [year]); null = no title. */
fun tmdbKey(series: Boolean, name: String, year: Int?): String? {
    val title = com.matflixtv.app.data.source.subtitleQuery(name).ifBlank { return null }
    val y = YEAR_IN_NAME.find(name)?.groupValues?.get(1)?.toInt() ?: year
    return "${if (series) "SERIES" else "MOVIE"}|${title.lowercase()}|${y ?: ""}"
}

/** What the key check or a lookup says about the key, for the settings status row. */
enum class TmdbStatus { OK, REFUSED, BUSY, OFFLINE }

/** TMDB said no (401 bad key, 429 too many asks): not cached, so the next page open asks again. */
class TmdbRefused(val status: TmdbStatus) : Exception(status.name)

data class TmdbMatch(val score: Double?, val id: Long?, val genres: List<Int> = emptyList(), val popularity: Double = 0.0)

/** Conservative TMDB match carrying the TMDB id and optional landscape backdrop URL. */
data class TmdbArtworkMatch(val tmdbId: Long, val backdropUrl: String?)

/** Single TMDB video entry from `/3/{movie|tv}/{id}/videos`. */
data class TmdbVideo(
    val key: String,
    val site: String,
    val type: String,
    val official: Boolean,
    val language: String?,
    val name: String,
    val size: Int,
)

enum class CreditRole { CAST, DIRECTOR, PRODUCER }

data class TmdbPerson(
    val id: Long,
    val name: String,
    val role: CreditRole,
    val subtitle: String? = null,
    val profileUrl: String? = null,
)

data class TmdbCredits(
    val people: List<TmdbPerson>,
)

data class TmdbCreditTitle(
    val tmdbId: Long,
    val series: Boolean,
    val title: String,
    val year: Int?,
    val popularity: Double,
    val originalTitle: String? = null,
)

data class TmdbPersonCredits(
    val starring: List<TmdbCreditTitle>,
    val directedProduced: List<TmdbCreditTitle>,
)

data class TmdbRecommendation(
    val tmdbId: Long,
    val series: Boolean,
    val title: String,
    val year: Int?,
    val popularity: Double,
    val originalTitle: String? = null,
)

class TmdbClient(private val http: OkHttpClient, private val base: HttpUrl = "https://api.themoviedb.org/".toHttpUrl()) {
    private val json = Json { ignoreUnknownKeys = true }
    private val tmdbHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(minOf(http.connectTimeoutMillis.takeIf { it > 0 } ?: 10_000, 10_000).toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(minOf(http.readTimeoutMillis.takeIf { it > 0 } ?: 12_000, 12_000).toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        .callTimeout(
            minOf(http.callTimeoutMillis.takeIf { it > 0 } ?: 15_000, 15_000).toLong(),
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        .build()

    /** The first result's score (one decimal) when it has at least [MIN_VOTES] votes; throws [TmdbRefused] or an IO error. */
    suspend fun search(key: String, series: Boolean, title: String, year: Int?): TmdbMatch {
        val url = base.newBuilder().addPathSegments(if (series) "3/search/tv" else "3/search/movie")
            .addQueryParameter("query", title)
            .apply { if (year != null) addQueryParameter(if (series) "first_air_date_year" else "year", "$year") }.build()
        val first = json.parseToJsonElement(get(key, url)).jsonObject["results"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: return TmdbMatch(null, null)
        val votes = first["vote_count"]?.jsonPrimitive?.longOrNull ?: 0
        val avg = first["vote_average"]?.jsonPrimitive?.doubleOrNull
        return TmdbMatch(avg?.takeIf { votes >= MIN_VOTES }?.let { Math.round(it * 10) / 10.0 }, first["id"]?.jsonPrimitive?.longOrNull,
            genreIds(first), first["popularity"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
    }

    /**
     * Conservative TMDB search for landscape artwork ([backdrop_path] at w780) and TMDB id (for episode still lookup).
     * Rejects ambiguous or low-confidence matches rather than returning unrelated artwork.
     */
    suspend fun searchBackdrop(key: String, series: Boolean, title: String, year: Int?): TmdbArtworkMatch? {
        val clean = title.trim()
        if (clean.isEmpty()) return null
        val targetNorm = TitleMatcher.normalizeTitle(clean)
        if (targetNorm.isEmpty()) return null
        val url = base.newBuilder().addPathSegments(if (series) "3/search/tv" else "3/search/movie")
            .addQueryParameter("query", clean)
            .apply { if (year != null) addQueryParameter(if (series) "first_air_date_year" else "year", "$year") }
            .build()
        val results = json.parseToJsonElement(get(key, url)).jsonObject["results"]?.jsonArray.orEmpty()
            .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        if (results.isEmpty()) return null

        val nameKey = if (series) "name" else "title"
        val origNameKey = if (series) "original_name" else "original_title"
        val dateKey = if (series) "first_air_date" else "release_date"

        data class Candidate(val id: Long, val primaryNorm: String, val origNorm: String, val year: Int?, val backdropPath: String?)

        val candidates = results.mapNotNull { o ->
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val primary = o[nameKey]?.jsonPrimitive?.contentOrNull.orEmpty()
            val orig = o[origNameKey]?.jsonPrimitive?.contentOrNull.orEmpty()
            val y = o[dateKey]?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull()
            val backdrop = o["backdrop_path"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("/") }
            Candidate(id, TitleMatcher.normalizeTitle(primary), TitleMatcher.normalizeTitle(orig), y, backdrop)
        }
        if (candidates.isEmpty()) return null

        val exact = candidates.filter { it.primaryNorm == targetNorm || (it.origNorm.isNotEmpty() && it.origNorm == targetNorm) }
        val stripArticle = { s: String -> s.replaceFirst(LEADING_ARTICLE, "").trim() }
        val targetNoArticle = stripArticle(targetNorm)
        val article = if (exact.isEmpty() && targetNoArticle.isNotEmpty()) {
            candidates.filter {
                stripArticle(it.primaryNorm) == targetNoArticle ||
                    (it.origNorm.isNotEmpty() && stripArticle(it.origNorm) == targetNoArticle)
            }
        } else {
            emptyList()
        }

        val picked: Candidate? = if (year != null) {
            exact.filter { it.year == year }.singleOrNull()
                ?: exact.filter { it.year != null && kotlin.math.abs(it.year - year) == 1 }.singleOrNull()
                ?: article.filter { it.year == year }.singleOrNull()
                ?: article.filter { it.year != null && kotlin.math.abs(it.year - year) == 1 }.singleOrNull()
        } else {
            exact.singleOrNull()
                ?: exact.filter { it.primaryNorm == targetNorm }.singleOrNull()
                ?: article.singleOrNull()
        }
        if (picked == null) return null
        val backdropUrl = picked.backdropPath?.let { "$IMAGE_BASE_W780$it" }
        return TmdbArtworkMatch(tmdbId = picked.id, backdropUrl = backdropUrl)
    }

    /** Landscape episode still URL (`w500`) for a specific TV episode on TMDB, or null if absent. */
    suspend fun episodeStill(key: String, tvId: Long, season: Int, episode: Int): String? {
        if (tvId <= 0L || season <= 0 || episode <= 0) return null
        val url = base.newBuilder()
            .addPathSegments("3/tv/$tvId/season/$season/episode/$episode")
            .build()
        val obj = json.parseToJsonElement(get(key, url)).jsonObject
        val stillPath = obj["still_path"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("/") } ?: return null
        return "$IMAGE_BASE_W500$stillPath"
    }

    /** Looks up a poster URL (`w342`) directly by IMDb identifier using TMDB `/3/find/{imdb_id}`. */
    suspend fun posterByImdbId(key: String, series: Boolean, imdbId: String): String? {
        val cleanId = TitleMatcher.extractImdbId(imdbId) ?: return null
        val url = base.newBuilder()
            .addPathSegments("3/find/$cleanId")
            .addQueryParameter("external_source", "imdb_id")
            .build()
        val root = json.parseToJsonElement(get(key, url)).jsonObject
        val results = root[if (series) "tv_results" else "movie_results"]?.jsonArray.orEmpty()
            .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        val posterPath = results.firstNotNullOfOrNull { o ->
            o["poster_path"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("/") }
        } ?: return null
        return "$IMAGE_BASE_W342$posterPath"
    }

    /** Resolves a TMDB numeric ID directly from an IMDb ID using `/3/find/{imdb_id}`. */
    suspend fun findTmdbIdByImdb(key: String, series: Boolean, imdbId: String): Long? {
        val cleanId = TitleMatcher.extractImdbId(imdbId) ?: return null
        val url = base.newBuilder()
            .addPathSegments("3/find/$cleanId")
            .addQueryParameter("external_source", "imdb_id")
            .build()
        val root = json.parseToJsonElement(get(key, url)).jsonObject
        val results = root[if (series) "tv_results" else "movie_results"]?.jsonArray.orEmpty()
            .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        return results.firstNotNullOfOrNull { it["id"]?.jsonPrimitive?.longOrNull }
    }

    /** Conservatively resolves a TMDB numeric ID by exact/article-stripped title and year. */
    suspend fun searchTmdbId(key: String, series: Boolean, title: String, year: Int?): Long? =
        searchBackdrop(key, series, title, year)?.tmdbId

    /** Fetches trailer/video metadata from `/3/{movie|tv}/{id}/videos` with preferred-language and English inclusion. */
    suspend fun videos(key: String, series: Boolean, tmdbId: Long, preferredLanguage: String? = null): List<TmdbVideo> {
        if (tmdbId <= 0L) return emptyList()
        val lang = preferredLanguage?.trim()?.lowercase()?.take(2)?.takeIf { it.length == 2 }
        val includeLangs = listOfNotNull(lang, "en", "null").distinct().joinToString(",")
        val url = base.newBuilder()
            .addPathSegments(if (series) "3/tv/$tmdbId/videos" else "3/movie/$tmdbId/videos")
            .apply {
                if (lang != null) addQueryParameter("language", lang)
                addQueryParameter("include_video_language", includeLangs)
            }
            .build()
        val results = json.parseToJsonElement(get(key, url)).jsonObject["results"]?.jsonArray.orEmpty()
            .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        return results.mapNotNull { o ->
            val vKey = o["key"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val site = o["site"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val type = o["type"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val official = o["official"]?.jsonPrimitive?.booleanOrNull ?: false
            val isoLang = o["iso_639_1"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            val name = o["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val size = o["size"]?.jsonPrimitive?.intOrNull ?: 0
            TmdbVideo(
                key = vKey,
                site = site,
                type = type,
                official = official,
                language = isoLang,
                name = name,
                size = size,
            )
        }
    }

    /**
     * Conservative TMDB poster search (`w342`) using exact/article-stripped title and year matching.
     * Rejects ambiguous matches rather than returning unrelated poster artwork.
     */
    suspend fun searchPoster(key: String, series: Boolean, title: String, year: Int?): String? {
        val clean = title.trim()
        if (clean.isEmpty()) return null
        val targetNorm = TitleMatcher.normalizeTitle(clean)
        if (targetNorm.isEmpty()) return null
        val url = base.newBuilder().addPathSegments(if (series) "3/search/tv" else "3/search/movie")
            .addQueryParameter("query", clean)
            .apply { if (year != null) addQueryParameter(if (series) "first_air_date_year" else "year", "$year") }
            .build()
        val results = json.parseToJsonElement(get(key, url)).jsonObject["results"]?.jsonArray.orEmpty()
            .mapNotNull { it as? kotlinx.serialization.json.JsonObject }
        if (results.isEmpty()) return null

        val nameKey = if (series) "name" else "title"
        val origNameKey = if (series) "original_name" else "original_title"
        val dateKey = if (series) "first_air_date" else "release_date"

        data class PosterCandidate(val primaryNorm: String, val origNorm: String, val year: Int?, val posterPath: String?)

        val candidates = results.mapNotNull { o ->
            val primary = o[nameKey]?.jsonPrimitive?.contentOrNull.orEmpty()
            val orig = o[origNameKey]?.jsonPrimitive?.contentOrNull.orEmpty()
            val y = o[dateKey]?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull()
            val poster = o["poster_path"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("/") }
            if (primary.isBlank() && orig.isBlank()) return@mapNotNull null
            PosterCandidate(TitleMatcher.normalizeTitle(primary), TitleMatcher.normalizeTitle(orig), y, poster)
        }
        if (candidates.isEmpty()) return null

        val exact = candidates.filter { it.primaryNorm == targetNorm || (it.origNorm.isNotEmpty() && it.origNorm == targetNorm) }
        val stripArticle = { s: String -> s.replaceFirst(LEADING_ARTICLE, "").trim() }
        val targetNoArticle = stripArticle(targetNorm)
        val article = if (exact.isEmpty() && targetNoArticle.isNotEmpty()) {
            candidates.filter {
                stripArticle(it.primaryNorm) == targetNoArticle ||
                    (it.origNorm.isNotEmpty() && stripArticle(it.origNorm) == targetNoArticle)
            }
        } else {
            emptyList()
        }

        val picked = if (year != null) {
            exact.filter { it.year == year }.singleOrNull()
                ?: exact.filter { it.year != null && kotlin.math.abs(it.year - year) == 1 }.singleOrNull()
                ?: article.filter { it.year == year }.singleOrNull()
                ?: article.filter { it.year != null && kotlin.math.abs(it.year - year) == 1 }.singleOrNull()
        } else {
            exact.singleOrNull()
                ?: exact.filter { it.primaryNorm == targetNorm }.singleOrNull()
                ?: article.singleOrNull()
        }
        val posterPath = picked?.posterPath ?: return null
        return "$IMAGE_BASE_W342$posterPath"
    }

    /** Genre id → name in [language] (ISO 639-1). */
    suspend fun genres(key: String, series: Boolean, language: String): Map<Int, String> {
        val url = base.newBuilder().addPathSegments(if (series) "3/genre/tv/list" else "3/genre/movie/list").addQueryParameter("language", language).build()
        return json.parseToJsonElement(get(key, url)).jsonObject["genres"]?.jsonArray.orEmpty().mapNotNull { g ->
            val o = g.jsonObject
            val id = o["id"]?.jsonPrimitive?.longOrNull?.toInt() ?: return@mapNotNull null
            id to (o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null)
        }.toMap()
    }

    /** One page of [genre]'s titles, most popular first. */
    suspend fun discover(key: String, series: Boolean, genre: Int, page: Int): List<TmdbTitle> = titles(series, get(key,
        base.newBuilder().addPathSegments(if (series) "3/discover/tv" else "3/discover/movie").addQueryParameter("with_genres", "$genre")
            .addQueryParameter("sort_by", "popularity.desc").addQueryParameter("page", "$page").build()))

    /** One page of this week's trending titles, in TMDB's order. */
    suspend fun trending(key: String, series: Boolean, page: Int): List<TmdbTitle> = titles(series, get(key,
        base.newBuilder().addPathSegments(if (series) "3/trending/tv/week" else "3/trending/movie/week").addQueryParameter("page", "$page").build()))

    /** The first search result's genres, under the playlist title's own key; null = TMDB has no match. */
    suspend fun lookup(key: String, series: Boolean, name: String, year: Int?): TmdbTitle? {
        val k = tmdbKey(series, name, year) ?: return null
        val title = com.matflixtv.app.data.source.subtitleQuery(name)
        val y = k.substringAfterLast('|').toIntOrNull()
        val url = base.newBuilder().addPathSegments(if (series) "3/search/tv" else "3/search/movie").addQueryParameter("query", title)
            .apply { if (y != null) addQueryParameter(if (series) "first_air_date_year" else "year", "$y") }.build()
        val first = json.parseToJsonElement(get(key, url)).jsonObject["results"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        return TmdbTitle(k, genreIds(first), first["popularity"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
    }

    private fun genreIds(o: kotlinx.serialization.json.JsonObject) =
        o["genre_ids"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.longOrNull?.toInt() }

    private fun titles(series: Boolean, body: String): List<TmdbTitle> =
        json.parseToJsonElement(body).jsonObject["results"]?.jsonArray.orEmpty().mapNotNull { r ->
            val o = r.jsonObject
            val name = o[if (series) "name" else "title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val year = o[if (series) "first_air_date" else "release_date"]?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull()
            val k = tmdbKey(series, name, year) ?: return@mapNotNull null
            TmdbTitle(k, genreIds(o), o["popularity"]?.jsonPrimitive?.doubleOrNull ?: 0.0)
        }

    /** Whether TMDB takes the key (the settings status row). */
    suspend fun check(key: String): TmdbStatus =
        runCatching { get(key, base.newBuilder().addPathSegments("3/configuration").build()); TmdbStatus.OK }
            .getOrElse { (it as? TmdbRefused)?.status ?: TmdbStatus.OFFLINE }

    private suspend fun get(key: String, url: HttpUrl): String = withContext(Dispatchers.IO) {
        val k = key.trim()
        // A v4 read token is a JWT ("eyJ…"); anything else is a v3 key.
        val req = if (k.startsWith("eyJ")) Request.Builder().url(url).header("Authorization", "Bearer $k")
                  else Request.Builder().url(url.newBuilder().addQueryParameter("api_key", k).build())
        tmdbHttp.newCall(req.header("Accept", "application/json").build()).execute().use { r ->
            when {
                r.code == 401 -> throw TmdbRefused(TmdbStatus.REFUSED)
                r.code == 429 -> throw TmdbRefused(TmdbStatus.BUSY)
                // The message only: the URL holds the key.
                !r.isSuccessful -> throw java.io.IOException("TMDB HTTP ${r.code}")
            }
            r.body?.string().orEmpty()
        }
    }

    /** Looks up the IMDb ID (`tt...`) for a TMDB movie or TV series via `/3/{movie|tv}/{id}/external_ids`. */
    suspend fun externalImdbId(key: String, series: Boolean, tmdbId: Long): String? {
        if (tmdbId <= 0L) return null
        val url = base.newBuilder()
            .addPathSegments(if (series) "3/tv/$tmdbId/external_ids" else "3/movie/$tmdbId/external_ids")
            .build()
        val obj = json.parseToJsonElement(get(key, url)).jsonObject
        return IntroDbClient.normalizeImdbId(obj["imdb_id"]?.jsonPrimitive?.contentOrNull)
    }

    /**
     * Fetches directors, producers, and top billed cast for a movie or TV series.
     * For TV shows, prefers `aggregate_credits` and falls back to `credits`.
     */
    suspend fun credits(key: String, series: Boolean, tmdbId: Long): TmdbCredits {
        if (tmdbId <= 0L) return TmdbCredits(emptyList())
        val obj = if (series) {
            runCatching {
                val aggUrl = base.newBuilder().addPathSegments("3/tv/$tmdbId/aggregate_credits").build()
                json.parseToJsonElement(get(key, aggUrl)).jsonObject
            }.getOrElse {
                val url = base.newBuilder().addPathSegments("3/tv/$tmdbId/credits").build()
                json.parseToJsonElement(get(key, url)).jsonObject
            }
        } else {
            val url = base.newBuilder().addPathSegments("3/movie/$tmdbId/credits").build()
            json.parseToJsonElement(get(key, url)).jsonObject
        }

        val seen = HashSet<Long>()
        val directors = ArrayList<TmdbPerson>()
        val producers = ArrayList<TmdbPerson>()
        val cast = ArrayList<TmdbPerson>()

        fun profileUrl(o: kotlinx.serialization.json.JsonObject): String? =
            o["profile_path"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.startsWith("/") }?.let { "$IMAGE_BASE_W185$it" }

        // Crew: Directors / Series Directors first, then Producers / Executive Producers / Showrunners
        for (el in obj["crew"]?.jsonArray.orEmpty()) {
            val o = el as? kotlinx.serialization.json.JsonObject ?: continue
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: continue
            val name = o["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val jobs = buildList {
                o["job"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                for (j in o["jobs"]?.jsonArray.orEmpty()) {
                    (j as? kotlinx.serialization.json.JsonObject)?.get("job")?.jsonPrimitive?.contentOrNull
                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
            val isDirector = jobs.any { it.equals("Director", ignoreCase = true) || it.equals("Series Director", ignoreCase = true) }
            val isProducer = jobs.any {
                it.equals("Producer", ignoreCase = true) ||
                    it.equals("Executive Producer", ignoreCase = true) ||
                    it.equals("Creator", ignoreCase = true) ||
                    it.equals("Showrunner", ignoreCase = true)
            }
            if (isDirector && directors.size < 4 && seen.add(id)) {
                directors += TmdbPerson(id = id, name = name, role = CreditRole.DIRECTOR, subtitle = null, profileUrl = profileUrl(o))
            } else if (isProducer && producers.size < 4 && seen.add(id)) {
                producers += TmdbPerson(id = id, name = name, role = CreditRole.PRODUCER, subtitle = null, profileUrl = profileUrl(o))
            }
        }

        // Cast: top billed actors
        for (el in obj["cast"]?.jsonArray.orEmpty()) {
            if (cast.size >= 16) break
            val o = el as? kotlinx.serialization.json.JsonObject ?: continue
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: continue
            if (!seen.add(id)) continue
            val name = o["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val character = o["character"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: o["roles"]?.jsonArray?.firstOrNull()?.let { r ->
                    (r as? kotlinx.serialization.json.JsonObject)?.get("character")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
            cast += TmdbPerson(id = id, name = name, role = CreditRole.CAST, subtitle = character, profileUrl = profileUrl(o))
        }

        return TmdbCredits(people = directors + producers + cast)
    }

    /** Fetches combined movie + TV credits for a person, split into acting vs directing/producing. */
    suspend fun personCredits(key: String, personId: Long): TmdbPersonCredits {
        if (personId <= 0L) return TmdbPersonCredits(emptyList(), emptyList())
        val url = base.newBuilder().addPathSegments("3/person/$personId/combined_credits").build()
        val root = json.parseToJsonElement(get(key, url)).jsonObject

        fun parseTitle(o: kotlinx.serialization.json.JsonObject): TmdbCreditTitle? {
            val mediaType = o["media_type"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return null
            val isSeries = when (mediaType) {
                "movie" -> false
                "tv" -> true
                else -> return null
            }
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: return null
            val primary = o[if (isSeries) "name" else "title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val original = o[if (isSeries) "original_name" else "original_title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val title = primary ?: original ?: return null
            val distinctOriginal = original?.takeIf { !it.equals(title, ignoreCase = true) }
            val year = o[if (isSeries) "first_air_date" else "release_date"]?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull()
            val pop = o["popularity"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            return TmdbCreditTitle(
                tmdbId = id,
                series = isSeries,
                title = title,
                year = year,
                popularity = pop,
                originalTitle = distinctOriginal,
            )
        }

        val starringSeen = HashSet<Pair<Boolean, Long>>()
        val starring = root["cast"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            val t = parseTitle(o) ?: return@mapNotNull null
            if (!starringSeen.add(t.series to t.tmdbId)) null else t
        }.sortedByDescending { it.popularity }

        val crewSeen = HashSet<Pair<Boolean, Long>>()
        val directedProduced = root["crew"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            val job = o["job"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val keep = job.equals("Director", ignoreCase = true) ||
                job.equals("Series Director", ignoreCase = true) ||
                job.equals("Co-Director", ignoreCase = true) ||
                job.equals("Producer", ignoreCase = true) ||
                job.equals("Executive Producer", ignoreCase = true) ||
                job.equals("Co-Producer", ignoreCase = true) ||
                job.equals("Creator", ignoreCase = true) ||
                job.equals("Showrunner", ignoreCase = true)
            if (!keep) return@mapNotNull null
            val t = parseTitle(o) ?: return@mapNotNull null
            if (!crewSeen.add(t.series to t.tmdbId)) null else t
        }.sortedByDescending { it.popularity }

        return TmdbPersonCredits(starring = starring, directedProduced = directedProduced)
    }

    private fun parseRecommendations(series: Boolean, body: String): List<TmdbRecommendation> =
        json.parseToJsonElement(body).jsonObject["results"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val primary = o[if (series) "name" else "title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val original = o[if (series) "original_name" else "original_title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val title = primary ?: original ?: return@mapNotNull null
            val distinctOriginal = original?.takeIf { !it.equals(title, ignoreCase = true) }
            val year = o[if (series) "first_air_date" else "release_date"]?.jsonPrimitive?.contentOrNull?.take(4)?.toIntOrNull()
            val pop = o["popularity"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            TmdbRecommendation(
                tmdbId = id,
                series = series,
                title = title,
                year = year,
                popularity = pop,
                originalTitle = distinctOriginal,
            )
        }

    /** Fetches TMDB `/3/{movie|tv}/{id}/recommendations`; propagates network/auth/rate-limit errors. */
    suspend fun recommendationsPage(key: String, series: Boolean, tmdbId: Long): List<TmdbRecommendation> {
        if (tmdbId <= 0L) return emptyList()
        val recUrl = base.newBuilder()
            .addPathSegments(if (series) "3/tv/$tmdbId/recommendations" else "3/movie/$tmdbId/recommendations")
            .build()
        return parseRecommendations(series, get(key, recUrl))
    }

    /** Fetches TMDB `/3/{movie|tv}/{id}/similar`; propagates network/auth/rate-limit errors. */
    suspend fun similar(key: String, series: Boolean, tmdbId: Long): List<TmdbRecommendation> {
        if (tmdbId <= 0L) return emptyList()
        val simUrl = base.newBuilder()
            .addPathSegments(if (series) "3/tv/$tmdbId/similar" else "3/movie/$tmdbId/similar")
            .build()
        return parseRecommendations(series, get(key, simUrl))
    }

    /** Fetches TMDB recommendations for a movie or TV series, falling back to `similar` when empty. */
    suspend fun recommendations(key: String, series: Boolean, tmdbId: Long): List<TmdbRecommendation> {
        if (tmdbId <= 0L) return emptyList()
        val recs = recommendationsPage(key, series, tmdbId)
        if (recs.isNotEmpty()) return recs
        return similar(key, series, tmdbId)
    }

    companion object {
        const val MIN_VOTES = 10L
        const val IMAGE_BASE_W780 = "https://image.tmdb.org/t/p/w780"
        const val IMAGE_BASE_W500 = "https://image.tmdb.org/t/p/w500"
        const val IMAGE_BASE_W342 = "https://image.tmdb.org/t/p/w342"
        const val IMAGE_BASE_W185 = "https://image.tmdb.org/t/p/w185"
    }
}

/** Scores with a cache: a score is kept 7 days, a miss 1 day. Never throws; [status] keeps the last answer about the key. */
class TmdbRatings(private val client: TmdbClient, private val dao: TmdbDao,
                  /** Automatic library: each answer's genres kept too (null in tests that don't need it). */ private val titles: TmdbTitleDao? = null,
                  private val now: () -> Long = System::currentTimeMillis) {
    val status = kotlinx.coroutines.flow.MutableStateFlow<TmdbStatus?>(null)
    // A screen of posters asks at once: a few lookups at a time, and none more with a key TMDB has refused.
    private val gate = kotlinx.coroutines.sync.Semaphore(4)
    @Volatile private var refused: String? = null

    suspend fun score(key: String, series: Boolean, name: String, year: Int?): Double? {
        if (key.isBlank()) return null
        val k = tmdbKey(series, name, year) ?: return null
        val title = com.matflixtv.app.data.source.subtitleQuery(name)
        val y = k.substringAfterLast('|').toIntOrNull()
        suspend fun cached() = dao.get(k)?.takeIf { now() - it.fetchedAt < (if (it.score != null) HIT_MS else MISS_MS) }
        cached()?.let { return it.score }
        if (key == refused) return null
        return gate.withPermit {
            cached()?.let { return@withPermit it.score } // the same title on another row, fetched meanwhile
            runCatching { client.search(key, series, title, y) }
                .onSuccess { m -> status.value = TmdbStatus.OK; dao.put(TmdbScoreEntity(k, m.score, m.id, now()))
                    titles?.put(listOf(TmdbTitleEntity(k, m.genres.joinToString(","), m.popularity, now()))) }
                .onFailure { status.value = (it as? TmdbRefused)?.status ?: TmdbStatus.OFFLINE; if (status.value == TmdbStatus.REFUSED) refused = key
                    android.util.Log.i("MatflixTmdb", "No TMDB score: ${it.javaClass.simpleName}") }
                .getOrNull()?.score
        }
    }

    companion object {
        const val HIT_MS = 7 * 86_400_000L
        const val MISS_MS = 86_400_000L
    }
}
