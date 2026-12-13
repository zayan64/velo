package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.data.extractor.FormatParser
import com.example.data.extractor.VideoMetadata
import com.example.data.extractor.VideoQualityOption
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class YoutubeDlRepository(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    suspend fun extractMetadata(url: String): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(url)
        if (videoId != null) {
            val fast = fetchViaInnerTube(videoId, url)
            if (fast.isSuccess) return@withContext fast
        }
        fetchViaYtDlp(url)
    }

    private fun extractVideoId(url: String): String? {
        val patterns = listOf(
            Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?v=|shorts/|embed/|v/))([A-Za-z0-9_-]{11})"""),
            Regex("""[?&]v=([A-Za-z0-9_-]{11})""")
        )
        for (p in patterns) {
            p.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    private fun fetchViaInnerTube(videoId: String, originalUrl: String): Result<VideoMetadata> {
        return try {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "ANDROID")
                        put("clientVersion", "19.29.37")
                        put("androidSdkVersion", 34)
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
            }.toString()

            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip")
                .header("X-YouTube-Client-Name", "3")
                .header("X-YouTube-Client-Version", "19.29.37")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Result.failure(Exception("HTTP ${resp.code}"))
                val body = resp.body?.string() ?: return Result.failure(Exception("Empty body"))
                val root = JSONObject(body)
                val status = root.optJSONObject("playabilityStatus")?.optString("status")
                if (status != "OK") return Result.failure(Exception("Playability: $status"))

                val details = root.getJSONObject("videoDetails")
                val title = details.optString("title", "YouTube Video")
                val author = details.optString("author", "YouTube")
                val durationSec = details.optString("lengthSeconds", "0").toLongOrNull() ?: 0L
                val thumbs = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
                    thumbs.getJSONObject(thumbs.length() - 1).optString("url")
                } else {
                    "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                }

                val streaming = root.optJSONObject("streamingData")
                    ?: return Result.failure(Exception("No streamingData"))

                val allFormats = mutableListOf<JSONObject>()
                streaming.optJSONArray("formats")?.let { arr ->
                    for (i in 0 until arr.length()) allFormats.add(arr.getJSONObject(i))
                }
                streaming.optJSONArray("adaptiveFormats")?.let { arr ->
                    for (i in 0 until arr.length()) allFormats.add(arr.getJSONObject(i))
                }

                val bestAudioBytes = allFormats
                    .filter { it.optString("mimeType").startsWith("audio/") }
                    .maxOfOrNull { it.optString("contentLength", "0").toLongOrNull() ?: 0L } ?: 0L

                val options = listOf(360, 480, 720).mapNotNull { targetH ->
                    val progressive = allFormats.firstOrNull {
                        val mime = it.optString("mimeType")
                        it.optInt("height") == targetH && mime.contains("video/mp4") && mime.contains("mp4a")
                    }
                    val adaptive = allFormats.filter {
                        it.optInt("height") == targetH && it.optString("mimeType").startsWith("video/mp4")
                    }.maxByOrNull { it.optInt("bitrate") }

                    val chosen = progressive ?: adaptive
                    if (chosen != null) {
                        val vBytes = chosen.optString("contentLength", "0").toLongOrNull() ?: 0L
                        val totalBytes = if (progressive != null) vBytes else (vBytes + bestAudioBytes)
                        VideoQualityOption(
                            label = "${targetH}p",
                            height = targetH,
                            formatId = "bestvideo[height<=${targetH}][ext=mp4]+bestaudio[ext=m4a]/best[height<=${targetH}][ext=mp4]/best[height<=${targetH}]",
                            estimatedSizeBytes = totalBytes,
                            codecLabel = "H.264 + AAC"
                        )
                    } else null
                }

                if (options.isEmpty()) return Result.failure(Exception("No MP4 options parsed"))

                Result.success(
                    VideoMetadata(
                        id = videoId,
                        url = originalUrl,
                        title = title,
                        uploader = author,
                        durationSeconds = durationSec,
                        thumbnailUrl = thumbUrl,
                        options = options
                    )
                )
            }
        } catch (e: Exception) {
            Log.w("YoutubeDlRepo", "Fast InnerTube fetch failed, falling back to yt-dlp", e)
            Result.failure(e)
        }
    }

    private fun fetchViaYtDlp(url: String): Result<VideoMetadata> {
        return try {
            val request = YoutubeDLRequest(url).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--skip-download")
                addOption("--extractor-args", "youtube:player_client=android,web")
            }
            val response = YoutubeDL.getInstance().execute(request, null, null)
            val parsed = FormatParser.parseJson(response.out, url)
            Result.success(parsed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
