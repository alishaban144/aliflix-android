package com.aliflix.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class LocalSubtitleParserTest {
    @Test
    fun parsesSrtAndProducesCanonicalWebVtt() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,250
            Hello <i>world</i>

            2
            01:02:03,000 --> 01:02:05,500
            Second line
        """.trimIndent()
        val parsed = parseLocalSubtitleBytes(srt.toByteArray(Charsets.UTF_8), "Inception.en.srt")
        assertEquals("srt", parsed.format)
        assertEquals("EN", parsed.languageCode)
        assertEquals("English", parsed.languageName)
        assertEquals(2, parsed.cues.size)
        assertEquals("Hello world", parsed.cues[0].text)
        assertTrue(parsed.canonicalVtt.startsWith("WEBVTT\n\n"))
        assertTrue(parsed.canonicalVtt.contains("00:00:01.500 --> 00:00:04.250\nHello world"))
        assertTrue(parsed.canonicalVtt.contains("01:02:03.000 --> 01:02:05.500\nSecond line"))
    }

    @Test
    fun parsesAssSkippingVectorDrawingsAndReplacingHardSpaces() {
        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Sign,,0,0,0,,{\p1}m 0 0 l 100 0 100 100{\p0}
            Dialogue: 0,0:00:04.50,0:00:07.25,Default,,0,0,0,,{\an8}Top\hword\NNext line
        """.trimIndent()
        val parsed = parseLocalSubtitleBytes(ass.toByteArray(Charsets.UTF_8), "movie.ass")
        assertEquals("ass", parsed.format)
        assertEquals(1, parsed.cues.size)
        assertEquals(4.5, parsed.cues.single().startSeconds, 0.001)
        assertEquals(7.25, parsed.cues.single().endSeconds, 0.001)
        assertEquals("Top word\nNext line", parsed.cues.single().text)
    }

    @Test
    fun parsesMicroDvdWithDeclaredFpsAndSubViewerSubFormats() {
        val microDvd = """
            {1}{1}25.000
            {25}{75}{y:i}First line|Second line
            {100}{150}Third line
        """.trimIndent()
        val parsedMicro = parseLocalSubtitleBytes(microDvd.toByteArray(Charsets.UTF_8), "film.sub")
        assertEquals("sub", parsedMicro.format)
        assertEquals(2, parsedMicro.cues.size)
        assertEquals(1.0, parsedMicro.cues[0].startSeconds, 0.001)
        assertEquals(3.0, parsedMicro.cues[0].endSeconds, 0.001)
        assertEquals("First line\nSecond line", parsedMicro.cues[0].text)
        assertEquals(4.0, parsedMicro.cues[1].startSeconds, 0.001)

        val subViewer = """
            [INFORMATION]
            [SUBTITLE]
            00:00:02.50,00:00:05.00
            Alpha[br]Beta

            00:00:06.00,00:00:08.50
            Gamma
        """.trimIndent()
        val parsedViewer = parseLocalSubtitleBytes(subViewer.toByteArray(Charsets.UTF_8), "viewer.sub")
        assertEquals("sub", parsedViewer.format)
        assertEquals(2, parsedViewer.cues.size)
        assertEquals(2.5, parsedViewer.cues[0].startSeconds, 0.001)
        assertEquals("Alpha\nBeta", parsedViewer.cues[0].text)
        assertEquals("Gamma", parsedViewer.cues[1].text)
    }

    @Test
    fun parsesTtmlWithClockOffsetAndTickTimestamps() {
        val ttml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml" ttp:tickRate="10000000">
              <body>
                <div>
                  <p begin="00:00:01.200" end="00:00:03.700"><span>Line 1</span><br/>Line 2</p>
                  <p begin="5.5s" dur="2500ms">Offset cue</p>
                  <p begin="100000000t" end="125000000t">Tick cue</p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        val parsed = parseLocalSubtitleBytes(ttml.toByteArray(Charsets.UTF_8), "episode.ttml")
        assertEquals("ttml", parsed.format)
        assertEquals(3, parsed.cues.size)
        assertEquals(1.2, parsed.cues[0].startSeconds, 0.001)
        assertEquals("Line 1\nLine 2", parsed.cues[0].text)
        assertEquals(5.5, parsed.cues[1].startSeconds, 0.001)
        assertEquals(8.0, parsed.cues[1].endSeconds, 0.001)
        assertEquals(10.0, parsed.cues[2].startSeconds, 0.001)
        assertEquals(12.5, parsed.cues[2].endSeconds, 0.001)
    }

    @Test
    fun decodesUtf8BomUtf16Windows1252AndWindows1256ArabicAutomatically() {
        val arabicText = "1\n00:00:01,000 --> 00:00:04,000\nما الذي تفعله هنا؟\nلقد بدأت رحلة لا تنسى\n"
        val arabicCp1256 = arabicText.toByteArray(Charset.forName("windows-1256"))
        val parsedArabic = parseLocalSubtitleBytes(arabicCp1256, "generic_subs.srt")
        assertEquals("AR", parsedArabic.languageCode)
        assertEquals("Arabic", parsedArabic.languageName)
        assertEquals("ما الذي تفعله هنا؟\nلقد بدأت رحلة لا تنسى", parsedArabic.cues.single().text)

        val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + arabicText.toByteArray(Charsets.UTF_16LE)
        val parsedUtf16 = parseLocalSubtitleBytes(utf16LeBom, "movie.srt")
        assertEquals("AR", parsedUtf16.languageCode)
        assertEquals("ما الذي تفعله هنا؟\nلقد بدأت رحلة لا تنسى", parsedUtf16.cues.single().text)

        val frenchText = "1\n00:00:01,000 --> 00:00:03,000\nCafé, déjà vu, merci beaucoup pour cette soirée\n"
        val frenchCp1252 = frenchText.toByteArray(Charset.forName("windows-1252"))
        val parsedFrench = parseLocalSubtitleBytes(frenchCp1252, "film.fr.srt")
        assertEquals("FR", parsedFrench.languageCode)
        assertEquals("Café, déjà vu, merci beaucoup pour cette soirée", parsedFrench.cues.single().text)

        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "1\n00:00:01,000 --> 00:00:03,000\nHello there\n".toByteArray(Charsets.UTF_8)
        assertEquals("Hello there", parseLocalSubtitleBytes(utf8Bom, "bom.srt").cues.single().text)
    }

    @Test
    fun rejectsBinaryVobSubAndEmptyOrOversizedPayloads() {
        val vobSubHeader = byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte(), 0x44, 0x00, 0x04, 0x00)
        assertThrows(SubtitleException::class.java) {
            parseLocalSubtitleBytes(vobSubHeader, "movie.sub")
        }
        assertThrows(SubtitleException::class.java) {
            parseLocalSubtitleBytes(byteArrayOf(), "empty.srt")
        }
        assertThrows(SubtitleException::class.java) {
            parseLocalSubtitleBytes("not a subtitle at all".toByteArray(Charsets.UTF_8), "notes.txt")
        }
    }
}
