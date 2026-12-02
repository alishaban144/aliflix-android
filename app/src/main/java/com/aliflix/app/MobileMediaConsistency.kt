package com.aliflix.app

import com.aliflix.app.model.ContentRail
import com.aliflix.app.model.HomeContent
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaCreator
import com.aliflix.app.model.MediaReview
import com.aliflix.app.model.MediaType
import com.aliflix.app.recommendation.V3CatalogMedia
import com.aliflix.app.recommendation.V3HomeFeed
import com.aliflix.app.recommendation.V3TitleDetails

internal data class MobileHomeSnapshot(
    val content: HomeContent,
    val editorialPicks: List<Media>,
)

internal fun V3CatalogMedia.toMobileMedia(
    fallback: Media? = null,
    preserveArtwork: Boolean = false,
): Media {
    val type = MediaType.from(mediaType)
    val mappedPoster = if (preserveArtwork) fallback?.posterPath ?: posterPath else posterPath ?: fallback?.posterPath
    val mappedBackdrop = if (preserveArtwork) fallback?.backdropPath ?: backdropPath else backdropPath ?: fallback?.backdropPath
    return (fallback ?: Media(id = tmdbId, type = type, title = title)).copy(
        id = tmdbId,
        type = type,
        title = title,
        originalTitle = originalTitle?.takeIf(String::isNotBlank) ?: fallback?.originalTitle.orEmpty(),
        overview = overview ?: fallback?.overview.orEmpty(),
        posterPath = mappedPoster,
        backdropPath = mappedBackdrop,
        year = releaseDate?.take(4) ?: fallback?.year.orEmpty(),
        rating = tmdbRating ?: fallback?.rating ?: 0.0,
        tmdbVoteCount = tmdbVoteCount ?: fallback?.tmdbVoteCount,
        genres = genres.ifEmpty { fallback?.genres.orEmpty() },
        originalLanguage = originalLanguage ?: fallback?.originalLanguage.orEmpty(),
        originCountries = originCountries.ifEmpty { fallback?.originCountries.orEmpty() },
        runtime = runtimeMinutes?.takeIf { it > 0 }?.let { "$it min" }
            ?: fallback?.runtime.orEmpty(),
    )
}

internal fun V3TitleDetails.toStableMobileMedia(fallback: Media): Media {
    val mapped = media.toMobileMedia(fallback = fallback, preserveArtwork = true)
    return mapped.copy(
        rating = mapped.rating,
        trailerKey = trailerKey,
        keywords = keywords.ifEmpty { fallback.keywords },
        imdbId = imdbId ?: fallback.imdbId,
        imdbRating = fallback.imdbRating,
        imdbRatingState = fallback.imdbRatingState,
        imdbVoteCount = fallback.imdbVoteCount,
        rottenTomatoesRating = fallback.rottenTomatoesRating,
        rottenTomatoesState = fallback.rottenTomatoesState,
        status = status?.takeIf(String::isNotBlank) ?: fallback.status,
        creators = creators.map { creator ->
            MediaCreator(
                tmdbId = creator.tmdbId,
                name = creator.name,
                profilePath = creator.profilePath,
                role = creator.role,
            )
        }.ifEmpty { fallback.creators },
        cast = cast.map { it.name }.ifEmpty { fallback.cast },
        castPeople = cast.map { MediaCreator(it.tmdbId, it.name, it.profilePath, it.role) }.ifEmpty { fallback.castPeople },
        reviews = reviews.map { review ->
            MediaReview(
                id = review.id,
                author = review.author,
                authorName = review.authorName,
                authorUsername = review.authorUsername,
                avatarPath = review.avatarPath,
                rating = review.rating,
                content = review.content,
                createdAt = review.createdAt,
                url = review.url,
            )
        }.ifEmpty { fallback.reviews },
    )
}

internal fun Media.mergeStableMobileDetailUpdate(update: Media): Media {
    if (key != update.key) return this
    val verifiedStates = setOf(
        com.aliflix.app.model.RatingSourceState.VERIFIED,
        com.aliflix.app.model.RatingSourceState.STALE,
    )
    // Never let a stale concurrent LOADING snapshot overwrite an already-verified rating.
    val keepImdb = update.imdbRatingState == com.aliflix.app.model.RatingSourceState.LOADING &&
        imdbRating != null && imdbRatingState in verifiedStates
    val keepRt = update.rottenTomatoesState == com.aliflix.app.model.RatingSourceState.LOADING &&
        rottenTomatoesRating != null && rottenTomatoesState in verifiedStates
    return update.copy(
        id = id,
        type = type,
        title = title,
        originalTitle = originalTitle.ifBlank { update.originalTitle },
        overview = update.overview.ifBlank { overview },
        posterPath = posterPath ?: update.posterPath,
        backdropPath = backdropPath ?: update.backdropPath,
        year = year.ifBlank { update.year },
        rating = update.rating.takeIf { it > 0.0 } ?: rating.takeIf { it > 0.0 } ?: 0.0,
        imdbId = update.imdbId ?: imdbId,
        imdbRating = when {
            keepImdb -> imdbRating
            update.imdbRatingState != null -> update.imdbRating
            else -> update.imdbRating ?: imdbRating
        },
        imdbRatingState = if (keepImdb) imdbRatingState else update.imdbRatingState ?: imdbRatingState,
        imdbVoteCount = when {
            keepImdb -> imdbVoteCount
            update.imdbRatingState != null -> update.imdbVoteCount
            else -> update.imdbVoteCount ?: imdbVoteCount
        },
        rottenTomatoesRating = when {
            keepRt -> rottenTomatoesRating
            update.rottenTomatoesState != null -> update.rottenTomatoesRating
            else -> update.rottenTomatoesRating ?: rottenTomatoesRating
        },
        rottenTomatoesState = if (keepRt) rottenTomatoesState else update.rottenTomatoesState ?: rottenTomatoesState,
        tmdbVoteCount = tmdbVoteCount ?: update.tmdbVoteCount,
        genres = genres.ifEmpty { update.genres },
        cast = cast.ifEmpty { update.cast },
        castPeople = update.castPeople.ifEmpty { castPeople },
        status = status.ifBlank { update.status },
        originalLanguage = originalLanguage.ifBlank { update.originalLanguage },
        originCountries = originCountries.ifEmpty { update.originCountries },
        creators = creators.ifEmpty { update.creators },
        runtime = runtime.ifBlank { update.runtime },
        trailerKey = trailerKey ?: update.trailerKey,
        keywords = update.keywords.ifEmpty { keywords },
        reviews = update.reviews.ifEmpty { reviews },
        omdbAwards = update.omdbAwards ?: omdbAwards,
    )
}

internal fun V3HomeFeed.toStableMobileHome(
    previousContent: HomeContent?,
    previousEditorialPicks: List<Media>,
): MobileHomeSnapshot {
    val previousByKey = buildMap {
        previousContent?.let { content ->
            put(content.hero.key, content.hero)
            content.rails.flatMap(ContentRail::items).forEach { item -> put(item.key, item) }
        }
        previousEditorialPicks.forEach { item -> put(item.key, item) }
    }
    fun stable(item: V3CatalogMedia): Media {
        val type = MediaType.from(item.mediaType)
        return item.toMobileMedia(
            fallback = previousByKey["${type.routeName}:${item.tmdbId}"],
            preserveArtwork = true,
        )
    }

    return MobileHomeSnapshot(
        content = HomeContent(
            hero = stable(hero),
            rails = rails.mapNotNull { rail ->
                rail.title.takeIf(String::isNotBlank)?.let { title ->
                    ContentRail(
                        title = title,
                        items = rail.items.map(::stable).distinctBy(Media::key),
                    )
                }?.takeIf { it.items.isNotEmpty() }
            },
        ),
        editorialPicks = editorialPicks.map(::stable).distinctBy(Media::key),
    )
}
