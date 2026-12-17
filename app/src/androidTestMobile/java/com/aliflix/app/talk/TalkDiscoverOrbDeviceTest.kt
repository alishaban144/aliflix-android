package com.aliflix.app.talk

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.aliflix.app.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exercises Discover's normal Talk entry point, Live 1 default, mute/unmute, saved voice preference, and explicit Live 1 switching. */
class TalkDiscoverOrbDeviceTest {
    @Test
    fun discoverTalkStartsLiveOneAndHonorsSavedVoice() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveOrb") == "true")
        val context = instrumentation.targetContext
        val prefs = context.getSharedPreferences("aliflix-talk", Context.MODE_PRIVATE)
        val originalVoice = prefs.getString("voice", null)

        val ui = TalkOrbDeviceChecks(instrumentation)
        suspend fun resumedTalk(): TalkVoiceActivity? = withContext(Dispatchers.Main) {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<TalkVoiceActivity>()
                .lastOrNull()
        }

        try {
            prefs.edit().remove("voice").commit()
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking {
                    try {
                        ui.tap("Discover")
                        for (voice in listOf(DEFAULT_TALK_VOICE, "Aoede")) {
                            if (voice != DEFAULT_TALK_VOICE) prefs.edit().putString("voice", voice).commit()
                            ui.tap("Talk")
                            val talk = withTimeout(10_000) {
                                var current = resumedTalk()
                                while (current == null) { delay(80); current = resumedTalk() }
                                current
                            }
                            ui.awaitLive(talk.voice, voice)
                            if (voice == DEFAULT_TALK_VOICE) ui.checkOrb(talk, talk.voice, playerMode = false)
                            ui.tap("Close conversation")
                            withTimeout(8_000) { while (resumedTalk() != null) delay(80) }
                        }
                    } finally {
                        resumedTalk()?.let { active ->
                            withContext(Dispatchers.Main) {
                                active.voice.suspendSession()
                                active.finish()
                            }
                            delay(300)
                        }
                        ui.node("Home")?.let {
                            ui.tap("Home")
                            delay(300)
                        }
                    }
                }
            }
        } finally {
            prefs.edit().apply {
                if (originalVoice == null) remove("voice") else putString("voice", originalVoice)
            }.commit()
        }
    }
}
