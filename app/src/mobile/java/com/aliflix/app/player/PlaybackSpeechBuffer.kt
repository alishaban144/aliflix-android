package com.aliflix.app.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.*
import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal interface PlaybackSpeechDetector : AutoCloseable {
    fun speech(frame: ShortArray): Boolean
}

private class WebRtcPlaybackSpeechDetector : PlaybackSpeechDetector {
    private val vad = VadWebRTC(SampleRate.SAMPLE_RATE_8K, FrameSize.FRAME_SIZE_160, Mode.AGGRESSIVE)
    override fun speech(frame: ShortArray) = vad.isSpeech(frame)
    override fun close() = vad.close()
}

/** Timestamped 20 ms decisions. Sparse 20-second blocks retain up to six hours
 * in at most 1.1 MiB, plus a short compatibility ring and one 320-byte PCM frame.
 * Box-filter resampling preserves 8 kHz timing at 44.1/48/96 kHz across codec buffers.
 * WebRTC's six-band GMM replaces the former loudness/zero-crossing heuristic.
 */
internal class PlaybackSpeechBuffer(
    private val retainDecodedNeuralHistory: Boolean = false,
    private val enableSpectralFallback: Boolean = false,
    private val detectorFactory: () -> PlaybackSpeechDetector = { WebRtcPlaybackSpeechDetector() },
) : AutoCloseable {
    @Volatile internal var debugFrameObserver: ((Double, ShortArray) -> Unit)? = null
    @Volatile internal var dialogueFrameObserver: ((Double, ShortArray, Long, Long, Boolean) -> Unit)? = null
    @Synchronized internal fun continuityEpoch(): Long = boundaryCount
    private val times = DoubleArray(1500)
    private val bits = ByteArray(1500)
    private val frame = ShortArray(160)
    private val dialogueFrame = ShortArray(320)
    private val playedPcm = java.util.ArrayDeque<Pair<Double, ShortArray>>()
    private var dialogueCount = 0
    private var dialogueStart = 0.0
    private var dialoguePhase = 0
    private var dialogueSum = 0.0
    private var dialogueAveraged = 0
    private val evidence = java.util.TreeMap<Int, ByteArray>()
    private val neuralEvidence = java.util.TreeMap<Int, ByteArray>()
    private val spectralEvidence = java.util.TreeMap<Int, ByteArray>()
    private var spectralFallback: SpectralSpeechDetector? = null
    private var neural: NeuralSpeechWorker? = null
    private var boundaryCount = 0L
    private var duplicateFrames = 0L
    private var failure: String? = null
    private var captureNanos = 0L
    private var detector: PlaybackSpeechDetector? = null
    private var detectorFailed = false
    private var head = 0
    private var count = 0
    private var frameCount = 0
    private var frameStart = 0.0
    private var nextDecisionBin: Int? = null
    private var phase = 0
    private var sum = 0.0
    private var averaged = 0
    private var lastTime = Double.NEGATIVE_INFINITY
    @Volatile var generation = 0L
        private set
    @Volatile var decodedFrameCount = 0L
        private set
    @Volatile var unavailable = false
        private set

    @Synchronized fun playedDialoguePcm(position: Double, minFrames: Int = 400): PlayedDialoguePcm? {
        val maxIdleGap = if (minFrames < 400) 30.0 else 1.0
        val rows = playedPcm.filter { it.first >= position - 120 && it.first + .02 <= position + 0.005 }
        if (rows.size < minFrames || rows.last().first < position - maxIdleGap) return null
        return extractResilientPcm(rows, minFrames, allowRepair = minFrames < 400)
    }

    /** Only for an independent silent decoder: explicitly bounded decoded media,
     * including future samples. The visible player's played-only API stays strict. */
    @Synchronized fun decodedDialoguePcm(start: Double, end: Double, minFrames: Int = 200): PlayedDialoguePcm? {
        if (!start.isFinite() || !end.isFinite() || end <= start || end - start > 120.0) return null
        val rows = playedPcm.filter { it.first >= start && it.first + .02 <= end + .001 }
        if (rows.size < minFrames) return null
        return extractResilientPcm(rows, minFrames, allowRepair = true)
    }

    private fun extractResilientPcm(
        rows: List<Pair<Double, ShortArray>>,
        minFrames: Int,
        allowRepair: Boolean,
    ): PlayedDialoguePcm? {
        if (rows.isEmpty()) return null
        val maxStrictGap = 0.003
        if (!allowRepair) {
            if (rows.zipWithNext().any { abs(it.second.first - it.first.first - .02) > maxStrictGap }) return null
            return PlayedDialoguePcm(rows.first().first, rows.map { it.second.copyOf() })
        }
        // Tolerate minor AAC/HLS codec PTS rounding jitter (<= 25 ms) and find the
        // longest contiguous run so a single dropped/jittery frame never discards 20 s of audio.
        val runs = mutableListOf<MutableList<Pair<Double, ShortArray>>>()
        var current = mutableListOf(rows.first())
        for (i in 1 until rows.size) {
            val prev = rows[i - 1]
            val next = rows[i]
            val delta = next.first - prev.first
            val missingFrames = kotlin.math.round((delta - 0.02) / 0.02).toInt()
            when {
                delta >= 0.005 && abs(delta - 0.02) <= 0.025 -> current.add(next)
                delta > 0.025 && missingFrames in 1..2 && current.size < 950 -> {
                    repeat(missingFrames) { idx ->
                        current.add((prev.first + (idx + 1) * 0.02) to ShortArray(320))
                    }
                    current.add(next)
                }
                else -> {
                    runs.add(current)
                    current = mutableListOf(next)
                }
            }
        }
        runs.add(current)
        val best = runs.maxByOrNull { it.size } ?: return null
        if (best.size < minFrames) return null
        return PlayedDialoguePcm(best.first().first, best.map { it.second.copyOf() })
    }

    @Synchronized fun reset() {
        playedPcm.clear()
        evidence.clear(); neuralEvidence.clear(); spectralEvidence.clear(); spectralFallback?.reset()
        boundaryCount++; duplicateFrames = 0; failure = null; captureNanos = 0
        head = 0; count = 0; lastTime = Double.NEGATIVE_INFINITY
        decodedFrameCount = 0; clearPartialFrame(); closeDetector(); detectorFailed = false; unavailable = false; generation++
    }
    private fun clearPartialFrame() {
        frameCount = 0; phase = 0; sum = 0.0; averaged = 0; nextDecisionBin = null
        dialogueCount = 0; dialoguePhase = 0; dialogueSum = 0.0; dialogueAveraged = 0
    }
    private fun closeDetector() { runCatching { detector?.close() }; detector = null }
    @Synchronized override fun close() { neural?.close(); neural = null; spectralFallback?.close(); spectralFallback = null; reset(); unavailable = true }

    @Synchronized fun enableNeural(context: Context) {
        if (neural == null) neural = NeuralSpeechWorker(context, ::acceptNeural)
    }
    @Synchronized internal fun acceptNeural(start: Double, probability: Float, token: Long, boundary: Long) {
        // Independent scanners never change their selected soundtrack. A later
        // segment boundary must not erase valid in-flight earlier measurements.
        // The visible player retains its original strict continuity fence.
        if (token != generation || boundary > boundaryCount || boundary < 0 ||
            (!retainDecodedNeuralHistory && boundary != boundaryCount)) return
        // Assign each 20 ms bin by its midpoint inside the observed 32 ms
        // inference interval. Never round both endpoints and fabricate a gap.
        val first = ceil((start - .01) * SPEECH_HZ - 1e-7).toInt()
        val end = ceil((start + .032 - .01) * SPEECH_HZ - 1e-7).toInt()
        for (bin in first until end) if (bin in 0 until 21600 * SPEECH_HZ) {
            neuralEvidence.getOrPut(bin / 1000) { ByteArray(1000) { -1 } }[bin % 1000] =
                (probability * 100).roundToInt().coerceIn(0, 100).toByte()
        }
    }
    fun awaitNeuralCapacity() = neural?.awaitCapacity()
    fun awaitNeuralReady() = neural?.awaitReady()
    fun awaitNeuralIdle(timeoutMs: Long = 3000L) = neural?.awaitIdle(timeoutMs)

    /** Flush/seek changes decoder continuity, not the identity of the soundtrack. */
    @Synchronized fun discontinuity() {
        head = 0; count = 0; lastTime = Double.NEGATIVE_INFINITY
        playedPcm.clear(); clearPartialFrame(); closeDetector(); spectralFallback?.reset(); boundaryCount++
    }

    @Synchronized fun diagnostics(): String = "generation=$generation,frames=$decodedFrameCount,blocks=${evidence.size}," +
        "boundaries=$boundaryCount,duplicates=$duplicateFrames,unavailable=$unavailable,reason=$failure,captureMs=${captureNanos / 1_000_000},${neural?.diagnostics()}"

    fun windows(positionSeconds: Double = Double.POSITIVE_INFINITY, limit: Int = Int.MAX_VALUE): List<SpeechWindow> {
        // Copy compact bytes under the capture monitor; expand/inspect evidence
        // outside it so a long-film validation never holds up the PCM renderer.
        val snapshot = synchronized(this) {
            fun known(source: java.util.TreeMap<Int, ByteArray>) = source.entries.filter { (block, values) ->
                block * 20.0 + 20 <= positionSeconds && values.none { it < 0 }
            }
            val preferred = if (neural?.ready == true) known(neuralEvidence) else emptyList()
            val useNeural = neural?.ready == true && (preferred.size >= 3 || neural?.dropped == 0L)
            val entries = if (useNeural) preferred else known(evidence)
            entries.map { it.key to it.value.copyOf() } to useNeural
        }
            val threshold = if (snapshot.second) 50 else 1
            val candidates = snapshot.first.filter { (_, values) ->
                if (limit == Int.MAX_VALUE) true else {
                    val voiced = values.count { it >= threshold }
                    voiced in 80..920 && (1 until values.size).count { (values[it] >= threshold) != (values[it - 1] >= threshold) } >= 6
                }
            }
            val selected = if (candidates.size <= limit) candidates else (0 until limit).map { i ->
                candidates[i * (candidates.size - 1) / (limit - 1).coerceAtLeast(1)]
            }
            return selected.map { (block, values) ->
            val start = block * 20.0
                SpeechWindow(start, DoubleArray(values.size) { if (values[it] >= threshold) 1.0 else 0.0 })
            }
    }

    /** Expose every contiguous observed run, including the current partial block.
     * A missing inference must not hide the other nineteen seconds of a block.
     * Keep detectors separate: combining their differing hangover policies would
     * introduce artificial speech boundaries. No seek gap or decode-ahead is filled.
     */
    fun quickWindows(positionSeconds: Double = Double.POSITIVE_INFINITY): List<SpeechWindow> {
        val snapshot = synchronized(this) {
            evidence.entries.map { it.key to it.value.copyOf() } to
                neuralEvidence.entries.map { it.key to it.value.copyOf() }
        }
        fun runs(entries: List<Pair<Int, ByteArray>>, threshold: Int): List<SpeechWindow> {
            val result = mutableListOf<SpeechWindow>()
            val values = mutableListOf<Double>()
            var start = -1; var previous = -2
            fun finish() {
                if (values.size >= 6 * SPEECH_HZ)
                    result.add(SpeechWindow(start.toDouble() / SPEECH_HZ, values.toDoubleArray()))
                values.clear(); start = -1
            }
            for ((block, bytes) in entries) for (i in bytes.indices) {
                val bin = block * 1000 + i
                if ((bin + 1).toDouble() / SPEECH_HZ > positionSeconds) break
                if (bytes[i] < 0 || bin != previous + 1) finish()
                if (bytes[i] >= 0) {
                    if (start < 0) start = bin
                    values.add(if (bytes[i] >= threshold) 1.0 else 0.0)
                }
                previous = bin
            }
            finish()
            return result
        }
        val neuralRuns = runs(snapshot.second, 50)
        // Neural startup can leave a short leading hole. Use it as soon as it
        // provides independent evidence, otherwise retain complete WebRTC runs.
        return if (neuralRuns.sumOf { it.speech.size } >= 18 * SPEECH_HZ) neuralRuns else runs(snapshot.first, 1)
    }

    /**
     * Expose continuous soft speech probabilities [0.0..1.0] for SubtitleAudioSyncEngine.
     * Bridges isolated 1-2 bin (<= 40 ms) queue holes linearly so transient decode bursts never
     * fragment a 20-second window, while preserving real seek gaps as distinct runs.
     */
    fun softSpeechWindows(
        positionSeconds: Double = Double.POSITIVE_INFINITY,
        minRunSeconds: Double = 5.0,
    ): List<SpeechWindow> {
        val (webrtcSnap, neuralSnap, spectralSnap) = synchronized(this) {
            Triple(
                evidence.entries.map { it.key to it.value.copyOf() },
                neuralEvidence.entries.map { it.key to it.value.copyOf() },
                spectralEvidence.entries.map { it.key to it.value.copyOf() },
            )
        }
        val minBins = (minRunSeconds * SPEECH_HZ).roundToInt().coerceAtLeast(SPEECH_HZ)
        fun collectRuns(entries: List<Pair<Int, ByteArray>>, binaryScale: Boolean): List<SpeechWindow> {
            val result = mutableListOf<SpeechWindow>()
            val values = mutableListOf<Double>()
            var startBin = -1
            var prevKnownBin = -10
            var prevKnownVal = 0.0
            fun finish() {
                if (values.size >= minBins) {
                    result.add(SpeechWindow(startBin.toDouble() / SPEECH_HZ, values.toDoubleArray()))
                }
                values.clear()
                startBin = -1
                prevKnownBin = -10
            }
            for ((block, bytes) in entries) {
                for (i in bytes.indices) {
                    val bin = block * 1000 + i
                    if ((bin + 1).toDouble() / SPEECH_HZ > positionSeconds) break
                    val raw = bytes[i]
                    if (raw < 0) continue
                    val value = if (binaryScale) (if (raw >= 1) 1.0 else 0.0) else (raw / 100.0).coerceIn(0.0, 1.0)
                    val gap = bin - prevKnownBin - 1
                    when {
                        startBin < 0 -> {
                            startBin = bin
                            values.add(value)
                        }
                        gap == 0 -> values.add(value)
                        gap in 1..4 -> {
                            // Bridge isolated 20-80 ms frame drop (1-2 Silero 32 ms chunks) linearly without inventing silence.
                            for (step in 1..gap) {
                                val t = step.toDouble() / (gap + 1.0)
                                values.add(prevKnownVal * (1.0 - t) + value * t)
                            }
                            values.add(value)
                        }
                        else -> {
                            finish()
                            startBin = bin
                            values.add(value)
                        }
                    }
                    prevKnownBin = bin
                    prevKnownVal = value
                }
            }
            finish()
            return result
        }

        val neuralRuns = collectRuns(neuralSnap, binaryScale = false)
        val neuralTotal = neuralRuns.sumOf { it.speech.size }
        if (neuralTotal >= 10 * SPEECH_HZ) return neuralRuns
        val webrtcRuns = collectRuns(webrtcSnap, binaryScale = true)
        if (webrtcRuns.sumOf { it.speech.size } > neuralTotal) return webrtcRuns
        if (neuralTotal > 0) return neuralRuns
        return collectRuns(spectralSnap, binaryScale = false)
    }

    fun recentWindow(positionSeconds: Double): SpeechWindow? {
        if (!positionSeconds.isFinite() || positionSeconds < 0) return null
        val run = quickWindows(positionSeconds).lastOrNull() ?: return null
        val end = run.start + run.speech.size.toDouble() / SPEECH_HZ
        if (positionSeconds - end > 1.0) return null
        val first = (run.speech.size - 30 * SPEECH_HZ).coerceAtLeast(0)
        val bits = run.speech.copyOfRange(first, run.speech.size)
        if (bits.size < 18 * SPEECH_HZ) return null
        return SpeechWindow(run.start + first.toDouble() / SPEECH_HZ, bits)
    }

    @Synchronized fun pcm(buffer: ByteBuffer, format: Format, pts: Long, offset: Long) {
        if (unavailable && neural?.ready != true && !enableSpectralFallback) return
        if (pts == C.TIME_UNSET || format.sampleRate !in 8000..192000 || format.channelCount !in 1..8) {
            failure = "invalid_pcm_clock_or_format"; return
        }
        val started = System.nanoTime()
        val width = when (format.pcmEncoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> { failure = "unsupported_pcm_${format.pcmEncoding}"; return }
        }
        val input = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val bytesPerFrame = format.channelCount * width
        val declaredStart = subtitleMediaSeconds(pts, offset, 0, format.sampleRate)
        val expectedStart = lastTime + 1.0 / format.sampleRate
        // Codec PTS is quantised independently of sample counts (e.g. 44.1 kHz AAC 23.22 ms
        // frames / HLS segment rounding). Absorb <= 20 ms jitter cleanly while keeping real seeks separate.
        val batchStart = if (lastTime.isFinite() && abs(declaredStart - expectedStart) <= .020) expectedStart else declaredStart
        var sourceFrame = 0
        val channelSamples = DoubleArray(format.channelCount)
        try {
            while (input.remaining() >= bytesPerFrame) {
                val time = batchStart + sourceFrame++ / format.sampleRate.toDouble()
                if (time <= lastTime) { duplicateFrames++; input.position(input.position() + bytesPerFrame); continue }
                if (lastTime.isFinite() && abs(time - lastTime - 1.0 / format.sampleRate) > .050) {
                    // A seek/discontinuity is a boundary, never fabricated silent audio.
                    playedPcm.clear(); clearPartialFrame(); closeDetector(); spectralFallback?.reset(); boundaryCount++
                }
                lastTime = time
                repeat(format.channelCount) { channel ->
                    channelSamples[channel] = when (format.pcmEncoding) {
                        C.ENCODING_PCM_8BIT -> ((input.get().toInt() and 255) - 128) / 128.0
                        C.ENCODING_PCM_16BIT -> input.short / 32768.0
                        C.ENCODING_PCM_24BIT -> ((input.get().toInt() and 255) or
                            ((input.get().toInt() and 255) shl 8) or (input.get().toInt() shl 16)) / 8388608.0
                        C.ENCODING_PCM_32BIT -> input.int / 2147483648.0
                        else -> input.float.toDouble().takeIf(Double::isFinite) ?: 0.0
                    }
                }
                val x = downmixSpeechMono(channelSamples, format.channelCount)
                // Word decoding retains the original signal's 16 kHz bandwidth;
                // the existing 8 kHz speech detectors and audible PCM are unchanged.
                // Retain PCM independently of Android's optional recognizer.
                // Groq recovery must also work on phones without its local model.
                run {
                    dialogueSum += x; dialogueAveraged++; dialoguePhase += 16000
                    while (dialoguePhase >= format.sampleRate) {
                        dialoguePhase -= format.sampleRate
                        val sample = (dialogueSum / dialogueAveraged.coerceAtLeast(1) * 32767).toInt().coerceIn(-32768, 32767).toShort()
                        if (dialogueCount == 0) dialogueStart = time - (dialogueAveraged - 1.0) / format.sampleRate
                        dialogueFrame[dialogueCount++] = sample
                        if (dialogueCount == dialogueFrame.size) {
                            playedPcm.addLast(dialogueStart to dialogueFrame.copyOf())
                            // A user can tap during music immediately after a
                            // conversation. Retain bounded, already played context
                            // for recovery; a seek still clears this ring.
                            while (playedPcm.size > 6050) playedPcm.removeFirst()
                            dialogueFrameObserver?.invoke(dialogueStart, dialogueFrame, generation, boundaryCount, bits[head] == 1.toByte())
                            dialogueCount = 0
                        }
                    }
                    dialogueSum = 0.0; dialogueAveraged = 0
                }
                sum += x; averaged++; phase += 8000
                if (phase >= format.sampleRate) {
                    phase -= format.sampleRate
                    if (frameCount == 0) frameStart = time - (averaged - 1.0) / format.sampleRate
                    frame[frameCount++] = (sum / averaged * 32767).toInt().coerceIn(-32768, 32767).toShort()
                    sum = 0.0; averaged = 0
                    if (frameCount == frame.size) {
                        if (com.aliflix.app.BuildConfig.DEBUG) debugFrameObserver?.invoke(frameStart, frame.copyOf())
                        times[head] = frameStart
                        neural?.offer(frame, frameStart, generation, boundaryCount)
                        bits[head] = try {
                            if (detectorFailed) -1 else {
                                val vad = detector ?: detectorFactory().also { detector = it }
                                if (vad.speech(frame)) 1 else 0
                            }
                        } catch (error: Exception) { detectorFailure(error.javaClass.simpleName) }
                        catch (error: LinkageError) { detectorFailure(error.javaClass.simpleName) }
                        // Unknown bins stay -1, never fabricated silence. Round the
                        // frame start once; codec PTS quantisation must not drift.
                        // Quantise once per decoder continuity, then count frames.
                        // Rounding each timestamp independently at a half-bin
                        // phase alternates ties due to floating-point noise,
                        // producing duplicates and permanent unknown holes.
                        val bin = nextDecisionBin ?: (frameStart * SPEECH_HZ).roundToInt()
                        nextDecisionBin = bin + 1
                        if (bin in 0 until 21600 * SPEECH_HZ) {
                            val block = evidence.getOrPut(bin / 1000) { ByteArray(1000) { -1 } }
                            block[bin % 1000] = bits[head]
                            if (enableSpectralFallback && (detectorFailed || neural?.ready != true)) {
                                val spec = spectralFallback ?: SpectralSpeechDetector().also { spectralFallback = it }
                                val prob = spec.speechProbability(frame)
                                val sBlock = spectralEvidence.getOrPut(bin / 1000) { ByteArray(1000) { -1 } }
                                sBlock[bin % 1000] = (prob * 100f).roundToInt().coerceIn(0, 100).toByte()
                            }
                        }
                        head = (head + 1) % times.size; count = min(count + 1, times.size)
                        decodedFrameCount++
                        frameCount = 0
                    }
                }
            }
        } catch (error: Exception) { failCapture(error.javaClass.simpleName) }
        catch (error: LinkageError) { failCapture(error.javaClass.simpleName) } // Capture failure must never stop playback.
        finally { captureNanos += System.nanoTime() - started }
    }
    private fun failCapture(reason: String) { failure = reason; unavailable = true; closeDetector(); clearPartialFrame() }
    private fun detectorFailure(reason: String): Byte {
        detectorFailed = true; failure = "webrtc_$reason"; closeDetector()
        unavailable = neural == null || neural?.failure != null
        return -1
    }
    @Synchronized fun noDecodedPcm() { failCapture("encoded_passthrough_without_decoder") }
    @Synchronized fun decodedPcmAvailable() {
        if (failure == "encoded_passthrough_without_decoder") { unavailable = false; failure = null }
    }

    private data class Snapshot(val times: DoubleArray, val bits: ByteArray)
    @Synchronized private fun snapshot(maxMediaSeconds: Double): Snapshot {
        val t = DoubleArray(count); val b = ByteArray(count)
        var copied = 0
        for (i in 0 until count) {
            val index = (head - count + i + times.size) % times.size
            if (times[index] + .02 > maxMediaSeconds + 1e-6) continue
            t[copied] = times[index]; b[copied++] = bits[index]
        }
        return if (copied == count) Snapshot(t, b) else Snapshot(t.copyOf(copied), b.copyOf(copied))
    }

    /** One contiguous exchange ending at the tap position. Never select older scenes,
     * decode-ahead audio, or bridge a seek. No waiting for additional samples.
     */
    fun currentWindow(positionSeconds: Double): SpeechWindow? {
        if (!positionSeconds.isFinite() || positionSeconds < 0) return null
        val data = snapshot(positionSeconds)
        val end = data.times.lastIndex
        if (end < 0 || positionSeconds - data.times[end] > .25) return null
        var first = end
        while (first > 0 && end - first + 1 < 12 * SPEECH_HZ &&
            abs(data.times[first] - data.times[first - 1] - 1.0 / SPEECH_HZ) < .003) first--
        if (end - first + 1 < 6 * SPEECH_HZ) return null
        // A tap during dialogue should use dialogue now, not a stale earlier line.
        val recentStart = max(first, end - SPEECH_HZ + 1)
        var voiced = 0
        for (i in recentStart..end) voiced += data.bits[i]
        if (voiced < 5) return null
        return SpeechWindow(data.times[first], DoubleArray(end - first + 1) { data.bits[first + it].toDouble() })
    }

}

/**
 * Dialogue-preserving surround downmix:
 * - 1 ch: mono as-is
 * - 2 ch: standard (FL + FR) / 2
 * - 3-4 ch (2.1 / quad): front stereo (FL + FR) / 2 — avoids grabbing LFE or rear-left on channel 2!
 * - >= 5 ch (5.1 / 7.1): center-dominant (0.60*FC + 0.20*FL + 0.20*FR) so center dialogue dominates
 *   while stereo-panned dialogue or quiet-center mixes still survive cleanly.
 */
internal fun downmixSpeechMono(channels: DoubleArray, channelCount: Int): Double = when {
    channelCount <= 0 || channels.isEmpty() -> 0.0
    channelCount == 1 -> channels[0]
    channelCount <= 4 -> (channels[0] + channels[1]) * 0.5
    else -> 0.60 * channels[2] + 0.20 * channels[0] + 0.20 * channels[1]
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SpeechCaptureAudioSink(
    sink: AudioSink,
    private val capture: PlaybackSpeechBuffer,
    private val canDecode: (Format) -> Boolean = { format ->
        runCatching {
            androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(format.sampleMimeType.orEmpty(), false, false).isNotEmpty()
        }.getOrDefault(false)
    },
) : ForwardingAudioSink(sink) {
    private var format = Format.Builder().build()
    private var offset = 0L
    private var capturedBuffer: ByteBuffer? = null
    private var capturedPts = C.TIME_UNSET
    // Encoded passthrough/offload has no PCM to inspect. Select the platform decoder
    // when preparing local playback, never switch or restart the pipeline on a tap.
    private fun needsDecoder(format: Format) = format.sampleMimeType != MimeTypes.AUDIO_RAW && canDecode(format)
    override fun supportsFormat(format: Format) = !needsDecoder(format) && super.supportsFormat(format)
    override fun getFormatSupport(format: Format) = if (!needsDecoder(format))
        super.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport = if (format.sampleMimeType == MimeTypes.AUDIO_RAW || needsDecoder(format))
        AudioOffloadSupport.DEFAULT_UNSUPPORTED else super.getFormatOffloadSupport(format)
    override fun configure(config: AudioSink.AudioSinkConfig) {
        super.configure(config)
        if (format.sampleRate != config.format.sampleRate || format.channelCount != config.format.channelCount || format.pcmEncoding != config.format.pcmEncoding)
            capture.discontinuity()
        format = config.format
        // Some HDMI routes can play formats the phone cannot decode. Preserve
        // their playback; explain missing PCM instead of disabling working audio.
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW) capture.noDecodedPcm()
        else capture.decodedPcmAvailable()
    }
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        if (offset != outputStreamOffsetUs) { capturedBuffer = null; capture.discontinuity() }
        offset = outputStreamOffsetUs; super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }
    override fun handleDiscontinuity() { capturedBuffer = null; capturedPts = C.TIME_UNSET; capture.discontinuity(); super.handleDiscontinuity() }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (capturedBuffer !== buffer || capturedPts != presentationTimeUs) {
            capturedBuffer = buffer; capturedPts = presentationTimeUs
            capture.pcm(buffer, format, presentationTimeUs, offset)
        }
        val consumed = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (consumed) capturedBuffer = null
        return consumed
    }
    override fun flush() { capturedBuffer = null; capturedPts = C.TIME_UNSET; capture.discontinuity(); super.flush() }
    override fun reset() { capturedBuffer = null; capturedPts = C.TIME_UNSET; capture.discontinuity(); super.reset() }
    override fun release() { capture.close(); super.release() }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SpeechCaptureRenderers(context: Context, private val capture: PlaybackSpeechBuffer) : DefaultRenderersFactory(context) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
        SpeechCaptureAudioSink(checkNotNull(super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)), capture)
}
