package com.aliflix.tv.data

import androidx.compose.runtime.Immutable
import com.aliflix.tvlink.TvLibraryEntry

enum class TvMediaType(val route: String) {
    MOVIE("movie"),
    TV("tv");

    companion object {
        fun from(raw: String) = if (raw.equals("tv", true) || raw.equals("series", true)) TV else MOVIE
    }
}

@Immutable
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
    val lastPlayedAt: Long = 0L,
    val runtimeMinutes: Int = 0,
    val imdbId: String = "",
    val originalTitle: String = "",
) {
    val key: String get() = "${type.route}:$id"
    val posterUrl: String get() = posterUrl("w342")
    val backdropUrl: String get() = heroUrl("w1280")

    fun posterUrl(tmdbSize: String): String =
        if (posterPath.startsWith("/")) "https://image.tmdb.org/t/p/$tmdbSize$posterPath" else posterPath

    fun landscapeUrl(tmdbSize: String = "w500"): String = when {
        backdropPath.startsWith("/") -> "https://image.tmdb.org/t/p/$tmdbSize$backdropPath"
        backdropPath.startsWith("http") -> backdropPath
        else -> posterUrl(tmdbSize)
    }

    fun heroUrl(tmdbSize: String = "w1280"): String = when {
        backdropPath.startsWith("/") -> "https://image.tmdb.org/t/p/$tmdbSize$backdropPath"
        backdropPath.startsWith("http") -> backdropPath
        else -> posterUrl(tmdbSize)
    }

    fun enrichWith(other: TvMedia?): TvMedia {
        if (other == null) return this
        return copy(
            posterPath = posterPath.ifBlank { other.posterPath },
            backdropPath = backdropPath.ifBlank { other.backdropPath },
            year = year.ifBlank { other.year },
            rating = if (rating > 0.0) rating else other.rating,
            genres = genres.ifEmpty { other.genres },
            originalLanguage = originalLanguage.ifBlank { other.originalLanguage },
            imdbId = imdbId.ifBlank { other.imdbId },
            originalTitle = originalTitle.ifBlank { other.originalTitle },
            runtimeMinutes = runtimeMinutes.takeIf { it > 0 } ?: other.runtimeMinutes,
            lastPlayedAt = maxOf(lastPlayedAt, other.lastPlayedAt),
        )
    }

    fun toEntry() = TvLibraryEntry(
        id = id,
        type = type.route,
        title = title,
        posterPath = posterPath,
        backdropPath = backdropPath,
        year = year,
        rating = rating,
        originalLanguage = originalLanguage,
        genres = genres,
        lastPlayedAt = lastPlayedAt,
    )

    companion object {
        fun fromEntry(e: TvLibraryEntry) = TvMedia(
            id = e.id,
            type = TvMediaType.from(e.type),
            title = e.title,
            posterPath = e.posterPath,
            backdropPath = e.backdropPath,
            year = e.year,
            rating = e.rating,
            genres = e.genres,
            originalLanguage = e.originalLanguage,
            lastPlayedAt = e.lastPlayedAt,
        )
    }
}

@Immutable
data class TvPerson(
    val id: Int,
    val name: String,
    val profilePath: String = "",
) {
    val profileUrl: String get() = if (profilePath.startsWith("/")) "https://image.tmdb.org/t/p/w185$profilePath" else profilePath
}

@Immutable
data class TvPersonCredits(
    val person: TvPerson,
    val results: List<TvMedia>,
)

@Immutable
data class TvRail(
    val id: String,
    val title: String,
    val items: List<TvMedia>,
    val ranked: Boolean = false,
)

@Immutable
data class TvHomeFeed(
    val hero: List<TvMedia>,
    val rails: List<TvRail>,
)

@Immutable
data class TvEpisode(
    val season: Int,
    val number: Int,
    val title: String,
    val stillPath: String = "",
    val runtimeMinutes: Int = 0,
) {
    val stillUrl: String get() = stillUrl("w500")
    fun stillUrl(tmdbSize: String): String =
        if (stillPath.startsWith("/")) "https://image.tmdb.org/t/p/$tmdbSize$stillPath" else stillPath
}

@Immutable
data class TvTitleDetail(
    val media: TvMedia,
    val imdbId: String = "",
    val imdbRating: Double = 0.0,
    val rottenTomatoesRating: Int = -1,
    val runtimeMinutes: Int = 0,
    val seasons: List<Int> = emptyList(),
    val cast: List<TvPerson> = emptyList(),
    val recommendations: List<TvMedia> = emptyList(),
)

@Immutable
data class TvSubtitleOption(
    val id: String,
    val languageCode: String,
    val languageName: String,
    val releaseName: String,
    val fileName: String,
    val hearingImpaired: Boolean,
    val downloadToken: String,
    val hashMatched: Boolean = false,
    val directUrl: String = "",
    val referer: String = "",
    val exactMuxed: Boolean = false,
    val source: String = "",
)

@Immutable
data class TvSearchResponse(
    val items: List<TvMedia>,
    val people: List<TvPerson>,
    val correctedQuery: String? = null,
    val suggestions: List<String> = emptyList(),
)

@Immutable
data class TvSkipSegment(
    val isOutro: Boolean,
    val startMs: Long,
    val endMs: Long,
)

internal fun com.aliflix.tvlink.TvProgressEntry.canResume(): Boolean =
    positionMs >= 10_000L && durationMs > 0L && positionMs < durationMs * 0.9
