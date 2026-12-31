package com.aliflix.app.model

import com.aliflix.app.data.RamoflixConfig
import java.net.URI

sealed interface PlaybackProvider {
    val name: String
    val displayName: String
    val defaultBaseUrl: String
    val supportsGeneralPlayback: Boolean
    val isBeta: Boolean
    val usesMoviepire: Boolean
    val isAnimeNative: Boolean
    fun isAvailableFor(media: Media): Boolean

    companion object {
        fun fromStoredValue(value: String?): PlaybackProvider? =
            PlaybackProviderId.fromStoredValue(value) ?: MobilePlaybackProvider.entries.firstOrNull {
                (it.name.equals(value, true) || it.displayName.equals(value, true))
            }

        fun valueOf(value: String): PlaybackProvider =
            requireNotNull(fromStoredValue(value)) { "Unknown playback provider: $value" }
    }
}

enum class MobilePlaybackProvider(
    override val displayName: String,
    override val defaultBaseUrl: String,
) : PlaybackProvider {
    FLIXER("Flixer", "https://flixer.gd/"),
    VIXSRC("VixSrc", "https://vixsrc.to/"),
    PUNKFLIX("Punkflix", "https://punkflix.net/"),
    SERIENSTREAM("Serienstream", "https://serienstream.to/"),
    FILMO("Filmo", "https://filmo.to/"),
    ANIWORLD("AniWorld", "https://aniworld.to/"),
    ARROWTV("ArrowTV", "https://arrowtv.net/"),
    ATLANTIC("Atlantic", "https://atlantic.bz/"),
    SEVEN_MOVIES("7Movies", "https://7movies.la/"),
    MOVY("Movy", "https://www.movy.sc/"),
    HIMOVIES("HiMovies", "https://himovies.bz/"),
    CINEGO("CineGo", "https://cinego.ws/");

    override val supportsGeneralPlayback: Boolean get() = this != ANIWORLD
    override val isBeta: Boolean = false
    override val usesMoviepire: Boolean = false
    override val isAnimeNative: Boolean get() = this == ANIWORLD
    override fun isAvailableFor(media: Media): Boolean = when(this) {
        SERIENSTREAM -> media.type == MediaType.TV
        FILMO -> media.type == MediaType.MOVIE
        ANIWORLD -> media.type == MediaType.TV && media.isJapaneseAnime
        else -> supportsGeneralPlayback
    }
}

internal val PlaybackProvider.isIndianCatalogue: Boolean
    get() = this == MobilePlaybackProvider.HIMOVIES || this == MobilePlaybackProvider.CINEGO

internal val Media.isIndianTitle: Boolean
    get() = originCountries.any { it.equals("IN", true) } || originalLanguage.lowercase(java.util.Locale.ROOT) in
        setOf("as", "bn", "bho", "gu", "hi", "kn", "kok", "ks", "mai", "ml", "mni", "mr", "ne", "or", "pa", "sa", "sd", "ta", "te", "ur")

enum class PlaybackProviderId(
    override val displayName: String,
    override val defaultBaseUrl: String,
    override val supportsGeneralPlayback: Boolean,
    override val isBeta: Boolean = false,
) : PlaybackProvider {
    CINEJOY(
        displayName = "CineJoy",
        defaultBaseUrl = "https://cinejoy.pk/",
        supportsGeneralPlayback = true,
    ),
    RAMOFLIX(
        displayName = "Ramoflix",
        defaultBaseUrl = RamoflixConfig.DEFAULT_URL,
        supportsGeneralPlayback = true,
    ),
    MOVIEPIRE(
        displayName = "Moviepire",
        defaultBaseUrl = "https://moviepire.ru/",
        supportsGeneralPlayback = true,
    ),
    MIRURO(
        displayName = "Miruro",
        defaultBaseUrl = "https://www.miruro.tv/",
        supportsGeneralPlayback = false,
    );

    override val usesMoviepire: Boolean
        get() = this == MOVIEPIRE

    /** Anime-only sources resolved by a native catalogue and raced against each other. */
    override val isAnimeNative: Boolean
        get() = this == MIRURO

    override fun isAvailableFor(media: Media): Boolean =
        (supportsGeneralPlayback) || (isAnimeNative && media.isJapaneseAnime)

    companion object {
        fun fromStoredValue(value: String?): PlaybackProviderId? =
            if (
                value.equals("MOVIEPIRE_NATIVE", ignoreCase = true) ||
                value.equals("Moviepire Native", ignoreCase = true)
            ) {
                MOVIEPIRE
            } else entries.firstOrNull { provider ->
                provider.name.equals(value, ignoreCase = true) ||
                    provider.displayName.equals(value, ignoreCase = true) ||
                    (
                        provider == MOVIEPIRE &&
                            value.equals("bcine", ignoreCase = true)
                        ) ||
                    (
                        provider == MOVIEPIRE &&
                            value.equals("moviepire", ignoreCase = true)
                        )
            }
    }
}

internal fun defaultGeneralPlaybackProvider(): PlaybackProvider = MobilePlaybackProvider.FLIXER

internal val PlaybackProvider.hasSourceEditions: Boolean get() = this in setOf(MobilePlaybackProvider.SERIENSTREAM,MobilePlaybackProvider.FILMO,MobilePlaybackProvider.ANIWORLD)

internal fun mobileGeneralPlaybackProviders(): List<PlaybackProvider> = buildList {
    add(MobilePlaybackProvider.FLIXER)
    add(MobilePlaybackProvider.VIXSRC)
    add(MobilePlaybackProvider.PUNKFLIX)
    add(MobilePlaybackProvider.SERIENSTREAM)
    add(PlaybackProviderId.CINEJOY)
    add(PlaybackProviderId.MOVIEPIRE)
    addAll(
        PlaybackProviderId.entries.filter { provider ->
            provider.supportsGeneralPlayback && !provider.usesMoviepire && provider != PlaybackProviderId.CINEJOY
        },
    )
    addAll(
        MobilePlaybackProvider.entries.filter {
            it.supportsGeneralPlayback && it !in setOf(
                MobilePlaybackProvider.FLIXER,
                MobilePlaybackProvider.VIXSRC,
                MobilePlaybackProvider.PUNKFLIX,
                MobilePlaybackProvider.SERIENSTREAM,
            )
        },
    )
}

enum class SubtitleLanguage(
    val code: String,
    val displayName: String,
) {
    ENGLISH("EN", "English"),
    ARABIC("AR", "Arabic"),
    GERMAN("DE", "German"),
    SPANISH("ES", "Spanish"),
    FRENCH("FR", "French"),
    ITALIAN("IT", "Italian"),
    PORTUGUESE("PT", "Portuguese"),
    TURKISH("TR", "Turkish"),
    DUTCH("NL", "Dutch"),
    POLISH("PL", "Polish"),
    RUSSIAN("RU", "Russian"),
    UKRAINIAN("UK", "Ukrainian"),
    PERSIAN("FA", "Persian"),
    HINDI("HI", "Hindi"),
    INDONESIAN("ID", "Indonesian"),
    CHINESE("ZH", "Chinese"),
    JAPANESE("JA", "Japanese"),
    KOREAN("KO", "Korean"),
    GREEK("EL", "Greek"),
    SWEDISH("SV", "Swedish"),
    DANISH("DA", "Danish"),
    NORWEGIAN("NO", "Norwegian"),
    FINNISH("FI", "Finnish"),
    ROMANIAN("RO", "Romanian"),
    CZECH("CS", "Czech"),
    HUNGARIAN("HU", "Hungarian"),
    HEBREW("HE", "Hebrew"),
    VIETNAMESE("VI", "Vietnamese"),
    THAI("TH", "Thai"),
    BENGALI("BN", "Bengali"),
    URDU("UR", "Urdu");

    companion object {
        fun fromCode(value: String?): SubtitleLanguage {
            val normalized = value.orEmpty().trim().substringBefore('-').uppercase()
            return entries.firstOrNull { language ->
                language.code == normalized || language.name == normalized
            } ?: ENGLISH
        }
    }
}

data class PlaybackSource(
    val identity: PlaybackProvider,
    val baseUrl: String = identity.defaultBaseUrl,
) {
    /** The unchanged TV caller accepts nullable legacy IDs; mobile uses identity. */
    val provider: PlaybackProviderId?
        get() = identity as? PlaybackProviderId

    val cleanDomain: String
        get() = runCatching {
            URI(baseUrl).host?.removePrefix("www.") ?: baseUrl
        }.getOrDefault(baseUrl)

    val approvedTopLevelHosts: Set<String>
        get() = setOf(cleanDomain).filter(String::isNotBlank).toSet()

    fun buildEntryUrl(
        media: Media,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
    ): String? = when (identity) {
        MobilePlaybackProvider.SERIENSTREAM -> baseUrl.trimEnd('/') + "/suche?term=" + java.net.URLEncoder.encode(media.title, "UTF-8")
        MobilePlaybackProvider.FILMO -> baseUrl.trimEnd('/') + "/search?q=" + java.net.URLEncoder.encode(media.title, "UTF-8")
        MobilePlaybackProvider.ANIWORLD -> baseUrl.trimEnd('/') + "/suche?term=" + java.net.URLEncoder.encode(media.title, "UTF-8")
        MobilePlaybackProvider.ARROWTV -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/watch/tv/${media.id}?season=${seasonNumber ?: 1}&episode=${episodeNumber ?: 1}"
        } else "/watch/movie/${media.id}"
        MobilePlaybackProvider.ATLANTIC -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/embed/tv/${media.id}/${seasonNumber ?: 1}/${episodeNumber ?: 1}"
        } else "/embed/movie/${media.id}"
        MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO -> baseUrl
        PlaybackProviderId.CINEJOY -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/watch/tv/${media.id}/${seasonNumber ?: 1}/${episodeNumber ?: 1}"
        } else "/watch/movie/${media.id}"
        MobilePlaybackProvider.VIXSRC -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/tv/${media.id}/${seasonNumber ?: 1}/${episodeNumber ?: 1}"
        } else "/movie/${media.id}"
        MobilePlaybackProvider.PUNKFLIX -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/tv/${media.id}/${seasonNumber ?: 1}/${episodeNumber ?: 1}.json"
        } else "/movie/${media.id}.json"
        MobilePlaybackProvider.FLIXER -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/watch/tv/${media.id}/${seasonNumber ?: 1}/${episodeNumber ?: 1}"
        } else "/watch/movie/${media.id}"
        MobilePlaybackProvider.SEVEN_MOVIES -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/tv/${media.id}/watch?season=${seasonNumber ?: 1}&episode=${episodeNumber ?: 1}"
        } else "/movie/${media.id}/watch"
        MobilePlaybackProvider.MOVY -> baseUrl.trimEnd('/') + if (media.type == MediaType.TV) {
            "/tv/${media.id}/${seasonNumber ?: 1}/${episodeNumber ?: 1}?play=true"
        } else "/movie/${media.id}?play=true"
        // The native adapter maps TMDB identity and episode numbering before requesting a stream.
        PlaybackProviderId.MIRURO -> baseUrl
        PlaybackProviderId.RAMOFLIX ->
            RamoflixConfig(baseUrl).buildWatchUrl(media.title)

        PlaybackProviderId.MOVIEPIRE -> {
            val base = baseUrl.trimEnd('/')
            val route = if (media.type == MediaType.TV) {
                val s = seasonNumber ?: 1
                val e = episodeNumber ?: 1
                "/watch/${media.id}?s=$s&e=$e"
            } else {
                "/watch/${media.id}"
            }
            "$base$route"
        }
    }

    companion object {
        fun ramoflix(config: RamoflixConfig = RamoflixConfig()) =
            PlaybackSource(PlaybackProviderId.RAMOFLIX, config.baseUrl)

        fun moviepire(
            baseUrl: String = PlaybackProviderId.MOVIEPIRE.defaultBaseUrl,
        ) = PlaybackSource(PlaybackProviderId.MOVIEPIRE, baseUrl)
    }
}

data class PlaybackPreferences(
    val generalProvider: PlaybackProvider = PlaybackProviderId.RAMOFLIX,
    val ramoflixConfig: RamoflixConfig = RamoflixConfig(),
    val moviepireBaseUrl: String = PlaybackProviderId.MOVIEPIRE.defaultBaseUrl,
    val preferredSubtitleLanguage: SubtitleLanguage = SubtitleLanguage.ENGLISH,
    val autoDisplaySubtitles: Boolean = false,
) {
    val safeGeneralProvider: PlaybackProviderId
        get() = (generalProvider as? PlaybackProviderId)?.takeIf { it.supportsGeneralPlayback }
            ?: PlaybackProviderId.RAMOFLIX

    val effectiveGeneralProvider: PlaybackProvider
        get() = generalProvider.takeIf { it.supportsGeneralPlayback }
            ?: safeGeneralProvider

    fun sourceFor(
        media: Media,
        requestedProvider: PlaybackProvider? = null,
    ): PlaybackSource {
        val provider = requestedProvider
            ?.takeIf { candidate -> candidate.isAvailableFor(media) }
            ?: when {
                media.isIndianTitle -> MobilePlaybackProvider.HIMOVIES
                media.type == MediaType.TV && media.isJapaneseAnime -> MobilePlaybackProvider.ANIWORLD
                media.type == MediaType.TV -> MobilePlaybackProvider.SERIENSTREAM
                media.type == MediaType.MOVIE -> MobilePlaybackProvider.FILMO
                effectiveGeneralProvider.isAvailableFor(media) -> effectiveGeneralProvider
                else -> defaultGeneralPlaybackProvider()
            }
        return when (provider) {
            PlaybackProviderId.CINEJOY -> PlaybackSource(PlaybackProviderId.CINEJOY)
            MobilePlaybackProvider.FLIXER -> PlaybackSource(MobilePlaybackProvider.FLIXER)
            MobilePlaybackProvider.VIXSRC -> PlaybackSource(MobilePlaybackProvider.VIXSRC)
            MobilePlaybackProvider.PUNKFLIX -> PlaybackSource(MobilePlaybackProvider.PUNKFLIX)
            MobilePlaybackProvider.SERIENSTREAM -> PlaybackSource(MobilePlaybackProvider.SERIENSTREAM)
            MobilePlaybackProvider.FILMO -> PlaybackSource(MobilePlaybackProvider.FILMO)
            MobilePlaybackProvider.ANIWORLD -> PlaybackSource(MobilePlaybackProvider.ANIWORLD)
            MobilePlaybackProvider.ARROWTV -> PlaybackSource(MobilePlaybackProvider.ARROWTV)
            MobilePlaybackProvider.ATLANTIC -> PlaybackSource(MobilePlaybackProvider.ATLANTIC)
            MobilePlaybackProvider.SEVEN_MOVIES -> PlaybackSource(MobilePlaybackProvider.SEVEN_MOVIES)
            MobilePlaybackProvider.MOVY -> PlaybackSource(MobilePlaybackProvider.MOVY)
            MobilePlaybackProvider.HIMOVIES, MobilePlaybackProvider.CINEGO -> PlaybackSource(provider)
            PlaybackProviderId.RAMOFLIX -> PlaybackSource.ramoflix(ramoflixConfig)
            PlaybackProviderId.MOVIEPIRE -> PlaybackSource.moviepire(moviepireBaseUrl)
            PlaybackProviderId.MIRURO -> PlaybackSource(PlaybackProviderId.MIRURO)
        }
    }
}

internal val Media.isJapaneseAnime: Boolean
    get() = originalLanguage.equals("ja", true) &&
        (genres + omdbGenres).any { it.equals("Animation", true) || it.equals("Anime", true) }
