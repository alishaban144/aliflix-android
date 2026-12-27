@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.content.Context
import android.media.audiofx.AudioEffect
import android.media.audiofx.LoudnessEnhancer
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.LightweightSpeechRenderersFactory
import com.aliflix.app.player.SubtitleCue
import com.aliflix.tv.playback.languageMatches
import com.aliflix.tvlink.TvPlayback
import com.aliflix.tvlink.TvTrack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

internal fun audioCodecScore(format: Format, constrained: Boolean): Int {
    val mime = format.sampleMimeType.orEmpty().lowercase(Locale.ROOT)
    val codecScore = when {
        mime == MimeTypes.AUDIO_AAC || mime.startsWith("mp4a") -> 40
        mime == MimeTypes.AUDIO_OPUS || mime == MimeTypes.AUDIO_VORBIS ||
            mime == MimeTypes.AUDIO_FLAC || mime == MimeTypes.AUDIO_MPEG -> 35
        mime == MimeTypes.AUDIO_AC3 || mime == MimeTypes.AUDIO_E_AC3 || mime == MimeTypes.AUDIO_E_AC3_JOC -> 25
        mime == MimeTypes.AUDIO_DTS || mime == MimeTypes.AUDIO_DTS_HD || mime == MimeTypes.AUDIO_DTS_EXPRESS -> 10
        mime == MimeTypes.AUDIO_TRUEHD -> -100
        else -> 15
    }
    val channelScore = if (constrained && format.channelCount in 1..2) 8 else if (format.channelCount in 1..2) 3 else 0
    return codecScore + channelScore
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
    private val onFailure: (PlaybackException) -> Unit,
    private val onEmbeddedCues: (Boolean) -> Unit = {},
) {
    // Keep ~30 s of compact 16 kHz mono PCM16 (~960 KB) for live Whisper Sync With Audio.
    var speech = LightweightSpeechBuffer(maxPcmFrames = 1_500)
        private set
    private var generation = 0L
    private var activePayload: TvPlayback? = null
    var player: ExoPlayer? = null
        private set
    var tracks by mutableStateOf(Tracks.EMPTY)
        private set
    var ready by mutableStateOf(false)
        private set
    var selectedVideoHeight by mutableStateOf<Int?>(null)
        private set
    @Volatile var lastEmbeddedCueText: String = ""
        private set
    @Volatile var lastVideoFrameAtMs: Long = 0L
        private set
    private val embeddedCueLock = Any()
    private val embeddedCueHistory = ArrayDeque<SubtitleCue>(64)
    private var enhancer: LoudnessEnhancer? = null

    fun clearEmbeddedCueHistory() {
        synchronized(embeddedCueLock) { embeddedCueHistory.clear() }
    }

    fun snapshotEmbeddedCues(): List<SubtitleCue> = synchronized(embeddedCueLock) {
        embeddedCueHistory.toList()
    }
    private var session: MediaSession? = null
    private var boost = false

    suspend fun prepare(
        payload: TvPlayback,
        expectedMinutes: Int,
        timeoutMs: Long,
        autoPlay: Boolean = false,
    ): Boolean {
        release()
        val owner = generation
        activePayload = payload
        speech = LightweightSpeechBuffer(maxPcmFrames = 1_500)
        selectedVideoHeight = null
        // Wait briefly for SurfaceView attachment before calling prepare so API 30 MediaCodec binds cleanly.
        var attachWait = 0L
        while (!view.isAttachedToWindow && attachWait < 600L) {
            delay(16L)
            attachWait += 16L
        }
        currentCoroutineContext().ensureActive()
        if (generation != owner) return false
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (constrained) 15_000 else 20_000,
                if (constrained) 28_000 else 50_000,
                1_500,
                3_500,
            )
            .setTargetBufferBytes((if (constrained) 20 else 42) * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val p = ExoPlayer.Builder(
            context,
            LightweightSpeechRenderersFactory(
                context,
                speech,
                disableAudioTrackPlaybackParams = constrained,
            ).setEnableDecoderFallback(true),
        )
            .setLoadControl(load)
            .setBandwidthMeter(sharedBandwidthMeter(context, constrained))
            .setAudioAttributes(audioAttrs, true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // HDMI-CEC/EDID micro-blips can broadcast AUDIO_BECOMING_NOISY and pause TV playback abruptly.
            .setHandleAudioBecomingNoisy(false)
            .build()
        lastVideoFrameAtMs = android.os.SystemClock.elapsedRealtime()
        p.setVideoFrameMetadataListener { _, _, _, _ ->
            lastVideoFrameAtMs = android.os.SystemClock.elapsedRealtime()
        }
        player = p
        val prepared = CompletableDeferred<Boolean>()
        var frame = false
        var restored = false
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
                if (autoPlay) p.playWhenReady = true
                prepared.complete(true)
            }
        }
        try {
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
                override fun onCues(cueGroup: CueGroup) {
                    if (p !== player) return
                    val posSec = p.currentPosition.coerceAtLeast(0L) / 1000.0
                    val text = cueGroup.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }.joinToString(" / ")
                    synchronized(embeddedCueLock) {
                        val last = embeddedCueHistory.lastOrNull()
                        if (last != null && kotlin.math.abs(posSec - last.startSeconds) > 20.0) {
                            embeddedCueHistory.clear()
                        }
                        if (text.isEmpty()) {
                            val prev = embeddedCueHistory.removeLastOrNull()
                            if (prev != null) {
                                val clampedEnd = posSec.coerceIn(prev.startSeconds + 0.3, prev.startSeconds + 6.0)
                                embeddedCueHistory.addLast(prev.copy(endSeconds = clampedEnd))
                            }
                        } else {
                            val prev = embeddedCueHistory.lastOrNull()
                            if (prev != null && prev.text != text) {
                                embeddedCueHistory.removeLast()
                                val clampedEnd = posSec.coerceIn(prev.startSeconds + 0.3, prev.startSeconds + 6.0)
                                embeddedCueHistory.addLast(prev.copy(endSeconds = clampedEnd))
                            }
                            if (prev?.text != text) {
                                embeddedCueHistory.addLast(SubtitleCue(posSec, posSec + 3.0, text))
                                while (embeddedCueHistory.size > 60) embeddedCueHistory.removeFirst()
                            }
                        }
                    }
                    if (text.isNotEmpty()) {
                        lastEmbeddedCueText = text.take(120)
                        onEmbeddedCues(true)
                    }
                }
                override fun onTracksChanged(value: Tracks) {
                    if (p !== player) return
                    tracks = value
                    if (!restored && value.groups.isNotEmpty()) {
                        restored = true
                        if (payload.audio != null) {
                            p.restoreTrack(C.TRACK_TYPE_AUDIO, payload.audio)
                        } else {
                            val audioOpts = value.options(C.TRACK_TYPE_AUDIO)
                            val targetLang = payload.originalLanguage.takeIf { it.isNotBlank() }
                            val matchingLang = if (targetLang != null) {
                                audioOpts.filter { languageMatches(it.format.language.orEmpty(), targetLang) }
                            } else emptyList()
                            val pool = matchingLang.ifEmpty { audioOpts }
                            // Always prefer PCM-decodable codecs (AAC > AC3/EAC3 > DTS), never TrueHD on TV.
                            val best = pool.maxByOrNull { audioCodecScore(it.format, constrained) }
                            if (best != null && !best.selected) {
                                p.chooseTrack(C.TRACK_TYPE_AUDIO, best)
                            }
                        }
                        p.restoreTrack(C.TRACK_TYPE_TEXT, payload.embeddedSubtitle)
                    }
                }
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    if (p === player && boost) setBoost(true)
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (p !== player) return
                    android.util.Log.w("AliflixTV", "player_error=${error.errorCodeName} http=${error.errorCode}")
                    if (!prepared.complete(false) && ready) view.post { if (p === player) onFailure(error) }
                }
            })
            view.resizeMode = if (payload.zoom) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
            if (android.os.Build.VERSION.SDK_INT == 34) {
                view.setEnableComposeSurfaceSyncWorkaround(true)
            }
            view.player = p
            view.subtitleView?.apply {
                setApplyEmbeddedStyles(false)
                setApplyEmbeddedFontSizes(false)
                setBottomPaddingFraction(subtitleBottomPadding(0, false))
            }
            p.setTvQuality(payload.lowQuality, constrained)
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguage(payload.audio?.language?.ifBlank { null } ?: payload.originalLanguage.ifBlank { null })
                .setPreferredTextLanguage(payload.embeddedSubtitle?.language?.ifBlank { null })
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, payload.embeddedSubtitle == null)
                .build()
            p.setPlaybackSpeed(payload.speed)
            p.setMediaSource(payload.mediaSource(context), payload.positionMs)
            p.prepare()
            val result = withTimeoutOrNull(timeoutMs) { prepared.await() }
            // On slow decoders, a populated buffer or an active video track
            // distinguishes a slow first frame from a dead connection.
            val ok = result == true || (result == null && p === player &&
                (p.totalBufferedDuration > 0L || p.videoSize.width > 0) &&
                withTimeoutOrNull(3_500L) { prepared.await() } == true)
            currentCoroutineContext().ensureActive()
            if (p !== player) return false
            if (!ok || p.playerError != null) {
                android.util.Log.i("AliflixTV", "Preparation stopped state=${p.playbackState} bufferedMs=${p.totalBufferedDuration} frame=$frame")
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
            if (p === player) release()
            throw t
        }
    }

    /** Full codec teardown + socket-pool eviction after a stall, frozen frame, decoder glitch, or premature EOF. */
    fun softRestart(positionMs: Long, stepDownQuality: Boolean): Boolean {
        val p = player ?: return false
        val payload = activePayload ?: return false
        com.aliflix.tv.playback.TvPlaybackHttp.evictStreamingConnections()
        if (stepDownQuality) {
            val currentMax = selectedVideoHeight
            val targetMax = when {
                currentMax == null || currentMax > 720 -> 720
                currentMax > 480 -> 480
                else -> currentMax
            }
            selectVideoResolution(targetMax, targetMax <= 480)
        }
        return runCatching {
            lastVideoFrameAtMs = android.os.SystemClock.elapsedRealtime()
            p.stop()
            p.clearMediaItems()
            p.setMediaSource(payload.mediaSource(context), positionMs.coerceAtLeast(0L))
            p.prepare()
            p.playWhenReady = true
            true
        }.getOrDefault(false)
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
        generation++
        ready = false
        activePayload = null
        selectedVideoHeight = null
        lastEmbeddedCueText = ""
        lastVideoFrameAtMs = 0L
        clearEmbeddedCueHistory()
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
        @Volatile private var bandwidthMeter: DefaultBandwidthMeter? = null

        fun sharedBandwidthMeter(context: Context, constrained: Boolean): DefaultBandwidthMeter =
            bandwidthMeter ?: synchronized(this) {
                bandwidthMeter ?: DefaultBandwidthMeter.Builder(context.applicationContext)
                    .setInitialBitrateEstimate(if (constrained) 450_000L else 1_500_000L)
                    .build()
                    .also { bandwidthMeter = it }
            }
    }
}
