package com.aliflix.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class VideoReleaseMetadataTest {

    @Test
    fun parsesAllUserDigitalReleaseTagExamplesAccurately() {
        val mgb = VideoReleaseParser.parseReleaseString(
            "WEBRip 1080p DTS DD+ 5.1 Atmos x264-MgB",
            fallbackTitle = "Coraline",
        )!!
        assertEquals("1080p", mgb.resolution)
        assertEquals("WEBRip", mgb.sourceType)
        assertEquals("DTS DD+", mgb.audioCodec)
        assertEquals("5.1", mgb.audioChannels)
        assertEquals("Atmos", mgb.audioObjectTag)
        assertEquals("x264", mgb.videoCodec)
        assertEquals("MgB", mgb.releaseGroup)
        assertEquals("Coraline WEBRip 1080p DTS DD+ 5.1 Atmos x264-MgB", mgb.displayReleaseName())
        assertTrue(mgb.digitalTags().containsAll(listOf("1080p", "WEBRip", "DTS DD+ 5.1 Atmos", "x264", "MgB")))

        val tgx = VideoReleaseParser.parseReleaseString(
            "Movie.2024.1080p.WEB.H264-BOOTSINPUSS[TGx]",
        )!!
        assertEquals("1080p", tgx.resolution)
        assertEquals("WEB", tgx.sourceType)
        assertEquals("H264", tgx.videoCodec)
        assertEquals("BOOTSINPUSS[TGx]", tgx.releaseGroup)

        val psa = VideoReleaseParser.parseReleaseString(
            "Dark.S01E01.1080p.10bit.WEBRip.6CH.x265.HEVC-PSA",
        )!!
        assertEquals(1, psa.season)
        assertEquals(1, psa.episode)
        assertEquals("1080p", psa.resolution)
        assertEquals("10bit", psa.bitDepth)
        assertEquals("WEBRip", psa.sourceType)
        assertEquals("6CH", psa.audioChannels)
        assertEquals("x265.HEVC", psa.videoCodec)
        assertEquals("PSA", psa.releaseGroup)

        val galaxy = VideoReleaseParser.parseReleaseString(
            "Inception.2010.2160p.WEBRip.3500MB.DDP5.1.x264-GalaxyRG",
        )!!
        assertEquals("2160p", galaxy.resolution)
        assertEquals("WEBRip", galaxy.sourceType)
        assertEquals("3500MB", galaxy.sizeTag)
        assertEquals("DDP", galaxy.audioCodec)
        assertEquals("5.1", galaxy.audioChannels)
        assertEquals("x264", galaxy.videoCodec)
        assertEquals("GalaxyRG", galaxy.releaseGroup)
    }

    @Test
    fun parsesVoeTitleAndStripsWrapperNoiseWithoutMistakingResolutionForGroup() {
        val parsed = VideoReleaseParser.parseReleaseString(
            "Watch Pl3x-coraline.2009.rem-1080p.mp4 - VOE | Content Delivery Network",
        )!!
        assertEquals(2009, parsed.year)
        assertEquals("REMASTERED", parsed.edition)
        assertEquals("1080p", parsed.resolution)
        assertEquals("", parsed.releaseGroup)
        assertEquals("Pl3x-coraline.2009.rem-1080p", parsed.displayReleaseName())
    }

    @Test
    fun parsesHlsMasterAndBinarySeiEncoderStrings() {
        val manifest = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="ENGLISH 5.1",DEFAULT=YES,CHANNELS="6/JOC"
            #EXT-X-STREAM-INF:BANDWIDTH=18000000,AVERAGE-BANDWIDTH=16128000,RESOLUTION=3840x2160,FRAME-RATE=23.976,VIDEO-RANGE=PQ,CODECS="hvc1.2.4.L153.B0,ec-3",AUDIO="aud"
            variant_2160.m3u8
        """.trimIndent()
        val hls = VideoReleaseParser.parseHlsMasterManifest(
            manifest = manifest,
            title = "Inception",
            year = 2010,
            durationMs = 8_880_000L,
        )!!
        assertEquals("2160p", hls.resolution)
        assertEquals("10bit", hls.bitDepth)
        assertEquals("HDR10", hls.dynamicRange)
        assertEquals("DD+", hls.audioCodec)
        assertEquals("5.1", hls.audioChannels)
        assertEquals("Atmos", hls.audioObjectTag)
        assertEquals("HEVC", hls.videoCodec)
        assertEquals("WEB", hls.sourceType)
        assertTrue(hls.sizeTag.endsWith("GB"))

        val seiPayload = "header... x264 - core 164 r3108 31e19f9 ... trailing".toByteArray(Charsets.ISO_8859_1)
        val seiInfo = VideoReleaseParser.parseBinaryStreamBytes(seiPayload, title = "Inception", year = 2010)!!
        assertEquals("x264", seiInfo.videoCodec)

        // Build synthetic MP4 ©nam iTunes atom + dec3 box.
        val releaseAtomText = "Inception.2010.1080p.BluRay.x264-SPARKS".toByteArray(Charsets.UTF_8)
        val dataSize = 16 + releaseAtomText.size
        val box = ByteBuffer.allocate(32 + dataSize)
        box.putInt(0x11223344)
        box.put(byteArrayOf(0xA9.toByte(), 'n'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte()))
        box.putInt(dataSize)
        box.put("data".toByteArray(Charsets.ISO_8859_1))
        box.putLong(1L)
        box.put(releaseAtomText)
        val mp4Info = VideoReleaseParser.parseBinaryStreamBytes(box.array())
        assertNotNull(mp4Info)
        assertEquals("BluRay", mp4Info!!.sourceType)
        assertEquals("SPARKS", mp4Info.releaseGroup)
    }

    @Test
    fun monotonicMergeKeepsExactSourceWhileEnrichingStreamDetailsAndSanitizingFilename() {
        val exact = VideoReleaseParser.parseReleaseString(
            "Inception.2010.1080p.WEBRip.x265-PSA",
            confidence = ReleaseConfidence.EXACT_SOURCE,
        )!!
        val stream = VideoReleaseInfo(
            title = "Inception",
            year = 2010,
            resolution = "1080p",
            bitDepth = "10bit",
            dynamicRange = "HDR10",
            sizeTag = "3500MB",
            videoCodec = "HEVC",
            confidence = ReleaseConfidence.STREAM_DETECTED,
        )
        val merged = VideoReleaseParser.mergeReleaseInfo(stream, exact)!!
        assertEquals(ReleaseConfidence.EXACT_SOURCE, merged.confidence)
        assertEquals("PSA", merged.releaseGroup)
        assertEquals("10bit", merged.bitDepth)
        assertEquals("HDR10", merged.dynamicRange)
        assertEquals("3500MB", merged.sizeTag)

        val restored = VideoReleaseInfo.fromJson(merged.toJson())!!
        assertEquals(merged, restored)
        assertFalse(restored.sanitizedFileName().endsWith("."))
        assertTrue(restored.sanitizedFileName().endsWith(".mp4"))
        assertTrue(restored.sanitizedFileName().contains("PSA"))
    }
}
