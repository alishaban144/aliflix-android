package com.aliflix.app.talk

import org.junit.Assert.*
import org.junit.Test

class TalkUnconfirmedSpeechTest {
    @Test fun lateInputTranscriptReleasesEarlierReplyFramesInOrder() {
        val speech = TalkUnconfirmedSpeech<String>()
        speech.begin()
        speech.hold("audio", 50)
        speech.hold("caption", 20)
        speech.hold("complete", 10)
        assertTrue(speech.blocksOutput)
        assertEquals(listOf("audio", "caption", "complete"), speech.confirm())
        assertFalse(speech.blocksOutput)
    }

    @Test fun retryAndBargeInDiscardStaleOutputWithoutReopeningOldTurns() {
        val speech = TalkUnconfirmedSpeech<String>()
        speech.begin()
        speech.hold("stale context", 10)
        speech.discardFrames()
        speech.hold("replay reply", 10)
        speech.abandon()
        speech.hold("late reply", 10)
        assertTrue(speech.blocksOutput)
        assertTrue(speech.abandoned)
        speech.begin()
        speech.hold("new question reply", 10)
        assertEquals(listOf("new question reply"), speech.confirm())
    }
}
