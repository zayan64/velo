package com.example.data.extractor

import java.util.Locale
import kotlin.math.abs

enum class VideoCodec(val label: String) {
    AV1("AV1"), VP9("VP9"), HEVC("HEVC"), H264("H.264"), OTHER("Video");

    companion object {
        fun of(raw: String?): VideoCodec {
            val s = raw.orEmpty().lowercase(Locale.US)
            return when {
                s.startsWith("av01") -> AV1
                s.startsWith("vp9") || s.startsWith("vp09") -> VP9
                s.startsWith("hev") || s.startsWith("hvc") -> HEVC
                s.startsWith("avc") || s.startsWith("h264") -> H264
                else -> OTHER
            }
        }
    }
}

object MediaRules {
    private val ladder = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)

    fun snapHeight(w: Int?, h: Int?): Int {
        if (h == null || h <= 0) return 0
        val raw = if (w == null || w <= 0) h else maxOf(minOf(w, h), maxOf(w, h) * 9 / 16)
        return ladder.firstOrNull { abs(it - raw) <= it * 0.05 } ?: raw
    }

    fun <T> smallestPerHeight(
        items: List<T>,
        height: (T) -> Int,
        bytes: (T) -> Long,
        kbps: (T) -> Double,
        codec: (T) -> VideoCodec,
    ): List<T> = items.groupBy(height).toSortedMap(reverseOrder()).values.map { group ->
        group.minWith(
            compareBy<T>(
                { bytes(it).takeIf { b -> b > 0L } ?: Long.MAX_VALUE },
                { kbps(it).takeIf { r -> r > 0.0 } ?: Double.MAX_VALUE },
                { codec(it).ordinal },
            ),
        )
    }
}
