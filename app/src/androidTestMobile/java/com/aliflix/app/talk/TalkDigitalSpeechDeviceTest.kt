package com.aliflix.app.talk

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Uses supplied speech samples through Live's digital input only. */
class TalkDigitalSpeechDeviceTest {
    @Test fun discoverTalkRendersSpeechAndBothMentionedPostersWithoutARecordingDevice() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("digitalSpeech") == "true")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val activity = launchFreshTalkActivity(localAudio = true)
        val voice = activity.voice
        val report = JSONObject()
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    voice.debugEnableDigitalSpeech()
                    voice.connect()
                }
                withTimeout(25_000) {
                    while (!voice.playerVoiceReady() || voice.state.value.sending) delay(50)
                }
                delay(750)
                val pcm = talkValidationFixture("talk-227-titles.pcm").readBytes()
                withContext(Dispatchers.Main) { voice.debugSendDigitalSpeech(pcm) }
                val end = SystemClock.elapsedRealtime()
                val answer = withTimeout(45_000) {
                    while (true) {
                        val state = voice.state.value
                        val line = state.lines.lastOrNull { it.role == "assistant" }
                        if (state.answerComplete && !state.sending && line?.titles?.count { !it.posterPath.isNullOrBlank() } == 2 &&
                            voice.debugFirstAudioAt > 0) return@withTimeout line
                        delay(75)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("No spoken answer with both posters")
                }
                assertEquals(setOf(329865,157336), answer.titles.map { it.id }.toSet())
                val responseLines=voice.state.value.lines.dropWhile { it.role!="user" }.filter { it.role=="assistant" }
                assertEquals(responseLines.joinToString { it.text }, 1, responseLines.size)
                assertFalse(Regex("(?i)\b(?:lookup|hit a snag|try again|unavailable)\b").containsMatchIn(answer.text))
                assertTrue(voice.state.value.lines.last { it.role == "user" }.text.contains("Interstellar", ignoreCase = true))
                assertEquals(-1, voice.debugAudioSnapshot().getInt("recordSource"))
                report.put("answer", answer.text).put("cards", JSONArray(answer.titles.map { it.json() }))
                    .put("firstAudioAfterSpeechMs", (voice.debugFirstAudioAt - end).coerceAtLeast(0))
            }
        } finally {
            report.put("audio", voice.debugAudioSnapshot())
                .put("lines", JSONArray(voice.state.value.lines.map { it.role+": "+it.text }))
                .put("wire", JSONArray(voice.debugWireEvents.toList()))
            File(instrument.targetContext.getExternalFilesDir(null), "talk-digital-speech.json").writeText(report.toString(2))
            instrument.runOnMainSync { voice.suspendSession(); activity.finish() }
        }
    }
}
