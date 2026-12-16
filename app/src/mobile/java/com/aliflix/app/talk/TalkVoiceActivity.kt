package com.aliflix.app.talk

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.aliflix.app.ui.theme.AliflixMobileTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

class TalkVoiceActivity : ComponentActivity() {
    companion object {
        internal fun duplexIntent(context: Context, viewing: JSONObject? = null) = Intent(context, TalkVoiceActivity::class.java)
            .putExtra("duplexVoice", true).putExtra("duplexViewing", viewing?.toString())
    }

    internal val voice by lazy { TalkVoiceSession(this, lifecycleScope, restoreHistory=!(com.aliflix.app.BuildConfig.DEBUG&&intent.getBooleanExtra("validationFreshHistory",false))) }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) voice.setTextMode(true)
        lifecycleScope.launch { voice.connect() }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("duplexVoice", false)) {
            volumeControlStream = AudioManager.STREAM_VOICE_CALL
            val viewing = intent.getStringExtra("duplexViewing")?.let { JSONObject(it) }
            setContent {
                AliflixMobileTheme {
                    TalkDuplexScreen(viewing, answer = { voice.duplexAnswer(it, viewing) }, onClose = ::finish)
                }
            }
            return
        }
        volumeControlStream = AudioManager.STREAM_MUSIC
        lifecycleScope.launch {
            voice.state.collect { state ->
                volumeControlStream = talkActivityVolumeStream(state.textMode, voice.usesActiveCommunicationAudio)
            }
        }
        if(intent.getBooleanExtra("textMode",false)||intent.getBooleanExtra("agentTasks",false))voice.setTextMode(true)
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        if(savedInstanceState==null)intent.getStringExtra("initialPrompt")?.takeIf{it.isNotBlank()}?.let { prompt ->
            intent.getStringExtra("initialTitle")?.let { raw -> runCatching{org.json.JSONObject(raw)}.getOrNull()?.let { voice.seedTitle(it) } }
            voice.sendText(prompt)
        }
        setContent {
            AliflixMobileTheme {
                TalkVoiceScreen(voice, onStart = ::startListening, onClose = ::finish,
                    onDuplex = { voice.pauseSession(); startActivity(duplexIntent(this)) })
            }
        }
    }
    private fun startListening() {
        if(com.aliflix.app.BuildConfig.DEBUG&&intent.getBooleanExtra("validationLocalAudio",false))return
        if(voice.state.value.textMode){lifecycleScope.launch { voice.connect() };return}
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            lifecycleScope.launch { voice.connect() }
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    override fun onStart() { super.onStart();voice.restoreRoutedConversation() }
    // The microphone and sockets never survive the visible experience.
    // Returning requires an explicit retry; a backgrounded phone cannot record.
    override fun onStop() { voice.handoff();voice.pauseSession(); super.onStop() }
    override fun onDestroy() { voice.close(); super.onDestroy() }
}
