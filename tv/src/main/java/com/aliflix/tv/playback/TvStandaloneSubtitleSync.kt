package com.aliflix.tv.playback

import android.content.Context
import com.aliflix.app.player.AudioSubtitleCorrection
import com.aliflix.app.player.FuzzyTranscriptAligner
import com.aliflix.app.player.HeardWord
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.SPEECH_HZ
import com.aliflix.app.player.SpeechWindow
import com.aliflix.app.player.SubtitleAudioSyncEngine
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.player.SyncRequest
import com.aliflix.app.player.SyncResult
import com.aliflix.app.player.SyncStatus
import com.aliflix.tv.TvCaptionTrack
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tv.data.rankSubtitles
import com.aliflix.tv.data.subtitleLanguage
import com.aliflix.tvlink.TvPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 4-layer TV subtitle sync engine (replaces the old `AdaptiveSubtitleSynchronizer.matchQuick` path
 * that triggered 168 MB LOS FFT GC pauses on 907 MB Android TVs):
 *
 * - Layer 1: Parallel Whisper ASR clips (live PCM + software-first [TvAudioSyncProbe], polling live
 *   PCM up to 7.5 s when probe yields nothing) -> [FuzzyTranscriptAligner.alignWordsToCues]
 *   (same-language incl. act breaks & FPS drift) OR spoken-language reference verification +
 *   [FuzzyTranscriptAligner.alignSubtitleToReference] (cross-lingual AR / DE / EN / etc.).
 * - Layer 2: Automatic edition-diverse candidate switching (up to 4 alternatives, zero extra ASR)
 *   whenever the active track fails to match OR only achieves a cut/drift/local/high-offset match.
 * - Layer 3: Lightweight [SubtitleAudioSyncEngine.align] fallback on Whisper speech windows or
 *   live spectral VAD windows (never FFT `matchQuick`!).
 * - Layer 4: Persistent [TvSubtitleSyncStore] caching across sessions.
 */
internal object TvStandaloneSubtitleSync {
    private val worker = Dispatchers.Default.limitedParallelism(1)

    data class SyncOutcome(
        val track: TvCaptionTrack,
        val optionId: String?,
        val correction: AudioSubtitleCorrection,
        val mode: String,
        val switched: Boolean,
        val elapsedMs: Long,
        val needsDialogueRecheck: Boolean = false,
    )

    data class WhisperClipResult(
        val startSeconds: Double,
        val durationSeconds: Double,
        val detectedLanguage: String?,
        val words: List<HeardWord>,
    )

    private fun logI(msg: String) {
        try {
            android.util.Log.i("AliflixTvSync", msg)
        } catch (_: RuntimeException) {
            // Unmocked android.util.Log on JVM unit tests.
        }
    }

    private fun logW(msg: String) {
        try {
            android.util.Log.w("AliflixTvSync", msg)
        } catch (_: RuntimeException) {
            // Unmocked android.util.Log on JVM unit tests.
        }
    }

    private suspend fun <T> safeCall(label: String, block: suspend () -> T): T? = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Throwable) {
        logW("sync_cb_err label=$label err=${e.javaClass.simpleName}:${e.message}")
        null
    }

    private fun isCleanLinearMatch(result: SyncResult, minAgreeing: Int): Boolean {
        val corr = result.correction ?: return false
        return result.status == SyncStatus.SYNCED &&
            result.agreeingWindows >= minAgreeing &&
            !result.isLocalSceneOnly &&
            corr.regions.isEmpty() &&
            abs(corr.rate - 1.0) < 0.0002 &&
            abs(corr.offset) <= 15.0
    }

    private fun alignmentScore(result: SyncResult): Double {
        val corr = result.correction ?: return Double.NEGATIVE_INFINITY
        var score = 0.0
        if (corr.regions.isEmpty()) score += 60.0 else score -= 40.0
        if (abs(corr.rate - 1.0) < 0.0002) score += 25.0
        if (!result.isLocalSceneOnly) score += 20.0
        score += result.agreeingWindows.coerceAtMost(5) * 10.0
        score -= abs(corr.offset).coerceAtMost(60.0) * 0.5
        score += corr.confidence * 10.0
        return score
    }

    suspend fun sync(
        context: Context?,
        payload: TvPlayback,
        activeTrack: TvCaptionTrack,
        activeOptionId: String?,
        speech: LightweightSpeechBuffer,
        durationMs: Long,
        currentPositionSeconds: Double,
        audioLanguage: String,
        captionLanguage: String,
        allCandidates: List<TvSubtitleOption>,
        downloadOption: suspend (TvSubtitleOption) -> TvCaptionTrack?,
        transcribeWav: suspend (ByteArray, String?) -> JSONObject?,
        store: TvSubtitleSyncStore?,
        mediaKey: String,
        season: Int,
        episode: Int,
        allowProbe: Boolean = true,
        allowCached: Boolean = true,
        searchLanguage: suspend (String) -> List<TvSubtitleOption> = { emptyList() },
    ): SyncOutcome? = withContext(worker) {
        val startedAt = System.currentTimeMillis()
        val ctx = currentCoroutineContext()
        val audioLang = normalizeIso(audioLanguage).ifBlank { normalizeIso(payload.originalLanguage) }
        val capLang = normalizeIso(captionLanguage).ifBlank { normalizeIso(activeTrack.captions.language) }
        val durationSec = if (durationMs > 0L) durationMs / 1000.0 else activeTrack.cues.lastOrNull()?.endSeconds ?: 0.0
        val activeOpt = activeOptionId?.let { id -> allCandidates.firstOrNull { it.id == id } }

        // Layer 4 (instant hit): reuse persisted verified alignment for this exact release/audio pair.
        if (allowCached && store != null && !activeOptionId.isNullOrBlank()) {
            val cacheKey = store.key(mediaKey, season, episode, activeOptionId, audioLang)
            store.get(cacheKey)?.let { cached ->
                return@withContext SyncOutcome(
                    track = activeTrack,
                    optionId = activeOptionId,
                    correction = cached,
                    mode = "cached_${cached.model}",
                    switched = false,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                )
            }
        }

        // Gather 1–4 WAV clips from live PCM + optional software-first audio probe.
        val clips = mutableListOf<TvAudioSyncProbe.CapturedClip>()
        speech.recentWavClip(12.0)?.let { (startSec, wav) ->
            if (wav.size >= 128_044) {
                clips += TvAudioSyncProbe.CapturedClip(startSec, (wav.size - 44) / 32_000.0, wav)
            }
        }
        val liveSpeechBins = speech.speechWindows(maxBlocks = 6).sumOf { w -> w.speech.count { it >= 0.55 } }
        val liveLooksIntroOrQuiet = clips.isEmpty() ||
            clips.first().startSeconds < 30.0 ||
            liveSpeechBins < 2 * SPEECH_HZ
        val targetProbeAnchors = if (liveLooksIntroOrQuiet) 3 else (3 - clips.size).coerceAtLeast(0)
        val needMoreClips = targetProbeAnchors > 0 && durationSec >= 60.0
        if (allowProbe && context != null && needMoreClips) {
            val existingStarts = clips.map { it.startSeconds }
            val anchors = TvAudioSyncProbe.planDialogueAnchors(
                cues = activeTrack.cues,
                durationSeconds = durationSec,
                currentPositionSeconds = currentPositionSeconds,
                maxAnchors = targetProbeAnchors,
            ).filter { a -> existingStarts.none { abs(it - a) < 25.0 } }
            if (anchors.isNotEmpty()) {
                val probed = try {
                    TvAudioSyncProbe.captureClips(context, payload, anchors, clipDurationSeconds = 11.0)
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    logW("probe_throw=${e.javaClass.simpleName}:${e.message}")
                    emptyList()
                }
                for (p in probed) {
                    if (clips.none { abs(it.startSeconds - p.startSeconds) < 20.0 }) clips += p
                }
            }
        }
        // If probe yielded nothing (e.g. AC3/EAC3/DTS or transient error) and live PCM wasn't full yet,
        // poll live main-player PCM for up to 7.5 s so main-player decoded audio is always captured.
        if (clips.isEmpty()) {
            val pollDeadline = System.currentTimeMillis() + 7_500L
            while (System.currentTimeMillis() < pollDeadline) {
                ctx.ensureActive()
                val live = speech.recentWavClip(12.0)
                if (live != null && live.second.size >= 160_044) {
                    clips += TvAudioSyncProbe.CapturedClip(live.first, (live.second.size - 44) / 32_000.0, live.second)
                    break
                }
                delay(400L)
            }
            if (clips.isEmpty()) {
                speech.recentWavClip(12.0)?.let { (startSec, wav) ->
                    if (wav.size >= 128_044) {
                        clips += TvAudioSyncProbe.CapturedClip(startSec, (wav.size - 44) / 32_000.0, wav)
                    }
                }
            }
        }
        ctx.ensureActive()

        // Layer 1: Parallel Whisper ASR transcription (<= 4 clips, bounded concurrency).
        val asrResults = if (clips.isNotEmpty()) {
            val gate = Semaphore(2)
            coroutineScope {
                clips.take(4).map { clip ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val json = safeCall("transcribe") {
                                transcribeWav(clip.wavBytes, audioLang.ifBlank { null })
                            }
                            val detected = FuzzyTranscriptAligner.whisperLanguageToIso(json?.optString("language"))
                                ?: audioLang.ifBlank { null }
                            val words = json?.let { parseWhisperWords(it, clip.startSeconds, clip.durationSeconds) }.orEmpty()
                            WhisperClipResult(clip.startSeconds, clip.durationSeconds, detected, words)
                        }
                    }
                }.awaitAll()
            }
        } else emptyList()
        ctx.ensureActive()

        val spokenClips = asrResults.filter { it.words.size >= 3 }
        if (spokenClips.isNotEmpty()) {
            logI(
                "whisper_clips=[${spokenClips.joinToString(", ") { "t=${"%.0f".format(it.startSeconds)}s:${it.words.size}w('${it.words.take(5).joinToString(" ") { w -> w.text }}')" }}]",
            )
        } else {
            logW("whisper_empty clipCount=${clips.size} asrCount=${asrResults.size} counts=[${asrResults.joinToString(",") { "${it.words.size}w" }}]")
        }
        val spokenLang = spokenClips.mapNotNull { it.detectedLanguage }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: audioLang

        // 1a + Layer 2: Same-language direct Whisper alignment + edition-diverse candidate switching
        // whenever active track misses OR only yields a cut/drift/local/single-clip/high-offset match.
        val sameLanguage = spokenLang.isBlank() || capLang.isBlank() || spokenLang == capLang
        val requiredLinearWindows = minOf(2, spokenClips.size)
        if (spokenClips.isNotEmpty() && sameLanguage) {
            val directDebug = mutableListOf<String>()
            val directResult = FuzzyTranscriptAligner.alignWordsToCues(
                cues = activeTrack.cues,
                clips = spokenClips.map { it.words },
                currentPositionSeconds = currentPositionSeconds,
                cancelled = { ctx.ensureActive() },
                onDebug = { directDebug += it },
            )?.takeIf { it.status == SyncStatus.SYNCED && it.correction != null }
            if (directResult == null && directDebug.isNotEmpty()) {
                logI("align_diag file=${activeOpt?.fileName} ${directDebug.joinToString(" | ")}")
            }

            if (directResult != null && (
                    isCleanLinearMatch(directResult, requiredLinearWindows) ||
                        (directResult.correction!!.regions.isEmpty() &&
                            abs(directResult.correction!!.rate - 1.0) < 0.0002 &&
                            abs(directResult.correction!!.offset) <= 1.0 &&
                            alignmentScore(directResult) >= 110.0 &&
                            spokenClips.any { it.words.size >= 15 })
                    )
            ) {
                val direct = directResult.correction!!
                activeOptionId?.let { id ->
                    store?.put(store.key(mediaKey, season, episode, id, audioLang), direct)
                }
                return@withContext SyncOutcome(
                    track = activeTrack,
                    optionId = activeOptionId,
                    correction = direct,
                    mode = direct.model.ifBlank { "asr_fuzzy" },
                    switched = false,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                )
            }

            var bestTrack = activeTrack
            var bestOptionId = activeOptionId
            var bestResult = directResult
            var bestScore = directResult?.let(::alignmentScore) ?: Double.NEGATIVE_INFINITY
            var switched = false
            logI("direct_try file=${activeOpt?.fileName} status=${directResult?.status} mode=${directResult?.correction?.model} off=${directResult?.correction?.offset?.let { "%.2f".format(it) }} cuts=${directResult?.correction?.regions?.size ?: 0} score=${"%.1f".format(bestScore)}")

            if (allCandidates.isNotEmpty()) {
                val alternatives = rankSubtitles(allCandidates, capLang, season, episode)
                    .filter { it.id != activeOptionId }
                    .take(5)
                for (option in alternatives) {
                    ctx.ensureActive()
                    val altTrack = safeCall("download_alt:${option.fileName}") { downloadOption(option) } ?: continue
                    val altResult = FuzzyTranscriptAligner.alignWordsToCues(
                        cues = altTrack.cues,
                        clips = spokenClips.map { it.words },
                        currentPositionSeconds = currentPositionSeconds,
                        cancelled = { ctx.ensureActive() },
                    )?.takeIf { it.status == SyncStatus.SYNCED && it.correction != null }
                        ?: continue
                    if (altResult.correction!!.regions.isNotEmpty() && bestResult?.correction?.regions?.isEmpty() == true) {
                        continue
                    }
                    val altScore = alignmentScore(altResult)
                    if (isCleanLinearMatch(altResult, requiredLinearWindows) || altScore > bestScore + 1.0) {
                        logI("alt_pick file=${option.fileName} mode=${altResult.correction!!.model} off=${"%.2f".format(altResult.correction!!.offset)} cuts=${altResult.correction!!.regions.size} score=${"%.1f".format(altScore)}")
                        bestTrack = altTrack
                        bestOptionId = option.id
                        bestResult = altResult
                        bestScore = altScore
                        switched = true
                        if (isCleanLinearMatch(altResult, requiredLinearWindows)) break
                    }
                }
            }

            if (bestResult?.correction != null) {
                val corr = bestResult.correction!!
                bestOptionId?.let { id ->
                    store?.put(store.key(mediaKey, season, episode, id, audioLang), corr)
                }
                return@withContext SyncOutcome(
                    track = bestTrack,
                    optionId = bestOptionId,
                    correction = corr,
                    mode = if (switched) "${corr.model.ifBlank { "asr_fuzzy" }}_switched" else corr.model.ifBlank { "asr_fuzzy" },
                    switched = switched,
                    elapsedMs = System.currentTimeMillis() - startedAt,
                )
            }
        }

        // 1b. Cross-lingual reference bridging (e.g. Arabic/German subtitles on English audio):
        // verify a spoken-language reference track via Whisper words, then compose target -> ref -> audio.
        if (spokenClips.isNotEmpty() && spokenLang.isNotBlank() && capLang != spokenLang) {
            val existingWorkerRefs = allCandidates.any {
                subtitleLanguage(it.languageCode) == spokenLang && it.source.equals("worker", ignoreCase = true)
            }
            val mergedRefPool = if (existingWorkerRefs) {
                allCandidates
            } else {
                val fetchedRefs = safeCall("search_ref:$spokenLang") { searchLanguage(spokenLang) }.orEmpty()
                (allCandidates + fetchedRefs).distinctBy { it.directUrl.ifBlank { it.downloadToken }.ifBlank { it.id } }
            }
            val refCandidates = rankSubtitles(mergedRefPool, spokenLang, season, episode).take(6)
            logI("ref_bridge spoken=$spokenLang cap=$capLang refs=${refCandidates.size} clips=${spokenClips.size}")
            for (refOpt in refCandidates) {
                ctx.ensureActive()
                val refTrack = safeCall("download_ref:${refOpt.fileName}") { downloadOption(refOpt) } ?: continue
                val refMatch = FuzzyTranscriptAligner.alignWordsToCues(
                    cues = refTrack.cues,
                    clips = spokenClips.map { it.words },
                    currentPositionSeconds = currentPositionSeconds,
                    cancelled = { ctx.ensureActive() },
                )
                val refToAudio = refMatch?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                if (refToAudio == null) {
                    logI("ref_try ref=${refOpt.fileName} cues=${refTrack.cues.size} status=${refMatch?.status} reason=${refMatch?.reason}")
                    continue
                }
                logI("ref_matched ref=${refOpt.fileName} cues=${refTrack.cues.size} off=${"%.2f".format(refToAudio.offset)} rate=${"%.5f".format(refToAudio.rate)} cuts=${refToAudio.regions.size}")
                val bridged = FuzzyTranscriptAligner.alignSubtitleToReference(
                    targetCues = activeTrack.cues,
                    referenceCues = refTrack.cues,
                    refToAudio = refToAudio,
                    cancelled = { ctx.ensureActive() },
                )?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                if (bridged != null) {
                    logI("ref_bridged target=${activeOpt?.fileName} off=${"%.2f".format(bridged.offset)} rate=${"%.5f".format(bridged.rate)} cuts=${bridged.regions.size}")
                    val targetIsClean = bridged.regions.isEmpty() && abs(bridged.rate - 1.0) < 0.0002 && abs(bridged.offset) <= 15.0
                    if (targetIsClean) {
                        activeOptionId?.let { id ->
                            store?.put(store.key(mediaKey, season, episode, id, audioLang), bridged)
                        }
                        return@withContext SyncOutcome(
                            track = activeTrack,
                            optionId = activeOptionId,
                            correction = bridged,
                            mode = "asr_ref_bridge",
                            switched = false,
                            elapsedMs = System.currentTimeMillis() - startedAt,
                        )
                    }
                    // Active target track has PAL/FPS drift or large shift — check up to 3 alternatives for a clean 1.0x match.
                    val targetAlts = rankSubtitles(allCandidates, capLang, season, episode)
                        .filter { it.id != activeOptionId }
                        .take(3)
                    for (altOpt in targetAlts) {
                        ctx.ensureActive()
                        val altTrack = safeCall("download_target_alt:${altOpt.fileName}") { downloadOption(altOpt) } ?: continue
                        val altBridged = FuzzyTranscriptAligner.alignSubtitleToReference(
                            targetCues = altTrack.cues,
                            referenceCues = refTrack.cues,
                            refToAudio = refToAudio,
                            cancelled = { ctx.ensureActive() },
                        )?.takeIf { it.status == SyncStatus.SYNCED }?.correction ?: continue
                        if (abs(altBridged.rate - 1.0) < 0.0002 && abs(altBridged.offset) <= 5.0) {
                            logI("ref_bridged_switched target=${altOpt.fileName} off=${"%.2f".format(altBridged.offset)} rate=${"%.5f".format(altBridged.rate)}")
                            store?.put(store.key(mediaKey, season, episode, altOpt.id, audioLang), altBridged)
                            return@withContext SyncOutcome(
                                track = altTrack,
                                optionId = altOpt.id,
                                correction = altBridged,
                                mode = "asr_ref_bridge_switched",
                                switched = true,
                                elapsedMs = System.currentTimeMillis() - startedAt,
                            )
                        }
                    }
                    // Keep the rate/offset-corrected active track when no 1.0x alternative exists.
                    activeOptionId?.let { id ->
                        store?.put(store.key(mediaKey, season, episode, id, audioLang), bridged)
                    }
                    return@withContext SyncOutcome(
                        track = activeTrack,
                        optionId = activeOptionId,
                        correction = bridged,
                        mode = "asr_ref_bridge",
                        switched = false,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    )
                }
                val targetAlts = rankSubtitles(allCandidates, capLang, season, episode)
                    .filter { it.id != activeOptionId }
                    .take(4)
                for (altOpt in targetAlts) {
                    ctx.ensureActive()
                    val altTrack = safeCall("download_target_alt:${altOpt.fileName}") { downloadOption(altOpt) } ?: continue
                    val altBridged = FuzzyTranscriptAligner.alignSubtitleToReference(
                        targetCues = altTrack.cues,
                        referenceCues = refTrack.cues,
                        refToAudio = refToAudio,
                        cancelled = { ctx.ensureActive() },
                    )?.takeIf { it.status == SyncStatus.SYNCED }?.correction ?: continue
                    logI("ref_bridged_switched target=${altOpt.fileName} off=${"%.2f".format(altBridged.offset)} rate=${"%.5f".format(altBridged.rate)}")
                    store?.put(store.key(mediaKey, season, episode, altOpt.id, audioLang), altBridged)
                    return@withContext SyncOutcome(
                        track = altTrack,
                        optionId = altOpt.id,
                        correction = altBridged,
                        mode = "asr_ref_bridge_switched",
                        switched = true,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    )
                }
            }
        }

        // Layer 3: Lightweight acoustic fallback (Whisper pure-speech windows first, then live spectral VAD).
        val whisperWindows = buildWhisperWindows(spokenClips)
        val acousticWindows = whisperWindows.ifEmpty { speech.speechWindows(maxBlocks = 12) }
        val acousticCorrection = match(activeTrack.cues, acousticWindows, durationMs, currentPositionSeconds) {
            ctx.ensureActive()
        }
        if (acousticCorrection != null) {
            activeOptionId?.let { id ->
                store?.put(store.key(mediaKey, season, episode, id, audioLang), acousticCorrection)
            }
            return@withContext SyncOutcome(
                track = activeTrack,
                optionId = activeOptionId,
                correction = acousticCorrection,
                mode = if (whisperWindows.isNotEmpty()) "whisper_acoustic" else "vad_acoustic",
                switched = false,
                elapsedMs = System.currentTimeMillis() - startedAt,
            )
        }
        // Stream-muxed Punkflix tracks are already cut-matched; when Whisper heard zero speech (e.g. studio logo),
        // don't alarm the user — let the dialogue-triggered follow-up verify it once real speech starts.
        if (spokenClips.isEmpty() && activeOpt?.exactMuxed == true) {
            return@withContext SyncOutcome(
                track = activeTrack,
                optionId = activeOptionId,
                correction = AudioSubtitleCorrection(0.0, 1.0, 0.75, model = "exact_muxed_pending"),
                mode = "exact_muxed_pending",
                switched = false,
                elapsedMs = System.currentTimeMillis() - startedAt,
                needsDialogueRecheck = true,
            )
        }
        null
    }

    /** Lightweight acoustic-only alignment (zero FFT LOS allocations!). */
    suspend fun align(
        track: TvCaptionTrack,
        speech: LightweightSpeechBuffer,
        durationMs: Long,
        currentPositionSeconds: Double = Double.NaN,
    ): AudioSubtitleCorrection? = withContext(worker) {
        val context = currentCoroutineContext()
        val windows = speech.speechWindows(maxBlocks = 12)
        match(track.cues, windows, durationMs, currentPositionSeconds) { context.ensureActive() }
    }

    internal fun match(
        cues: List<SubtitleCue>,
        windows: List<SpeechWindow>,
        durationMs: Long,
        currentPositionSeconds: Double = Double.NaN,
        check: () -> Unit = {},
    ): AudioSubtitleCorrection? {
        val frames = windows.sumOf { it.speech.size }
        if (frames < 10 * SPEECH_HZ || cues.size < 4) return null
        val result = SubtitleAudioSyncEngine.align(
            SyncRequest(
                cues = cues,
                windows = windows,
                currentPositionSeconds = currentPositionSeconds,
                mediaDurationSeconds = durationMs / 1000.0,
                maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                allowLocalSceneFallback = true,
            ),
            check,
        )
        if (result.status == SyncStatus.SYNCED &&
            (result.agreeingWindows >= 3 || (result.isLocalSceneOnly && result.agreeingWindows >= 2))
        ) {
            return result.correction
        }
        if (windows.size >= 4 && result.status != SyncStatus.AMBIGUOUS) {
            val wide = SubtitleAudioSyncEngine.align(
                SyncRequest(
                    cues = cues,
                    windows = windows,
                    currentPositionSeconds = Double.NaN,
                    mediaDurationSeconds = durationMs / 1000.0,
                    maxOffsetSeconds = SubtitleAudioSyncEngine.VERIFIED_OFFSET_RADIUS_SECONDS,
                    allowLocalSceneFallback = false,
                    verifyLargeOffset = true,
                ),
                check,
            )
            if (wide.status == SyncStatus.SYNCED && wide.agreeingWindows >= 3) {
                return wide.correction
            }
        }
        return null
    }

    internal fun parseWhisperWords(json: JSONObject, clipStartSec: Double, clipDurationSec: Double): List<HeardWord> {
        val rows = json.optJSONArray("words") ?: return emptyList()
        val recognized = (0 until minOf(rows.length(), 240)).mapNotNull { index ->
            val word = rows.optJSONObject(index) ?: return@mapNotNull null
            val text = word.optString("text").trim()
            val start = word.optDouble("start", Double.NaN)
            val end = word.optDouble("end", Double.NaN)
            if (text.isBlank() || text.length > 80 || !start.isFinite() || !end.isFinite() ||
                start < 0.0 || end <= start || end > clipDurationSec + 0.25 || (end - start > 2.0 && start >= 0.4)
            ) null
            else {
                val boundedEnd = end.coerceAtMost(clipDurationSec)
                val ending = boundedEnd <= clipDurationSec - 0.4 && boundedEnd - start <= 2.0
                HeardWord(
                    text = text,
                    start = clipStartSec + start,
                    end = clipStartSec + boundedEnd,
                    startReliable = start >= 0.4 && boundedEnd - start <= 2.0,
                    endReliable = ending,
                    measuredEnd = ending,
                )
            }
        }
        val normalized = mutableListOf<HeardWord>()
        recognized.forEachIndexed { index, word ->
            val next = recognized.getOrNull(index + 1)
            val end = if (next != null && next.start > word.start && next.start < word.end) next.start else word.end
            val previous = normalized.lastOrNull()
            val regressed = previous != null && word.start < previous.start
            val start = if (regressed) previous.end else word.start
            normalized.add(
                word.copy(
                    start = start,
                    end = maxOf(start, end),
                    playedThrough = end,
                    startReliable = word.startReliable && !regressed,
                    endReliable = word.endReliable && end > start,
                    measuredEnd = word.measuredEnd && end > start,
                ),
            )
        }
        return normalized
    }

    internal fun buildWhisperWindows(clips: List<WhisperClipResult>): List<SpeechWindow> {
        val out = mutableListOf<SpeechWindow>()
        for (clip in clips) {
            if (clip.words.isEmpty() || clip.durationSeconds < 2.0) continue
            val bins = (clip.durationSeconds * SPEECH_HZ).toInt().coerceIn(SPEECH_HZ, SPEECH_HZ * 60)
            val speech = DoubleArray(bins)
            for (w in clip.words) {
                if (!w.start.isFinite() || !w.end.isFinite() || w.end <= w.start) continue
                val from = floor((w.start - 0.04 - clip.startSeconds) * SPEECH_HZ).toInt().coerceIn(0, bins)
                val to = ceil((w.end + 0.06 - clip.startSeconds) * SPEECH_HZ).toInt().coerceIn(0, bins)
                for (b in from until to) speech[b] = 1.0
            }
            val active = speech.count { it > 0.5 }
            if (active in (SPEECH_HZ / 2)..(bins - SPEECH_HZ / 2)) {
                out += SpeechWindow(clip.startSeconds, speech)
            }
        }
        return out
    }

    private fun normalizeIso(raw: String): String {
        val code = subtitleLanguage(raw)
        return if (code in setOf("", "und", "zxx", "xx", "mul")) "" else code
    }
}
