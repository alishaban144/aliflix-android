package com.aliflix.app.player

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.FakeRenderer
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.zip.ZipInputStream

/** JVM Media3 integration: real HLS loading, MP4 extraction and track selection;
 * sample-consuming fake renderers, no Android device/emulator or hardware decoding. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class CineJoyPlaybackIntegrationTest {
    private class Fixture(adaptiveVideo: Boolean = false) : AutoCloseable {
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var failTrack = if (adaptiveVideo) "high/" else ""
        @Volatile var failuresRemaining = if (adaptiveVideo) 100 else 0
        val saved = mutableListOf<String?>()
        val audio = FakeRenderer(C.TRACK_TYPE_AUDIO)
        val video = FakeRenderer(C.TRACK_TYPE_VIDEO)
        private val files = buildMap<String, ByteArray> {
            ZipInputStream(checkNotNull(javaClass.getResourceAsStream("/cinejoy/playback-fixture.zip"))).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
        }
        private val master = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
            for (i in 1..4) append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Track $i\",DEFAULT=${if (i == 1) "YES" else "NO"},AUTOSELECT=YES,URI=\"track$i/audio.m3u8\"\n")
            append("#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=160x90,CODECS=\"avc1.42c00b,mp4a.40.2\",AUDIO=\"audio\"\n${if (adaptiveVideo) "high/" else ""}video.m3u8\n")
            if (adaptiveVideo) append("#EXT-X-STREAM-INF:BANDWIDTH=100000,RESOLUTION=80x45,CODECS=\"avc1.42c00b,mp4a.40.2\",AUDIO=\"audio\"\nlow/video.m3u8\n")
        }.toByteArray()
        private val request = NativePlaybackRequest("https://fixture.test/master.m3u8", "application/x-mpegURL",
            CineJoyNativeCatalog.REFERER, "test", "", "Fixture", 0, true, preferredVideoWidth = 160, preferredVideoHeight = 90)
        private val sourceFactory = DataSource.Factory {
            CineJoyManifestDataSource(object : DataSource {
                private var delegate: ByteArrayDataSource? = null
                override fun open(spec: DataSpec): Long {
                    val path = spec.uri.path.orEmpty().removePrefix("/")
                    synchronized(requests) { requests.add(path) }
                    if (failTrack.isNotEmpty() && path.startsWith(failTrack) && path.endsWith(".m4s") && failuresRemaining > 0) {
                        failuresRemaining--
                        throw HttpDataSource.InvalidResponseCodeException(502, "Bad Gateway", null, emptyMap(), spec, byteArrayOf())
                    }
                    val bytes = if (path == "master.m3u8") master else checkNotNull(files[path.substringAfterLast('/')]) { path }
                    return ByteArrayDataSource(bytes).also { delegate = it }.open(spec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(delegate).read(buffer, offset, length)
                override fun getUri(): Uri? = delegate?.uri
                override fun close() { delegate?.close(); delegate = null }
                override fun addTransferListener(listener: TransferListener) {}
            }, request.url, request.preferredVideoWidth, request.preferredVideoHeight, adaptiveVideo = adaptiveVideo)
        }
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication(),
            androidx.media3.exoplayer.RenderersFactory { _, _, _, _, _ -> arrayOf(video, audio) })
            .setClock(FakeClock(true))
            .setMediaSourceFactory(HlsMediaSource.Factory(sourceFactory).setLoadErrorHandlingPolicy(CineJoyLoadErrorPolicy()))
            .build()
        val recovery = CineJoyPlayerRecovery(player, Handler(Looper.getMainLooper())) { _, label -> saved.add(label) }
        init {
            recovery.reset(true)
            player.addListener(recovery)
            player.setMediaItem(MediaItem.fromUri(request.url))
            player.prepare()
            if (adaptiveVideo) run(player).ignoringNonFatalErrors().untilState(Player.STATE_READY)
            else run(player).untilState(Player.STATE_READY)
            recovery.tick()
            recovery.tick()
        }
        fun select(label: String) {
            val group = player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.getTrackFormat(0).label == label }
            assertTrue(recovery.select(group.mediaTrackGroup, 0))
        }
        fun settle() {
            run(player).ignoringNonFatalErrors().untilPendingCommandsAreFullyHandled()
            run(player).ignoringNonFatalErrors().untilState(Player.STATE_READY)
            recovery.tick(); recovery.tick()
        }
        fun selected(): String? = player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }.getTrackFormat(0).label
        override fun close() { recovery.reset(false); player.release() }
    }

    @Test fun allFourAudioTracksRemainSelectableAcrossForwardAndBackwardSeeks() = Fixture().use { f ->
        for ((index, position) in listOf(8_000L, 16_000L, 4_000L, 12_000L).withIndex()) {
            val label = "Track ${index + 1}"
            f.select(label)
            f.player.seekTo(position)
            f.settle()
            assertEquals(label, f.selected())
            assertEquals(position, f.player.currentPosition)
            assertNull(f.player.playerError)
        }
        assertEquals("Track 4", f.saved.last())
        assertEquals("https://fixture.test/master.m3u8", f.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun generalAudioSelectionMapsControllerGroupsAndOnlyPersistsTheLatestChoice() = Fixture().use { f ->
        val saved = mutableListOf<String?>()
        val selection = NativeAudioSelection(f.player, { override ->
            f.player.trackSelectionParameters = f.player.trackSelectionParameters.buildUpon().setOverrideForType(override).build()
        }, { 1L to f.audio.sampleBufferReadCount.toLong() }, { null }) { _, label -> saved.add(label) }
        for (label in listOf("Track 2", "Track 3", "Track 4")) {
            val actual = f.player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.getTrackFormat(0).label == label }
            val transported = androidx.media3.common.TrackGroup("controller",
                actual.getTrackFormat(0).buildUpon().setPrimaryTrackGroupId("transport").build())
            assertTrue(selection.select(transported, 0))
            assertNotNull(selection.state.value.pending)
        }
        f.settle(); selection.tick()
        assertEquals("Track 4", f.selected())
        assertEquals(listOf("Track 4"), saved)
        assertTrue(selection.state.value.selected!!.contains("Track 4"))
        assertNull(selection.state.value.pending)
    }

    @Test fun selectionCheckboxWaitsForTheNewDecoderRatherThanOldBufferedPcm() = Fixture().use { f ->
        val original = f.player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }.getTrackFormat(0)
        val next = f.player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.getTrackFormat(0).label == "Track 3" }
        var decoder = original; var decoded = 1L
        val saved = mutableListOf<String?>()
        val selection = NativeAudioSelection(f.player, { override ->
            f.player.trackSelectionParameters = f.player.trackSelectionParameters.buildUpon().setOverrideForType(override).build()
        }, { 1L to decoded }, { decoder }, elapsedRealtime = { 0L }) { _, label -> saved.add(label) }
        f.player.play()
        assertTrue(selection.select(next.mediaTrackGroup, 0))
        f.settle(); decoded++
        selection.tick()
        assertTrue(saved.isEmpty()); assertNotNull(selection.state.value.pending)
        decoder = next.getTrackFormat(0); decoded++
        selection.tick()
        assertEquals(listOf("Track 3"), saved)
        assertNull(selection.state.value.pending)
    }

    @Test fun failedGeneralAudioSelectionRestoresTheLastConfirmedRendition() = Fixture().use { f ->
        val saved = mutableListOf<String?>()
        val selection = NativeAudioSelection(f.player, { override ->
            f.player.trackSelectionParameters = f.player.trackSelectionParameters.buildUpon().setOverrideForType(override).build()
        }, { 1L to 0L }, { null }) { _, label -> saved.add(label) }
        f.player.play()
        val next = f.player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.getTrackFormat(0).label == "Track 2" }
        selection.select(next.mediaTrackGroup, 0); f.settle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(13))
        selection.tick(); f.settle()
        assertEquals("Track 1", f.selected())
        assertTrue(saved.isEmpty()); assertNotNull(selection.state.value.failed)
        assertNull(selection.state.value.pending)
    }

    @Test fun transient502DuringAudioSwitchRetriesWithinTheSelectedStream() = Fixture().use { f ->
        f.failTrack = "track2/"; f.failuresRemaining = 2
        f.select("Track 2")
        f.player.seekTo(10_000)
        f.settle()
        assertEquals(0, f.failuresRemaining)
        assertEquals("Track 2", f.selected())
        assertEquals("Track 2", f.saved.last())
        assertEquals("https://fixture.test/master.m3u8", f.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun failedVideoQualityFallsBackWithinMasterAndRetainsRequestedAudio() = Fixture(adaptiveVideo = true).use { f ->
        assertTrue(f.requests.any { it.startsWith("high/") && it.endsWith(".m4s") })
        assertTrue(f.requests.any { it.startsWith("low/") && it.endsWith(".m4s") })
        f.select("Track 4")
        f.player.seekTo(8_000)
        f.settle()
        val beforeAudio = f.audio.sampleBufferReadCount
        val beforeVideo = f.video.sampleBufferReadCount
        androidx.media3.test.utils.robolectric.TestPlayerRunHelper.play(f.player).ignoringNonFatalErrors().untilPositionAtLeast(11_000)
        assertTrue(f.audio.sampleBufferReadCount > beforeAudio)
        assertTrue(f.video.sampleBufferReadCount > beforeVideo)
        assertEquals("Track 4", f.selected())
        assertNull(f.player.playerError)
        assertEquals("https://fixture.test/master.m3u8", f.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun controllerTrackIdsAreTranslatedBackToThePlayersRealAudioGroup() = Fixture().use { f ->
        val actual = f.player.currentTracks.groups.first { it.type == C.TRACK_TYPE_AUDIO && it.getTrackFormat(0).label == "Track 4" }
        val transported = androidx.media3.common.TrackGroup.fromBundle(
            androidx.media3.common.TrackGroup("session:1234",
                actual.getTrackFormat(0).buildUpon().setPrimaryTrackGroupId("session:5678").build()).toBundle())
        val choice = checkNotNull(nativeAudioChoice(f.player.currentTracks, transported, 0))
        assertEquals(actual.mediaTrackGroup, choice.mediaTrackGroup)
        assertTrue(f.recovery.select(choice.mediaTrackGroup, choice.trackIndices.first()))
        f.settle()
        assertEquals("Track 4", f.selected())
    }

    @Test fun rapidAudioChangesAndSeeksDoNotCommitAnIntermediateChoice() = Fixture().use { f ->
        f.select("Track 2")
        f.select("Track 4")
        f.player.seekTo(18_000)
        f.player.seekTo(2_000)
        f.settle()
        assertEquals("Track 4", f.selected())
        assertEquals(2_000L, f.player.currentPosition)
        assertEquals(listOf("Track 4"), f.saved)
        assertEquals("https://fixture.test/master.m3u8", f.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun failedAudioRollsBackWithoutPoisoningPreferenceAndCanBeSelectedAgain() = Fixture().use { f ->
        f.failTrack = "track3/"; f.failuresRemaining = 100
        f.select("Track 3")
        f.player.seekTo(8_000)
        run(f.player).ignoringNonFatalErrors().untilPlayerError()
        f.recovery.tick()
        run(f.player).ignoringNonFatalErrors().untilPendingCommandsAreFullyHandled()
        run(f.player).ignoringNonFatalErrors().untilPlayerError()
        f.recovery.tick()
        f.settle()
        assertEquals("Track 1", f.selected())
        assertFalse(f.saved.contains("Track 3"))
        assertEquals(8_000L, f.player.currentPosition)
        f.failuresRemaining = 0
        f.select("Track 3")
        f.settle()
        assertEquals("Track 3", f.selected())
        assertEquals("Track 3", f.saved.last())
    }

    @Test fun queuedRecoveryCannotUndoANewerAudioChoiceOrSeek() = Fixture().use { f ->
        f.select("Track 2")
        f.settle()
        f.recovery.recover()
        f.select("Track 4")
        f.player.seekTo(12_000)
        f.settle()
        assertEquals("Track 4", f.selected())
        assertEquals(12_000L, f.player.currentPosition)
        assertEquals("https://fixture.test/master.m3u8", f.player.currentMediaItem?.localConfiguration?.uri.toString())
    }

    @Test fun seekingOutOfAFailedFragmentRestartsIdlePlayerWithTheSameAudio() = Fixture().use { f ->
        f.select("Track 2")
        f.settle()
        f.failTrack = "track2/"; f.failuresRemaining = 100
        // A source reset ensures the fixture is loaded again instead of using buffered media.
        f.player.stop(); f.player.seekTo(18_000); f.player.prepare()
        run(f.player).ignoringNonFatalErrors().untilPlayerError()
        f.recovery.tick()
        run(f.player).ignoringNonFatalErrors().untilPendingCommandsAreFullyHandled()
        run(f.player).ignoringNonFatalErrors().untilPlayerError()
        f.recovery.tick()
        assertNotNull(f.recovery.message)
        f.failuresRemaining = 0
        f.player.seekTo(4_000)
        f.settle()
        assertEquals("Track 2", f.selected())
        assertEquals(4_000L, f.player.currentPosition)
        assertNull(f.player.playerError)
        assertNull(f.recovery.message)
    }

    @Test fun selectedTracksSupplyActualAudioAndVideoSamplesAfterSeeking() = Fixture().use { f ->
        for ((index, position) in listOf(4_000L, 12_000L, 2_000L, 8_000L).withIndex()) {
            val label = "Track ${index + 1}"
            f.select(label)
            f.player.seekTo(position)
            f.settle()
            val beforeAudio = f.audio.sampleBufferReadCount
            val beforeVideo = f.video.sampleBufferReadCount
            androidx.media3.test.utils.robolectric.TestPlayerRunHelper.play(f.player)
                .untilPositionAtLeast(position + 1_000)
            f.player.pause()
            assertTrue(f.audio.sampleBufferReadCount > beforeAudio)
            assertTrue(f.video.sampleBufferReadCount > beforeVideo)
            assertEquals(label, f.selected())
        }
    }

    @Test fun playAfterExhaustedRetriesRestartsTheSameItemAndAudio() = Fixture().use { f ->
        f.select("Track 4")
        f.settle()
        f.failTrack = "track4/"; f.failuresRemaining = 100
        f.player.stop(); f.player.seekTo(12_000); f.player.prepare()
        run(f.player).ignoringNonFatalErrors().untilPlayerError()
        f.recovery.tick()
        run(f.player).ignoringNonFatalErrors().untilPendingCommandsAreFullyHandled()
        run(f.player).ignoringNonFatalErrors().untilPlayerError()
        f.recovery.tick()
        assertNotNull(f.recovery.message)
        f.failuresRemaining = 0
        f.player.play()
        f.settle()
        assertEquals("Track 4", f.selected())
        assertTrue(f.player.playWhenReady)
        assertNull(f.player.playerError)
        assertNull(f.recovery.message)
    }

    @Test fun stalledBufferingRecoversAtTwentyFiveSecondsInsteadOfSixty() = Fixture().use { f ->
        var fakeNow = 10_000L
        var simulatedState = Player.STATE_READY
        var stopCount = 0
        var prepareCount = 0
        val spyPlayer = object : androidx.media3.common.ForwardingPlayer(f.player) {
            override fun getPlaybackState(): Int = simulatedState
            override fun getPlayWhenReady(): Boolean = true
            override fun getPlayerError(): androidx.media3.common.PlaybackException? = null
            override fun stop() { stopCount++ }
            override fun prepare() { prepareCount++ }
            override fun setPlayWhenReady(playWhenReady: Boolean) {}
        }
        val handler = Handler(Looper.getMainLooper())
        val recovery = CineJoyPlayerRecovery(spyPlayer, handler, saveAudio = { _, _ -> }, elapsedRealtime = { fakeNow })
        recovery.reset(true)
        // Confirm initial READY establishes hasPlayed = true.
        recovery.tick()
        assertTrue(recovery.hasPlayed)

        // Enter prolonged buffering stall.
        simulatedState = Player.STATE_BUFFERING
        recovery.tick() // starts bufferingSince = 10_000

        // Just before 25s: must not recover yet.
        fakeNow = 34_999L
        recovery.tick()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, stopCount)
        assertEquals(0, prepareCount)

        // At 25s (not 60s): triggers in-place stop + prepare recovery immediately.
        fakeNow = 35_000L
        recovery.tick()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, stopCount)
        assertEquals(1, prepareCount)
    }
}
