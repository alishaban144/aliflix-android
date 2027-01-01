package com.aliflix.app.player

import android.content.Context
import androidx.media3.common.*
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.aliflix.app.downloads.OfflineDownloads
import kotlinx.coroutines.*
import kotlin.math.*

internal enum class ProbeSourceKind {
    LOCAL_URI,
    OFFLINE_DOWNLOAD,
    COMPANION_AUDIO,
    ONLINE_STREAM,
}

internal data class ProbeAnchor(
    val startSeconds: Double,
    val durationSeconds: Double,
    val priority: Int = 0,
) {
    val endSeconds: Double get() = startSeconds + durationSeconds
}

internal data class ProbeProgress(
    val windows: List<SpeechWindow>,
    val anchorsCompleted: Int,
    val totalAnchors: Int,
    val mediaDurationSeconds: Double,
    val pcmClips: List<PlayedDialoguePcm> = emptyList(),
)

/**
 * Pure-Kotlin planning, source classification, and resilient track matching for
 * [MultiWindowAudioProbe]. Kept separate from ExoPlayer so every planning decision is
 * exhaustively testable on JVM.
 */
internal object MultiWindowProbePlanner {
    fun isLocalMediaUri(url: String): Boolean =
        url.startsWith("content://", ignoreCase = true) || url.startsWith("file://", ignoreCase = true)

    fun classifySource(request: NativePlaybackRequest): ProbeSourceKind = when {
        isLocalMediaUri(request.url) -> ProbeSourceKind.LOCAL_URI
        request.offlineDownloadId.isNotBlank() -> ProbeSourceKind.OFFLINE_DOWNLOAD
        request.companionAudio() != null -> ProbeSourceKind.COMPANION_AUDIO
        else -> ProbeSourceKind.ONLINE_STREAM
    }

    /**
     * Resolve the effective request & clip-start offset to decode audio from.
     * For dual-source companion audio streams, returns the donor audio request and its clip offset.
     */
    fun effectiveAudioTarget(request: NativePlaybackRequest): Pair<NativePlaybackRequest, Long> {
        val companion = request.companionAudio()
        return if (companion != null && !isLocalMediaUri(request.url) && request.offlineDownloadId.isBlank()) {
            companion to request.companionAudioOffsetMs.coerceAtLeast(0L)
        } else {
            request to 0L
        }
    }

    /**
     * Plan multi-window audio probe anchors:
     * - Short clips (< 90 s): single full-clip scan.
     * - Longer media: Anchor 0 near current playhead (skipped if live buffer already covers it),
     *   plus 3 widely spaced anchors across the media (16%, 44%, 72%, 86%) to resolve FPS drift
     *   and bypass silent/musical intros in a single tap.
     * - Unknown duration (unparsed HLS): sequential chunks near current position.
     */
    fun planAnchors(
        positionSeconds: Double,
        durationSeconds: Double,
        existingWindows: List<SpeechWindow>,
        isLocalOrOffline: Boolean,
    ): List<ProbeAnchor> {
        val pos = if (positionSeconds.isFinite() && positionSeconds >= 0.0) positionSeconds else 0.0
        val hasDuration = durationSeconds.isFinite() && durationSeconds > 1.0

        if (hasDuration && durationSeconds < 90.0) {
            return listOf(ProbeAnchor(0.0, durationSeconds, priority = 0))
        }

        val anchorDuration = if (isLocalOrOffline) 26.0 else 22.0
        val anchors = mutableListOf<ProbeAnchor>()
        val coveredCenters = existingWindows
            .filter { isWindowInformative(it) }
            .map { it.start + it.speech.size / (2.0 * SPEECH_HZ) }
            .toMutableList()

        fun isAlreadyCovered(start: Double, duration: Double): Boolean {
            val mid = start + duration * 0.5
            return coveredCenters.any { abs(it - mid) < 28.0 } ||
                anchors.any { abs((it.startSeconds + it.durationSeconds * 0.5) - mid) < 30.0 }
        }

        // Priority 0: near current playhead (reuses StartupStreamCache / ExoPlayer buffer!).
        val localStart = (pos - 8.0).coerceAtLeast(0.0)
        val localDur = if (hasDuration) min(28.0, (durationSeconds - localStart).coerceAtLeast(6.0)) else 28.0
        val hasLocalCoverage = existingWindows.any { w ->
            val wEnd = w.start + w.speech.size.toDouble() / SPEECH_HZ
            w.start <= pos + 5.0 && wEnd >= pos - 22.0 &&
                w.speech.size >= 16 * SPEECH_HZ && isWindowInformative(w)
        }
        if (!hasLocalCoverage && localDur >= 6.0) {
            anchors.add(ProbeAnchor(localStart, localDur, priority = 0))
        }

        if (hasDuration) {
            val maxStart = (durationSeconds - anchorDuration).coerceAtLeast(0.0)
            // Spread across the media so span is >= 50% of total runtime (disambiguates 25/24 vs 25/23.976 & 24/23.976).
            val fractions = if (isLocalOrOffline || durationSeconds in 900.0..3600.0) {
                listOf(0.15, 0.40, 0.65, 0.85)
            } else {
                listOf(0.18, 0.46, 0.74)
            }
            for ((idx, frac) in fractions.withIndex()) {
                val start = (durationSeconds * frac).coerceIn(0.0, maxStart)
                val dur = min(anchorDuration, (durationSeconds - start).coerceAtLeast(6.0))
                if (dur >= 10.0 && !isAlreadyCovered(start, dur)) {
                    anchors.add(ProbeAnchor(start, dur, priority = idx + 1))
                }
            }
        } else {
            // Unknown duration: step forward from playhead in 24 s blocks.
            val base = if (anchors.isEmpty()) pos else anchors.last().endSeconds + 4.0
            for (step in 0 until 3) {
                anchors.add(ProbeAnchor(base + step * 28.0, 24.0, priority = step + 1))
            }
        }

        return anchors.take(5)
    }

    /**
     * Plan anchors anchored on actual spoken-cue density when subtitles exist,
     * skipping long silent/music openings (e.g. Coraline's 4+ minute intro) and
     * end credits so every probe anchor captures real spoken dialogue.
     */
    fun planDialogueAwareAnchors(
        cues: List<SubtitleCue>,
        positionSeconds: Double,
        durationSeconds: Double,
        existingWindows: List<SpeechWindow>,
        isLocalOrOffline: Boolean,
    ): List<ProbeAnchor> {
        val clean = SubtitleSpeechTimeline.sanitizeDialogueIntervals(cues)
        if (clean.size < 6) return planAnchors(positionSeconds, durationSeconds, existingWindows, isLocalOrOffline)

        val pos = if (positionSeconds.isFinite() && positionSeconds >= 0.0) positionSeconds else 0.0
        val hasDuration = durationSeconds.isFinite() && durationSeconds > 1.0
        val effectiveDur = if (hasDuration) durationSeconds else (clean.last().endSeconds + 15.0)
        if (hasDuration && effectiveDur < 90.0) {
            return listOf(ProbeAnchor(0.0, effectiveDur, priority = 0))
        }

        val anchorDur = if (isLocalOrOffline) 24.0 else 20.0
        val maxStart = (effectiveDur - anchorDur).coerceAtLeast(0.0)
        val firstCue = clean.first().startSeconds
        val lastCue = clean.last().endSeconds
        val activeStart = firstCue.coerceIn(0.0, maxStart)
        val activeEnd = lastCue.coerceIn(activeStart + anchorDur, effectiveDur)
        val activeSpan = (activeEnd - activeStart).coerceAtLeast(anchorDur)

        fun densityAt(winStart: Double): Pair<Double, Int> {
            val winEnd = winStart + anchorDur
            var spoken = 0.0
            var turns = 0
            for (c in clean) {
                if (c.endSeconds <= winStart) continue
                if (c.startSeconds >= winEnd) break
                val ov = min(c.endSeconds, winEnd) - max(c.startSeconds, winStart)
                if (ov > 0.0) {
                    spoken += ov
                    turns++
                }
            }
            return spoken to turns
        }

        fun pickDensestNear(targetCenter: Double, radius: Double): ProbeAnchor {
            val lo = max(0.0, targetCenter - radius - anchorDur * 0.5).coerceAtMost(maxStart)
            val hi = min(maxStart, targetCenter + radius - anchorDur * 0.5)
            var bestStart = (targetCenter - anchorDur * 0.5).coerceIn(0.0, maxStart)
            var bestScore = -1.0
            var s = lo
            while (s <= hi + 0.01) {
                val (spoken, turns) = densityAt(s)
                if (turns >= 2) {
                    val idealFill = 1.0 - abs(spoken / anchorDur - 0.50)
                    val centerDist = abs((s + anchorDur * 0.5) - targetCenter) / radius.coerceAtLeast(1.0)
                    val score = turns * 1.4 + idealFill * 2.5 - centerDist * 0.6
                    if (score > bestScore) {
                        bestScore = score
                        bestStart = s
                    }
                }
                s += 8.0
            }
            return ProbeAnchor(bestStart, min(anchorDur, (effectiveDur - bestStart).coerceAtLeast(6.0)), priority = 1)
        }

        val anchors = mutableListOf<ProbeAnchor>()
        val coveredCenters = existingWindows
            .filter { isWindowInformative(it) }
            .map { it.start + it.speech.size / (2.0 * SPEECH_HZ) }

        fun isAlreadyCovered(anchor: ProbeAnchor): Boolean {
            val mid = anchor.startSeconds + anchor.durationSeconds * 0.5
            return coveredCenters.any { abs(it - mid) < 28.0 } ||
                anchors.any { abs((it.startSeconds + it.durationSeconds * 0.5) - mid) < 40.0 }
        }

        // Priority 0: around current playhead (reuses live cache, nudging onto nearby dialogue if paused on silence).
        val localHasSpeech = existingWindows.any { w ->
            val wEnd = w.start + w.speech.size.toDouble() / SPEECH_HZ
            w.start <= pos + 5.0 && wEnd >= pos - 22.0 && w.speech.size >= 14 * SPEECH_HZ && isWindowInformative(w)
        }
        if (!localHasSpeech) {
            val localCandidate = pickDensestNear(pos.coerceAtLeast(10.0), radius = 40.0)
            val useStart = if (densityAt(localCandidate.startSeconds).second >= 2) {
                localCandidate.startSeconds
            } else {
                (pos - 8.0).coerceIn(0.0, maxStart)
            }
            val dur = min(24.0, (effectiveDur - useStart).coerceAtLeast(6.0))
            if (dur >= 6.0) anchors.add(ProbeAnchor(useStart, dur, priority = 0))
        }

        val fractions = if (isLocalOrOffline) listOf(0.16, 0.42, 0.68, 0.86) else listOf(0.18, 0.48, 0.78)
        for ((idx, frac) in fractions.withIndex()) {
            val targetCenter = activeStart + activeSpan * frac
            val candidate = pickDensestNear(targetCenter, radius = 110.0).copy(priority = idx + 1)
            if (candidate.durationSeconds >= 8.0 && !isAlreadyCovered(candidate)) {
                anchors.add(candidate)
            }
        }
        return if (anchors.isNotEmpty()) anchors.take(5) else planAnchors(positionSeconds, durationSeconds, existingWindows, isLocalOrOffline)
    }

    /**
     * When a probe anchor lands in silence or flat continuous music, propose a shifted
     * neighbor (+35 s, or -35 s near the end of media) that does not overlap visited anchors.
     */
    fun nextFallbackAnchor(
        failed: ProbeAnchor,
        durationSeconds: Double,
        visited: List<ProbeAnchor>,
    ): ProbeAnchor? {
        val hasDuration = durationSeconds.isFinite() && durationSeconds > 30.0
        val maxStart = if (hasDuration) (durationSeconds - failed.durationSeconds).coerceAtLeast(0.0) else Double.POSITIVE_INFINITY
        val candidates = listOf(
            failed.startSeconds + 35.0,
            failed.startSeconds - 35.0,
            failed.startSeconds + 75.0,
            failed.startSeconds - 75.0,
            failed.startSeconds + 120.0,
        )
        for (start in candidates) {
            if (start < 0.0 || start > maxStart) continue
            val overlaps = visited.any { abs(it.startSeconds - start) < 25.0 }
            if (!overlaps) return ProbeAnchor(start, failed.durationSeconds, failed.priority)
        }
        return null
    }

    /** Quick check whether a speech window contains real dialogue transitions (not pure silence/drone). */
    fun isWindowInformative(window: SpeechWindow): Boolean {
        if (window.speech.size < 4 * SPEECH_HZ) return false
        val mean = window.speech.average()
        if (mean !in 0.03..0.95) return false
        var transitions = 0
        var high = window.speech[0] >= 0.45
        for (i in 1 until window.speech.size step 5) {
            val v = window.speech[i]
            if (!high && v >= 0.50) { transitions++; high = true }
            else if (high && v <= 0.25) { transitions++; high = false }
        }
        return transitions >= 2
    }

    /**
     * Resilient audio track matcher for independent scanners.
     * Handles HLS manifest vs decoder format enrichment and MergingMediaPeriod ID prefixes,
     * while strictly rejecting explicit wrong-track identities (e.g. different language or
     * unrecognized synthetic test IDs).
     */
    fun selectMatchingAudioTrack(
        candidates: List<Pair<Int, Format>>,
        expectedFingerprint: String,
        expectedFormat: Format? = null,
    ): Int? {
        if (candidates.isEmpty()) return null
        val strippedExpected = expectedFingerprint.replaceFirst(Regex("^\\d+:"), "")

        // 1. Exact or prefix-stripped fingerprint match
        candidates.firstOrNull { (_, f) ->
            val fp = audioSyncFingerprint(f)
            fp == expectedFingerprint ||
                audioSyncFingerprint(f, mergedExternalText = true) == strippedExpected
        }?.let { return it.first }

        // 2. Direct Media3 Format identity match (handles HLS ABR enrichment cleanly)
        if (expectedFormat != null) {
            candidates.firstOrNull { (_, f) -> nativeAudioDecoderMatches(expectedFormat, f) }
                ?.let { return it.first }
        }

        // 3. Parsed track identity match from fingerprint string (language/label/id)
        if (expectedFingerprint.isNotBlank()) {
            candidates.firstOrNull { (_, f) ->
                sameAudioTrackIdentity(expectedFingerprint, audioSyncFingerprint(f), expectedFormat, f)
            }?.let { return it.first }
        }

        // 4. Sole audio track fallback: allow ONLY when expectedFingerprint is blank or is a
        // structurally valid 6-field fingerprint with compatible language.
        if (candidates.size == 1) {
            if (expectedFingerprint.isBlank()) return candidates[0].first
            val parts = expectedFingerprint.split('|')
            if (parts.size == 6) {
                val sole = candidates[0].second
                val expLang = normalizedAudioLanguage(parts[1].takeUnless { it == "null" })
                val soleLang = normalizedAudioLanguage(sole.language)
                val langCompatible = expLang.isBlank() || soleLang.isBlank() || expLang == soleLang
                if (langCompatible) return candidates[0].first
            }
        }
        return null
    }
}

/**
 * Silent, audio-only multi-window Media3 probe for SubtitleAudioSyncEngine.
 *
 * Never seeks, mutes, pauses, or interrupts the visible player, never requests audio focus,
 * never writes to hardware AudioTrack, and supports all 4 playback sources:
 * - Local files (`content://`, `file://`) via [DefaultDataSource.Factory] directly
 * - Completed offline downloads via [OfflineDownloads.offlineFactory]
 * - Companion audio tracks (`companionAudioJson` + `companionAudioOffsetMs`)
 * - Online HLS / DASH / MP4 / WebView-resolved streams via [StartupStreamCache.mediaFactory]
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object MultiWindowAudioProbe {
    internal fun buildMediaFactory(context: Context, request: NativePlaybackRequest): Pair<DataSource.Factory, MediaItem> {
        val kind = MultiWindowProbePlanner.classifySource(request)
        val (target, clipStartMs) = MultiWindowProbePlanner.effectiveAudioTarget(request)
        val mime = target.mimeType.takeIf { it.isNotBlank() }
        val factory: DataSource.Factory = when (kind) {
            ProbeSourceKind.LOCAL_URI -> DefaultDataSource.Factory(context)
            ProbeSourceKind.OFFLINE_DOWNLOAD -> DefaultDataSource.Factory(context, OfflineDownloads.get(context).offlinePlaybackFactory(request))
            ProbeSourceKind.COMPANION_AUDIO, ProbeSourceKind.ONLINE_STREAM -> StartupStreamCache.mediaFactory(context, target)
        }
        val item: MediaItem = when (kind) {
            ProbeSourceKind.OFFLINE_DOWNLOAD -> {
                val saved = OfflineDownloads.get(context).manager.downloadIndex
                    .getDownload(request.offlineDownloadId)?.request?.toMediaItem()
                saved ?: MediaItem.Builder().setUri(target.url).apply { if (mime != null) setMimeType(mime) }.build()
            }
            else -> MediaItem.Builder().setUri(target.url).apply {
                if (mime != null) setMimeType(mime)
                if (clipStartMs > 0L) {
                    setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clipStartMs).build())
                }
            }.build()
        }
        return factory to item
    }

    /**
     * Collect multi-window speech evidence across the media.
     *
     * [onProgress] is invoked after each completed anchor (and periodically during long scans)
     * with the merged soft-probability speech windows. Return `true` from [onProgress] to stop
     * probing immediately once alignment has succeeded.
     */
    /** Extract up to 16 s of active non-silent 16 kHz PCM from an anchor, even under background music. */
    private fun extractUsableClip(rawPcm: PlayedDialoguePcm, evidence: List<SpeechWindow>): PlayedDialoguePcm? {
        dialogueRecoverySample(rawPcm, evidence)?.let { return it }
        if (rawPcm.frames.size < 200) return null
        // When neural/VAD evidence IS present for this anchor and confirms virtually zero speech
        // (e.g., loud orchestral score or credits), skip RMS fallback so we don't send pure music to Whisper.
        if (evidence.isNotEmpty() && evidence.maxOf { w -> w.speech.maxOrNull() ?: 0.0 } < 0.12) {
            return null
        }
        val targetLen = minOf(800, rawPcm.frames.size)
        val step = 50
        var bestStart = 0
        var bestEnergy = 0.0
        var start = 0
        while (start + targetLen <= rawPcm.frames.size) {
            var sumSq = 0.0
            var count = 0
            for (f in start until start + targetLen step 2) {
                val samples = rawPcm.frames[f]
                for (k in 0 until samples.size step 4) {
                    val s = samples[k] / 32768.0
                    sumSq += s * s
                    count++
                }
            }
            val rms = sqrt(sumSq / count.coerceAtLeast(1))
            if (rms > bestEnergy) {
                bestEnergy = rms
                bestStart = start
            }
            start += step
        }
        if (bestEnergy < 0.004) return null
        return PlayedDialoguePcm(
            rawPcm.start + bestStart * 0.02,
            rawPcm.frames.subList(bestStart, bestStart + targetLen),
        )
    }

    suspend fun probe(
        context: Context,
        request: NativePlaybackRequest,
        expectedAudioFingerprint: String,
        expectedAudioFormat: Format? = null,
        positionSeconds: Double,
        knownDurationSeconds: Double = Double.NaN,
        existingWindows: List<SpeechWindow> = emptyList(),
        cues: List<SubtitleCue> = emptyList(),
        budgetMs: Long = 14_000L,
        onProgress: suspend (ProbeProgress) -> Boolean,
    ) = withContext(Dispatchers.Main.immediate) {
        if (!positionSeconds.isFinite()) return@withContext
        val sourceKind = MultiWindowProbePlanner.classifySource(request)
        val isLocalOrOffline = sourceKind == ProbeSourceKind.LOCAL_URI || sourceKind == ProbeSourceKind.OFFLINE_DOWNLOAD
        val initialAnchors = MultiWindowProbePlanner.planDialogueAwareAnchors(
            cues = cues,
            positionSeconds = positionSeconds,
            durationSeconds = knownDurationSeconds,
            existingWindows = existingWindows,
            isLocalOrOffline = isLocalOrOffline,
        )
        if (initialAnchors.isEmpty()) return@withContext

        val capture = PlaybackSpeechBuffer(retainDecodedNeuralHistory = true, enableSpectralFallback = true)
        capture.enableNeural(context)
        val selectedAudioReady = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var scanSink: OfflineSpeechAnalysis.ScanAudioSink
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink {
                scanSink = OfflineSpeechAnalysis.ScanAudioSink(
                    delegate = checkNotNull(super.buildAudioSink(context, false, false)),
                    capture = capture,
                    untilSeconds = initialAnchors.first().endSeconds,
                    captureEnabled = selectedAudioReady::get,
                    validatePcmContinuity = true,
                )
                return scanSink
            }
        }
        val (mediaFactory, mediaItem) = buildMediaFactory(context, request)
        val scanner = ExoPlayer.Builder(context)
            .setRenderersFactory(renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(mediaFactory))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(1_000, 4_000, 250, 500).build())
            .setAudioAttributes(AudioAttributes.DEFAULT, false)
            .setHandleAudioBecomingNoisy(false)
            .build()

        val collectedPcmClips = mutableListOf<PlayedDialoguePcm>()
        var latestDuration = knownDurationSeconds
        var currentFloor = 0.0
        var currentAnchorEnd = initialAnchors.first().endSeconds
        var completedAnchors = 0
        var plannedAnchors = initialAnchors.size
        try {
            withTimeout(budgetMs) {
                withContext(Dispatchers.IO) { capture.awaitNeuralReady() }
                scanner.trackSelectionParameters = scanner.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                val firstAnchor = initialAnchors.first()
                scanner.setMediaItem(mediaItem, (firstAnchor.startSeconds * 1_000.0).toLong())
                scanner.prepare()

                // Wait for audio tracks to appear.
                while (scanner.currentTracks.groups.none { it.type == C.TRACK_TYPE_AUDIO }) {
                    scanner.playerError?.let { throw it }
                    delay(25)
                }
                val indexedTracks = scanner.currentTracks.groups
                    .filter { it.type == C.TRACK_TYPE_AUDIO }
                    .flatMap { group -> (0 until group.length).map { group to it } }
                val matchIdx = MultiWindowProbePlanner.selectMatchingAudioTrack(
                    candidates = indexedTracks.mapIndexed { i, (g, trackIdx) -> i to g.getTrackFormat(trackIdx) },
                    expectedFingerprint = expectedAudioFingerprint,
                    expectedFormat = expectedAudioFormat,
                ) ?: run {
                    android.util.Log.i("AliflixAudioSync", "probe_track_mismatch:count=${indexedTracks.size}")
                    return@withTimeout
                }
                val (group, trackIndex) = indexedTracks[matchIdx]
                scanner.trackSelectionParameters = scanner.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
                    .build()
                while (scanner.currentTracks.groups.none { g ->
                        g.type == C.TRACK_TYPE_AUDIO &&
                            g.mediaTrackGroup == group.mediaTrackGroup &&
                            g.isTrackSelected(trackIndex)
                    }) {
                    scanner.playerError?.let { throw it }
                    delay(25)
                }

                // Refine duration & anchor schedule once container metadata is ready.
                val resolvedDuration = scanner.duration.takeIf { it > 0L && it != C.TIME_UNSET }
                    ?.let { it / 1_000.0 }
                    ?: knownDurationSeconds
                latestDuration = resolvedDuration
                val queue = ArrayDeque(
                    if (!knownDurationSeconds.isFinite() && resolvedDuration.isFinite()) {
                        MultiWindowProbePlanner.planDialogueAwareAnchors(cues, positionSeconds, resolvedDuration, existingWindows, isLocalOrOffline)
                    } else initialAnchors
                )
                val visited = mutableListOf<ProbeAnchor>()
                var silenceSkips = 0
                var completed = 0
                val totalPlanned = queue.size
                plannedAnchors = totalPlanned

                capture.reset()
                selectedAudioReady.set(true)
                scanner.play()

                var firstSeekDone = true
                while (isActive && queue.isNotEmpty()) {
                    val anchor = queue.removeFirst()
                    visited.add(anchor)
                    val preSeekFloor = (anchor.startSeconds - 5.0).coerceAtLeast(0.0)
                    currentFloor = preSeekFloor
                    currentAnchorEnd = anchor.endSeconds
                    scanSink.resetDecodedHorizon(anchor.endSeconds, preSeekFloor)
                    if (!firstSeekDone || abs(anchor.startSeconds - firstAnchor.startSeconds) > 1.0) {
                        selectedAudioReady.set(false)
                        capture.discontinuity()
                        scanner.seekTo((anchor.startSeconds * 1_000.0).toLong())
                        delay(45)
                        selectedAudioReady.set(true)
                        scanner.play()
                    }
                    firstSeekDone = false

                    val anchorLimitMs = if (isLocalOrOffline) 3_500L else 5_000L
                    val anchorStartWall = android.os.SystemClock.elapsedRealtime()
                    var lastFrameWall = anchorStartWall
                    var lastDecoded = Double.NaN
                    var lastEmittedBins = 0

                    while (isActive) {
                        scanner.playerError?.let { throw it }
                        val now = android.os.SystemClock.elapsedRealtime()
                        val decoded = scanSink.lastDecodedSeconds
                        if (decoded.isFinite() && decoded != lastDecoded) {
                            lastDecoded = decoded
                            lastFrameWall = now
                        }
                        val reachedHorizon = decoded.isFinite() && decoded >= anchor.endSeconds - 0.15
                        val ended = scanner.playbackState == Player.STATE_ENDED
                        val stalled = now - lastFrameWall >= 2_200L && decoded.isFinite()
                        val timedOut = now - anchorStartWall >= anchorLimitMs
                        if (reachedHorizon || ended || stalled || timedOut) break

                        // Emit incremental progress during long anchors (e.g. short full-clip scan).
                        if (anchor.durationSeconds >= 30.0) {
                            val partial = withContext(Dispatchers.Default) { capture.softSpeechWindows(minRunSeconds = 5.0) }
                            val bins = partial.sumOf { it.speech.size }
                            if (bins - lastEmittedBins >= 8 * SPEECH_HZ) {
                                lastEmittedBins = bins
                                if (onProgress(ProbeProgress(existingWindows + partial, completed, totalPlanned, resolvedDuration, collectedPcmClips.toList()))) {
                                    return@withTimeout
                                }
                            }
                        }
                        delay(40)
                    }

                    runInterruptible(Dispatchers.IO) { capture.awaitNeuralIdle(timeoutMs = 700L) }
                    val probedWindows = withContext(Dispatchers.Default) { capture.softSpeechWindows(minRunSeconds = 4.5) }
                    completed++
                    completedAnchors = completed
                    plannedAnchors = max(totalPlanned, completed + queue.size)

                    val anchorEvidence = probedWindows.filter { w ->
                        val wEnd = w.start + w.speech.size.toDouble() / SPEECH_HZ
                        wEnd >= anchor.startSeconds - 2.0 && w.start <= anchor.endSeconds
                    }
                    if (collectedPcmClips.size < 5) {
                        capture.decodedDialoguePcm(preSeekFloor, anchor.endSeconds + 1.0)?.let { rawPcm ->
                            extractUsableClip(rawPcm, anchorEvidence)?.let { clip ->
                                if (collectedPcmClips.none { kotlin.math.abs(it.start - clip.start) < 8.0 }) {
                                    collectedPcmClips.add(clip)
                                }
                            }
                        }
                    }
                    if (silenceSkips < 3 && anchorEvidence.none { MultiWindowProbePlanner.isWindowInformative(it) }) {
                        MultiWindowProbePlanner.nextFallbackAnchor(anchor, resolvedDuration, visited + queue)?.let { alt ->
                            queue.addLast(alt)
                            silenceSkips++
                        }
                    }

                    val done = onProgress(
                        ProbeProgress(
                            windows = existingWindows + probedWindows,
                            anchorsCompleted = completed,
                            totalAnchors = max(totalPlanned, completed + queue.size),
                            mediaDurationSeconds = resolvedDuration,
                            pcmClips = collectedPcmClips.toList(),
                        )
                    )
                    if (done) return@withTimeout
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            val finalWindows = withContext(Dispatchers.Default) { capture.softSpeechWindows(minRunSeconds = 4.5) }
            if (collectedPcmClips.size < 5) {
                capture.decodedDialoguePcm(currentFloor, currentAnchorEnd + 2.0)?.let { rawPcm ->
                    extractUsableClip(rawPcm, finalWindows)?.let { clip ->
                        if (collectedPcmClips.none { kotlin.math.abs(it.start - clip.start) < 8.0 }) {
                            collectedPcmClips.add(clip)
                        }
                    }
                }
            }
            if (finalWindows.isNotEmpty() || collectedPcmClips.isNotEmpty()) {
                onProgress(
                    ProbeProgress(
                        windows = existingWindows + finalWindows,
                        anchorsCompleted = completedAnchors,
                        totalAnchors = max(plannedAnchors, completedAnchors.coerceAtLeast(1)),
                        mediaDurationSeconds = latestDuration,
                        pcmClips = collectedPcmClips.toList(),
                    )
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.i("AliflixAudioSync", "multi_window_probe_error:${error.javaClass.simpleName}")
        } finally {
            android.util.Log.i("AliflixAudioSync", "multi_window_probe_complete:${capture.diagnostics()},clips=${collectedPcmClips.size}")
            scanner.release()
            capture.close()
        }
    }
}
