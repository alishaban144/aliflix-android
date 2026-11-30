package com.aliflix.app.player

import org.junit.Assert.*
import org.junit.Test

class CompanionTracksTest {
    private val frames = listOf(
        CompanionFrame(10_000, listOf(10, 70, 180, 90, 45, 28)),
        CompanionFrame(20_000, listOf(170, 150, 45, 30, 95, 10)),
        CompanionFrame(30_000, listOf(12, 14, 14, 28, 180, 220)),
    )

    @Test fun matchesDistinctScenesAcrossDifferentEncodes() {
        val donor = frames.map { frame -> CompanionFrame(frame.positionMs + 41, frame.luma.map { it + 12 }) }
        assertTrue(companionDurationsMatch(6_001_000, 6_002_000))
        assertTrue(companionFramesMatch(frames, donor))
    }

    @Test fun rejectsChangedEditsEvenWhenDurationAndSomeScenesMatch() {
        val shifted = frames.map { it.copy(positionMs = it.positionMs + 800) }
        assertFalse(companionFramesMatch(frames, shifted))
        assertTrue(companionFramesMatch(frames, shifted, offsetMs = 800))
        assertFalse(companionFramesMatch(frames, frames.reversed().mapIndexed { index, frame -> frame.copy(positionMs = frames[index].positionMs) }))
        assertFalse(companionDurationsMatch(6_000_000, 6_016_000))
        val repeats = frames.map { it.copy(luma = frames.first().luma) }
        assertFalse(companionFramesMatch(repeats, repeats))
    }
}
