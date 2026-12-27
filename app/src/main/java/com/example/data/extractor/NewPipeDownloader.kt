package com.example.data.extractor

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import com.example.data.network.VeloHttpClient
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class NewPipeDownloader private constructor() : Downloader() {

    // HTTP/2 client for fast NewPipeExtractor metadata/API requests
    val client: OkHttpClient = VeloHttpClient.base.newBuilder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 12
            },
        )
        .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Dedicated HTTP/1.1 client for media downloads so parallel Range chunks open
    // separate TCP sockets instead of multiplexing onto a single HTTP/2 connection.
    private val downloadClient: OkHttpClient = VeloHttpClient.base.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            },
        )
        .connectionPool(ConnectionPool(16, 2, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val dataToSend = request.dataToSend()
        val body = dataToSend?.toRequestBody(null)

        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .method(method, body)
            .header("User-Agent", USER_AGENT)

        for ((key, values) in request.headers()) {
            builder.removeHeader(key)
            for (value in values) {
                builder.addHeader(key, value)
            }
        }

        client.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }
            val respBody = resp.body?.string()
            val latestUrl = resp.request.url.toString()
            return Response(
                resp.code,
                resp.message,
                resp.headers.toMultimap(),
                respBody,
                latestUrl,
            )
        }
    }

    fun downloadFile(
        url: String,
        destFile: File,
        expectedTotalBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Long {
        if (expectedTotalBytes > CHUNK_THRESHOLD_BYTES) {
            val chunkedResult = runCatching {
                downloadChunked(url, destFile, expectedTotalBytes, onProgress)
            }
            if (chunkedResult.isSuccess) {
                return chunkedResult.getOrThrow()
            }
            val err = chunkedResult.exceptionOrNull()
            if (err is InterruptedException) throw err
            if (err?.message?.contains("403") == true) throw err
        }
        return downloadSingleStream(url, destFile, expectedTotalBytes, onProgress)
    }

    private fun downloadChunked(
        url: String,
        destFile: File,
        totalBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Long {
        val ranges = mutableListOf<Pair<Long, Long>>()
        var offset = 0L
        while (offset < totalBytes) {
            val end = minOf(offset + CHUNK_SIZE_BYTES - 1L, totalBytes - 1L)
            ranges.add(offset to end)
            offset = end + 1L
        }

        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(totalBytes)
        }

        val nextChunk = AtomicInteger(0)
        val totalDownloaded = AtomicLong(0L)
        val targetWorkers = when {
            totalBytes < MEDIUM_STREAM_BYTES -> 2
            totalBytes < LARGE_STREAM_BYTES -> 4
            else -> PARALLEL_CHUNKS
        }
        val workerCount = minOf(targetWorkers, ranges.size)
        val pool = Executors.newFixedThreadPool(workerCount)

        try {
            val tasks = (0 until workerCount).map {
                Callable<Unit> {
                    val buffer = ByteArray(256 * 1024)
                    RandomAccessFile(destFile, "rw").use { raf ->
                        while (true) {
                            if (Thread.currentThread().isInterrupted) {
                                throw InterruptedException("Download cancelled")
                            }
                            val idx = nextChunk.getAndIncrement()
                            if (idx >= ranges.size) break
                            val (start, end) = ranges[idx]
                            downloadRangeWithRetry(url, raf, start, end, buffer) { delta ->
                                val current = totalDownloaded.addAndGet(delta)
                                onProgress(current, maxOf(totalBytes, current))
                            }
                        }
                    }
                }
            }
            val futures = tasks.map { pool.submit(it) }
            for (future in futures) {
                try {
                    future.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: Exception) {
                    val cause = e.cause
                    if (cause is InterruptedException) throw cause
                    if (cause is IOException) throw cause
                    throw IOException(cause?.message ?: e.message ?: "Chunk download failed", cause ?: e)
                }
            }
            return totalDownloaded.get()
        } finally {
            pool.shutdownNow()
            try {
                pool.awaitTermination(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun downloadRangeWithRetry(
        url: String,
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        buffer: ByteArray,
        onDelta: (Long) -> Unit,
    ) {
        var lastError: Exception? = null
        for (attempt in 0..3) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("Download cancelled")
            }
            var writtenThisAttempt = 0L
            try {
                val reqBuilder = okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=$start-$end")
                if (attempt > 0) {
                    reqBuilder.header("Connection", "close")
                }
                val req = reqBuilder.build()

                downloadClient.newCall(req).execute().use { resp ->
                    if (resp.code != 206) {
                        throw IOException("Range unsupported (HTTP ${resp.code})")
                    }
                    val contentRange = resp.header("Content-Range")
                    if (contentRange != null && !contentRange.startsWith("bytes $start-")) {
                        throw IOException("Unexpected Content-Range: $contentRange")
                    }
                    val body = resp.body ?: throw IOException("Empty range body")
                    body.byteStream().use { input ->
                        raf.seek(start)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) {
                                throw InterruptedException("Download cancelled")
                            }
                            val read = input.read(buffer)
                            if (read == -1) break
                            raf.write(buffer, 0, read)
                            writtenThisAttempt += read
                            onDelta(read.toLong())
                        }
                    }
                }
                return
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (writtenThisAttempt > 0L) {
                    onDelta(-writtenThisAttempt)
                }
                lastError = e
                if (attempt < 3) {
                    Thread.sleep(400L * (1 shl attempt))
                }
            }
        }
        throw lastError ?: IOException("Range download failed")
    }

    private fun downloadSingleStream(
        url: String,
        destFile: File,
        expectedTotalBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Long {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Encoding", "identity")
            .build()

        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download failed with HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength().takeIf { it > 0L } ?: expectedTotalBytes
            val buffer = ByteArray(256 * 1024)
            var downloaded = 0L

            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, maxOf(contentLength, downloaded))
                    }
                    output.flush()
                }
            }
            return downloaded
        }
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
        private const val CHUNK_SIZE_BYTES = 1024L * 1024L // 1 MB chunks keep tail balanced & inside CDN burst
        private const val CHUNK_THRESHOLD_BYTES = 2L * 1024L * 1024L
        private const val PARALLEL_CHUNKS = 6
        private const val MEDIUM_STREAM_BYTES = 5L * 1024L * 1024L
        private const val LARGE_STREAM_BYTES = 25L * 1024L * 1024L

        val instance: NewPipeDownloader by lazy { NewPipeDownloader() }
    }
}
