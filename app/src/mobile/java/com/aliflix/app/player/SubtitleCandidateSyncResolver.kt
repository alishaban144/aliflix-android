package com.aliflix.app.player

import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
                maxOffsetSeconds = 585.0,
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
                if (ref.targetCues != cues) continue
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

        // E. Acoustic Silero windows (also covers same-language dubbed/paraphrased tracks
        //    where lexical wording diverges from fan-translated subtitles).
        if (acousticWindows.isNotEmpty()) {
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
        knownCandidates: List<SubtitleTrack> = emptyList(),
        candidateBudgetMs: () -> Long = { 8_000L },
        fetchProviderCandidates: (suspend () -> List<SubtitleTrack>)? = null,
    ): Resolution? {
        val sameLang = !spokenLanguage.isNullOrBlank() &&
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
        val activeIsCleanLinear = activeGlobal?.correction?.let { corr ->
            corr.regions.isEmpty() &&
                abs(corr.rate - 1.0) < 0.0002 &&
                abs(corr.offset) <= 2.0 &&
                activeGlobal.agreeingWindows >= 2
        } == true
        if (activeGlobal != null && activeIsCleanLinear) {
            return Resolution(result = activeGlobal)
        }

        // 2. Active track failed clean linear multi-anchor sync (e.g. commercial-break cut,
        //    large shift, or drift) -> inspect diverse same-language alternate editions first!
        val canonicalCaption = canonicalSubtitleLanguageCode(captionLanguage)
        val minDialogueCues = if (mediaDurationSeconds.isFinite() && mediaDurationSeconds >= 600.0) 40 else 8
        var bestSwitch: Resolution? = null
        var bestRank = -1.0

        withTimeoutOrNull(candidateBudgetMs().coerceIn(0L, 8_000L)) {
            if (canonicalCaption.isBlank()) return@withTimeoutOrNull
            val downloads = channelFlow {
                val queued = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                val capacity = Semaphore(4)
                fun enqueue(tracks: List<SubtitleTrack>, limit: Int) {
                    val filtered = tracks.filter { track ->
                        val dedupKey = track.downloadToken.ifBlank { track.id }
                        canonicalSubtitleLanguageCode(track.languageCode) == canonicalCaption &&
                            (activeTrackToken.isNullOrBlank() || track.downloadToken != activeTrackToken) &&
                            !isForcedOrPartialSubtitleTrack(track) &&
                            queued.add(dedupKey)
                    }
                    // Prioritize distinct release editions (WEB-DL, WEBRip, BluRay, DVD, HDTV)
                    // so we test different episode cuts instead of duplicates of the same wrong rip.
                    val ordered = orderByEditionDiversity(filtered).take(limit)
                    ordered.forEach { track ->
                        launch {
                            val cues = try {
                                capacity.withPermit { withTimeoutOrNull(3_500) { downloadTrack(track) }.orEmpty() }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                emptyList()
                            }
                            send(track to cues)
                        }
                    }
                }
                enqueue(knownCandidates, 6)
                for (lookup in listOfNotNull(fetchSameLanguageCandidates, fetchProviderCandidates)) {
                    launch {
                        val fresh = try {
                            withTimeoutOrNull(4_500) { lookup() }.orEmpty()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            emptyList()
                        }
                        enqueue(fresh, 8)
                    }
                }
            }.buffer(12)
            downloads.firstOrNull { (track, cues) ->
                cancelled()
                if (cues.size < minDialogueCues) return@firstOrNull false
                if (!subtitleLanguageIsPlausible(cues, canonicalCaption)) return@firstOrNull false
                if (selection != null && mediaDurationSeconds.isFinite() && mediaDurationSeconds > 180.0 &&
                    !automaticCaptionCoversMovie(cues, selection, (mediaDurationSeconds * 1000).toLong())
                ) {
                    return@firstOrNull false
                }
                val evaluated = withContext(Dispatchers.Default) {
                    evaluateCues(
                        cues = cues,
                        sameLanguageAsSpoken = sameLang,
                        whisperClips = whisperClips,
                        whisperWindows = whisperWindows,
                        acousticWindows = acousticWindows,
                        verifiedRefs = verifiedRefs,
                        existingReferences = emptyList(),
                        positionSeconds = positionSeconds,
                        mediaDurationSeconds = mediaDurationSeconds,
                        allowLocalScene = false,
                        cancelled = cancelled,
                    )
                } ?: return@firstOrNull false

                val corr = evaluated.correction ?: return@firstOrNull false
                // Strongly prefer a candidate already at near-zero shift, unit rate, zero act-break cuts.
                val rank = evaluated.score * 2.0 +
                    (if (corr.regions.isEmpty()) 2.0 else 0.0) +
                    (if (abs(corr.offset) <= 2.0) 1.5 else 0.0) +
                    (if (abs(corr.rate - 1.0) < 0.0002) 0.8 else 0.0) +
                    (if (evaluated.agreeingWindows >= 2) 0.6 else 0.0) -
                    (if (track.hearingImpaired) 0.1 else 0.0)
                if (rank > bestRank) {
                    bestRank = rank
                    bestSwitch = Resolution(
                        result = evaluated.copy(reason = "${evaluated.reason}_switched"),
                        switchedTrack = track,
                        switchedCues = cues,
                    )
                }
                corr.regions.isEmpty() && evaluated.agreeingWindows >= 2 &&
                    evaluated.score >= 0.82 && abs(corr.offset) <= 2.5 && abs(corr.rate - 1.0) < 0.0002
            }
        }
        val candidate = bestSwitch
        if (candidate != null) {
            val activeCorr = activeGlobal?.correction
            val activeScore = if (activeCorr != null && activeCorr.regions.isEmpty() && abs(activeCorr.rate - 1.0) < 0.0002) {
                activeGlobal.score * 2.0 +
                    2.0 +
                    (if (abs(activeCorr.offset) <= 2.0) 1.5 else 0.0) +
                    0.8 +
                    (if (activeGlobal.agreeingWindows >= 2) 0.6 else 0.0)
            } else -1.0
            if (bestRank > activeScore + 0.35) return candidate
        }
        if (activeGlobal != null) return Resolution(result = activeGlobal)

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

    private fun editionBucket(track: SubtitleTrack): String {
        val text = "${track.releaseName} ${track.fileName}".uppercase()
        return when {
            // Check HDTV/PDTV/DSR BEFORE MAX so "HDTV.ReEnc-Max" never masquerades as HBO Max.
            Regex("\\b(HDTV|PDTV|DSR)\\b").containsMatchIn(text) -> "HDTV"
            Regex("\\b(AMZN|AMAZON|NF|NETFLIX|DSNP|DISNEY|HMAX|HBOMAX|ATVP|HULU|PCOK|PMTP)\\b").containsMatchIn(text) -> "STREAM"
            Regex("\\bWEB[.\\-_ ]?DL\\b").containsMatchIn(text) -> "WEBDL"
            Regex("\\bWEB[.\\-_ ]?RIP\\b").containsMatchIn(text) -> "WEBRIP"
            Regex("\\b(BLURAY|BLU[.\\-_ ]?RAY|BDRIP|BRRIP)\\b").containsMatchIn(text) -> "BLURAY"
            Regex("\\b(DVD|DVDRIP)\\b").containsMatchIn(text) -> "DVD"
            else -> "OTHER"
        }
    }

    private fun orderByEditionDiversity(tracks: List<SubtitleTrack>): List<SubtitleTrack> {
        val prioritized = tracks.sortedWith(
            compareBy<SubtitleTrack> { it.hearingImpaired }
                .thenBy {
                    when (editionBucket(it)) {
                        "STREAM", "WEBDL" -> 0
                        "WEBRIP", "BLURAY" -> 1
                        "DVD" -> 2
                        "OTHER" -> 3
                        else -> 4
                    }
                },
        )
        val firstPass = mutableListOf<SubtitleTrack>()
        val rest = mutableListOf<SubtitleTrack>()
        val seen = HashSet<String>()
        for (track in prioritized) {
            val key = "${editionBucket(track)}:${track.hearingImpaired}"
            if (seen.add(key)) firstPass += track else rest += track
        }
        return firstPass + rest
    }
}
