package com.example.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.MainActivity
import com.example.R
import com.example.VeloApp
import android.webkit.MimeTypeMap
import com.example.data.extractor.NewPipeDownloader
import com.example.data.extractor.DownloadStrategy
import android.net.Uri
import com.example.data.extractor.HlsDownloader
import com.example.data.extractor.ProtocolDownloaders
import com.example.data.extractor.UniversalDownloader
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.example.data.repository.YoutubeDlRepository
import com.example.data.local.DownloadHistoryEntity
import com.example.data.local.DownloadStatus
import com.example.data.storage.MediaStoreSaver
import com.example.data.storage.Mp4Muxer
import com.example.data.storage.SavedMediaResult
import com.example.data.network.cancelling
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class DownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val notificationId = params.id.hashCode() and 0x7FFFFFFF
    private var lastNotificationUpdateMs = 0L

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val videoUrl = inputData.getString(KEY_VIDEO_URL).orEmpty()
        val title = inputData.getString(KEY_TITLE).orEmpty().ifBlank { "Video" }
        val thumbnailUrl = inputData.getString(KEY_THUMBNAIL_URL).orEmpty()
        val qualityLabel = inputData.getString(KEY_QUALITY_LABEL).orEmpty().ifBlank { "720p" }
        val streamVideoUrl = inputData.getString(KEY_STREAM_VIDEO_URL).orEmpty()
        val streamAudioUrl = inputData.getString(KEY_STREAM_AUDIO_URL).orEmpty().ifBlank { null }
        val expectedVideoBytes = inputData.getLong(KEY_VIDEO_BYTES, 0L)
        val expectedAudioBytes = inputData.getLong(KEY_AUDIO_BYTES, 0L)
        val estimatedSizeBytes = inputData.getLong(KEY_ESTIMATED_SIZE_BYTES, 0L)
        val isAv1 = inputData.getBoolean(KEY_IS_AV1, false)
        val isAudioOnly = inputData.getBoolean(KEY_IS_AUDIO_ONLY, false)
        val formatSelector = inputData.getString(KEY_FORMAT_SELECTOR).orEmpty()
        val referer = inputData.getString(KEY_REFERER).orEmpty().ifBlank { null }
        val cookie = inputData.getString(KEY_COOKIE).orEmpty().ifBlank { null }

        if (videoUrl.isBlank() || streamVideoUrl.isBlank()) {
            return@withContext Result.failure(
                workDataOf(KEY_ERROR_MESSAGE to "Invalid download parameters"),
            )
        }

        ensureNotificationChannel()
        setForeground(
            createForegroundInfo(
                title = title,
                percent = 0,
                indeterminate = true,
                statusText = applicationContext.getString(R.string.status_preparing),
            ),
        )
        runCatching {
            setProgressAsync(
                workDataOf(
                    "meta_title" to title,
                    "meta_quality" to qualityLabel,
                ),
            )
        }

        val app = applicationContext as VeloApp
        val processId = id.toString()
        val tempDir = File(applicationContext.cacheDir, "dl_$processId").apply { mkdirs() }
        val safeBaseName = MediaStoreSaver.sanitizeFilename(title)
        val downloader = NewPipeDownloader.instance
        val strategy = DownloadStrategy.fromSelector(formatSelector, streamVideoUrl)

        try {
            if (strategy is DownloadStrategy.DataUri ||
                strategy is DownloadStrategy.ContentUri ||
                strategy is DownloadStrategy.Ftp ||
                strategy is DownloadStrategy.Sftp ||
                strategy is DownloadStrategy.Rtmp ||
                strategy is DownloadStrategy.Torrent ||
                strategy is DownloadStrategy.UdpRtp
            ) {
                var lastProtoEmit = 0L
                val emitProto: (Long, Long, String) -> Unit = { done, total, speedText ->
                    val now = System.currentTimeMillis()
                    if (now - lastProtoEmit >= 250L || (total > 0L && done >= total)) {
                        lastProtoEmit = now
                        val pct = if (total > 0L) ((done.toDouble() / total.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f) else 0f
                        DownloadProgressBus.update(
                            LiveDownloadProgress(
                                workId = processId,
                                progressPercent = pct,
                                downloadedMb = bytesToMb(done),
                                totalMb = bytesToMb(total),
                                speed = speedText,
                                stage = STAGE_DOWNLOADING,
                            ),
                        )
                        if (now - lastNotificationUpdateMs >= 450L) {
                            lastNotificationUpdateMs = now
                            setProgressAsync(
                                workDataOf(
                                    "meta_title" to title,
                                    "meta_quality" to qualityLabel,
                                    KEY_PROGRESS_PERCENT to pct,
                                    KEY_DOWNLOADED_MB to bytesToMb(done),
                                    KEY_TOTAL_MB to bytesToMb(total),
                                    KEY_SPEED to speedText,
                                    KEY_STAGE to STAGE_DOWNLOADING,
                                ),
                            )
                            notificationManager.notify(
                                notificationId,
                                createForegroundInfo(
                                    title = title,
                                    percent = pct.toInt(),
                                    indeterminate = total <= 0L,
                                    statusText = buildNotificationProgressText(pct.toInt(), bytesToMb(done), bytesToMb(total), speedText),
                                ).notification,
                            )
                        }
                    }
                }

                val saved: SavedMediaResult = when (strategy) {
                    is DownloadStrategy.DataUri -> {
                        val (file, name, mime) = ProtocolDownloaders.decodeDataUri(streamVideoUrl, tempDir)
                        MediaStoreSaver.saveAnyFileToDownloads(applicationContext, file, name, mime)
                    }
                    is DownloadStrategy.ContentUri -> {
                        ProtocolDownloaders.copyContentUriToDownloads(applicationContext, Uri.parse(streamVideoUrl), tempDir) { d, t ->
                            emitProto(d, t, "")
                        }
                    }
                    is DownloadStrategy.Ftp -> {
                        val name = ProtocolDownloaders.fileNameFromUri(streamVideoUrl, safeBaseName)
                        val out = File(tempDir, MediaStoreSaver.sanitizeFilename(name))
                        val f = ProtocolDownloaders.downloadFtp(streamVideoUrl, out) { d, t -> emitProto(d, t, "FTP") }
                        MediaStoreSaver.saveAnyFileToDownloads(applicationContext, f, name, ProtocolDownloaders.guessMimeType(name))
                    }
                    is DownloadStrategy.Sftp -> {
                        val name = ProtocolDownloaders.fileNameFromUri(streamVideoUrl, safeBaseName)
                        val out = File(tempDir, MediaStoreSaver.sanitizeFilename(name))
                        val f = ProtocolDownloaders.downloadSftp(applicationContext, streamVideoUrl, out) { d, t -> emitProto(d, t, "SFTP") }
                        MediaStoreSaver.saveAnyFileToDownloads(applicationContext, f, name, ProtocolDownloaders.guessMimeType(name))
                    }
                    is DownloadStrategy.Rtmp -> {
                        val name = "${safeBaseName}.flv"
                        val out = File(tempDir, name)
                        val f = ProtocolDownloaders.downloadRtmp(streamVideoUrl, out) { d, t -> emitProto(d, t, "RTMP") }
                        MediaStoreSaver.saveAnyFileToDownloads(applicationContext, f, name, "video/x-flv")
                    }
                    is DownloadStrategy.UdpRtp -> {
                        val name = "${safeBaseName}.ts"
                        val out = File(tempDir, name)
                        val f = ProtocolDownloaders.downloadUdpOrRtp(streamVideoUrl, out) { d, t -> emitProto(d, t, "LIVE") }
                        MediaStoreSaver.saveAnyFileToDownloads(applicationContext, f, name, "video/mp2t")
                    }
                    is DownloadStrategy.Torrent -> {
                        val torrentTemp = File(tempDir, "torrent").apply { mkdirs() }
                        val downloaded = if (streamVideoUrl.startsWith("http://", true) || streamVideoUrl.startsWith("https://", true)) {
                            val tFile = File(tempDir, "meta.torrent")
                            UniversalDownloader.downloadDirectFileParallel(streamVideoUrl, tFile, 0L, false, 1) { _, _ -> }
                            ProtocolDownloaders.downloadTorrent(streamVideoUrl, torrentTemp, torrentFile = tFile) { d, t, bps ->
                                val speed = if (bps > 0) String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0)) else "P2P"
                                emitProto(d, t, speed)
                            }
                        } else {
                            ProtocolDownloaders.downloadTorrent(streamVideoUrl, torrentTemp) { d, t, bps ->
                                val speed = if (bps > 0) String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0)) else "P2P"
                                emitProto(d, t, speed)
                            }
                        }
                        MediaStoreSaver.saveAnyFileToDownloads(
                            applicationContext,
                            downloaded,
                            downloaded.name,
                            ProtocolDownloaders.guessMimeType(downloaded.name),
                        )
                    }
                    else -> error("Unhandled protocol strategy: $strategy")
                }

                app.historyRepository.insert(
                    DownloadHistoryEntity(
                        videoUrl = videoUrl,
                        title = title,
                        thumbnailUrl = thumbnailUrl,
                        qualityLabel = qualityLabel,
                        filePath = saved.displayPath,
                        contentUri = saved.contentUri,
                        fileSizeBytes = saved.fileSizeBytes,
                        status = DownloadStatus.COMPLETED,
                    ),
                )
                return@withContext Result.success(
                    workDataOf(
                        KEY_RESULT_FILE_PATH to saved.displayPath,
                        KEY_RESULT_CONTENT_URI to saved.contentUri,
                        KEY_RESULT_FILE_SIZE to saved.fileSizeBytes,
                    ),
                )
            }

            if (strategy is DownloadStrategy.DirectFile || strategy is DownloadStrategy.WebMedia) {
                val headers = buildMap {
                    referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
                    cookie?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
                }
                val directInfo = UniversalDownloader.probeDirectFile(streamVideoUrl, headers = headers)
                val targetName = directInfo?.fileName ?: title
                val mimeType = directInfo?.mimeType ?: "application/octet-stream"
                val expectedSize = directInfo?.contentLength ?: estimatedSizeBytes
                val supportsRanges = directInfo?.supportsRanges ?: false
                val tempOut = File(tempDir, MediaStoreSaver.sanitizeFilename(targetName))

                var lastDirectEmit = 0L
                val downloadedFile = UniversalDownloader.downloadDirectFileParallel(
                    url = directInfo?.url ?: streamVideoUrl,
                    outputFile = tempOut,
                    expectedSize = expectedSize,
                    supportsRanges = supportsRanges,
                    connections = 6,
                    headers = headers,
                ) { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastDirectEmit >= 200L || (total > 0L && done >= total)) {
                        lastDirectEmit = now
                        val pct = if (total > 0L) ((done.toDouble() / total.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f) else 0f
                        DownloadProgressBus.update(
                            LiveDownloadProgress(
                                workId = processId,
                                progressPercent = pct,
                                downloadedMb = bytesToMb(done),
                                totalMb = bytesToMb(total),
                                speed = if (supportsRanges) "6x parallel" else "",
                                stage = STAGE_DOWNLOADING,
                            ),
                        )
                        if (now - lastNotificationUpdateMs >= 450L) {
                            lastNotificationUpdateMs = now
                            setProgressAsync(
                                workDataOf(
                                    "meta_title" to targetName,
                                    "meta_quality" to qualityLabel,
                                    KEY_PROGRESS_PERCENT to pct,
                                    KEY_DOWNLOADED_MB to bytesToMb(done),
                                    KEY_TOTAL_MB to bytesToMb(total),
                                    KEY_SPEED to if (supportsRanges) "6x parallel" else "",
                                    KEY_STAGE to STAGE_DOWNLOADING,
                                ),
                            )
                            notificationManager.notify(
                                notificationId,
                                createForegroundInfo(
                                    title = targetName,
                                    percent = pct.toInt(),
                                    indeterminate = total <= 0L,
                                    statusText = buildNotificationProgressText(pct.toInt(), bytesToMb(done), bytesToMb(total), if (supportsRanges) "6x" else ""),
                                ).notification,
                            )
                        }
                    }
                }

                val saved = MediaStoreSaver.saveAnyFileToDownloads(
                    context = applicationContext,
                    sourceFile = downloadedFile,
                    desiredFileName = targetName,
                    mimeType = mimeType,
                )

                app.historyRepository.insert(
                    DownloadHistoryEntity(
                        videoUrl = videoUrl,
                        title = targetName,
                        thumbnailUrl = thumbnailUrl,
                        selectedQuality = qualityLabel,
                        fileSizeBytes = saved.fileSizeBytes,
                        createdAtMillis = System.currentTimeMillis(),
                        filePath = saved.displayPath,
                        contentUri = saved.contentUri,
                        status = DownloadStatus.COMPLETED,
                    ),
                )
                DownloadProgressBus.clear(processId)
                showCompletionNotification(targetName, success = true, message = saved.displayPath)
                return@withContext Result.success(
                    workDataOf(
                        KEY_RESULT_FILE_PATH to saved.displayPath,
                        KEY_RESULT_CONTENT_URI to saved.contentUri,
                        KEY_RESULT_FILE_SIZE to saved.fileSizeBytes,
                    ),
                )
            }

            if (strategy is DownloadStrategy.HlsStream) {
                val hasSeparateAudio = !streamAudioUrl.isNullOrBlank() && streamAudioUrl != streamVideoUrl
                val videoTempOut = File(tempDir, if (hasSeparateAudio) "hls_video.ts" else "${safeBaseName}_${qualityLabel}.ts")
                var lastHlsEmit = 0L
                val emitHlsProgress: (Long, Float, String) -> Unit = { doneBytes, pct, stageLabel ->
                    val now = System.currentTimeMillis()
                    if (now - lastHlsEmit >= 200L || pct >= 99.9f) {
                        lastHlsEmit = now
                        DownloadProgressBus.update(
                            LiveDownloadProgress(
                                workId = processId,
                                progressPercent = pct,
                                downloadedMb = bytesToMb(doneBytes),
                                totalMb = 0f,
                                speed = "HLS 6×",
                                stage = stageLabel,
                            ),
                        )
                        if (now - lastNotificationUpdateMs >= 450L) {
                            lastNotificationUpdateMs = now
                            setProgressAsync(
                                workDataOf(
                                    "meta_title" to title,
                                    "meta_quality" to qualityLabel,
                                    KEY_PROGRESS_PERCENT to pct,
                                    KEY_DOWNLOADED_MB to bytesToMb(doneBytes),
                                    KEY_TOTAL_MB to 0f,
                                    KEY_SPEED to "HLS 6×",
                                    KEY_STAGE to stageLabel,
                                ),
                            )
                            notificationManager.notify(
                                notificationId,
                                createForegroundInfo(
                                    title = title,
                                    percent = pct.toInt(),
                                    indeterminate = pct <= 0f,
                                    statusText = "${pct.toInt()}% • HLS 6× • ${String.format(Locale.US, "%.1f MB", bytesToMb(doneBytes))}",
                                ).notification,
                            )
                        }
                    }
                }
                val produced = if (hasSeparateAudio) {
                    val audioDir = File(tempDir, "hls_audio_segs").apply { mkdirs() }
                    val vBytes = java.util.concurrent.atomic.AtomicLong(0L)
                    val aBytes = java.util.concurrent.atomic.AtomicLong(0L)
                    val vPct = java.util.concurrent.atomic.AtomicInteger(0)
                    val aPct = java.util.concurrent.atomic.AtomicInteger(0)
                    val pair = coroutineScope {
                        val vJob = async(Dispatchers.IO) {
                            HlsDownloader.downloadHlsStream(
                                playlistUrl = streamVideoUrl,
                                outputFile = videoTempOut,
                                tempDir = tempDir,
                                referer = referer,
                                cookie = cookie,
                                concurrency = 5,
                            ) { doneBytes, pct ->
                                vBytes.set(doneBytes)
                                vPct.set(pct.toInt())
                                emitHlsProgress(doneBytes + aBytes.get(), (vPct.get() * 0.75f + aPct.get() * 0.20f).coerceIn(0f, 94f), STAGE_DOWNLOADING)
                            }
                        }
                        val aJob = async(Dispatchers.IO) {
                            HlsDownloader.downloadHlsStream(
                                playlistUrl = streamAudioUrl!!,
                                outputFile = File(tempDir, "hls_audio.ts"),
                                tempDir = audioDir,
                                referer = referer,
                                cookie = cookie,
                                concurrency = 3,
                            ) { doneBytes, pct ->
                                aBytes.set(doneBytes)
                                aPct.set(pct.toInt())
                                emitHlsProgress(vBytes.get() + doneBytes, (vPct.get() * 0.75f + aPct.get() * 0.20f).coerceIn(0f, 94f), STAGE_DOWNLOADING)
                            }
                        }
                        vJob.await() to aJob.await()
                    }
                    val (videoProduced, audioOut) = pair
                    emitHlsProgress(videoProduced.length() + audioOut.length(), 95f, STAGE_MERGING)
                    val merged = runCatching {
                        Mp4Muxer.muxAuto(
                            context = applicationContext,
                            video = videoProduced,
                            audio = audioOut,
                            outDir = tempDir,
                        )
                    }.getOrNull()
                    if (merged != null && merged.exists() && merged.length() > 0L) {
                        videoProduced.delete()
                        audioOut.delete()
                        merged
                    } else {
                        audioOut.delete()
                        videoProduced
                    }
                } else {
                    HlsDownloader.downloadHlsStream(
                        playlistUrl = streamVideoUrl,
                        outputFile = videoTempOut,
                        tempDir = tempDir,
                        referer = referer,
                        cookie = cookie,
                        concurrency = 6,
                    ) { doneBytes, pct ->
                        emitHlsProgress(doneBytes, pct, if (pct >= 96f) STAGE_SAVING else STAGE_DOWNLOADING)
                    }
                }

                val ext = produced.extension.lowercase(Locale.US).ifBlank { "ts" }
                val mimeType = if (ext == "mp4") "video/mp4" else "video/mp2t"
                val finalName = "${safeBaseName}_${qualityLabel}.$ext"
                val saved = MediaStoreSaver.saveAnyFileToDownloads(
                    context = applicationContext,
                    sourceFile = produced,
                    desiredFileName = finalName,
                    mimeType = mimeType,
                )

                app.historyRepository.insert(
                    DownloadHistoryEntity(
                        videoUrl = videoUrl,
                        title = title,
                        thumbnailUrl = thumbnailUrl,
                        selectedQuality = qualityLabel,
                        fileSizeBytes = saved.fileSizeBytes,
                        createdAtMillis = System.currentTimeMillis(),
                        filePath = saved.displayPath,
                        contentUri = saved.contentUri,
                        status = DownloadStatus.COMPLETED,
                    ),
                )
                DownloadProgressBus.clear(processId)
                showCompletionNotification(title, success = true, message = saved.displayPath)
                return@withContext Result.success(
                    workDataOf(
                        KEY_RESULT_FILE_PATH to saved.displayPath,
                        KEY_RESULT_CONTENT_URI to saved.contentUri,
                        KEY_RESULT_FILE_SIZE to saved.fileSizeBytes,
                    ),
                )
            }
            if (strategy is DownloadStrategy.YtDlp) {
                val ytdlpSelector = strategy.selector
                if (!app.ensureYoutubeDlInitialized()) {
                    throw IllegalStateException("yt-dlp runtime failed to initialize")
                }

                val ytdlpCacheDir = File(applicationContext.cacheDir, "ytdlp").apply { mkdirs() }
                val outTemplate = File(tempDir, "${safeBaseName}_%(title).60s.%(ext)s").absolutePath
                val request = YoutubeDLRequest(videoUrl).apply {
                    addOption("-f", ytdlpSelector)
                    addOption("--no-playlist")
                    addOption("--playlist-items", "1")
                    addOption("--extractor-args", "generic:impersonate")
                    addOption("--no-mtime")
                    addOption("--newline")
                    addOption("--cache-dir", ytdlpCacheDir.absolutePath)
                    addOption("--concurrent-fragments", "4")
                    addOption("--socket-timeout", "15")
                    addOption("--retries", "3")
                    if (!referer.isNullOrBlank()) addOption("--referer", referer)
                    if (!cookie.isNullOrBlank()) addOption("--add-header", "Cookie:$cookie")
                    addOption("-o", outTemplate)
                }

                var lastYtEmit = 0L
                cancelling({ runCatching { YoutubeDL.getInstance().destroyProcessById(processId) } }) {
                    YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                    val now = System.currentTimeMillis()
                    if (now - lastYtEmit >= 250L || progress >= 99.9f) {
                        lastYtEmit = now
                        val pct = progress.coerceIn(0f, 100f)
                        val etaText = if (etaInSeconds > 0L) "${etaInSeconds}s left" else ""
                        DownloadProgressBus.update(
                            LiveDownloadProgress(
                                workId = processId,
                                progressPercent = pct,
                                downloadedMb = 0f,
                                totalMb = 0f,
                                speed = etaText,
                                stage = if (pct >= 99.9f) STAGE_SAVING else STAGE_DOWNLOADING,
                            ),
                        )
                        if (now - lastNotificationUpdateMs >= 500L) {
                            lastNotificationUpdateMs = now
                            notificationManager.notify(
                                notificationId,
                                createForegroundInfo(
                                    title = title,
                                    percent = pct.toInt(),
                                    indeterminate = pct <= 0f,
                                    statusText = "${pct.toInt()}% • ${etaText.ifBlank { line.take(28) }}",
                                ).notification,
                            )
                        }
                    }
                    }
                }

                val producedFiles = tempDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && it.length() > 0L }
                    ?.sortedByDescending { it.length() }
                    .orEmpty()

                val produced = when {
                    producedFiles.isEmpty() -> throw IllegalStateException("yt-dlp completed but no output file was created")
                    producedFiles.size >= 2 && !isAudioOnly -> {
                        val videoPart = producedFiles[0]
                        val audioPart = producedFiles.firstOrNull { it != videoPart && it.extension.lowercase(Locale.US) in setOf("m4a", "mp4", "aac", "opus", "webm") }
                        if (audioPart != null) {
                            Mp4Muxer.muxAuto(
                                context = applicationContext,
                                video = videoPart,
                                audio = audioPart,
                                outDir = tempDir,
                            )
                        } else {
                            videoPart
                        }
                    }
                    else -> producedFiles.first()
                }

                val ext = produced.extension.lowercase(Locale.US).ifBlank { if (isAudioOnly) "m4a" else "mp4" }
                val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: if (isAudioOnly) "audio/mp4" else "video/mp4"
                val finalName = "${safeBaseName}_${qualityLabel}.$ext"

                val saved = MediaStoreSaver.saveAnyFileToDownloads(
                    context = applicationContext,
                    sourceFile = produced,
                    desiredFileName = finalName,
                    mimeType = mimeType,
                )

                app.historyRepository.insert(
                    DownloadHistoryEntity(
                        videoUrl = videoUrl,
                        title = title,
                        thumbnailUrl = thumbnailUrl,
                        selectedQuality = qualityLabel,
                        fileSizeBytes = saved.fileSizeBytes,
                        createdAtMillis = System.currentTimeMillis(),
                        filePath = saved.displayPath,
                        contentUri = saved.contentUri,
                        status = DownloadStatus.COMPLETED,
                    ),
                )
                DownloadProgressBus.clear(processId)
                showCompletionNotification(title, success = true, message = saved.displayPath)
                return@withContext Result.success(
                    workDataOf(
                        KEY_RESULT_FILE_PATH to saved.displayPath,
                        KEY_RESULT_CONTENT_URI to saved.contentUri,
                        KEY_RESULT_FILE_SIZE to saved.fileSizeBytes,
                    ),
                )
            }
            val progressLock = Any()
            var windowStartMs = System.currentTimeMillis()
            var windowStartBytes = 0L
            var smoothedBytesPerSec = 0.0
            var lastEmitMs = 0L

            fun emitProgress(downloadedBytes: Long, totalBytes: Long, stage: String) {
                val now = System.currentTimeMillis()
                var speedStr = ""
                var totalMb = 0f
                var downloadedMb = 0f
                var percent = 0f
                var shouldNotify = false

                synchronized(progressLock) {
                    if (now - lastEmitMs < 150L && stage == STAGE_DOWNLOADING && downloadedBytes < totalBytes) {
                        return
                    }
                    lastEmitMs = now

                    val windowElapsedMs = now - windowStartMs
                    if (windowElapsedMs >= 1000L && downloadedBytes >= windowStartBytes) {
                        val instBps = ((downloadedBytes - windowStartBytes) * 1000.0) / windowElapsedMs.toDouble()
                        smoothedBytesPerSec = if (smoothedBytesPerSec <= 0.0) {
                            instBps
                        } else {
                            smoothedBytesPerSec * 0.35 + instBps * 0.65
                        }
                        if (windowElapsedMs >= 1500L) {
                            windowStartMs = now
                            windowStartBytes = downloadedBytes
                        }
                    } else if (smoothedBytesPerSec <= 0.0 && windowElapsedMs >= 200L) {
                        smoothedBytesPerSec = (downloadedBytes * 1000.0) / windowElapsedMs.toDouble()
                    }

                    val mbPerSec = smoothedBytesPerSec / (1024.0 * 1024.0)
                    val etaText = if (smoothedBytesPerSec > 1024.0 && totalBytes > downloadedBytes) {
                        val remSec = ((totalBytes - downloadedBytes) / smoothedBytesPerSec).toLong().coerceAtLeast(1L)
                        if (remSec >= 60L) " • ${remSec / 60}m ${remSec % 60}s left" else " • ${remSec}s left"
                    } else {
                        ""
                    }
                    speedStr = if (stage == STAGE_DOWNLOADING) {
                        String.format(Locale.US, "%.1f MB/s%s", mbPerSec, etaText)
                    } else {
                        ""
                    }
                    totalMb = bytesToMb(totalBytes)
                    downloadedMb = bytesToMb(downloadedBytes)
                    percent = if (totalBytes > 0L) {
                        ((downloadedBytes.toDouble() / totalBytes.toDouble()) * 100.0).toFloat().coerceIn(0f, 100f)
                    } else {
                        0f
                    }
                    if (now - lastNotificationUpdateMs >= 450L || downloadedBytes >= totalBytes) {
                        lastNotificationUpdateMs = now
                        shouldNotify = true
                    }
                }

                DownloadProgressBus.update(
                    LiveDownloadProgress(
                        workId = processId,
                        progressPercent = percent,
                        downloadedMb = downloadedMb,
                        totalMb = totalMb,
                        speed = speedStr,
                        stage = stage,
                    ),
                )

                if (shouldNotify) {
                    val statusLine = when (stage) {
                        STAGE_MERGING -> applicationContext.getString(R.string.status_merging)
                        STAGE_SAVING -> "${applicationContext.getString(R.string.status_saving)} ${percent.toInt()}%"
                        else -> buildNotificationProgressText(percent.toInt(), downloadedMb, totalMb, speedStr)
                    }
                    setForegroundAsync(
                        createForegroundInfo(
                            title = title,
                            percent = percent.toInt(),
                            indeterminate = (stage != STAGE_DOWNLOADING && stage != STAGE_SAVING) || percent <= 0f,
                            statusText = statusLine,
                        ),
                    )
                }
            }

            fun emitMergeProgress(mergePercent: Float, totalBytes: Long) {
                val now = System.currentTimeMillis()
                val totalMb = bytesToMb(totalBytes)
                val pct = mergePercent.coerceIn(0f, 100f)

                DownloadProgressBus.update(
                    LiveDownloadProgress(
                        workId = processId,
                        progressPercent = pct,
                        downloadedMb = totalMb,
                        totalMb = totalMb,
                        speed = "",
                        stage = STAGE_MERGING,
                    ),
                )

                var shouldNotify = false
                synchronized(progressLock) {
                    if (now - lastNotificationUpdateMs >= 450L || pct >= 100f) {
                        lastNotificationUpdateMs = now
                        shouldNotify = true
                    }
                }
                if (shouldNotify) {
                    val label = if (pct > 0f) {
                        "${applicationContext.getString(R.string.status_merging)} ${pct.toInt()}%"
                    } else {
                        applicationContext.getString(R.string.status_merging)
                    }
                    setForegroundAsync(
                        createForegroundInfo(
                            title = title,
                            percent = pct.toInt(),
                            indeterminate = pct <= 0f,
                            statusText = label,
                        ),
                    )
                }
            }

            var activeVideoUrl = streamVideoUrl
            var activeAudioUrl = streamAudioUrl
            var activeVideoBytes = expectedVideoBytes
            var activeAudioBytes = expectedAudioBytes
            var activeEstimatedBytes = estimatedSizeBytes

            suspend fun downloadAndSave(): SavedMediaResult {
                return if (activeAudioUrl == null) {
                    val ext = if (isAudioOnly) "m4a" else "mp4"
                    val outFile = File(tempDir, "$safeBaseName.$ext")
                    runInterruptible(Dispatchers.IO) {
                        downloader.downloadFile(activeVideoUrl, outFile, activeEstimatedBytes) { dl, total ->
                            emitProgress(dl, maxOf(total, activeEstimatedBytes), STAGE_DOWNLOADING)
                        }
                    }
                    emitProgress(0L, outFile.length(), STAGE_SAVING)
                    MediaStoreSaver.saveVideoToDownloads(
                        context = applicationContext,
                        sourceFile = outFile,
                        desiredBaseName = safeBaseName,
                        qualityLabel = qualityLabel,
                        isAudioOnly = isAudioOnly,
                    ) { copied, total ->
                        emitProgress(copied, total, STAGE_SAVING)
                    }
                } else {
                    val videoFile = File(tempDir, "video.mp4")
                    val audioFile = File(tempDir, "audio.m4a")
                    val combinedExpected = maxOf(activeEstimatedBytes, activeVideoBytes + activeAudioBytes)

                    val videoDl = AtomicLong(0L)
                    val audioDl = AtomicLong(0L)
                    val videoTotal = AtomicLong(activeVideoBytes)
                    val audioTotal = AtomicLong(activeAudioBytes)

                    coroutineScope {
                        val vJob = async(Dispatchers.IO) {
                            runInterruptible(Dispatchers.IO) {
                                downloader.downloadFile(activeVideoUrl, videoFile, activeVideoBytes) { dl, total ->
                                    videoDl.set(dl)
                                    if (total > 0L) videoTotal.set(total)
                                    val grandTotal = maxOf(combinedExpected, videoTotal.get() + audioTotal.get())
                                    emitProgress(dl + audioDl.get(), grandTotal, STAGE_DOWNLOADING)
                                }
                            }
                        }
                        val aJob = async(Dispatchers.IO) {
                            runInterruptible(Dispatchers.IO) {
                                downloader.downloadFile(activeAudioUrl!!, audioFile, activeAudioBytes) { dl, total ->
                                    audioDl.set(dl)
                                    if (total > 0L) audioTotal.set(total)
                                    val grandTotal = maxOf(combinedExpected, videoTotal.get() + audioTotal.get())
                                    emitProgress(videoDl.get() + dl, grandTotal, STAGE_DOWNLOADING)
                                }
                            }
                        }
                        vJob.await()
                        aJob.await()
                    }

                    val actualCombinedBytes = maxOf(combinedExpected, videoFile.length() + audioFile.length())
                    emitMergeProgress(0f, actualCombinedBytes)

                    val mergedFile = File(tempDir, "$safeBaseName.mp4")
                    Mp4Muxer.mux(
                        context = applicationContext,
                        videoFile = videoFile,
                        audioFile = audioFile,
                        outputFile = mergedFile,
                        isAv1 = isAv1,
                    ) { pct ->
                        emitMergeProgress(pct, actualCombinedBytes)
                    }
                    emitProgress(0L, mergedFile.length(), STAGE_SAVING)
                    MediaStoreSaver.saveVideoToDownloads(
                        context = applicationContext,
                        sourceFile = mergedFile,
                        desiredBaseName = safeBaseName,
                        qualityLabel = qualityLabel,
                    ) { copied, total ->
                        emitProgress(copied, total, STAGE_SAVING)
                    }
                }
            }

            val saved: SavedMediaResult = try {
                downloadAndSave()
            } catch (e: Exception) {
                if (e is CancellationException || e.message?.contains("403") != true) {
                    throw e
                }
                val refreshed = YoutubeDlRepository(applicationContext).fetchVideoMetadata(videoUrl, forceRefresh = true).getOrNull()
                    ?: throw e
                val matched = refreshed.options.firstOrNull {
                    it.label == qualityLabel &&
                        it.formatSelector.startsWith("av1_") == isAv1 &&
                        it.formatSelector.startsWith("audio_") == isAudioOnly
                } ?: refreshed.options.firstOrNull { it.label == qualityLabel }
                    ?: throw e

                activeVideoUrl = matched.videoUrl
                activeAudioUrl = matched.audioUrl
                activeVideoBytes = matched.videoBytes
                activeAudioBytes = matched.audioBytes
                activeEstimatedBytes = matched.estimatedSizeBytes
                synchronized(progressLock) {
                    windowStartMs = System.currentTimeMillis()
                    windowStartBytes = 0L
                    smoothedBytesPerSec = 0.0
                }
                downloadAndSave()
            }

            app.historyRepository.insert(
                DownloadHistoryEntity(
                    videoUrl = videoUrl,
                    title = title,
                    thumbnailUrl = thumbnailUrl,
                    selectedQuality = qualityLabel,
                    fileSizeBytes = saved.fileSizeBytes,
                    createdAtMillis = System.currentTimeMillis(),
                    filePath = saved.displayPath,
                    contentUri = saved.contentUri,
                    status = DownloadStatus.COMPLETED,
                ),
            )

            showCompletionNotification(title, success = true, message = saved.displayPath)

            Result.success(
                workDataOf(
                    KEY_RESULT_FILE_PATH to saved.displayPath,
                    KEY_RESULT_CONTENT_URI to saved.contentUri,
                    KEY_RESULT_FILE_SIZE to saved.fileSizeBytes,
                ),
            )
        } catch (cancelled: CancellationException) {
            Log.i(TAG, "Download cancelled: $processId")
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Download failed", e)
            val message = e.message?.take(200) ?: "Unknown download error"
            recordFailure(app, videoUrl, title, thumbnailUrl, qualityLabel, estimatedSizeBytes, message)
            showCompletionNotification(title, success = false, message = message)
            Result.failure(workDataOf(KEY_ERROR_MESSAGE to message))
        } finally {
            DownloadProgressBus.clear(processId)
            runCatching { tempDir.deleteRecursively() }
        }
    }

    private suspend fun recordFailure(
        app: VeloApp,
        videoUrl: String,
        title: String,
        thumbnailUrl: String,
        qualityLabel: String,
        estimatedSizeBytes: Long,
        errorMessage: String,
    ) {
        runCatching {
            app.historyRepository.insert(
                DownloadHistoryEntity(
                    videoUrl = videoUrl,
                    title = title,
                    thumbnailUrl = thumbnailUrl,
                    selectedQuality = qualityLabel,
                    fileSizeBytes = estimatedSizeBytes,
                    createdAtMillis = System.currentTimeMillis(),
                    filePath = "",
                    contentUri = null,
                    status = DownloadStatus.FAILED,
                    errorMessage = errorMessage,
                ),
            )
        }
    }

    private fun createForegroundInfo(
        title: String,
        percent: Int,
        indeterminate: Boolean,
        statusText: String,
    ): ForegroundInfo {
        val notification = buildProgressNotification(title, percent, indeterminate, statusText)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun buildProgressNotification(
        title: String,
        percent: Int,
        indeterminate: Boolean,
        statusText: String,
    ): Notification {
        val launchIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, indeterminate)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun showCompletionNotification(title: String, success: Boolean, message: String) {
        val launchIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            notificationId + 1,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val header = if (success) {
            applicationContext.getString(R.string.notification_title_complete)
        } else {
            applicationContext.getString(R.string.notification_title_failed)
        }
        val icon = if (success) {
            android.R.drawable.stat_sys_download_done
        } else {
            android.R.drawable.stat_notify_error
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("$header: $title")
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            notificationManager.notify(notificationId + 10_000, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                applicationContext.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = applicationContext.getString(R.string.notification_channel_desc)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotificationProgressText(
        percent: Int,
        downloadedMb: Float,
        totalMb: Float,
        speed: String,
    ): String {
        val sizePart = if (totalMb > 0f) {
            String.format(Locale.US, "%.1f / %.1f MB", downloadedMb, totalMb)
        } else {
            "$percent%"
        }
        return if (speed.isNotBlank()) "$percent% • $sizePart • $speed" else "$percent% • $sizePart"
    }

    private fun bytesToMb(bytes: Long): Float {
        if (bytes <= 0L) return 0f
        return (bytes / (1024.0 * 1024.0)).toFloat()
    }

    companion object {
        private const val TAG = "DownloadWorker"
        private const val CHANNEL_ID = "velo_downloads"

        const val KEY_VIDEO_URL = "video_url"
        const val KEY_TITLE = "title"
        const val KEY_THUMBNAIL_URL = "thumbnail_url"
        const val KEY_QUALITY_LABEL = "quality_label"
        const val KEY_STREAM_VIDEO_URL = "stream_video_url"
        const val KEY_STREAM_AUDIO_URL = "stream_audio_url"
        const val KEY_VIDEO_BYTES = "video_bytes"
        const val KEY_AUDIO_BYTES = "audio_bytes"
        const val KEY_ESTIMATED_SIZE_BYTES = "estimated_size_bytes"

        const val KEY_PROGRESS_PERCENT = "progress_percent"
        const val KEY_DOWNLOADED_MB = "downloaded_mb"
        const val KEY_TOTAL_MB = "total_mb"
        const val KEY_SPEED = "speed"
        const val KEY_STAGE = "stage"

        const val KEY_RESULT_FILE_PATH = "result_file_path"
        const val KEY_RESULT_CONTENT_URI = "result_content_uri"
        const val KEY_RESULT_FILE_SIZE = "result_file_size"
        const val KEY_ERROR_MESSAGE = "error_message"
        const val KEY_IS_AV1 = "is_av1"
        const val KEY_IS_AUDIO_ONLY = "is_audio_only"
        const val KEY_FORMAT_SELECTOR = "format_selector"
        const val KEY_REFERER = "referer"
        const val KEY_COOKIE = "cookie"

        const val STAGE_PREPARING = "PREPARING"
        const val STAGE_DOWNLOADING = "DOWNLOADING"
        const val STAGE_MERGING = "MERGING"
        const val STAGE_SAVING = "SAVING"
    }
}
