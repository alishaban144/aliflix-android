@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aliflix.app.downloads

import android.net.Uri
import androidx.media3.common.StreamKey
import androidx.media3.exoplayer.offline.DownloadRequest
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import com.aliflix.app.player.NativePlaybackRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class DownloadRefreshTest {
    private val source = PlaybackSource(PlaybackProviderId.MOVIEPIRE, "https://selected.example")
    private val sel = PlaybackSelection(Media(14784, MediaType.MOVIE, "The Fall", year = "2006"), source = source)
    private fun req(url: String) = NativePlaybackRequest(
        url = url,
        mimeType = "application/x-mpegURL",
        referer = "https://selected.example",
        userAgent = "test",
        cookie = "",
        title = "The Fall",
        positionMs = 0,
        playing = false,
        subtitlesVtt = "",
    )

    @Test
    fun refreshPreservesQualityAudioAndSubtitlesOnPreferredAndFallback() = runBlocking {
        val q720 = DownloadQuality("720p", 720, 500, true, listOf(StreamKey(0, 1)), "a")
        val q1080 = DownloadQuality("1080p", 1080, 1000, true, listOf(StreamKey(0, 0)), "a")
        val enTrack = DownloadAudioTrack("English", "en", "a", 0)
        val deTrack = DownloadAudioTrack("German", "de", "a", 2)
        val vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nPreserved subtitle\n"

        // Case 1: preferred provider succeeds -> preserves 1080p, German audio index 2, and existing subtitles.
        var pickedQuality: DownloadQuality? = null
        var pickedAudio: Int? = null
        var pickedVtt: String? = null
        refreshExpiredDownloadRequestInternal(
            qualityLabel = "1080p HD",
            language = "en",
            autoSubtitles = true,
            preferredAudioLanguage = "de",
            existingSubtitlesVtt = vtt,
            resolvePreferred = {
                PreparedDownload(sel, req("https://cdn.example/fresh-pref.m3u8"), listOf(q720, q1080), false, "Mist", audioTracks = listOf(enTrack, deTrack))
            },
            discoverFallback = { error("Must not call fallback when preferred succeeds") },
            buildRequest = { prepared, quality, _, autoSub, audioIndex ->
                pickedQuality = quality
                pickedAudio = audioIndex
                pickedVtt = prepared.playback.subtitlesVtt
                assertTrue(autoSub)
                DownloadRequest.Builder("test", Uri.parse(prepared.playback.url)).build()
            },
        )
        assertEquals(1080, pickedQuality?.height)
        assertEquals(2, pickedAudio)
        assertEquals(vtt, pickedVtt)

        // Case 2: preferred provider fails -> fallback supplies fresh stream while keeping saved subtitles & closest quality.
        var fallbackUsed = false
        pickedQuality = null
        pickedVtt = null
        refreshExpiredDownloadRequestInternal(
            qualityLabel = "720p · VOE",
            language = "ar",
            autoSubtitles = false,
            preferredAudioLanguage = "en",
            existingSubtitlesVtt = vtt,
            resolvePreferred = { error("403 expired") },
            discoverFallback = {
                fallbackUsed = true
                PreparedDownload(sel, req("https://cdn.example/fresh-fallback.m3u8"), listOf(q720, q1080), false, "Fallback", audioTracks = listOf(enTrack))
            },
            buildRequest = { prepared, quality, lang, autoSub, audioIndex ->
                pickedQuality = quality
                pickedAudio = audioIndex
                pickedVtt = prepared.playback.subtitlesVtt
                assertEquals("ar", lang)
                assertFalse(autoSub)
                DownloadRequest.Builder("test2", Uri.parse(prepared.playback.url)).build()
            },
        )
        assertTrue(fallbackUsed)
        assertEquals(720, pickedQuality?.height)
        assertEquals(0, pickedAudio)
        assertEquals(vtt, pickedVtt)
    }
}
