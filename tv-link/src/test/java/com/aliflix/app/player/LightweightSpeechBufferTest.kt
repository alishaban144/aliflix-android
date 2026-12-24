@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aliflix.app.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class LightweightSpeechBufferTest {
    @Test
    fun mediaPtsSubtractionProducesTrueMediaTimesForWavAndWindows() {
        val sampleRate = 16_000
        val buffer = LightweightSpeechBuffer()
        val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(sampleRate)
            .setChannelCount(1)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
        buffer.configure(format)

        val hlsOffsetUs = 1_000_000_000_000L // typical Media3 HLS renderer offset
        val trueMediaStartSec = 125.0
        val rendererPtsUs = hlsOffsetUs + (trueMediaStartSec * 1_000_000.0).toLong()
        val mediaPtsUs = (rendererPtsUs - hlsOffsetUs).coerceAtLeast(0L)

        // Feed 5 seconds of 440 Hz tone (250 frames @ 20 ms)
        val totalSamples = sampleRate * 5
        val pcm = ByteBuffer.allocate(totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val s = (sin(2.0 * PI * 440.0 * i / sampleRate) * 14_000.0).toInt().toShort()
            pcm.putShort(s)
        }
        pcm.flip()
        buffer.onPcm(pcm, mediaPtsUs)

        val clip = buffer.recentWavClip(14.0)
        assertNotNull("Expected 5s clip to be available", clip)
        assertEquals(trueMediaStartSec, clip!!.first, 0.05)
        assertTrue(clip.second.size > 44 + 10_000)

        val windows = buffer.speechWindows()
        assertTrue("Expected non-empty speech windows", windows.isNotEmpty())
        assertEquals(trueMediaStartSec, windows.first().start, 0.05)
    }

    @Test
    fun discontinuityPreservesPriorEvidenceAndReanchorsOnNextPts() {
        val sampleRate = 16_000
        val buffer = LightweightSpeechBuffer()
        buffer.configure(
            Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setSampleRate(sampleRate)
                .setChannelCount(1)
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .build(),
        )
        fun feedSeconds(startSec: Double, seconds: Int) {
            val samples = sampleRate * seconds
            val pcm = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until samples) {
                pcm.putShort((sin(2.0 * PI * 300.0 * i / sampleRate) * 12_000.0).toInt().toShort())
            }
            pcm.flip()
            buffer.onPcm(pcm, (startSec * 1_000_000.0).toLong())
        }
        feedSeconds(40.0, 4)
        val genBefore = buffer.generation
        buffer.discontinuity(-1L)
        assertTrue(buffer.generation > genBefore)
        feedSeconds(240.0, 4)
        val clip = requireNotNull(buffer.recentWavClip(14.0))
        assertEquals(240.0, clip.first, 0.05)
        val windows = buffer.speechWindows()
        assertTrue("Expected both pre-seek and post-seek evidence windows", windows.size >= 2)
        assertEquals(40.0, windows.first().start, 0.05)
        assertEquals(240.0, windows.last().start, 0.05)
    }
}
