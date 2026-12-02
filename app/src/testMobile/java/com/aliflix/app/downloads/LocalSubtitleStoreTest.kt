package com.aliflix.app.downloads

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aliflix.app.model.Media
import com.aliflix.app.model.MediaType
import com.aliflix.app.model.PlaybackSelection
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.charset.Charset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalSubtitleStoreTest {
    private fun tempDir(): File = File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "local-sub-store-test-${UUID.randomUUID()}",
    ).apply { mkdirs() }

    @Test
    fun importsConvertsPersistsAndReloadsUploadedSubtitlesAcrossKeys() = runTest {
        val dir = tempDir()
        val store = LocalSubtitleStore(dir)
        val selection = PlaybackSelection(Media(27205, MediaType.MOVIE, "Inception"))
        val keys = LocalSubtitleStore.targetKeysFor(selection, localMediaId = "local123")

        val arabicAss = """
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.00,0:00:05.00,Default,,0,0,0,,مرحبا بكم في هذا الفيلم
        """.trimIndent().toByteArray(Charset.forName("windows-1256"))

        val imported = store.importBytes(arabicAss, "Inception.ar.ass", keys).getOrThrow()
        assertEquals("AR", imported.languageCode)
        assertEquals("Arabic", imported.languageName)
        assertEquals(1, imported.cueCount)
        assertTrue(File(imported.vttFilePath).isFile)

        // Reload fresh instance from disk (simulating process death & expired SAF URI).
        val reloaded = LocalSubtitleStore(dir)
        val byLocal = reloaded.subtitlesFor(listOf("local:local123"))
        val byMovie = reloaded.subtitlesFor(selection, localMediaId = null)
        assertEquals(1, byLocal.size)
        assertEquals(1, byMovie.size)

        val track = reloaded.tracksFor(selection, "local123").single()
        assertTrue(track.id.startsWith(LOCAL_UPLOAD_TRACK_PREFIX))
        val cues = reloaded.readCues(track.id)
        assertEquals(1, cues.size)
        assertEquals("مرحبا بكم في هذا الفيلم", cues.single().text)
        assertNotNull(reloaded.findByTrackId(track.id))

        // Removing deletes the internal VTT file and clears both linked keys across reload.
        reloaded.remove(track.id)
        assertFalse(File(imported.vttFilePath).isFile)
        assertTrue(reloaded.subtitlesFor(keys).isEmpty())
        assertTrue(LocalSubtitleStore(dir).subtitlesFor(keys).isEmpty())
    }

    @Test
    fun deduplicatesRepeatedUploadAndRejectsCorruptBinary() = runTest {
        val dir = tempDir()
        val store = LocalSubtitleStore(dir)
        val srt = "1\n00:00:01,000 --> 00:00:03,000\nHello world\n".toByteArray(Charsets.UTF_8)

        val first = store.importBytes(srt, "a.srt", listOf("movie:100")).getOrThrow()
        val second = store.importBytes(srt, "a.srt", listOf("movie:100")).getOrThrow()
        assertEquals(first.id, second.id)
        assertEquals(1, store.subtitlesFor(listOf("movie:100")).size)

        val bad = store.importBytes(byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte(), 0x00, 0x00), "bad.sub", listOf("movie:100"))
        assertTrue(bad.isFailure)
    }
}
