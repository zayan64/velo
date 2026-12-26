package com.example.data.repository

import android.content.Context
import com.example.VeloApp
import com.example.data.extractor.FormatParser
import com.example.data.extractor.UniversalDownloader
import com.example.data.extractor.VideoMetadata
import com.example.data.extractor.VideoQualityOption
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.Locale

class YoutubeDlRepository(private val appContext: Context) {
    suspend fun fetchVideoMetadata(
        rawUrl: String,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("URL cannot be empty"))
        }

        // 1. Fast pure-Kotlin NewPipeExtractor path for supported services (YT, SoundCloud, Bandcamp, PeerTube)
        val newPipeService = detectNewPipeService(url)
        if (newPipeService != null) {
            val npResult = runCatching {
                val streamInfo = StreamInfo.getInfo(newPipeService, url)
                FormatParser.fromStreamInfo(url, streamInfo)
            }
            if (npResult.isSuccess && npResult.getOrNull()?.options?.isNotEmpty() == true) {
                return@withContext npResult
            }
            // If NewPipe fails (e.g. YouTube rotation), automatically fall back to yt-dlp below!
        }

        // 2. Direct HTTP file probe (MP4, MP3, PDF, ZIP, APK, images, docs, etc.) — fastest zero-Python path!
        val directInfo = UniversalDownloader.probeDirectFile(url)
        if (directInfo != null && newPipeService == null) {
            val extLabel = directInfo.fileName.substringAfterLast('.', "FILE").uppercase(Locale.US).take(6)
            return@withContext Result.success(
                VideoMetadata(
                    url = directInfo.url,
                    title = directInfo.fileName,
                    uploader = if (directInfo.supportsRanges) "Direct File • Parallel" else "Direct File",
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

        // 3. Universal yt-dlp fallback for 1,000+ social/video/audio sites (IG, TikTok, X, Reddit, FB, Twitch, Vimeo, etc.)
        try {
            val app = appContext.applicationContext as VeloApp
            if (!app.isYoutubeDlReady) {
                onUpdatingExtractor()
                if (!app.ensureYoutubeDlInitialized()) {
                    return@withContext Result.failure(IllegalStateException("yt-dlp engine failed to initialize"))
                }
            }

            val req = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
            }
            val info = YoutubeDL.getInstance().getInfo(req)
            val title = info.title?.takeIf { it.isNotBlank() } ?: "Media"
            val uploader = info.uploader?.takeIf { it.isNotBlank() } ?: info.extractorKey.orEmpty().ifBlank { "Web" }
            val duration = info.duration.toLong().coerceAtLeast(0L)
            val thumb = info.thumbnail.orEmpty()

            val options = listOf(
                VideoQualityOption(
                    height = 1080,
                    label = "Best",
                    estimatedSizeBytes = 0L,
                    formatSelector = "ytdlp:bestvideo[height<=1080]+bestaudio/best[height<=1080]/best",
                    codecSummary = "yt-dlp • up to 1080p",
                    videoUrl = url,
                    audioUrl = null,
                    videoBytes = 0L,
                    audioBytes = 0L,
                ),
                VideoQualityOption(
                    height = 720,
                    label = "720p",
                    estimatedSizeBytes = 0L,
                    formatSelector = "ytdlp:bestvideo[height<=720]+bestaudio/best[height<=720]/best",
                    codecSummary = "yt-dlp • 720p",
                    videoUrl = url,
                    audioUrl = null,
                    videoBytes = 0L,
                    audioBytes = 0L,
                ),
                VideoQualityOption(
                    height = 480,
                    label = "480p",
                    estimatedSizeBytes = 0L,
                    formatSelector = "ytdlp:bestvideo[height<=480]+bestaudio/best[height<=480]/best",
                    codecSummary = "yt-dlp • 480p",
                    videoUrl = url,
                    audioUrl = null,
                    videoBytes = 0L,
                    audioBytes = 0L,
                ),
                VideoQualityOption(
                    height = 0,
                    label = "Audio",
                    estimatedSizeBytes = 0L,
                    formatSelector = "ytdlp:bestaudio[ext=m4a]/bestaudio",
                    codecSummary = "yt-dlp • Audio Only",
                    videoUrl = url,
                    audioUrl = null,
                    videoBytes = 0L,
                    audioBytes = 0L,
                ),
            )

            Result.success(
                VideoMetadata(
                    url = url,
                    title = title,
                    uploader = uploader,
                    durationSeconds = duration,
                    thumbnailUrl = thumb,
                    options = options,
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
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
