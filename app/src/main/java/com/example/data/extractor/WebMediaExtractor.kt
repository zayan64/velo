package com.example.data.extractor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.example.data.network.VeloHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WebMediaExtraction(
    val title: String,
    val uploader: String,
    val thumbnailUrl: String,
    val durationSeconds: Long,
    val mediaUrls: List<String>,
)

object WebMediaExtractor {
    const val MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val httpClient = VeloHttpClient.base.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val IG_SHORTCODE_REGEX = Regex(
        """instagram\.com/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val IG_VIDEO_URL_REGEX = Regex(
        """"video_url"\s*:\s*"([^"]+)"""",
        RegexOption.IGNORE_CASE,
    )
    private val IG_DISPLAY_URL_REGEX = Regex(
        """"display_url"\s*:\s*"([^"]+)"""",
        RegexOption.IGNORE_CASE,
    )
    private val IG_CAPTION_REGEX = Regex(
        """class="Caption"[^>]*>(.*?)</div>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val OG_META_REGEX = Regex(
        """<meta[^>]+(?:property|name)=["']([^"']+)["'][^>]+content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val OG_META_REV_REGEX = Regex(
        """<meta[^>]+content=["']([^"']+)["'][^>]+(?:property|name)=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val TITLE_TAG_REGEX = Regex("""<title[^>]*>([^<]+)</title>""", RegexOption.IGNORE_CASE)
    private val MEDIA_SRC_REGEX = Regex(
        """<(?:video|source|audio)[^>]+src=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val EMBEDDED_MEDIA_URL_REGEX = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|webm|m4a|mp3|ogg|opus|flac)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    fun instagramEmbedUrlOrNull(rawUrl: String): String? {
        val code = IG_SHORTCODE_REGEX.find(rawUrl)?.groupValues?.getOrNull(1) ?: return null
        return "https://www.instagram.com/reel/$code/embed/captioned/"
    }

    suspend fun extractFromPage(rawUrl: String): WebMediaExtraction? = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        val lower = url.lowercase(Locale.US)

        if (lower.contains("instagram.com/")) {
            extractInstagram(url)?.let { return@withContext it }
        }

        if (lower.contains("reddit.com/") && lower.contains("/comments/")) {
            extractReddit(url)?.let { return@withContext it }
        }

        val html = fetchHtml(url, DESKTOP_USER_AGENT) ?: fetchHtml(url, MOBILE_USER_AGENT)
            ?: return@withContext null

        parseGenericHtml(url, html)
    }

    private fun extractInstagram(rawUrl: String): WebMediaExtraction? {
        val code = IG_SHORTCODE_REGEX.find(rawUrl)?.groupValues?.getOrNull(1) ?: return null
        val candidates = listOf(
            "https://www.instagram.com/reel/$code/embed/captioned/",
            "https://www.instagram.com/p/$code/embed/captioned/",
            "https://www.instagram.com/p/$code/embed/",
        )
        for (embedUrl in candidates) {
            val html = fetchHtml(embedUrl, DESKTOP_USER_AGENT) ?: continue
            val unescaped = unescapeJsonString(html).replace("&amp;", "&")

            val foundUrls = linkedSetOf<String>()

            // 1. Direct JSON video_url field inside Instagram's embed script payload
            IG_VIDEO_URL_REGEX.findAll(html).forEach { m ->
                val v = unescapeJsonString(m.groupValues[1]).replace("&amp;", "&").trim()
                if (v.startsWith("http")) foundUrls.add(v)
            }

            // 2. <video src="..."> tags in embed HTML
            MEDIA_SRC_REGEX.findAll(html).forEach { m ->
                val v = decodeHtml(m.groupValues[1]).trim()
                if (v.startsWith("http")) foundUrls.add(v)
            }

            // 3. Any embedded .mp4 / .m3u8 CDN link
            EMBEDDED_MEDIA_URL_REGEX.findAll(unescaped).forEach { m ->
                val v = m.value.trim()
                if (v.startsWith("http") && isPlayableCandidate(v) && foundUrls.size < 8) {
                    foundUrls.add(v)
                }
            }

            if (foundUrls.isNotEmpty()) {
                val thumb = IG_DISPLAY_URL_REGEX.find(html)?.groupValues?.getOrNull(1)
                    ?.let { unescapeJsonString(it).replace("&amp;", "&") }
                    .orEmpty()
                val caption = IG_CAPTION_REGEX.find(html)?.groupValues?.getOrNull(1)
                    ?.replace(Regex("<[^>]+>"), " ")
                    ?.let { decodeHtml(it) }
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    ?.take(120)
                    ?.ifBlank { null }
                    ?: "Instagram Reel ($code)"

                return WebMediaExtraction(
                    title = caption,
                    uploader = "Instagram",
                    thumbnailUrl = thumb,
                    durationSeconds = 0L,
                    mediaUrls = foundUrls.toList(),
                )
            }
        }
        return null
    }

    private fun parseGenericHtml(url: String, html: String): WebMediaExtraction? {
        val metas = mutableMapOf<String, String>()
        OG_META_REGEX.findAll(html).forEach { m ->
            metas.putIfAbsent(m.groupValues[1].lowercase(Locale.US), decodeHtml(m.groupValues[2]))
        }
        OG_META_REV_REGEX.findAll(html).forEach { m ->
            metas.putIfAbsent(m.groupValues[2].lowercase(Locale.US), decodeHtml(m.groupValues[1]))
        }

        val title = metas["og:title"]
            ?: metas["twitter:title"]
            ?: TITLE_TAG_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { decodeHtml(it.trim()) }
            ?: hostLabel(url)
        val thumb = metas["og:image"] ?: metas["twitter:image"].orEmpty()
        val uploader = metas["og:site_name"] ?: hostLabel(url)

        val foundUrls = linkedSetOf<String>()
        listOf("og:video:secure_url", "og:video:url", "og:video", "twitter:player:stream", "og:audio").forEach { key ->
            val v = metas[key]?.trim().orEmpty()
            if (isPlayableCandidate(v)) {
                foundUrls.add(resolveUrl(url, v))
            }
        }

        MEDIA_SRC_REGEX.findAll(html).forEach { m ->
            val candidate = decodeHtml(m.groupValues[1].trim())
            if (isPlayableCandidate(candidate)) {
                foundUrls.add(resolveUrl(url, candidate))
            }
        }

        val unescaped = unescapeJsonString(html).replace("&amp;", "&")
        EMBEDDED_MEDIA_URL_REGEX.findAll(unescaped).forEach { m ->
            val candidate = m.value.trim()
            if (isPlayableCandidate(candidate) && foundUrls.size < 12) {
                foundUrls.add(candidate)
            }
        }

        if (foundUrls.isEmpty()) return null

        val sorted = foundUrls.sortedBy { candidate ->
            when {
                candidate.contains(".m3u8", true) -> 0
                candidate.contains(".mp4", true) -> 1
                candidate.contains(".m4a", true) || candidate.contains(".mp3", true) -> 2
                else -> 3
            }
        }

        return WebMediaExtraction(
            title = title.ifBlank { "Web Media" },
            uploader = uploader,
            thumbnailUrl = thumb,
            durationSeconds = 0L,
            mediaUrls = sorted,
        )
    }

    private fun extractReddit(rawUrl: String): WebMediaExtraction? {
        return runCatching {
            val clean = rawUrl.substringBefore('?').trimEnd('/') + ".json"
            val req = Request.Builder()
                .url(clean)
                .header("User-Agent", "android:com.aistudio.velodownloader:v5.0 (by /u/velo)")
                .build()
            val bodyStr = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            } ?: return@runCatching null

            val arr = JSONArray(bodyStr)
            val post = arr.optJSONObject(0)
                ?.optJSONObject("data")
                ?.optJSONArray("children")
                ?.optJSONObject(0)
                ?.optJSONObject("data") ?: return@runCatching null

            val title = post.optString("title").ifBlank { "Reddit Video" }
            val sub = post.optString("subreddit_name_prefixed").ifBlank { "Reddit" }
            val thumb = post.optString("thumbnail").takeIf { it.startsWith("http") }.orEmpty()
            val redditVideo = post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
                ?: post.optJSONObject("media")?.optJSONObject("reddit_video")
                ?: post.optJSONArray("crosspost_parent_list")?.optJSONObject(0)
                    ?.optJSONObject("secure_media")?.optJSONObject("reddit_video")
                ?: return@runCatching null

            val hlsUrl = redditVideo.optString("hls_url").replace("&amp;", "&")
            val fallbackUrl = redditVideo.optString("fallback_url").replace("&amp;", "&")
            val duration = redditVideo.optLong("duration", 0L).coerceAtLeast(0L)

            val urls = buildList {
                if (hlsUrl.startsWith("http")) add(hlsUrl)
                if (fallbackUrl.startsWith("http")) add(fallbackUrl)
            }
            if (urls.isEmpty()) return@runCatching null

            WebMediaExtraction(
                title = title,
                uploader = sub,
                thumbnailUrl = thumb,
                durationSeconds = duration,
                mediaUrls = urls,
            )
        }.getOrNull()
    }

    private fun fetchHtml(url: String, userAgent: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                if (!ct.contains("html") && !ct.contains("xml") && ct.isNotBlank()) return@use null
                resp.body?.string()
            }
        }.getOrNull()
    }

    private fun isPlayableCandidate(url: String): Boolean {
        if (url.isBlank() || url.startsWith("blob:", true) || url.startsWith("data:", true)) return false
        val lower = url.lowercase(Locale.US)
        if (lower.contains(".js") || lower.contains(".css") || lower.contains("favicon")) return false
        return lower.contains(".m3u8") ||
            lower.contains(".mp4") ||
            lower.contains(".webm") ||
            lower.contains(".m4a") ||
            lower.contains(".mp3") ||
            lower.contains(".ogg") ||
            lower.contains(".opus") ||
            lower.contains(".flac")
    }

    private fun resolveUrl(base: String, rel: String): String {
        if (rel.startsWith("http://", true) || rel.startsWith("https://", true)) return rel
        if (rel.startsWith("//")) return "https:$rel"
        return runCatching { URI(base).resolve(rel).toString() }.getOrDefault(rel)
    }

    private fun hostLabel(url: String): String {
        return runCatching {
            URI(url).host?.removePrefix("www.").orEmpty().ifBlank { "Web" }
        }.getOrDefault("Web")
    }

    private fun unescapeJsonString(input: String): String {
        return input
            .replace("\\\\/", "/")
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\u003d", "=")
            .replace("\\u003D", "=")
            .replace("\\u003f", "?")
            .replace("\\u003F", "?")
    }

    private fun decodeHtml(input: String): String {
        return input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("\\u0026", "&")
    }
}
