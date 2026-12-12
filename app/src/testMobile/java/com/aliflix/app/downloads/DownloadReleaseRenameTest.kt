package com.aliflix.app.downloads

import android.net.Uri
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackProviderId
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import com.aliflix.app.player.NativePlaybackRequest
import com.aliflix.app.player.ReleaseConfidence
import com.aliflix.app.player.VideoReleaseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadReleaseRenameTest {

    @Test
    fun offlineFilenameUsesFullReleaseNameAndTagsWhenDetected() {
        val movie = Media(id = 27205, type = MediaType.MOVIE, title = "Inception", year = "2010")
        val sel = PlaybackSelection(movie, source = PlaybackSource(PlaybackProviderId.CINEJOY))
        val info = VideoReleaseParser.parseReleaseString(
            raw = "Inception.2010.2160p.10bit.WEBRip.DDP5.1.Atmos.x265-GalaxyRG",
            fallbackTitle = "Inception",
            fallbackYear = 2010,
            confidence = ReleaseConfidence.EXACT_SOURCE,
        )!!
        val req = NativePlaybackRequest(
            url = "https://example.com/master.m3u8",
            mimeType = "application/x-mpegURL",
            referer = "https://cinejoy.pk/",
            userAgent = "UA",
            cookie = "",
            title = "Inception",
            positionMs = 0L,
            playing = false,
            selectionJson = org.json.JSONObject()
                .put("media", movie.toJson())
                .put("provider", "CINEJOY")
                .put("baseUrl", "https://cinejoy.pk/")
                .toString(),
            releaseInfoJson = info.toJson(),
        )
        val dlReq = DownloadRequest.Builder("dl-rel-1", Uri.parse(req.url)).build()
        val download = Download(dlReq, Download.STATE_COMPLETED, 1_764_760_000_000L, 1_764_765_000_000L, 3_500_000_000L, Download.STOP_REASON_NONE, Download.FAILURE_REASON_NONE)
        val saved = SavedDownload(download, req, "2160p", 3_500_000_000L)

        val fileName = DownloadShareHelper.sanitizedOfflineFileName(saved)
        assertTrue("Expected release tags in $fileName", fileName.contains("2160p"))
        assertTrue("Expected group in $fileName", fileName.contains("GalaxyRG"))
        assertTrue("Expected size tag in $fileName", fileName.contains("3500MB"))
        assertTrue(fileName.endsWith(".mp4"))

        // Without release info, legacy naming stays exact.
        val legacySaved = saved.copy(playback = req.copy(releaseInfoJson = "", detectedReleaseName = ""), releaseInfo = null)
        assertEquals("Inception.mp4", DownloadShareHelper.sanitizedOfflineFileName(legacySaved))
    }
}
