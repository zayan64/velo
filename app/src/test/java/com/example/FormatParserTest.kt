package com.example

import com.example.data.extractor.FormatParser
import com.example.data.extractor.StreamFormatInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatParserTest {

    @Test
    fun parseFormats_returnsOnly360p480p720p_withCombinedDashAndAudioSizes() {
        val formats = listOf(
            // Audio streams
            StreamFormatInfo(
                formatId = "140",
                ext = "m4a",
                height = 0,
                width = 0,
                vcodec = "none",
                acodec = "mp4a.40.2",
                fileSize = 3_000_000L,
                fileSizeApproximate = 0L,
                tbr = 128.0,
                abr = 128.0,
                fps = 0.0,
            ),
            StreamFormatInfo(
                formatId = "251",
                ext = "webm",
                height = 0,
                width = 0,
                vcodec = "none",
                acodec = "opus",
                fileSize = 2_500_000L,
                fileSizeApproximate = 0L,
                tbr = 160.0,
                abr = 160.0,
                fps = 0.0,
            ),
            // 144p, 1080p (should be filtered out)
            StreamFormatInfo(
                formatId = "160",
                ext = "mp4",
                height = 144,
                width = 256,
                vcodec = "avc1.4d400c",
                acodec = "none",
                fileSize = 2_000_000L,
                fileSizeApproximate = 0L,
                tbr = 100.0,
                abr = 0.0,
                fps = 30.0,
            ),
            StreamFormatInfo(
                formatId = "137",
                ext = "mp4",
                height = 1080,
                width = 1920,
                vcodec = "avc1.640028",
                acodec = "none",
                fileSize = 50_000_000L,
                fileSizeApproximate = 0L,
                tbr = 2500.0,
                abr = 0.0,
                fps = 30.0,
            ),
            // 360p muxed
            StreamFormatInfo(
                formatId = "18",
                ext = "mp4",
                height = 360,
                width = 640,
                vcodec = "avc1.42001E",
                acodec = "mp4a.40.2",
                fileSize = 12_000_000L,
                fileSizeApproximate = 0L,
                tbr = 500.0,
                abr = 96.0,
                fps = 30.0,
            ),
            // 480p DASH H.264 with filesizeApproximate only
            StreamFormatInfo(
                formatId = "135",
                ext = "mp4",
                height = 480,
                width = 854,
                vcodec = "avc1.4d401f",
                acodec = "none",
                fileSize = 0L,
                fileSizeApproximate = 15_000_000L,
                tbr = 900.0,
                abr = 0.0,
                fps = 30.0,
            ),
            // 720p DASH H.264 + webm (should pick H.264 mp4)
            StreamFormatInfo(
                formatId = "247",
                ext = "webm",
                height = 720,
                width = 1280,
                vcodec = "vp9",
                acodec = "none",
                fileSize = 20_000_000L,
                fileSizeApproximate = 0L,
                tbr = 1500.0,
                abr = 0.0,
                fps = 30.0,
            ),
            StreamFormatInfo(
                formatId = "136",
                ext = "mp4",
                height = 720,
                width = 1280,
                vcodec = "avc1.4d401f",
                acodec = "none",
                fileSize = 25_000_000L,
                fileSizeApproximate = 0L,
                tbr = 1400.0,
                abr = 0.0,
                fps = 30.0,
            ),
        )

        val options = FormatParser.parseFormats(formats)

        assertEquals(listOf(360, 480, 720), options.map { it.height })
        assertEquals(12_000_000L, options[0].estimatedSizeBytes)
        assertEquals(18_000_000L, options[1].estimatedSizeBytes) // 15M + 3M m4a
        assertEquals(28_000_000L, options[2].estimatedSizeBytes) // 25M + 3M m4a
        assertTrue(options[2].formatSelector.contains("bestvideo[height<=720]+bestaudio"))
    }

    @Test
    fun parseFormats_excludesVideoOnlyWhenNoAudioExists() {
        val videoOnlyFormats = listOf(
            StreamFormatInfo(
                formatId = "136",
                ext = "mp4",
                height = 720,
                width = 1280,
                vcodec = "avc1.4d401f",
                acodec = "none",
                fileSize = 25_000_000L,
                fileSizeApproximate = 0L,
                tbr = 1400.0,
                abr = 0.0,
                fps = 30.0,
            ),
        )

        val options = FormatParser.parseFormats(videoOnlyFormats)
        assertTrue(options.isEmpty())
    }
}
