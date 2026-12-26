package com.aliflix.tv.playback

import com.aliflix.app.player.AudioSubtitleCorrection
import com.aliflix.app.player.DialogueWordAlignment
import com.aliflix.app.player.FuzzyTranscriptAligner
import com.aliflix.app.player.HeardWord
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.PlayedDialoguePcm
import com.aliflix.app.player.SubtitleAudioSyncEngine
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.player.SyncRequest
import com.aliflix.app.player.SyncStatus
import com.aliflix.app.player.TranslatedSubtitleSync
import com.aliflix.app.player.composeSubtitleClocks
import com.aliflix.tv.BuildConfig
import com.aliflix.tv.data.TvCatalogClient
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tvlink.TvPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

data class TvSyncOutcome(
    val syncedVtt: String,
    val label: String,
    val switchedOption: TvSubtitleOption? = null,
    val correction: AudioSubtitleCorrection,
)

private data class TvWhisperClip(
    val startSec: Double,
    val durationSec: Double,
    val detectedLanguage: String?,
    val words: List<HeardWord>,
)

/**
 * Full phone-parity multilingual subtitle sync engine for standalone Aliflix TV:
 * 1. Stage 1: Fast offline acoustic alignment (Spectral VAD + dual-channel FFT).
 * 2. Stage 2: Whisper ASR (`/v3/subtitles/audio-timing`) on bounded 16 kHz PCM16 clips
 *    -> direct multilingual word alignment (`FuzzyTranscriptAligner` + `DialogueWordAlignment`)
 *    -> pure speech-window acoustic rescue (music/score stripped!)
 *    -> cross-lingual reference bridge (e.g. Arabic/German/English subs on any dubbed audio).
 * 3. Stage 3: Same-language alternate edition matching + local scene fallback.
 */
class TvStandaloneSubtitleSync(private val catalog: TvCatalogClient) {
    private val baseUrl: String = BuildConfig.RECOMMENDATION_AI_BASE_URL.trimEnd('/')
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val syncDispatcher = Dispatchers.Default.limitedParallelism(1)

    suspend fun sync(
        playback: TvPlayback,
        currentVtt: String,
        positionSeconds: Double,
        durationSeconds: Double,
        speechBuffer: LightweightSpeechBuffer,
    ): TvSyncOutcome? {
        val activeCues = withContext(syncDispatcher) { TvCatalogClient.parseVttCues(currentVtt) }
        if (activeCues.size < 4) return null

        val windows = speechBuffer.speechWindows()
        // Stage 1: Fast offline acoustic match
        if (windows.isNotEmpty()) {
            val acoustic = withContext(syncDispatcher) {
                SubtitleAudioSyncEngine.align(
                    SyncRequest(
                        cues = activeCues,
                        windows = windows,
                        currentPositionSeconds = positionSeconds,
                        mediaDurationSeconds = durationSeconds,
                        maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                        allowLocalSceneFallback = false,
                        requireWideSpan = durationSeconds >= 180.0,
                    ),
                )
            }
            val corr = acoustic.correction
            if (acoustic.status == SyncStatus.SYNCED && corr != null &&
                abs(corr.offset) <= 2.5 && abs(corr.rate - 1.0) < 0.0002
            ) {
                return TvSyncOutcome(
                    syncedVtt = TvCatalogClient.cuesToVtt(corr.apply(activeCues)),
                    label = corr.formatSummary(),
                    correction = corr,
                )
            }
        }

        // Stage 2: Multilingual Whisper ASR + direct word alignment + cross-lingual bridge
        val whisperHint = explicitAudioIso1(playback.audio?.language.orEmpty())
            ?: explicitAudioIso1(playback.originalLanguage)
        val rawClips = buildList {
            speechBuffer.recentWavClip(14.0)?.let(::add)
            if (positionSeconds > 20.0) {
                speechBuffer.sliceWavClip((positionSeconds - 28.0).coerceAtLeast(0.0), 14.0)?.let { clip ->
                    if (none { abs(it.first - clip.first) < 6.0 }) add(clip)
                }
            }
        }
        val whisperResults = mutableListOf<TvWhisperClip>()
        for ((startSec, wavBytes) in rawClips) {
            val json = withTimeoutOrNull(9_000L) { transcribeWav(wavBytes, whisperHint) } ?: continue
            val detected = FuzzyTranscriptAligner.whisperLanguageToIso(json.optString("language")) ?: whisperHint
            val words = parseWhisperWords(json, startSec)
            if (words.isNotEmpty()) {
                val durSec = ((wavBytes.size - 44).coerceAtLeast(0) / 2.0 / 16_000.0)
                whisperResults += TvWhisperClip(startSec, durSec, detected, words)
            }
        }

        if (whisperResults.isNotEmpty()) {
            val wordClips = whisperResults.map { it.words }
            val spokenLang = whisperResults.firstNotNullOfOrNull { it.detectedLanguage } ?: whisperHint
            val subLang = playback.subtitleLanguage.lowercase().take(2)
            // 2a. Direct multilingual word alignment (Fuzzy + DialogueWordAlignment)
            val wordSync = withContext(syncDispatcher) {
                FuzzyTranscriptAligner.alignWordsToCues(
                    cues = activeCues,
                    clips = wordClips,
                    currentPositionSeconds = positionSeconds,
                )?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                    ?: DialogueWordAlignment.matchClips(activeCues, wordClips, windows)
            }
            if (wordSync != null) {
                return TvSyncOutcome(
                    syncedVtt = TvCatalogClient.cuesToVtt(wordSync.apply(activeCues)),
                    label = wordSync.formatSummary(),
                    correction = wordSync,
                )
            }

            // 2b. Whisper speech-window acoustic rescue (music/choir stripped!)
            val whisperWindows = withContext(syncDispatcher) {
                val pseudoPcm = whisperResults.map { c ->
                    PlayedDialoguePcm(c.startSec, List((c.durationSec * 50.0).toInt().coerceAtLeast(1)) { ShortArray(0) })
                }
                FuzzyTranscriptAligner.whisperSpeechWindows(pseudoPcm, wordClips)
            }
            if (whisperWindows.isNotEmpty()) {
                val wAcoustic = withContext(syncDispatcher) {
                    SubtitleAudioSyncEngine.align(
                        SyncRequest(
                            cues = activeCues,
                            windows = whisperWindows,
                            currentPositionSeconds = positionSeconds,
                            mediaDurationSeconds = durationSeconds,
                            maxOffsetSeconds = SubtitleAudioSyncEngine.VERIFIED_OFFSET_RADIUS_SECONDS,
                            allowLocalSceneFallback = false,
                        ),
                    )
                }
                val corr = wAcoustic.correction
                if (wAcoustic.status == SyncStatus.SYNCED && corr != null) {
                    return TvSyncOutcome(
                        syncedVtt = TvCatalogClient.cuesToVtt(corr.apply(activeCues)),
                        label = corr.formatSummary(),
                        correction = corr,
                    )
                }
            }

            // 2c. Cross-lingual reference bridge (e.g. Arabic/German subs on English/German audio)
            if (playback.tmdbId > 0 && playback.mediaType in setOf("movie", "tv") &&
                !spokenLang.isNullOrBlank() && spokenLang != subLang
            ) {
                val refCandidates = attemptOrNull {
                    catalog.searchSubtitles(playback.mediaType, playback.tmdbId, playback.season, playback.episode, spokenLang)
                }.orEmpty().take(2)
                for (refOpt in refCandidates) {
                    yield()
                    val refVtt = attemptOrNull { catalog.downloadSubtitleVtt(refOpt) } ?: continue
                    val refCues = withContext(syncDispatcher) { TvCatalogClient.parseVttCues(refVtt) }
                    if (refCues.size < 8) continue
                    val bridged = withContext(syncDispatcher) {
                        val refToAudio = FuzzyTranscriptAligner.alignWordsToCues(
                            cues = refCues,
                            clips = wordClips,
                            currentPositionSeconds = positionSeconds,
                        )?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                            ?: DialogueWordAlignment.matchClips(refCues, wordClips, windows)
                            ?: if (whisperWindows.isNotEmpty()) {
                                SubtitleAudioSyncEngine.align(
                                    SyncRequest(
                                        cues = refCues,
                                        windows = whisperWindows,
                                        currentPositionSeconds = positionSeconds,
                                        mediaDurationSeconds = durationSeconds,
                                        maxOffsetSeconds = SubtitleAudioSyncEngine.VERIFIED_OFFSET_RADIUS_SECONDS,
                                        allowLocalSceneFallback = false,
                                    ),
                                ).takeIf { it.status == SyncStatus.SYNCED }?.correction
                            } else null
                        if (refToAudio == null) return@withContext null
                        FuzzyTranscriptAligner.alignSubtitleToReference(activeCues, refCues, refToAudio)
                            ?.takeIf { it.status == SyncStatus.SYNCED }?.correction
                            ?: TranslatedSubtitleSync.prepare(activeCues, refCues)
                                ?.let { composeSubtitleClocks(it.targetToReference, refToAudio) }
                    }
                    if (bridged != null) {
                        return TvSyncOutcome(
                            syncedVtt = TvCatalogClient.cuesToVtt(bridged.apply(activeCues)),
                            label = bridged.formatSummary(),
                            correction = bridged,
                        )
                    }
                }
            }
        }

        // Stage 3: Check alternate same-language subtitle editions if acoustic windows exist
        val lang = playback.subtitleLanguage.ifBlank { playback.originalLanguage }.lowercase().take(2)
        if (playback.tmdbId > 0 && playback.mediaType in setOf("movie", "tv") && windows.isNotEmpty()) {
            val candidates = attemptOrNull {
                catalog.searchSubtitles(playback.mediaType, playback.tmdbId, playback.season, playback.episode, lang)
            }.orEmpty().take(2)

            for (opt in candidates) {
                yield()
                val altVtt = attemptOrNull { catalog.downloadSubtitleVtt(opt) } ?: continue
                val altCues = withContext(syncDispatcher) { TvCatalogClient.parseVttCues(altVtt) }
                if (altCues.size < 8) continue
                val altCorr = withContext(syncDispatcher) {
                    SubtitleAudioSyncEngine.align(
                        SyncRequest(
                            cues = altCues,
                            windows = windows,
                            currentPositionSeconds = positionSeconds,
                            mediaDurationSeconds = durationSeconds,
                            maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                            allowLocalSceneFallback = false,
                            requireWideSpan = durationSeconds >= 180.0,
                        ),
                    ).takeIf { it.status == SyncStatus.SYNCED }?.correction
                }
                if (altCorr != null && altCorr.regions.isEmpty() && abs(altCorr.rate - 1.0) < 0.0002 && abs(altCorr.offset) <= 2.5) {
                    return TvSyncOutcome(
                        syncedVtt = TvCatalogClient.cuesToVtt(altCorr.apply(altCues)),
                        label = altCorr.formatSummary(),
                        switchedOption = opt,
                        correction = altCorr,
                    )
                }
            }
        }

        // Stage 4: Strict local scene acoustic fallback
        if (windows.isNotEmpty()) {
            val local = withContext(syncDispatcher) {
                SubtitleAudioSyncEngine.align(
                    SyncRequest(
                        cues = activeCues,
                        windows = windows,
                        currentPositionSeconds = positionSeconds,
                        mediaDurationSeconds = durationSeconds,
                        maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                        allowLocalSceneFallback = true,
                        requireWideSpan = false,
                    ),
                )
            }
            val corr = local.correction
            if (local.status == SyncStatus.SYNCED && corr != null) {
                return TvSyncOutcome(
                    syncedVtt = TvCatalogClient.cuesToVtt(corr.apply(activeCues)),
                    label = corr.formatSummary(),
                    correction = corr,
                )
            }
        }
        return null
    }

    private suspend fun transcribeWav(wavBytes: ByteArray, languageHint: String?): JSONObject? =
        withContext(Dispatchers.IO) {
            if (wavBytes.size !in 128_044..640_044) return@withContext null
            val query = languageHint?.takeIf { it.length == 2 }?.let {
                "?language=${URLEncoder.encode(it, "UTF-8")}"
            }.orEmpty()
            val conn = (URL("$baseUrl/v3/subtitles/audio-timing$query").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4_000
                readTimeout = 9_000
                doOutput = true
                setRequestProperty("Content-Type", "audio/wav")
                setFixedLengthStreamingMode(wavBytes.size)
            }
            try {
                conn.outputStream.use { it.write(wavBytes) }
                if (conn.responseCode !in 200..299) return@withContext null
                val out = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buf = ByteArray(4_096)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (out.size() + n > 131_072) break
                        out.write(buf, 0, n)
                    }
                }
                JSONObject(out.toString(Charsets.UTF_8.name()))
            } catch (_: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }

    private fun parseWhisperWords(json: JSONObject, clipStartSec: Double): List<HeardWord> {
        val arr = json.optJSONArray("words") ?: return emptyList()
        val out = ArrayList<HeardWord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.optString("word").ifBlank { o.optString("text") }.trim()
            if (text.isEmpty()) continue
            val s = o.optDouble("start", Double.NaN)
            val e = o.optDouble("end", Double.NaN)
            if (!s.isFinite() || !e.isFinite() || e < s) continue
            out += HeardWord(
                text = text,
                start = clipStartSec + s,
                end = clipStartSec + maxOf(e, s + 0.04),
                endReliable = true,
                measuredEnd = true,
            )
        }
        return out
    }

    private fun explicitAudioIso1(raw: String): String? {
        val base = raw.trim().lowercase().substringBefore('-').substringBefore('_')
        if (base.isEmpty() || base in setOf("und", "unknown", "mul", "zxx", "xx")) return null
        val mapped = when (base) {
            "ara" -> "ar"
            "eng" -> "en"
            "deu", "ger" -> "de"
            else -> base
        }
        return mapped.takeIf { it.length == 2 && it.all { ch -> ch in 'a'..'z' } }
    }
}
