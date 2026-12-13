package com.example.data.extractor

import android.os.Build
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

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
    private val CLEN_REGEX = Regex("""[?&]clen=(\d+)""")
    private val probePool = Executors.newFixedThreadPool(6)

    private data class Candidate(
        val height: Int,
        val formatSelector: String,
        val codecSummary: String,
        val videoUrl: String,
        val audioUrl: String?,
        val knownVideoBytes: Long,
        val knownAudioBytes: Long,
    )

    fun fromStreamInfo(sourceUrl: String, info: StreamInfo): VideoMetadata {
        val downloader = NewPipeDownloader.instance
        val audioStreams = info.audioStreams.orEmpty()
        val bestAudio = selectBestAudioStream(audioStreams)
        val audioUrl = bestAudio?.content?.takeIf { it.isNotBlank() }
        val knownAudioBytes = resolveKnownBytes(bestAudio?.itagItem?.contentLength ?: 0L, audioUrl)

        val videoOnlyStreams = info.videoOnlyStreams.orEmpty()
        val muxedStreams = info.videoStreams.orEmpty()

        val candidates = mutableListOf<Candidate>()

        // 1. H.264 + AAC (universal)
        for (targetH in TARGET_HEIGHTS) {
            val h264Dash = selectVideoStream(videoOnlyStreams, targetH, preferAv1 = false)
            val h264Muxed = selectVideoStream(muxedStreams, targetH, preferAv1 = false)
            when {
                h264Dash != null && audioUrl != null -> {
                    candidates.add(
                        Candidate(
                            height = targetH,
                            formatSelector = "h264_${targetH}p",
                            codecSummary = "H.264 + AAC",
                            videoUrl = h264Dash.content,
                            audioUrl = audioUrl,
                            knownVideoBytes = resolveKnownBytes(h264Dash.itagItem?.contentLength ?: 0L, h264Dash.content),
                            knownAudioBytes = knownAudioBytes,
                        ),
                    )
                }

                h264Muxed != null -> {
                    candidates.add(
                        Candidate(
                            height = targetH,
                            formatSelector = "h264_${targetH}p",
                            codecSummary = "H.264 (Muxed)",
                            videoUrl = h264Muxed.content,
                            audioUrl = null,
                            knownVideoBytes = resolveKnownBytes(h264Muxed.itagItem?.contentLength ?: 0L, h264Muxed.content),
                            knownAudioBytes = 0L,
                        ),
                    )
                }
            }
        }

        // 2. AV1 + AAC (compact, Android 10+ MediaMuxer support)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioUrl != null) {
            for (targetH in TARGET_HEIGHTS) {
                val av1Dash = selectVideoStream(videoOnlyStreams, targetH, preferAv1 = true)
                if (av1Dash != null) {
                    candidates.add(
                        Candidate(
                            height = targetH,
                            formatSelector = "av1_${targetH}p",
                            codecSummary = "AV1 + AAC",
                            videoUrl = av1Dash.content,
                            audioUrl = audioUrl,
                            knownVideoBytes = resolveKnownBytes(av1Dash.itagItem?.contentLength ?: 0L, av1Dash.content),
                            knownAudioBytes = knownAudioBytes,
                        ),
                    )
                }
            }
        }

        // Probe any still-unknown stream sizes in parallel (usually 0 needed thanks to clen=)
        val urlsToProbe = buildSet {
            candidates.forEach { c ->
                if (c.knownVideoBytes <= 0L) add(c.videoUrl)
                if (c.audioUrl != null && c.knownAudioBytes <= 0L) add(c.audioUrl)
            }
        }
        val probedSizes = if (urlsToProbe.isEmpty()) {
            emptyMap()
        } else {
            val futures = urlsToProbe.associateWith { url ->
                probePool.submit(Callable { downloader.probeContentLength(url) })
            }
            futures.mapValues { (_, f) -> runCatching { f.get() }.getOrDefault(0L) }
        }

        val options = candidates.map { c ->
            val vBytes = c.knownVideoBytes.takeIf { it > 0L } ?: (probedSizes[c.videoUrl] ?: 0L)
            val aBytes = if (c.audioUrl == null) {
                0L
            } else {
                c.knownAudioBytes.takeIf { it > 0L } ?: (probedSizes[c.audioUrl] ?: 0L)
            }
            val total = if (c.audioUrl == null) {
                vBytes
            } else if (vBytes > 0L && aBytes > 0L) {
                vBytes + aBytes
            } else {
                maxOf(vBytes, aBytes)
            }
            VideoQualityOption(
                height = c.height,
                label = "${c.height}p",
                estimatedSizeBytes = total,
                formatSelector = c.formatSelector,
                codecSummary = c.codecSummary,
                videoUrl = c.videoUrl,
                audioUrl = c.audioUrl,
                videoBytes = vBytes,
                audioBytes = aBytes,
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
        return streams
            .filter { it.isUrl && it.content.isNotBlank() }
            .maxWithOrNull(
                compareBy<AudioStream> { if (it.format == MediaFormat.M4A) 2 else 1 }
                    .thenBy { it.averageBitrate },
            )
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
