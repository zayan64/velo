package com.example.data.repository

import android.content.Context
import com.example.data.extractor.FormatParser
import com.example.data.extractor.HeadlessWebSniffer
import com.example.data.extractor.HlsDownloader
import com.example.data.extractor.UniversalDownloader
import com.example.data.extractor.VideoMetadata
import com.example.data.extractor.VideoQualityOption
import com.example.data.extractor.WebMediaExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.Locale

class NeedsBrowserScanException(message: String) : Exception(message)

class YoutubeDlRepository(private val appContext: Context) {
    suspend fun fetchVideoMetadata(
        rawUrl: String,
        referer: String? = null,
        cookie: String? = null,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("URL cannot be empty"))
        }

        // 1. Fast pure-Kotlin NewPipeExtractor (YouTube original-only audio, SoundCloud, Bandcamp, MediaCCC)
        val newPipeService = detectNewPipeService(url)
        if (newPipeService != null) {
            val npResult = runCatching {
                val streamInfo = StreamInfo.getInfo(newPipeService, url)
                FormatParser.fromStreamInfo(url, streamInfo)
            }
            if (npResult.isSuccess && npResult.getOrNull()?.options?.isNotEmpty() == true) {
                return@withContext npResult
            }
            return@withContext Result.failure(
                npResult.exceptionOrNull()
                    ?: NeedsBrowserScanException("Could not extract stream from this link."),
            )
        }

        // 2. Direct HLS (.m3u8) master playlist — exposes every real resolution with bandwidth estimates
        if (HlsDownloader.looksLikeHlsUrl(url)) {
            val hls = HlsDownloader.probeHls(url, referer = referer, cookie = cookie)
            if (hls != null && hls.variants.isNotEmpty()) {
                return@withContext Result.success(buildHlsMetadata(hls, url))
            }
        }

        // 3. Direct HTTP file probe (MP4, MP3, PDF, ZIP, APK, images, docs, etc.) — 6x parallel Range download
        val directInfo = UniversalDownloader.probeDirectFile(url)
        if (directInfo != null) {
            if (directInfo.mimeType.contains("mpegurl", ignoreCase = true) ||
                HlsDownloader.looksLikeHlsUrl(directInfo.url)
            ) {
                val hls = HlsDownloader.probeHls(directInfo.url, referer = referer, cookie = cookie)
                if (hls != null && hls.variants.isNotEmpty()) {
                    return@withContext Result.success(buildHlsMetadata(hls, directInfo.url))
                }
            }
            val extLabel = directInfo.fileName.substringAfterLast('.', "FILE").uppercase(Locale.US).take(6)
            return@withContext Result.success(
                VideoMetadata(
                    url = directInfo.url,
                    title = directInfo.fileName,
                    uploader = if (directInfo.supportsRanges) "Direct File • 6× Parallel" else "Direct File",
                    durationSeconds = 0L,
                    thumbnailUrl = "",
                    options = listOf(
                        VideoQualityOption(
                            height = 0,
                            label = extLabel,
                            estimatedSizeBytes = directInfo.contentLength,
                            formatSelector = "direct_file",
                            codecSummary = directInfo.mimeType,
                            videoUrl = directInfo.url,
                            audioUrl = null,
                            videoBytes = directInfo.contentLength,
                            audioBytes = 0L,
                        ),
                    ),
                ),
            )
        }

        // 4. Lightweight HTML / OpenGraph / Instagram Embed / Reddit JSON extraction
        val web = WebMediaExtractor.extractFromPage(url)
        if (web != null && web.mediaUrls.isNotEmpty()) {
            val built = buildWebMetadata(
                sourceUrl = url,
                title = web.title,
                uploader = web.uploader,
                thumbnailUrl = web.thumbnailUrl,
                durationSeconds = web.durationSeconds,
                mediaUrls = web.mediaUrls,
                referer = url,
                cookie = cookie,
            )
            return@withContext Result.success(built)
        }

        // 5. Fully automatic background headless WebView sniff (zero user interaction required)
        onUpdatingExtractor()
        val sniffed = HeadlessWebSniffer.sniff(appContext, url, timeoutMs = 10_000L)
        if (sniffed != null && sniffed.mediaUrls.isNotEmpty()) {
            val built = buildWebMetadata(
                sourceUrl = url,
                title = sniffed.title.ifBlank { "Web Media" },
                uploader = "Auto-Detected",
                thumbnailUrl = "",
                durationSeconds = 0L,
                mediaUrls = sniffed.mediaUrls,
                referer = sniffed.referer,
                cookie = sniffed.cookie.ifBlank { cookie },
            )
            return@withContext Result.success(built)
        }

        // 6. Final fallback only if page requires login/CAPTCHA/DRM or timed out
        Result.failure(
            NeedsBrowserScanException(
                "Could not detect media automatically (may require login or CAPTCHA). Tap \"Scan Page\" to open it manually.",
            ),
        )
    }

    private suspend fun buildWebMetadata(
        sourceUrl: String,
        title: String,
        uploader: String,
        thumbnailUrl: String,
        durationSeconds: Long,
        mediaUrls: List<String>,
        referer: String?,
        cookie: String?,
    ): VideoMetadata {
        val primary = mediaUrls.first()
        if (HlsDownloader.looksLikeHlsUrl(primary)) {
            val hls = HlsDownloader.probeHls(primary, referer = referer, cookie = cookie)
            if (hls != null && hls.variants.isNotEmpty()) {
                val hlsMeta = buildHlsMetadata(hls, sourceUrl)
                return hlsMeta.copy(
                    title = title.ifBlank { hlsMeta.title },
                    uploader = "$uploader • HLS",
                    thumbnailUrl = thumbnailUrl,
                    durationSeconds = if (durationSeconds > 0L) durationSeconds else hlsMeta.durationSeconds,
                )
            }
        }

        val options = mediaUrls.take(6).mapIndexed { index, mediaUrl ->
            val ext = mediaUrl.substringBefore('?').substringBefore('#')
                .substringAfterLast('.', "MP4").uppercase(Locale.US).take(5)
            val isAudio = ext in setOf("MP3", "M4A", "OGG", "OPUS", "FLAC", "WAV", "AAC")
            val isHls = ext == "M3U8"
            val probedSize = if (!isHls && index == 0) {
                UniversalDownloader.probeDirectFile(mediaUrl)?.contentLength ?: 0L
            } else {
                0L
            }
            VideoQualityOption(
                height = if (isAudio) 0 else (1080 - index).coerceAtLeast(360),
                label = when {
                    isAudio -> "Audio"
                    isHls -> "HLS"
                    mediaUrls.size == 1 -> ext
                    else -> "Stream ${index + 1}"
                },
                estimatedSizeBytes = probedSize,
                formatSelector = when {
                    isHls -> "hls_stream"
                    isAudio -> "web_audio_$index"
                    else -> "web_video_$index"
                },
                codecSummary = if (isHls) "HLS Playlist" else ext,
                videoUrl = mediaUrl,
                audioUrl = null,
                videoBytes = probedSize,
                audioBytes = 0L,
            )
        }
        return VideoMetadata(
            url = sourceUrl,
            title = title,
            uploader = "$uploader • Web",
            durationSeconds = durationSeconds,
            thumbnailUrl = thumbnailUrl,
            options = options,
        )
    }

    private fun buildHlsMetadata(
        hls: com.example.data.extractor.HlsProbeResult,
        sourceUrl: String,
    ): VideoMetadata {
        val options = hls.variants.mapIndexed { idx, v ->
            val estBytes = if (hls.durationSeconds > 0L && v.bandwidth > 0L) {
                (v.bandwidth / 8L) * hls.durationSeconds
            } else {
                0L
            }
            val label = if (v.height > 0) "${v.height}p" else if (hls.variants.size == 1) "Best" else "Q${idx + 1}"
            val kbps = if (v.bandwidth > 0L) "${v.bandwidth / 1000L} kbps" else "HLS"
            val fpsPart = if (v.frameRate >= 50) " ${v.frameRate}fps" else ""
            val codecLabel = when {
                v.codecs.contains("avc1", true) -> "H.264$fpsPart"
                v.codecs.contains("av01", true) -> "AV1$fpsPart"
                v.codecs.contains("hvc1", true) || v.codecs.contains("hev1", true) -> "HEVC$fpsPart"
                else -> "HLS$fpsPart • $kbps"
            }
            VideoQualityOption(
                height = if (v.height > 0) v.height else 720,
                label = label,
                estimatedSizeBytes = estBytes,
                formatSelector = "hls_${if (v.height > 0) v.height else idx}",
                codecSummary = codecLabel,
                videoUrl = v.url,
                audioUrl = null,
                videoBytes = estBytes,
                audioBytes = 0L,
            )
        }
        return VideoMetadata(
            url = sourceUrl,
            title = hls.title,
            uploader = "HLS Stream • 6× Parallel",
            durationSeconds = hls.durationSeconds,
            thumbnailUrl = "",
            options = options,
        )
    }

    private fun detectNewPipeService(url: String): StreamingService? {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains("youtube.com/") || lower.contains("youtu.be/") -> ServiceList.YouTube
            lower.contains("soundcloud.com/") -> ServiceList.SoundCloud
            lower.contains("bandcamp.com/") -> ServiceList.Bandcamp
            lower.contains("media.ccc.de/") -> ServiceList.MediaCCC
            else -> null
        }
    }
}
