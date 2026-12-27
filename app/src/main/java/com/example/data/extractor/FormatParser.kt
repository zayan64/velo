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
    val headers: Map<String, String> = emptyMap(),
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
    private val CLEN_REGEX = Regex("""[?&]clen=(\d+)""")
    private val RES_REGEX = Regex("""^(\d+)p""")

    private fun originalOnly(all: List<AudioStream>): List<AudioStream> =
        all.filter { it.audioTrackType == AudioTrackType.ORIGINAL }
            .ifEmpty { all.filter { it.audioTrackType == null } }
            .ifEmpty {
                all.filter {
                    it.audioTrackType != AudioTrackType.DUBBED &&
                        it.audioTrackType != AudioTrackType.DESCRIPTIVE
                }
            }

    private data class Pick(
        val video: VideoStream,
        val audio: AudioStream?,
        val height: Int,
        val codec: VideoCodec,
        val videoBytes: Long,
        val audioBytes: Long,
    ) {
        val total get() = if (videoBytes > 0L) videoBytes + audioBytes else 0L
    }

    fun fromStreamInfo(sourceUrl: String, info: StreamInfo): VideoMetadata {
        val originals = originalOnly(
            info.audioStreams.orEmpty().filter { it.isUrl && it.content.isNotBlank() },
        )
        val m4a = originals.filter { it.format == MediaFormat.M4A }.maxByOrNull { it.averageBitrate }
        val opus = originals.filter { it.format == MediaFormat.WEBMA_OPUS }
            .maxByOrNull { it.averageBitrate }
            ?.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q }

        val picks = (info.videoOnlyStreams.orEmpty() + info.videoStreams.orEmpty())
            .filter { it.isUrl && it.content.isNotBlank() }
            .mapNotNull { v ->
                val height = RES_REGEX.find(v.resolution)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val codec = VideoCodec.of(v.codec)
                if (codec == VideoCodec.AV1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    return@mapNotNull null
                }
                val audio = when {
                    !v.isVideoOnly -> null
                    v.format == MediaFormat.MPEG_4 -> m4a ?: return@mapNotNull null
                    v.format == MediaFormat.WEBM && codec == VideoCodec.VP9 -> opus ?: return@mapNotNull null
                    else -> return@mapNotNull null
                }
                Pick(
                    video = v,
                    audio = audio,
                    height = height,
                    codec = codec,
                    videoBytes = resolveKnownBytes(v.itagItem?.contentLength ?: 0L, v.content),
                    audioBytes = audio?.let { resolveKnownBytes(it.itagItem?.contentLength ?: 0L, it.content) } ?: 0L,
                )
            }

        val options = MediaRules.smallestPerHeight(
            items = picks,
            height = { it.height },
            bytes = { it.total },
            kbps = { it.video.bitrate / 1000.0 },
            codec = { it.codec },
        ).map { p ->
            val prefix = when (p.codec) {
                VideoCodec.AV1 -> "av1"
                VideoCodec.H264 -> "h264"
                VideoCodec.VP9 -> "vp9"
                else -> "video"
            }
            val codecText = when {
                p.audio == null -> "${p.codec.label} (Muxed)"
                p.audio.format == MediaFormat.WEBMA_OPUS -> "${p.codec.label} + Opus"
                else -> "${p.codec.label} + AAC"
            }
            VideoQualityOption(
                height = p.height,
                label = "${p.height}p",
                estimatedSizeBytes = p.total,
                formatSelector = "${prefix}_${p.height}p",
                codecSummary = codecText,
                videoUrl = p.video.content,
                audioUrl = p.audio?.content,
                videoBytes = p.videoBytes,
                audioBytes = p.audioBytes,
            )
        }.toMutableList()

        val bestAudio = m4a ?: originals.maxByOrNull { it.averageBitrate }
        if (bestAudio != null && bestAudio.content.isNotBlank()) {
            val aBytes = resolveKnownBytes(bestAudio.itagItem?.contentLength ?: 0L, bestAudio.content)
            val kbps = if (bestAudio.averageBitrate > 0) " • ${bestAudio.averageBitrate} kbps" else ""
            val fmtLabel = if (bestAudio.format == MediaFormat.WEBMA_OPUS) "OPUS" else "M4A"
            options.add(
                VideoQualityOption(
                    height = 0,
                    label = "Audio",
                    estimatedSizeBytes = aBytes,
                    formatSelector = "audio_m4a",
                    codecSummary = "$fmtLabel$kbps",
                    videoUrl = bestAudio.content,
                    audioUrl = null,
                    videoBytes = aBytes,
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
