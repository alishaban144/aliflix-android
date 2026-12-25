@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.tvlink.TvClient
import com.aliflix.tvlink.TvEndpoint
import com.aliflix.tvlink.TvLibraryEntry
import com.aliflix.tvlink.TvProgressEntry
import com.aliflix.tvlink.TvSyncPayload
import com.aliflix.tvlink.TvSyncedPreferences
import com.aliflix.tvlink.tvCommand
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end TV remote-only (zero touch, zero ACTION_CLICK) UX verification:
 * - Pairing Continue works via DPAD_CENTER
 * - Background sync-state immediately populates "Recently Played" as Row 1 on Home
 * - DPAD_UP reaches Top Nav Bar, DPAD_DOWN leaves Top Nav Bar into Home content and scrolls
 * - DPAD_CENTER opens More Info (Detail) and Back returns cleanly
 * - Search instant keyboard accepts DPAD_CENTER typing and moves Right to results
 * - My Space tabs switch via DPAD_CENTER
 * - Settings shows Update as Section 1, toggles Playback setting, and Unlinks via TV-native confirm overlay
 */
@RunWith(AndroidJUnit4::class)
class TvRemoteUxTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun remoteOnlyNavigationSyncSettingsAndUnlink() {
        val ctx = instrumentation.targetContext
        ctx.getSharedPreferences("tv-link", 0).edit().clear().commit()
        ctx.filesDir.resolve("tv-library.json").delete()

        ActivityScenario.launch(TvActivity::class.java).use { scenario ->
            // Wait for pairing QR screen
            var qrRaw = ""
            await(45_000) {
                var shown = false
                scenario.onActivity { activity -> shown = hasQr(activity.window.decorView) }
                if (shown) qrRaw = runCatching { decodeQrRaw() }.getOrDefault("")
                qrRaw.startsWith("ALIFLIX2:")
            }

            // Pair over LAN and push synced library (guest/account parity) with Recently Played items
            val endpoint = TvEndpoint.parse(qrRaw)
            val pairReply = TvClient.exchange(endpoint, tvCommand("pair", endpoint.secret))
            assertEquals("paired", pairReply.getString("state"))
            val linked = endpoint.copy(secret = pairReply.getString("secret"))

            val now = System.currentTimeMillis()
            val syncPayload = TvSyncPayload(
                myList = listOf(
                    TvLibraryEntry(550, "movie", "Fight Club", year = "1999", rating = 8.4, lastPlayedAt = now - 5_000L),
                ),
                favorites = listOf(
                    TvLibraryEntry(155, "movie", "The Dark Knight", year = "2008", rating = 8.5, lastPlayedAt = now - 10_000L),
                ),
                recent = listOf(
                    TvLibraryEntry(1399, "tv", "Game of Thrones", year = "2011", rating = 8.4, genres = listOf("Drama"), lastPlayedAt = now),
                    TvLibraryEntry(550, "movie", "Fight Club", year = "1999", rating = 8.4, lastPlayedAt = now - 5_000L),
                ),
                progress = listOf(
                    TvProgressEntry("tv:1399:s1:e2", 300_000L, 3_600_000L, updatedAt = now, season = 1, episode = 2, episodeTitle = "The Kingsroad"),
                ),
                preferences = TvSyncedPreferences(subtitleLanguage = "en", playNextEpisode = true, updatedAt = now),
                syncedAt = now,
            )
            val syncReply = TvClient.exchange(
                linked,
                tvCommand("sync-state", linked.secret).put("state", syncPayload.json()),
            )
            assertEquals("accepted", syncReply.getString("state"))

            // Home must show "Recently Played" Row 1 with synced title and "More Info" action button
            await(15_000) {
                hasNodeText("Recently Played") && hasNodeText("Game of Thrones")
            }

            // Focus starts on Hero action button ("Resume S1 E2" or "Play"); press RIGHT -> "More Info", then DPAD_CENTER
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            await(10_000) {
                hasNodeText("Back") && hasNodeText("My List")
            }

            // Press BACK to return cleanly from More Info to Home
            press(KeyEvent.KEYCODE_BACK)
            await(10_000) { hasNodeText("Recently Played") }

            // Verify DPAD_UP reaches Top Nav Bar and DPAD_DOWN leaves Top Nav Bar back into Home content
            press(KeyEvent.KEYCODE_DPAD_UP)
            await(5_000) { isNodeFocused("Home") || isNodeFocused("Search") || isNodeFocused("My Space") || isNodeFocused("Settings") }
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            await(5_000) { !isNodeFocused("Home") && !isNodeFocused("Search") && !isNodeFocused("My Space") && !isNodeFocused("Settings") }

            // Navigate to Search via Top Nav Bar and type with D-pad on-screen keyboard
            press(KeyEvent.KEYCODE_DPAD_UP)
            await(5_000) { hasNodeText("Search") }
            val moveSearchOk = focusTopTabAndSelect("Search")
            assertTrue("Should open Search tab via D-pad", moveSearchOk)
            await(8_000) { hasNodeText("Space") && hasNodeText("Clear") }

            // Type "aa" via DPAD_CENTER on initial focused key 'A'
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            await(5_000) { hasNodeText("aa") }

            // Navigate to My Space and verify synced tabs & content
            press(KeyEvent.KEYCODE_BACK)
            await(5_000) { isNodeFocused("Search") || isNodeFocused("Home") }
            assertTrue("Should open My Space tab via D-pad", focusTopTabAndSelect("My Space"))
            await(8_000) { hasNodeText("Favorites") && hasNodeText("Game of Thrones") }

            // Switch to My List via DPAD_RIGHT + DPAD_CENTER
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            await(8_000) { hasNodeText("Fight Club") }

            // Navigate to Settings and verify Update is Section 1 at the top
            press(KeyEvent.KEYCODE_BACK)
            await(5_000) { isNodeFocused("My Space") || isNodeFocused("Home") }
            assertTrue("Should open Settings tab via D-pad", focusTopTabAndSelect("Settings"))
            await(8_000) { hasNodeText("UPDATE") && hasNodeText("App Update") }

            // Verify Update appears vertically above Playback
            val updateTop = nodeTop("App Update")
            val playbackTop = nodeTop("PLAYBACK")
            assertTrue("Update must appear above Playback ($updateTop vs $playbackTop)", updateTop in 0 until playbackTop)

            // Scroll down with DPAD_DOWN to Auto-Play Next and toggle it with DPAD_CENTER
            val toggled = moveDownUntilFocused("Auto-Play Next", maxSteps = 8)
            assertTrue("Should focus Auto-Play Next via DPAD_DOWN", toggled)
            assertTrue("Auto-Play Next should start On", hasNodeText("On"))
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            await(5_000) { hasNodeText("Off") }

            // Scroll down with DPAD_DOWN to Unlink TV, open TV-native confirm overlay, and confirm Unlink via D-pad
            assertTrue("Should focus Unlink TV via DPAD_DOWN", moveDownUntilFocused("Unlink TV", maxSteps = 14))
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            await(6_000) { hasNodeText("Unlink TV?") && hasNodeText("Cancel") && hasNodeText("Unlink") }
            // Cancel is auto-focused; press RIGHT -> Unlink, then DPAD_CENTER
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)

            // Must return cleanly to Pairing QR screen
            await(12_000) {
                var shown = false
                scenario.onActivity { activity -> shown = hasQr(activity.window.decorView) }
                shown
            }
        }
    }

    private fun focusTopTabAndSelect(targetLabel: String): Boolean {
        repeat(6) {
            if (isNodeFocused(targetLabel)) {
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                return true
            }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            SystemClock.sleep(160)
            if (isNodeFocused(targetLabel)) {
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                return true
            }
        }
        repeat(6) {
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            SystemClock.sleep(160)
            if (isNodeFocused(targetLabel)) {
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                return true
            }
        }
        return false
    }

    private fun moveDownUntilFocused(targetLabel: String, maxSteps: Int): Boolean {
        repeat(maxSteps) {
            if (isNodeFocused(targetLabel)) return true
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            SystemClock.sleep(180)
            if (isNodeFocused(targetLabel)) return true
        }
        return false
    }

    private fun press(keyCode: Int) {
        instrumentation.sendKeyDownUpSync(keyCode)
        SystemClock.sleep(180)
    }

    private fun isNodeFocused(label: String): Boolean {
        val node = findNodeByText(label) ?: return false
        var cur: AccessibilityNodeInfo? = node
        repeat(3) {
            val active = cur ?: return false
            if (active.isFocused) return true
            cur = active.parent
        }
        return false
    }

    private fun nodeTop(label: String): Int {
        val node = findNodeByText(label) ?: return -1
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        return rect.top
    }

    private fun hasNodeText(text: String): Boolean = findNodeByText(text) != null

    private fun findNodeByText(text: String): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            automation.clearCache()
        }
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            val nodeText = node.text?.toString()
            val nodeDesc = node.contentDescription?.toString()
            if (nodeText == text || nodeDesc == text || (nodeText != null && nodeText.contains(text))) return node
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        return walk(automation.rootInActiveWindow)
    }

    private fun decodeQrRaw(): String {
        val image = instrumentation.uiAutomation.takeScreenshot()
        try {
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            val source = RGBLuminanceSource(image.width, image.height, pixels)
            return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        } finally {
            image.recycle()
        }
    }

    private fun hasQr(view: View): Boolean =
        (view.isShown && view.contentDescription == "Aliflix TV pairing QR code") ||
            (view is ViewGroup && (0 until view.childCount).any { hasQr(view.getChildAt(it)) })

    private fun await(timeout: Long = 15_000, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!check()) {
            assertTrue("Timed out waiting for TV UI state", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(200)
        }
    }
}
