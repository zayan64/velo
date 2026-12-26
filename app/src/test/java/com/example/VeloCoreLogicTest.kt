package com.example

import com.example.data.extractor.DownloadStrategy
import com.example.data.extractor.VeloError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VeloCoreLogicTest {

    @Test
    fun downloadStrategy_classifiesAllRoutes() {
        assertEquals(DownloadStrategy.DirectFile, DownloadStrategy.fromSelector("direct_file"))
        assertEquals(DownloadStrategy.HlsStream, DownloadStrategy.fromSelector("hls_1080"))
        assertEquals(DownloadStrategy.YtDlp("best"), DownloadStrategy.fromSelector("ytdlp_v:best"))
        assertEquals(DownloadStrategy.WebMedia(isAudio = true), DownloadStrategy.fromSelector("web_audio_0"))
        assertEquals(DownloadStrategy.WebMedia(isAudio = false), DownloadStrategy.fromSelector("web_video_0"))
        assertEquals(DownloadStrategy.NewPipe(isAv1 = true, isAudioOnly = false), DownloadStrategy.fromSelector("av1_720"))
        assertEquals(DownloadStrategy.NewPipe(isAv1 = false, isAudioOnly = true), DownloadStrategy.fromSelector("audio_m4a"))
    }

    @Test
    fun veloError_mapsKnownFailures() {
        val drm = VeloError.from("DRM protected stream (Widevine)")
        assertEquals(VeloError.DrmUnsupported, drm)
        assertFalse(drm.allowBrowserScan)

        val login = VeloError.from("This post is private / login required")
        assertEquals(VeloError.LoginRequired, login)
        assertFalse(login.allowBrowserScan)

        val offline = VeloError.from("Failed to resolve 'example.com'")
        assertEquals(VeloError.NetworkOffline, offline)
        assertTrue(offline.allowBrowserScan)
    }
}
