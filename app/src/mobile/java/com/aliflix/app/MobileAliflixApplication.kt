package com.aliflix.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Start account hydration after the launch animation settles; rendering never awaits it. */
class MobileAliflixApplication : AliflixApplication() {
    override fun onCreate() {
        super.onCreate()
        startupIoScope.launch {
            com.aliflix.app.ui.launch.AliflixLaunchGate.awaitLaunchComplete()
            delay(250)
            com.aliflix.app.talk.TalkDownloadWork.get(this@MobileAliflixApplication)
            accountServices
            com.aliflix.app.talk.TalkAccountArchive.get(this@MobileAliflixApplication)
            delay(150)
            com.aliflix.app.tv.TvBackgroundSync.get(this@MobileAliflixApplication)
        }
    }
}
