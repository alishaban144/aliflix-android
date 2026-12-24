package com.aliflix.app.player

import android.app.Activity
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap

internal object NativePlaybackLauncher {
    private val inMemoryRequests = ConcurrentHashMap<String, String>()

    fun storeInMemory(key: String, payload: String) {
        if (inMemoryRequests.size >= 8) inMemoryRequests.clear()
        inMemoryRequests[key] = payload
    }

    fun takeInMemory(key: String, consume: Boolean): String? =
        if (consume) inMemoryRequests.remove(key) else inMemoryRequests[key]

    fun ownsStream(url: String?): Boolean = url != null && NativePlaybackService.activeStreamUrl == url

    fun launch(activity: Activity, request: NativePlaybackRequest) {
        withPlaybackRoomConsent(activity, nativeSelection(request.selectionJson)) {
            // The Activity starts/binds the service while visible, satisfying background-start rules.
            val intent = Intent(activity, NativePlayerActivity::class.java)
            // A local library launch carries an explicit resume or restart position.
            if (request.isLocalMedia || NativePlaybackService.activeStreamUrl != request.url) {
                val id = java.util.UUID.randomUUID().toString()
                storeInMemory(id, request.toJson())
                intent.putExtra("requestId", id)
            }
            activity.startActivity(intent, nativePhoneLaunchOptions(activity))
        }
    }
}

/** In-memory UUID handoff avoids Main-thread disk I/O; file fallback keeps legacy intents working. */
internal fun nativeRequestPayload(context: android.content.Context, intent: Intent, consume: Boolean = false): String? {
    intent.getStringExtra("requestId")?.let { id ->
        NativePlaybackLauncher.takeInMemory(id, consume)?.let { return it }
    }
    intent.getStringExtra("request")?.let { return it }
    val name = intent.getStringExtra("requestFile") ?: return null
    require(name.matches(Regex("native-request-[a-f0-9-]{36}\\.json")))
    val file = java.io.File(context.cacheDir, name)
    require(file.length() in 1..8_388_608)
    return try { file.readText() } finally { if (consume) file.delete() }
}
