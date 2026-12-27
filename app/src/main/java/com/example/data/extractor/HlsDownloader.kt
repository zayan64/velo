package com.example.data.extractor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.example.data.network.VeloHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class HlsVariant(
    val url: String,
    val height: Int,
    val width: Int,
    val bandwidth: Long,
    val frameRate: Int,
    val codecs: String,
    val audioUrl: String? = null,
)

data class HlsProbeResult(
    val masterUrl: String,
    val title: String,
    val durationSeconds: Long,
    val variants: List<HlsVariant>,
)

object HlsDownloader {
    private val RES_REGEX = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val BW_REGEX = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
    private val FPS_REGEX = Regex("""FRAME-RATE=([\d.]+)""", RegexOption.IGNORE_CASE)
    private val CODECS_REGEX = Regex("""CODECS="([^"]+)"""")
    private val AUDIO_GROUP_REGEX = Regex("""AUDIO="([^"]+)"""")
    private val GROUP_ID_REGEX = Regex("""GROUP-ID="([^"]+)"""")
    private val NAME_ATTR_REGEX = Regex("""NAME="([^"]+)"""")
    private val TYPE_ATTR_REGEX = Regex("""TYPE=([A-Z-]+)""", RegexOption.IGNORE_CASE)
    private val DEFAULT_ATTR_REGEX = Regex("""DEFAULT=([A-Z]+)""", RegexOption.IGNORE_CASE)
    private val AUTOSELECT_ATTR_REGEX = Regex("""AUTOSELECT=([A-Z]+)""", RegexOption.IGNORE_CASE)
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
    private val METHOD_REGEX = Regex("""METHOD=([A-Z0-9-]+)""", RegexOption.IGNORE_CASE)
    private val IV_REGEX = Regex("""IV=0x([0-9a-fA-F]+)""")
    private val BYTERANGE_REGEX = Regex("""#EXT-X-BYTERANGE:(\d+)(?:@(\d+))?""", RegexOption.IGNORE_CASE)

    private val httpClient = VeloHttpClient.base.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun looksLikeHlsUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return clean.endsWith(".m3u8") || url.contains(".m3u8?", ignoreCase = true)
    }

    suspend fun probeHls(
        rawUrl: String,
        referer: String? = null,
        cookie: String? = null,
    ): HlsProbeResult? = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        val (text, finalUrl) = fetchTextWithUrl(url, referer, cookie) ?: return@withContext null
        if (!text.trimStart().startsWith("#EXTM3U")) return@withContext null

        val lines = text.lineSequence().map { it.trim() }.toList()
        for (line in lines) {
            if (line.startsWith("#EXT-X-KEY:")) {
                val method = METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)?.uppercase(Locale.US) ?: "NONE"
                if (method != "NONE" && method != "AES-128") {
                    throw IllegalStateException("Stream uses DRM encryption ($method) and cannot be downloaded")
                }
            }
        }
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }

        val title = guessTitleFromUrl(url)
        if (!isMaster) {
            val dur = parsePlaylistDurationSeconds(lines)
            val estBw = 2_500_000L
            return@withContext HlsProbeResult(
                masterUrl = finalUrl,
                title = title,
                durationSeconds = dur,
                variants = listOf(
                    HlsVariant(
                        url = finalUrl,
                        height = 0,
                        width = 0,
                        bandwidth = estBw,
                        frameRate = 0,
                        codecs = "HLS",
                    ),
                ),
            )
        }

        data class AudioRendition(
            val uri: String,
            val name: String,
            val isDefault: Boolean,
            val isAutoSelect: Boolean,
        )

        val audioGroups = mutableMapOf<String, MutableList<AudioRendition>>()
        for (line in lines) {
            if (!line.startsWith("#EXT-X-MEDIA:")) continue
            val attrs = line.substringAfter(':')
            val type = TYPE_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.uppercase(Locale.US)
            if (type != "AUDIO") continue
            val groupId = GROUP_ID_REGEX.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            val rawUri = URI_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1) ?: continue
            val name = NAME_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1).orEmpty()
            val isDefault = DEFAULT_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1).equals("YES", ignoreCase = true)
            val isAuto = AUTOSELECT_ATTR_REGEX.find(attrs)?.groupValues?.getOrNull(1).equals("YES", ignoreCase = true)
            audioGroups.getOrPut(groupId) { mutableListOf() }.add(
                AudioRendition(
                    uri = resolveUrl(finalUrl, rawUri),
                    name = name,
                    isDefault = isDefault,
                    isAutoSelect = isAuto,
                ),
            )
        }

        fun pickAudioForGroup(groupId: String?): String? {
            if (groupId.isNullOrBlank()) return null
            val list = audioGroups[groupId].orEmpty()
            if (list.isEmpty()) return null
            val nonDubbed = list.filter { r ->
                val lower = r.name.lowercase(Locale.US)
                !lower.contains("dubbed") && !lower.contains("descriptive") && !lower.contains("audio description")
            }
            val pool = if (nonDubbed.isNotEmpty()) nonDubbed else list
            return pool.maxWithOrNull(
                compareBy<AudioRendition>(
                    { if (it.isDefault) 1 else 0 },
                    { if (it.isAutoSelect) 1 else 0 },
                ),
            )?.uri
        }

        val variants = mutableListOf<HlsVariant>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = line.substringAfter(':')
                val nextUrl = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith('#') }
                if (!nextUrl.isNullOrBlank()) {
                    val resolved = resolveUrl(finalUrl, nextUrl)
                    val resMatch = RES_REGEX.find(attrs)
                    val width = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                    val height = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                    val bw = BW_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    val fps = FPS_REGEX.find(attrs)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toInt() ?: 0
                    val codecs = CODECS_REGEX.find(attrs)?.groupValues?.getOrNull(1).orEmpty()
                    val audioGroup = AUDIO_GROUP_REGEX.find(attrs)?.groupValues?.getOrNull(1)
                    variants.add(
                        HlsVariant(
                            url = resolved,
                            height = height,
                            width = width,
                            bandwidth = bw,
                            frameRate = fps,
                            codecs = codecs,
                            audioUrl = pickAudioForGroup(audioGroup),
                        ),
                    )
                }
            }
            i++
        }

        if (variants.isEmpty()) return@withContext null

        // Deduplicate by height keeping the smallest positive-bandwidth stream per resolution
        val deduped = variants
            .groupBy { it.height }
            .values
            .mapNotNull { group ->
                group.minByOrNull { if (it.bandwidth > 0L) it.bandwidth else Long.MAX_VALUE }
            }
            .sortedByDescending { if (it.height > 0) it.height else (it.bandwidth / 1000L).toInt() }

        // Probe duration from one variant playlist for size estimation
        val sampleDur = runCatching {
            val subText = fetchText(deduped.first().url, referer, cookie) ?: return@runCatching 0L
            parsePlaylistDurationSeconds(subText.lineSequence().map { it.trim() }.toList())
        }.getOrDefault(0L)

        HlsProbeResult(
            masterUrl = finalUrl,
            title = title,
            durationSeconds = sampleDur,
            variants = deduped,
        )
    }

    private data class HlsSegment(
        val index: Int,
        val url: String,
        val sequenceNumber: Long,
        val keyUrl: String?,
        val keyIv: ByteArray?,
        val byteRangeHeader: String? = null,
    )

    suspend fun downloadHlsStream(
        playlistUrl: String,
        outputFile: File,
        tempDir: File,
        referer: String? = null,
        cookie: String? = null,
        concurrency: Int = 6,
        onProgress: (downloadedBytes: Long, percent: Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val (text, finalPlaylistUrl) = fetchTextWithUrl(playlistUrl, referer, cookie)
            ?: throw IOException("Failed to fetch HLS playlist")
        val lines = text.lineSequence().map { it.trim() }.toList()
        if (lines.none { it.startsWith("#EXTM3U") }) {
            throw IOException("Invalid HLS playlist")
        }

        var mediaSeq = 0L
        var initMapUrl: String? = null
        var currentKeyMethod = "NONE"
        var currentKeyUrl: String? = null
        var currentKeyIv: ByteArray? = null
        var nextByteRangeOffset = 0L
        var pendingRangeHeader: String? = null
        val segments = mutableListOf<HlsSegment>()

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }

                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val m = BYTERANGE_REGEX.find(line)
                    val len = m?.groupValues?.getOrNull(1)?.toLongOrNull()
                    if (len != null && len > 0L) {
                        val start = m.groupValues.getOrNull(2)?.toLongOrNull() ?: nextByteRangeOffset
                        val end = start + len - 1L
                        pendingRangeHeader = "bytes=$start-$end"
                        nextByteRangeOffset = end + 1L
                    }
                }

                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                    if (!uri.isNullOrBlank()) {
                        initMapUrl = resolveUrl(finalPlaylistUrl, uri)
                    }
                }

                line.startsWith("#EXT-X-KEY:") -> {
                    val method = METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)?.uppercase(Locale.US) ?: "NONE"
                    currentKeyMethod = method
                    when (method) {
                        "NONE" -> {
                            currentKeyUrl = null
                            currentKeyIv = null
                        }
                        "AES-128" -> {
                            val keyUri = URI_ATTR_REGEX.find(line)?.groupValues?.getOrNull(1)
                            currentKeyUrl = keyUri?.let { resolveUrl(finalPlaylistUrl, it) }
                            val ivHex = IV_REGEX.find(line)?.groupValues?.getOrNull(1)
                            currentKeyIv = ivHex?.let { hexToBytes(it) }
                        }
                        else -> {
                            throw IOException("Stream uses DRM encryption ($method) and cannot be downloaded")
                        }
                    }
                }

                line.isNotBlank() && !line.startsWith('#') -> {
                    val segUrl = resolveUrl(finalPlaylistUrl, line)
                    segments.add(
                        HlsSegment(
                            index = segments.size,
                            url = segUrl,
                            sequenceNumber = mediaSeq + segments.size,
                            keyUrl = if (currentKeyMethod == "AES-128") currentKeyUrl else null,
                            keyIv = if (currentKeyMethod == "AES-128") currentKeyIv else null,
                            byteRangeHeader = pendingRangeHeader,
                        ),
                    )
                    pendingRangeHeader = null
                }
            }
        }

        if (segments.isEmpty()) {
            throw IOException("HLS playlist contains no downloadable segments")
        }

        val segDir = File(tempDir, "hls_segs").apply { mkdirs() }
        val keyCache = mutableMapOf<String, ByteArray>()
        val uniqueKeyUrls = segments.mapNotNull { it.keyUrl }.distinct()
        for (kUrl in uniqueKeyUrls) {
            keyCache[kUrl] = fetchBytes(kUrl, referer, cookie)
                ?: throw IOException("Failed to fetch AES-128 decryption key")
        }

        val isFmp4 = initMapUrl != null
        val targetOut = if (isFmp4 && outputFile.extension.equals("ts", ignoreCase = true)) {
            File(outputFile.parentFile, outputFile.nameWithoutExtension + ".mp4")
        } else {
            outputFile
        }

        val initBytes = initMapUrl?.let { fetchBytes(it, referer, cookie) }
        val totalSegments = segments.size
        val completedCount = AtomicInteger(0)
        val totalBytes = AtomicLong(initBytes?.size?.toLong() ?: 0L)
        val semaphore = Semaphore(concurrency.coerceIn(1, 8))

        coroutineScope {
            segments.map { seg ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val partFile = File(segDir, String.format(Locale.US, "seg_%06d.bin", seg.index))
                        val keyBytes = seg.keyUrl?.let {
                            keyCache[it] ?: throw IOException("Missing AES-128 key for segment ${seg.index}")
                        }
                        val iv = if (keyBytes != null) seg.keyIv ?: sequenceToIv(seg.sequenceNumber) else null
                        val written = downloadSegmentToFile(seg.url, partFile, referer, cookie, keyBytes, iv, seg.byteRangeHeader)
                            ?: throw IOException("Failed to download segment ${seg.index + 1}/$totalSegments")
                        val doneCount = completedCount.incrementAndGet()
                        val bytesNow = totalBytes.addAndGet(written)
                        val pct = ((doneCount.toFloat() / totalSegments.toFloat()) * 96f).coerceIn(0f, 96f)
                        onProgress(bytesNow, pct)
                    }
                }
            }.awaitAll()
        }

        targetOut.parentFile?.mkdirs()
        FileOutputStream(targetOut).use { out ->
            if (initBytes != null) out.write(initBytes)
            val buf = ByteArray(64 * 1024)
            for (i in 0 until totalSegments) {
                coroutineContext.ensureActive()
                val partFile = File(segDir, String.format(Locale.US, "seg_%06d.bin", i))
                partFile.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                    }
                }
                partFile.delete()
            }
        }
        onProgress(targetOut.length(), 100f)
        targetOut
    }

    private fun parsePlaylistDurationSeconds(lines: List<String>): Long {
        var total = 0.0
        for (line in lines) {
            if (line.startsWith("#EXTINF:")) {
                val sec = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                if (sec != null && sec > 0.0) total += sec
            }
        }
        return total.toLong().coerceAtLeast(0L)
    }

    private fun sequenceToIv(seq: Long): ByteArray {
        val iv = ByteArray(16)
        var v = seq
        for (i in 15 downTo 8) {
            iv[i] = (v and 0xFFL).toByte()
            v = v ushr 8
        }
        return iv
    }

    private fun hexToBytes(hex: String): ByteArray? = runCatching {
        val padded = hex.padStart(32, '0').takeLast(32)
        val out = ByteArray(16)
        for (i in 0 until 16) {
            out[i] = padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        out
    }.getOrNull()

    private fun resolveUrl(baseUrl: String, relative: String): String {
        if (relative.startsWith("http://", true) || relative.startsWith("https://", true)) {
            return relative
        }
        return runCatching { URI(baseUrl).resolve(relative).toString() }.getOrDefault(relative)
    }

    private fun guessTitleFromUrl(url: String): String {
        val seg = runCatching { URI(url).path.substringAfterLast('/') }.getOrDefault("")
            .substringBeforeLast('.')
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
        return if (seg.isNotBlank() && seg.length > 2) seg else "HLS Stream"
    }

    private fun fetchText(url: String, referer: String?, cookie: String?): String? =
        fetchTextWithUrl(url, referer, cookie)?.first

    private fun fetchTextWithUrl(url: String, referer: String?, cookie: String?): Pair<String, String>? {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", WebMediaExtractor.MOBILE_USER_AGENT)
            if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                body to resp.request.url.toString()
            }
        }.getOrNull()
    }

    private suspend fun downloadSegmentToFile(
        url: String,
        target: File,
        referer: String?,
        cookie: String?,
        keyBytes: ByteArray?,
        iv: ByteArray?,
        byteRangeHeader: String? = null,
    ): Long? {
        var retryAfterMs = 0L
        repeat(3) { attempt ->
            retryAfterMs = 0L
            val res = runCatching {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", WebMediaExtractor.MOBILE_USER_AGENT)
                if (!referer.isNullOrBlank()) builder.header("Referer", referer)
                if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
                if (!byteRangeHeader.isNullOrBlank()) builder.header("Range", byteRangeHeader)
                httpClient.newCall(builder.build()).execute().use { resp ->
                    if (resp.code == 429) {
                        val hdr = resp.header("Retry-After")?.trim()?.toLongOrNull()
                        retryAfterMs = ((hdr ?: (1L + attempt)) * 1000L).coerceIn(1000L, 10_000L)
                        return@use null
                    }
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body ?: return@use null
                    val rawStream = body.byteStream()
                    val inStream = if (keyBytes != null && iv != null) {
                        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
                        CipherInputStream(rawStream, cipher)
                    } else {
                        rawStream
                    }
                    var written = 0L
                    inStream.use { input ->
                        FileOutputStream(target).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buf)
                                if (n == -1) break
                                out.write(buf, 0, n)
                                written += n
                            }
                        }
                    }
                    written
                }
            }
            res.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
            }
            val ok = res.getOrNull()
            if (ok != null) return ok
            if (attempt < 2) delay(if (retryAfterMs > 0L) retryAfterMs else 400L * (attempt + 1))
        }
        return null
    }

    private fun fetchBytes(url: String, referer: String?, cookie: String?): ByteArray? {
        return runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", WebMediaExtractor.MOBILE_USER_AGENT)
            if (!referer.isNullOrBlank()) builder.header("Referer", referer)
            if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()
            }
        }.getOrNull()
    }
}
