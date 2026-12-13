package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.VeloApp
import com.example.data.extractor.FormatParser
import com.example.data.extractor.StreamFormatInfo
import com.example.data.extractor.VideoMetadata
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class YoutubeDlRepository(
    private val context: Context,
) {
    private val prefs by lazy {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val updateMutex = Mutex()

    suspend fun silentlyUpdateIfStale(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        updateMutex.withLock {
            val app = context.applicationContext as? VeloApp
            if (app != null && !app.ensureEngineInitialized(context)) {
                return@withLock false
            }
            val now = System.currentTimeMillis()
            val lastCheck = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
            if (!force && (now - lastCheck) < UPDATE_INTERVAL_MILLIS) {
                return@withLock false
            }

            return@withLock try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context.applicationContext,
                    YoutubeDL.UpdateChannel.STABLE,
                )
                prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, now).apply()
                Log.d(TAG, "yt-dlp silent update status: $status")
                true
            } catch (e: Exception) {
                Log.w(TAG, "Silent yt-dlp update failed", e)
                false
            }
        }
    }

    suspend fun fetchVideoMetadata(
        rawUrl: String,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("URL cannot be empty"))
        }

        // Fast path: sub-second YouTube InnerTube API lookup without spawning Python
        val videoId = extractYouTubeVideoId(url)
        if (videoId != null) {
            val fastResult = fetchViaInnerTube(videoId, url)
            if (fastResult.isSuccess) {
                return@withContext fastResult
            }
            Log.d(TAG, "InnerTube fast fetch fallback to yt-dlp: ${fastResult.exceptionOrNull()?.message}")
        }

        val app = context.applicationContext as? VeloApp
        if (app != null && !app.ensureEngineInitialized(context)) {
            return@withContext Result.failure(IllegalStateException("Video engine failed to initialize"))
        }

        try {
            val metadata = executeGetInfo(url)
            Result.success(metadata)
        } catch (firstError: Exception) {
            Log.w(TAG, "Initial fetch failed; updating extractor and retrying", firstError)
            onUpdatingExtractor()
            silentlyUpdateIfStale(force = true)
            try {
                val retriedMetadata = executeGetInfo(url)
                Result.success(retriedMetadata)
            } catch (retryError: Exception) {
                Result.failure(retryError)
            }
        }
    }

    private fun extractYouTubeVideoId(url: String): String? {
        val patterns = listOf(
            Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?v=|shorts/|live/|embed/|v/))([A-Za-z0-9_-]{11})"""),
            Regex("""[?&]v=([A-Za-z0-9_-]{11})"""),
        )
        for (pattern in patterns) {
            pattern.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    private fun fetchViaInnerTube(videoId: String, originalUrl: String): Result<VideoMetadata> {
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put(
                    "context",
                    JSONObject().apply {
                        put(
                            "client",
                            JSONObject().apply {
                                put("clientName", "ANDROID")
                                put("clientVersion", "19.29.37")
                                put("androidSdkVersion", 34)
                                put("hl", "en")
                                put("gl", "US")
                            },
                        )
                    },
                )
            }.toString()

            conn = (URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip")
                setRequestProperty("X-YouTube-Client-Name", "3")
                setRequestProperty("X-YouTube-Client-Version", "19.29.37")
            }

            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode !in 200..299) {
                return Result.failure(IllegalStateException("HTTP ${conn.responseCode}"))
            }

            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(body)
            val status = root.optJSONObject("playabilityStatus")?.optString("status")
            if (status != "OK") {
                return Result.failure(IllegalStateException("Playability: $status"))
            }

            val details = root.optJSONObject("videoDetails")
                ?: return Result.failure(IllegalStateException("Missing videoDetails"))
            val title = details.optString("title").ifBlank { "Untitled Video" }
            val uploader = details.optString("author")
            val durationSeconds = details.optString("lengthSeconds", "0").toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val thumbs = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            val thumbnailUrl = if (thumbs != null && thumbs.length() > 0) {
                thumbs.getJSONObject(thumbs.length() - 1).optString("url")
            } else {
                "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            }

            val streamingData = root.optJSONObject("streamingData")
                ?: return Result.failure(IllegalStateException("Missing streamingData"))

            val streamFormats = mutableListOf<StreamFormatInfo>()
            fun parseArray(arrName: String) {
                val arr = streamingData.optJSONArray(arrName) ?: return
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val mimeType = item.optString("mimeType")
                    val ext = mimeType.substringAfter("/", "").substringBefore(";").trim().ifBlank { null }
                    val codecsPart = mimeType.substringAfter("codecs=\"", "").substringBefore("\"")
                    val codecList = codecsPart.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val isAudio = mimeType.startsWith("audio/", ignoreCase = true)
                    val isVideo = mimeType.startsWith("video/", ignoreCase = true)

                    val vcodec = when {
                        isVideo && codecList.isNotEmpty() -> codecList[0]
                        isVideo -> "avc1"
                        else -> "none"
                    }
                    val acodec = when {
                        isAudio && codecList.isNotEmpty() -> codecList[0]
                        isVideo && codecList.size >= 2 -> codecList[1]
                        isAudio -> "mp4a"
                        else -> "none"
                    }

                    val contentLength = item.optString("contentLength", "0").toLongOrNull() ?: 0L
                    val bitrateKbps = item.optDouble("bitrate", 0.0) / 1000.0
                    val approxBytes = if (contentLength > 0L) {
                        contentLength
                    } else if (durationSeconds > 0L && bitrateKbps > 0.0) {
                        ((bitrateKbps * 1000.0 / 8.0) * durationSeconds).toLong()
                    } else {
                        0L
                    }

                    streamFormats.add(
                        StreamFormatInfo(
                            formatId = item.optInt("itag", 0).toString(),
                            ext = ext,
                            height = item.optInt("height", 0),
                            width = item.optInt("width", 0),
                            vcodec = vcodec,
                            acodec = acodec,
                            fileSize = contentLength,
                            fileSizeApproximate = approxBytes,
                            tbr = bitrateKbps,
                            abr = if (isAudio) bitrateKbps else 0.0,
                            fps = item.optDouble("fps", 0.0),
                        ),
                    )
                }
            }

            parseArray("formats")
            parseArray("adaptiveFormats")

            val options = FormatParser.parseFormats(streamFormats)
            if (options.isEmpty()) {
                return Result.failure(IllegalStateException("No matching 360p/480p/720p formats"))
            }

            Result.success(
                VideoMetadata(
                    url = originalUrl,
                    title = title,
                    uploader = uploader,
                    durationSeconds = durationSeconds,
                    thumbnailUrl = thumbnailUrl,
                    options = options,
                ),
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun executeGetInfo(url: String): VideoMetadata {
        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--skip-download")
        }
        val info = YoutubeDL.getInstance().getInfo(request)
        return FormatParser.parse(url, info)
    }

    companion object {
        private const val TAG = "YoutubeDlRepository"
        private const val PREFS_NAME = "velo_extractor_prefs"
        private const val KEY_LAST_UPDATE_CHECK = "last_ytdlp_update_ms"
        private const val UPDATE_INTERVAL_MILLIS = 24L * 60L * 60L * 1000L
    }
}
