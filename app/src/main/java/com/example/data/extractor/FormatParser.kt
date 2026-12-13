package com.example.data.extractor

import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Locale

data class VideoQualityOption(
    val height: Int,
    val label: String,
    val estimatedSizeBytes: Long,
    val formatSelector: String,
    val codecSummary: String,
    val videoUrl: String,
    val audioUrl: String?,
    val videoBytes: Long,
    val audioBytes: Long,
) {
    val formattedSize: String
        get() = formatFileSizeMb(estimatedSizeBytes)
}

data class VideoMetadata(
    val url: String,
    val title: String,
    val uploader: String,
    val durationSeconds: Long,
    val thumbnailUrl: String,
    val options: List<VideoQualityOption>,
)

object FormatParser {
    private val TARGET_HEIGHTS = listOf(360, 480, 720)

    fun fromStreamInfo(sourceUrl: String, info: StreamInfo): VideoMetadata {
        val downloader = NewPipeDownloader.instance
        val audioStreams = info.audioStreams.orEmpty()
        val bestAudio = selectBestAudioStream(audioStreams)
        val audioUrl = bestAudio?.content?.takeIf { it.isNotBlank() }
        var audioBytes = bestAudio?.itagItem?.contentLength?.takeIf { it > 0L } ?: 0L
        if (audioBytes <= 0L && audioUrl != null) {
            audioBytes = downloader.probeContentLength(audioUrl)
        }

        val videoOnlyStreams = info.videoOnlyStreams.orEmpty()
        val muxedStreams = info.videoStreams.orEmpty()

        val options = TARGET_HEIGHTS.mapNotNull { targetH ->
            val dashVideo = selectBestVideoStream(videoOnlyStreams, targetH)
            val muxedVideo = selectBestVideoStream(muxedStreams, targetH)

            when {
                dashVideo != null && dashVideo.content.isNotBlank() && audioUrl != null -> {
                    var vBytes = dashVideo.itagItem?.contentLength?.takeIf { it > 0L } ?: 0L
                    if (vBytes <= 0L) {
                        vBytes = downloader.probeContentLength(dashVideo.content)
                    }
                    val total = if (vBytes > 0L && audioBytes > 0L) vBytes + audioBytes else maxOf(vBytes, audioBytes)
                    VideoQualityOption(
                        height = targetH,
                        label = "${targetH}p",
                        estimatedSizeBytes = total,
                        formatSelector = "dash_${targetH}p",
                        codecSummary = "H.264 + AAC",
                        videoUrl = dashVideo.content,
                        audioUrl = audioUrl,
                        videoBytes = vBytes,
                        audioBytes = audioBytes,
                    )
                }

                muxedVideo != null && muxedVideo.content.isNotBlank() -> {
                    var mBytes = muxedVideo.itagItem?.contentLength?.takeIf { it > 0L } ?: 0L
                    if (mBytes <= 0L) {
                        mBytes = downloader.probeContentLength(muxedVideo.content)
                    }
                    VideoQualityOption(
                        height = targetH,
                        label = "${targetH}p",
                        estimatedSizeBytes = mBytes,
                        formatSelector = "muxed_${targetH}p",
                        codecSummary = "MP4 (Muxed)",
                        videoUrl = muxedVideo.content,
                        audioUrl = null,
                        videoBytes = mBytes,
                        audioBytes = 0L,
                    )
                }

                else -> null
            }
        }

        val bestThumb = info.thumbnails.orEmpty().maxByOrNull { it.width * it.height }?.url.orEmpty()
        return VideoMetadata(
            url = sourceUrl,
            title = info.name.orEmpty().ifBlank { "Untitled Video" },
            uploader = info.uploaderName.orEmpty(),
            durationSeconds = info.duration.coerceAtLeast(0L),
            thumbnailUrl = bestThumb,
            options = options,
        )
    }

    private fun selectBestAudioStream(streams: List<AudioStream>): AudioStream? {
        return streams
            .filter { it.isUrl && it.content.isNotBlank() }
            .maxWithOrNull(
                compareBy<AudioStream> { if (it.format == MediaFormat.M4A) 2 else 1 }
                    .thenBy { it.averageBitrate },
            )
    }

    private fun selectBestVideoStream(streams: List<VideoStream>, targetHeight: Int): VideoStream? {
        val targetRes = "${targetHeight}p"
        return streams
            .filter { stream ->
                stream.isUrl &&
                    stream.content.isNotBlank() &&
                    (stream.resolution.equals(targetRes, ignoreCase = true) ||
                        stream.resolution.startsWith("${targetHeight}p", ignoreCase = true))
            }
            .maxWithOrNull(
                compareBy<VideoStream> { if (it.format == MediaFormat.MPEG_4) 3 else 1 }
                    .thenBy { if (it.codec?.startsWith("avc1", ignoreCase = true) == true) 2 else 1 }
                    .thenBy { it.fps }
                    .thenBy { it.bitrate },
            )
    }
}

fun formatFileSizeMb(bytes: Long): String {
    if (bytes <= 0L) return "Size est. N/A"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 100.0) {
        String.format(Locale.US, "%.0f MB", mb)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}
