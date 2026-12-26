package com.example.data.extractor

/**
 * Single typed classification for every download route in Velo, replacing scattered
 * string-prefix checks across repositories, workers, and view models.
 */
sealed interface DownloadStrategy {
    data object DirectFile : DownloadStrategy
    data object HlsStream : DownloadStrategy
    data class YtDlp(val selector: String) : DownloadStrategy
    data class WebMedia(val isAudio: Boolean) : DownloadStrategy
    data class NewPipe(val isAv1: Boolean, val isAudioOnly: Boolean) : DownloadStrategy

    companion object {
        fun fromSelector(selector: String): DownloadStrategy = when {
            selector == "direct_file" -> DirectFile
            selector.startsWith("hls_") || selector == "hls_stream" -> HlsStream
            selector.startsWith("ytdlp_v:") ||
                selector.startsWith("ytdlp_c:") ||
                selector.startsWith("ytdlp_audio:") -> YtDlp(selector.substringAfter(':').ifBlank { "best" })
            selector.startsWith("web_audio_") -> WebMedia(isAudio = true)
            selector.startsWith("web_video_") -> WebMedia(isAudio = false)
            selector.startsWith("av1_") -> NewPipe(isAv1 = true, isAudioOnly = false)
            selector.startsWith("audio_") -> NewPipe(isAv1 = false, isAudioOnly = true)
            else -> NewPipe(isAv1 = false, isAudioOnly = false)
        }
    }
}
