package com.example.data.extractor

import android.net.Uri
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import com.example.data.network.VeloHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class DirectFileInfo(
    val url: String,
    val fileName: String,
    val mimeType: String,
    val contentLength: Long,
    val supportsRanges: Boolean,
)

object UniversalDownloader {
    private val DIRECT_EXTENSIONS = setOf(
        "mp4", "mkv", "webm", "mov", "avi", "flv", "3gp", "ts",
        "mp3", "m4a", "aac", "ogg", "opus", "flac", "wav",
        "pdf", "zip", "rar", "7z", "tar", "gz", "apk", "xapk",
        "jpg", "jpeg", "png", "webp", "gif", "svg",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "txt", "json", "epub", "iso",
    )

    private val CD_FILENAME_STAR = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
    private val CD_FILENAME = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)

    private val httpClient = VeloHttpClient.base.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val probeClient = httpClient.newBuilder()
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    fun looksLikeDirectExtension(rawUrl: String): Boolean {
        val ext = Uri.parse(rawUrl).lastPathSegment
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.US)
            .orEmpty()
        return ext in DIRECT_EXTENSIONS
    }

    private fun Request.Builder.browser(extra: Map<String, String>) = apply {
        header("User-Agent", WebMediaExtractor.DESKTOP_USER_AGENT)
        extra.forEach { (k, v) -> header(k, v) }
    }

    suspend fun probeDirectFile(
        rawUrl: String,
        headers: Map<String, String> = emptyMap(),
    ): DirectFileInfo? = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return@withContext null
        }

        var headSucceeded = false
        val headResult = runCatching {
            val req = Request.Builder()
                .url(url)
                .head()
                .browser(headers)
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                headSucceeded = true
                buildInfoFromHeaders(
                    finalUrl = resp.request.url.toString(),
                    contentType = resp.header("Content-Type").orEmpty(),
                    contentDisposition = resp.header("Content-Disposition").orEmpty(),
                    contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L,
                    acceptRanges = resp.header("Accept-Ranges").orEmpty(),
                )
            }
        }.getOrNull()

        if (headResult != null) return@withContext headResult
        // Server answered HEAD with 2xx (e.g., text/html page) — don't send a redundant GET
        if (headSucceeded) return@withContext null

        // Fallback probe: GET first byte (for servers that block HEAD)
        runCatching {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Range", "bytes=0-0")
                .browser(headers)
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use null
                val contentRange = resp.header("Content-Range").orEmpty()
                val totalFromRange = contentRange.substringAfterLast('/', "").toLongOrNull() ?: -1L
                val length = if (totalFromRange > 0L) {
                    totalFromRange
                } else {
                    resp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
                val supportsRanges = resp.code == 206 ||
                    resp.header("Accept-Ranges").orEmpty().contains("bytes", ignoreCase = true)
                buildInfoFromHeaders(
                    finalUrl = resp.request.url.toString(),
                    contentType = resp.header("Content-Type").orEmpty(),
                    contentDisposition = resp.header("Content-Disposition").orEmpty(),
                    contentLength = length,
                    acceptRanges = if (supportsRanges) "bytes" else "",
                )
            }
        }.getOrNull()
    }

    private fun buildInfoFromHeaders(
        finalUrl: String,
        contentType: String,
        contentDisposition: String,
        contentLength: Long,
        acceptRanges: String,
    ): DirectFileInfo? {
        val cleanMime = contentType.substringBefore(';').trim().lowercase(Locale.US)
        val hasAttachment = contentDisposition.contains("attachment", ignoreCase = true)
        val isHtml = cleanMime.isEmpty() || cleanMime == "text/html" || cleanMime == "application/xhtml+xml"

        if (isHtml && !hasAttachment && !looksLikeDirectExtension(finalUrl)) {
            return null
        }

        val name = parseFileName(contentDisposition, finalUrl, cleanMime)
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (cleanMime == "application/dash+xml" || ext == "mpd") {
            return null
        }
        val resolvedMime = when {
            cleanMime.isNotBlank() && cleanMime != "application/octet-stream" && !isHtml -> cleanMime
            ext.isNotBlank() -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            else -> "application/octet-stream"
        }

        return DirectFileInfo(
            url = finalUrl,
            fileName = name,
            mimeType = resolvedMime,
            contentLength = contentLength.coerceAtLeast(0L),
            supportsRanges = acceptRanges.contains("bytes", ignoreCase = true),
        )
    }

    private fun parseFileName(contentDisposition: String, url: String, mimeType: String): String {
        CD_FILENAME_STAR.find(contentDisposition)?.groupValues?.getOrNull(1)?.let { encoded ->
            val decoded = runCatching { URLDecoder.decode(encoded.trim(), "UTF-8") }.getOrDefault(encoded.trim())
            if (decoded.isNotBlank()) return decoded
        }
        CD_FILENAME.find(contentDisposition)?.groupValues?.getOrNull(1)?.trim()?.let { raw ->
            if (raw.isNotBlank()) return raw
        }
        val segment = Uri.parse(url).lastPathSegment?.trim().orEmpty()
        if (segment.isNotBlank() && segment.contains('.')) {
            return segment
        }
        val guessedExt = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType).orEmpty()
        val base = segment.ifBlank { "velo_download" }
        return if (guessedExt.isNotBlank()) "$base.$guessedExt" else base
    }

    suspend fun downloadDirectFileParallel(
        url: String,
        outputFile: File,
        expectedSize: Long,
        supportsRanges: Boolean,
        connections: Int = 6,
        headers: Map<String, String> = emptyMap(),
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        outputFile.parentFile?.mkdirs()

        // Fast parallel Range download for files >= 2 MB when server supports byte ranges
        if (supportsRanges && expectedSize >= 2L * 1024L * 1024L && connections > 1) {
            val parallelResult = runCatching {
                RandomAccessFile(outputFile, "rw").use { it.setLength(expectedSize) }

                val downloaded = AtomicLong(0L)
                val chunkSize = (expectedSize + connections - 1) / connections

                coroutineScope {
                    (0 until connections).map { i ->
                        val start = i * chunkSize
                        val end = minOf(start + chunkSize - 1, expectedSize - 1)
                        if (start > end) {
                            async { }
                        } else {
                            async(Dispatchers.IO) {
                                val req = Request.Builder()
                                    .url(url)
                                    .header("Range", "bytes=$start-$end")
                                    .browser(headers)
                                    .build()
                                httpClient.newCall(req).execute().use { resp ->
                                    if (resp.code != 206) {
                                        throw IOException("Range request not honored (HTTP ${resp.code})")
                                    }
                                    val body = resp.body ?: throw IOException("Empty response body")
                                    val buffer = ByteArray(64 * 1024)
                                    RandomAccessFile(outputFile, "rw").use { partRaf ->
                                        partRaf.seek(start)
                                        body.byteStream().use { input ->
                                            while (true) {
                                                coroutineContext.ensureActive()
                                                val read = input.read(buffer)
                                                if (read == -1) break
                                                partRaf.write(buffer, 0, read)
                                                val totalDone = downloaded.addAndGet(read.toLong())
                                                onProgress(totalDone, expectedSize)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
                outputFile
            }
            parallelResult.exceptionOrNull()?.let { err ->
                if (err is CancellationException) throw err
            }
            if (parallelResult.isSuccess) return@withContext outputFile
        }

        // Fallback: single-stream OkHttp download
        val req = Request.Builder()
            .url(url)
            .browser(headers)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download failed (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IOException("Empty response body")
            val total = if (body.contentLength() > 0L) body.contentLength() else expectedSize
            val buffer = ByteArray(64 * 1024)
            var done = 0L
            FileOutputStream(outputFile).use { out ->
                body.byteStream().use { input ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        done += read
                        onProgress(done, total)
                    }
                }
            }
        }
        outputFile
    }
}
