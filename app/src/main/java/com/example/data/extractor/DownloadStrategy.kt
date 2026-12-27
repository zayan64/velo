package com.example.data.extractor

import java.util.Locale

sealed interface DownloadStrategy {
    val isAudio: Boolean get() = false

    data object DirectFile : DownloadStrategy
    data object HlsStream : DownloadStrategy
    data object DataUri : DownloadStrategy
    data object ContentUri : DownloadStrategy
    data object Ftp : DownloadStrategy
    data object Sftp : DownloadStrategy
    data object Rtmp : DownloadStrategy
    data object Torrent : DownloadStrategy
    data object UdpRtp : DownloadStrategy
    data class YtDlp(val selector: String, override val isAudio: Boolean = false) : DownloadStrategy
    data class WebMedia(override val isAudio: Boolean) : DownloadStrategy
    data class NewPipe(val isAv1: Boolean, val isAudioOnly: Boolean) : DownloadStrategy {
        override val isAudio get() = isAudioOnly
    }

    companion object {
        fun fromSelector(selector: String, url: String = ""): DownloadStrategy {
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
            return when {
                selector == "proto_data" -> DataUri
                selector == "proto_content" -> ContentUri
                selector == "proto_ftp" -> Ftp
                selector == "proto_sftp" -> Sftp
                selector == "proto_rtmp" -> Rtmp
                selector == "proto_torrent" -> Torrent
                selector == "proto_udp" -> UdpRtp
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
