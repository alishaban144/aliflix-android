package com.aliflix.app.talk

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TalkDuplexContractTest {
    @Test
    fun folaIsDefaultVoiceAndDuplexIntentCarriesOptionalViewing() {
        assertEquals("Fola", DEFAULT_TALK_VOICE)
        assertEquals(listOf("Fola", "Aoede", "Kore", "Puck", "Charon"), VOICES)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewing = JSONObject().put("title", "Arrival").put("position", 120)
        val intent = TalkVoiceActivity.duplexIntent(context, viewing)
        assertTrue(intent.getBooleanExtra("duplexVoice", false))
        assertEquals(viewing.toString(), intent.getStringExtra("duplexViewing"))
    }
}
