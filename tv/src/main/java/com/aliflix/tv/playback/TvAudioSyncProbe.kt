@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv.playback

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.SubtitleCue
import com.aliflix.tv.mediaSource
import com.aliflix.tvlink.TvPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Lightweight audio-only side probe for TV Whisper sync.
 *
 * Follows the battle-tested `OfflineSpeechAnalysis.ScanAudioSink` + `MultiWindowAudioProbe`
 * contract:
 * - Keeps `DefaultRenderersFactory` video renderers so muxed HLS periods expose audio tracks,
 *   while disabling `C.TRACK_TYPE_VIDEO` and `C.TRACK_TYPE_TEXT` before `prepare()` so no hardware
 *   video decoder is ever allocated on 907 MB RAM TVs.
 * - Selects software-only audio decoders first (`c2.android.*` / `OMX.google.*` / `softwareOnly`),
 *   falling back to hardware audio decoders only for AC3/EAC3/DTS.
 * - Uses `AudioSink.CURRENT_POSITION_NOT_SET` and horizon backpressure inside [SilentPcmCaptureSink]
 *   with setter no-ops so no second hardware `AudioTrack` or audio focus is ever claimed.
 */
internal object TvAudioSyncProbe {
    data class CapturedClip(
        val startSeconds: Double,
        val durationSeconds: Double,
        val wavBytes: ByteArray,
    )

    /** Picks 3 widely-separated dialogue-rich anchor timestamps across Act 1, Act 2, and Act 3. */
    fun planDialogueAnchors(
        cues: List<SubtitleCue>,
        durationSeconds: Double,
        currentPositionSeconds: Double,
        maxAnchors: Int = 3,
    ): List<Double> {
        val valid = cues.filter {
            it.startSeconds.isFinite() && it.endSeconds.isFinite() &&
                it.endSeconds > it.startSeconds && it.text.any(Char::isLetterOrDigit)
        }
        val dur = durationSeconds.takeIf { it.isFinite() && it > 30.0 }
            ?: valid.lastOrNull()?.endSeconds?.plus(10.0)
            ?: 120.0
        val targets = mutableListOf<Double>()

        fun pickNear(targetSec: Double, minGap: Double = 35.0): Double? {
            var bestStart: Double? = null
            var bestScore = 0
            for (c in valid) {
                if (c.startSeconds < 12.0 || c.startSeconds > dur - 18.0) continue
                if (abs(c.startSeconds - targetSec) > 65.0) continue
                if (targets.any { abs(it - c.startSeconds) < minGap }) continue
                val count = valid.count { it.startSeconds in c.startSeconds..(c.startSeconds + 14.0) }
                if (count > bestScore) {
                    bestScore = count
                    bestStart = (c.startSeconds - 1.5).coerceAtLeast(0.0)
                }
            }
            return bestStart
        }

        val desiredFractions = listOf(0.16, 0.48, 0.76)
        val minActGap = (dur * 0.14).coerceIn(35.0, 180.0)
        for (frac in desiredFractions) {
            if (targets.size >= maxAnchors) break
            pickNear((dur * frac).coerceIn(30.0, dur - 25.0), minGap = minActGap)?.let { targets += it }
        }
        if (targets.size < maxAnchors && currentPositionSeconds.isFinite() && currentPositionSeconds >= 18.0 && currentPositionSeconds < dur - 25.0) {
            pickNear(currentPositionSeconds, minGap = 25.0)?.let { targets += it }
        }
        if (targets.isEmpty() && valid.isNotEmpty()) {
            val firstCue = valid.firstOrNull { it.startSeconds >= 15.0 && it.startSeconds < dur - 25.0 }
                ?: valid.first()
            targets += (firstCue.startSeconds - 1.5).coerceAtLeast(0.0)
        }
        return targets.distinct().sorted().take(maxAnchors)
    }

    suspend fun captureClips(
        context: Context,
        payload: TvPlayback,
        anchorsSeconds: List<Double>,
        clipDurationSeconds: Double = 11.0,
        perClipTimeoutMs: Long = 8_000L,
    ): List<CapturedClip> {
        if (anchorsSeconds.isEmpty() || payload.stream.url.isBlank()) return emptyList()
        android.util.Log.i(
            "AliflixTvSync",
            "probe_start anchors=[${anchorsSeconds.joinToString(",") { "%.0fs".format(it) }}]",
        )
        val captured = mutableListOf<CapturedClip>()
        val probeBuffer = LightweightSpeechBuffer(maxPcmFrames = 800)
        val captureEnabled = AtomicBoolean(false)
        lateinit var silentSink: SilentPcmCaptureSink
        val probePlayer = withContext(Dispatchers.Main.immediate) {
            val factory = SoftwareOnlySilentRenderersFactory(
                context = context.applicationContext,
                speechBuffer = probeBuffer,
                captureEnabled = captureEnabled::get,
                onSinkCreated = { silentSink = it },
            )
            val load = DefaultLoadControl.Builder()
                .setBufferDurationsMs(1_000, 4_000, 250, 500)
                .build()
            ExoPlayer.Builder(context.applicationContext, factory)
                .setLoadControl(load)
                .setAudioAttributes(AudioAttributes.DEFAULT, false)
                .setHandleAudioBecomingNoisy(false)
                .build()
                .apply {
                    volume = 0f
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .setPreferredAudioLanguage(payload.audio?.language?.ifBlank { null } ?: payload.originalLanguage.ifBlank { null })
                        .build()
                }
        }
        try {
            val firstAnchor = anchorsSeconds.first()
            withContext(Dispatchers.Main.immediate) {
                probePlayer.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        android.util.Log.i(
                            "AliflixTvSync",
                            "probe_state=$playbackState bufMs=${probePlayer.totalBufferedDuration} tracks=${probePlayer.currentTracks.groups.size}",
                        )
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        android.util.Log.w("AliflixTvSync", "probe_error=${error.errorCodeName} msg=${error.message}")
                    }
                })
                probePlayer.addAnalyticsListener(object : AnalyticsListener {
                    override fun onLoadError(
                        eventTime: AnalyticsListener.EventTime,
                        loadEventInfo: LoadEventInfo,
                        mediaLoadData: MediaLoadData,
                        error: IOException,
                        wasCanceled: Boolean,
                    ) {
                        if (!wasCanceled) {
                            android.util.Log.w(
                                "AliflixTvSync",
                                "probe_load_err type=${mediaLoadData.dataType} err=${error.javaClass.simpleName}:${error.message}",
                            )
                        }
                    }
                })
                probePlayer.setMediaSource(
                    payload.mediaSource(context.applicationContext),
                    (firstAnchor * 1000.0).toLong().coerceAtLeast(0L),
                )
                probePlayer.prepare()
            }

            // Wait up to 12 s for audio tracks to appear in the manifest/extractor.
            val trackDeadline = SystemClock.elapsedRealtime() + 12_000L
            var hasAudioTrack = false
            var trackError = false
            while (SystemClock.elapsedRealtime() < trackDeadline) {
                currentCoroutineContext().ensureActive()
                val (ready, err) = withContext(Dispatchers.Main.immediate) {
                    val groups = probePlayer.currentTracks.groups
                    val audioGroups = groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    val pErr = probePlayer.playerError
                    if (audioGroups.isNotEmpty()) {
                        val summary = groups.joinToString(",") { g ->
                            val f = g.getTrackFormat(0)
                            "t=${g.type}:sel=${g.isSelected}:sup=${g.isSupported}:lang=${f.language}:mime=${f.sampleMimeType}"
                        }
                        android.util.Log.i("AliflixTvSync", "probe_tracks [$summary]")
                        val preferred = (payload.audio?.language?.ifBlank { null } ?: payload.originalLanguage.ifBlank { null })?.lowercase()
                        val candidates = audioGroups.flatMap { g -> (0 until g.length).map { i -> g to i } }
                        val picked = candidates.firstOrNull { (g, i) ->
                            val l = g.getTrackFormat(i).language?.lowercase().orEmpty()
                            preferred != null && l.startsWith(preferred) && g.isTrackSupported(i)
                        } ?: candidates.firstOrNull { (g, i) ->
                            val l = g.getTrackFormat(i).language?.lowercase().orEmpty()
                            preferred != null && l.startsWith(preferred)
                        } ?: candidates.firstOrNull { (g, i) -> g.isTrackSupported(i) }
                            ?: candidates.firstOrNull()
                        if (picked != null && !picked.first.isTrackSelected(picked.second)) {
                            val pickedFmt = picked.first.getTrackFormat(picked.second)
                            android.util.Log.i("AliflixTvSync", "probe_pick lang=${pickedFmt.language} mime=${pickedFmt.sampleMimeType}")
                            probePlayer.trackSelectionParameters = probePlayer.trackSelectionParameters.buildUpon()
                                .setOverrideForType(TrackSelectionOverride(picked.first.mediaTrackGroup, picked.second))
                                .build()
                        }
                    }
                    audioGroups.isNotEmpty() to (pErr != null)
                }
                if (err) {
                    trackError = true
                    break
                }
                if (ready) {
                    hasAudioTrack = true
                    break
                }
                delay(50L)
            }
            if (!hasAudioTrack) {
                val summary = withContext(Dispatchers.Main.immediate) {
                    probePlayer.currentTracks.groups.joinToString(",") { g ->
                        val f = g.getTrackFormat(0)
                        "t=${g.type}:sel=${g.isSelected}:sup=${g.isSupported}:lang=${f.language}:mime=${f.sampleMimeType}"
                    }
                }
                android.util.Log.w("AliflixTvSync", "probe_not_ready timeoutMs=12000 error=$trackError tracks=[$summary]")
                return emptyList()
            }

            for ((index, anchorSec) in anchorsSeconds.withIndex()) {
                currentCoroutineContext().ensureActive()
                val minSec = (anchorSec - 2.0).coerceAtLeast(0.0)
                val untilSec = anchorSec + clipDurationSeconds + 1.0
                val startMs = (anchorSec * 1000.0).toLong().coerceAtLeast(0L)
                captureEnabled.set(false)
                probeBuffer.reset()
                silentSink.resetDecodedHorizon(nextUntilSeconds = untilSec, nextMinSeconds = minSec)
                if (index > 0) {
                    withContext(Dispatchers.Main.immediate) {
                        probePlayer.seekTo(startMs)
                    }
                    delay(45L)
                }
                captureEnabled.set(true)
                withContext(Dispatchers.Main.immediate) {
                    probePlayer.play()
                }

                val anchorStart = SystemClock.elapsedRealtime()
                var lastDecodedWall = anchorStart
                var lastDecoded = Double.NaN
                var failed = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val (ended, err) = withContext(Dispatchers.Main.immediate) {
                        (probePlayer.playbackState == Player.STATE_ENDED) to (probePlayer.playerError != null)
                    }
                    if (err) {
                        failed = true
                        break
                    }
                    val now = SystemClock.elapsedRealtime()
                    val decoded = silentSink.lastDecodedSeconds
                    if (decoded.isFinite() && decoded != lastDecoded) {
                        lastDecoded = decoded
                        lastDecodedWall = now
                    }
                    val reachedHorizon = decoded.isFinite() && decoded >= untilSec - 0.15
                    val stalled = decoded.isFinite() && now - lastDecodedWall >= 2_500L
                    val timedOut = now - anchorStart >= perClipTimeoutMs
                    if (reachedHorizon || ended || stalled || timedOut) break
                    delay(50L)
                }

                val candidate = probeBuffer.sliceWavClip(anchorSec, clipDurationSeconds)
                    ?: probeBuffer.recentWavClip(clipDurationSeconds)
                android.util.Log.i(
                    "AliflixTvSync",
                    "probe_anchor idx=$index a=${"%.0f".format(anchorSec)}s calls=${silentSink.handleCalls} skipped=${silentSink.skippedBeforeMin} over=${silentSink.stoppedAtMax} first=${"%.1f".format(silentSink.firstMediaSec)} last=${"%.1f".format(silentSink.lastDecodedSeconds)} offUs=${silentSink.lastOffsetUs} mime=${silentSink.lastMime} enc=${silentSink.lastEnc} sr=${silentSink.lastSampleRate} ch=${silentSink.lastChannels} candS=${candidate?.first?.let { "%.1f".format(it) }} candB=${candidate?.second?.size ?: 0}",
                )
                if (candidate != null && candidate.second.size >= 128_044 && abs(candidate.first - anchorSec) <= 30.0) {
                    val actualDur = (candidate.second.size - 44) / 32_000.0
                    captured += CapturedClip(candidate.first, actualDur, candidate.second)
                }
                if (failed) break
            }
            android.util.Log.i(
                "AliflixTvSync",
                "probe_clips count=${captured.size} starts=[${captured.joinToString(",") { "%.0fs".format(it.startSeconds) }}]",
            )
        } finally {
            captureEnabled.set(false)
            withContext(Dispatchers.Main.immediate) {
                runCatching { probePlayer.release() }
            }
        }
        return captured
    }
}

private class SoftwareOnlySilentRenderersFactory(
    context: Context,
    private val speechBuffer: LightweightSpeechBuffer,
    private val captureEnabled: () -> Boolean,
    private val onSinkCreated: (SilentPcmCaptureSink) -> Unit,
) : DefaultRenderersFactory(context) {
    private val softwareOnlySelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        val sw = all.filter { info ->
            info.name.startsWith("c2.android.", ignoreCase = true) ||
                info.name.startsWith("OMX.google.", ignoreCase = true) ||
                (Build.VERSION.SDK_INT >= 29 && info.softwareOnly)
        }
        // Prefer software decoders; only fall back to hardware audio decoders (never video!) for AC3/EAC3/DTS.
        if (sw.isNotEmpty() || !mimeType.startsWith("audio/", ignoreCase = true)) sw else all
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = SilentPcmCaptureSink(
        delegate = DefaultAudioSink.Builder(context).build(),
        buffer = speechBuffer,
        captureEnabled = captureEnabled,
    ).also(onSinkCreated)

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(
            context,
            EXTENSION_RENDERER_MODE_OFF,
            softwareOnlySelector,
            false,
            audioSink,
            eventHandler,
            eventListener,
            out,
        )
    }
}

/**
 * Intercepts decoded PCM16/float buffers straight into [LightweightSpeechBuffer] and discards them
 * immediately without calling into the delegate's `AudioTrack`, matching `OfflineSpeechAnalysis.ScanAudioSink`.
 */
private class SilentPcmCaptureSink(
    delegate: AudioSink,
    private val buffer: LightweightSpeechBuffer,
    private val captureEnabled: () -> Boolean,
) : ForwardingAudioSink(delegate) {
    private var format = Format.Builder().build()
    private var offsetUs = 0L
    private var clock = AudioSink.CURRENT_POSITION_NOT_SET
    private var ended = false

    @Volatile var minMediaSeconds: Double = 0.0
    @Volatile var untilSeconds: Double = Double.POSITIVE_INFINITY
    @Volatile var lastDecodedSeconds: Double = Double.NaN
        private set
    @Volatile var handleCalls: Int = 0
        private set
    @Volatile var skippedBeforeMin: Int = 0
        private set
    @Volatile var stoppedAtMax: Int = 0
        private set
    @Volatile var firstMediaSec: Double = Double.NaN
        private set
    @Volatile var lastOffsetUs: Long = 0L
        private set
    @Volatile var lastMime: String = ""
        private set
    @Volatile var lastEnc: Int = 0
        private set
    @Volatile var lastSampleRate: Int = 0
        private set
    @Volatile var lastChannels: Int = 0
        private set

    fun resetDecodedHorizon(nextUntilSeconds: Double, nextMinSeconds: Double = 0.0) {
        minMediaSeconds = nextMinSeconds.coerceAtLeast(0.0)
        untilSeconds = nextUntilSeconds
        lastDecodedSeconds = Double.NaN
        handleCalls = 0
        skippedBeforeMin = 0
        stoppedAtMax = 0
        firstMediaSec = Double.NaN
        ended = false
    }

    override fun supportsFormat(format: Format): Boolean =
        format.sampleMimeType == MimeTypes.AUDIO_RAW &&
            Util.isEncodingLinearPcm(format.pcmEncoding) &&
            format.channelCount in 1..8 &&
            format.sampleRate in 8_000..192_000

    override fun getFormatSupport(format: Format): Int =
        if (supportsFormat(format)) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        else AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        AudioOffloadSupport.DEFAULT_UNSUPPORTED

    override fun configure(config: AudioSink.AudioSinkConfig) {
        val next = config.format
        if (next.sampleRate != format.sampleRate ||
            next.channelCount != format.channelCount ||
            next.pcmEncoding != format.pcmEncoding
        ) {
            buffer.discontinuity(-1L)
        }
        format = next
        lastMime = next.sampleMimeType.orEmpty()
        lastEnc = next.pcmEncoding
        lastSampleRate = next.sampleRate
        lastChannels = next.channelCount
        ended = false
        buffer.configure(next)
    }

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        offsetUs = outputStreamOffsetUs
        lastOffsetUs = outputStreamOffsetUs
    }

    override fun handleDiscontinuity() = Unit

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (!captureEnabled()) return false
        handleCalls++
        val mediaSec = (presentationTimeUs - offsetUs) / 1_000_000.0
        if (firstMediaSec.isNaN()) firstMediaSec = mediaSec
        if (mediaSec < minMediaSeconds) {
            skippedBeforeMin++
            clock = presentationTimeUs
            buffer.position(buffer.limit())
            return true
        }
        if (mediaSec >= untilSeconds) {
            stoppedAtMax++
            lastDecodedSeconds = mediaSec
            return false
        }
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW && buffer.hasRemaining()) {
            val mediaPtsUs = if (presentationTimeUs != C.TIME_UNSET) {
                (presentationTimeUs - offsetUs).coerceAtLeast(0L)
            } else -1L
            this.buffer.onPcm(buffer.duplicate(), mediaPtsUs)
            lastDecodedSeconds = mediaSec
        }
        clock = presentationTimeUs
        buffer.position(buffer.limit())
        return true
    }

    override fun setAudioSessionId(audioSessionId: Int) = Unit
    override fun setAuxEffectInfo(auxEffectInfo: androidx.media3.common.AuxEffectInfo) = Unit
    override fun enableTunnelingV21() = Unit
    override fun disableTunneling() = Unit
    override fun setPreferredDevice(audioDeviceInfo: android.media.AudioDeviceInfo?) = Unit
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit
    override fun setVolume(volume: Float) = Unit
    override fun setAudioAttributes(audioAttributes: AudioAttributes) = Unit
    override fun setPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) = Unit
    override fun getCurrentPositionUs(sourceEnded: Boolean): Long = clock
    override fun play() = Unit
    override fun pause() = Unit
    override fun playToEndOfStream() { ended = true }
    override fun isEnded(): Boolean = ended
    override fun hasPendingData(): Boolean = clock != AudioSink.CURRENT_POSITION_NOT_SET && !ended
    override fun flush() {
        ended = false
        clock = AudioSink.CURRENT_POSITION_NOT_SET
        buffer.discontinuity(-1L)
    }
    override fun reset() { flush() }
    override fun release() = Unit
}
