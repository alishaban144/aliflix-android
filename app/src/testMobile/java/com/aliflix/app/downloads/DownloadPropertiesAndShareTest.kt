package com.aliflix.app.downloads

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.test.core.app.ApplicationProvider
import com.aliflix.app.BuildConfig
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.MobilePlaybackProvider
import com.aliflix.app.model.PlaybackSelection
import com.aliflix.app.model.PlaybackSource
import com.aliflix.app.player.NativePlaybackRequest
import com.aliflix.app.update.ApkShareHelper
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DownloadPropertiesAndShareTest {

    @Test
    fun localVideoEntryPreservesDatesAndBitrateAcrossJsonRoundTrip() {
        val entry = LocalVideoEntry(
            id = "vid1",
            uri = "file:///tmp/Movie.2024.1080p.mp4",
            displayName = "Movie.2024.1080p.mp4",
            relativePath = "Download/",
            mimeType = "video/mp4",
            sizeBytes = 1_500_000_000L,
            durationMs = 5_400_000L,
            width = 1920,
            height = 1080,
            dateModifiedSeconds = 1_764_760_000L,
            dateAddedSeconds = 1_764_750_000L,
            bitrateBps = 4_200_000L,
            addedAtMs = 1_764_755_000_000L,
        )
        val restored = LocalVideoEntry.fromJson(entry.toJson())!!
        assertEquals(entry.dateModifiedSeconds, restored.dateModifiedSeconds)
        assertEquals(entry.dateAddedSeconds, restored.dateAddedSeconds)
        assertEquals(entry.bitrateBps, restored.bitrateBps)
        assertEquals(1_764_760_000_000L, restored.bestDateMs)
        assertTrue(formatCompactFileDate(restored.bestDateMs).isNotBlank())
        assertTrue(formatFullFileTimestamp(restored.bestDateMs).contains("·"))
    }

    @Test
    fun propertiesInspectorPopulatesFullFileAndStreamRowsWithoutDescriptiveProse() {
        val entry = LocalVideoEntry(
            id = "local-1",
            uri = "content://media/external/video/media/42",
            displayName = "Dark.S01E03.Past.and.Present.1080p.BluRay.x264.mkv",
            relativePath = "Movies/Dark/",
            mimeType = "video/x-matroska",
            sizeBytes = 2_147_483_648L,
            durationMs = 3_120_000L,
            width = 1920,
            height = 1080,
            dateModifiedSeconds = 1_764_760_000L,
            dateAddedSeconds = 1_764_750_000L,
            bitrateBps = 5_500_000L,
            seasonNumber = 1,
            episodeNumber = 3,
            matchedMedia = Media(id = 70523, type = MediaType.TV, title = "Dark", year = "2017", rating = 8.4),
            matchState = LocalMatchState.MATCHED,
        )
        val subtitle = UploadedSubtitleEntry(
            id = "sub1",
            targetKey = "local:local-1",
            fileName = "Dark.S01E03.ar.srt",
            displayName = "Arabic.srt",
            languageCode = "ar",
            languageName = "Arabic",
            format = "vtt",
            vttFilePath = "/tmp/dark.vtt",
            contentHash = "abc",
            cueCount = 420,
            addedAtMs = 1_764_760_000_000L,
        )

        val model = MediaPropertiesInspector.initialLocalProperties(entry, listOf(subtitle))
        val fileSection = model.sections.first { it.title == "FILE" }
        val videoSection = model.sections.first { it.title == "VIDEO" }
        val subSection = model.sections.first { it.title == "SUBTITLES" }

        assertEquals("Dark.S01E03.Past.and.Present.1080p.BluRay.x264.mkv", fileSection.rows.first { it.label == "Name" }.value)
        assertTrue(fileSection.rows.first { it.label == "Size" }.value.contains("B)"))
        assertTrue(fileSection.rows.any { it.label == "Modified" })
        assertTrue(videoSection.rows.any { it.label == "Resolution" && it.value.contains("1920 × 1080") })
        assertTrue(videoSection.rows.any { it.label == "Bitrate" && it.value.contains("Mbps") })
        assertTrue(subSection.rows.any { it.value.contains("Arabic.srt") })

        model.sections.flatMap { it.rows }.forEach { row ->
            assertFalse("Unexpected sentence prose in property row: ${row.value}", row.value.endsWith("."))
        }
    }

    @Test
    fun offlineFilenameSanitizesAndStagesInstalledApkForSharing() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempApk = File(context.cacheDir, "fake-base.apk").apply {
            writeBytes(ByteArray(2048) { it.toByte() })
        }
        val appInfo = ApplicationInfo(context.applicationInfo).apply {
            sourceDir = tempApk.absolutePath
        }
        val wrapped = object : android.content.ContextWrapper(context) {
            override fun getApplicationInfo(): ApplicationInfo = appInfo
        }

        val staged = ApkShareHelper.prepareInstalledApk(wrapped).getOrThrow()
        assertEquals("Aliflix-${BuildConfig.VERSION_NAME}.apk", staged.name)
        assertEquals(2048L, staged.length())

        var usedAuthority: String? = null
        val chooser = ApkShareHelper.buildShareChooserIntent(wrapped, staged) { ctx, authority, file ->
            usedAuthority = authority
            android.net.Uri.parse("content://$authority/shared/${file.name}")
        }
        assertEquals("${wrapped.packageName}.update-files", usedAuthority)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val inner = androidx.core.content.IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)
        assertNotNull(inner)
        assertEquals("application/vnd.android.package-archive", inner!!.type)
        assertTrue((inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertNotNull(inner.clipData)

        val tvMedia = Media(id = 1396, type = MediaType.TV, title = "Breaking: Bad / Test?", year = "2008")
        val sel = PlaybackSelection(tvMedia, seasonNumber = 2, episodeNumber = 10, source = PlaybackSource(MobilePlaybackProvider.FLIXER))
        val req = NativePlaybackRequest(
            url = "https://example.com/master.m3u8",
            mimeType = "application/x-mpegURL",
            referer = "https://flixer.sh/",
            userAgent = "UA",
            cookie = "",
            title = "Breaking Bad",
            positionMs = 0L,
            playing = true,
            selectionJson = org.json.JSONObject()
                .put("media", tvMedia.toJson())
                .put("season", 2)
                .put("episode", 10)
                .put("provider", "FLIXER")
                .put("baseUrl", "https://flixer.sh/")
                .toString(),
        )
        val dlReq = DownloadRequest.Builder("dl-1", android.net.Uri.parse(req.url)).build()
        val download = Download(dlReq, Download.STATE_COMPLETED, 1_764_760_000_000L, 1_764_765_000_000L, 50_000_000L, Download.STOP_REASON_NONE, Download.FAILURE_REASON_NONE)
        val saved = SavedDownload(download, req, "1080p", 50_000_000L)
        assertEquals("Breaking Bad Test - S02E10.mp4", DownloadShareHelper.sanitizedOfflineFileName(saved))

        val removing = SavedDownload(
            Download(dlReq, Download.STATE_REMOVING, 0L, 0L, 0L, Download.STOP_REASON_NONE, Download.FAILURE_REASON_NONE),
            req, "1080p", 0L,
        )
        assertEquals(2, aliflixDownloadCount(listOf(saved, saved, removing)))
    }
}
