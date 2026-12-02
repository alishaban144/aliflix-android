package com.aliflix.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSizeScaleTest {

    @Test
    fun presetsMapCleanlyBetweenPercentagesAndSp() {
        assertEquals(SubtitleSizePreset.SMALL, matchingSubtitleSizePreset(18f))
        assertEquals(SubtitleSizePreset.NORMAL, matchingSubtitleSizePreset(24f))
        assertEquals(SubtitleSizePreset.LARGE, matchingSubtitleSizePreset(30f))
        assertEquals(SubtitleSizePreset.EXTRA_LARGE, matchingSubtitleSizePreset(36f))

        SubtitleSizePreset.entries.forEach { preset ->
            assertEquals(preset.percent, subtitleSizePercent(preset.fontSizeSp))
            assertEquals(preset.fontSizeSp, subtitleFontSizeSpForPercent(preset.percent), 0.01f)
        }

        // Custom slider values clear preset selection.
        assertNull(matchingSubtitleSizePreset(subtitleFontSizeSpForPercent(110)))
        assertNull(matchingSubtitleSizePreset(subtitleFontSizeSpForPercent(175)))
        assertNull(matchingSubtitleSizePreset(subtitleFontSizeSpForPercent(200)))
    }

    @Test
    fun clampingAndSnappingRespectFullPhoneRange() {
        assertEquals(12f, clampSubtitleFontSizeSp(4f), 0.01f)
        assertEquals(48f, clampSubtitleFontSizeSp(100f), 0.01f)
        assertEquals(24f, clampSubtitleFontSizeSp(Float.NaN), 0.01f)
        assertEquals(24f, clampSubtitleFontSizeSp(Float.POSITIVE_INFINITY), 0.01f)

        assertEquals(50, snapSubtitleSizePercent(10f))
        assertEquals(100, snapSubtitleSizePercent(102f))
        assertEquals(105, snapSubtitleSizePercent(103f))
        assertEquals(200, snapSubtitleSizePercent(250f))
        assertEquals(100, snapSubtitleSizePercent(Float.NaN))
    }

    @Test
    fun steppingMovesMonotonicallyOntoFivePercentGrid() {
        assertEquals(25.2f, stepSubtitleSizeSp(24f, 5), 0.01f)
        assertEquals(22.8f, stepSubtitleSizeSp(24f, -5), 0.01f)
        assertEquals(48f, stepSubtitleSizeSp(48f, 5), 0.01f)
        assertEquals(12f, stepSubtitleSizeSp(12f, -5), 0.01f)

        // Arbitrary non-multiple sp values still move strictly in the requested direction.
        for (percent in 51..199) {
            val sp = subtitleFontSizeSpForPercent(percent)
            val upPercent = subtitleSizePercent(stepSubtitleSizeSp(sp, 5))
            val downPercent = subtitleSizePercent(stepSubtitleSizeSp(sp, -5))
            assertTrue("Stepping up from $percent% must increase (got $upPercent%)", upPercent > percent)
            assertTrue("Stepping down from $percent% must decrease (got $downPercent%)", downPercent < percent)
            assertEquals(0, upPercent % 5)
            assertEquals(0, downPercent % 5)
        }
    }

    @Test
    fun legacyPresetsMigrateMonotonicallyToPhoneCalibratedScale() {
        assertEquals(18f, migrateLegacySubtitleFontSizeSp(13f), 0.01f)
        assertEquals(24f, migrateLegacySubtitleFontSizeSp(16f), 0.01f)
        assertEquals(27.6f, migrateLegacySubtitleFontSizeSp(19f), 0.01f)
        assertEquals(30f, migrateLegacySubtitleFontSizeSp(23f), 0.01f)
        assertEquals(28f, migrateLegacySubtitleFontSizeSp(28f), 0.01f)
        assertEquals(24f, migrateLegacySubtitleFontSizeSp(Float.NaN), 0.01f)
    }

    @Test
    fun offsetFormattingUsesBalancedSignsAndFixedDecimals() {
        assertEquals("0.0s", formatSubtitleOffsetSeconds(0))
        assertEquals("+0.1s", formatSubtitleOffsetSeconds(1))
        assertEquals("+12.5s", formatSubtitleOffsetSeconds(125))
        assertEquals("\u22120.1s", formatSubtitleOffsetSeconds(-1))
        assertEquals("\u22120.5s", formatSubtitleOffsetSeconds(-5))
        assertEquals("\u221260.0s", formatSubtitleOffsetSeconds(-600))
    }
}
