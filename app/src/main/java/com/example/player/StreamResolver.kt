package com.example.player

import com.example.data.extractor.FormatParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.data.network.VeloHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.UUID
import java.util.concurrent.TimeUnit

class StreamResolver {
    private val expireRegex = Regex("""[?&]expire=(\d+)""")
    private val groupTitleRegex = Regex("group-title=\"([^\"]*)\"")
    private val httpClient = VeloHttpClient.base.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, ResolvedStream>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedStream>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    suspend fun fetchPlaylist(playlistUrl: String): Result<List<StreamSource>> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(playlistUrl.trim())
                .header("User-Agent", "Velo/2.9 (Android)")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Playlist request failed (HTTP ${response.code})"),
                    )
                }
                val body = response.body?.string().orEmpty()
                val channels = parseM3u(body)
                if (channels.isEmpty()) {
                    Result.failure(IllegalStateException("No playable channels found in this M3U playlist"))
                } else {
                    Result.success(channels)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseM3u(content: String): List<StreamSource> {
        val result = ArrayList<StreamSource>(256)
        var pendingTitle = ""
        var pendingGroup = ""
        val pendingHeaders = mutableMapOf<String, String>()

        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    pendingGroup = groupTitleRegex.find(line)?.groupValues?.getOrNull(1).orEmpty().trim()
                    pendingTitle = line.substringAfterLast(",").trim()
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true) -> {
                    val ua = line.substringAfter("=").trim()
                    if (ua.isNotEmpty()) pendingHeaders["User-Agent"] = ua
                }
                line.startsWith("#EXTVLCOPT:http-referrer=", ignoreCase = true) ||
                    line.startsWith("#EXTVLCOPT:http-referer=", ignoreCase = true) -> {
                    val ref = line.substringAfter("=").trim()
                    if (ref.isNotEmpty()) pendingHeaders["Referer"] = ref
                }
                line.startsWith("#") -> Unit
                line.startsWith("http://", ignoreCase = true) ||
                    line.startsWith("https://", ignoreCase = true) ||
                    line.startsWith("rtsp://", ignoreCase = true) ||
                    line.startsWith("rtmp://", ignoreCase = true) -> {
                    val type = detectStreamType(line)
                    if (type != StreamType.PLAYLIST) {
                        val title = pendingTitle.ifBlank { deriveStreamLabel(line) }
                        result.add(
                            StreamSource(
                                id = UUID.randomUUID().toString(),
                                title = title.take(80),
                                url = line,
                                type = type,
                                isLive = true,
                                group = pendingGroup,
                                headers = pendingHeaders.toMap(),
                            ),
                        )
                    }
                    pendingTitle = ""
                    pendingGroup = ""
                    pendingHeaders.clear()
                    if (result.size >= MAX_PLAYLIST_CHANNELS) break
                }
            }
        }
        return result
    }

    suspend fun resolve(source: StreamSource, forceRefresh: Boolean = false): Result<ResolvedStream> {
        val url = source.url.trim()
        if (url.isBlank()) {
            return Result.failure(IllegalArgumentException("Stream URL cannot be empty"))
        }

        if (source.type != StreamType.YOUTUBE) {
            return Result.success(
                ResolvedStream(
                    source = source,
                    videoUrl = url,
                    audioUrl = null,
                    mediaType = source.type,
                    isLive = source.isLive,
                    resolvedTitle = source.title,
                    expiresAtMs = Long.MAX_VALUE,
                ),
            )
        }

        if (!forceRefresh) {
            getCached(url)?.let { return Result.success(it) }
        }

        return withContext(Dispatchers.IO) {
            try {
                val info = StreamInfo.getInfo(ServiceList.YouTube, url)
                val title = info.name.orEmpty().ifBlank { source.title }
                val hlsUrl = info.hlsUrl?.takeIf { it.isNotBlank() }
                val isActuallyLive = info.duration <= 0L

                val resolved = if (isActuallyLive && hlsUrl != null) {
                    ResolvedStream(
                        source = source.copy(title = title, isLive = true),
                        videoUrl = hlsUrl,
                        audioUrl = null,
                        mediaType = StreamType.HLS,
                        isLive = true,
                        resolvedTitle = title,
                        expiresAtMs = parseExpiryMs(hlsUrl),
                    )
                } else {
                    val metadata = FormatParser.fromStreamInfo(url, info)
                    val best = metadata.options
                        .filter { it.formatSelector.startsWith("h264_") }
                        .maxByOrNull { it.height }
                        ?: metadata.options.filter { !it.formatSelector.startsWith("audio_") }.maxByOrNull { it.height }
                        ?: metadata.options.firstOrNull()
                        ?: throw IllegalStateException("No playable stream found for this YouTube link")

                    val videoExpiry = parseExpiryMs(best.videoUrl)
                    val audioExpiry = best.audioUrl?.let { parseExpiryMs(it) } ?: Long.MAX_VALUE
                    ResolvedStream(
                        source = source.copy(title = title, isLive = false),
                        videoUrl = best.videoUrl,
                        audioUrl = best.audioUrl,
                        mediaType = StreamType.DIRECT,
                        isLive = false,
                        resolvedTitle = title,
                        expiresAtMs = minOf(videoExpiry, audioExpiry),
                    )
                }

                putCached(url, resolved)
                Result.success(resolved)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    fun getCached(url: String): ResolvedStream? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val entry = cache[url] ?: return null
            if (entry.expiresAtMs - EXPIRY_SAFETY_MARGIN_MS <= now) {
                cache.remove(url)
                return null
            }
            return entry
        }
    }

    private fun putCached(url: String, resolved: ResolvedStream) {
        synchronized(cacheLock) {
            cache[url] = resolved
        }
    }

    private fun parseExpiryMs(url: String): Long {
        val epochSec = expireRegex.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return if (epochSec != null && epochSec > 0L) {
            epochSec * 1000L
        } else {
            System.currentTimeMillis() + DEFAULT_TTL_MS
        }
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 20
        private const val MAX_PLAYLIST_CHANNELS = 3000
        private const val EXPIRY_SAFETY_MARGIN_MS = 120_000L
        private const val DEFAULT_TTL_MS = 30 * 60 * 1000L
    }
}
