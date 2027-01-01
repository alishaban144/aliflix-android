package com.aliflix.app.player

import android.content.Context
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Layer-2 Multilingual Whisper ASR + Cross-Lingual Reference Bridge for "Sync With Audio".
 *
 * Supports Arabic (ar), English (en), German (de), and automatic multilingual fallback:
 * 1. Slices contiguous speech-heavy PCM windows via [dialogueRecoverySamples].
 * 2. Sends bounded 16 kHz mono PCM16 WAV clips (4–20 s) to `/v3/subtitles/audio-timing`
 *    with an ISO-639-1 `?language=` hint when known.
 * 3. Attempts direct multilingual [DialogueWordAlignment.matchClips] (including multi-clip FPS
 *    drift detection) and falls back to [TranslatedSubtitleSync.match] when subtitles are in a
 *    different language than the spoken audio (e.g. Arabic subtitles on English/German audio).
 */
internal object MultilingualSubtitleAsrSync {
    private val onDeviceMutex = Mutex()
    private val ISO_639_2_TO_1 = mapOf(
        "ara" to "ar",
        "eng" to "en",
        "deu" to "de", "ger" to "de",
        "fra" to "fr", "fre" to "fr",
        "spa" to "es",
        "ita" to "it",
        "por" to "pt", "pob" to "pt",
        "jpn" to "ja",
        "kor" to "ko",
        "zho" to "zh", "chi" to "zh",
        "rus" to "ru",
        "ukr" to "uk",
        "tur" to "tr",
        "hin" to "hi",
        "nld" to "nl", "dut" to "nl",
        "pol" to "pl",
        "swe" to "sv",
        "dan" to "da",
        "nor" to "no",
        "fin" to "fi",
        "ron" to "ro", "rum" to "ro",
        "ces" to "cs", "cze" to "cs",
        "hun" to "hu",
        "ell" to "el", "gre" to "el",
        "heb" to "he",
        "fas" to "fa", "per" to "fa",
        "ind" to "id",
        "tha" to "th",
        "vie" to "vi",
    )

    @Suppress("UNUSED_PARAMETER")
    internal fun whisperLanguageHint(
        audioLanguage: String,
        captionLanguage: String,
        originalLanguage: String,
    ): String? {
        fun normalizeIso1(raw: String): String? {
            val base = raw.trim().lowercase().substringBefore('-').substringBefore('_')
            if (base.isEmpty() || base in setOf("und", "unknown", "mul")) return null
            val mapped = ISO_639_2_TO_1[base] ?: base
            return mapped.takeIf { it.length == 2 && it.all { ch -> ch in 'a'..'z' } }
        }
        // Only hint Whisper when the spoken track or title's original language is known;
        // unlabeled tracks with translated subtitles (e.g. English audio + Arabic subs)
        // must auto-detect rather than forcing the subtitle language.
        return normalizeIso1(audioLanguage)
            ?: normalizeIso1(originalLanguage)
    }

    internal data class ClipTranscript(
        val clip: PlayedDialoguePcm,
        val detectedLanguage: String?,
        val words: List<HeardWord>,
    )

    internal fun explicitAudioIso1(audioLanguage: String): String? {
        val base = audioLanguage.trim().lowercase().substringBefore('-').substringBefore('_')
        if (base.isEmpty() || base in setOf("und", "unknown", "mul")) return null
        val mapped = ISO_639_2_TO_1[base] ?: base
        return mapped.takeIf { it.length == 2 && it.all { ch -> ch in 'a'..'z' } }
    }

    internal fun buildCandidateClips(
        livePcm: PlayedDialoguePcm?,
        probedPcmClips: List<PlayedDialoguePcm>,
        speechWindows: List<SpeechWindow>,
    ): List<PlayedDialoguePcm> {
        fun normalizeClip(clip: PlayedDialoguePcm): PlayedDialoguePcm? {
            if (clip.frames.size < 200) return null
            if (clip.frames.size <= 1_000) return clip
            val trimmed = clip.frames.takeLast(1_000)
            val start = clip.start + (clip.frames.size - trimmed.size) * 0.02
            return PlayedDialoguePcm(start, trimmed)
        }

        val candidates = mutableListOf<PlayedDialoguePcm>()
        livePcm?.let { pcm ->
            val sliced = dialogueRecoverySamples(pcm, speechWindows)
            if (sliced.isNotEmpty()) {
                sliced.mapNotNull(::normalizeClip).forEach { clip ->
                    if (candidates.none { abs(it.start - clip.start) < 6.0 }) {
                        candidates.add(clip)
                    }
                }
            }
            if (candidates.isEmpty() && pcm.frames.size >= 200) {
                normalizeClip(pcm)?.let { candidates.add(it) }
            }
        }
        val normalizedProbe = probedPcmClips.mapNotNull(::normalizeClip).sortedBy { it.start }
        // Spread selection across early, middle, and late anchors so multi-clip ASR detects 25fps drift too.
        val spreadOrder = if (normalizedProbe.size <= 4) {
            normalizedProbe
        } else {
            val picked = linkedSetOf(
                normalizedProbe.first(),
                normalizedProbe[normalizedProbe.size / 3],
                normalizedProbe[(normalizedProbe.size * 2) / 3],
                normalizedProbe.last(),
            )
            (picked + normalizedProbe).toList()
        }
        for (clip in spreadOrder) {
            if (candidates.none { abs(it.start - clip.start) < 6.0 }) {
                candidates.add(clip)
            }
        }
        return candidates.take(6)
    }

    internal suspend fun transcribeParallelClips(
        context: Context,
        clips: List<PlayedDialoguePcm>,
        explicitAudioLanguage: String?,
        fallbackRecognitionLanguage: String?,
        baseUrl: String,
        cancelled: () -> Unit,
    ): List<ClipTranscript> {
        if (clips.isEmpty()) return emptyList()
        val hint = explicitAudioIso1(explicitAudioLanguage.orEmpty())
        val gate = Semaphore(3)
        val onDeviceUnavailable = AtomicBoolean(false)
        val targets = clips.take(5)
        return coroutineScope {
            targets.map { clip ->
                async {
                    gate.withPermit {
                        currentCoroutineContext().ensureActive()
                        cancelled()
                        val wavBytes = dialogueWav(clip, normalizeQuietAudio = true)
                        var json = withTimeoutOrNull(9_500L) {
                            transcribeAudioTimingWav(
                                wavBytes = wavBytes,
                                languageHint = hint,
                                baseUrl = baseUrl,
                            )
                        }
                        var workerWords = json?.let { parseGroqDialogue(it, clip) }.orEmpty()
                        // If a manifest language hint produced zero words (common on mislabeled dubs),
                        // retry once with Whisper auto-detection (no hint) before giving up on the clip.
                        if (hint != null && json != null && workerWords.isEmpty()) {
                            currentCoroutineContext().ensureActive()
                            cancelled()
                            val autoJson = withTimeoutOrNull(8_500L) {
                                transcribeAudioTimingWav(
                                    wavBytes = wavBytes,
                                    languageHint = null,
                                    baseUrl = baseUrl,
                                )
                            }
                            if (autoJson != null) {
                                val autoWords = parseGroqDialogue(autoJson, clip)
                                if (autoWords.isNotEmpty()) {
                                    json = autoJson
                                    workerWords = autoWords
                                }
                            }
                        }
                        val detected = FuzzyTranscriptAligner.whisperLanguageToIso(json?.optString("language")) ?: hint
                        // Only invoke on-device fallback when Worker ASR failed/timed out (json == null),
                        // serialized so Android's single SpeechRecognizer never throws ERROR_RECOGNIZER_BUSY (8).
                        val words = when {
                            workerWords.isNotEmpty() -> workerWords
                            json == null && !onDeviceUnavailable.get() -> onDeviceMutex.withLock {
                                if (onDeviceUnavailable.get()) {
                                    emptyList()
                                } else {
                                    onDeviceFallbackWords(context, fallbackRecognitionLanguage ?: detected, clip)
                                        .also { if (it.isEmpty()) onDeviceUnavailable.set(true) }
                                }
                            }
                            else -> emptyList()
                        }
                        ClipTranscript(clip = clip, detectedLanguage = detected, words = words)
                    }
                }
            }.awaitAll()
        }
    }

    internal suspend fun transcribeAudioTimingWav(
        wavBytes: ByteArray,
        languageHint: String?,
        baseUrl: String,
        authorizationHeader: String? = null,
    ): JSONObject? = withContext(Dispatchers.IO) {
        if (wavBytes.size !in 128_044..640_044) return@withContext null
        val query = languageHint?.takeIf { it.length == 2 }?.let {
            "?language=${URLEncoder.encode(it, "UTF-8")}"
        }.orEmpty()
        val endpoint = "${baseUrl.trimEnd('/')}/v3/subtitles/audio-timing$query"
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Content-Type", "audio/wav")
            authorizationHeader?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Authorization", it) }
            setFixedLengthStreamingMode(wavBytes.size)
        }
        try {
            connection.outputStream.use { it.write(wavBytes) }
            if (connection.responseCode !in 200..299) return@withContext null
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buf = ByteArray(4_096)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    if (bytes.size() + read > 131_072) break
                    bytes.write(buf, 0, read)
                }
            }
            JSONObject(bytes.toString(Charsets.UTF_8.name()))
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    internal suspend fun rescueWithWords(
        cues: List<SubtitleCue>,
        speechWindows: List<SpeechWindow>,
        clips: List<PlayedDialoguePcm>,
        positionSeconds: Double,
        mediaDurationSeconds: Double,
        syncReferences: List<SubtitleSyncReference>,
        cancelled: () -> Unit,
        recognizeClip: suspend (PlayedDialoguePcm) -> List<HeardWord>,
    ): SyncResult? {
        if (cues.size < 4 || clips.isEmpty()) return null
        val ctx = currentCoroutineContext()
        val requireWide = mediaDurationSeconds.isFinite() && mediaDurationSeconds >= 180.0 &&
            clips.size >= 2 && (clips.maxOf { it.start } - clips.minOf { it.start }) >= 45.0
        var matched: SyncResult? = null
        val completedClips = AtomicInteger(0)
        val busyInOnWords = AtomicInteger(0)

        // Run up to 2 parallel ASR requests across our bounded clip snapshot,
        // exiting immediately once a verified match lands or all clips complete.
        coroutineScope {
            val coordinatorJob = launch {
                withTimeoutOrNull(20_000L) {
                    DialogueRecoveryCoordinator.run(
                        samples = { clips },
                        read = { clip ->
                            ctx.ensureActive()
                            cancelled()
                            try {
                                recognizeClip(clip)
                            } finally {
                                completedClips.incrementAndGet()
                            }
                        },
                        onWords = { collected ->
                            busyInOnWords.incrementAndGet()
                            try {
                                ctx.ensureActive()
                                cancelled()
                                val flattened = collected.flatten()
                                val direct = DialogueWordAlignment.matchClips(
                                    cues = cues,
                                    clips = collected,
                                    speech = speechWindows,
                                    recentAfter = (positionSeconds - 180.0).takeIf { positionSeconds.isFinite() },
                                    requireWideClock = requireWide,
                                    candidateRates = SubtitleAudioSyncEngine.STANDARD_RATES,
                                    cancelled = { ctx.ensureActive(); cancelled() },
                                ) ?: if (requireWide) {
                                    // Fallback to constant offset if wide drift clips couldn't agree across the whole runtime yet.
                                    DialogueWordAlignment.matchClips(
                                        cues = cues,
                                        clips = collected,
                                        speech = speechWindows,
                                        recentAfter = (positionSeconds - 180.0).takeIf { positionSeconds.isFinite() },
                                        requireWideClock = false,
                                        candidateRates = listOf(1.0),
                                        cancelled = { ctx.ensureActive(); cancelled() },
                                    )
                                } else null
                                if (direct != null) {
                                    matched = SyncResult(
                                        status = SyncStatus.SYNCED,
                                        correction = direct,
                                        reason = "asr_direct_${if (abs(direct.rate - 1.0) > 0.0002) "drift" else "offset"}",
                                        windowsUsed = collected.size,
                                        agreeingWindows = collected.size,
                                        score = direct.confidence,
                                        psr = 6.0,
                                        margin = 0.25,
                                    )
                                    return@run
                                }
                                for (ref in syncReferences) {
                                    val bridged = TranslatedSubtitleSync.match(
                                        reference = ref,
                                        heard = flattened,
                                        history = flattened,
                                        audio = speechWindows,
                                        position = positionSeconds.takeIf { it.isFinite() } ?: 0.0,
                                        recentAfter = ((positionSeconds.takeIf { it.isFinite() } ?: 0.0) - 180.0),
                                        cancelled = { ctx.ensureActive(); cancelled() },
                                        independentClips = collected,
                                    )
                                    if (bridged != null) {
                                        matched = SyncResult(
                                            status = SyncStatus.SYNCED,
                                            correction = bridged,
                                            reason = "asr_translated_bridge",
                                            windowsUsed = collected.size,
                                            agreeingWindows = collected.size,
                                            score = bridged.confidence,
                                            psr = 6.0,
                                            margin = 0.25,
                                        )
                                        return@run
                                    }
                                }
                            } finally {
                                busyInOnWords.decrementAndGet()
                            }
                        },
                        requestTimeoutMs = 9_000,
                        parallelism = 2,
                    )
                }
            }
            // Terminate cleanly once a match lands or every clip in this snapshot completes.
            while (coordinatorJob.isActive &&
                matched == null &&
                (completedClips.get() < clips.size || busyInOnWords.get() > 0)
            ) {
                delay(25)
            }
            if (matched != null || completedClips.get() >= clips.size) {
                coordinatorJob.cancel()
            }
        }
        return matched
    }

    internal suspend fun onDeviceFallbackWords(
        context: Context,
        language: String?,
        pcm: PlayedDialoguePcm,
    ): List<HeardWord> {
        if (android.os.Build.VERSION.SDK_INT < 34 || language.isNullOrBlank()) return emptyList()
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        return runCatching { PlayedDialogueRecognition.recognize(context, language, pcm) }.getOrDefault(emptyList())
    }
}
