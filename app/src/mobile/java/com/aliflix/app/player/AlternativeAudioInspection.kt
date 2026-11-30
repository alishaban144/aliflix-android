@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.player
import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.*

internal data class AudioStreamInspection(val durationMs: Long, val languages: List<String>) {
    fun verifiedLanguages(declared: String): List<String> =
        if (languages == listOf("") && normalizedAudioLanguage(declared).isNotBlank()) listOf(normalizedAudioLanguage(declared))
        else languages.filter(String::isNotBlank).distinct()
}

/** Prepare track metadata without a video decoder or audio focus. */
internal suspend fun inspectAudioStream(context:Context,request:NativePlaybackRequest):AudioStreamInspection = withContext(Dispatchers.Main.immediate) {
    withTimeout(9000) {
        val player=ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(StartupStreamCache.mediaFactory(context,request))).build()
        try {
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT,true).build()
            player.volume = 0f
            player.setMediaItem(MediaItem.Builder().setUri(request.url).setMimeType(request.mimeType).build());player.prepare()
            while(player.playbackState != androidx.media3.common.Player.STATE_READY){player.playerError?.let{throw it};delay(30)}
            AudioStreamInspection(player.duration, supportedAudioLanguages(player.currentTracks))
        }finally{player.release()}
    }
}
