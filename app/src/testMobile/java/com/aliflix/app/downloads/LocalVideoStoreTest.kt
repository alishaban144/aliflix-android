package com.aliflix.app.downloads

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.player.NativePlaybackRequest
import com.aliflix.app.player.subtitleVideoFingerprint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalVideoStoreTest {
    private fun tempDir(): File = File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "local-video-store-test-${UUID.randomUUID()}",
    ).apply { mkdirs() }

    @Test
    fun deduplicatesMediaStoreAndSafByFileIdentityAndPreservesProgress() = runTest {
        val dir = tempDir()
        val scanned = mutableListOf(
            ScannedMediaStoreVideo(
                uri = "content://media/external/video/media/10",
                displayName = "Inception.2010.1080p.mkv",
                relativePath = "Download/",
                mimeType = "video/x-matroska",
                sizeBytes = 2_000_000_000L,
                durationMs = 0L, // MediaStore MKV zero-duration quirk must NOT be dropped.
                width = 0,
                height = 0,
                dateModifiedSeconds = 1_700_000_000L,
            ),
        )
        val store = LocalVideoStore(
            appContext = null,
            storageDirectory = dir,
            scanner = { scanned },
            matcher = null,
            uriAvailabilityChecker = { true },
            permissionProvider = { LocalMediaPermissionState.GRANTED },
            autoEnrich = false,
        )

        val expectedId = computeLocalMediaId("Inception.2010.1080p.mkv", 2_000_000_000L, "content://saf/1")
        // Seed SAF entry with same file identity and saved progress.
        store.importEntryForTesting(
            LocalVideoEntry(
                id = expectedId,
                uri = "content://com.android.providers.downloads.documents/document/msf:10",
                displayName = "Inception.2010.1080p.mkv",
                sizeBytes = 2_000_000_000L,
                source = LocalMediaSource.SAF_IMPORTED,
                cleanTitle = "Inception",
                mediaType = MediaType.MOVIE,
                year = "2010",
                progress = LocalVideoProgress(1_200_000L, 8_880_000L, 1_700_000_500_000L, false),
            ),
        )

        store.refresh()

        // Deduplicated to a single entry, keeping the saved resume progress.
        assertEquals(1, store.entries.value.size)
        val single = store.entries.value.single()
        assertEquals(expectedId, single.id)
        assertEquals("content://media/external/video/media/10", single.uri)
        assertEquals(1_200_000L, single.progress?.positionMs)

        // Update progress, reload a fresh store from disk, and verify persistence.
        store.saveProgress(expectedId, 2_400_000L, 8_880_000L, nowMs = 1_700_001_000_000L)
        store.refresh()

        val reloaded = LocalVideoStore(
            appContext = null,
            storageDirectory = dir,
            scanner = { scanned },
            matcher = null,
            uriAvailabilityChecker = { true },
            permissionProvider = { LocalMediaPermissionState.GRANTED },
            autoEnrich = false,
        )
        assertEquals(2_400_000L, reloaded.findById(expectedId)?.progress?.positionMs)
    }

    @Test
    fun groupsMultiEpisodeLocalSeriesTracksNextResumeEpisodeAndHidesRemovedMediaStoreItems() = runTest {
        val dir = tempDir()
        val scanned = listOf(
            ScannedMediaStoreVideo(
                uri = "content://media/external/video/media/1",
                displayName = "Breaking.Bad.S01E01.Pilot.1080p.mkv",
                relativePath = "Movies/Breaking Bad/",
                mimeType = "video/x-matroska",
                sizeBytes = 1_100_000_000L,
                durationMs = 3_480_000L,
                width = 1920,
                height = 1080,
                dateModifiedSeconds = 100L,
            ),
            ScannedMediaStoreVideo(
                uri = "content://media/external/video/media/2",
                displayName = "Breaking.Bad.S01E02.Cats.in.the.Bag.1080p.mkv",
                relativePath = "Movies/Breaking Bad/",
                mimeType = "video/x-matroska",
                sizeBytes = 1_050_000_000L,
                durationMs = 2_880_000L,
                width = 1920,
                height = 1080,
                dateModifiedSeconds = 200L,
            ),
            ScannedMediaStoreVideo(
                uri = "content://media/external/video/media/3",
                displayName = "Dune.2021.2160p.mkv",
                relativePath = "Download/",
                mimeType = "video/x-matroska",
                sizeBytes = 5_000_000_000L,
                durationMs = 9_300_000L,
                width = 3840,
                height = 2160,
                dateModifiedSeconds = 300L,
            ),
        )
        val store = LocalVideoStore(
            appContext = null,
            storageDirectory = dir,
            scanner = { scanned },
            matcher = null,
            uriAvailabilityChecker = { true },
            permissionProvider = { LocalMediaPermissionState.GRANTED },
            autoEnrich = false,
        )
        store.refresh()

        val ep1 = store.entries.value.first { it.episodeNumber == 1 }
        val ep2 = store.entries.value.first { it.episodeNumber == 2 }
        val dune = store.entries.value.first { it.displayTitle == "Dune" }

        // Completing episode 1 advances series nextResumeEpisode to episode 2.
        store.saveProgress(ep1.id, 3_400_000L, 3_480_000L, ended = true, nowMs = 5_000L)

        val siblings = store.siblingEpisodesFor(ep1.id)
        assertEquals(listOf(1, 2), siblings.map { it.episodeNumber })
        assertEquals(ep2.id, store.findSiblingEpisode(ep1.id, 1, 2)?.id)

        val catalog = LocalVideoStore.groupedCatalog(store.entries.value, LocalMediaFilter.ALL, LocalMediaSort.SIZE)
        assertEquals(2, catalog.size)
        assertTrue(catalog[0] is LocalCatalogDisplayItem.Single)
        assertEquals(dune.id, (catalog[0] as LocalCatalogDisplayItem.Single).entry.id)
        assertTrue(catalog[1] is LocalCatalogDisplayItem.Series)
        val group = (catalog[1] as LocalCatalogDisplayItem.Series).group
        assertEquals(ep2.id, group.nextResumeEpisode.id)

        val moviesOnly = LocalVideoStore.groupedCatalog(store.entries.value, LocalMediaFilter.MOVIES, LocalMediaSort.TITLE)
        assertEquals(1, moviesOnly.size)

        // Removing a MediaStore item hides it across refreshes without deleting any file.
        store.remove(null, dune.id)
        assertNull(store.findById(dune.id))
        store.refresh()
        assertNull(store.entries.value.firstOrNull { it.id == dune.id })
    }

    @Test
    fun computesOpenSubtitlesVideoFingerprintFromLocalFile() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(tempDir(), "Sample.Movie.2024.mkv").apply {
            val payload = ByteArray(160_000) { index -> (index % 251).toByte() }
            writeBytes(payload)
        }
        val request = NativePlaybackRequest(
            url = file.toURI().toString(),
            mimeType = "video/x-matroska",
            referer = "",
            userAgent = "",
            cookie = "",
            title = "Sample Movie",
            positionMs = 0,
            playing = true,
            localMediaId = "local1234567890ab",
            localFileName = "Sample.Movie.2024.mkv",
            localFileSize = file.length(),
        )

        val fingerprint = subtitleVideoFingerprint(context, request)
        assertNotNull(fingerprint)
        assertEquals(160_000L, fingerprint!!.size)
        assertEquals("Sample.Movie.2024.mkv", fingerprint.fileName)
        assertEquals(16, fingerprint.hash.length)
    }

    @Test
    fun deterministicSyntheticMediaIdIsAlwaysNegativeAndMatchedMediaIsPositive() {
        val id = computeLocalMediaId("home_clip.mp4", 123456L, "content://test/1")
        val synthetic = deterministicSyntheticMediaId(id)
        assertTrue(synthetic < 0)
        assertEquals(synthetic, deterministicSyntheticMediaId(id))

        val entry = LocalVideoEntry(
            id = id,
            uri = "content://test/1",
            displayName = "home_clip.mp4",
            cleanTitle = "Home Clip",
            matchedMedia = Media(27205, MediaType.MOVIE, "Inception", year = "2010"),
        )
        assertEquals(27205, entry.resolvedMedia().id)
    }
}
