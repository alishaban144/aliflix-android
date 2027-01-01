package com.aliflix.app.player

import kotlin.math.*

enum class SyncStatus {
    SYNCED,
    NO_DIALOGUE,
    NO_MATCH,
    AMBIGUOUS,
    INVALID_INPUT,
}

data class SyncRequest(
    val cues: List<SubtitleCue>,
    val windows: List<SpeechWindow>,
    val currentPositionSeconds: Double = Double.NaN,
    val mediaDurationSeconds: Double = Double.NaN,
    val completeReference: List<SubtitleCue>? = null,
    val maxOffsetSeconds: Double = SubtitleAudioSyncEngine.MAX_OFFSET_SECONDS,
    val allowLocalSceneFallback: Boolean = true,
    val requireWideSpan: Boolean = false,
    val verifyLargeOffset: Boolean = false,
    val allowAcousticPiecewise: Boolean = false,
)

data class SyncResult(
    val status: SyncStatus,
    val correction: AudioSubtitleCorrection? = null,
    val reason: String = "",
    val windowsUsed: Int = 0,
    val agreeingWindows: Int = 0,
    val score: Double = 0.0,
    val psr: Double = 0.0,
    val margin: Double = 0.0,
    val isLocalSceneOnly: Boolean = false,
)

/**
 * Unified 2-stage coarse-to-fine acoustic subtitle synchronization engine.
 *
 * Language-agnostic and 100% offline: aligns soft or binary speech-activity timelines
 * (Silero VAD / WebRTC / Spectral fallback) against sanitized subtitle dialogue intervals
 * (SRT, VTT, ASS/SSA, translated or original).
 *
 * Stage 1 (10 Hz coarse FFT): exact per-window normalized cross-correlation aggregated via
 * quality-weighted trimmed consensus so 1-2 noisy/music/SFX windows never veto clean dialogue.
 * Stage 2 (50 Hz fine dual-channel + parabolic refinement): combines speech-activity envelope
 * and silence-to-speech onset pulses (immune to reading-speed cue hangover) with Huber centering,
 * Peak-to-Sidelobe Ratio (PSR) gating, true-contradiction detection, framerate drift resolution,
 * piecewise edit segmentation, and commercial-break scene-local fallback.
 */
object SubtitleAudioSyncEngine {
    const val MAX_OFFSET_SECONDS = 600.0
    // Similar speech cadences across distant scenes are easy to confuse. Use
    // the wider search only when an independent transcript or reference can anchor it.
    const val UNVERIFIED_OFFSET_RADIUS_SECONDS = 30.0
    const val VERIFIED_OFFSET_RADIUS_SECONDS = 90.0
    private const val COARSE_HZ = 10
    private const val FINE_HZ = SPEECH_HZ // 50 Hz = 20 ms
    private const val FINE_RADIUS_SECONDS = 2.5
    private const val MAX_FITTING_WINDOWS = 24
    private const val ENV_WEIGHT = 0.72
    private const val ONSET_WEIGHT = 0.28

    // Note: 30/29.97 == 24/23.976 (1.001001) and 29.97/30 == 23.976/24 (0.999000),
    // and 29.97 NTSC telecine runs at 23.976 speed so PAL<->NTSC is 25/23.976 & 23.976/25.
    val STANDARD_RATES: List<Double> = listOf(
        1.0,
        25.0 / 24.0,
        24.0 / 25.0,
        25.0 / 23.976,
        23.976 / 25.0,
        24.0 / 23.976,
        23.976 / 24.0,
    )

    private data class AnalyzedWindow(
        val window: SpeechWindow,
        val durationSeconds: Double,
        val env10: DoubleArray,
        val onsets10: DoubleArray,
        val env50: DoubleArray,
        val onsets50: DoubleArray,
        val env10Mean: Double,
        val env10Energy: Double,
        val onset10Mean: Double,
        val onset10Energy: Double,
        val hasOnsets10: Boolean,
        val env50Mean: Double,
        val env50Energy: Double,
        val onset50Mean: Double,
        val onset50Energy: Double,
        val hasOnsets: Boolean,
        val weight: Double,
        val transitions: Int,
    ) {
        val midSeconds: Double get() = window.start + durationSeconds * 0.5
    }

    private data class CoarseCurve(
        val window: AnalyzedWindow,
        val scores: DoubleArray,
        val coverage: DoubleArray,
        val radiusBins: Int,
        val peakIdx: Int,
        val peakScore: Double,
        val peakPsr: Double,
    ) {
        fun offsetOf(index: Int): Double = (radiusBins - index).toDouble() / COARSE_HZ
        fun indexOf(offset: Double): Int = (radiusBins - offset * COARSE_HZ).roundToInt()
        fun scoreAt(offset: Double): Double = scores.getOrElse(indexOf(offset)) { -1.0 }
        fun isCaptionedAt(shift: Int): Boolean = coverage.getOrElse(shift) { 0.0 } in 0.03..0.96
        fun isCaptionedAtOffset(offset: Double): Boolean = isCaptionedAt(indexOf(offset))
    }

    private data class CoarsePeak(
        val offset: Double,
        val consensusScore: Double,
        val psr: Double,
        val rivalMargin: Double,
    )

    private data class FineWindowEval(
        val window: AnalyzedWindow,
        val coarse: CoarseCurve,
        val scoreAtModel: Double,
        val envAtModel: Double,
        val localPeakOffset: Double,
        val localPeakScore: Double,
        val captioned: Boolean,
    )

    private data class CandidateModel(
        val rate: Double,
        val offset: Double,
        val fineScore: Double,
        val psr: Double,
        val margin: Double,
        val agreeingCount: Int,
        val captionedCount: Int,
        val contradictionCount: Int,
        val evals: List<FineWindowEval>,
        val isStandardRate: Boolean,
    )

    fun align(request: SyncRequest, cancelled: () -> Unit = {}): SyncResult {
        cancelled()
        val rawCues = request.cues
        if (rawCues.size !in 4..25_000 || rawCues.any {
                !it.startSeconds.isFinite() || !it.endSeconds.isFinite() || it.endSeconds > SubtitleSpeechTimeline.MAX_TIMELINE_SECONDS
            }) {
            return SyncResult(SyncStatus.INVALID_INPUT, reason = "invalid_target_timeline")
        }

        val dialogueIntervals = SubtitleSpeechTimeline.sanitizeDialogueIntervals(rawCues)
        if (dialogueIntervals.size < 3) {
            return SyncResult(SyncStatus.NO_DIALOGUE, reason = "insufficient_dialogue_cues")
        }

        val cueStart = dialogueIntervals.first().startSeconds
        val cueEnd = dialogueIntervals.last().endSeconds
        val cueSpan = (cueEnd - cueStart).coerceAtLeast(1.0)
        val effectiveDuration = when {
            request.mediaDurationSeconds.isFinite() && request.mediaDurationSeconds > 0 ->
                max(request.mediaDurationSeconds, cueEnd)
            else -> cueEnd
        }
        val effectiveRadius = min(
            request.maxOffsetSeconds.coerceIn(10.0, MAX_OFFSET_SECONDS),
            max(60.0, min(MAX_OFFSET_SECONDS, effectiveDuration + 30.0)),
        )

        val allPrepared = prepareWindows(request.windows, effectiveDuration, cancelled)
        if (allPrepared.isEmpty()) {
            return SyncResult(SyncStatus.NO_DIALOGUE, reason = "no_informative_audio")
        }

        val holdout = if (request.verifyLargeOffset) {
            if (allPrepared.size < 5 || allPrepared.last().midSeconds - allPrepared.first().midSeconds < 90.0) {
                return SyncResult(SyncStatus.NO_MATCH, reason = "insufficient_independent_speech")
            }
            listOf(allPrepared.first(), allPrepared.last())
        } else emptyList()
        val training = allPrepared.filter { it !in holdout }
        val fitting = if (training.size <= MAX_FITTING_WINDOWS) training else {
            (0 until MAX_FITTING_WINDOWS).map { i ->
                training[i * (training.size - 1) / (MAX_FITTING_WINDOWS - 1)]
            }
        }
        val extra = training.filterNot { w -> fitting.any { it === w } }
        val shortClip = effectiveDuration < 90.0 || cueSpan < 90.0 ||
            fitting.sumOf { it.durationSeconds } < 30.0

        val globalResult = solveGlobal(
            rawCues = rawCues,
            intervals = dialogueIntervals,
            fitting = fitting,
            extra = extra,
            cueSpan = cueSpan,
            effectiveDuration = effectiveDuration,
            radiusSeconds = effectiveRadius,
            shortClip = shortClip,
            requireWideSpan = request.requireWideSpan,
            holdout = holdout,
            allowAcousticPiecewise = request.allowAcousticPiecewise,
            cancelled = cancelled,
        )
        if (globalResult.status == SyncStatus.SYNCED || globalResult.status == SyncStatus.AMBIGUOUS) {
            return globalResult
        }

        if (request.verifyLargeOffset) return globalResult

        // Fallback 1: Piecewise edit segmentation when a complete reference exists.
        if (request.completeReference != null && allPrepared.size >= 6) {
            cancelled()
            val legacyWindows = allPrepared.map { it.window }
            val piecewise = AdaptiveSubtitleSynchronizer.match(
                cues = rawCues,
                windows = legacyWindows,
                completeReference = request.completeReference,
                cancelled = cancelled,
            )
            piecewise.correction?.let { corr ->
                return SyncResult(
                    status = SyncStatus.SYNCED,
                    correction = corr,
                    reason = piecewise.reason,
                    windowsUsed = allPrepared.size,
                    agreeingWindows = allPrepared.size,
                    score = piecewise.score,
                    psr = 6.0,
                    margin = piecewise.margin,
                )
            }
        }

        // Fallback 2: Commercial-break / edit-cut scene-local recovery when global alignment fails
        // while local windows around playhead agree uniquely.
        if (request.allowLocalSceneFallback && request.currentPositionSeconds.isFinite()) {
            val local = solveLocalScene(
                intervals = dialogueIntervals,
                allPrepared = allPrepared,
                positionSeconds = request.currentPositionSeconds,
                radiusSeconds = effectiveRadius,
                cancelled = cancelled,
            )
            if (local != null) return local
        }

        return globalResult
    }

    private fun solveGlobal(
        rawCues: List<SubtitleCue>,
        intervals: List<SubtitleCue>,
        fitting: List<AnalyzedWindow>,
        extra: List<AnalyzedWindow>,
        cueSpan: Double,
        effectiveDuration: Double,
        radiusSeconds: Double,
        shortClip: Boolean,
        requireWideSpan: Boolean,
        holdout: List<AnalyzedWindow>,
        allowAcousticPiecewise: Boolean,
        cancelled: () -> Unit,
    ): SyncResult {
        val span = if (fitting.size >= 2) fitting.last().midSeconds - fitting.first().midSeconds else 0.0
        if (requireWideSpan && effectiveDuration >= 180.0 && (fitting.size < 3 || span < 45.0)) {
            return SyncResult(SyncStatus.NO_MATCH, reason = "awaiting_wide_span", windowsUsed = fitting.size + extra.size)
        }
        val candidateRates = STANDARD_RATES.toMutableList()
        val acceptedModels = mutableListOf<CandidateModel>()
        val rejections = mutableListOf<String>()
        var sawContradiction = false
        var bestSeenScore = 0.0
        var bestSeenPsr = 0.0
        var bimodalAcousticCurves: List<CoarseCurve>? = null

        var rateIdx = 0
        while (rateIdx < candidateRates.size) {
            val rate = candidateRates[rateIdx++]
            cancelled()
            if (rate != 1.0) {
                val minDrift = if (abs(rate - 1.0) < 0.002) 0.35 else 0.65
                // Allow standard FPS drift detection across 2 widely separated windows (>= 120 s span)
                // when slow streams only delivered 2 distant dialogue pockets.
                val minWindowsForRate = if (rate in STANDARD_RATES && span >= 120.0) 2 else 3
                if (fitting.size < minWindowsForRate || span * abs(rate - 1.0) < minDrift) continue
            }

            val curves = fitting.map { computeCoarseCurve(intervals, it, rate, radiusSeconds, cancelled) }
            if (rate == 1.0) {
                if (fitting.size >= 4 && span >= 45.0) {
                    proposeRansacSlopeRate(curves)?.let { inferred ->
                        if (inferred in 0.92..1.08 && candidateRates.none { abs(it - inferred) < 0.00025 }) {
                            candidateRates.add(inferred)
                        }
                    }
                }
                if (hasBimodalCutClusters(curves)) {
                    sawContradiction = true
                    bimodalAcousticCurves = curves
                    rejections.add("contradiction:bimodal_cut")
                    continue
                }
            }

            val coarsePeaks = findCoarseConsensusPeaks(curves, cancelled)
            if (coarsePeaks.isEmpty()) {
                rejections.add("no_coarse_peaks:$rate")
                continue
            }

            for (peak in coarsePeaks) {
                cancelled()
                bestSeenPsr = max(bestSeenPsr, peak.psr)
                val evaluated = evaluateFineCandidate(
                    intervals = intervals,
                    curves = curves,
                    rate = rate,
                    coarsePeak = peak,
                    cueSpan = cueSpan,
                    span = span,
                    shortClip = shortClip,
                    isStandardRate = rate in STANDARD_RATES,
                    cancelled = cancelled,
                    onReject = { reason ->
                        rejections.add(reason)
                        if (reason.startsWith("contradiction")) sawContradiction = true
                    },
                )
                if (evaluated != null) {
                    bestSeenScore = max(bestSeenScore, evaluated.fineScore)
                    if (abs(evaluated.offset) > radiusSeconds) continue
                    if (holdout.isNotEmpty() &&
                        (abs(evaluated.offset) <= UNVERIFIED_OFFSET_RADIUS_SECONDS ||
                            evaluated.agreeingCount < 3 || !verifyLargeOffset(intervals, holdout, evaluated, radiusSeconds, cancelled))) continue
                    if (verifyExtraWindows(intervals, extra, evaluated.rate, evaluated.offset, radiusSeconds, cancelled)) {
                        acceptedModels.add(evaluated)
                    } else {
                        rejections.add("extra_window_contradiction:$rate")
                        sawContradiction = true
                    }
                }
            }
        }

        if (acceptedModels.isEmpty()) {
            // Acoustic ALASS-style piecewise commercial-break recovery when explicitly enabled
            // (Layer 3 after candidate switching) and strong rate=1.0 peaks form >= 2 clean act-break clusters.
            val cutCurves = if (allowAcousticPiecewise) bimodalAcousticCurves else null
            if (cutCurves != null && holdout.isEmpty()) {
                val anchors = cutCurves.filter { it.peakScore >= 0.45 && it.peakPsr >= 3.6 }.map { c ->
                    val off = c.offsetOf(c.peakIdx)
                    PiecewiseActBreakAligner.SyncAnchor(
                        audioTime = c.window.midSeconds,
                        subTime = c.window.midSeconds - off,
                        weight = (c.peakScore * c.peakPsr * 4.0).coerceIn(6.0, 24.0),
                        source = "acoustic_cut",
                    )
                }
                val piecewise = PiecewiseActBreakAligner.solve(
                    cues = rawCues,
                    anchors = anchors,
                    speechWindows = fitting.map { it.window },
                )
                if (piecewise != null) {
                    return SyncResult(
                        status = SyncStatus.SYNCED,
                        correction = piecewise,
                        reason = "acoustic_piecewise_act_breaks",
                        windowsUsed = fitting.size + extra.size,
                        agreeingWindows = anchors.size,
                        score = piecewise.confidence,
                        psr = cutCurves.maxOf { it.peakPsr },
                        margin = 0.15,
                    )
                }
            }
            val reason = if (sawContradiction) {
                "contradiction:${rejections.distinct().take(4).joinToString(";")}"
            } else {
                "no_verified_match:${rejections.distinct().take(4).joinToString(";")}"
            }
            return SyncResult(
                status = SyncStatus.NO_MATCH,
                reason = reason,
                windowsUsed = fitting.size + extra.size,
                score = bestSeenScore,
                psr = bestSeenPsr,
            )
        }

        // Rank models: slight Occam preference for rate == 1.0 over non-unit rates,
        // and for standard FPS ratios over arbitrary OLS slopes.
        fun modelRank(m: CandidateModel): Double {
            val complexityPenalty = when {
                m.rate == 1.0 -> 0.0
                m.isStandardRate -> 0.025
                else -> 0.045
            }
            val agreementRatio = m.agreeingCount.toDouble() / m.captionedCount.coerceAtLeast(1)
            return m.fineScore * 0.70 + agreementRatio * 0.25 + min(m.psr / 25.0, 0.25) - complexityPenalty
        }

        val ranked = acceptedModels.sortedByDescending(::modelRank)
        val best = ranked.first()

        // Ambiguity check: reject if a materially different timing model achieves a nearly tied rank.
        // A strictly worse-scoring non-unit rate never invalidates a clean rate == 1.0 fit.
        val firstCueT = rawCues.first().startSeconds
        val lastCueT = rawCues.maxOf { it.endSeconds }
        val ambiguous = ranked.drop(1).any { other ->
            val diverges = abs((other.rate - best.rate) * firstCueT + other.offset - best.offset) > 0.85 ||
                abs((other.rate - best.rate) * lastCueT + other.offset - best.offset) > 0.85 ||
                fitting.any { w ->
                    val subBest = (w.midSeconds - best.offset) / best.rate
                    abs(subBest * other.rate + other.offset - w.midSeconds) > 0.85
                }
            val nonUnitChallengingUnit = best.rate == 1.0 && other.rate != 1.0
            diverges && modelRank(other) >= modelRank(best) - 0.022 &&
                if (nonUnitChallengingUnit) other.fineScore > best.fineScore + 0.005
                else other.fineScore >= best.fineScore - 0.025
        }
        if (ambiguous) {
            return SyncResult(
                status = SyncStatus.AMBIGUOUS,
                reason = "ambiguous_timing_models",
                windowsUsed = fitting.size + extra.size,
                agreeingWindows = best.agreeingCount,
                score = best.fineScore,
                psr = best.psr,
                margin = best.margin,
            )
        }

        val calibratedConfidence = calibrateConfidence(best.fineScore, best.psr, best.agreeingCount, best.captionedCount)
        val modelTag = if (abs(best.rate - 1.0) < 0.0002) "offset" else "drift"
        val correction = AudioSubtitleCorrection(
            offset = best.offset,
            rate = best.rate,
            confidence = calibratedConfidence,
            model = modelTag,
        )
        return SyncResult(
            status = SyncStatus.SYNCED,
            correction = correction,
            reason = "verified_$modelTag",
            windowsUsed = fitting.size + extra.size,
            agreeingWindows = best.agreeingCount,
            score = best.fineScore,
            psr = best.psr,
            margin = best.margin,
        )
    }

    /**
     * When global sync detects a clean edit/commercial-break contradiction between distant scenes,
     * attempt a strict high-PSR constant-offset fit solely on windows near the current playhead.
     */
    private fun solveLocalScene(
        intervals: List<SubtitleCue>,
        allPrepared: List<AnalyzedWindow>,
        positionSeconds: Double,
        radiusSeconds: Double,
        cancelled: () -> Unit,
    ): SyncResult? {
        val local = allPrepared.filter {
            it.midSeconds in (positionSeconds - 50.0)..(positionSeconds + 80.0)
        }
        val localWindows = if (local.size >= 2) local else {
            // Split a single long local window into two halves for independent local verification.
            val near = local.singleOrNull() ?: return null
            splitWindowAtSpeechEnergyMidpoint(near.window, cancelled)
                .mapNotNull { analyzeWindow(it) }
        }
        if (localWindows.size < 2 || localWindows.sumOf { it.durationSeconds } < 14.0) return null

        val curves = localWindows.map { computeCoarseCurve(intervals, it, 1.0, radiusSeconds, cancelled) }
        val peaks = findCoarseConsensusPeaks(curves, cancelled)
        for (peak in peaks) {
            if (peak.psr < 4.8 || peak.rivalMargin < 0.075) continue
            val eval = evaluateFineCandidate(
                intervals = intervals,
                curves = curves,
                rate = 1.0,
                coarsePeak = peak,
                cueSpan = 120.0,
                span = localWindows.last().midSeconds - localWindows.first().midSeconds,
                shortClip = true,
                isStandardRate = true,
                cancelled = cancelled,
                onReject = {},
            ) ?: continue
            // Require every local window to agree tightly with zero local contradictions.
            if (eval.contradictionCount > 0 || eval.agreeingCount < eval.captionedCount) continue
            val maxSpread = eval.evals.filter { it.captioned }
                .maxOfOrNull { abs(it.localPeakOffset - eval.offset) } ?: Double.POSITIVE_INFINITY
            if (maxSpread > 0.45) continue
            val confidence = calibrateConfidence(eval.fineScore, eval.psr, eval.agreeingCount, eval.captionedCount)
            return SyncResult(
                status = SyncStatus.SYNCED,
                correction = AudioSubtitleCorrection(eval.offset, 1.0, confidence, model = "local_scene"),
                reason = "verified_local_scene",
                windowsUsed = localWindows.size,
                agreeingWindows = eval.agreeingCount,
                score = eval.fineScore,
                psr = eval.psr,
                margin = eval.margin,
                isLocalSceneOnly = true,
            )
        }
        return null
    }

    /**
     * Merge contiguous speech runs (<= 40 ms gap bridged, never bridging seek gaps),
     * slice into well-sized windows, and score each window's dialogue richness.
     */
    private fun prepareWindows(
        raw: List<SpeechWindow>,
        effectiveDuration: Double,
        cancelled: () -> Unit,
    ): List<AnalyzedWindow> {
        val clean = raw
            .filter { w ->
                w.start.isFinite() && w.start >= 0.0 && w.speech.size >= 4 * SPEECH_HZ &&
                    w.speech.all { it.isFinite() && it in 0.0..1.0 }
            }
            .sortedBy { it.start }
        if (clean.isEmpty()) return emptyList()

        // Merge contiguous or overlapping runs from the same continuous audio timeline.
        val merged = mutableListOf<SpeechWindow>()
        for (w in clean) {
            val prev = merged.lastOrNull()
            if (prev == null) {
                merged.add(SpeechWindow(w.start, w.speech.copyOf()))
                continue
            }
            val prevEnd = prev.start + prev.speech.size.toDouble() / SPEECH_HZ
            val gap = w.start - prevEnd
            when {
                gap <= -0.02 -> {
                    // Partial or full overlap: append only the strictly newer tail.
                    val newStartBin = ((prevEnd - w.start) * SPEECH_HZ).roundToInt().coerceAtLeast(0)
                    if (newStartBin < w.speech.size) {
                        val tail = w.speech.copyOfRange(newStartBin, w.speech.size)
                        merged[merged.lastIndex] = SpeechWindow(prev.start, prev.speech + tail)
                    }
                }
                gap <= 0.045 -> {
                    // Sub-45 ms framing jitter: fill up to 2 bins linearly and join cleanly.
                    val gapBins = (gap * SPEECH_HZ).roundToInt().coerceIn(0, 2)
                    val bridge = DoubleArray(gapBins) { i ->
                        val t = (i + 1.0) / (gapBins + 1.0)
                        prev.speech.last() * (1.0 - t) + w.speech.first() * t
                    }
                    merged[merged.lastIndex] = SpeechWindow(prev.start, prev.speech + bridge + w.speech)
                }
                else -> merged.add(SpeechWindow(w.start, w.speech.copyOf()))
            }
        }

        val totalSeconds = merged.sumOf { it.speech.size }.toDouble() / SPEECH_HZ
        val targetSliceSeconds = when {
            totalSeconds >= 60.0 -> 20
            totalSeconds >= 30.0 -> 12
            totalSeconds >= 18.0 -> 6
            else -> 6
        }
        val minSliceBins = (min(targetSliceSeconds, 6) * SPEECH_HZ)
        val sliceBins = targetSliceSeconds * SPEECH_HZ

        val sliced = mutableListOf<SpeechWindow>()
        for (run in merged) {
            cancelled()
            if (run.speech.size < minSliceBins) continue
            if (run.speech.size < sliceBins + minSliceBins) {
                sliced.add(run)
                continue
            }
            var pos = 0
            while (pos < run.speech.size) {
                val remaining = run.speech.size - pos
                if (remaining < minSliceBins) break
                val take = if (remaining < sliceBins + minSliceBins) remaining else sliceBins
                sliced.add(SpeechWindow(run.start + pos.toDouble() / SPEECH_HZ, run.speech.copyOfRange(pos, pos + take)))
                pos += take
            }
        }

        var analyzed = sliced.mapNotNull { analyzeWindow(it) }
        // Short-clip or single-run recovery: if we only ended up with 1 rich window >= 10 s,
        // split it at its speech-energy median so both halves carry real dialogue for verification.
        if (analyzed.size == 1 && analyzed[0].durationSeconds >= 10.0) {
            val halves = splitWindowAtSpeechEnergyMidpoint(analyzed[0].window, cancelled)
                .mapNotNull { analyzeWindow(it) }
            if (halves.size == 2) analyzed = halves
        } else if (analyzed.size == 2 && totalSeconds >= 18.0 && effectiveDuration >= 90.0) {
            // Keep 2 windows if both are clean; also allow splitting a long >= 24 s window for 3-way check.
            val splitThree = merged.flatMap { run ->
                if (run.speech.size >= 18 * SPEECH_HZ) {
                    val part = run.speech.size / 3
                    (0 until 3).map { i ->
                        val from = i * part
                        val until = if (i == 2) run.speech.size else (i + 1) * part
                        SpeechWindow(run.start + from.toDouble() / SPEECH_HZ, run.speech.copyOfRange(from, until))
                    }
                } else listOf(run)
            }.mapNotNull { analyzeWindow(it) }
            if (splitThree.size >= 3) analyzed = splitThree
        }

        return analyzed
    }

    private fun splitWindowAtSpeechEnergyMidpoint(
        window: SpeechWindow,
        cancelled: () -> Unit,
    ): List<SpeechWindow> {
        cancelled()
        val n = window.speech.size
        val minHalf = 5 * SPEECH_HZ
        if (n < 2 * minHalf) return listOf(window)
        var total = 0.0
        for (v in window.speech) total += v
        if (total < 1.0) return listOf(window)
        var acc = 0.0
        var split = n / 2
        for (i in 0 until n) {
            acc += window.speech[i]
            if (acc >= total * 0.5) {
                split = i.coerceIn(minHalf, n - minHalf)
                break
            }
        }
        return listOf(
            SpeechWindow(window.start, window.speech.copyOfRange(0, split)),
            SpeechWindow(window.start + split.toDouble() / SPEECH_HZ, window.speech.copyOfRange(split, n)),
        )
    }

    private fun analyzeWindow(window: SpeechWindow): AnalyzedWindow? {
        val duration = window.speech.size.toDouble() / SPEECH_HZ
        if (duration < 4.5) return null
        val env50 = SubtitleSpeechTimeline.buildAudioEnvelope(window.speech, FINE_HZ)
        val env10 = SubtitleSpeechTimeline.buildAudioEnvelope(window.speech, COARSE_HZ)
        if (env10.size < 40) return null

        val mean10 = env10.average()
        if (mean10 !in 0.03..0.95) return null
        val energy10 = varianceSum(env10, mean10)
        if (energy10 / env10.size < 0.006) return null

        val mean50 = env50.average()
        val energy50 = varianceSum(env50, mean50)
        if (energy50 < 2.0) return null

        // Count real speech-turn transitions on the smoothed 10 Hz envelope (rejects flat silence/drones
        // while preserving monologue windows that cross a slice boundary with 1 clean onset or offset).
        var transitions = 0
        var high = env10[0] >= 0.35
        for (i in 1 until env10.size) {
            if (!high && env10[i] >= 0.45) { transitions++; high = true }
            else if (high && env10[i] <= 0.22) { transitions++; high = false }
        }
        if (transitions < 1) return null

        val onsets10 = SubtitleSpeechTimeline.buildAudioOnsets(window.speech, COARSE_HZ)
        val onset10Mean = onsets10.average()
        val onset10Energy = varianceSum(onsets10, onset10Mean)
        val hasOnsets10 = onset10Energy >= 0.45 && onsets10.max() >= 0.30

        val onsets50 = SubtitleSpeechTimeline.buildAudioOnsets(window.speech, FINE_HZ)
        val onsetMean = onsets50.average()
        val onsetEnergy = varianceSum(onsets50, onsetMean)
        val hasOnsets = onsetEnergy >= 2.0 && onsets50.max() >= 0.30

        val richness = (0.45 + 0.55 * min(1.0, transitions / 8.0) * min(1.0, duration / 20.0))
            .coerceIn(0.4, 1.0)
        return AnalyzedWindow(
            window = window,
            durationSeconds = duration,
            env10 = env10,
            onsets10 = onsets10,
            env50 = env50,
            onsets50 = onsets50,
            env10Mean = mean10,
            env10Energy = energy10,
            onset10Mean = onset10Mean,
            onset10Energy = onset10Energy,
            hasOnsets10 = hasOnsets10,
            env50Mean = mean50,
            env50Energy = energy50,
            onset50Mean = onsetMean,
            onset50Energy = onsetEnergy,
            hasOnsets = hasOnsets,
            weight = richness,
            transitions = transitions,
        )
    }

    private fun computeCoarseCurve(
        intervals: List<SubtitleCue>,
        window: AnalyzedWindow,
        rate: Double,
        radiusSeconds: Double,
        cancelled: () -> Unit,
    ): CoarseCurve {
        cancelled()
        val a = window.env10
        val radiusBins = (radiusSeconds * COARSE_HZ).roundToInt()
        val start = window.window.start - radiusSeconds
        val binCount = a.size + 2 * radiusBins
        val b = SubtitleSpeechTimeline.buildSubtitleEnvelope(
            intervals = intervals,
            startSeconds = start,
            binCount = binCount,
            hz = COARSE_HZ,
            rate = rate,
        )
        val cross = AudioSubtitleAlignment.crossCorrelate(a, b, cancelled)
        val prefix = DoubleArray(b.size + 1)
        val squared = DoubleArray(b.size + 1)
        for (i in b.indices) {
            prefix[i + 1] = prefix[i] + b[i]
            squared[i + 1] = squared[i] + b[i] * b[i]
        }
        val onsetScores = if (window.hasOnsets10) {
            val bOnset = SubtitleSpeechTimeline.buildSubtitleOnsets(intervals, start, binCount, COARSE_HZ, rate)
            normalizedCorrelation(window.onsets10, window.onset10Mean, window.onset10Energy, bOnset, cancelled, minVariance = 0.30)
        } else null

        val aSum = window.env10Mean * a.size
        val aEnergy = window.env10Energy
        val shifts = 2 * radiusBins + 1
        val scores = DoubleArray(shifts)
        val coverage = DoubleArray(shifts)
        var peakIdx = 0
        var peakScore = -1.0
        var validCount = 0
        var bgSum = 0.0
        var bgSqSum = 0.0

        for (shift in 0 until shifts) {
            if (shift and 255 == 0) cancelled()
            val bSum = prefix[shift + a.size] - prefix[shift]
            val cov = bSum / a.size
            coverage[shift] = cov
            val bVar = squared[shift + a.size] - squared[shift] - bSum * bSum / a.size
            val envR = if (aEnergy < 0.25 || bVar < 0.25 || cov !in 0.03..0.96) {
                -1.0
            } else {
                ((cross[shift] - aSum * bSum / a.size) / sqrt(aEnergy * bVar)).coerceIn(-1.0, 1.0)
            }
            val r = if (envR <= -0.999) {
                -1.0
            } else {
                val onsetR = onsetScores?.getOrElse(shift) { -1.0 } ?: -1.0
                if (onsetR > -0.999) 0.68 * envR + 0.32 * onsetR else envR
            }
            scores[shift] = r
            if (r > -0.999) {
                validCount++
                bgSum += r
                bgSqSum += r * r
                if (r > peakScore) {
                    peakScore = r
                    peakIdx = shift
                }
            }
        }

        // Compute individual Peak-to-Sidelobe Ratio excluding ±2.5 s around peak.
        var exclSum = 0.0
        var exclSq = 0.0
        var exclCount = 0
        val exclRadius = (2.5 * COARSE_HZ).roundToInt()
        for (shift in max(0, peakIdx - exclRadius)..min(shifts - 1, peakIdx + exclRadius)) {
            val r = scores[shift]
            if (r > -0.999) {
                exclSum += r
                exclSq += r * r
                exclCount++
            }
        }
        val bgN = validCount - exclCount
        val peakPsr = if (bgN >= 20 && peakScore > -0.999) {
            val mean = (bgSum - exclSum) / bgN
            val variance = ((bgSqSum - exclSq) / bgN - mean * mean).coerceAtLeast(1e-6)
            (peakScore - mean) / sqrt(variance)
        } else 0.0

        return CoarseCurve(window, scores, coverage, radiusBins, peakIdx, peakScore, peakPsr)
    }

    /**
     * Quality-weighted trimmed consensus across all windows at Stage 1 (10 Hz).
     * Downweights the bottom 1-2 outlier windows (music/SFX corruption) so clean dialogue
     * dominates the global peak, then extracts the top 8 distinct coarse offset candidates.
     */
    private fun findCoarseConsensusPeaks(
        curves: List<CoarseCurve>,
        cancelled: () -> Unit,
    ): List<CoarsePeak> {
        val k = curves.size
        if (k == 0) return emptyList()
        val shifts = curves.first().scores.size
        val minCaptioned = when {
            k >= 4 -> max(2, ceil(k * 0.55).toInt())
            k == 3 -> 2
            else -> k
        }
        val consensus = DoubleArray(shifts) { -2.0 }
        val scratchScores = DoubleArray(k)
        val scratchWeights = DoubleArray(k)
        var validCount = 0
        var bgSum = 0.0
        var bgSqSum = 0.0

        for (shift in 0 until shifts) {
            if (shift and 255 == 0) cancelled()
            var n = 0
            for (c in curves) {
                if (c.isCaptionedAt(shift) && c.scores[shift] > -0.999) {
                    scratchScores[n] = c.scores[shift]
                    scratchWeights[n] = c.window.weight
                    n++
                }
            }
            if (n < minCaptioned) continue

            // Downweight up to floor(n * 0.25) lowest windows (at most 2) to 0.15x so
            // 1-2 noisy/singing windows cannot drag down 4+ agreeing dialogue windows.
            val trimCount = when {
                n >= 6 -> 2
                n >= 4 -> 1
                else -> 0
            }
            val value = if (trimCount == 0) {
                var num = 0.0; var den = 0.0
                for (i in 0 until n) { num += scratchScores[i] * scratchWeights[i]; den += scratchWeights[i] }
                num / den
            } else {
                // Insertion-sort small n <= 24 by score ascending
                for (i in 1 until n) {
                    val sv = scratchScores[i]; val wv = scratchWeights[i]
                    var j = i - 1
                    while (j >= 0 && scratchScores[j] > sv) {
                        scratchScores[j + 1] = scratchScores[j]
                        scratchWeights[j + 1] = scratchWeights[j]
                        j--
                    }
                    scratchScores[j + 1] = sv
                    scratchWeights[j + 1] = wv
                }
                var num = 0.0; var den = 0.0
                for (i in 0 until n) {
                    val scale = if (i < trimCount) 0.15 else 1.0
                    val w = scratchWeights[i] * scale
                    num += scratchScores[i] * w
                    den += w
                }
                num / den
            }
            consensus[shift] = value
            validCount++
            bgSum += value
            bgSqSum += value * value
        }

        if (validCount < 15) return emptyList()

        // Non-maximum suppression: extract top 8 peaks separated by at least 1.5 s.
        val nmsRadius = (1.5 * COARSE_HZ).roundToInt()
        val rivalExclusion = (1.0 * COARSE_HZ).roundToInt()
        val suppressed = BooleanArray(shifts)
        val peaks = mutableListOf<CoarsePeak>()
        val radiusBins = curves.first().radiusBins

        repeat(8) {
            var bestIdx = -1
            var bestVal = -1.5
            for (shift in 1 until shifts - 1) {
                if (!suppressed[shift] && consensus[shift] > bestVal) {
                    bestVal = consensus[shift]
                    bestIdx = shift
                }
            }
            if (bestIdx < 0 || bestVal < 0.18) return@repeat

            // Compute exact rival (best score outside ±1.0 s) and PSR (excluding ±2.5 s).
            var rival = -1.0
            for (shift in 0 until shifts) {
                if (abs(shift - bestIdx) > rivalExclusion && consensus[shift] > rival) {
                    rival = consensus[shift]
                }
            }
            val psrExclRadius = (2.5 * COARSE_HZ).roundToInt()
            var exclSum = 0.0; var exclSq = 0.0; var exclN = 0
            for (shift in max(0, bestIdx - psrExclRadius)..min(shifts - 1, bestIdx + psrExclRadius)) {
                val v = consensus[shift]
                if (v > -1.5) { exclSum += v; exclSq += v * v; exclN++ }
            }
            val bgN = validCount - exclN
            val psr = if (bgN >= 15) {
                val mean = (bgSum - exclSum) / bgN
                val variance = ((bgSqSum - exclSq) / bgN - mean * mean).coerceAtLeast(1e-6)
                (bestVal - mean) / sqrt(variance)
            } else 0.0

            val subBin = AudioSubtitleAlignment.parabolicSubBin(consensus, bestIdx)
            val offset = (radiusBins - (bestIdx + subBin)) / COARSE_HZ.toDouble()
            peaks.add(CoarsePeak(offset, bestVal, psr, bestVal - rival))

            for (s in max(0, bestIdx - nmsRadius)..min(shifts - 1, bestIdx + nmsRadius)) {
                suppressed[s] = true
            }
        }
        return peaks
    }

    /**
     * RANSAC slope proposal from strong individual Stage-1 window peaks.
     * Unlike naive OLS, ignores 1-2 noisy/music outlier windows cleanly.
     */
    private fun proposeRansacSlopeRate(curves: List<CoarseCurve>): Double? {
        val anchors = curves.filter { it.peakScore >= 0.36 && it.peakPsr >= 3.8 }
        if (anchors.size < 3) return null
        val xs = anchors.map { it.window.midSeconds - it.offsetOf(it.peakIdx) }
        val ys = anchors.map { it.offsetOf(it.peakIdx) }

        var bestInliers = emptyList<Int>()
        for (i in anchors.indices) {
            for (j in i + 1 until anchors.size) {
                val dx = xs[j] - xs[i]
                if (abs(dx) < 30.0) continue
                val slope = (ys[j] - ys[i]) / dx
                val rate = 1.0 + slope
                if (rate !in 0.92..1.08) continue
                val intercept = ys[i] - slope * xs[i]
                val inliers = anchors.indices.filter { k -> abs(ys[k] - (slope * xs[k] + intercept)) <= 0.65 }
                if (inliers.size > bestInliers.size) bestInliers = inliers
            }
        }
        if (bestInliers.size < 3) return null
        val xSpan = bestInliers.maxOf { xs[it] } - bestInliers.minOf { xs[it] }
        if (xSpan < 45.0) return null
        val xm = bestInliers.map { xs[it] }.average()
        val ym = bestInliers.map { ys[it] }.average()
        val denom = bestInliers.sumOf { (xs[it] - xm).pow(2) }
        if (denom <= 1e-6) return null
        val slope = bestInliers.sumOf { (xs[it] - xm) * (ys[it] - ym) } / denom
        val inferred = 1.0 + slope
        return inferred.takeIf { it in 0.92..1.08 && abs(it - 1.0) >= 0.0004 }
    }

    /** Detect whether strong individual rate=1.0 window peaks form >= 2 conflicting offset clusters (commercial break / cut). */
    private fun hasBimodalCutClusters(curves: List<CoarseCurve>): Boolean {
        val strong = curves.filter { it.peakScore >= 0.45 && it.peakPsr >= 3.6 }
        if (strong.size < 4) return false
        val clusters = mutableListOf<MutableList<Double>>()
        for (c in strong) {
            val off = c.offsetOf(c.peakIdx)
            val existing = clusters.firstOrNull { cluster -> abs(cluster.average() - off) <= 0.75 }
            if (existing != null) existing.add(off) else clusters.add(mutableListOf(off))
        }
        val significant = clusters.filter { it.size >= 2 }
        return significant.size >= 2 &&
            abs(significant[0].average() - significant[1].average()) >= 1.2
    }

    /**
     * Stage 2: 50 Hz (20 ms) dual-channel (envelope + onset) refinement with parabolic sub-bin
     * interpolation, Huber-weighted centering, majority agreement, contradiction veto, and drift check.
     */
    private fun evaluateFineCandidate(
        intervals: List<SubtitleCue>,
        curves: List<CoarseCurve>,
        rate: Double,
        coarsePeak: CoarsePeak,
        cueSpan: Double,
        span: Double,
        shortClip: Boolean,
        isStandardRate: Boolean,
        cancelled: () -> Unit,
        onReject: (String) -> Unit,
    ): CandidateModel? {
        val k = curves.size
        val minPsr = when {
            k <= 1 -> 6.5
            k == 2 -> 5.3
            rate != 1.0 -> 5.4
            shortClip -> 4.3
            else -> 4.35
        }
        val minMargin = when {
            k <= 2 -> 0.075
            rate != 1.0 -> 0.065
            shortClip -> 0.06
            else -> 0.055
        }
        // Sparse films and short clips have higher finite-sample background variance across lags,
        // so also accept a dominant rate=1.0 correlation peak with huge margin over every rival
        // (still subject to full Stage-2 fine verification, agreement, and own-peak confirmation).
        val strongDominantPeak = rate == 1.0 &&
            coarsePeak.consensusScore >= 0.54 &&
            coarsePeak.rivalMargin >= 0.16 &&
            coarsePeak.psr >= 3.2
        if (coarsePeak.psr < minPsr && !strongDominantPeak) {
            onReject("low_psr:$rate:${"%.2f".format(coarsePeak.psr)}")
            return null
        }
        if (coarsePeak.rivalMargin < minMargin) {
            onReject("low_margin:$rate:${"%.3f".format(coarsePeak.rivalMargin)}")
            return null
        }

        val fineRadiusBins = (FINE_RADIUS_SECONDS * FINE_HZ).roundToInt() // 125 bins = ±2.5 s
        val fineShifts = 2 * fineRadiusBins + 1
        val fineCurves = ArrayList<Triple<CoarseCurve, DoubleArray, DoubleArray>>(k)

        for (coarse in curves) {
            cancelled()
            val w = coarse.window
            val subStart = w.window.start - coarsePeak.offset - FINE_RADIUS_SECONDS
            val binCount = w.env50.size + 2 * fineRadiusBins
            val bEnv = SubtitleSpeechTimeline.buildSubtitleEnvelope(intervals, subStart, binCount, FINE_HZ, rate)
            val envScores = normalizedCorrelation(w.env50, w.env50Mean, w.env50Energy, bEnv, cancelled)
            val combined = if (w.hasOnsets) {
                val bOnset = SubtitleSpeechTimeline.buildSubtitleOnsets(intervals, subStart, binCount, FINE_HZ, rate)
                val onsetScores = normalizedCorrelation(w.onsets50, w.onset50Mean, w.onset50Energy, bOnset, cancelled, minVariance = 0.15)
                DoubleArray(fineShifts) { s ->
                    val e = envScores[s]
                    val o = onsetScores[s]
                    when {
                        e <= -0.999 -> -1.0
                        o <= -0.999 -> e
                        else -> ENV_WEIGHT * e + ONSET_WEIGHT * o
                    }
                }
            } else envScores
            fineCurves.add(Triple(coarse, combined, envScores))
        }

        // Compute trimmed weighted fine consensus curve to locate exact global fine peak.
        val jointFine = DoubleArray(fineShifts) { -2.0 }
        val tmpScores = DoubleArray(k)
        val tmpWeights = DoubleArray(k)
        for (shift in 0 until fineShifts) {
            var n = 0
            for ((coarse, combined, _) in fineCurves) {
                if (combined[shift] > -0.999) {
                    tmpScores[n] = combined[shift]
                    tmpWeights[n] = coarse.window.weight
                    n++
                }
            }
            if (n < min(k, 2)) continue
            val trim = when { n >= 6 -> 2; n >= 4 -> 1; else -> 0 }
            jointFine[shift] = trimmedWeightedMean(tmpScores, tmpWeights, n, trim)
        }

        var bestFineIdx = fineRadiusBins
        var bestFineVal = -2.0
        for (shift in 1 until fineShifts - 1) {
            if (jointFine[shift] > bestFineVal) {
                bestFineVal = jointFine[shift]
                bestFineIdx = shift
            }
        }
        if (bestFineVal < 0.28) {
            onReject("weak_fine_peak:$rate:${"%.3f".format(bestFineVal)}")
            return null
        }

        val fineSubBin = AudioSubtitleAlignment.parabolicSubBin(jointFine, bestFineIdx)
        val initialRefinedOffset = coarsePeak.offset + (fineRadiusBins - (bestFineIdx + fineSubBin)) / FINE_HZ.toDouble()
        if (abs(initialRefinedOffset) > MAX_OFFSET_SECONDS) {
            onReject("offset_out_of_bounds:$initialRefinedOffset")
            return null
        }

        // Measure each window's fine peak & score near initialRefinedOffset.
        val rawEvals = fineCurves.map { (coarse, combined, envScores) ->
            val modelIdx = (fineRadiusBins - (initialRefinedOffset - coarsePeak.offset) * FINE_HZ).roundToInt()
                .coerceIn(0, fineShifts - 1)
            var locPeakIdx = modelIdx
            var locPeakVal = combined[modelIdx]
            for (s in combined.indices) {
                if (combined[s] > locPeakVal) { locPeakVal = combined[s]; locPeakIdx = s }
            }
            val locSub = AudioSubtitleAlignment.parabolicSubBin(combined, locPeakIdx)
            val locOffset = coarsePeak.offset + (fineRadiusBins - (locPeakIdx + locSub)) / FINE_HZ.toDouble()
            val captioned = coarse.isCaptionedAtOffset(initialRefinedOffset) && combined[modelIdx] > -0.999
            FineWindowEval(
                window = coarse.window,
                coarse = coarse,
                scoreAtModel = combined[modelIdx],
                envAtModel = envScores[modelIdx],
                localPeakOffset = locOffset,
                localPeakScore = locPeakVal,
                captioned = captioned,
            )
        }

        val captioned = rawEvals.filter { it.captioned }
        val minCaptioned = when {
            k >= 4 -> max(2, ceil(k * 0.45).toInt())
            else -> min(k, 2)
        }
        if (captioned.size < minCaptioned) {
            onReject("too_few_captioned:$rate:${captioned.size}/$k")
            return null
        }

        // Identify agreeing windows and compute Huber-weighted offset center so cue-hangover
        // outliers cannot pull the final timestamp off-center.
        val agreeTol = if (k == 2) 0.52 else 0.68
        val initialInliers = captioned.filter {
            abs(it.localPeakOffset - initialRefinedOffset) <= agreeTol &&
                (it.scoreAtModel >= 0.26 || it.envAtModel >= 0.30)
        }
        val centeredOffset = if (initialInliers.size >= 2) {
            huberWeightedCenter(
                values = initialInliers.map { it.localPeakOffset },
                weights = initialInliers.map { it.window.weight * max(0.2, it.scoreAtModel) },
                initial = initialRefinedOffset,
            )
        } else initialRefinedOffset

        // Re-evaluate final agreement around centeredOffset.
        val agreeing = captioned.filter { eval ->
            val dist = abs(eval.localPeakOffset - centeredOffset)
            val plateauOk = eval.scoreAtModel >= 0.55 && eval.localPeakScore - eval.scoreAtModel <= 0.08 && dist <= 1.1
            (dist <= agreeTol || plateauOk) && (eval.scoreAtModel >= 0.26 || eval.envAtModel >= 0.30)
        }

        val minAgree = when (captioned.size) {
            1 -> 1
            2 -> 2
            3 -> 2
            else -> max(3, ceil(captioned.size * 0.60).toInt())
        }
        if (agreeing.size < minAgree) {
            onReject("disagreement:$rate:${agreeing.size}/${captioned.size}")
            return null
        }

        val inlierMeanFine = agreeing.sumOf { it.scoreAtModel * it.window.weight } /
            agreeing.sumOf { it.window.weight }
        val maxWindowFine = agreeing.maxOf { it.scoreAtModel }
        val minFineScore = when {
            k <= 2 -> 0.38
            rate != 1.0 -> 0.40
            else -> 0.34
        }
        if (inlierMeanFine < minFineScore || maxWindowFine < 0.42) {
            onReject("weak_inlier_score:$rate:${"%.3f".format(inlierMeanFine)}")
            return null
        }

        // Individual-window significance confirmation: in a genuine match, agreeing windows either
        // achieve high raw correlation (>= 0.55) or land near their own ±600 s global maximum
        // (unlike a wrong movie where windows merely sum lucky +0.35 noise bumps far below their peaks).
        val nearOwnPeak = agreeing.count { eval ->
            val coarseHere = eval.coarse.scoreAt(centeredOffset)
            eval.scoreAtModel >= 0.55 ||
                (coarseHere >= eval.coarse.peakScore - 0.18 && eval.scoreAtModel >= 0.36)
        }
        val requiredOwnPeaks = min(agreeing.size, 2)
        if (nearOwnPeak < requiredOwnPeaks) {
            onReject("no_individual_peak_support:$rate:$nearOwnPeak/${agreeing.size}")
            return null
        }

        // True-contradiction detection: distinguish real edit/cut/drift disagreements from
        // uninformative music/SFX/noise windows. Only a window with a statistically strong
        // alternative peak elsewhere counts as a contradiction!
        val nonAgreeing = rawEvals.filter { e -> agreeing.none { it === e } }
        var strongContradictions = 0
        for (other in nonAgreeing) {
            val altOffset = other.coarse.offsetOf(other.coarse.peakIdx)
            val scoreHere = other.coarse.scoreAt(centeredOffset)
            val uncaptionedOverride = other.coarse.peakScore >= 0.52 && other.coarse.peakPsr >= 3.8
            if ((other.captioned || uncaptionedOverride) &&
                abs(altOffset - centeredOffset) > 0.85 &&
                other.coarse.peakScore >= 0.45 &&
                other.coarse.peakPsr >= 3.6 &&
                other.coarse.peakScore - scoreHere >= 0.14) {
                strongContradictions++
            }
        }
        val contradictionVeto = when {
            !isStandardRate -> strongContradictions >= 1
            rate != 1.0 && k < 6 -> strongContradictions >= 1
            captioned.size <= 3 -> strongContradictions >= 1
            else -> strongContradictions >= 2 || strongContradictions * 2 >= agreeing.size
        }
        if (contradictionVeto) {
            onReject("contradiction:$rate:strong=$strongContradictions,agree=${agreeing.size}")
            return null
        }

        // Non-unit rates must be supported across enough CAPTIONED elapsed span to be distinguishable from 1.0.
        val agreeingSpan = if (agreeing.size >= 2) {
            agreeing.maxOf { it.window.midSeconds } - agreeing.minOf { it.window.midSeconds }
        } else 0.0
        if (rate != 1.0) {
            val minCaptionedDrift = if (abs(rate - 1.0) < 0.002) 0.65 else 1.8
            if (agreeingSpan * abs(rate - 1.0) < minCaptionedDrift) {
                onReject("insufficient_drift_span:$rate:${"%.2f".format(agreeingSpan)}")
                return null
            }
        }

        // Unmodeled drift veto for rate == 1.0: only veto when observed drift clearly exceeds
        // natural hand-authored caption jitter (>= 0.85 s) with tight linear residual.
        if (rate == 1.0 && agreeing.size >= 3 && agreeingSpan >= 40.0) {
            val xs = agreeing.map { it.window.midSeconds }
            val ys = agreeing.map { it.localPeakOffset }
            val xm = xs.average(); val ym = ys.average()
            val denom = xs.sumOf { (it - xm).pow(2) }
            if (denom > 1e-6) {
                val slope = xs.indices.sumOf { (xs[it] - xm) * (ys[it] - ym) } / denom
                val maxRes = xs.indices.maxOf { abs(ys[it] - ym - slope * (xs[it] - xm)) }
                val observedDrift = abs(slope) * agreeingSpan
                val projectedDrift = abs(slope) * cueSpan
                val minObserved = if (agreeing.size >= 4) 0.85 else 1.20
                if (maxRes <= 0.16 && observedDrift >= minObserved && projectedDrift >= 1.8) {
                    onReject("unmodeled_drift:obs=${"%.2f".format(observedDrift)},proj=${"%.2f".format(projectedDrift)},res=${"%.2f".format(maxRes)}")
                    return null
                }
            }
        }

        // Arbitrary OLS rate guard: require >= 3 distinct time clusters (>= 80 s apart) so a
        // 2-act step-function commercial break can never be misfit as linear framerate drift!
        if (!isStandardRate) {
            val timeClusters = mutableListOf<Double>()
            for (t in agreeing.map { it.window.midSeconds }.sorted()) {
                if (timeClusters.isEmpty() || t - timeClusters.last() >= 80.0) timeClusters.add(t)
            }
            if (timeClusters.size < 3) {
                onReject("ols_too_few_clusters:$rate:${timeClusters.size}")
                return null
            }
            val offsets = agreeing.map { it.localPeakOffset }
            val scatter = (offsets.max() - offsets.min()) + 0.08
            val extrapolated = scatter * max(1.0, (cueSpan * rate) / agreeingSpan.coerceAtLeast(1.0))
            if (extrapolated > 1.35) {
                onReject("unsafe_extrapolation:$rate:${"%.2f".format(extrapolated)}")
                return null
            }
        }

        return CandidateModel(
            rate = rate,
            offset = centeredOffset,
            fineScore = inlierMeanFine,
            psr = coarsePeak.psr,
            margin = coarsePeak.rivalMargin,
            agreeingCount = agreeing.size,
            captionedCount = captioned.size,
            contradictionCount = strongContradictions,
            evals = rawEvals,
            isStandardRate = isStandardRate,
        )
    }

    private fun verifyLargeOffset(
        intervals: List<SubtitleCue>,
        holdout: List<AnalyzedWindow>,
        model: CandidateModel,
        radiusSeconds: Double,
        cancelled: () -> Unit,
    ): Boolean = holdout.all { window ->
        cancelled()
        val curve = computeCoarseCurve(intervals, window, model.rate, radiusSeconds, cancelled)
        val score = curve.scoreAt(model.offset)
        curve.isCaptionedAtOffset(model.offset) && score >= 0.40 &&
            (abs(curve.offsetOf(curve.peakIdx) - model.offset) <= 0.9 || curve.peakScore - score <= 0.04)
    }

    /** Lightweight verification on any windows beyond MAX_FITTING_WINDOWS: reject only on strong contradiction. */
    private fun verifyExtraWindows(
        intervals: List<SubtitleCue>,
        extra: List<AnalyzedWindow>,
        rate: Double,
        offset: Double,
        radiusSeconds: Double,
        cancelled: () -> Unit,
    ): Boolean {
        if (extra.isEmpty()) return true
        var contradictions = 0
        for (w in extra) {
            cancelled()
            val coarse = computeCoarseCurve(intervals, w, rate, radiusSeconds = radiusSeconds, cancelled = cancelled)
            val local = coarse.scoreAt(offset)
            val alt = coarse.offsetOf(coarse.peakIdx)
            if (coarse.isCaptionedAtOffset(offset) &&
                abs(alt - offset) > 0.85 &&
                coarse.peakScore >= 0.50 &&
                coarse.peakPsr >= 4.5 &&
                coarse.peakScore - local >= 0.15) {
                contradictions++
                if (contradictions >= 2) return false
            }
        }
        return true
    }

    private fun normalizedCorrelation(
        a: DoubleArray,
        aMean: Double,
        aEnergy: Double,
        b: DoubleArray,
        cancelled: () -> Unit,
        minVariance: Double = 0.35,
    ): DoubleArray {
        val m = a.size
        val shifts = b.size - m + 1
        if (shifts <= 0 || aEnergy < minVariance) return DoubleArray(max(0, shifts)) { -1.0 }
        val cross = AudioSubtitleAlignment.crossCorrelate(a, b, cancelled)
        val prefix = DoubleArray(b.size + 1)
        val squared = DoubleArray(b.size + 1)
        for (i in b.indices) {
            prefix[i + 1] = prefix[i] + b[i]
            squared[i + 1] = squared[i] + b[i] * b[i]
        }
        val aSum = aMean * m
        return DoubleArray(shifts) { shift ->
            val bSum = prefix[shift + m] - prefix[shift]
            val bVar = squared[shift + m] - squared[shift] - bSum * bSum / m
            if (bVar < minVariance) -1.0
            else ((cross[shift] - aSum * bSum / m) / sqrt(aEnergy * bVar)).coerceIn(-1.0, 1.0)
        }
    }

    private fun trimmedWeightedMean(scores: DoubleArray, weights: DoubleArray, n: Int, trimCount: Int): Double {
        if (n <= 0) return -1.0
        if (trimCount <= 0) {
            var num = 0.0; var den = 0.0
            for (i in 0 until n) { num += scores[i] * weights[i]; den += weights[i] }
            return num / den
        }
        for (i in 1 until n) {
            val sv = scores[i]; val wv = weights[i]
            var j = i - 1
            while (j >= 0 && scores[j] > sv) {
                scores[j + 1] = scores[j]; weights[j + 1] = weights[j]; j--
            }
            scores[j + 1] = sv; weights[j + 1] = wv
        }
        var num = 0.0; var den = 0.0
        for (i in 0 until n) {
            val w = weights[i] * if (i < trimCount) 0.15 else 1.0
            num += scores[i] * w; den += w
        }
        return num / den
    }

    private fun huberWeightedCenter(values: List<Double>, weights: List<Double>, initial: Double): Double {
        var center = initial
        val delta = 0.20
        repeat(5) {
            var num = 0.0
            var den = 0.0
            for (i in values.indices) {
                val r = abs(values[i] - center)
                val huber = if (r <= delta) 1.0 else delta / r
                val w = weights[i] * huber
                num += values[i] * w
                den += w
            }
            if (den > 1e-9) center = num / den
        }
        return center
    }

    private fun calibrateConfidence(fineScore: Double, psr: Double, agreeing: Int, captioned: Int): Double {
        val psrPart = 1.0 / (1.0 + exp(-(psr - 4.0) * 0.55))
        val agreePart = agreeing.toDouble() / captioned.coerceAtLeast(1)
        val combined = 0.45 * fineScore.coerceIn(0.0, 1.0) + 0.35 * psrPart + 0.20 * agreePart
        // Verified results stay >= 0.50 to satisfy SubtitleCorrectionStore schema validation (>= 0.46).
        return combined.coerceIn(0.50, 0.99)
    }

    private fun varianceSum(values: DoubleArray, mean: Double): Double {
        var acc = 0.0
        for (v in values) {
            val d = v - mean
            acc += d * d
        }
        return acc
    }
}
