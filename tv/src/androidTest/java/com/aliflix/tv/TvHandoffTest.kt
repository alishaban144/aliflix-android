@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aliflix.tvlink.*
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.Closeable
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class TvHandoffTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun qrPairingAndIndependentPlaybackWithCorrectedSubtitles() {
        instrumentation.targetContext.getSharedPreferences("tv-link", 0).edit().clear().commit()
        val media = instrumentation.context.assets.open("cast-test.mp4").use { it.readBytes() }
        Fixture(media).use { fixture ->
            ActivityScenario.launch(TvActivity::class.java).use { scenario ->
                var qr: TvEndpoint? = null
                await(45_000) {
                    var visible = false
                    scenario.onActivity { activity ->
                        visible = hasQr(activity.window.decorView)
                    }
                    visible
                }
                await(15_000) {
                    qr = runCatching { decodeQr() }.getOrNull()
                    qr != null
                }
                val endpoint = requireNotNull(qr)
                val rawQr = decodeQrRaw()
                assertTrue("Expected compact ALIFLIX2 QR, got $rawQr", rawQr.startsWith("ALIFLIX2:"))
                val forbidden = TvClient.exchange(endpoint, tvCommand("ping", tvSecret()))
                assertEquals("unlinked", forbidden.getString("state"))
                assertThrows(javax.net.ssl.SSLException::class.java) {
                    TvClient.exchange(endpoint.copy(fingerprint = tvSecret()), tvCommand("pair", endpoint.secret))
                }
                val discovered = TvDiscoveryClient.discover(
                    timeoutMs = 1_500,
                    targets = listOf(java.net.InetAddress.getByName("127.0.0.1")),
                )
                assertTrue("UDP discovery should advertise the pairing TV", discovered.any { it.fingerprint == endpoint.fingerprint && it.pairing })
                val reply = TvClient.exchange(endpoint, tvCommand("pair", endpoint.secret))
                assertEquals("paired", reply.getString("state"))
                val linked = endpoint.copy(secret = reply.getString("secret"))
                assertEquals("rejected", TvClient.exchange(endpoint, tvCommand("pair", endpoint.secret)).getString("state"))
                val id = tvSecret()
                fun command(name: String) = TvClient.exchange(linked, tvCommand(name, linked.secret).put("id", id))
                    .getString("state")
                val payload = TvPlayback(
                    TvStream("http://127.0.0.1:${fixture.port}/video.mp4", "video/mp4",
                        "http://127.0.0.1:${fixture.port}/", "AliflixFixture", "test=tv"),
                    "Handoff fixture", 4_000,
                    subtitlesVtt = "WEBVTT\n\n00:00:03.900 --> 00:01:00.000\nCorrected cue\n\n",
                    subtitleLanguage = "en", speed = 1.25f, subtitleSize = 30f, subtitleOpacity = .5f,
                )
                assertEquals("preparing", TvClient.exchange(linked, tvCommand("prepare", linked.secret)
                    .put("id", id).put("playback", payload.json())).getString("state"))
                var state = "preparing"
                await(40_000) {
                    state = command("status")
                    check(state != "error") { "TV failed to decode fixture" }
                    state == "ready"
                }
                assertEquals("playing", command("start"))
                await {
                    var playing = false
                    scenario.onActivity { activity ->
                        val player = findPlayer(activity.window.decorView)?.player
                        playing = player?.isPlaying == true && player.currentPosition >= 4_000 &&
                            player.playbackParameters.speed == 1.25f &&
                            activity.externalCaptionText().any { it.contains("Corrected cue") }
                    }
                    playing
                }
                assertTrue("TV itself requested fixture with expected headers", fixture.authorized.get() > 0)
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                scenario.onActivity { activity ->
                    val sync = findButton(activity.window.decorView, "Sync subtitles")
                    assertNotNull("Subtitle sync is available on the TV remote", sync)
                    sync!!.requestFocus()
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                val status = TvClient.exchange(linked, tvCommand("caption-status", linked.secret).put("id", id))
                val syncRequest = status.getString("syncRequest")
                assertTrue(syncRequest.isNotBlank())
                val updated = payload.captions().copy(vtt = "WEBVTT\n\n00:00:00.500 --> 00:01:30.000\nUpdated by phone\n\n")
                assertEquals("accepted", TvClient.exchange(linked, tvCommand("captions", linked.secret).put("id", id)
                    .put("syncRequest", syncRequest).put("result", "synced").put("captions", updated.json())).getString("state"))
                await {
                    var visible = false
                    scenario.onActivity { activity ->
                        visible = activity.externalCaptionText().contains("Updated by phone") &&
                            findPlayer(activity.window.decorView)?.player?.isPlaying == true
                    }
                    visible
                }

                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PAUSE)
                await {
                    var paused = false
                    scenario.onActivity { paused = findPlayer(it.window.decorView)?.player?.isPlaying == false }
                    paused
                }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_PLAY)
                await {
                    var playing = false
                    scenario.onActivity { playing = findPlayer(it.window.decorView)?.player?.isPlaying == true }
                    playing
                }
                assertEquals("unlinked", command("unlink"))
                assertEquals("unlinked", command("ping"))
                // Even after the phone disconnects, the TV media session and remote remain independent.
                val before = LongArray(1)
                scenario.onActivity { before[0] = requireNotNull(findPlayer(it.window.decorView)?.player).currentPosition }
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                await {
                    var sought = false
                    scenario.onActivity { sought = requireNotNull(findPlayer(it.window.decorView)?.player).currentPosition > before[0] + 10_000 }
                    sought
                }
            }
        }
    }

    @Test fun pinPairingAndLockoutRotation() {
        instrumentation.targetContext.getSharedPreferences("tv-link", 0).edit().clear().commit()
        ActivityScenario.launch(TvActivity::class.java).use { scenario ->
            var pin = ""
            await(45_000) {
                scenario.onActivity { activity ->
                    pin = findPin(activity.window.decorView).orEmpty()
                }
                pin.matches(Regex("[0-9]{6}"))
            }
            val endpoint = TvEndpoint.parse(decodeQrRaw())
            val firstPin = pin
            repeat(5) {
                assertEquals(
                    "rejected",
                    TvClient.exchange(endpoint, tvCommand("pair", "0".repeat(32)).put("pin", if (firstPin == "000000") "999999" else "000000"))
                        .getString("state"),
                )
            }
            var rotatedPin = firstPin
            await(10_000) {
                scenario.onActivity { activity ->
                    rotatedPin = findPin(activity.window.decorView).orEmpty()
                }
                rotatedPin.matches(Regex("[0-9]{6}")) && rotatedPin != firstPin
            }
            assertEquals(
                "rejected",
                TvClient.exchange(endpoint, tvCommand("pair", "0".repeat(32)).put("pin", firstPin)).getString("state"),
            )
            val paired = TvClient.exchange(endpoint, tvCommand("pair", "0".repeat(32)).put("pin", rotatedPin))
            assertEquals("paired", paired.getString("state"))
            val linked = endpoint.copy(secret = paired.getString("secret"))
            assertEquals("linked", TvClient.exchange(linked, tvCommand("ping", linked.secret)).getString("state"))
            assertEquals("unlinked", TvClient.exchange(linked, tvCommand("unlink", linked.secret)).getString("state"))
        }
    }

    private fun decodeQrRaw(): String {
        val image = instrumentation.uiAutomation.takeScreenshot()
        try {
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            val source = RGBLuminanceSource(image.width, image.height, pixels)
            return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        } finally { image.recycle() }
    }

    private fun decodeQr(): TvEndpoint = TvEndpoint.parse(decodeQrRaw())

    private fun findPin(view: View): String? {
        val desc = view.contentDescription?.toString().orEmpty()
        if (view.isShown && desc.startsWith("Pairing code ")) return desc.removePrefix("Pairing code ").trim()
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findPin(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun hasQr(view: View): Boolean =
        (view.isShown && view.contentDescription == "Aliflix TV pairing QR code") ||
            (view is ViewGroup && (0 until view.childCount).any { hasQr(view.getChildAt(it)) })

    private fun findButton(view: View, label: String): Button? {
        if (view is Button && view.text.toString() == label && view.isShown) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findButton(view.getChildAt(index), label)?.let { return it }
        }
        return null
    }

    private fun findPlayer(view: View): PlayerView? {
        if (view is PlayerView) return view
        if (view is ViewGroup) for (index in 0 until view.childCount) {
            findPlayer(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun await(timeout: Long = 15_000, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!check()) {
            assertTrue("Timed out waiting for TV state", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(250)
        }
    }

    private class Fixture(private val media: ByteArray) : Closeable {
        private val server = ServerSocket(0)
        val port = server.localPort
        val authorized = AtomicInteger()

        init {
            Thread {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: java.io.IOException) { break }
                    socket.use {
                        val input = BufferedReader(it.getInputStream().reader())
                        val headers = mutableMapOf<String, String>()
                        input.readLine()
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isBlank()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        if (headers["cookie"] == "test=tv" && headers["user-agent"] == "AliflixFixture" &&
                            headers["referer"] == "http://127.0.0.1:$port/") authorized.incrementAndGet()
                        val range = headers["range"]?.substringAfter("bytes=")
                        val start = range?.substringBefore('-')?.toIntOrNull() ?: 0
                        val end = range?.substringAfter('-')?.toIntOrNull() ?: media.lastIndex
                        val size = end - start + 1
                        val response = buildString {
                            append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/${media.size}\r\n")
                            append("Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nConnection: close\r\nContent-Length: $size\r\n\r\n")
                        }
                        runCatching {
                            it.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                            it.getOutputStream().write(media, start, size)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        override fun close() { server.close() }
    }
}
