package com.example

import com.example.data.extractor.VideoQualityOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatParserTest {

    @Test
    fun videoQualityOption_keepsExpectedFields() {
        val option = VideoQualityOption(
            height = 720,
            label = "720p",
            estimatedSizeBytes = 12_500_000L,
            formatSelector = "h264_720",
            codecSummary = "H.264 + AAC",
            videoUrl = "https://example.com/v.mp4",
            audioUrl = "https://example.com/a.m4a",
            videoBytes = 10_000_000L,
            audioBytes = 2_500_000L,
        )
        assertEquals(720, option.height)
        assertEquals("720p", option.label)
        assertEquals(12_500_000L, option.estimatedSizeBytes)
        assertTrue(option.codecSummary.contains("AAC"))
    }
}
