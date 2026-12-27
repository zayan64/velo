package com.example

import com.example.data.extractor.DownloadStrategy
import com.example.data.extractor.MediaRules
import com.example.data.extractor.VeloError
import com.example.data.extractor.VideoCodec
import com.example.data.network.UrlNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VeloCoreLogicTest {

    @Test
    fun urlNormalizer_extractsAndTrims() {
        assertEquals(
            "https://example.com/v.mp4",
            UrlNormalizer.extract("Watch this (https://example.com/v.mp4)!")?.toString(),
        )
        assertNull(UrlNormalizer.extract("magnet:?xt=urn:btih:123"))
        assertNull(UrlNormalizer.extract("intent://applink.instagram.com/reel/abc"))
    }

    @Test
    fun mediaRules_picksSmallestPerHeight() {
        data class Item(val h: Int, val bytes: Long, val kbps: Double, val c: VideoCodec)
        val items = listOf(
            Item(1080, 100L, 2000.0, VideoCodec.H264),
            Item(1080, 70L, 1200.0, VideoCodec.AV1),
            Item(720, 50L, 800.0, VideoCodec.VP9),
        )
        val picked = MediaRules.smallestPerHeight(items, { it.h }, { it.bytes }, { it.kbps }, { it.c })
        assertEquals(2, picked.size)
        assertEquals(VideoCodec.AV1, picked[0].c)
        assertEquals(720, picked[1].h)
    }

    @Test
    fun downloadStrategy_classifiesAllRoutes() {
        assertEquals(DownloadStrategy.DirectFile, DownloadStrategy.fromSelector("direct_file"))
        assertEquals(DownloadStrategy.HlsStream, DownloadStrategy.fromSelector("hls_1080"))
        assertEquals(DownloadStrategy.HlsStream, DownloadStrategy.fromSelector("web_video_0", "https://cdn.test/master.m3u8?a=1"))
        assertEquals(DownloadStrategy.YtDlp("best", isAudio = false), DownloadStrategy.fromSelector("ytdlp_v:best"))
        assertEquals(DownloadStrategy.YtDlp("140", isAudio = true), DownloadStrategy.fromSelector("ytdlp_audio:140"))
        assertEquals(DownloadStrategy.NewPipe(isAv1 = true, isAudioOnly = false), DownloadStrategy.fromSelector("av1_720"))
    }

    @Test
    fun veloError_mapsCorrectlyWithoutFalseProtected() {
        assertEquals(VeloError.DrmUnsupported, VeloError.from("Widevine DRM stream"))
        assertFalse(VeloError.from("Widevine DRM stream").allowBrowserScan)
        assertEquals(VeloError.LiveStream, VeloError.from("This is a live event"))
        assertEquals(VeloError.NetworkOffline, VeloError.from("Failed to resolve 'example.com'"))
        assertTrue(VeloError.from("Failed to resolve 'example.com'").allowBrowserScan)
        assertEquals(VeloError.LoginOrRateLimited, VeloError.from("rate-limit reached or login required"))
    }
}
