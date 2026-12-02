package com.aliflix.app.player

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

const val SUBTITLE_SIZE_MIN_PERCENT = 50
const val SUBTITLE_SIZE_DEFAULT_PERCENT = 100
const val SUBTITLE_SIZE_MAX_PERCENT = 200
const val SUBTITLE_SIZE_STEP_PERCENT = 5

const val SUBTITLE_SIZE_MIN_SP = 12f
const val SUBTITLE_SIZE_DEFAULT_SP = 24f
const val SUBTITLE_SIZE_MAX_SP = 48f

enum class SubtitleSizePreset(
    val label: String,
    val percent: Int,
    val fontSizeSp: Float,
) {
    SMALL("Small", 75, 18f),
    NORMAL("Normal", 100, 24f),
    LARGE("Large", 125, 30f),
    EXTRA_LARGE("XL", 150, 36f),
}

val SUBTITLE_BACKGROUND_OPACITY_OPTIONS: List<Pair<Float, String>> = listOf(
    0f to "0%",
    0.25f to "25%",
    0.5f to "50%",
    0.75f to "75%",
    1f to "100%",
)

fun clampSubtitleFontSizeSp(sizeSp: Float): Float =
    if (!sizeSp.isFinite()) SUBTITLE_SIZE_DEFAULT_SP
    else sizeSp.coerceIn(SUBTITLE_SIZE_MIN_SP, SUBTITLE_SIZE_MAX_SP)

fun subtitleSizePercent(sizeSp: Float): Int {
    val clamped = clampSubtitleFontSizeSp(sizeSp)
    return ((clamped / SUBTITLE_SIZE_DEFAULT_SP) * 100f)
        .roundToInt()
        .coerceIn(SUBTITLE_SIZE_MIN_PERCENT, SUBTITLE_SIZE_MAX_PERCENT)
}

fun subtitleFontSizeSpForPercent(percent: Int): Float =
    ((percent.coerceIn(SUBTITLE_SIZE_MIN_PERCENT, SUBTITLE_SIZE_MAX_PERCENT) / 100f) * SUBTITLE_SIZE_DEFAULT_SP)
        .coerceIn(SUBTITLE_SIZE_MIN_SP, SUBTITLE_SIZE_MAX_SP)

fun snapSubtitleSizePercent(rawPercent: Float): Int {
    if (!rawPercent.isFinite()) return SUBTITLE_SIZE_DEFAULT_PERCENT
    val snapped = (rawPercent / SUBTITLE_SIZE_STEP_PERCENT).roundToInt() * SUBTITLE_SIZE_STEP_PERCENT
    return snapped.coerceIn(SUBTITLE_SIZE_MIN_PERCENT, SUBTITLE_SIZE_MAX_PERCENT)
}

fun stepSubtitleSizeSp(currentSizeSp: Float, deltaPercent: Int): Float {
    val currentPercent = subtitleSizePercent(currentSizeSp)
    val nextPercent = snapSubtitleSizePercent((currentPercent + deltaPercent).toFloat())
    return subtitleFontSizeSpForPercent(nextPercent)
}

fun matchingSubtitleSizePreset(sizeSp: Float): SubtitleSizePreset? =
    SubtitleSizePreset.entries.firstOrNull { abs(clampSubtitleFontSizeSp(sizeSp) - it.fontSizeSp) <= 0.5f }

/**
 * One-time migration from legacy v1 phone-undersized presets (13 / 16 / 19 / 23 sp)
 * onto the phone-calibrated v2 scale (18 / 24 / 27.6 / 30 sp, range 12..48 sp).
 */
fun migrateLegacySubtitleFontSizeSp(legacySp: Float): Float {
    if (!legacySp.isFinite()) return SUBTITLE_SIZE_DEFAULT_SP
    return when {
        legacySp <= 14.5f -> SubtitleSizePreset.SMALL.fontSizeSp
        legacySp <= 17.5f -> SubtitleSizePreset.NORMAL.fontSizeSp
        legacySp <= 21.0f -> subtitleFontSizeSpForPercent(115)
        legacySp <= 24.5f -> SubtitleSizePreset.LARGE.fontSizeSp
        else -> clampSubtitleFontSizeSp(legacySp)
    }
}

fun formatSubtitleOffsetSeconds(tenths: Int): String = when {
    tenths == 0 -> "0.0s"
    tenths > 0 -> "+%.1fs".format(Locale.ROOT, tenths / 10.0)
    else -> "\u2212%.1fs".format(Locale.ROOT, -tenths / 10.0)
}
