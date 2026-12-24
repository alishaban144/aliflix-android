package com.aliflix.app.player

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class PiecewiseActBreakAlignerTest {
    private fun sitcomCues(): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        // 4 acts separated by 12-second commercial break gaps (~22 min episode).
        val acts = listOf(10.0 to 260.0, 272.0 to 620.0, 632.0 to 980.0, 992.0 to 1300.0)
        for ((start, end) in acts) {
            var t = start
            var idx = 0
            while (t < end - 4.0) {
                cues += SubtitleCue(t, t + 2.4, "Dialogue line $idx at $t seconds in this sitcom act.")
                t += 5.0
                idx++
            }
        }
        return cues
    }

    @Test fun solvesFourActCommercialBreakCutsAndPlacesSplitsAtNaturalGaps() {
        val cues = sitcomCues()
        val anchors = listOf(
            PiecewiseActBreakAligner.SyncAnchor(audioTime = 100.0, subTime = 100.0, weight = 18.0),
            PiecewiseActBreakAligner.SyncAnchor(audioTime = 200.0, subTime = 200.0, weight = 18.0),
            PiecewiseActBreakAligner.SyncAnchor(audioTime = 400.0, subTime = 396.6, weight = 18.0), // +3.4s cut
            PiecewiseActBreakAligner.SyncAnchor(audioTime = 520.0, subTime = 516.6, weight = 18.0),
            PiecewiseActBreakAligner.SyncAnchor(audioTime = 780.0, subTime = 773.1, weight = 18.0), // +6.9s cut
            PiecewiseActBreakAligner.SyncAnchor(audioTime = 1120.0, subTime = 1108.8, weight = 18.0), // +11.2s cut
        )
        assertTrue(PiecewiseActBreakAligner.hasActBreakDivergence(anchors))
        val correction = PiecewiseActBreakAligner.solve(cues, anchors)
        assertNotNull(correction)
        assertEquals("piecewise_act_breaks", correction!!.model)
        assertEquals(1.0, correction.rate, 0.0001)
        assertEquals(4, correction.regions.size)
        assertEquals(0.0, correction.regions[0].offset, 0.1)
        assertEquals(3.4, correction.regions[1].offset, 0.1)
        assertEquals(6.9, correction.regions[2].offset, 0.1)
        assertEquals(11.2, correction.regions[3].offset, 0.1)
        // Verify each split landed cleanly near the 12-second commercial gap between acts.
        val actBreak1 = cues[correction.regions[1].firstCue].startSeconds
        val actBreak2 = cues[correction.regions[2].firstCue].startSeconds
        val actBreak3 = cues[correction.regions[3].firstCue].startSeconds
        assertTrue("Split 1 should land near act break 272s, got $actBreak1", abs(actBreak1 - 272.0) <= 15.0)
        assertTrue("Split 2 should land near act break 632s, got $actBreak2", abs(actBreak2 - 632.0) <= 15.0)
        assertTrue("Split 3 should land near act break 992s, got $actBreak3", abs(actBreak3 - 992.0) <= 15.0)
    }

    @Test fun doesNotOverSegmentSmallJitter() {
        val cues = sitcomCues()
        val anchors = listOf(
            PiecewiseActBreakAligner.SyncAnchor(100.0, 99.0, 15.0),
            PiecewiseActBreakAligner.SyncAnchor(400.0, 398.8, 15.0),
            PiecewiseActBreakAligner.SyncAnchor(780.0, 779.1, 15.0),
            PiecewiseActBreakAligner.SyncAnchor(1100.0, 1098.9, 15.0),
        )
        assertFalse(PiecewiseActBreakAligner.hasActBreakDivergence(anchors))
        assertNull(PiecewiseActBreakAligner.solve(cues, anchors))
    }

    @Test fun fuzzyTranscriptAlignerNeverFitsBogusTwoClipSlopeAcrossActBreak() {
        val cues = listOf(
            SubtitleCue(120.0, 123.0, "Barney always wears a tailored suit to MacLarens pub"),
            SubtitleCue(124.0, 127.0, "Nobody expects the slap bet commissioner to arrive early"),
            SubtitleCue(240.0, 243.0, "Robin remembers the Canadian mall tour from nineteen ninety three"),
            SubtitleCue(244.0, 247.0, "Marshall brought the entire wedding guest list inside the envelope"),
        )
        // Act 1 offset = 0.0s, Act 2 offset = +3.0s (classic HIMYM HDTV commercial cut!)
        val clip1 = listOf(
            HeardWord("Barney", 120.0, 120.5), HeardWord("always", 120.5, 121.0), HeardWord("wears", 121.0, 121.5),
            HeardWord("tailored", 121.5, 122.0), HeardWord("suit", 122.0, 122.5), HeardWord("MacLarens", 122.5, 123.0),
        )
        val clip2 = listOf(
            HeardWord("Robin", 243.0, 243.5), HeardWord("remembers", 243.5, 244.0), HeardWord("Canadian", 244.0, 244.5),
            HeardWord("mall", 244.5, 245.0), HeardWord("tour", 245.0, 245.5), HeardWord("nineteen", 245.5, 246.0),
        )
        val res = FuzzyTranscriptAligner.alignWordsToCues(cues, listOf(clip1, clip2), currentPositionSeconds = 120.0)
        assertNotNull(res)
        val corr = res!!.correction!!
        assertEquals("Must NOT overfit a bogus drift rate from 2 clips across an act break!", 1.0, corr.rate, 0.0001)
        assertTrue("Expected piecewise_act_breaks or local scene, got ${corr.model}",
            corr.model == "piecewise_act_breaks" || res.isLocalSceneOnly)
    }
}
