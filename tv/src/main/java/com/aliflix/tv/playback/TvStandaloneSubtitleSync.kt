package com.aliflix.tv.playback

import com.aliflix.app.player.AdaptiveSubtitleSynchronizer
import com.aliflix.app.player.AudioSubtitleCorrection
import com.aliflix.app.player.LightweightSpeechBuffer
import com.aliflix.app.player.SPEECH_HZ
import com.aliflix.app.player.SpeechWindow
import com.aliflix.app.player.SubtitleCue
import com.aliflix.app.player.SubtitleAudioSyncEngine
import com.aliflix.app.player.SyncRequest
import com.aliflix.app.player.SyncStatus
import com.aliflix.tv.TvCaptionTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Align against the actual selected audio, entirely on the TV. Never compound corrections. */
internal object TvStandaloneSubtitleSync {
    private val worker = Dispatchers.Default.limitedParallelism(1)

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
        if (frames < 18 * SPEECH_HZ || cues.size < 4) return null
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
        // Check large offsets / recap differences up to 90s once enough independent
        // dialogue windows exist to run holdout verification.
        if (windows.size >= 5 && result.status != SyncStatus.AMBIGUOUS) {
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
        // Independent fitting and holdout scenes also cover frame-rate changes
        // and edits. The expensive wide search needs a longer observed span.
        if (frames < 60 * SPEECH_HZ || result.status == SyncStatus.AMBIGUOUS) return null
        return AdaptiveSubtitleSynchronizer.matchQuick(cues, windows, cancelled = check).correction
    }
}
