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
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.Locale

class YoutubeDlRepository(private val appContext: Context) {

    private data class ParsedFormat(
        val formatId: String,
        val ext: String,
        val height: Int,
        val fps: Int,
        val vcodec: String,
        val acodec: String,
        val sizeBytes: Long,
        val tbr: Double,
        val abr: Double,
    ) {
        val hasVideo: Boolean get() = vcodec.isNotBlank() && vcodec != "none" && height > 0
        val hasAudio: Boolean get() = acodec.isNotBlank() && acodec != "none"
        val isVideoOnly: Boolean get() = hasVideo && !hasAudio
        val isAudioOnly: Boolean get() = !hasVideo && hasAudio
        val isH264: Boolean get() = vcodec.lowercase(Locale.US).startsWith("avc")
        val isAv1: Boolean get() = vcodec.lowercase(Locale.US).startsWith("av01")
        val isVp9: Boolean get() = vcodec.lowercase(Locale.US).startsWith("vp9") ||
            vcodec.lowercase(Locale.US).startsWith("vp09")
        val isCompact: Boolean get() = isAv1 || isVp9
    }

    suspend fun fetchVideoMetadata(
        rawUrl: String,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("URL cannot be empty"))
        }

        // 1. Fast pure-Kotlin NewPipeExtractor path for supported services (YT, SoundCloud, Bandcamp, MediaCCC)
        val newPipeService = detectNewPipeService(url)
        if (newPipeService != null) {
            val npResult = runCatching {
                val streamInfo = StreamInfo.getInfo(newPipeService, url)
                FormatParser.fromStreamInfo(url, streamInfo)
            }
            if (npResult.isSuccess && npResult.getOrNull()?.options?.isNotEmpty() == true) {
                return@withContext npResult
            }
            // If NewPipe fails (e.g. YouTube rotation), automatically fall back to yt-dlp below.
        }

        // 2. Direct HTTP file probe (MP4, MP3, PDF, ZIP, APK, images, docs, etc.) — fastest zero-Python path.
        val directInfo = UniversalDownloader.probeDirectFile(url)
        if (directInfo != null && newPipeService == null) {
            val extLabel = directInfo.fileName.substringAfterLast('.', "FILE").uppercase(Locale.US).take(6)
            return@withContext Result.success(
                VideoMetadata(
                    url = directInfo.url,
                    title = directInfo.fileName,
                    uploader = if (directInfo.supportsRanges) "Direct File • 6x Parallel" else "Direct File",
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

        // 3. Universal yt-dlp path for 1,000+ social/video/audio sites with real per-format resolution & size parsing.
        try {
            val app = appContext.applicationContext as VeloApp
            if (!app.isYoutubeDlReady) {
                onUpdatingExtractor()
                if (!app.ensureYoutubeDlInitialized()) {
                    return@withContext Result.failure(IllegalStateException("yt-dlp engine failed to initialize"))
                }
            }

            val req = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
            }
            val response = YoutubeDL.getInstance().execute(req)
            val rawJson = response.out.trim()
            if (rawJson.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Empty response from yt-dlp"))
            }

            val json = JSONObject(rawJson)
            val title = json.optString("title").takeIf { it.isNotBlank() } ?: "Media"
            val extractor = json.optString("extractor_key").ifBlank { "Web" }
            val rawUploader = json.optString("uploader").ifBlank { json.optString("channel") }
            val uploader = if (rawUploader.isNotBlank()) "$rawUploader • $extractor" else extractor
            val duration = json.optDouble("duration", 0.0).toLong().coerceAtLeast(0L)
            val thumb = json.optString("thumbnail").orEmpty()

            val formatsArray = json.optJSONArray("formats") ?: JSONArray()
            val options = buildOptionsFromFormatsJson(url, formatsArray, duration)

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

    private fun buildOptionsFromFormatsJson(
        sourceUrl: String,
        formatsArray: JSONArray,
        durationSeconds: Long,
    ): List<VideoQualityOption> {
        val parsed = mutableListOf<ParsedFormat>()
        for (i in 0 until formatsArray.length()) {
            val f = formatsArray.optJSONObject(i) ?: continue
            val formatId = f.optString("format_id").trim()
            if (formatId.isBlank()) continue
            val ext = f.optString("ext").lowercase(Locale.US)
            val height = f.optInt("height", 0).coerceAtLeast(0)
            val fps = f.optDouble("fps", 0.0).toInt().coerceAtLeast(0)
            val vcodec = f.optString("vcodec", "none")
            val acodec = f.optString("acodec", "none")
            val tbr = f.optDouble("tbr", 0.0).coerceAtLeast(0.0)
            val abr = f.optDouble("abr", 0.0).coerceAtLeast(0.0)
            val exactSize = f.optLong("filesize", 0L).coerceAtLeast(0L)
            val approxSize = f.optLong("filesize_approx", 0L).coerceAtLeast(0L)
            val sizeBytes = when {
                exactSize > 0L -> exactSize
                approxSize > 0L -> approxSize
                durationSeconds > 0L && tbr > 0.0 -> ((tbr * 1000.0 / 8.0) * durationSeconds).toLong()
                durationSeconds > 0L && abr > 0.0 -> ((abr * 1000.0 / 8.0) * durationSeconds).toLong()
                else -> 0L
            }
            parsed.add(
                ParsedFormat(
                    formatId = formatId,
                    ext = ext,
                    height = height,
                    fps = fps,
                    vcodec = vcodec,
                    acodec = acodec,
                    sizeBytes = sizeBytes,
                    tbr = tbr,
                    abr = abr,
                ),
            )
        }

        val audioOnlyFormats = parsed.filter { it.isAudioOnly }
        val bestAudio = audioOnlyFormats.maxWithOrNull(
            compareBy<ParsedFormat> {
                when (it.ext) {
                    "m4a", "mp4" -> 3
                    "opus", "webm" -> 2
                    else -> 1
                }
            }.thenBy { it.abr }.thenBy { it.tbr },
        )
        val bestAudioBytes = bestAudio?.sizeBytes ?: 0L

        val videoFormats = parsed.filter { it.hasVideo && it.height >= 144 }
        val heights = videoFormats.map { it.height }.distinct().sorted()
        val options = mutableListOf<VideoQualityOption>()

        for (h in heights) {
            val atHeight = videoFormats.filter { it.height == h }

            // Standard / universal stream (prefer H.264/MP4, else best non-compact, else highest bitrate)
            val standard = atHeight
                .filter { !it.isCompact }
                .maxWithOrNull(
                    compareBy<ParsedFormat> { if (it.isH264) 3 else 1 }
                        .thenBy { if (it.ext == "mp4") 2 else 1 }
                        .thenBy { if (!it.isVideoOnly) 1 else 0 }
                        .thenBy { it.fps }
                        .thenBy { it.tbr },
                ) ?: atHeight.maxWithOrNull(
                compareBy<ParsedFormat> { if (it.ext == "mp4") 2 else 1 }
                    .thenBy { if (!it.isVideoOnly) 1 else 0 }
                    .thenBy { it.fps }
                    .thenBy { it.tbr },
            )

            if (standard != null) {
                val totalBytes = if (standard.isVideoOnly && bestAudioBytes > 0L && standard.sizeBytes > 0L) {
                    standard.sizeBytes + bestAudioBytes
                } else {
                    standard.sizeBytes
                }
                val selector = if (standard.isVideoOnly) {
                    val audioPart = bestAudio?.formatId ?: "bestaudio"
                    "ytdlp_v:${standard.formatId}+$audioPart/${standard.formatId}+bestaudio/best[height<=$h]/best"
                } else {
                    "ytdlp_v:${standard.formatId}"
                }
                options.add(
                    VideoQualityOption(
                        height = h,
                        label = "${h}p",
                        estimatedSizeBytes = totalBytes,
                        formatSelector = selector,
                        codecSummary = buildVideoCodecLabel(standard),
                        videoUrl = sourceUrl,
                        audioUrl = null,
                        videoBytes = standard.sizeBytes,
                        audioBytes = if (standard.isVideoOnly) bestAudioBytes else 0L,
                    ),
                )
            }

            // Compact stream (AV1 or VP9 when distinctly different from standard at this resolution)
            val compact = atHeight
                .filter { it.isCompact && it.formatId != standard?.formatId }
                .maxWithOrNull(
                    compareBy<ParsedFormat> { if (it.isAv1) 2 else 1 }
                        .thenBy { it.fps }
                        .thenBy { it.tbr },
                )

            if (compact != null) {
                val totalBytes = if (compact.isVideoOnly && bestAudioBytes > 0L && compact.sizeBytes > 0L) {
                    compact.sizeBytes + bestAudioBytes
                } else {
                    compact.sizeBytes
                }
                val selector = if (compact.isVideoOnly) {
                    val audioPart = bestAudio?.formatId ?: "bestaudio"
                    "ytdlp_c:${compact.formatId}+$audioPart/${compact.formatId}+bestaudio/best[height<=$h]/best"
                } else {
                    "ytdlp_c:${compact.formatId}"
                }
                options.add(
                    VideoQualityOption(
                        height = h,
                        label = "${h}p",
                        estimatedSizeBytes = totalBytes,
                        formatSelector = selector,
                        codecSummary = buildVideoCodecLabel(compact),
                        videoUrl = sourceUrl,
                        audioUrl = null,
                        videoBytes = compact.sizeBytes,
                        audioBytes = if (compact.isVideoOnly) bestAudioBytes else 0L,
                    ),
                )
            }
        }

        // Audio-only options (best real audio stream, preferring M4A; plus fallback if none exposed)
        if (bestAudio != null) {
            val extLabel = bestAudio.ext.uppercase(Locale.US).ifBlank { "AUDIO" }
            val kbps = if (bestAudio.abr >= 1.0) " • ${bestAudio.abr.toInt()} kbps" else ""
            options.add(
                VideoQualityOption(
                    height = 0,
                    label = "Audio",
                    estimatedSizeBytes = bestAudio.sizeBytes,
                    formatSelector = "ytdlp_audio:${bestAudio.formatId}/bestaudio[ext=m4a]/bestaudio",
                    codecSummary = "$extLabel$kbps",
                    videoUrl = sourceUrl,
                    audioUrl = null,
                    videoBytes = bestAudio.sizeBytes,
                    audioBytes = 0L,
                ),
            )
        } else {
            options.add(
                VideoQualityOption(
                    height = 0,
                    label = "Audio",
                    estimatedSizeBytes = 0L,
                    formatSelector = "ytdlp_audio:bestaudio[ext=m4a]/bestaudio",
                    codecSummary = "Best Audio",
                    videoUrl = sourceUrl,
                    audioUrl = null,
                    videoBytes = 0L,
                    audioBytes = 0L,
                ),
            )
        }

        // Fallback only when the extractor returned no usable video heights at all
        if (options.none { it.height > 0 }) {
            options.add(
                0,
                VideoQualityOption(
                    height = 1080,
                    label = "Best",
                    estimatedSizeBytes = 0L,
                    formatSelector = "ytdlp_v:bestvideo+bestaudio/best",
                    codecSummary = "Auto • Best Quality",
                    videoUrl = sourceUrl,
                    audioUrl = null,
                    videoBytes = 0L,
                    audioBytes = 0L,
                ),
            )
        }

        return options
    }

    private fun buildVideoCodecLabel(format: ParsedFormat): String {
        val codec = when {
            format.isH264 -> "H.264"
            format.isAv1 -> "AV1"
            format.isVp9 -> "VP9"
            format.vcodec.startsWith("hev", ignoreCase = true) ||
                format.vcodec.startsWith("hvc", ignoreCase = true) -> "HEVC"
            else -> format.ext.uppercase(Locale.US).ifBlank { "VIDEO" }
        }
        val fpsPart = if (format.fps >= 50) " ${format.fps}fps" else ""
        val audioPart = if (format.isVideoOnly) " + Audio" else ""
        return "$codec$fpsPart$audioPart"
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
