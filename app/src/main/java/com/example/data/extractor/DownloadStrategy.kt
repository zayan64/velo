package com.example.data.extractor

import java.util.Locale

sealed interface DownloadStrategy {
    val isAudio: Boolean get() = false

    data object DirectFile : DownloadStrategy
    data object HlsStream : DownloadStrategy
    data class YtDlp(val selector: String, override val isAudio: Boolean = false) : DownloadStrategy
    data class WebMedia(override val isAudio: Boolean) : DownloadStrategy
    data class NewPipe(val isAv1: Boolean, val isAudioOnly: Boolean) : DownloadStrategy {
        override val isAudio get() = isAudioOnly
    }

    companion object {
        fun fromSelector(selector: String, url: String = ""): DownloadStrategy {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            return when {
                selector.startsWith("ytdlp_") -> YtDlp(
                    selector.substringAfter(':').ifBlank { "best" },
                    selector.startsWith("ytdlp_audio:"),
                )
                selector.startsWith("hls_") || path.endsWith(".m3u8") -> HlsStream
                selector == "direct_file" -> DirectFile
                selector.startsWith("web_") -> WebMedia(selector.startsWith("web_audio_"))
                else -> NewPipe(selector.startsWith("av1_"), selector.startsWith("audio_"))
            }
        }
    }
}
