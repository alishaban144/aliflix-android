package com.aliflix.tv.playback

import com.aliflix.app.player.AudioSubtitleCorrection
import com.aliflix.app.player.FuzzyTranscriptAligner
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.PiecewiseActBreakAligner
import com.aliflix.app.player.SubtitleAudioSyncEngine
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.player.SyncRequest
import com.aliflix.app.player.SyncStatus
import com.aliflix.tv.data.TvCatalogClient
import com.aliflix.tv.data.TvSubtitleOption
import com.aliflix.tvlink.TvPlayback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

data class TvSyncOutcome(
    val syncedVtt: String,
    val label: String,
    val switchedOption: TvSubtitleOption? = null,
    val correction: AudioSubtitleCorrection,
)

/**
 * 100% standalone TV "Sync With Audio" engine (zero phone app or unlocked phone needed!).
 * Reuses :tv-link's shared SubtitleAudioSyncEngine, FuzzyTranscriptAligner,
 * PiecewiseActBreakAligner, and LightweightSpeechBuffer directly on TV, calling
 * the Cloudflare Worker for Whisper ASR and alternate subtitle editions.
 */
class TvStandaloneSubtitleSync(private val catalog: TvCatalogClient) {

    suspend fun sync(
        playback: TvPlayback,
        currentVtt: String,
        positionSeconds: Double,
        durationSeconds: Double,
        speechBuffer: LightweightSpeechBuffer,
        onStatus: (String) -> Unit = {},
    ): TvSyncOutcome? {
        val activeCues = withContext(Dispatchers.Default) { TvCatalogClient.parseVttCues(currentVtt) }
        if (activeCues.size < 4) return null

        val windows = speechBuffer.speechWindows()
        // Layer 1: Instant warm acoustic check on TV's live Spectral VAD ring buffer.
        if (windows.isNotEmpty()) {
            onStatus("Syncing…")
            val acoustic = withContext(Dispatchers.Default) {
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
            if (acoustic.status == SyncStatus.SYNCED && corr != null && abs(corr.offset) <= 2.0 && abs(corr.rate - 1.0) < 0.0002) {
                return TvSyncOutcome(
                    syncedVtt = TvCatalogClient.cuesToVtt(corr.apply(activeCues)),
                    label = corr.formatSummary(),
                    correction = corr,
                )
            }
        }

        // Layer 2: Worker Whisper ASR on TV's buffered 16 kHz dialogue clips + alternate edition rescue.
        val clips = buildList {
            speechBuffer.recentWavClip(14.0)?.let(::add)
            if (positionSeconds > 45.0) {
                speechBuffer.sliceWavClip(positionSeconds - 45.0, 14.0)?.let(::add)
            }
        }
        val lang = playback.subtitleLanguage.ifBlank { playback.originalLanguage }.lowercase().take(2)
        val heardClips = if (clips.isNotEmpty()) {
            onStatus("Listening…")
            clips.mapNotNull { (startSec, wav) ->
                catalog.transcribeAudioTimingWav(wav, lang)
                    ?.takeIf { it.isNotEmpty() }
                    ?.map { w -> w.copy(start = w.start + startSec, end = w.end + startSec) }
            }
        } else emptyList()

        val activeMatch = if (heardClips.isNotEmpty()) {
            withContext(Dispatchers.Default) {
                FuzzyTranscriptAligner.alignWordsToCues(
                    cues = activeCues,
                    clips = heardClips,
                    currentPositionSeconds = positionSeconds,
                    requireWideClock = false,
                )
            }
        } else null

        val activeIsClean = activeMatch?.correction?.let {
            it.regions.isEmpty() && abs(it.rate - 1.0) < 0.0002 && abs(it.offset) <= 2.0 && activeMatch.agreeingWindows >= 2
        } == true
        if (activeIsClean && activeMatch.correction != null) {
            val corr = requireNotNull(activeMatch.correction)
            return TvSyncOutcome(
                syncedVtt = TvCatalogClient.cuesToVtt(corr.apply(activeCues)),
                label = corr.formatSummary(),
                correction = corr,
            )
        }

        // Layer 2b: Automatic alternate subtitle file download & scoring if TMDB metadata is available.
        if (playback.tmdbId > 0 && playback.mediaType in setOf("movie", "tv") && (heardClips.isNotEmpty() || windows.isNotEmpty())) {
            onStatus("Checking files…")
            val candidates = runCatching {
                catalog.searchSubtitles(playback.mediaType, playback.tmdbId, playback.season, playback.episode, lang)
            }.getOrDefault(emptyList())
                .sortedBy { opt ->
                    val name = "${opt.releaseName} ${opt.fileName}".lowercase()
                    val editionPenalty = when {
                        listOf("web-dl", "webdl", "webrip", "amzn", "nf", "dsnp").any { it in name } -> 0
                        listOf("bluray", "bdrip", "remux").any { it in name } -> 1
                        "hdtv" in name -> 3
                        else -> 2
                    }
                    editionPenalty * 2 + if (opt.hearingImpaired) 1 else 0
                }
                .take(8)

            for (opt in candidates) {
                val altVtt = runCatching { catalog.downloadSubtitleVtt(opt) }.getOrNull() ?: continue
                val altCues = withContext(Dispatchers.Default) { TvCatalogClient.parseVttCues(altVtt) }
                if (altCues.size < 8) continue
                val altCorr = if (heardClips.isNotEmpty()) {
                    withContext(Dispatchers.Default) {
                        FuzzyTranscriptAligner.alignWordsToCues(altCues, heardClips, positionSeconds, requireWideClock = false)
                    }?.correction
                } else {
                    withContext(Dispatchers.Default) {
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

        // Commit best active-track match (including piecewise act-break solution!) or local acoustic fallback.
        if (activeMatch?.correction != null) {
            val corr = activeMatch.correction!!
            return TvSyncOutcome(
                syncedVtt = TvCatalogClient.cuesToVtt(corr.apply(activeCues)),
                label = corr.formatSummary(),
                correction = corr,
            )
        }
        if (windows.isNotEmpty()) {
            val local = withContext(Dispatchers.Default) {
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
}
