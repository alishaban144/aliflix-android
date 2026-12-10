package com.aliflix.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.aliflix.app.player.WebPlayerController
import com.aliflix.app.ui.AliflixApp
import com.aliflix.app.ui.theme.AliflixMobileTheme

open class MainActivity : ComponentActivity() {
    protected open val conversationTitle: com.aliflix.app.model.Media? get() = null
    protected open val conversationAction: org.json.JSONObject? get() = null
    private val viewModel: AliflixViewModel by viewModels()
    private val playerControllerLazy = lazy { WebPlayerController(this, viewModel.playbackProgressStore) }
    private val playerController: WebPlayerController get() = playerControllerLazy.value

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null && conversationTitle == null && conversationAction == null) {
            setComposeContentCaptureEnabled(false)
            com.aliflix.app.ui.launch.AliflixLaunchGate.beginLaunch()
        } else {
            com.aliflix.app.ui.launch.AliflixLaunchGate.markComplete()
        }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        setContent {
            AliflixMobileTheme {
                AliflixApp(
                    viewModel = viewModel,
                    playerControllerProvider = { playerController },
                    initialMedia = conversationTitle,
                    assistantAction = conversationAction,
                    onInitialDetailClosed = { finish() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        androidx.core.view.ViewCompat.requestApplyInsets(window.decorView)
    }

    override fun onDestroy() {
        if (isFinishing) {
            setComposeContentCaptureEnabled(true)
            com.aliflix.app.ui.launch.AliflixLaunchGate.markComplete()
        }
        if (playerControllerLazy.isInitialized()) playerController.destroy()
        super.onDestroy()
    }

    override fun onStop() {
        if (playerControllerLazy.isInitialized()) playerController.onAppBackground()
        super.onStop()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun setComposeContentCaptureEnabled(enabled: Boolean) {
        androidx.compose.ui.contentcapture.ContentCaptureManager.isEnabled = enabled
    }

}
