@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.abs

/**
 * Speech probabilities on the playback clock. A zero PCM capacity keeps
 * only the compact acoustic evidence needed for on-device alignment.
 */
class LightweightSpeechBuffer(
    private val maxPcmFrames: Int = 6_050, // ~121 s @ 20 ms
) {
    private val lock = Any()
    private val spectralVad = SpectralSpeechDetector()
    private val evidence = TreeMap<Int, ByteArray>() // 20 s blocks @ 50 Hz
    private val pcm16k = ArrayDeque<ShortArray>()
    private var pcmStartFrame = 0L
    private var currentSampleRate = 48_000
    private var currentChannels = 2
    private var currentEncoding = C.ENCODING_PCM_16BIT
    private var cursorUs = 0L
    private var phase8 = 0
    private var phase16 = 0
    private var downSampleAccum = 0.0
    private var downSampleCount = 0
    private val block8k = ShortArray(160) // 20 ms @ 8 kHz
    private var block8kFill = 0
    private val block16k = ShortArray(320) // 20 ms @ 16 kHz
    private var block16kFill = 0
    private var asrAccum = 0.0
    private var asrCount = 0
    @Volatile var generation = 0L
        private set

    fun configure(format: Format) {
        synchronized(lock) {
            currentSampleRate = if (format.sampleRate > 0) format.sampleRate else 48_000
            currentChannels = if (format.channelCount > 0) format.channelCount else 2
            currentEncoding = format.pcmEncoding
        }
    }

    fun discontinuity(positionUs: Long) {
        synchronized(lock) {
            generation++
            cursorUs = if (positionUs >= 0L) positionUs else 0L
            block8kFill = 0
            block16kFill = 0
            phase8 = 0
            phase16 = 0
            downSampleAccum = 0.0
            downSampleCount = 0
            asrAccum = 0.0
            asrCount = 0
            pcm16k.clear()
            pcmStartFrame = if (positionUs >= 0L) positionUs / 20_000L else 0L
        }
    }

    fun reset() {
        synchronized(lock) {
            discontinuity(0)
            evidence.clear()
            spectralVad.reset()
        }
    }

    fun onPcm(buffer: ByteBuffer, presentationTimeUs: Long) {
        if (!buffer.hasRemaining()) return
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        synchronized(lock) {
            if (cursorUs == 0L && presentationTimeUs >= 0L) {
                cursorUs = presentationTimeUs
                pcmStartFrame = presentationTimeUs / 20_000L
            } else if (presentationTimeUs >= 0L && abs(presentationTimeUs - cursorUs) > 250_000L) {
                discontinuity(presentationTimeUs)
            }
            if (currentEncoding != C.ENCODING_PCM_16BIT && currentEncoding != C.ENCODING_PCM_FLOAT) return
            val sr = currentSampleRate.coerceAtLeast(8_000)
            val ch = currentChannels.coerceAtLeast(1)
            val bytesPerSample = if (currentEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
            val frameSize = bytesPerSample * ch
            while (dup.remaining() >= frameSize) {
                val mono = when (ch) {
                    1 -> readSample(dup, currentEncoding)
                    2, 3, 4 -> {
                        val fl = readSample(dup, currentEncoding)
                        val fr = readSample(dup, currentEncoding)
                        repeat(ch - 2) { readSample(dup, currentEncoding) }
                        (fl + fr) * 0.5
                    }
                    else -> {
                        val fl = readSample(dup, currentEncoding)
                        val fr = readSample(dup, currentEncoding)
                        val fc = readSample(dup, currentEncoding)
                        repeat(ch - 3) { readSample(dup, currentEncoding) }
                        0.60 * fc + 0.20 * fl + 0.20 * fr
                    }
                }
                downSampleAccum += mono
                downSampleCount++
                phase8 += 8_000
                if (phase8 >= sr) {
                    phase8 -= sr
                    val sample = (downSampleAccum / downSampleCount).coerceIn(-1.0, 1.0)
                    block8k[block8kFill++] = (sample * 32767.0).toInt().toShort()
                    downSampleAccum = 0.0
                    downSampleCount = 0
                    if (block8kFill == block8k.size) {
                        val prob = spectralVad.speechProbability(block8k)
                        val frameIdx = (cursorUs / 20_000L).toInt().coerceAtLeast(0)
                        val blockIdx = frameIdx / 1000
                        val offsetInBlock = frameIdx % 1000
                        val arr = evidence.getOrPut(blockIdx) { ByteArray(1000) { -1 } }
                        arr[offsetInBlock] = (prob * 100f).toInt().coerceIn(0, 100).toByte()
                        cursorUs += 20_000L
                        block8kFill = 0
                    }
                }
                if (maxPcmFrames <= 0) continue
                asrAccum += mono
                asrCount++
                phase16 += minOf(16_000, sr)
                if (phase16 >= sr) {
                    phase16 -= sr
                    val sample = (asrAccum / asrCount).coerceIn(-1.0, 1.0)
                    block16k[block16kFill++] = (sample * 32767.0).toInt().toShort()
                    asrAccum = 0.0
                    asrCount = 0
                    if (block16kFill == block16k.size) {
                        pcm16k.addLast(block16k.copyOf())
                        while (pcm16k.size > maxPcmFrames) {
                            pcm16k.removeFirst()
                            pcmStartFrame++
                        }
                        block16kFill = 0
                    }
                }
            }
        }
    }

    private fun readSample(buf: ByteBuffer, encoding: Int): Double =
        if (encoding == C.ENCODING_PCM_FLOAT) buf.float.toDouble().coerceIn(-1.0, 1.0)
        else buf.short.toDouble() / 32768.0

    fun speechWindows(maxBlocks: Int = Int.MAX_VALUE): List<SpeechWindow> {
        require(maxBlocks > 0)
        // Copy compact samples under the lock. Expanding them on the audio thread
        // or holding the lock during a full-film scan can interrupt playback.
        val snapshot = synchronized(lock) {
            val skip = (evidence.size - maxBlocks).coerceAtLeast(0)
            val keepFirst = if (skip > 0) maxBlocks / 3 else 0
            evidence.entries.mapIndexedNotNull { index, entry ->
                if (index < keepFirst || index >= skip + keepFirst) entry.key to entry.value.copyOf() else null
            }
        }
        if (snapshot.isEmpty()) return emptyList()
        val out = mutableListOf<SpeechWindow>()
        var currentStart = -1
        val currentValues = mutableListOf<Double>()
        fun flush() {
            if (currentValues.size >= 50) {
                out += SpeechWindow(currentStart * 0.02, currentValues.toDoubleArray())
            }
            currentStart = -1
            currentValues.clear()
        }
        var lastIdx = -2
        for ((blockIdx, bytes) in snapshot) {
            for (i in bytes.indices) {
                val b = bytes[i].toInt()
                if (b < 0) continue
                val frameIdx = blockIdx * 1000 + i
                if (currentStart >= 0 && frameIdx - lastIdx > 5) flush()
                if (currentStart < 0) currentStart = frameIdx
                while (currentStart + currentValues.size < frameIdx) currentValues += 0.0
                currentValues += b / 100.0
                lastIdx = frameIdx
            }
        }
        flush()
        return out
    }

    /** Returns up to [maxSeconds] of the most recent 16 kHz mono PCM WAV plus its start time in seconds. */
    fun recentWavClip(maxSeconds: Double = 14.0): Pair<Double, ByteArray>? = synchronized(lock) {
        val frames = pcm16k.size
        if (frames < 200) return null // >= 4 s
        val take = frames.coerceAtMost((maxSeconds * 50.0).toInt())
        val skip = frames - take
        val startSec = (pcmStartFrame + skip) * 0.02
        val samples = ShortArray(take * 320)
        var pos = 0
        for (i in skip until frames) {
            val f = pcm16k[i]
            f.copyInto(samples, pos)
            pos += f.size
        }
        startSec to encodeWavPcm16(samples, 16_000)
    }

    fun sliceWavClip(startSeconds: Double, durationSeconds: Double = 14.0): Pair<Double, ByteArray>? = synchronized(lock) {
        val frames = pcm16k.size
        if (frames < 200) return null
        val wantStart = (startSeconds * 50.0).toLong()
        val take = (durationSeconds * 50.0).toInt().coerceIn(200, 950)
        val relStart = (wantStart - pcmStartFrame).toInt().coerceIn(0, (frames - 200).coerceAtLeast(0))
        val actualTake = take.coerceAtMost(frames - relStart)
        if (actualTake < 200) return null
        val samples = ShortArray(actualTake * 320)
        var pos = 0
        for (i in relStart until relStart + actualTake) {
            val f = pcm16k[i]
            f.copyInto(samples, pos)
            pos += f.size
        }
        ((pcmStartFrame + relStart) * 0.02) to encodeWavPcm16(samples, 16_000)
    }
}

fun encodeWavPcm16(samples: ShortArray, sampleRate: Int): ByteArray {
    // Peak-normalize quiet clips up to 4x so Whisper hears soft dialogue clearly.
    var peak = 0
    for (s in samples) {
        val a = abs(s.toInt())
        if (a > peak) peak = a
    }
    val gain = if (peak in 300..8_000) (22_000.0 / peak).coerceAtMost(4.0) else 1.0
    val dataLen = samples.size * 2
    val out = ByteArrayOutputStream(44 + dataLen)
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray(Charsets.US_ASCII))
    header.putInt(36 + dataLen)
    header.put("WAVE".toByteArray(Charsets.US_ASCII))
    header.put("fmt ".toByteArray(Charsets.US_ASCII))
    header.putInt(16)
    header.putShort(1) // PCM
    header.putShort(1) // mono
    header.putInt(sampleRate)
    header.putInt(sampleRate * 2)
    header.putShort(2)
    header.putShort(16)
    header.put("data".toByteArray(Charsets.US_ASCII))
    header.putInt(dataLen)
    out.write(header.array())
    val pcm = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
    for (s in samples) {
        val v = (s * gain).toInt().coerceIn(-32768, 32767).toShort()
        pcm.putShort(v)
    }
    out.write(pcm.array())
    return out.toByteArray()
}

class LightweightSpeechCaptureSink(
    delegate: AudioSink,
    private val buffer: LightweightSpeechBuffer,
    private val canDecode: (Format) -> Boolean = { format ->
        runCatching {
            MediaCodecUtil.getDecoderInfos(format.sampleMimeType.orEmpty(), false, false).isNotEmpty()
        }.getOrDefault(false)
    },
) : ForwardingAudioSink(delegate) {
    private var format = Format.Builder().build()
    private var offsetUs = 0L
    private var capturedBuffer: ByteBuffer? = null
    private var capturedPts = C.TIME_UNSET

    // Force platform PCM decode on HDMI TVs when a decoder exists so TV always has PCM for Sync With Audio.
    private fun needsDecoder(format: Format) = format.sampleMimeType != MimeTypes.AUDIO_RAW && canDecode(format)
    override fun supportsFormat(format: Format) = !needsDecoder(format) && super.supportsFormat(format)
    override fun getFormatSupport(format: Format) =
        if (!needsDecoder(format)) super.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW || needsDecoder(format))
            AudioOffloadSupport.DEFAULT_UNSUPPORTED
        else super.getFormatOffloadSupport(format)

    override fun configure(config: AudioSink.AudioSinkConfig) {
        super.configure(config)
        if (format.sampleRate != config.format.sampleRate ||
            format.channelCount != config.format.channelCount ||
            format.pcmEncoding != config.format.pcmEncoding
        ) {
            buffer.discontinuity(-1L)
        }
        format = config.format
        buffer.configure(config.format)
    }

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        if (offsetUs != outputStreamOffsetUs) {
            capturedBuffer = null
            capturedPts = C.TIME_UNSET
            buffer.discontinuity(-1L)
        }
        offsetUs = outputStreamOffsetUs
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun handleDiscontinuity() {
        capturedBuffer = null
        capturedPts = C.TIME_UNSET
        buffer.discontinuity(-1L)
        super.handleDiscontinuity()
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW &&
            (capturedBuffer !== buffer || capturedPts != presentationTimeUs)
        ) {
            capturedBuffer = buffer
            capturedPts = presentationTimeUs
            val mediaPtsUs = if (presentationTimeUs != C.TIME_UNSET) {
                (presentationTimeUs - offsetUs).coerceAtLeast(0L)
            } else -1L
            this.buffer.onPcm(buffer.duplicate(), mediaPtsUs)
        }
        val consumed = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (consumed) capturedBuffer = null
        return consumed
    }

    override fun flush() {
        capturedBuffer = null
        capturedPts = C.TIME_UNSET
        buffer.discontinuity(-1L)
        super.flush()
    }

    override fun reset() {
        capturedBuffer = null
        capturedPts = C.TIME_UNSET
        buffer.discontinuity(-1L)
        super.reset()
    }
}

class LightweightSpeechRenderersFactory(
    context: Context,
    private val speechBuffer: LightweightSpeechBuffer,
    private val disableAudioTrackPlaybackParams: Boolean = false,
) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = LightweightSpeechCaptureSink(
        super.buildAudioSink(
            context,
            enableFloatOutput,
            enableAudioTrackPlaybackParams && !disableAudioTrackPlaybackParams,
        )!!,
        speechBuffer,
    )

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
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
            audioSink, eventHandler, eventListener, out,
        )
    }
}
