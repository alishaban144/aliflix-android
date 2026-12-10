package com.aliflix.app.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicBackdropBlurTest {

    @Test
    fun uniformArgbColorRemainsExactAcrossThreePasses() {
        val w = 16
        val h = 12
        val color = 0x52A47CE8
        val pixels = IntArray(w * h) { color }

        blurArgbPixels(pixels, w, h, radius = 4, passes = 3)

        for (i in pixels.indices) {
            assertEquals("Pixel $i drifted after box blur", color, pixels[i])
        }
    }

    @Test
    fun verticalStepEdgeSoftensIntoMonotonicGradient() {
        val w = 24
        val h = 8
        val pixels = IntArray(w * h) { index ->
            val x = index % w
            if (x < w / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }

        blurArgbPixels(pixels, w, h, radius = 3, passes = 3)

        val row = 4 * w
        val leftRed = (pixels[row] ushr 16) and 0xFF
        val midLeftRed = (pixels[row + 10] ushr 16) and 0xFF
        val midRightRed = (pixels[row + 13] ushr 16) and 0xFF
        val rightRed = (pixels[row + w - 1] ushr 16) and 0xFF
        assertTrue(leftRed < midLeftRed)
        assertTrue(midLeftRed <= midRightRed)
        assertTrue(midRightRed < rightRed)
        for (x in 0 until w - 1) {
            val cur = (pixels[row + x] ushr 16) and 0xFF
            val next = (pixels[row + x + 1] ushr 16) and 0xFF
            assertTrue("Expected monotonic gradient at x=$x ($cur -> $next)", cur <= next)
        }
    }

    @Test
    fun degenerateSizesAndZeroRadiusAreNoOps() {
        val single = intArrayOf(0xFF123456.toInt())
        blurArgbPixels(single, width = 1, height = 1, radius = 4, passes = 3)
        assertEquals(0xFF123456.toInt(), single[0])

        val sample = intArrayOf(0xFF112233.toInt(), 0xFF445566.toInt(), 0xFF778899.toInt(), 0xFFAABBCC.toInt())
        val original = sample.copyOf()
        blurArgbPixels(sample, width = 2, height = 2, radius = 0, passes = 3)
        assertArrayEquals(original, sample)
    }
}
