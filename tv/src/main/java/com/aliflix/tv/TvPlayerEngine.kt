@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.media.audiofx.LoudnessEnhancer
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.LightweightSpeechRenderersFactory
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvTrack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal data class TvTrackOption(val group: Tracks.Group, val index: Int, val label: String) {
    val selected get() = group.isTrackSelected(index)
    val format get() = group.getTrackFormat(index)
}

internal fun Tracks.options(type: Int): List<TvTrackOption> =
    groups.filter { it.type == type }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { index ->
            val format = group.getTrackFormat(index)
            val language = format.language?.takeUnless { it == "und" }?.let {
                Locale.forLanguageTag(it).displayLanguage
            }.orEmpty()
            val name = listOf(language, format.label.orEmpty()).filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }.joinToString(" · ")
            TvTrackOption(group, index, name)
        }
    }.mapIndexed { index, track ->
        if (track.label.isBlank()) track.copy(label = "Track ${index + 1}") else track
    }

internal fun Player.chooseTrack(type: Int, choice: TvTrackOption?) {
    val params = trackSelectionParameters.buildUpon().clearOverridesOfType(type)
        .setTrackTypeDisabled(type, choice == null)
    if (choice != null) params.setOverrideForType(TrackSelectionOverride(choice.group.mediaTrackGroup, choice.index))
    trackSelectionParameters = params.build()
}

private fun Player.restoreTrack(type: Int, preferred: TvTrack?) {
    if (preferred == null) return
    val options = currentTracks.options(type)
    val choice = options.maxByOrNull {
        val f = it.format
        (if (preferred.language.isNotBlank() && f.language.equals(preferred.language, true)) 4 else 0) +
            (if (preferred.label.isNotBlank() && f.label == preferred.label) 2 else 0) +
            (if (preferred.id.isNotBlank() && f.id == preferred.id) 1 else 0)
    } ?: return
    if (!choice.selected && (choice.format.id == preferred.id && preferred.id.isNotBlank() ||
            choice.format.label == preferred.label && preferred.label.isNotBlank() ||
            choice.format.language.equals(preferred.language, true) && preferred.language.isNotBlank())) {
        chooseTrack(type, choice)
    }
}

internal fun Player.setTvQuality(low: Boolean, constrained: Boolean) {
    val params = trackSelectionParameters.buildUpon().clearVideoSizeConstraints()
    when {
        low -> params.setMaxVideoSize(854, 480)
        constrained -> params.setMaxVideoSize(1280, 720)
    }
    trackSelectionParameters = params.build()
}

internal class TvPlayerEngine(
    private val context: Context,
    private val view: PlayerView,
    private val constrained: Boolean,
    private val onFailure: () -> Unit,
) {
    val speech = LightweightSpeechBuffer(maxPcmFrames = 0)
    var player: ExoPlayer? = null
        private set
    var tracks by mutableStateOf(Tracks.EMPTY)
        private set
    var ready by mutableStateOf(false)
        private set
    private var enhancer: LoudnessEnhancer? = null
    private var session: MediaSession? = null
    private var boost = false

    suspend fun prepare(payload: TvPlayback, expectedMinutes: Int, timeoutMs: Long): Boolean {
        release()
        speech.reset()
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(6_000, if (constrained) 18_000 else 40_000, 350, 1_000)
            .setTargetBufferBytes((if (constrained) 14 else 38) * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val p = ExoPlayer.Builder(context, LightweightSpeechRenderersFactory(context, speech).setEnableDecoderFallback(true))
            .setLoadControl(load)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .build()
        player = p
        val prepared = CompletableDeferred<Boolean>()
        var frame = false
        var restored = false
        fun checkReady() {
            if (prepared.isCompleted || p.playbackState != Player.STATE_READY) return
            val expected = expectedMinutes * 60_000L
            val wrongDuration = expected > 0 && p.duration > 0 &&
                kotlin.math.abs(p.duration - expected) > maxOf(180_000L, expected * 35 / 100)
            val noVideo = !p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
            val noAudio = payload.originalLanguage !in setOf("", "und", "zxx", "xx") &&
                !p.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
            if (wrongDuration || noVideo || noAudio) prepared.complete(false)
            else if (frame) prepared.complete(true)
        }
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (p !== player) return
                frame = true
                checkReady()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (p !== player) return
                if (playbackState == Player.STATE_ENDED) prepared.complete(false)
                checkReady()
            }
            override fun onTracksChanged(value: Tracks) {
                if (p !== player) return
                tracks = value
                if (!restored && value.groups.isNotEmpty()) {
                    restored = true
                    p.restoreTrack(C.TRACK_TYPE_AUDIO, payload.audio)
                    p.restoreTrack(C.TRACK_TYPE_TEXT, payload.embeddedSubtitle)
                }
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (p === player && boost) setBoost(true)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (p !== player) return
                android.util.Log.w("AliflixTV", error.errorCodeName)
                if (!prepared.complete(false) && ready) view.post { if (p === player) onFailure() }
            }
        })
        view.resizeMode = if (payload.zoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        view.player = p
        p.setTvQuality(payload.lowQuality, constrained)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(payload.audio?.language?.ifBlank { null })
            .setPreferredTextLanguage(payload.embeddedSubtitle?.language?.ifBlank { null })
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, payload.embeddedSubtitle == null)
            .build()
        p.setPlaybackSpeed(payload.speed)
        p.setMediaSource(payload.mediaSource(context), payload.positionMs)
        p.prepare()
        if (withTimeoutOrNull(timeoutMs) { prepared.await() } != true || p.playerError != null) return false
        ready = true
        setBoost(payload.boostAudio)
        session = runCatching { MediaSession.Builder(context, p).build() }.getOrNull()
        return true
    }

    fun setBoost(enabled: Boolean) {
        boost = enabled
        runCatching { enhancer?.release() }
        enhancer = null
        val id = player?.audioSessionId ?: return
        if (enabled && id > 0) runCatching {
            enhancer = LoudnessEnhancer(id)
            enhancer?.setTargetGain(600)
            enhancer?.enabled = true
        }
    }

    fun release() {
        ready = false
        val previous = player
        player = null
        tracks = Tracks.EMPTY
        setBoost(false)
        session?.release()
        session = null
        view.player = null
        previous?.release()
    }
}
