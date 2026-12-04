package com.aliflix.app.player

import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Resolves subtitle synchronization across:
 * 1. The user's active subtitle file (using Whisper fuzzy alignment, spoken-language reference
 *    composition, Whisper clean speech windows, or acoustic evidence), and
 * 2. If the active file is broken/incompatible (e.g. 19-cue forced track, missing half the scenes,
 *    wrong edition cut), automatically scores alternate same-language candidate subtitle files
 *    using the ALREADY-COLLECTED Whisper words / verified reference / audio windows — with zero
 *    extra audio decoding or ASR requests — and returns the cleanest matching track to switch to.
 */
internal object SubtitleCandidateSyncResolver {
    data class VerifiedSpokenReference(
        val cues: List<SubtitleCue>,
        val audioClock: AudioSubtitleCorrection,
    )

    data class Resolution(
        val result: SyncResult,
        val switchedTrack: SubtitleTrack? = null,
        val switchedCues: List<SubtitleCue>? = null,
    )

    /**
     * Evaluate a single subtitle cue list against all collected evidence without performing
     * any network I/O. Safe on CPU thread.
     */
    fun evaluateCues(
        cues: List<SubtitleCue>,
        sameLanguageAsSpoken: Boolean,
        whisperClips: List<List<HeardWord>>,
        whisperWindows: List<SpeechWindow>,
        acousticWindows: List<SpeechWindow>,
        verifiedRefs: List<VerifiedSpokenReference>,
        existingReferences: List<SubtitleSyncReference>,
        positionSeconds: Double,
        mediaDurationSeconds: Double,
        allowLocalScene: Boolean,
        cancelled: () -> Unit = {},
        allowAcoustic: Boolean = true,
    ): SyncResult? {
        if (cues.size < 4) return null

        // A. Direct multilingual fuzzy word alignment (works for EN, AR, DE when audio matches captions).
        if (sameLanguageAsSpoken && whisperClips.isNotEmpty()) {
            val hasWideSpan = mediaDurationSeconds.isFinite() && mediaDurationSeconds >= 180.0 &&
                whisperClips.size >= 2 &&
                ((whisperClips.maxOfOrNull { it.lastOrNull()?.end ?: 0.0 } ?: 0.0) -
                    (whisperClips.minOfOrNull { it.firstOrNull()?.start ?: 0.0 } ?: 0.0)) >= 45.0
            val fuzzy = FuzzyTranscriptAligner.alignWordsToCues(
                cues = cues,
                clips = whisperClips,
                currentPositionSeconds = positionSeconds,
                requireWideClock = hasWideSpan && !allowLocalScene,
                cancelled = cancelled,
            )
            if (fuzzy != null && fuzzy.status == SyncStatus.SYNCED &&
                (allowLocalScene || !fuzzy.isLocalSceneOnly)
            ) {
                return fuzzy
            }
        }

        // B. Whisper-verified spoken-language reference bridge (cross-lingual OR mismatched FPS).
        for (ref in verifiedRefs) {
            val bridged = FuzzyTranscriptAligner.alignSubtitleToReference(
                targetCues = cues,
                referenceCues = ref.cues,
                refToAudio = ref.audioClock,
                cancelled = cancelled,
            )
            if (bridged != null && bridged.status == SyncStatus.SYNCED) {
                return bridged
            }
        }

        // C. Pre-prepared reference bridge combined with exact DialogueWordAlignment.
        if (existingReferences.isNotEmpty() && whisperClips.isNotEmpty()) {
            val flattened = whisperClips.flatten()
            for (ref in existingReferences) {
                val bridged = TranslatedSubtitleSync.match(
                    reference = ref,
                    heard = flattened,
                    history = flattened,
                    audio = acousticWindows,
                    position = positionSeconds.takeIf { it.isFinite() } ?: 0.0,
                    recentAfter = ((positionSeconds.takeIf { it.isFinite() } ?: 0.0) - 180.0),
                    cancelled = cancelled,
                    independentClips = whisperClips,
                )
                if (bridged != null) {
                    return SyncResult(
                        status = SyncStatus.SYNCED,
                        correction = bridged,
                        reason = "asr_translated_bridge",
                        windowsUsed = whisperClips.size,
                        agreeingWindows = whisperClips.size,
                        score = bridged.confidence,
                        psr = 7.0,
                        margin = 0.25,
                    )
                }
            }
        }

        if (!allowAcoustic) return null

        // D. Clean Whisper speech-activity cadence windows (music/choir stripped).
        if (whisperWindows.isNotEmpty()) {
            val span = if (whisperWindows.size >= 2) {
                whisperWindows.last().start - whisperWindows.first().start
            } else 0.0
            val wide = mediaDurationSeconds.isFinite() && mediaDurationSeconds >= 180.0 &&
                whisperWindows.size >= 3 && span >= 45.0
            val cleanAcoustic = SubtitleAudioSyncEngine.align(
                SyncRequest(
                    cues = cues,
                    windows = whisperWindows,
                    currentPositionSeconds = positionSeconds,
                    mediaDurationSeconds = mediaDurationSeconds,
                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                    allowLocalSceneFallback = allowLocalScene,
                    requireWideSpan = wide && !allowLocalScene,
                ),
                cancelled = cancelled,
            )
            if (cleanAcoustic.status == SyncStatus.SYNCED &&
                cleanAcoustic.correction != null &&
                (allowLocalScene || !cleanAcoustic.isLocalSceneOnly)
            ) {
                return cleanAcoustic
            }
        }

        // E. Acoustic Silero windows (either relaxed global or explicit local scene).
        if (!sameLanguageAsSpoken && acousticWindows.isNotEmpty()) {
            val acoustic = SubtitleAudioSyncEngine.align(
                SyncRequest(
                    cues = cues,
                    windows = acousticWindows,
                    currentPositionSeconds = positionSeconds,
                    mediaDurationSeconds = mediaDurationSeconds,
                    maxOffsetSeconds = SubtitleAudioSyncEngine.UNVERIFIED_OFFSET_RADIUS_SECONDS,
                    allowLocalSceneFallback = allowLocalScene,
                    requireWideSpan = false,
                ),
                cancelled = cancelled,
            )
            if (acoustic.status == SyncStatus.SYNCED &&
                acoustic.correction != null &&
                (allowLocalScene || !acoustic.isLocalSceneOnly)
            ) {
                return acoustic
            }
        }

        return null
    }

    /**
     * Resolve sync for active subtitle cues, automatically inspecting alternate same-language
     * candidate tracks if the active subtitle cannot cleanly match across the movie.
     */
    suspend fun resolveWithCandidateSwitching(
        activeCues: List<SubtitleCue>,
        activeTrackToken: String?,
        captionLanguage: String,
        spokenLanguage: String?,
        mediaDurationSeconds: Double,
        selection: PlaybackSelection?,
        whisperClips: List<List<HeardWord>>,
        whisperWindows: List<SpeechWindow>,
        acousticWindows: List<SpeechWindow>,
        verifiedRefs: List<VerifiedSpokenReference>,
        existingReferences: List<SubtitleSyncReference>,
        positionSeconds: Double,
        fetchSameLanguageCandidates: suspend () -> List<SubtitleTrack>,
        downloadTrack: suspend (SubtitleTrack) -> List<SubtitleCue>,
        cancelled: () -> Unit = {},
    ): Resolution? {
        val sameLang = spokenLanguage.isNullOrBlank() ||
            canonicalSubtitleLanguageCode(captionLanguage).equals(
                canonicalSubtitleLanguageCode(spokenLanguage),
                ignoreCase = true,
            )

        // 1. Try full-movie global sync on the active subtitle first.
        val activeGlobal = withContext(Dispatchers.Default) {
            evaluateCues(
                cues = activeCues,
                sameLanguageAsSpoken = sameLang,
                whisperClips = whisperClips,
                whisperWindows = whisperWindows,
                acousticWindows = acousticWindows,
                verifiedRefs = verifiedRefs,
                existingReferences = existingReferences,
                positionSeconds = positionSeconds,
                mediaDurationSeconds = mediaDurationSeconds,
                allowLocalScene = false,
                cancelled = cancelled,
            )
        }
        if (activeGlobal != null) {
            return Resolution(result = activeGlobal)
        }

        // 2. Active track failed global sync -> inspect same-language candidates cleanly in background.
        val canonicalCaption = canonicalSubtitleLanguageCode(captionLanguage)
        val candidates = if (canonicalCaption.isNotBlank()) {
            runCatching { withTimeoutOrNull(4_500) { fetchSameLanguageCandidates() }.orEmpty() }
                .getOrDefault(emptyList())
                .filter { track ->
                    canonicalSubtitleLanguageCode(track.languageCode) == canonicalCaption &&
                        track.downloadToken != activeTrackToken &&
                        !track.releaseName.contains("forced", ignoreCase = true) &&
                        !track.fileName.contains("forced", ignoreCase = true)
                }
                .distinctBy { it.downloadToken }
                .take(8)
        } else emptyList()

        val minDialogueCues = if (mediaDurationSeconds.isFinite() && mediaDurationSeconds >= 600.0) 40 else 8
        var bestSwitch: Resolution? = null
        var bestRank = -1.0

        withTimeoutOrNull(6_000) {
            val downloads = candidates.map { track ->
                async {
                    try {
                        withTimeoutOrNull(3_000) { downloadTrack(track) }.orEmpty()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }
            try {
                for ((track, download) in candidates.zip(downloads)) {
                    cancelled()
                    val cues = download.await()
                    if (cues.size < minDialogueCues) continue
                    if (canonicalCaption.isNotBlank() && !subtitleLanguageIsPlausible(cues, canonicalCaption)) continue
                    if (selection != null && mediaDurationSeconds.isFinite() && mediaDurationSeconds > 180.0 &&
                        !automaticCaptionCoversMovie(cues, selection, (mediaDurationSeconds * 1000).toLong())
                    ) {
                        continue
                    }
                    val evaluated = withContext(Dispatchers.Default) {
                        evaluateCues(
                            cues = cues,
                            sameLanguageAsSpoken = sameLang,
                            whisperClips = whisperClips,
                            whisperWindows = whisperWindows,
                            acousticWindows = acousticWindows,
                            verifiedRefs = verifiedRefs,
                            existingReferences = existingReferences,
                            positionSeconds = positionSeconds,
                            mediaDurationSeconds = mediaDurationSeconds,
                            allowLocalScene = false,
                            cancelled = cancelled,
                        )
                    } ?: continue

                    val corr = evaluated.correction ?: continue
                    // Strongly prefer a candidate already at near-zero shift (same edition) or unit rate over an off-cut file.
                    val rank = evaluated.score * 2.0 +
                        (if (abs(corr.offset) <= 2.0) 1.5 else 0.0) +
                        (if (abs(corr.rate - 1.0) < 0.0002) 0.5 else 0.0) -
                        (if (track.hearingImpaired) 0.1 else 0.0)
                    if (rank > bestRank) {
                        bestRank = rank
                        bestSwitch = Resolution(
                            result = evaluated.copy(reason = "${evaluated.reason}_switched"),
                            switchedTrack = track,
                            switchedCues = cues,
                        )
                        // Instant early exit if this candidate already matches almost dead-on cleanly.
                        if (evaluated.score >= 0.85 && abs(corr.offset) <= 3.0) break
                    }
                }
            } finally {
                downloads.forEach { it.cancel() }
            }
        }
        bestSwitch?.let { return it }

        // 3. Final rescue: playhead-local fit on the active subtitle track.
        val activeLocal = withContext(Dispatchers.Default) {
            evaluateCues(
                cues = activeCues,
                sameLanguageAsSpoken = sameLang,
                whisperClips = whisperClips,
                whisperWindows = whisperWindows,
                acousticWindows = acousticWindows,
                verifiedRefs = verifiedRefs,
                existingReferences = existingReferences,
                positionSeconds = positionSeconds,
                mediaDurationSeconds = mediaDurationSeconds,
                allowLocalScene = true,
                cancelled = cancelled,
            )
        }
        return activeLocal?.let { Resolution(result = it) }
    }
}
