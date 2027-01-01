package com.aliflix.app.player

/**
 * Pure-Kotlin ALASS-style dynamic-programming piecewise commercial-break /
 * act-break subtitle aligner.
 *
 * Sitcoms and TV broadcasts (e.g. HDTV vs WEB-DL/DVD) frequently differ by
 * step-function cuts at 2-4 commercial act breaks rather than uniform drift.
 * This aligner:
 *   1. Detects genuine act-break offset divergence (>= 0.75 s between distinct
 *      temporal anchors) so linear FPS solvers never overfit a bogus slope.
 *   2. Partitions anchors into piecewise-constant offset regimes using DP with
 *      a split penalty so transient jitter never over-segments the timeline.
 *   3. Places every cut boundary at the cleanest natural silence/dialogue gap
 *      between disagreeing acts (scoring cue gap width and absence of audio
 *      speech energy when speech windows are provided).
 */
object PiecewiseActBreakAligner {

    data class SyncAnchor(
        val audioTime: Double,
        val subTime: Double,
        val weight: Double = 10.0,
        val source: String = "anchor",
    ) {
        val offset: Double get() = audioTime - subTime
    }

    /** Returns true when verified temporal anchors show step jumps >= [minJumpSeconds]. */
    fun hasActBreakDivergence(
        anchors: List<SyncAnchor>,
        minJumpSeconds: Double = 0.75,
        minSpanSeconds: Double = 25.0,
        baseRate: Double = 1.0,
    ): Boolean {
        val sorted = collapseNearbyAnchors(anchors, baseRate)
        if (sorted.size < 2) return false
        val span = sorted.last().audioTime - sorted.first().audioTime
        if (span < minSpanSeconds) return false
        val minOff = sorted.minOf { offsetFor(it, baseRate) }
        val maxOff = sorted.maxOf { offsetFor(it, baseRate) }
        return maxOff - minOff >= minJumpSeconds
    }

    private fun offsetFor(anchor: SyncAnchor, baseRate: Double): Double =
        anchor.audioTime - anchor.subTime * baseRate

    /**
     * Solves a piecewise-constant offset model across [anchors] (optionally relative to
     * [baseRate] for PAL/NTSC + cut rips) and maps each regime onto cue indexes in [cues].
     * Returns null if fewer than 2 distinct regimes are justified over a single constant offset.
     */
    fun solve(
        cues: List<SubtitleCue>,
        anchors: List<SyncAnchor>,
        speechWindows: List<SpeechWindow> = emptyList(),
        splitPenalty: Double = 16.0,
        minGapSeconds: Double = 2.5,
        baseRate: Double = 1.0,
    ): AudioSubtitleCorrection? {
        if (cues.isEmpty()) return null
        val sorted = collapseNearbyAnchors(anchors, baseRate)
        if (sorted.size < 2) return null
        if (!hasActBreakDivergence(sorted, baseRate = baseRate)) return null

        val n = sorted.size
        // Candidate discrete offsets: each anchor offset (merged if within 0.35 s).
        val levels = buildList<Double> {
            for (o in sorted.map { offsetFor(it, baseRate) }.sorted()) {
                if (isEmpty() || o - last() > 0.35) add(o)
                else set(lastIndex, (last() + o) * 0.5)
            }
        }
        val m = levels.size
        if (m < 2) return null

        // Cost(i, k): robust Huber-like mismatch penalty assigning anchor i to offset level k.
        fun fitCost(anchor: SyncAnchor, level: Double): Double {
            val err = kotlin.math.abs(offsetFor(anchor, baseRate) - level)
            val scaled = err / 0.55
            return anchor.weight * if (scaled <= 1.0) scaled * scaled else 2.0 * scaled - 1.0
        }

        val sortedWeights = sorted.map { it.weight.coerceAtLeast(1.0) }.sorted()
        val medianWeight = sortedWeights[sortedWeights.size / 2]
        val effectiveSplitPenalty = if (splitPenalty == 16.0) {
            (splitPenalty * (medianWeight / 15.0).coerceIn(0.45, 2.5))
        } else {
            splitPenalty
        }

        // DP: dp[i][k] = min total cost for anchors 0..i ending on offset level k.
        val dp = Array(n) { DoubleArray(m) { Double.POSITIVE_INFINITY } }
        val prev = Array(n) { IntArray(m) { -1 } }
        for (k in 0 until m) {
            dp[0][k] = fitCost(sorted[0], levels[k])
        }
        for (i in 1 until n) {
            var bestPrevCost = Double.POSITIVE_INFINITY
            var bestPrevK = 0
            for (pk in 0 until m) {
                if (dp[i - 1][pk] < bestPrevCost) {
                    bestPrevCost = dp[i - 1][pk]
                    bestPrevK = pk
                }
            }
            for (k in 0 until m) {
                val stay = dp[i - 1][k]
                val switch = bestPrevCost + effectiveSplitPenalty
                val local = fitCost(sorted[i], levels[k])
                if (stay <= switch) {
                    dp[i][k] = stay + local
                    prev[i][k] = k
                } else {
                    dp[i][k] = switch + local
                    prev[i][k] = bestPrevK
                }
            }
        }

        var endK = 0
        for (k in 1 until m) {
            if (dp[n - 1][k] < dp[n - 1][endK]) endK = k
        }
        val chosen = IntArray(n)
        chosen[n - 1] = endK
        for (i in n - 2 downTo 0) {
            chosen[i] = prev[i + 1][chosen[i + 1]]
        }

        // Collapse consecutive anchors sharing the same level into ordered segments.
        data class Segment(val startAnchor: Int, val endAnchor: Int, val offset: Double, val weight: Double)
        val rawSegments = mutableListOf<Segment>()
        var segStart = 0
        while (segStart < n) {
            var segEnd = segStart
            while (segEnd + 1 < n && chosen[segEnd + 1] == chosen[segStart]) segEnd++
            val group = sorted.subList(segStart, segEnd + 1)
            val offset = weightedMedian(group, baseRate)
            val weight = group.sumOf { it.weight }
            rawSegments += Segment(segStart, segEnd, offset, weight)
            segStart = segEnd + 1
        }
        // Merge tiny adjacent segments whose refined offsets are within 0.55 s.
        val segments = mutableListOf<Segment>()
        for (seg in rawSegments) {
            val last = segments.lastOrNull()
            if (last != null && kotlin.math.abs(seg.offset - last.offset) < 0.55) {
                val combined = sorted.subList(last.startAnchor, seg.endAnchor + 1)
                segments[segments.lastIndex] = Segment(last.startAnchor, seg.endAnchor, weightedMedian(combined, baseRate), combined.sumOf { it.weight })
            } else {
                segments += seg
            }
        }
        if (segments.size < 2) return null

        // Map each boundary between adjacent segments to the cleanest act-break cue gap.
        val regions = mutableListOf<TimingRegion>()
        regions += TimingRegion(firstCue = 0, offset = segments.first().offset)
        for (idx in 1 until segments.size) {
            val leftAnchor = sorted[segments[idx - 1].endAnchor]
            val rightAnchor = sorted[segments[idx].startAnchor]
            val splitCue = findBestSplitCueIndex(
                cues = cues,
                leftSubTime = leftAnchor.subTime,
                rightSubTime = rightAnchor.subTime,
                leftOffset = segments[idx - 1].offset,
                baseRate = baseRate,
                speechWindows = speechWindows,
                minGapSeconds = minGapSeconds,
            )
            if (splitCue > regions.last().firstCue && splitCue < cues.size) {
                regions += TimingRegion(firstCue = splitCue, offset = segments[idx].offset)
            }
        }
        if (regions.size < 2) return null

        val maxResidual = sorted.indices.maxOf { i ->
            val seg = segments.first { i in it.startAnchor..it.endAnchor }
            kotlin.math.abs(offsetFor(sorted[i], baseRate) - seg.offset)
        }
        val confidence = (0.76 + (0.20 * (1.0 - (maxResidual / 1.5).coerceIn(0.0, 1.0)))).coerceIn(0.76, 0.96)
        return AudioSubtitleCorrection(
            offset = regions.first().offset,
            rate = baseRate,
            confidence = confidence,
            regions = regions,
            model = if (kotlin.math.abs(baseRate - 1.0) < 0.0002) "piecewise_act_breaks" else "piecewise_rate_breaks",
        )
    }

    /** Finds the cue index just after the widest quiet gap between two act anchors. */
    private fun findBestSplitCueIndex(
        cues: List<SubtitleCue>,
        leftSubTime: Double,
        rightSubTime: Double,
        leftOffset: Double,
        baseRate: Double,
        speechWindows: List<SpeechWindow>,
        minGapSeconds: Double,
    ): Int {
        val lo = minOf(leftSubTime, rightSubTime)
        val hi = maxOf(leftSubTime, rightSubTime)
        val mid = (lo + hi) * 0.5
        val span = (hi - lo).coerceAtLeast(1.0)
        var bestIdx = -1
        var bestScore = Double.NEGATIVE_INFINITY
        var fallbackIdx = -1
        var fallbackDist = Double.POSITIVE_INFINITY

        for (i in 1 until cues.size) {
            val prevEnd = cues[i - 1].endSeconds
            val nextStart = cues[i].startSeconds
            val boundary = (prevEnd + nextStart) * 0.5
            if (boundary < lo - 1.0 || boundary > hi + 1.0) continue

            val centerDist = kotlin.math.abs(boundary - mid)
            if (centerDist < fallbackDist) {
                fallbackDist = centerDist
                fallbackIdx = i
            }

            val gap = (nextStart - prevEnd).coerceAtLeast(0.0)
            val silenceBonus = speechSilenceScore(boundary * baseRate + leftOffset, speechWindows)
            val gapScore = if (gap >= minGapSeconds) {
                minOf(gap, 25.0) * 1.4
            } else {
                gap * 0.6
            }
            val centralityPenalty = (centerDist / span) * 2.5
            val total = gapScore + silenceBonus * 4.0 - centralityPenalty
            if (total > bestScore) {
                bestScore = total
                bestIdx = i
            }
        }
        return when {
            bestIdx > 0 -> bestIdx
            fallbackIdx > 0 -> fallbackIdx
            else -> cues.indexOfFirst { it.startSeconds >= mid }.coerceAtLeast(1)
        }
    }

    private fun speechSilenceScore(audioTime: Double, windows: List<SpeechWindow>): Double {
        if (windows.isEmpty()) return 0.0
        for (window in windows) {
            val center = ((audioTime - window.start) * SPEECH_HZ).toInt()
            if (center !in 0 until window.speech.size) continue
            val from = (center - SPEECH_HZ).coerceAtLeast(0)
            val to = (center + SPEECH_HZ).coerceAtMost(window.speech.size)
            if (to <= from) continue
            var sum = 0.0
            for (k in from until to) sum += window.speech[k]
            val meanSpeech = sum / (to - from)
            return (1.0 - meanSpeech).coerceIn(0.0, 1.0)
        }
        return 0.0
    }

    private fun collapseNearbyAnchors(anchors: List<SyncAnchor>, baseRate: Double = 1.0): List<SyncAnchor> {
        val valid = anchors
            .filter { it.audioTime.isFinite() && it.subTime.isFinite() && it.weight > 0.0 }
            .sortedBy { it.audioTime }
        if (valid.isEmpty()) return emptyList()
        val out = mutableListOf<SyncAnchor>()
        val bucket = mutableListOf<SyncAnchor>()
        fun flush() {
            if (bucket.isEmpty()) return
            if (bucket.size == 1) {
                out += bucket[0]
            } else {
                val totalW = bucket.sumOf { it.weight }
                val audio = bucket.sumOf { it.audioTime * it.weight } / totalW
                val offset = weightedMedian(bucket, baseRate)
                out += SyncAnchor(audio, (audio - offset) / baseRate, totalW, bucket.first().source)
            }
            bucket.clear()
        }
        for (a in valid) {
            if (bucket.isEmpty() || a.audioTime - bucket.last().audioTime <= 12.0) {
                bucket += a
            } else {
                flush()
                bucket += a
            }
        }
        flush()
        return out
    }

    private fun weightedMedian(items: List<SyncAnchor>, baseRate: Double = 1.0): Double {
        if (items.size == 1) return offsetFor(items[0], baseRate)
        val sorted = items.sortedBy { offsetFor(it, baseRate) }
        val half = sorted.sumOf { it.weight } * 0.5
        var acc = 0.0
        for (item in sorted) {
            acc += item.weight
            if (acc >= half) return offsetFor(item, baseRate)
        }
        return offsetFor(sorted.last(), baseRate)
    }
}
