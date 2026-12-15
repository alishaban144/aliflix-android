package com.aliflix.app.talk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TalkSceneWireTest {
    @Test fun ambiguousQuotesUseTimedDialogueAndDistinguishTheTwoDirections() {
        assertTrue(talkSceneQuestionFocus("What could the word passage mean here?").contains("quoted line"))
        assertTrue(talkSceneQuestionFocus("Could they be asking us to give them something?").contains("directions explicitly"))
        assertFalse(talkSceneQuestionFocus("What happened at the bridge?").contains("directions explicitly"))
    }

    @Test fun aStagedInterventionKeepsItsIntendedTargetAcrossFollowUps() {
        val question = "What was she trying to get out of staging the incident? Why did she want him to call?"
        val lookup = talkSceneLookup(question,"","Did they stop Mara Larsen or someone else?")
        assertTrue(lookup.contains("Larsen") && lookup.contains("pretend"))
        assertTrue(talkSceneQuestionFocus(question).contains("actual goal"))
        assertTrue(talkSceneQuestionFocus("Did they stop Mara Larsen or follow the wrong car?").contains("Do not assign"))
    }

    @Test fun nearMatchingSpokenQuoteUsesOnlyAnUnambiguousTimedLine() {
        val heard = "Why doesn't she take off her answer as literal? What does the word answer mean here?"
        val prefix = JSONObject().put("timedTranscript", "42.4\tOffer answer.\n46.0\tShe meant something else.")
        val recall = JSONObject().put("storyThroughAnchor",prefix)
        assertTrue(clarifyTalkHeardQuote(heard,recall).contains("\"Offer answer\""))
        prefix.put("timedTranscript", "42.4\tOffer answer.\n46.0\tOff her answer.")
        assertEquals(heard,clarifyTalkHeardQuote(heard,recall))
        assertEquals("Can she take off her jacket as the ritual begins?",
            clarifyTalkHeardQuote("Can she take off her jacket as the ritual begins?",recall))
    }

    @Test fun literalDialogueQuestionsDoNotImportSynopsisAsAnExplanation() {
        val recall = JSONObject().put("mode","search").put("matchingExchanges",JSONArray().put("Quoted cue"))
        val data = JSONObject().put("episodeRecall",recall)
            .put("storyResearch",JSONObject().put("corroboratedBackground", "Synopsis claim"))
        val result = focusedTalkSceneReply(data,"Why isn't the direction clear?").toString()
        assertTrue(result.contains("Quoted cue"))
        assertFalse(result.contains("Synopsis claim"))
    }

    @Test fun evidenceQuestionsNeedTheDiscoveryThatActuallyChangedTheBelief() {
        val question = "Who found the evidence that made her doubt the photograph?"
        val focus = talkSceneQuestionFocus(question)
        assertTrue(focus.contains("written, shown or heard"))
        val alreadySeen = JSONArray().put(10.0).put("The locked box")
        val local = JSONArray().put(JSONObject().put("exchange",JSONArray().put(alreadySeen)))
        val extra = JSONArray().put(25.0).put(26.0).put("The letter came from her sister")
        val support = JSONArray().put(JSONArray().put(10.0).put(11.0).put("The locked box")).put(extra)
        val packet = JSONObject().put("episodeRecall",JSONObject().put("mode","search").put("matchingExchanges",local))
            .put("storyResearch",JSONObject().put("supportingDialogue",support))
        val result = focusedTalkSceneReply(packet,question).getJSONObject("storyResearch").getJSONArray("supportingDialogue")
        assertEquals(1,result.length())
        assertEquals(extra.toString(),result.getJSONArray(0).toString())
    }

    @Test fun screenEvidenceCanRetrieveEarlierVideoWithCluesFromTheActualQuestion() {
        val lookup = talkSceneLookup("Who found the evidence that made her doubt the display?", "", "What if it looks green?")
        assertTrue(lookup.contains("footage") && lookup.contains("video") && lookup.contains("green"))
        assertEquals(listOf(51.0,56.0,80.0,85.0),earlierTalkEvidenceFramePositions(listOf(51.0,80.0,99.0,101.0),100.0))
        assertFalse(talkRecordedEvidenceQuestion("What did he put on the display?"))
    }

    @Test fun earlierRecordingUsesARelevantEnvironmentalSoundAsAVisualSearchCue() {
        val cue = com.aliflix.app.player.SubtitleCue(150.0,153.0,"[birds chirping]")
        val other = com.aliflix.app.player.SubtitleCue(115.0,116.0,"[long sigh]")
        val future = com.aliflix.app.player.SubtitleCue(285.0,290.0,"[birds chirping]")
        val question = "What evidence made her doubt the display? She says it looks green outside."
        assertEquals(listOf(cue),talkEarlierRecordingCues(question,listOf(other,cue,future),280.0))
        val recent = com.aliflix.app.player.SubtitleCue(260.0,265.0,"It's green outside.")
        assertEquals(listOf(cue),talkEarlierRecordingCues("What evidence made her doubt the display?",listOf(other,cue,recent),280.0))
        assertTrue(talkRecordingSoundCue(cue))
        assertFalse(talkRecordingSoundCue(other))
        assertTrue(talkEarlierRecordingCues("What is she doing?",listOf(cue),280.0).isEmpty())
        val frames = listOf(100.0,150.0,155.0,290.0).map { TalkSceneFrame(it,byteArrayOf(1)) }
        assertEquals(listOf(150.0,155.0),talkRecordingFrames(frames,listOf(150.0),280.0).map { it.seconds })
        val scene = TalkSceneContext("episode",1,280.0,JSONObject(),
            listOf(TalkSceneFrame(280.0,byteArrayOf(1))))
        assertEquals(listOf(100.0,150.0,155.0,280.0),talkStoryPacketFrames(scene,question,frames).map { it.seconds })
    }

    @Test fun priorQuestionSurvivesAReplyWithoutAToolAndLateSpeechFragments() {
        val history = TalkPauseQuestions()
        history.remember("pause",1,"If the outside is green?")
        assertEquals("If the outside is green?",history.preceding("pause",2))
        history.remember("pause",2,"Who found the evidence")
        history.remember("pause",2,"Who found the evidence earlier?")
        assertEquals("If the outside is green?",history.preceding("pause",2))
        assertEquals("Who found the evidence earlier?",history.preceding("pause",3))
        assertNull(history.preceding("different pause",3))
    }
    @Test fun recurringActionsNeedTheirPracticalCauseEvenWhenTheQuestionMentionsFeelings() {
        val focus = talkSceneQuestionFocus("Why does she have to keep moving if she likes it here?")
        assertTrue(focus.contains("underlying condition"))
        assertTrue(talkSceneQuestionFocus("Warum muss sie wieder umziehen?").contains("practical reason"))
        assertFalse(talkSceneQuestionFocus("Why is she upset?").contains("practical reason"))
    }
    @Test fun unsupportedAssignmentCannotBeReintroducedByTheCompiler() {
        val roles = JSONObject().put("makerExchangeFound",false)
        val earlier = JSONObject().put("matchAt",55.0).put("exchange","It was dye.")
        val recall = JSONObject().put("mode","search").put("roleEvidence",roles)
            .put("matchingExchanges",JSONArray().put(earlier))
            .put("storyThroughAnchor",JSONObject().put("timedTranscript","10\tOpening\n".repeat(200)+"91\tThe latch broke."))
        val raw = JSONObject().put("episodeRecall",recall).put("storyUnderstanding",JSONObject()
            .put("explanation","Nora built it").put("supportingDialogue",JSONArray().put("The latch broke.")))
        val reply = focusedTalkSceneReply(raw).toString()
        assertTrue(reply.contains("It was dye.") && reply.contains("The latch broke."))
        assertFalse(reply.contains("Nora"))
        assertTrue(reply.length < raw.toString().length / 2)
    }
    @Test fun delayedStoryDataNeverCrossesASeekEpisodeOrSubtitleChange() {
        val source = JSONObject().put("requestId","source").put("contentKey","tv:7:1:2")
            .put("positionSeconds",101.0).put("episode",2).put("subtitleEdition","original")
        assertTrue(sameTalkPause(source, JSONObject(source.toString())))
        for ((key,value) in listOf("positionSeconds" to 100.99, "positionSeconds" to 115.0,
            "requestId" to "fallback", "subtitleEdition" to "dub", "episode" to 3)) {
            assertFalse(key, sameTalkPause(source, JSONObject(source.toString()).put(key,value)))
        }
    }

    @Test fun pronounFollowUpsKeepCluesWithoutCarryingAnOldTimestampOrSpoiler() {
        val lookup = talkSceneLookup("Why that one?", "valve", "What did she pour at 8:30 into the hatch?")
        assertTrue(lookup.contains("hatch") && lookup.contains("valve"))
        assertEquals(TalkRecallMode.SEARCH, parseTalkRecallRequest(lookup, 900.0).mode)
        assertEquals("What happened at 1:15?", talkSceneLookup("What happened at 1:15?", "jam", "old"))
        val frames = listOf(10.0,12.0,13.0,14.0,15.0).map { TalkSceneFrame(it,byteArrayOf(1)) }
        val scene = TalkSceneContext("episode",1,14.0,JSONObject(),frames)
        assertEquals(listOf(10.0,13.0),talkSupplementalFrames(scene,frames,setOf(12.05,14.0)).map{it.seconds})
    }
    @Test fun worriedCharacterQuestionKeepsBeliefStatusNextToTheActualQuestion() {
        assertTrue(talkSceneQuestionFocus("Why is she nervous about her bag?").contains("BELIEVES"))
        assertTrue(talkSceneQuestionFocus("Who is visiting her?").isEmpty())
    }
    @Test fun deduplicatesResearchAndRecallWithoutLosingQuestionFocusedEvidence() {
        val original=JSONObject().put("anchorSeconds",60)
            .put("episodeRecall",JSONObject().put("storyThroughAnchor",JSONObject().put("timedTranscript","10.00\tEarlier cause.\n60.00\tCurrent line.\n")))
            .put("storyResearch",JSONObject().put("mode","direct_player_evidence")
                .put("mentionedCharacters",JSONArray().put(JSONObject().put("name","Jane").put("performer","Credited actor").put("scope","Repeated invariant")))
                .put("supportingDialogue",JSONArray().put(JSONArray(listOf(10.001,12.0,"Earlier cause."))).put(JSONArray(listOf(20.0,22.0,"Missing earlier setup.")))))
        val wire=compactTalkSceneMetadata(original)
        assertEquals("60.00\tCurrent line.\n",wire.getJSONObject("episodeRecall").getJSONObject("storyThroughAnchor").getString("timedTranscript"))
        assertEquals(2,wire.getJSONObject("storyResearch").getJSONArray("supportingDialogue").length())
        assertEquals("Credited actor",wire.getJSONObject("storyResearch").getJSONArray("mentionedCharacters").getJSONObject(0).getString("performer"))
        assertTrue(original.getJSONObject("storyResearch").has("supportingDialogue"))
    }
    @Test fun removesDuplicateCopiesWithoutLosingAnEarlierOrCurrentDialogueLine() {
        val original=JSONObject().put("anchorSeconds",60).put("captionEdition","selected-cut")
            .put("timelineIndex",JSONArray().put(JSONObject().put("hint","x".repeat(1000))))
            .put("storyThroughAnchor",JSONObject().put("timedTranscript","10.00\tEarlier cause.\n60.00\tCurrent line.\n").put("complete",false))
            .put("scenes",JSONArray().put(JSONObject().put("startSeconds",10).put("endSeconds",60)
                .put("timedTranscript","10.00\tEarlier cause.\n20.00\tAnother relevant line.\n60.00\tCurrent line.\n")))
        val wire=compactTalkRecall(original)
        assertEquals("10.00\tEarlier cause.\n20.00\tAnother relevant line.\n60.00\tCurrent line.\n",wire.getJSONObject("storyThroughAnchor").getString("timedTranscript"))
        assertEquals("selected-cut",wire.getString("captionEdition"));assertEquals(60,wire.getInt("anchorSeconds"))
        assertFalse(wire.has("timelineIndex"));assertFalse(wire.getJSONArray("scenes").getJSONObject(0).has("timedTranscript"))
        assertTrue(original.has("timelineIndex"));assertTrue(original.getJSONArray("scenes").getJSONObject(0).has("timedTranscript"))
        assertTrue(wire.toString().length<original.toString().length)
    }
    @Test fun indexOnlyRecallRemainsAvailableWhenNoTimedPrefixExists() {
        val original=JSONObject().put("timelineIndex",JSONArray().put("earlier scene"))
        assertEquals(original.toString(),compactTalkRecall(original).toString())
    }
}
