package com.aliflix.app.ui

import androidx.compose.ui.graphics.Color
import com.aliflix.app.ui.common.AliflixBorder
import com.aliflix.app.ui.common.AliflixSurfaceDefaults
import com.aliflix.app.ui.common.AliflixSurfaceLevel
import com.aliflix.app.ui.theme.AliflixBorderSubtle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AliflixSurfaceBorderTest {

    @Test
    fun surfacesRemainBorderlessAcrossAllLevels() {
        AliflixSurfaceLevel.entries.forEach { level ->
            assertNull("Surface level $level should rely on tonal contrast, not decorative borders", AliflixSurfaceDefaults.border(level))
            assertEquals(Color.Transparent, AliflixSurfaceDefaults.borderColor(level))
        }
    }

    @Test
    fun functionalBorderTokensShareSingleNeutralWhiteFamily() {
        val tokens = listOf(AliflixBorder.Subtle, AliflixBorder.Chrome, AliflixBorder.Focus, AliflixBorderSubtle)
        tokens.forEach { color ->
            assertEquals("Border token should stay monochrome white", 1f, color.red, 0.001f)
            assertEquals("Border token should stay monochrome white", 1f, color.green, 0.001f)
            assertEquals("Border token should stay monochrome white", 1f, color.blue, 0.001f)
        }
        assertTrue(AliflixBorder.Subtle.alpha < AliflixBorder.Chrome.alpha)
        assertTrue(AliflixBorder.Chrome.alpha < AliflixBorder.Focus.alpha)
        assertEquals(AliflixBorder.Focus, AliflixSurfaceDefaults.Focus)
    }
}
