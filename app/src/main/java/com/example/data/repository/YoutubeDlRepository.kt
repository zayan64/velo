package com.example.data.repository

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.example.VeloApp
import com.example.data.extractor.ExtractorUpdater
import com.example.data.extractor.FormatParser
import com.example.data.extractor.HeadlessWebSniffer
import com.example.data.extractor.HlsDownloader
import com.example.data.extractor.UniversalDownloader
import com.example.data.extractor.VeloError
import com.example.data.extractor.VideoMetadata
import com.example.data.extractor.VideoQualityOption
import com.example.data.extractor.LinkRouter
import com.example.data.extractor.ProtocolDownloaders
import com.example.data.extractor.WebMediaExtractor
import com.example.data.network.UrlNormalizer
import com.example.data.network.VeloHttpClient
import okhttp3.Request
import com.example.data.network.cancelling
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.File
import java.util.Locale
import kotlin.math.abs

class NeedsBrowserScanException(message: String) : Exception(message)

class YoutubeDlRepository(private val appContext: Context) {

    private inline fun <T> timed(tag: String, block: () -> T): T {
        val start = SystemClock.elapsedRealtime()
        try {
            return block()
        } finally {
            Log.d("VeloTime", "$tag ${SystemClock.elapsedRealtime() - start} ms")
        }
    }

    private fun isKnownSocialPageHost(url: String): Boolean {
        val host = runCatching {
            java.net.URI(url).host?.lowercase(Locale.US)?.removePrefix("www.")
        }.getOrNull() ?: return false
        val domains = listOf(
            "instagram.com", "tiktok.com", "x.com", "twitter.com",
            "facebook.com", "fb.watch", "vimeo.com", "reddit.com", "threads.net",
        )
        val isMatch = domains.any { d -> host == d || host.endsWith(".$d") }
        return isMatch && !UniversalDownloader.looksLikeDirectExtension(url)
    }

    private companion object {
        private const val MAX_CACHE_ENTRIES = 20
        private const val CACHE_TTL_MS = 5L * 60L * 1000L
        private const val EXPIRE_SAFETY_MARGIN_MS = 2L * 60L * 1000L
        private val EXPIRE_PARAM_REGEX = Regex("""[?&]expire=(\d+)""")

        private data class CacheEntry(
            val metadata: VideoMetadata,
            val expiresAtMs: Long,
        )

        private val metadataCache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
                size > MAX_CACHE_ENTRIES
        }

        private fun computeExpiryMs(metadata: VideoMetadata): Long {
            val now = System.currentTimeMillis()
            val defaultExpiry = now + CACHE_TTL_MS
            val earliestEpochMs = metadata.options
                .flatMap { listOfNotNull(it.videoUrl, it.audioUrl) }
                .mapNotNull { u -> EXPIRE_PARAM_REGEX.find(u)?.groupValues?.getOrNull(1)?.toLongOrNull() }
                .minOrNull()
                ?.times(1000L)
            return if (earliestEpochMs != null) {
                minOf(defaultExpiry, earliestEpochMs - EXPIRE_SAFETY_MARGIN_MS)
            } else {
                defaultExpiry
            }
        }

        private fun cacheKey(url: String, referer: String?, cookie: String?): String =
            "$url|${referer.orEmpty()}|${cookie.orEmpty()}"

        fun getCachedMetadata(url: String, referer: String?, cookie: String?): VideoMetadata? {
            val key = cacheKey(url, referer, cookie)
            synchronized(metadataCache) {
                val entry = metadataCache[key] ?: return null
                if (System.currentTimeMillis() >= entry.expiresAtMs) {
                    metadataCache.remove(key)
                    return null
                }
                return entry.metadata
            }
        }

        fun putCachedMetadata(url: String, referer: String?, cookie: String?, metadata: VideoMetadata) {
            val expiresAt = computeExpiryMs(metadata)
            if (expiresAt <= System.currentTimeMillis()) return
            val key = cacheKey(url, referer, cookie)
            synchronized(metadataCache) {
                metadataCache[key] = CacheEntry(metadata, expiresAt)
            }
        }
    }

    private fun JSONObject.str(key: String): String {
        if (isNull(key)) return ""
        val v = optString(key, "")
        return if (v == "null") "" else v
    }

    private object FormatRules {
        private val ladder = listOf(144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)

        // 1080x1920 and 1920x800 both snap to "1080p"; odd sizes keep their real number
        fun label(w: Int?, h: Int?): String {
            if (w == null || h == null || w <= 0 || h <= 0) {
                return if (h != null && h > 0) "${h}p" else "Original"
            }
            val raw = maxOf(minOf(w, h), maxOf(w, h) * 9 / 16)
            val snap = ladder.firstOrNull { abs(it - raw) <= it * 0.05 }
            return "${snap ?: raw}p"
        }

        fun sizeBytes(f: JSONObject, durationSec: Double?): Long {
            val exact = f.optLong("filesize", 0L)
            if (exact > 0L) return exact
            val approx = f.optLong("filesize_approx", 0L)
            if (approx > 0L) return approx
            val kbps = f.optDouble("tbr", 0.0)
            if (kbps > 0.0 && durationSec != null && durationSec > 0.0) {
                return (kbps * 125.0 * durationSec).toLong()
            }
            val abr = f.optDouble("abr", 0.0)
            if (abr > 0.0 && durationSec != null && durationSec > 0.0) {
                return (abr * 125.0 * durationSec).toLong()
            }
            return 0L
        }

        fun usable(f: JSONObject): Boolean {
            val proto = f.optString("protocol").lowercase(Locale.US)
            val drm = f.optString("has_drm").lowercase(Locale.US)
            return proto != "mhtml" && drm != "true" && drm != "maybe"
        }

        // Original audio first (excluding dubbed/descriptive notes when alternatives exist), then M4A, then bitrate
        fun bestAudio(audio: List<JSONObject>): JSONObject? {
            val nonDubbed = audio.filter { f ->
                val note = f.optString("format_note", "").lowercase(Locale.US)
                !note.contains("dubbed") && !note.contains("descriptive") && !note.contains("audio description")
            }
            val pool = if (nonDubbed.isNotEmpty()) nonDubbed else audio
            return pool.maxWithOrNull(
                compareBy<JSONObject>(
                    { it.optInt("language_preference", -1) },
                    { if (it.optString("ext").equals("m4a", ignoreCase = true)) 1 else 0 },
                    { it.optDouble("abr", it.optDouble("tbr", 0.0)) },
                ),
            )
        }
    }

    suspend fun fetchVideoMetadata(
        rawUrl: String,
        referer: String? = null,
        cookie: String? = null,
        forceRefresh: Boolean = false,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = fetchVideoMetadataInternal(
        rawUrl = rawUrl,
        referer = referer,
        cookie = cookie,
        forceRefresh = forceRefresh,
        pointerHop = 0,
        onUpdatingExtractor = onUpdatingExtractor,
    )

    private suspend fun fetchVideoMetadataInternal(
        rawUrl: String,
        referer: String? = null,
        cookie: String? = null,
        forceRefresh: Boolean = false,
        pointerHop: Int = 0,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val routedRaw = LinkRouter.route(rawUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Link has no supported http/https fallback URL"))

        // Tier 0a: Special non-HTTP schemes (instant metadata, no yt-dlp spin-up)
        buildSpecialSchemeMetadata(routedRaw)?.let { return@withContext it }

        // Tier 0b: Extract, sanitize, and expand shorteners / youtu.be links
        val extracted = UrlNormalizer.extract(routedRaw)
        val url = if (extracted != null) {
            UrlNormalizer.resolve(extracted).toString()
        } else {
            val trimmed = routedRaw.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
                return@withContext Result.failure(IllegalArgumentException("Enter a valid http/https or supported protocol link"))
            }
            trimmed
        }

        // Pointer files (.m3u, .pls, .asx, .wpl) — strictly 1 hop
        if (pointerHop == 0 && LinkRouter.looksLikePointerFile(url)) {
            val text = runCatching {
                val req = Request.Builder().url(url).get().build()
                VeloHttpClient.base.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }.getOrNull()
            val nextUrl = text?.let { LinkRouter.extractFirstPointerUrl(it) }
            if (nextUrl != null) {
                return@withContext fetchVideoMetadataInternal(
                    rawUrl = nextUrl,
                    referer = url,
                    cookie = cookie,
                    forceRefresh = forceRefresh,
                    pointerHop = 1,
                    onUpdatingExtractor = onUpdatingExtractor,
                )
            }
        }

        if (!forceRefresh) {
            getCachedMetadata(url, referer, cookie)?.let { cached ->
                Log.d("VeloTime", "cache_hit 0 ms")
                return@withContext Result.success(cached)
            }
        }

        // Tier 1: Direct probe (.m3u8 HLS master, DRM .mpd fast-fail, or direct file with 6x Range support)
        if (HlsDownloader.looksLikeHlsUrl(url)) {
            val hls = try {
                HlsDownloader.probeHls(url, referer = referer, cookie = cookie)
            } catch (e: IllegalStateException) {
                if (e.message?.contains("DRM", ignoreCase = true) == true) {
                    return@withContext Result.failure(e)
                }
                null
            }
            if (hls != null && hls.variants.isNotEmpty()) {
                val meta = buildHlsMetadata(hls, url)
                putCachedMetadata(url, referer, cookie, meta)
                return@withContext Result.success(meta)
            }
        }

        val cleanPathLower = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        if (cleanPathLower.endsWith(".mpd")) {
            val hasDrmTag = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("Range", "bytes=0-65535")
                    .apply {
                        if (!referer.isNullOrBlank()) header("Referer", referer)
                        if (!cookie.isNullOrBlank()) header("Cookie", cookie)
                    }
                    .build()
                VeloHttpClient.base.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) return@use false
                    resp.body?.string()?.contains("<ContentProtection", ignoreCase = true) == true
                }
            }.getOrDefault(false)
            if (hasDrmTag) {
                return@withContext Result.failure(IllegalStateException(VeloError.DrmUnsupported.userMessage))
            }
        }

        val knownNewPipe = detectNewPipeService(url)
        val skipDirectProbe = knownNewPipe != null || isKnownSocialPageHost(url) || LinkRouter.looksLikeYtDlpOnlyManifest(url)
        val directInfo = if (!skipDirectProbe) timed("direct_probe") { UniversalDownloader.probeDirectFile(url) } else null
        if (directInfo != null) {
            if (directInfo.mimeType.contains("mpegurl", ignoreCase = true) ||
                HlsDownloader.looksLikeHlsUrl(directInfo.url)
            ) {
                val hls = try {
                    HlsDownloader.probeHls(directInfo.url, referer = referer, cookie = cookie)
                } catch (e: IllegalStateException) {
                    if (e.message?.contains("DRM", ignoreCase = true) == true) {
                        return@withContext Result.failure(e)
                    }
                    null
                }
                if (hls != null && hls.variants.isNotEmpty()) {
                    val meta = buildHlsMetadata(hls, directInfo.url)
                    putCachedMetadata(url, referer, cookie, meta)
                    return@withContext Result.success(meta)
                }
            }
            val extLabel = directInfo.fileName.substringAfterLast('.', "FILE").uppercase(Locale.US).take(6)
            return@withContext Result.success(
                VideoMetadata(
                    url = directInfo.url,
                    title = directInfo.fileName,
                    uploader = if (directInfo.supportsRanges) "Direct File • 6× Parallel" else "Direct File",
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

        // Tier 2: Fast pure-Kotlin NewPipeExtractor (YT original audio, SoundCloud, Bandcamp, MediaCCC)
        val newPipeService = knownNewPipe
        if (newPipeService != null) {
            val npResult = timed("newpipe") {
                runCatching {
                    val streamInfo = StreamInfo.getInfo(newPipeService, url)
                    FormatParser.fromStreamInfo(url, streamInfo)
                }
            }
            if (npResult.isSuccess && npResult.getOrNull()?.options?.isNotEmpty() == true) {
                npResult.getOrNull()?.let { putCachedMetadata(url, referer, cookie, it) }
                return@withContext npResult
            }
            // Silently fall through to Tier 3 (yt-dlp)
        }

        // Tier 3: On-device yt-dlp (with Python 3.14 + curl_cffi TLS impersonation + QuickJS)
        val ytdlpResult = timed("ytdlp") { resolveWithYtDlp(url, referer = referer, cookie = cookie, allowAutoUpdate = true, onUpdatingExtractor = onUpdatingExtractor) }
        if (ytdlpResult.isSuccess) {
            ytdlpResult.getOrNull()?.let { putCachedMetadata(url, referer, cookie, it) }
            return@withContext ytdlpResult
        }

        val ytdlpErr = ytdlpResult.exceptionOrNull()
        val errMsg = ytdlpErr?.message.orEmpty().lowercase(Locale.US)
        val typedError = VeloError.from(ytdlpErr?.message)

        // Tier 4: Automatic background web fallbacks (fast HTML extractor, then headless WebView sniffer)
        if (typedError.allowBrowserScan) {
            timed("web_html") { WebMediaExtractor.extractFromPage(url) }?.let { p ->
                fromCandidates(url, p.title, p.mediaUrls, url, cookie)?.let { meta ->
                    putCachedMetadata(url, referer, cookie, meta)
                    return@withContext Result.success(meta)
                }
            }
            timed("sniffer") { HeadlessWebSniffer.sniff(appContext, url, timeoutMs = 12_000L) }?.let { s ->
                fromCandidates(url, s.title, s.mediaUrls, s.referer, s.cookie.ifBlank { cookie })?.let { meta ->
                    putCachedMetadata(url, referer, cookie, meta)
                    return@withContext Result.success(meta)
                }
            }
        }

        Result.failure(
            if (!typedError.allowBrowserScan) IllegalStateException(typedError.userMessage)
            else NeedsBrowserScanException(typedError.userMessage),
        )
    }

    private suspend fun resolveWithYtDlp(
        url: String,
        referer: String? = null,
        cookie: String? = null,
        allowAutoUpdate: Boolean,
        onUpdatingExtractor: () -> Unit,
    ): Result<VideoMetadata> {
        val app = appContext.applicationContext as VeloApp
        if (!app.isYoutubeDlReady) {
            onUpdatingExtractor()
            if (!app.ensureYoutubeDlInitialized()) {
                return Result.failure(IllegalStateException("yt-dlp runtime failed to initialize"))
            }
        }

        val cacheDir = File(appContext.cacheDir, "ytdlp").apply { mkdirs() }
        val req = YoutubeDLRequest(url).apply {
            addOption("-J")
            addOption("--no-warnings")
            addOption("--no-playlist")
            addOption("--playlist-items", "1")
            addOption("--extractor-args", "generic:impersonate")
            addOption("--cache-dir", cacheDir.absolutePath)
            addOption("--socket-timeout", "15")
            addOption("--extractor-retries", "2")
            if (!referer.isNullOrBlank()) addOption("--referer", referer)
            if (!cookie.isNullOrBlank()) addOption("--add-header", "Cookie:$cookie")
        }

        val processId = "fetch_${UUID.randomUUID()}"
        return try {
            val rawOut = cancelling({ runCatching { YoutubeDL.getInstance().destroyProcessById(processId) } }) {
                YoutubeDL.getInstance().execute(req, processId).out.trim()
            }
            if (rawOut.isBlank()) {
                throw IllegalStateException("Empty response from yt-dlp")
            }
            val root = JSONObject(rawOut)
            val json = root.optJSONArray("entries")?.optJSONObject(0) ?: root
            val title = json.str("title").ifBlank { "Media" }
            val extractor = json.str("extractor_key").ifBlank { "Web" }
            val rawUploader = json.str("uploader").ifBlank { json.str("channel") }
            val uploader = if (rawUploader.isNotBlank()) "$rawUploader • $extractor" else extractor
            val durationDouble = json.optDouble("duration", 0.0).takeIf { !it.isNaN() && it > 0.0 }
            val durationSec = durationDouble?.toLong() ?: 0L
            val thumb = json.str("thumbnail")

            val formatsArr = json.optJSONArray("formats") ?: JSONArray().apply { put(json) }
            val options = parseYtDlpFormats(url, formatsArr, durationDouble)
            if (options.isEmpty()) {
                throw IllegalStateException("No video formats found")
            }
            Result.success(
                VideoMetadata(
                    url = url,
                    title = title,
                    uploader = uploader,
                    durationSeconds = durationSec,
                    thumbnailUrl = thumb,
                    options = options,
                ),
            )
        } catch (cancelled: CancellationException) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            throw cancelled
        } catch (e: Exception) {
            val classified = VeloError.from(e.message)
            val shouldUpdate = allowAutoUpdate &&
                (classified is VeloError.NoMediaFound || classified is VeloError.Other)
            if (shouldUpdate) {
                onUpdatingExtractor()
                val updated = ExtractorUpdater.updateIfCooldownElapsed(appContext)
                if (updated) {
                    return resolveWithYtDlp(url, referer = referer, cookie = cookie, allowAutoUpdate = false, onUpdatingExtractor = onUpdatingExtractor)
                }
            }
            Result.failure(e)
        }
    }

    private fun parseYtDlpFormats(
        sourceUrl: String,
        formatsArr: JSONArray,
        durationSec: Double?,
    ): List<VideoQualityOption> {
        val usable = mutableListOf<JSONObject>()
        for (i in 0 until formatsArr.length()) {
            val f = formatsArr.optJSONObject(i) ?: continue
            if (FormatRules.usable(f)) usable.add(f)
        }

        val audioOnly = usable.filter { f ->
            val vcodec = f.str("vcodec")
            val acodec = f.str("acodec")
            vcodec == "none" && acodec.isNotBlank() && acodec != "none"
        }
        val bestAudio = FormatRules.bestAudio(audioOnly)
        val bestAudioId = bestAudio?.optString("format_id")?.takeIf { it.isNotBlank() }
        val bestAudioBytes = bestAudio?.let { FormatRules.sizeBytes(it, durationSec) } ?: 0L

        val videos = usable.filter { f ->
            val vcodec = f.str("vcodec")
            val h = f.optInt("height", 0)
            vcodec != "none" && h >= 144
        }

        // Group by snapped label (so 1080x1920 & 1920x800 both become "1080p")
        data class Candidate(
            val label: String,
            val height: Int,
            val fps: Int,
            val codecFamily: String,
            val formatId: String,
            val ext: String,
            val hasAudio: Boolean,
            val sizeBytes: Long,
            val isH264: Boolean,
            val tbr: Double,
        )

        val candidates = videos.mapNotNull { f ->
            val formatId = f.str("format_id").trim()
            if (formatId.isBlank()) return@mapNotNull null
            val w = f.optInt("width", 0).takeIf { it > 0 }
            val h = f.optInt("height", 0).takeIf { it > 0 } ?: return@mapNotNull null
            val lbl = FormatRules.label(w, h)
            val fps = f.optDouble("fps", 0.0).toInt().coerceAtLeast(0)
            val vcodec = f.str("vcodec").lowercase(Locale.US)
            val acodec = f.str("acodec").lowercase(Locale.US)
            val hasAudio = acodec.isNotBlank() && acodec != "none"
            val isH264 = vcodec.startsWith("avc")
            val codecFamily = when {
                isH264 -> "H.264"
                vcodec.startsWith("av01") -> "AV1"
                vcodec.startsWith("vp9") || vcodec.startsWith("vp09") -> "VP9"
                vcodec.startsWith("hev") || vcodec.startsWith("hvc") -> "HEVC"
                else -> f.optString("ext").uppercase(Locale.US).ifBlank { "VIDEO" }
            }
            val rawBytes = FormatRules.sizeBytes(f, durationSec)
            val totalBytes = if (!hasAudio && bestAudioBytes > 0L && rawBytes > 0L) {
                rawBytes + bestAudioBytes
            } else {
                rawBytes
            }
            Candidate(
                label = lbl,
                height = h,
                fps = fps,
                codecFamily = codecFamily,
                formatId = formatId,
                ext = f.str("ext").lowercase(Locale.US),
                hasAudio = hasAudio,
                sizeBytes = totalBytes,
                isH264 = isH264,
                tbr = f.optDouble("tbr", 0.0),
            )
        }

        val options = mutableListOf<VideoQualityOption>()
        // Deduplicate by (label, codecFamily) preferring muxed H.264/MP4, then highest fps/bitrate
        val byLabel = candidates.groupBy { it.label }
        val sortedLabels = byLabel.keys.sortedByDescending { lbl ->
            lbl.removeSuffix("p").toIntOrNull() ?: 0
        }

        for (lbl in sortedLabels) {
            val group = byLabel[lbl].orEmpty()
            // Pick ONLY the single smallest file for this resolution (known bytes first, then lowest bitrate, then compact codec)
            val best = group.minWithOrNull(
                compareBy<Candidate>(
                    { if (it.sizeBytes > 0L) 0 else 1 },
                    { if (it.sizeBytes > 0L) it.sizeBytes else Long.MAX_VALUE },
                    { if (it.tbr > 0.0) it.tbr else Double.MAX_VALUE },
                    {
                        when (it.codecFamily) {
                            "AV1" -> 0
                            "VP9" -> 1
                            "HEVC" -> 2
                            "H.264" -> 3
                            else -> 4
                        }
                    },
                    { if (it.hasAudio) 0 else 1 },
                ),
            ) ?: continue

            val fpsPart = if (best.fps >= 50) " ${best.fps}fps" else ""
            val selector = if (best.hasAudio) {
                "ytdlp_v:${best.formatId}"
            } else {
                val audioPart = bestAudioId ?: "bestaudio"
                "ytdlp_v:${best.formatId}+$audioPart/${best.formatId}+bestaudio/best[height<=${best.height}]/best"
            }
            options.add(
                VideoQualityOption(
                    height = best.label.removeSuffix("p").toIntOrNull() ?: best.height,
                    label = best.label,
                    estimatedSizeBytes = best.sizeBytes,
                    formatSelector = selector,
                    codecSummary = "${best.codecFamily}$fpsPart",
                    videoUrl = sourceUrl,
                    audioUrl = null,
                    videoBytes = best.sizeBytes,
                    audioBytes = if (best.hasAudio) 0L else bestAudioBytes,
                ),
            )
        }

        if (options.isEmpty()) {
            val videoExts = setOf("mp4", "webm", "mkv", "mov", "m4v", "flv", "ts", "unknown_video")
            usable.lastOrNull {
                it.str("vcodec") != "none" && it.str("ext").lowercase(Locale.US) in videoExts && it.str("format_id").isNotBlank()
            }?.let { f ->
                val size = FormatRules.sizeBytes(f, durationSec)
                options.add(
                    VideoQualityOption(
                        height = 0,
                        label = "Original",
                        estimatedSizeBytes = size,
                        formatSelector = "ytdlp_v:${f.str("format_id")}",
                        codecSummary = f.str("ext").uppercase(Locale.US),
                        videoUrl = sourceUrl,
                        audioUrl = null,
                        videoBytes = size,
                        audioBytes = 0L,
                    ),
                )
            }
        }

        if (bestAudio != null && bestAudioId != null) {
            val ext = bestAudio.optString("ext").uppercase(Locale.US).ifBlank { "M4A" }
            val abr = bestAudio.optDouble("abr", 0.0).toInt()
            val kbps = if (abr > 0) " • ${abr} kbps" else ""
            options.add(
                VideoQualityOption(
                    height = 0,
                    label = "Audio",
                    estimatedSizeBytes = bestAudioBytes,
                    formatSelector = "ytdlp_audio:$bestAudioId/bestaudio[ext=m4a]/bestaudio",
                    codecSummary = "$ext$kbps",
                    videoUrl = sourceUrl,
                    audioUrl = null,
                    videoBytes = bestAudioBytes,
                    audioBytes = 0L,
                ),
            )
        }

        return options
    }

    private suspend fun fromCandidates(
        pageUrl: String,
        title: String,
        urls: List<String>,
        referer: String,
        cookie: String?,
    ): VideoMetadata? {
        val first = urls.firstOrNull() ?: return null
        val headers = buildMap {
            if (referer.isNotBlank()) put("Referer", referer)
            if (!cookie.isNullOrBlank()) put("Cookie", cookie)
        }
        val path = first.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val manifest: VideoMetadata? = when {
            HlsDownloader.looksLikeHlsUrl(first) -> try {
                HlsDownloader.probeHls(first, referer, cookie)?.let { buildHlsMetadata(it, pageUrl) }
            } catch (_: IllegalStateException) {
                null // DRM
            }
            path.endsWith(".mpd") ->
                resolveWithYtDlp(first, referer, cookie, allowAutoUpdate = false) {}.getOrNull()
            else -> null
        }
        val result = manifest ?: run {
            if (path.endsWith(".mpd") || HlsDownloader.looksLikeHlsUrl(first)) return null
            VideoMetadata(
                url = pageUrl,
                title = title,
                uploader = "Auto-Detected • Web",
                durationSeconds = 0L,
                thumbnailUrl = "",
                options = urls.take(6).mapIndexed { i, u ->
                    val ext = u.substringBefore('?').substringBefore('#').substringAfterLast('.', "MP4").uppercase(Locale.US).take(5)
                    val audio = ext in setOf("MP3", "M4A", "OGG", "OPUS", "FLAC", "WAV", "AAC")
                    VideoQualityOption(
                        height = 0,
                        label = if (audio) "Audio ${i + 1}" else "Stream ${i + 1}",
                        estimatedSizeBytes = 0L,
                        formatSelector = if (audio) "web_audio_$i" else "web_video_$i",
                        codecSummary = ext,
                        videoUrl = u,
                        audioUrl = null,
                        videoBytes = 0L,
                        audioBytes = 0L,
                    )
                },
            )
        }
        return result.copy(
            title = title.ifBlank { result.title },
            options = result.options.map { it.copy(headers = headers) },
        )
    }


    private fun buildSpecialSchemeMetadata(raw: String): Result<VideoMetadata>? {
        val url = raw.trim()
        return when {
            LinkRouter.isFileUri(url) -> Result.failure(
                IllegalArgumentException("Use the system file picker or Share to copy local file:// items"),
            )
            LinkRouter.isDataUri(url) -> Result.success(
                singleProtoMeta(url, "Embedded Data", "DATA", "proto_data", "DATA"),
            )
            LinkRouter.isContentUri(url) -> Result.success(
                singleProtoMeta(url, "Shared File", "CONTENT", "proto_content", "LOCAL"),
            )
            LinkRouter.isFtpUrl(url) -> {
                val name = ProtocolDownloaders.fileNameFromUri(url, "FTP File")
                val ext = name.substringAfterLast('.', "FILE").uppercase(Locale.US).take(6)
                Result.success(singleProtoMeta(url, name, "FTP", "proto_ftp", ext))
            }
            LinkRouter.isSftpUrl(url) -> {
                val name = ProtocolDownloaders.fileNameFromUri(url, "SFTP File")
                val ext = name.substringAfterLast('.', "FILE").uppercase(Locale.US).take(6)
                Result.success(singleProtoMeta(url, name, "SFTP", "proto_sftp", ext))
            }
            LinkRouter.isRtmpUrl(url) -> {
                val name = ProtocolDownloaders.fileNameFromUri(url, "RTMP Stream")
                Result.success(singleProtoMeta(url, name, "RTMP Live", "proto_rtmp", "FLV"))
            }
            LinkRouter.isMagnetOrTorrent(url) -> {
                val name = url.substringAfter("dn=", "").substringBefore('&')
                    .takeIf { it.isNotBlank() }
                    ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                    ?: ProtocolDownloaders.fileNameFromUri(url, "Torrent Download")
                Result.success(singleProtoMeta(url, name, "BitTorrent (uploads while downloading)", "proto_torrent", "P2P"))
            }
            LinkRouter.isUdpOrRtpUrl(url) -> {
                val scheme = url.substringBefore("://").uppercase(Locale.US)
                Result.success(singleProtoMeta(url, "$scheme Live Stream", scheme, "proto_udp", "TS"))
            }
            else -> null
        }
    }

    private fun singleProtoMeta(
        url: String,
        title: String,
        uploader: String,
        selector: String,
        badge: String,
    ): VideoMetadata = VideoMetadata(
        url = url,
        title = title,
        uploader = uploader,
        durationSeconds = 0L,
        thumbnailUrl = "",
        options = listOf(
            VideoQualityOption(
                height = 0,
                label = badge,
                estimatedSizeBytes = 0L,
                formatSelector = selector,
                codecSummary = badge,
                videoUrl = url,
                audioUrl = null,
                videoBytes = 0L,
                audioBytes = 0L,
            ),
        ),
    )

    data class PlaylistEntry(
        val title: String,
        val url: String,
        val durationSeconds: Long,
    )

    suspend fun fetchPlaylistEntries(rawUrl: String): Result<List<PlaylistEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val request = YoutubeDLRequest(rawUrl.trim()).apply {
                addOption("--flat-playlist")
                addOption("-J")
                addOption("--no-warnings")
                addOption("--socket-timeout", "15")
            }
            val rawOut = cancelling(request::cancel) {
                YoutubeDL.getInstance().execute(request).out.orEmpty()
            }
            val root = JSONObject(rawOut)
            val entries = root.optJSONArray("entries") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until entries.length()) {
                    val obj = entries.optJSONObject(i) ?: continue
                    val entryUrl = obj.str("url").ifBlank { obj.str("webpage_url") }
                    if (entryUrl.isBlank()) continue
                    val fullUrl = if (entryUrl.startsWith("http://", true) || entryUrl.startsWith("https://", true)) {
                        entryUrl
                    } else {
                        "https://www.youtube.com/watch?v=$entryUrl"
                    }
                    add(
                        PlaylistEntry(
                            title = obj.str("title").ifBlank { "Item ${i + 1}" },
                            url = fullUrl,
                            durationSeconds = obj.optLong("duration", 0L),
                        ),
                    )
                }
            }
        }
    }

    private fun buildHlsMetadata(
        hls: com.example.data.extractor.HlsProbeResult,
        sourceUrl: String,
    ): VideoMetadata {
        val options = hls.variants.mapIndexed { idx, v ->
            val estBytes = if (hls.durationSeconds > 0L && v.bandwidth > 0L) {
                (v.bandwidth / 8L) * hls.durationSeconds
            } else {
                0L
            }
            val label = if (v.height > 0) "${v.height}p" else if (hls.variants.size == 1) "Best" else "Q${idx + 1}"
            val kbps = if (v.bandwidth > 0L) "${v.bandwidth / 1000L} kbps" else "HLS"
            val fpsPart = if (v.frameRate >= 50) " ${v.frameRate}fps" else ""
            val codecLabel = when {
                v.codecs.contains("avc1", true) -> "H.264$fpsPart"
                v.codecs.contains("av01", true) -> "AV1$fpsPart"
                v.codecs.contains("hvc1", true) || v.codecs.contains("hev1", true) -> "HEVC$fpsPart"
                else -> "HLS$fpsPart • $kbps"
            }
            VideoQualityOption(
                height = if (v.height > 0) v.height else 720,
                label = label,
                estimatedSizeBytes = estBytes,
                formatSelector = "hls_${if (v.height > 0) v.height else idx}",
                codecSummary = codecLabel,
                videoUrl = v.url,
                audioUrl = v.audioUrl,
                videoBytes = estBytes,
                audioBytes = 0L,
            )
        }
        return VideoMetadata(
            url = sourceUrl,
            title = hls.title,
            uploader = "HLS Stream • 6× Parallel",
            durationSeconds = hls.durationSeconds,
            thumbnailUrl = "",
            options = options,
        )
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
