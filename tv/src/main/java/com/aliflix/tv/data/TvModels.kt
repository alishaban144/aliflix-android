package com.aliflix.tv.data

import com.aliflix.tvlink.TvLibraryEntry

enum class TvMediaType(val route: String) {
    MOVIE("movie"),
    TV("tv");

    companion object {
        fun from(raw: String) = if (raw.equals("tv", true) || raw.equals("series", true)) TV else MOVIE
    }
}

data class TvMedia(
    val id: Int,
    val type: TvMediaType,
    val title: String,
    val posterPath: String = "",
    val backdropPath: String = "",
    val year: String = "",
    val rating: Double = 0.0,
    val genres: List<String> = emptyList(),
    val originalLanguage: String = "",
) {
    val key: String get() = "${type.route}:$id"
    val posterUrl: String get() = if (posterPath.startsWith("/")) "https://image.tmdb.org/t/p/w342$posterPath" else posterPath
    val backdropUrl: String get() = when {
        backdropPath.startsWith("/") -> "https://image.tmdb.org/t/p/w1280$backdropPath"
        backdropPath.startsWith("http") -> backdropPath
        else -> posterUrl
    }

    fun toEntry() = TvLibraryEntry(id, type.route, title, posterPath, backdropPath, year, rating)

    companion object {
        fun fromEntry(e: TvLibraryEntry) = TvMedia(
            id = e.id,
            type = TvMediaType.from(e.type),
            title = e.title,
            posterPath = e.posterPath,
            backdropPath = e.backdropPath,
            year = e.year,
            rating = e.rating,
        )
    }
}

data class TvPerson(
    val id: Int,
    val name: String,
    val profilePath: String = "",
) {
    val profileUrl: String get() = if (profilePath.startsWith("/")) "https://image.tmdb.org/t/p/w185$profilePath" else profilePath
}

data class TvRail(
    val id: String,
    val title: String,
    val items: List<TvMedia>,
    val ranked: Boolean = false,
)

data class TvHomeFeed(
    val hero: List<TvMedia>,
    val rails: List<TvRail>,
)

data class TvEpisode(
    val season: Int,
    val number: Int,
    val title: String,
    val stillPath: String = "",
    val runtimeMinutes: Int = 0,
) {
    val stillUrl: String get() = if (stillPath.startsWith("/")) "https://image.tmdb.org/t/p/w500$stillPath" else stillPath
}

data class TvTitleDetail(
    val media: TvMedia,
    val imdbId: String = "",
    val runtimeMinutes: Int = 0,
    val seasons: List<Int> = emptyList(),
    val cast: List<TvPerson> = emptyList(),
    val recommendations: List<TvMedia> = emptyList(),
)

data class TvSubtitleOption(
    val id: String,
    val languageCode: String,
    val languageName: String,
    val releaseName: String,
    val fileName: String,
    val hearingImpaired: Boolean,
    val downloadToken: String,
)

data class TvSkipSegment(
    val isOutro: Boolean,
    val startMs: Long,
    val endMs: Long,
)
