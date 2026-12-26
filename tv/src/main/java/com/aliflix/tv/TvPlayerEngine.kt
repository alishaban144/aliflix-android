@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.media.audiofx.AudioEffect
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal data class TvTrackOption(val group: Tracks.Group, val index: Int, val label: String) {
    val selected get() = group.isTrackSelected(index)
    val format get() = group.getTrackFormat(index)
}

internal data class TvVideoQualityOption(val height: Int, val label: String)

internal fun Tracks.videoQualityOptions(): List<TvVideoQualityOption> =
    groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        .flatMap { group ->
            (0 until group.length)
                .filter { group.isTrackSupported(it) }
                .map { group.getTrackFormat(it).height }
                .filter { it > 0 }
        }
        .distinct()
        .sortedDescending()
        .map { h ->
            val label = when {
                h >= 2100 -> "2160p"
                h >= 1400 -> "1440p"
                h >= 1000 -> "1080p"
                h >= 700 -> "720p"
                h >= 460 -> "480p"
                h >= 340 -> "360p"
                else -> "${h}p"
            }
            TvVideoQualityOption(h, label)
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

internal fun Player.setTvQuality(low: Boolean, constrained: Boolean, exactHeight: Int? = null) {
    val params = trackSelectionParameters.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        .clearVideoSizeConstraints()
    when {
        exactHeight != null && exactHeight > 0 -> {
            val match = currentTracks.groups
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }
                .filter { (g, i) -> g.getTrackFormat(i).height == exactHeight }
                .maxByOrNull { (g, i) -> g.getTrackFormat(i).bitrate }
            if (match != null) {
                params.setOverrideForType(TrackSelectionOverride(match.first.mediaTrackGroup, match.second))
            } else {
                params.setMaxVideoSize(Int.MAX_VALUE, exactHeight)
            }
        }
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
    // Bounded PCM16 ring (~30s = 0.96 MB on constrained TVs, ~60s = 1.9 MB on modern TVs)
    // enables full Whisper ASR + cross-lingual reference sync directly on TV.
    val speech = LightweightSpeechBuffer(maxPcmFrames = if (constrained) 1_500 else 3_000)
    var player: ExoPlayer? = null
        private set
    var tracks by mutableStateOf(Tracks.EMPTY)
        private set
    var ready by mutableStateOf(false)
        private set
    var selectedVideoHeight by mutableStateOf<Int?>(null)
        private set
    private var enhancer: LoudnessEnhancer? = null
    private var session: MediaSession? = null
    private var boost = false

    suspend fun prepare(payload: TvPlayback, expectedMinutes: Int, timeoutMs: Long): Boolean {
        release()
        speech.reset()
        selectedVideoHeight = null
        // Wait briefly for SurfaceView attachment before calling prepare so API 30 MediaCodec binds cleanly.
        var attachWait = 0L
        while (!view.isAttachedToWindow && attachWait < 600L) {
            delay(16L)
            attachWait += 16L
        }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(6_000, if (constrained) 18_000 else 40_000, 350, 1_000)
            .setTargetBufferBytes((if (constrained) 14 else 38) * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val p = ExoPlayer.Builder(context, LightweightSpeechRenderersFactory(context, speech).setEnableDecoderFallback(true))
            .setLoadControl(load)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = p
        val prepared = CompletableDeferred<Boolean>()
        var frame = false
        var decodedSize = false
        var restored = false
        var gracePosted = false
        fun checkReady() {
            if (prepared.isCompleted || p !== player || p.playbackState != Player.STATE_READY) return
            val expected = expectedMinutes * 60_000L
            val wrongDuration = expected > 0 && p.duration > 0 &&
                kotlin.math.abs(p.duration - expected) > maxOf(180_000L, expected * 35 / 100)
            val noVideo = !p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
            val noAudio = payload.originalLanguage !in setOf("", "und", "zxx", "xx") &&
                !p.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
            if (wrongDuration || noVideo || noAudio) {
                prepared.complete(false)
            } else if (frame) {
                prepared.complete(true)
            } else if (decodedSize && !gracePosted) {
                gracePosted = true
                view.postDelayed({
                    if (!prepared.isCompleted && p === player && p.playbackState == Player.STATE_READY && p.playerError == null) {
                        prepared.complete(true)
                    }
                }, 1_200L)
            }
        }
        try {
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (p !== player) return
                    frame = true
                    checkReady()
                }
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (p !== player) return
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        decodedSize = true
                        checkReady()
                    }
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
            val ok = withTimeoutOrNull(timeoutMs) { prepared.await() } == true && p.playerError == null
            if (!ok) {
                release()
                return false
            }
            ready = true
            setBoost(payload.boostAudio)
            session = runCatching {
                MediaSession.Builder(context, p).setId("aliflix-tv-${sessionSeq.incrementAndGet()}").build()
            }.getOrNull()
            return true
        } catch (t: Throwable) {
            release()
            throw t
        }
    }

    fun selectVideoResolution(height: Int?, lowQuality: Boolean) {
        selectedVideoHeight = height
        player?.setTvQuality(lowQuality && height == null, constrained, exactHeight = height)
    }

    fun setBoost(enabled: Boolean) {
        boost = enabled
        enhancer?.let {
            runCatching { it.enabled = false }
            runCatching { it.release() }
        }
        enhancer = null
        val id = player?.audioSessionId ?: return
        if (enabled && id > 0) runCatching {
            val effect = LoudnessEnhancer(id)
            try {
                if (effect.setEnabled(false) == AudioEffect.SUCCESS) {
                    effect.setTargetGain(TARGET_GAIN_MB)
                    if (effect.setEnabled(true) == AudioEffect.SUCCESS && effect.enabled && effect.hasControl()) {
                        enhancer = effect
                        return@runCatching
                    }
                }
                effect.release()
            } catch (t: Throwable) {
                runCatching { effect.release() }
                throw t
            }
        }
    }

    fun release() {
        ready = false
        selectedVideoHeight = null
        val previous = player
        player = null
        tracks = Tracks.EMPTY
        setBoost(false)
        session?.release()
        session = null
        view.player = null
        previous?.release()
    }

    private companion object {
        const val TARGET_GAIN_MB = 954
        val sessionSeq = AtomicInteger(0)
    }
}
