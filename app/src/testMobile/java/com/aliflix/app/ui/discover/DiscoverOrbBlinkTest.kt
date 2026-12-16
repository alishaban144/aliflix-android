package com.aliflix.app.ui.discover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverOrbBlinkTest {
    @Test
    fun blinkClosesQuicklyAndReopensWithoutAnExternalReset() {
        assertEquals(0f, orbBlinkClosure(-0.02f), 0.001f)
        assertEquals(0f, orbBlinkClosure(0f), 0.001f)
        assertEquals(1f, orbBlinkClosure(0.035f), 0.001f)
        assertTrue(orbBlinkClosure(0.075f) in 0.1f..0.9f)
        assertEquals(0f, orbBlinkClosure(0.12f), 0.001f)
        assertEquals(0f, orbBlinkClosure(3f), 0.001f)
    }
}
