package com.example.player

import java.util.Locale

enum class StreamType {
    YOUTUBE,
    HLS,
    DASH,
    DIRECT,
}

data class StreamSource(
    val id: String,
    val title: String,
    val url: String,
    val type: StreamType = detectStreamType(url),
    val isLive: Boolean = type == StreamType.HLS || type == StreamType.DASH,
    val headers: Map<String, String> = emptyMap(),
)

data class ResolvedStream(
    val source: StreamSource,
    val videoUrl: String,
    val audioUrl: String? = null,
    val mediaType: StreamType = source.type,
    val isLive: Boolean = source.isLive,
    val resolvedTitle: String = source.title,
    val expiresAtMs: Long = Long.MAX_VALUE,
)

fun detectStreamType(rawUrl: String): StreamType {
    val lower = rawUrl.trim().lowercase(Locale.US)
    return when {
        lower.contains("youtube.com/") || lower.contains("youtu.be/") -> StreamType.YOUTUBE
        lower.contains(".m3u8") || lower.contains("format=m3u8") -> StreamType.HLS
        lower.contains(".mpd") || lower.contains("format=mpd") -> StreamType.DASH
        else -> StreamType.DIRECT
    }
}

fun deriveStreamLabel(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    val withoutQuery = trimmed.substringBefore("?")
    val tail = withoutQuery.substringAfterLast("/").takeIf { it.isNotBlank() }
    val host = trimmed.removePrefix("https://").removePrefix("http://").substringBefore("/")
    return when (detectStreamType(trimmed)) {
        StreamType.YOUTUBE -> "YouTube (${trimmed.takeLast(11)})"
        StreamType.HLS -> tail ?: "$host (HLS)"
        StreamType.DASH -> tail ?: "$host (DASH)"
        StreamType.DIRECT -> tail ?: host.ifBlank { "Stream" }
    }.take(48)
}
