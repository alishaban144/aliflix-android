package com.aliflix.tv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.tv.data.TvLibraryMerge
import com.aliflix.tv.data.TvLibraryState
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import com.aliflix.tvlink.livetv.LiveTvChannel
import com.aliflix.tvlink.livetv.LiveTvFavoritesStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TvLiveTvAndSubtitlePositionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun phoneSyncNeverOverridesTvNormalSubtitlePosition() {
        val synced = TvLibraryMerge.mergeSync(
            current = TvLibraryState(),
            payload = TvSyncPayload(
                preferences = TvSyncedPreferences(subtitleLanguage = "ar", subtitleOffset = 120, updatedAt = 9_999L),
                syncedAt = 9_999L,
            ),
            nowMs = 9_999L,
        )
        assertEquals(0, synced.preferences.subtitleOffset)
        assertEquals(0.08f, subtitleBottomPadding(synced.preferences.subtitleOffset, controlsVisible = false), 0.0001f)
    }

    @Test fun tvTabLivesNearMoviesSeriesOpensGlobeAndShowsFavoritesPage() {
        val ctx = instrumentation.targetContext
        ctx.getSharedPreferences("tv-link", 0).edit().putBoolean("guestMode", true).remove("secret").commit()
        val favStore = LiveTvFavoritesStore.get(ctx)
        val seeded = LiveTvChannel(
            id = "tv-test-fav-1",
            name = "Aliflix Test Live",
            countryCode = "de",
            streamUrls = listOf("https://mcdn.br.de/br/fs/ard_alpha/hls/de/master.m3u8"),
            languages = listOf("deu"),
        )
        favStore.remove(seeded.id)
        favStore.toggle(seeded, "Germany")

        try {
            ActivityScenario.launch(TvActivity::class.java).use {
                // Verify Home shows "TV" right near "Movies" and "Series"
                await(25_000) { findNodeByText("Movies") != null && findNodeByText("Series") != null && findNodeByText("TV") != null }

                // Navigate via D-pad to Top Nav Bar -> TV tab -> Live TV Globe
                press(KeyEvent.KEYCODE_DPAD_UP)
                SystemClock.sleep(300)
                press(KeyEvent.KEYCODE_DPAD_RIGHT)
                SystemClock.sleep(300)
                press(KeyEvent.KEYCODE_DPAD_CENTER)

                await(20_000) {
                    findNodeByText("Search by country") != null &&
                        findNodeByText("Favorites") != null &&
                        findNodeByText("Shuffle") != null
                }

                // Move right from Search by country to Favorites button and open Favorites page
                press(KeyEvent.KEYCODE_DPAD_RIGHT)
                SystemClock.sleep(300)
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                await(10_000) { findNodeByText("Aliflix Test Live") != null && findNodeByText("Germany") != null }

                // Navigate to the globe & step geographically with D-pad
                press(KeyEvent.KEYCODE_BACK)
                SystemClock.sleep(400)
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                SystemClock.sleep(400)
                press(KeyEvent.KEYCODE_DPAD_RIGHT)
                SystemClock.sleep(400)
                press(KeyEvent.KEYCODE_DPAD_LEFT)
                SystemClock.sleep(300)
            }
        } finally {
            favStore.remove(seeded.id)
        }
    }

    private fun press(keyCode: Int) {
        instrumentation.sendKeyDownUpSync(keyCode)
        SystemClock.sleep(160)
    }

    private fun findNodeByText(text: String): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            val t = node.text?.toString()
            val d = node.contentDescription?.toString()
            if (t == text || d == text || (t != null && t.contains(text))) return node
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        return walk(automation.rootInActiveWindow)
    }

    private fun await(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(200)
        }
        fail("Timed out waiting for TV Live TV state after ${timeoutMs}ms")
    }
}
