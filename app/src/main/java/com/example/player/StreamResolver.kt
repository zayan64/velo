package com.example.player

import com.example.data.extractor.FormatParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo

class StreamResolver {
    private val expireRegex = Regex("""[?&]expire=(\d+)""")
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, ResolvedStream>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedStream>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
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

                val resolved = if (hlsUrl != null) {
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
        private const val EXPIRY_SAFETY_MARGIN_MS = 120_000L
        private const val DEFAULT_TTL_MS = 30 * 60 * 1000L
    }
}
