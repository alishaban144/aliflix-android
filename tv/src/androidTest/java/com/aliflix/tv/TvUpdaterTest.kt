package com.aliflix.tv

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TvUpdaterTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun discoversUpdateAndRejectsACorruptedDownload() {
        val context = instrumentation.targetContext
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        val bytes = "invalid apk body".toByteArray()
        val manifest = JSONObject()
            .put("versionCode", installed + 1)
            .put("versionName", "9.9.9")
            .put("apkUrl", "https://github.com/alishaban144/aliflix-android/releases/download/v9.9.9/aliflix-tv.apk")
            .put("sha256", "0".repeat(64))
            .put("sizeBytes", bytes.size)
            .put("minimumSdk", 29).toString().toByteArray()
        val states = LinkedBlockingQueue<TvUpdateUi>()
        lateinit var updater: TvUpdater
        instrumentation.runOnMainSync {
            updater = TvUpdater(context, { url -> MemoryResponse(url, if (url == TV_UPDATE_URL) manifest else bytes) }, states::add)
            updater.check()
        }
        try {
            assertEquals("Update · 9.9.9", settled(states).action)
            instrumentation.runOnMainSync { updater.activate { _: Intent -> fail("Corrupt APK must never launch") } }
            assertEquals("Retry download", settled(states).action)
        } finally {
            instrumentation.runOnMainSync { updater.close() }
        }
    }

    private fun settled(states: LinkedBlockingQueue<TvUpdateUi>): TvUpdateUi {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            val state = states.poll(1, TimeUnit.SECONDS) ?: continue
            if (!state.busy) return state
        }
        error("Updater did not settle")
    }

    private class MemoryResponse(url: String, private val bytes: ByteArray) : HttpURLConnection(URL(url)) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getInputStream() = ByteArrayInputStream(bytes)
        override fun getContentLengthLong() = bytes.size.toLong()
    }
}
