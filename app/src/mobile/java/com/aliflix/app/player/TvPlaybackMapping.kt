package com.aliflix.app.player

import androidx.media3.common.C
import androidx.media3.common.Player
import com.aliflix.tvlink.TvEpisodeRef
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvStream
import com.aliflix.tvlink.TvTrack

private fun NativePlaybackRequest.tvStream() = TvStream(url, mimeType, referer, userAgent, cookie,
    streamUrlRules, preferredVideoWidth, preferredVideoHeight)

internal fun NativePlaybackRequest.toTvPlayback(
    settings: PlayerSettings,
    position: Long,
    title: String = this.title,
    player: Player? = null,
    externalVtt: String = subtitlesVtt,
    embedded: Boolean = false,
    segments: List<IntroSegment> = emptyList(),
): TvPlayback? {
    if (isLocalMedia || offlineDownloadId.isNotBlank() || !isNativeStreamUrl(url)) return null
    fun selected(type: Int): TvTrack? = player?.currentTracks?.groups?.filter { it.type == type }
        ?.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { index ->
                val format = group.getTrackFormat(index)
                TvTrack(format.language.orEmpty(), format.label.orEmpty(), format.id.orEmpty())
            }
        }
    val audio = selected(C.TRACK_TYPE_AUDIO) ?: (startupAudioLanguage.ifBlank { sourceAudioLanguage })
        .takeIf { it.isNotBlank() }?.let { TvTrack(language = it) }
    val sel = selectionJson.takeIf { it.isNotBlank() }?.let { runCatching { nativeSelection(it) }.getOrNull() }
    val curS = sel?.seasonNumber ?: 0
    val curE = sel?.episodeNumber ?: 0
    val nextEp = if (sel != null && curS >= 0 && curE > 0) {
        sel.availableEpisodes
            .filter { it.seasonNumber > curS || (it.seasonNumber == curS && it.number > curE) }
            .minWithOrNull(compareBy({ it.seasonNumber }, { it.number }))
            ?.let { TvEpisodeRef(it.seasonNumber, it.number, it.title, it.stillUrl.orEmpty()) }
    } else null
    val intro = segments.firstOrNull { it.kind == IntroSegmentKind.INTRO }
    val outro = segments.firstOrNull { it.kind == IntroSegmentKind.OUTRO }
    return TvPlayback(
        stream = tvStream(), title = title.take(512), positionMs = position.coerceAtLeast(0),
        audio = audio, embeddedSubtitle = if (embedded && externalVtt.isBlank()) selected(C.TRACK_TYPE_TEXT) else null,
        subtitlesVtt = externalVtt, subtitleLanguage = subtitleLanguage,
        companion = companionAudio()?.tvStream(), companionOffsetMs = companionAudioOffsetMs,
        speed = player?.playbackParameters?.speed ?: settings.playbackSpeed,
        lowQuality = settings.preferredVideoQuality == PreferredVideoQuality.LOW,
        zoom = settings.resizeModeZoom, subtitleSize = settings.subtitleFontSizeSp,
        subtitleOpacity = settings.subtitleBackgroundOpacity, subtitleOffset = settings.subtitleVerticalOffsetDp,
        boostAudio = settings.boostAudio,
        tmdbId = sel?.media?.id ?: 0,
        mediaType = sel?.media?.type?.routeName.orEmpty(),
        season = curS,
        episode = curE,
        originalLanguage = sel?.media?.originalLanguage.orEmpty(),
        nextEpisode = nextEp,
        introStartMs = intro?.startMs ?: -1L,
        introEndMs = intro?.endMs ?: -1L,
        outroStartMs = outro?.startMs ?: -1L,
    )
}
