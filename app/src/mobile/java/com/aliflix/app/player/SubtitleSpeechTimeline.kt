package com.aliflix.app.player

import kotlin.math.*

/**
 * Language-agnostic subtitle cue sanitization and dual-channel acoustic feature builder.
 *
 * Strips ASS/SSA override blocks, HTML/WebVTT markup, SDH bracket/parenthesis descriptions,
 * music lyrics, and subtitle-release watermarks across any script (Latin, Arabic, CJK, Cyrillic,
 * Hindi, etc.), then converts cues or soft speech probabilities into two complementary channels:
 * 1. Activity envelope: macro dialogue cadence with short intra-phrase gap closing (<= 320 ms).
 * 2. Turn-onset pulse channel: silence-to-speech transitions immune to subtitle reading-speed hangover.
 */
internal object SubtitleSpeechTimeline {
    private val assOverrideRegex = Regex("\\{[^}]*\\}")
    private val htmlTagRegex = Regex("<[^>]*>")
    private val bracketSdhRegex = Regex("\\[[^\\]]*\\]")
    private val parenSdhRegex = Regex("\\([^)]*\\)")
    private val bidiFormatRegex = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
    private val arabicHarakatRegex = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640]")
    private val speakerPrefixRegex = Regex("(?m)^\\s*(?:[-–—]\\s*)?[\\p{L}\\p{N}][\\p{L}\\p{N} .'_-]{0,24}:\\s*")
    private val assNewlineRegex = Regex("\\\\[nNh]")
    private val musicSymbolRegex = Regex("[♪♫♬♩]")
    private val hashMusicRegex = Regex("^\\s*#.*#\\s*$", RegexOption.DOT_MATCHES_ALL)
    private val creditWatermarkRegex = Regex(
        "(?i)(?:synced\\s*(?:&|and)\\s*corrected|subtitles?\\s+by|captions?\\s+by|" +
            "translated\\s+by|resync\\s+by|encoded\\s+by|untertitel\\s+von|übersetzt\\s+von|uebersetzt\\s+von|" +
            "synchronisiert\\s+von|korrektur\\s*:|opensubtitles\\.|subdl\\.|subcentral\\.|tv4user\\.|" +
            "addic7ed\\.|subscene\\.|yify\\s*subtitles|podnapisi\\.|www\\.[a-z0-9-]+\\.[a-z]{2,}|" +
            "https?://|ترجمة\\s*:|مزامنة\\s*:|تعديل\\s*:|تمنياتي\\s+بمشاهدة|مبنية\\s+على\\s+رواية|ترجمة\\s+وتعديل|إعداد\\s*:)"
    )
    private val multilingualSfxOnlyRegex = Regex(
        "(?i)(?:" +
            "(?:(?:soft|loud|louder|distant|background|faint|heavy|muffled|dramatic|ominous|" +
                "upbeat|gentle|slow|fast|howling|buzzing|ringing|rumbling|chattery|indistinct)\\s+)*" +
            "(?:wind|music|wires|voices|conversations|chatter|footsteps|thunder|rain|bells|sirens?|" +
                "applause|laughter|laughing|laughs|cheering|cheers|gunshots?|explosions?|groans?|groaning|" +
                "sighs?|sighing|pants?|panting|screams?|screaming|cries|crying|sobs?|sobbing|coughs?|coughing|" +
                "breathing|snoring|whispering|whispers|knocking|knocks|door\\s+(?:opens?|closes?|slams?|creaks?)|" +
                "engine\\s+(?:revs?|roars?|starts?)|tires\\s+screech(?:ing)?|phone\\s+ring(?:s|ing)?|" +
                "telephone\\s+ring(?:s|ing)?|crowd\\s+(?:cheers?|murmurs?|gasps?)|gasps?|chuckles?|snorts?|" +
                "grunts?|yells?|shouts?|silence|static|beep(?:s|ing)?)" +
            "(?:\\s+(?:and|in|on|of|from)\\s+.*)?|" +
            "(?:(?:leise|laute?|ferne?|bedrohliche|dramatische|ruhige|hektische|hintergrund)\\s+)*" +
            "(?:musik|gelächter|gelaechter|lachen|lacht|applaus|beifall|schreie|schreit|schritte|stille|" +
                "klingeln|telefonklingeln|handyklingeln|seufzen|seufzt|stöhnen|stoehnen|stöhnt|klopfen|klopft|" +
                "tür\\s*(?:öffnet|oeffnet|knarrt|fällt\\s+ins\\s+schloss|klappt|geht\\s+auf|geht\\s+zu)|" +
                "schüsse|schuesse|explosion(?:en)?|sirenen?|weinen|weint|schluchzen|schluchzt|flüstern|fluestern|keuchen|keucht|husten|hustet|donner|regen|wind|motor|rauschen)" +
            "(?:\\s+(?:und|im|in|auf|aus)\\s+.*)?|" +
            "(?:موسيقى(?:\\s+.*)?|ضحك|يضحك|تضحك|صراخ|يصرخ|تصرخ|تصفيق|طرق\\s+على\\s+الباب|دق\\s+الباب|" +
                "أنين|انين|بكاء|يبكي|تبكي|تنهيدة|يتنهد|خطوات|صمت|سكون|رنين(?:\\s+الهاتف)?|صفارة(?:\\s+انذار)?|انفجار|إطلاق\\s+نار|اطلاق\\s+نار|أصوات(?:\\s+.*)?|همس|سعال|لهث|رعد|مطر)" +
        ")[!.]*$"
    )

    internal const val MAX_TIMELINE_SECONDS = 21_600.0
    internal const val MAX_CUE_DURATION_SECONDS = 18.0
    private const val PHRASE_GAP_CLOSE_SECONDS = 0.32
    private const val ONSET_MIN_SUBTITLE_GAP_SECONDS = 0.35
    private const val ONSET_FULL_SUBTITLE_GAP_SECONDS = 0.85

    /** Clean raw text from a cue; returns empty string for pure SDH, music, or watermarks. */
    fun cleanDialogueText(raw: String): String {
        if (raw.isBlank()) return ""
        val withoutTags = raw
            .replace(bidiFormatRegex, "")
            .replace(assOverrideRegex, " ")
            .replace(assNewlineRegex, " ")
            .replace(htmlTagRegex, " ")
            .trim()
        if (withoutTags.isEmpty()) return ""
        if (musicSymbolRegex.containsMatchIn(withoutTags) || hashMusicRegex.matches(withoutTags)) return ""
        if (creditWatermarkRegex.containsMatchIn(withoutTags)) return ""

        val withoutSdh = withoutTags
            .replace(bracketSdhRegex, " ")
            .replace(parenSdhRegex, " ")
            .replace(speakerPrefixRegex, "")
            .replace(arabicHarakatRegex, "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (withoutSdh.isEmpty()) return ""
        if (multilingualSfxOnlyRegex.matches(withoutSdh)) return ""
        if (!withoutSdh.any(Char::isLetterOrDigit)) return ""
        return withoutSdh
    }

    fun isDialogueCue(cue: SubtitleCue): Boolean {
        if (!cue.startSeconds.isFinite() || !cue.endSeconds.isFinite()) return false
        if (cue.startSeconds < 0.0 || cue.endSeconds <= cue.startSeconds) return false
        if (cue.endSeconds > MAX_TIMELINE_SECONDS) return false
        val duration = cue.endSeconds - cue.startSeconds
        if (duration > MAX_CUE_DURATION_SECONDS) return false
        return cleanDialogueText(cue.text).isNotEmpty()
    }

    /**
     * Filter to valid dialogue cues, sorted chronologically. Overlapping cues (common in ASS/SSA
     * dual-speaker files) are merged into non-overlapping spoken intervals for envelope/onset building.
     */
    fun sanitizeDialogueIntervals(cues: List<SubtitleCue>): List<SubtitleCue> {
        val valid = cues.asSequence()
            .filter(::isDialogueCue)
            .sortedWith(compareBy<SubtitleCue> { it.startSeconds }.thenBy { it.endSeconds })
            .toList()
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<SubtitleCue>(valid.size)
        var current = valid[0]
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.startSeconds <= current.endSeconds) {
                current = current.copy(endSeconds = max(current.endSeconds, next.endSeconds))
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    /** Rasterize sanitized dialogue intervals at [hz] with intra-phrase gap closing and Gaussian smoothing. */
    fun buildSubtitleEnvelope(
        intervals: List<SubtitleCue>,
        startSeconds: Double,
        binCount: Int,
        hz: Int,
        rate: Double = 1.0,
    ): DoubleArray {
        val raw = DoubleArray(binCount)
        if (intervals.isEmpty() || binCount <= 0) return raw
        val endSeconds = startSeconds + binCount.toDouble() / hz
        for (cue in intervals) {
            val s = cue.startSeconds * rate
            val e = cue.endSeconds * rate
            if (e <= startSeconds) continue
            if (s >= endSeconds) break
            val from = floor((s - startSeconds) * hz).toInt().coerceIn(0, binCount)
            val to = ceil((e - startSeconds) * hz).toInt().coerceIn(0, binCount)
            for (i in from until to) raw[i] = 1.0
        }
        val closed = closeShortGaps(raw, maxGapBins = (PHRASE_GAP_CLOSE_SECONDS * hz).roundToInt(), threshold = 0.5)
        return gaussianSmooth(closed, sigmaBins = if (hz <= 15) 1.1 else 4.0)
    }

    /**
     * Build subtitle turn-onset pulse signal at [hz].
     * Only marks cue starts preceded by a pause >= 0.35 s, weighted linearly up to 0.85 s,
     * making the signal invariant to cue end-time reading-speed hangover.
     */
    fun buildSubtitleOnsets(
        intervals: List<SubtitleCue>,
        startSeconds: Double,
        binCount: Int,
        hz: Int,
        rate: Double = 1.0,
    ): DoubleArray {
        val pulses = DoubleArray(binCount)
        if (intervals.isEmpty() || binCount <= 0) return pulses
        val endSeconds = startSeconds + binCount.toDouble() / hz
        var prevEnd = Double.NEGATIVE_INFINITY
        for (cue in intervals) {
            val s = cue.startSeconds * rate
            val e = cue.endSeconds * rate
            val gap = if (prevEnd.isFinite()) s - prevEnd else ONSET_FULL_SUBTITLE_GAP_SECONDS
            prevEnd = max(prevEnd, e)
            if (s < startSeconds - 0.5) continue
            if (s > endSeconds + 0.5) break
            if (gap >= ONSET_MIN_SUBTITLE_GAP_SECONDS) {
                val weight = ((gap - ONSET_MIN_SUBTITLE_GAP_SECONDS) /
                    (ONSET_FULL_SUBTITLE_GAP_SECONDS - ONSET_MIN_SUBTITLE_GAP_SECONDS))
                    .coerceIn(0.35, 1.0)
                val bin = ((s - startSeconds) * hz).roundToInt()
                if (bin in 0 until binCount) {
                    pulses[bin] = max(pulses[bin], weight)
                }
            }
        }
        return gaussianPulse(pulses, sigmaBins = if (hz <= 15) 1.0 else 4.0)
    }

    /**
     * Convert 50 Hz soft (or binary) VAD probabilities into an activity envelope at [targetHz].
     * Preserves continuous Silero probabilities while suppressing very low noise floor (< 0.08).
     */
    fun buildAudioEnvelope(speech50Hz: DoubleArray, targetHz: Int): DoubleArray {
        val shaped = DoubleArray(speech50Hz.size) { i ->
            val p = speech50Hz[i].coerceIn(0.0, 1.0)
            if (p <= 0.08) 0.0 else ((p - 0.08) / 0.92).coerceIn(0.0, 1.0)
        }
        val closed = closeShortGaps(shaped, maxGapBins = (PHRASE_GAP_CLOSE_SECONDS * SPEECH_HZ).roundToInt(), threshold = 0.45)
        val resampled = downsample50Hz(closed, targetHz)
        return gaussianSmooth(resampled, sigmaBins = if (targetHz <= 15) 1.1 else 4.0)
    }

    /**
     * Extract rising speech-turn onset pulses from 50 Hz soft (or binary) VAD probabilities.
     * Fires when a quiet period (>= 0.40 s mean < 0.25) transitions into active speech (mean >= 0.42).
     */
    fun buildAudioOnsets(speech50Hz: DoubleArray, targetHz: Int): DoubleArray {
        val n = speech50Hz.size
        val preBins = (0.40 * SPEECH_HZ).roundToInt()   // 20 bins = 400 ms quiet lookback
        val postBins = (0.20 * SPEECH_HZ).roundToInt()  // 10 bins = 200 ms active speech confirmation
        val pulses50 = DoubleArray(n)
        if (n < preBins + postBins + 2) return downsample50Hz(pulses50, targetHz)

        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) prefix[i + 1] = prefix[i] + speech50Hz[i].coerceIn(0.0, 1.0)

        var lastOnset = -preBins
        for (i in preBins until n - postBins) {
            val preMean = (prefix[i] - prefix[i - preBins]) / preBins
            val postMean = (prefix[i + postBins] - prefix[i]) / postBins
            val immediatePrev = speech50Hz[i - 1].coerceIn(0.0, 1.0)
            val current = speech50Hz[i].coerceIn(0.0, 1.0)
            if (preMean < 0.24 && postMean >= 0.42 && current >= 0.35 && current > immediatePrev + 0.05 &&
                i - lastOnset >= (0.35 * SPEECH_HZ).roundToInt()) {
                pulses50[i] = (postMean - preMean).coerceIn(0.35, 1.0)
                lastOnset = i
            }
        }
        val resampled = downsampleMax50Hz(pulses50, targetHz)
        return gaussianPulse(resampled, sigmaBins = if (targetHz <= 15) 1.0 else 4.0)
    }

    internal fun closeShortGaps(signal: DoubleArray, maxGapBins: Int, threshold: Double): DoubleArray {
        val out = signal.copyOf()
        if (maxGapBins <= 0 || out.size < 3) return out
        var gapStart = -1
        for (i in out.indices) {
            val active = out[i] >= threshold
            if (!active && gapStart < 0) {
                gapStart = i
            } else if (active && gapStart >= 0) {
                val gapLen = i - gapStart
                if (gapStart > 0 && gapLen <= maxGapBins) {
                    val fill = min(out[gapStart - 1], out[i])
                    for (j in gapStart until i) out[j] = max(out[j], fill)
                }
                gapStart = -1
            }
        }
        return out
    }

    internal fun downsample50Hz(signal50Hz: DoubleArray, targetHz: Int): DoubleArray {
        if (targetHz == SPEECH_HZ) return signal50Hz.copyOf()
        val factor = SPEECH_HZ / targetHz
        require(factor > 0 && SPEECH_HZ % targetHz == 0) { "targetHz=$targetHz must divide $SPEECH_HZ" }
        val count = signal50Hz.size / factor
        return DoubleArray(count) { i ->
            var sum = 0.0
            val base = i * factor
            for (k in 0 until factor) sum += signal50Hz[base + k]
            sum / factor
        }
    }

    private fun downsampleMax50Hz(signal50Hz: DoubleArray, targetHz: Int): DoubleArray {
        if (targetHz == SPEECH_HZ) return signal50Hz.copyOf()
        val factor = SPEECH_HZ / targetHz
        val count = signal50Hz.size / factor
        return DoubleArray(count) { i ->
            var peak = 0.0
            val base = i * factor
            for (k in 0 until factor) peak = max(peak, signal50Hz[base + k])
            peak
        }
    }

    internal fun gaussianSmooth(signal: DoubleArray, sigmaBins: Double): DoubleArray {
        if (signal.isEmpty() || sigmaBins <= 0.05) return signal.copyOf()
        val radius = ceil(sigmaBins * 2.5).toInt().coerceAtLeast(1)
        val kernel = DoubleArray(2 * radius + 1)
        var kernelSum = 0.0
        val invTwoSigmaSq = 1.0 / (2.0 * sigmaBins * sigmaBins)
        for (k in -radius..radius) {
            val w = exp(-k * k * invTwoSigmaSq)
            kernel[k + radius] = w
            kernelSum += w
        }
        for (i in kernel.indices) kernel[i] /= kernelSum
        val out = DoubleArray(signal.size)
        for (i in signal.indices) {
            var acc = 0.0
            var wSum = 0.0
            val lo = max(0, i - radius)
            val hi = min(signal.lastIndex, i + radius)
            for (j in lo..hi) {
                val w = kernel[j - i + radius]
                acc += signal[j] * w
                wSum += w
            }
            out[i] = if (wSum > 0.0) acc / wSum else 0.0
        }
        return out
    }

    /**
     * Peak-normalized Gaussian pulse expansion for sparse Dirac turn-onset impulses.
     * Unlike DC-normalized [gaussianSmooth], a single 1.0 impulse expands to a unit-height
     * bell curve of width [sigmaBins], preserving full onset energy across 10 Hz and 50 Hz.
     */
    internal fun gaussianPulse(impulses: DoubleArray, sigmaBins: Double): DoubleArray {
        if (impulses.isEmpty() || sigmaBins <= 0.05) return impulses.copyOf()
        val radius = ceil(sigmaBins * 2.5).toInt().coerceAtLeast(1)
        val kernel = DoubleArray(2 * radius + 1)
        val invTwoSigmaSq = 1.0 / (2.0 * sigmaBins * sigmaBins)
        for (k in -radius..radius) kernel[k + radius] = exp(-k * k * invTwoSigmaSq)
        val out = DoubleArray(impulses.size)
        for (i in impulses.indices) {
            val amp = impulses[i]
            if (amp <= 0.0) continue
            val lo = max(0, i - radius)
            val hi = min(impulses.lastIndex, i + radius)
            for (j in lo..hi) {
                out[j] = min(1.0, out[j] + amp * kernel[j - i + radius])
            }
        }
        return out
    }
}
