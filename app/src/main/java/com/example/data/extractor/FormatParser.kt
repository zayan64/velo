package com.example.data.extractor

import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import java.util.Locale

data class VideoQualityOption(
    val height: Int,
    val label: String,
    val estimatedSizeBytes: Long,
    val formatSelector: String,
    val codecSummary: String,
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

data class StreamFormatInfo(
    val formatId: String,
    val ext: String?,
    val height: Int,
    val width: Int,
    val vcodec: String?,
    val acodec: String?,
    val fileSize: Long,
    val fileSizeApproximate: Long,
    val tbr: Double,
    val abr: Double,
    val fps: Double,
) {
    val resolvedSizeBytes: Long
        get() = when {
            fileSize > 0L -> fileSize
            fileSizeApproximate > 0L -> fileSizeApproximate
            else -> 0L
        }

    val hasVideo: Boolean
        get() = !vcodec.isNullOrBlank() && !vcodec.equals("none", ignoreCase = true)

    val hasAudio: Boolean
        get() = !acodec.isNullOrBlank() && !acodec.equals("none", ignoreCase = true)

    val isAudioOnly: Boolean
        get() = !hasVideo && hasAudio

    val isVideoOnly: Boolean
        get() = hasVideo && !hasAudio

    val isMuxed: Boolean
        get() = hasVideo && hasAudio
}

object FormatParser {
    private val TARGET_HEIGHTS = listOf(360, 480, 720)

    fun parse(sourceUrl: String, videoInfo: VideoInfo): VideoMetadata {
        val rawFormats = videoInfo.formats.orEmpty().map { it.toStreamFormatInfo() }
        val options = parseFormats(rawFormats)
        return VideoMetadata(
            url = sourceUrl,
            title = videoInfo.title.orEmpty().ifBlank { "Untitled Video" },
            uploader = videoInfo.uploader.orEmpty(),
            durationSeconds = videoInfo.duration.toLong().coerceAtLeast(0L),
            thumbnailUrl = videoInfo.thumbnail.orEmpty(),
            options = options,
        )
    }

    fun parseFormats(formats: List<StreamFormatInfo>): List<VideoQualityOption> {
        if (formats.isEmpty()) return emptyList()

        val bestAudio = selectBestAudioStream(formats)

        return TARGET_HEIGHTS.mapNotNull { targetHeight ->
            val dashVideo = selectBestVideoOnlyStream(formats, targetHeight)
            val muxedStream = selectBestMuxedStream(formats, targetHeight)

            val (totalSizeBytes, codecSummary) = when {
                dashVideo != null && bestAudio != null -> {
                    val videoBytes = dashVideo.resolvedSizeBytes
                    val audioBytes = bestAudio.resolvedSizeBytes
                    val sum = if (videoBytes > 0L && audioBytes > 0L) {
                        videoBytes + audioBytes
                    } else {
                        maxOf(videoBytes, audioBytes, muxedStream?.resolvedSizeBytes ?: 0L)
                    }
                    val vLabel = if (dashVideo.vcodec?.startsWith("avc1", ignoreCase = true) == true) {
                        "H.264"
                    } else {
                        "MP4"
                    }
                    sum to "$vLabel + AAC"
                }

                muxedStream != null -> {
                    muxedStream.resolvedSizeBytes to "MP4 (Muxed)"
                }

                else -> return@mapNotNull null
            }

            VideoQualityOption(
                height = targetHeight,
                label = "${targetHeight}p",
                estimatedSizeBytes = totalSizeBytes,
                formatSelector = "bestvideo[height<=$targetHeight]+bestaudio/best[height<=$targetHeight]",
                codecSummary = codecSummary,
            )
        }
    }

    private fun selectBestAudioStream(formats: List<StreamFormatInfo>): StreamFormatInfo? {
        return formats
            .filter { it.isAudioOnly }
            .maxWithOrNull(
                compareBy<StreamFormatInfo> { audioCompatibilityRank(it) }
                    .thenBy { it.abr }
                    .thenBy { it.tbr }
                    .thenBy { it.resolvedSizeBytes },
            )
    }

    private fun selectBestVideoOnlyStream(
        formats: List<StreamFormatInfo>,
        targetHeight: Int,
    ): StreamFormatInfo? {
        return formats
            .filter { it.isVideoOnly && it.height == targetHeight }
            .maxWithOrNull(
                compareBy<StreamFormatInfo> { videoCompatibilityRank(it) }
                    .thenBy { if (it.resolvedSizeBytes > 0L) 1 else 0 }
                    .thenBy { it.tbr }
                    .thenBy { it.fps },
            )
    }

    private fun selectBestMuxedStream(
        formats: List<StreamFormatInfo>,
        targetHeight: Int,
    ): StreamFormatInfo? {
        return formats
            .filter { it.isMuxed && it.height == targetHeight }
            .maxWithOrNull(
                compareBy<StreamFormatInfo> { if (it.ext.equals("mp4", ignoreCase = true)) 1 else 0 }
                    .thenBy { if (it.resolvedSizeBytes > 0L) 1 else 0 }
                    .thenBy { it.tbr },
            )
    }

    private fun audioCompatibilityRank(format: StreamFormatInfo): Int {
        val ext = format.ext.orEmpty().lowercase(Locale.US)
        val acodec = format.acodec.orEmpty().lowercase(Locale.US)
        return when {
            ext == "m4a" && (acodec.startsWith("mp4a") || acodec.contains("aac")) -> 3
            ext == "m4a" || acodec.startsWith("mp4a") || acodec.contains("aac") -> 2
            else -> 1
        }
    }

    private fun videoCompatibilityRank(format: StreamFormatInfo): Int {
        val ext = format.ext.orEmpty().lowercase(Locale.US)
        val vcodec = format.vcodec.orEmpty().lowercase(Locale.US)
        return when {
            ext == "mp4" && vcodec.startsWith("avc1") -> 4
            vcodec.startsWith("avc1") -> 3
            ext == "mp4" -> 2
            else -> 1
        }
    }

    private fun VideoFormat.toStreamFormatInfo(): StreamFormatInfo {
        return StreamFormatInfo(
            formatId = formatId.orEmpty(),
            ext = ext,
            height = height,
            width = width,
            vcodec = vcodec,
            acodec = acodec,
            fileSize = fileSize,
            fileSizeApproximate = fileSizeApproximate,
            tbr = tbr?.toDouble() ?: 0.0,
            abr = abr?.toDouble() ?: 0.0,
            fps = fps?.toDouble() ?: 0.0,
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
