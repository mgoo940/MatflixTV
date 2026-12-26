package com.matflixtv.app.data.model

/** Source-level models produced by a [com.matflixtv.app.data.source.PlaylistSource]. */

enum class Kind { LIVE, MOVIE, SERIES }

enum class StreamFormat { TS, HLS }

data class Category(val remoteId: String, val name: String, val kind: Kind)

data class Channel(
    val remoteId: String,
    val categoryRemoteId: String?,
    val name: String,
    val logo: String?,
    val number: Int?,
    val tvgId: String?,
    val streamUrl: String,
    val drm: com.matflixtv.app.data.source.Drm? = null,
    /** Days of past programmes the provider keeps (Xtream tv_archive_duration); null = no catch-up. */
    val archiveDays: Int? = null,
    /** M3U catch-up, packed "type|template"; see ChannelEntity. */
    val catchupSource: String? = null,
)

data class Movie(
    val remoteId: String,
    val categoryRemoteId: String?,
    val name: String,
    val poster: String?,
    val year: Int?,
    val rating: Double?,
    val streamUrl: String?,
    /** When the provider added it (epoch ms); null = it doesn't say (M3U). */
    val added: Long? = null,
)

data class Series(
    val remoteId: String,
    val categoryRemoteId: String?,
    val name: String,
    val poster: String?,
    val year: Int?,
    val rating: Double?,
    /** When the provider added or last changed it (epoch ms); null = it doesn't say. */
    val added: Long? = null,
)

data class Episode(
    val remoteId: String,
    val season: Int,
    val number: Int,
    val title: String,
    val plot: String?,
    val thumb: String?,
    val durationSecs: Int?,
    val streamUrl: String,
)

data class SeriesDetail(
    val series: Series,
    val backdrop: String?,
    val plot: String?,
    val genre: String?,
    val episodes: List<Episode>,
    val trailer: String? = null,
)

data class MovieDetail(
    val movie: Movie,
    val backdrop: String?,
    val plot: String?,
    val genre: String?,
    val director: String?,
    val cast: String?,
    val durationSecs: Int?,
    /** Picture height from the provider's info, when it gives one. */
    val height: Int? = null,
    val trailer: String? = null,
)
