package com.aliflix.app.talk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TalkStoryMemoryTest {
    @Test fun matchingLocalEvidenceDoesNotWaitForFullAnalysis() {
        val packet = JSONObject().put("matchingExchanges",JSONArray().put(JSONObject()))
            .put("storyThroughAnchor",JSONObject().put("includedCues",10))
        assertTrue(storyAnalysisWaitMs(true,packet,4) <= 150)
        assertTrue(storyAnalysisWaitMs(false,packet,4) <= 150)
        assertTrue(storyAnalysisWaitMs(false,null,2) > 1000)
        packet.put("roleEvidence",JSONObject().put("makerExchangeFound",false))
        assertTrue(storyAnalysisWaitMs(true,packet,4) > 1000)
    }
    @Test fun openingLookupCannotReplaceAnalysisOfAnActualQuestion() {
        assertTrue(reusableTalkStoryMemory("research_ready",true,false))
        assertFalse(reusableTalkStoryMemory("research_ready",true,true))
        assertFalse(reusableTalkStoryMemory("preparing",false,true))
        assertFalse(reusableTalkStoryMemory("limited",false,true))
    }
    @Test fun followUpsReuseCompiledEvidenceWithoutAnotherModelRequest() {
        assertTrue(reusableTalkStoryMemory("grounded",false,true))
        assertTrue(reusableTalkStoryMemory("research_ready",false,true))
    }
    @Test fun storyPacketClampsPauseBoundsAndCarriesDuration() {
        val anchor = 862.51
        val metadata = JSONObject()
            .put("id", 27205).put("type", "movie").put("title", "Inception")
        val frameOk = TalkSceneFrame(860.0, byteArrayOf(-1, -40, 1, 2))
        val frameFuture = TalkSceneFrame(862.6, byteArrayOf(-1, -40, 1, 2))
        val scene = TalkSceneContext("movie:27205", 1L, anchor, metadata, listOf(frameOk, frameFuture))
        val rows = JSONArray()
            .put(JSONArray().put(858.0).put(862.55).put("Spanning line"))
            .put(JSONArray().put(862.52).put(864.0).put("Beyond anchor"))
            .put(JSONArray().put(850.0).put(849.0).put("Reversed bounds"))
        val recall = JSONObject()
            .put("storyThroughAnchor", JSONObject().put("dialogue", rows).put("complete", true))
            .put("playbackEvidence", JSONObject().put("durationSeconds", 8880.0).put("captionAlignment", "timed"))
        val packet = buildTalkStoryPacket(scene, recall, "Why?", refresh = true)
        assertEquals(8880.0, packet.getDouble("durationSeconds"), 0.01)
        val dialogue = packet.getJSONArray("dialogue")
        assertEquals(1, dialogue.length())
        assertFalse(packet.getBoolean("transcriptComplete"))
        assertEquals(anchor, dialogue.getJSONArray(0).getDouble(1), 0.0001)
        val frames = packet.getJSONArray("frames")
        assertEquals(1, frames.length())
        assertTrue(frames.getJSONObject(0).getDouble("seconds") <= anchor)
    }
}
