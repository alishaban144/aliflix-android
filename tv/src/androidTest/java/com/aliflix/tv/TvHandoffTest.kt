@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.tv

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.awaitCancellation
import androidx.media3.ui.AspectRatioFrameLayout
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.Closeable
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class TvHandoffTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test fun qrPairingSyncStateHandoffIndependentPlaybackAndCaptions() {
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

                // Push standalone library & preferences via sync-state; verify pull-state round-trip!
                val syncPayload = TvSyncPayload(
                    myList = listOf(TvLibraryEntry(550, "movie", "Fight Club", year = "1999", rating = 8.4)),
                    favorites = listOf(TvLibraryEntry(155, "movie", "The Dark Knight", year = "2008", rating = 8.5)),
                    preferences = TvSyncedPreferences(subtitleLanguage = "en", playNextEpisode = true),
                )
                assertEquals(
                    "accepted",
                    TvClient.exchange(linked, tvCommand("sync-state", linked.secret).put("state", syncPayload.json())).getString("state"),
                )
                val pulled = TvClient.exchange(linked, tvCommand("pull-state", linked.secret))
                assertEquals("ok", pulled.getString("state"))
                val roundTripped = TvSyncPayload.parse(pulled.getJSONObject("data"))
                assertEquals("Fight Club", roundTripped.myList.firstOrNull()?.title)
                assertEquals("The Dark Knight", roundTripped.favorites.firstOrNull()?.title)

                // Hand off playback with Next Episode metadata & external captions.
                val id = tvSecret()
                fun command(name: String) = TvClient.exchange(linked, tvCommand(name, linked.secret).put("id", id))
                    .getString("state")
                val payload = TvPlayback(
                    TvStream("http://127.0.0.1:${fixture.port}/video.mp4", "video/mp4",
                        "http://127.0.0.1:${fixture.port}/", "AliflixFixture", "test=tv"),
                    "Handoff fixture", 4_000,
                    subtitlesVtt = "WEBVTT\n\n00:00:03.900 --> 00:01:00.000\nCorrected cue\n\n",
                    subtitleLanguage = "en", zoom = true, speed = 1.25f, subtitleSize = 30f, subtitleOpacity = .5f,
                    tmdbId = 1100, mediaType = "tv", season = 2, episode = 11,
                    nextEpisode = TvEpisodeRef(2, 12, "First Time in New York"),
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
                            findPlayer(activity.window.decorView)?.resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM &&
                            activity.externalCaptionText().any { it.contains("Corrected cue") }
                    }
                    playing
                }
                assertTrue("TV itself requested fixture with expected headers", fixture.authorized.get() > 0)

                // Open Compose TV HUD via D-pad Down and trigger "Sync subtitles".
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                await(8_000) { findNodeByText("Sync subtitles") != null }
                val syncNode = requireNotNull(findNodeByText("Sync subtitles"))
                var clickable: AccessibilityNodeInfo? = syncNode
                while (clickable != null && !clickable.isClickable) clickable = clickable.parent
                assertTrue("Sync subtitles node should be clickable", clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)

                val status = TvClient.exchange(linked, tvCommand("caption-status", linked.secret).put("id", id))
                assertEquals("playing", status.getString("state"))
                assertEquals("idle", TvClient.exchange(linked, tvCommand("status", linked.secret)
                    .put("id", "old")).getString("state"))
                val syncRequest = status.getString("syncRequest")
                assertEquals("accepted", TvClient.exchange(linked, tvCommand("captions", linked.secret)
                    .put("id", id).put("syncRequest", syncRequest).put("result", "syncing")).getString("state"))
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

                // Verify media keys + unlink independence.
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
            await { runCatching { TvEndpoint.parse(decodeQrRaw()) }.isSuccess }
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

    private fun seedHome(entry: TvLibraryEntry, season: Int = 0, episode: Int = 0, language: String? = null) {
        val ctx = instrumentation.targetContext
        ctx.getSharedPreferences("tv-link", 0).edit().putString("secret", tvSecret()).commit()
        val progress = if (season > 0) listOf(
            TvProgressEntry("tv:${entry.id}:s$season:e$episode", 0L, 3_600_000L,
                System.currentTimeMillis(), season = season, episode = episode),
        ) else emptyList()
        val state = TvSyncPayload(recent = listOf(entry), progress = progress,
            preferences = TvSyncedPreferences(autoSubtitles = language != null, subtitleLanguage = language ?: "en"))
        ctx.filesDir.resolve("tv-library.json").writeText(state.json().toString())
    }

    private fun remote(key: Int) {
        instrumentation.sendKeyDownUpSync(key)
        SystemClock.sleep(350)
    }

    private fun awaitPlaying(scenario: ActivityScenario<TvActivity>, timeout: Long = 20_000) {
        await(timeout) {
            var playing = false
            scenario.onActivity { activity ->
                val player = findPlayer(activity.window.decorView)?.player
                playing = player?.isPlaying == true && player.currentPosition > 250 &&
                    player.videoSize.width > 0 && player.videoSize.height > 0
            }
            playing
        }
    }

    @Test fun standaloneFallbackSeekResumeAndCancel() {
        seedHome(TvLibraryEntry(550, "movie", "Fight Club"))
        val media = instrumentation.context.assets.open("cast-test.mp4").use { it.readBytes() }
        Fixture(media).use { fixture ->
            ActivityScenario.launch(TvActivity::class.java).use { scenario ->
                val opened = AtomicInteger()
                val cancelled = AtomicInteger()
                scenario.onActivity { activity ->
                    activity.sources = { m, _, _, _, _, _, _ ->
                        flow {
                            assertEquals(550, m.id)
                            val pass = opened.incrementAndGet()
                            if (pass == 1) emit("Broken" to TvStream("http://127.0.0.1:1/missing.mp4", "video/mp4"))
                            if (pass <= 2) emit("Backup" to TvStream("http://127.0.0.1:${fixture.port}/video.mp4", "video/mp4"))
                            else try { awaitCancellation() } finally { cancelled.incrementAndGet() }
                        }
                    }
                }
                await { findNodeByText("Play") != null }
                SystemClock.sleep(450)
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                awaitPlaying(scenario)
                remote(KeyEvent.KEYCODE_DPAD_RIGHT)
                await {
                    var advanced = false
                    scenario.onActivity { advanced = (findPlayer(it.window.decorView)?.player?.currentPosition ?: 0) >= 15_000 }
                    advanced
                }
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                await { findNodeByText("Play") != null && findNodeByText("Playback") != null }
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                awaitPlaying(scenario)
                remote(KeyEvent.KEYCODE_BACK)
                remote(KeyEvent.KEYCODE_BACK)
                await { findNodeByText("Resume") != null }
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                awaitPlaying(scenario)
                scenario.onActivity { assertTrue(requireNotNull(findPlayer(it.window.decorView)?.player).currentPosition >= 15_000) }
                remote(KeyEvent.KEYCODE_BACK)
                await { findNodeByText("Resume") != null }
                // The next launch has a working cached URL and an unresolved
                // discovery job. Back must cancel both before the following launch.
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                await { opened.get() == 3 }
                remote(KeyEvent.KEYCODE_BACK)
                await { cancelled.get() == 1 && findNodeByText("Resume") != null }
                assertEquals(3, opened.get())
            }
        }
    }

    @Test fun preferredCaptionsLanguageAndAppearanceAreRemoteOnly() {
        seedHome(TvLibraryEntry(224377, "tv", "Harry Potter", year = "2026", originalLanguage = "en"), 1, 2, "ar")
        val media = instrumentation.context.assets.open("cast-test.mp4").use { it.readBytes() }
        Fixture(media).use { fixture ->
            ActivityScenario.launch(TvActivity::class.java).use { scenario ->
                val downloads = mutableListOf<String>()
                scenario.onActivity { activity ->
                    activity.sources = { m, s, e, _, _, _, _ ->
                        assertEquals(224377, m.id)
                        assertEquals(1, s)
                        assertEquals(2, e)
                        flow { emit("Fixture" to TvStream("http://127.0.0.1:${fixture.port}/video.mp4", "video/mp4")) }
                    }
                    activity.subtitleSearch = { _, season, episode, lang ->
                        assertEquals(1, season)
                        assertEquals(2, episode)
                        listOf("wrong", "invalid", "correct").map { id ->
                            com.aliflix.tv.data.TvSubtitleOption(
                                id, lang, lang, "S01E0${if (id == "wrong") 1 else 2}", "$id.srt", false, id,
                            )
                        }
                    }
                    activity.subtitleDownload = { option, _, _ ->
                        downloads += option.id
                        if (option.id == "invalid") "WEBVTT\n\nmalformed"
                        else "WEBVTT\n\n00:00.000 --> 01:00.000\n${if (option.languageCode == "ar") "مرحبا" else "Hello"}\n\n"
                    }
                }
                await { findNodeByText("Play S1 E2") != null }
                SystemClock.sleep(350)
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                awaitPlaying(scenario)
                await {
                    var visible = false
                    scenario.onActivity { visible = it.externalCaptionText().any { cue -> "مرحبا" in cue } }
                    visible
                }
                assertEquals(listOf("invalid", "correct"), downloads)
                remote(KeyEvent.KEYCODE_MEDIA_PAUSE)
                await { findNodeByText("Subtitles") != null && findNodeByText("Play") != null }
                assertNull(findNodeByText("+15 s"))
                assertNull(findNodeByText("−15 s"))
                remote(KeyEvent.KEYCODE_DPAD_RIGHT)
                if (findNodeByText("Next") != null) remote(KeyEvent.KEYCODE_DPAD_RIGHT)
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                await { findNodeByText("Language") != null }
                SystemClock.sleep(300)
                remote(KeyEvent.KEYCODE_DPAD_LEFT)
                await {
                    var visible = false
                    scenario.onActivity { visible = it.externalCaptionText().any { cue -> "Hello" in cue } }
                    visible
                }
                for (setting in listOf("Text Size", "Background", "Position")) {
                    remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    if (setting == "Text Size" && findNodeByText("Sync with Audio") != null) {
                        remote(KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                    await { findNodeByText(setting) != null }
                    remote(KeyEvent.KEYCODE_DPAD_RIGHT)
                }
                val state = TvSyncPayload.parse(org.json.JSONObject(
                    instrumentation.targetContext.filesDir.resolve("tv-library.json").readText(),
                ))
                assertEquals("en", state.preferences.subtitleLanguage)
                assertEquals(30f, state.preferences.subtitleSize, 0.001f)
                assertEquals(0.5f, state.preferences.subtitleOpacity, 0.001f)
                assertEquals(30, state.preferences.subtitleOffset)
                remote(KeyEvent.KEYCODE_BACK)
                remote(KeyEvent.KEYCODE_BACK)
                remote(KeyEvent.KEYCODE_BACK)
                await { findNodeByText("Harry Potter") != null }
            }
        }
    }

    @Test fun liveStandaloneMovieAndEpisode() {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("liveTv") == "true")
        val titles = listOf(
            TvLibraryEntry(224377, "tv", "Harry Potter", year = "2026", originalLanguage = "en"),
            TvLibraryEntry(82596, "tv", "Emily in Paris", year = "2020", originalLanguage = "en"),
            TvLibraryEntry(496243, "movie", "Parasite", year = "2019", originalLanguage = "ko"),
            TvLibraryEntry(670, "movie", "Oldboy", year = "2003", originalLanguage = "ko"),
            TvLibraryEntry(93405, "tv", "Squid Game", year = "2021", originalLanguage = "ko"),
            TvLibraryEntry(129, "movie", "Spirited Away", year = "2001", originalLanguage = "ja"),
            TvLibraryEntry(550, "movie", "Fight Club", year = "1999", originalLanguage = "en"),
            TvLibraryEntry(1396, "tv", "Breaking Bad", year = "2008", originalLanguage = "en"),
            TvLibraryEntry(88803, "tv", "Vinland Saga", year = "2019", originalLanguage = "ja", genres = listOf("Animation")),
            TvLibraryEntry(579974, "movie", "RRR", year = "2022", originalLanguage = "te"),
            TvLibraryEntry(862, "movie", "Toy Story", year = "1995", originalLanguage = "en"),
            TvLibraryEntry(60059, "tv", "Better Call Saul", year = "2015", originalLanguage = "en"),
        )
        val filter = args.getString("titleIds").orEmpty().split(',').mapNotNull { it.toIntOrNull() }
        val selected = titles.filter { filter.isEmpty() || it.id in filter }
        assertTrue("No matching titles", selected.isNotEmpty())
        val failed = mutableListOf<String>()
        for (entry in selected) {
            val season = if (entry.type == "tv") 1 else 0
            val episode = if (entry.id == 224377) 2 else season
            val language = if (entry.id == 224377) "ar" else "en"
            seedHome(entry, season, episode, language)
            ActivityScenario.launch(TvActivity::class.java).use { scenario ->
                val suffix = if (season > 0) " S$season E$episode" else ""
                await(20_000) { findNodeByText("Play$suffix") != null && findNodeByText(entry.title) != null }
                SystemClock.sleep(450)
                for (pass in 1..2) {
                    val start = SystemClock.elapsedRealtime()
                    remote(KeyEvent.KEYCODE_DPAD_CENTER)
                    var decoded = false
                    var caption = false
                    var captionLanguage: String? = null
                    val deadline = start + 75_000
                    while (!decoded && SystemClock.elapsedRealtime() < deadline) {
                        scenario.onActivity {
                            val player = findPlayer(it.window.decorView)?.player
                            decoded = player?.isPlaying == true && player.videoSize.width > 0 && player.currentPosition > 250
                        }
                        if (!decoded && findNodeByText("Retry") != null) break
                        if (!decoded) SystemClock.sleep(150)
                    }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    if (decoded) {
                        val until = SystemClock.elapsedRealtime() + 8_000
                        while (!caption && SystemClock.elapsedRealtime() < until) {
                            scenario.onActivity { activity ->
                                val player = findPlayer(activity.window.decorView)?.player
                                captionLanguage = activity.currentCaptionLanguage()
                                caption = activity.externalCaptionText().isNotEmpty() ||
                                    player?.currentCues?.cues?.isNotEmpty() == true
                            }
                            if (!caption) SystemClock.sleep(200)
                        }
                    }
                    android.util.Log.i("TvLiveCheck", "${entry.title} S$season E$episode pass=$pass decoded=$decoded elapsedMs=$elapsed language=$captionLanguage cue=$caption")
                    if (!decoded) failed += "${entry.title} pass $pass"
                    remote(KeyEvent.KEYCODE_BACK)
                    if (!decoded) break
                    await(12_000) { findNodeByText("Resume$suffix") != null || findNodeByText("Play$suffix") != null }
                }
            }
        }
        assertTrue("No decoded frame for $failed", failed.isEmpty())
    }

    @Test fun realLifeUxAndPlayerAudit() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("realLifeAudit") == "true")
        val ctx = instrumentation.targetContext
        val shotDir = java.io.File(ctx.filesDir, "tv_audit").apply {
            deleteRecursively()
            mkdirs()
        }
        fun saveShot(name: String) {
            val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
            try {
                java.io.File(shotDir, "$name.png").outputStream().use { out ->
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                }
                android.util.Log.i("TvAuditShot", "saved $name.png")
            } finally {
                bitmap.recycle()
            }
        }
        fun findNodeContaining(text: String): AccessibilityNodeInfo? {
            val automation = instrumentation.uiAutomation
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                val t = node.text?.toString()
                val d = node.contentDescription?.toString()
                if ((t != null && t.contains(text, ignoreCase = true)) || (d != null && d.contains(text, ignoreCase = true))) {
                    return node
                }
                for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
                return null
            }
            return walk(automation.rootInActiveWindow)
        }
        fun clickNode(text: String, exact: Boolean = true): Boolean {
            val target = (if (exact) findNodeByText(text) else findNodeContaining(text)) ?: return false
            var cur: AccessibilityNodeInfo? = target
            while (cur != null) {
                if (cur.isClickable) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                cur = cur.parent
            }
            return false
        }
        fun assertNoProviderLeak() {
            for (label in listOf("CineJoy", "Flixer", "Atlantic", "Movy", "ArrowTV", "Moviepire", "Filmo", "AniWorld", "Miruro", "HiMovies", "CineGo")) {
                assertNull("Provider name leaked during loading: $label", findNodeByText(label))
            }
        }

        // 1. Visual verification of updated Home top frame & 4-col Language Picker
        ctx.getSharedPreferences("tv-link", 0).edit().clear().putBoolean("guestMode", true).commit()
        ctx.filesDir.resolve("tv-library.json").delete()
        ActivityScenario.launch(TvActivity::class.java).use {
            await(25_000) { findNodeByText("Trending this week") != null }
            SystemClock.sleep(800)
            saveShot("02_home_top")
            assertTrue("Click Settings tab", clickNode("Settings"))
            await(8_000) { findNodeByText("App Update") != null }
            for (i in 0 until 7) {
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                SystemClock.sleep(120)
            }
            assertTrue("Open Language picker", clickNode("Language"))
            await(8_000) { findNodeByText("Arabic") != null && findNodeByText("Korean") != null }
            SystemClock.sleep(300)
            saveShot("11_settings_language_picker")
            remote(KeyEvent.KEYCODE_BACK)
        }

        // 2. Diverse non-generic live title matrix: Foreign movie, Anime TV, Indian movie
        val matrix = listOf(
            TvLibraryEntry(670, "movie", "Oldboy", year = "2003", originalLanguage = "ko"),
            TvLibraryEntry(88803, "tv", "Vinland Saga", year = "2019", originalLanguage = "ja", genres = listOf("Animation", "Action & Adventure")),
            TvLibraryEntry(579974, "movie", "RRR", year = "2022", originalLanguage = "te"),
        )
        for (entry in matrix) {
            seedHome(entry)
            ActivityScenario.launch(TvActivity::class.java).use { scenario ->
                await(15_000) { findNodeByText("Play") != null && findNodeByText(entry.title) != null }
                SystemClock.sleep(400)
                val start = SystemClock.elapsedRealtime()
                remote(KeyEvent.KEYCODE_DPAD_CENTER)
                var decoded = false
                await(75_000) {
                    assertNoProviderLeak()
                    scenario.onActivity {
                        val p = findPlayer(it.window.decorView)?.player
                        decoded = p?.isPlaying == true && p.videoSize.width > 0 && p.currentPosition > 250
                    }
                    decoded || findNodeByText("Retry") != null
                }
                android.util.Log.i("TvAuditTitle", "${entry.title} decoded=$decoded elapsedMs=${SystemClock.elapsedRealtime() - start}")
                remote(KeyEvent.KEYCODE_BACK)
            }
        }

        // 3. Full real-life Dark (German audio, multi-season) UX & every Player button tree
        ctx.getSharedPreferences("tv-link", 0).edit().clear().putBoolean("guestMode", true).commit()
        ctx.filesDir.resolve("tv-library.json").delete()
        ActivityScenario.launch(TvActivity::class.java).use { scenario ->
            await(25_000) { findNodeByText("Search") != null }
            assertTrue("Open Search", clickNode("Search"))
            await(8_000) { findNodeByText("Space") != null }
            listOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_K).forEach {
                instrumentation.sendKeyDownUpSync(it)
                SystemClock.sleep(80)
            }
            await(12_000) { findNodeByText("Dark") != null }
            assertTrue("Open Dark detail", clickNode("Dark"))
            await(12_000) { findNodeContaining("Season 1") != null && findNodeContaining("Play S1") != null }
            SystemClock.sleep(900)
            saveShot("05_detail_dark")

            // Cast -> Person credits -> Back
            if (findNodeByText("Louis Hofmann") != null) {
                if (clickNode("Louis Hofmann")) {
                    await(10_000) { findNodeByText("Back") != null }
                    SystemClock.sleep(800)
                    saveShot("06_person_credits")
                    remote(KeyEvent.KEYCODE_BACK)
                    await(8_000) { findNodeContaining("Play S1") != null }
                }
            }

            // Play Dark S1 E1 -> loading slate (zero provider names!) -> playing frame
            val playStart = SystemClock.elapsedRealtime()
            assertTrue("Click Play S1 E1", clickNode("Play S1", exact = false))
            SystemClock.sleep(700)
            assertNoProviderLeak()
            saveShot("12_loading_slate")

            var darkDecoded = false
            await(75_000) {
                assertNoProviderLeak()
                scenario.onActivity {
                    val p = findPlayer(it.window.decorView)?.player
                    darkDecoded = p?.isPlaying == true && p.videoSize.width > 0 && p.currentPosition > 250
                }
                darkDecoded || findNodeByText("Retry") != null
            }
            android.util.Log.i("TvAuditTitle", "Dark S1E1 decoded=$darkDecoded elapsedMs=${SystemClock.elapsedRealtime() - playStart}")
            assertTrue("Dark S1E1 must decode live video", darkDecoded)
            SystemClock.sleep(600)
            saveShot("13_playing_dark")

            // Hidden trickplay mini seekbar
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            SystemClock.sleep(350)
            saveShot("14_trickplay")
            SystemClock.sleep(1_400)

            // Controls HUD
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            await(8_000) { findNodeByText("Subtitles") != null && findNodeByText("Playback") != null }
            SystemClock.sleep(250)
            saveShot("13b_player_hud")

            // Subtitles drawer + Language Picker -> Arabic
            assertTrue("Open Subtitles drawer", clickNode("Subtitles"))
            await(8_000) { findNodeByText("Language") != null }
            SystemClock.sleep(400)
            saveShot("15_subtitles_drawer")
            assertTrue("Open Language picker in player", clickNode("Language"))
            await(8_000) { findNodeByText("Arabic") != null }
            SystemClock.sleep(250)
            saveShot("15b_player_lang_picker")
            assertTrue("Select Arabic", clickNode("Arabic"))
            SystemClock.sleep(2_800)
            saveShot("15c_arabic_selected")
            await(20_000) {
                var ready = false
                scenario.onActivity { ready = it.currentCaptionLanguage() == "ar" }
                ready
            }
            saveShot("15d_arabic_rtl_caption")

            // Playback drawer + Picture/Boost/Switch Source
            fun ensureHudOpen() {
                if (findNodeByText("Playback") != null) return
                var tries = 0
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                while (findNodeByText("Playback") == null && SystemClock.elapsedRealtime() < deadline) {
                    if (findNodeByText("Close") != null) {
                        remote(KeyEvent.KEYCODE_BACK)
                    } else if (tries % 2 == 0) {
                        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MENU)
                    } else {
                        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                    tries++
                    SystemClock.sleep(500)
                }
                if (findNodeByText("Playback") == null) {
                    val labels = mutableListOf<String>()
                    fun dump(n: AccessibilityNodeInfo?) {
                        if (n == null || labels.size >= 25) return
                        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { labels += it }
                        n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { labels += "cd:$it" }
                        for (i in 0 until n.childCount) dump(n.getChild(i))
                    }
                    dump(instrumentation.uiAutomation.rootInActiveWindow)
                    android.util.Log.w("TvAuditHud", "Playback node missing after $tries tries; labels=$labels")
                }
            }
            ensureHudOpen()
            assertTrue("Open Playback drawer", clickNode("Playback"))
            await(8_000) { findNodeByText("Switch Source") != null && findNodeContaining("Quality") != null }
            SystemClock.sleep(300)
            saveShot("16_playback_drawer")
            clickNode("Picture")
            clickNode("Audio Boost")
            remote(KeyEvent.KEYCODE_BACK)
            SystemClock.sleep(300)

            // Episodes drawer S1 -> S2
            ensureHudOpen()
            if (clickNode("Episodes")) {
                await(8_000) { findNodeByText("S1") != null }
                SystemClock.sleep(300)
                saveShot("17_episodes_drawer_s1")
                if (clickNode("S2")) {
                    SystemClock.sleep(1_500)
                    saveShot("17_episodes_drawer_s2")
                }
                remote(KeyEvent.KEYCODE_BACK)
            }

            // Switch Source verification (non-crashing recovery)
            ensureHudOpen()
            if (clickNode("Playback")) {
                await(6_000) { findNodeByText("Switch Source") != null }
                clickNode("Switch Source")
                SystemClock.sleep(1_500)
                await(75_000) {
                    var ready = false
                    scenario.onActivity {
                        val p = findPlayer(it.window.decorView)?.player
                        ready = p?.isPlaying == true && p.videoSize.width > 0
                    }
                    ready || findNodeByText("Retry") != null
                }
            }

            // Exit player -> My Space -> Item Actions overlay
            repeat(3) {
                if (findNodeByText("My Space") == null) remote(KeyEvent.KEYCODE_BACK)
            }
            if (findNodeByText("My Space") != null) {
                clickNode("My Space")
                await(8_000) { findNodeByText("Recently Played") != null }
                SystemClock.sleep(600)
                if (findNodeByText("Dark") != null) {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                    SystemClock.sleep(200)
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_MENU)
                    SystemClock.sleep(400)
                    saveShot("09_myspace_actions")
                } else {
                    saveShot("09_myspace_actions")
                }
            }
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

    private fun findNodeByText(text: String): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            automation.clearCache()
        }
        fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.text?.toString() == text || node.contentDescription?.toString() == text) return node
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        return walk(automation.rootInActiveWindow)
    }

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
