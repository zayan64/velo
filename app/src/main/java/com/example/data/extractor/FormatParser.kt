package com.example.data.extractor

import android.os.Build
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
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
    private val TARGET_HEIGHTS = listOf(360, 480, 720, 1080)
    private val CLEN_REGEX = Regex("""[?&]clen=(\d+)""")

    fun fromStreamInfo(sourceUrl: String, info: StreamInfo): VideoMetadata {
        val audioStreams = info.audioStreams.orEmpty()
        val bestAudio = selectBestAudioStream(audioStreams)
        val audioUrl = bestAudio?.content?.takeIf { it.isNotBlank() }
        val audioBytes = resolveKnownBytes(bestAudio?.itagItem?.contentLength ?: 0L, audioUrl)

        val videoOnlyStreams = info.videoOnlyStreams.orEmpty()
        val muxedStreams = info.videoStreams.orEmpty()
        val options = mutableListOf<VideoQualityOption>()

        // Keep ONLY the single smallest video option per resolution (AV1 vs H.264)
        for (targetH in TARGET_HEIGHTS) {
            val candidates = mutableListOf<VideoQualityOption>()

            val h264Dash = selectVideoStream(videoOnlyStreams, targetH, preferAv1 = false)
            val h264Muxed = selectVideoStream(muxedStreams, targetH, preferAv1 = false)
            when {
                h264Dash != null && audioUrl != null -> {
                    val vBytes = resolveKnownBytes(h264Dash.itagItem?.contentLength ?: 0L, h264Dash.content)
                    val total = if (vBytes > 0L && audioBytes > 0L) vBytes + audioBytes else maxOf(vBytes, audioBytes)
                    candidates.add(
                        VideoQualityOption(
                            height = targetH,
                            label = "${targetH}p",
                            estimatedSizeBytes = total,
                            formatSelector = "h264_${targetH}p",
                            codecSummary = "H.264 + AAC",
                            videoUrl = h264Dash.content,
                            audioUrl = audioUrl,
                            videoBytes = vBytes,
                            audioBytes = audioBytes,
                        ),
                    )
                }

                h264Muxed != null -> {
                    val mBytes = resolveKnownBytes(h264Muxed.itagItem?.contentLength ?: 0L, h264Muxed.content)
                    candidates.add(
                        VideoQualityOption(
                            height = targetH,
                            label = "${targetH}p",
                            estimatedSizeBytes = mBytes,
                            formatSelector = "h264_${targetH}p",
                            codecSummary = "H.264 (Muxed)",
                            videoUrl = h264Muxed.content,
                            audioUrl = null,
                            videoBytes = mBytes,
                            audioBytes = 0L,
                        ),
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioUrl != null) {
                val av1Dash = selectVideoStream(videoOnlyStreams, targetH, preferAv1 = true)
                if (av1Dash != null) {
                    val vBytes = resolveKnownBytes(av1Dash.itagItem?.contentLength ?: 0L, av1Dash.content)
                    val total = if (vBytes > 0L && audioBytes > 0L) vBytes + audioBytes else maxOf(vBytes, audioBytes)
                    candidates.add(
                        VideoQualityOption(
                            height = targetH,
                            label = "${targetH}p",
                            estimatedSizeBytes = total,
                            formatSelector = "av1_${targetH}p",
                            codecSummary = "AV1 + AAC",
                            videoUrl = av1Dash.content,
                            audioUrl = audioUrl,
                            videoBytes = vBytes,
                            audioBytes = audioBytes,
                        ),
                    )
                }
            }

            val smallest = candidates.minWithOrNull(
                compareBy<VideoQualityOption>(
                    { if (it.estimatedSizeBytes > 0L) 0 else 1 },
                    { if (it.estimatedSizeBytes > 0L) it.estimatedSizeBytes else Long.MAX_VALUE },
                    { if (it.formatSelector.startsWith("av1_")) 0 else 1 },
                ),
            )
            if (smallest != null) options.add(smallest)
        }

        if (bestAudio != null && audioUrl != null) {
            val kbps = if (bestAudio.averageBitrate > 0) " • ${bestAudio.averageBitrate} kbps" else ""
            options.add(
                VideoQualityOption(
                    height = 0,
                    label = "Audio",
                    estimatedSizeBytes = audioBytes,
                    formatSelector = "audio_m4a",
                    codecSummary = "M4A$kbps",
                    videoUrl = audioUrl,
                    audioUrl = null,
                    videoBytes = audioBytes,
                    audioBytes = 0L,
                ),
            )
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

    private fun resolveKnownBytes(itagLength: Long, url: String?): Long {
        if (itagLength > 0L) return itagLength
        if (url.isNullOrBlank()) return 0L
        return CLEN_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    private fun selectBestAudioStream(streams: List<AudioStream>): AudioStream? {
        val m4aStreams = streams.filter {
            it.isUrl && it.content.isNotBlank() && it.format == MediaFormat.M4A
        }
        if (m4aStreams.isEmpty()) return null

        val originalStreams = m4aStreams.filter { it.audioTrackType == AudioTrackType.ORIGINAL }
        if (originalStreams.isNotEmpty()) {
            return originalStreams.maxByOrNull { it.averageBitrate }
        }

        val untaggedStreams = m4aStreams.filter { it.audioTrackType == null }
        if (untaggedStreams.isNotEmpty()) {
            return untaggedStreams.maxByOrNull { it.averageBitrate }
        }

        return m4aStreams
            .filter { it.audioTrackType != AudioTrackType.DESCRIPTIVE }
            .maxByOrNull { it.averageBitrate }
            ?: m4aStreams.maxByOrNull { it.averageBitrate }
    }

    private fun selectVideoStream(
        streams: List<VideoStream>,
        targetHeight: Int,
        preferAv1: Boolean,
    ): VideoStream? {
        val targetRes = "${targetHeight}p"
        return streams
            .filter { stream ->
                if (!stream.isUrl || stream.content.isBlank()) return@filter false
                val resMatch = stream.resolution.equals(targetRes, ignoreCase = true) ||
                    stream.resolution.startsWith(targetRes, ignoreCase = true)
                if (!resMatch) return@filter false
                val codec = stream.codec.orEmpty().lowercase(Locale.US)
                if (preferAv1) {
                    stream.format == MediaFormat.MPEG_4 && codec.startsWith("av01")
                } else {
                    stream.format == MediaFormat.MPEG_4 && !codec.startsWith("av01")
                }
            }
            .maxWithOrNull(
                compareBy<VideoStream> {
                    if (!preferAv1 && it.codec?.startsWith("avc1", ignoreCase = true) == true) 2 else 1
                }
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
