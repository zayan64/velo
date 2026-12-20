package com.example.player

import java.util.Locale

enum class StreamType {
    YOUTUBE,
    HLS,
    DASH,
    PLAYLIST,
    DIRECT,
}

enum class AspectMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3"),
    STRETCH("Stretch"),
}

data class StreamSource(
    val id: String,
    val title: String,
    val url: String,
    val type: StreamType = detectStreamType(url),
    val isLive: Boolean = type == StreamType.HLS || type == StreamType.DASH,
    val group: String = "",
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
    val pathOnly = lower.substringBefore("?").substringBefore("#")
    return when {
        lower.contains("youtube.com/") || lower.contains("youtu.be/") -> StreamType.YOUTUBE
        pathOnly.endsWith(".m3u8") || lower.contains("format=m3u8") -> StreamType.HLS
        pathOnly.endsWith(".m3u") || pathOnly.endsWith(".m3u_plus") -> StreamType.PLAYLIST
        pathOnly.endsWith(".mpd") || lower.contains("format=mpd") -> StreamType.DASH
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
        StreamType.PLAYLIST -> tail ?: "$host (M3U)"
        StreamType.DASH -> tail ?: "$host (DASH)"
        StreamType.DIRECT -> tail ?: host.ifBlank { "Stream" }
    }.take(48)
}
