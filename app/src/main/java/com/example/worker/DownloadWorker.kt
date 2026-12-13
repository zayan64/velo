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
import com.example.data.local.DownloadHistoryEntity
import com.example.data.local.DownloadStatus
import com.example.data.storage.MediaStoreSaver
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
        val formatSelector = inputData.getString(KEY_FORMAT_SELECTOR).orEmpty()
        val estimatedSizeBytes = inputData.getLong(KEY_ESTIMATED_SIZE_BYTES, 0L)

        if (videoUrl.isBlank() || formatSelector.isBlank()) {
            return@withContext Result.failure(
                workDataOf(KEY_ERROR_MESSAGE to "Invalid download parameters"),
            )
        }

        ensureNotificationChannel()
        val initialTotalMb = bytesToMb(estimatedSizeBytes)
        setForeground(
            createForegroundInfo(
                title = title,
                percent = 0,
                indeterminate = true,
                statusText = applicationContext.getString(R.string.status_preparing),
            ),
        )
        setProgress(
            workDataOf(
                KEY_PROGRESS_PERCENT to 0f,
                KEY_DOWNLOADED_MB to 0f,
                KEY_TOTAL_MB to initialTotalMb,
                KEY_SPEED to "",
                KEY_STAGE to STAGE_PREPARING,
            ),
        )

        val app = applicationContext as VeloApp
        if (!app.ensureEngineInitialized(applicationContext)) {
            val msg = "Download engine initialization failed"
            recordFailure(app, videoUrl, title, thumbnailUrl, qualityLabel, estimatedSizeBytes, msg)
            showCompletionNotification(title, success = false, message = msg)
            return@withContext Result.failure(workDataOf(KEY_ERROR_MESSAGE to msg))
        }

        val processId = id.toString()
        val tempDir = File(applicationContext.cacheDir, "dl_$processId").apply { mkdirs() }
        val safeBaseName = MediaStoreSaver.sanitizeFilename(title)
        val outputTemplate = File(tempDir, "$safeBaseName.%(ext)s").absolutePath

        try {
            val request = YoutubeDLRequest(videoUrl).apply {
                addOption("--no-playlist")
                addOption("--extractor-args", "youtube:player_client=android_vr,ios,web")
                addOption("-f", formatSelector)
                addOption("--merge-output-format", "mp4")
                addOption("--newline")
                addOption("--progress")
                addOption("--progress-delta", "0.25")
                addOption("-o", outputTemplate)
            }

            var latestTotalMb = initialTotalMb
            var lastProgressEmitMs = 0L

            executeCancellable(request, processId) { progress, _, line ->
                val now = System.currentTimeMillis()
                val stage = when {
                    line.contains("[Merger]", ignoreCase = true) ||
                        line.contains("Merging formats", ignoreCase = true) ||
                        line.contains("[Fixup", ignoreCase = true) -> STAGE_MERGING

                    else -> STAGE_DOWNLOADING
                }

                val parsedLine = parseYtDlpLine(line)
                if (parsedLine.totalMb > 0f) {
                    latestTotalMb = parsedLine.totalMb
                }
                val effectiveProgress = if (progress >= 0f) progress else parsedLine.percent
                val clampedPercent = effectiveProgress.coerceIn(0f, 100f)
                val downloadedMb = if (latestTotalMb > 0f) {
                    (latestTotalMb * (clampedPercent / 100f)).coerceAtMost(latestTotalMb)
                } else {
                    0f
                }

                if (now - lastProgressEmitMs >= 150L || stage == STAGE_MERGING || clampedPercent >= 100f) {
                    lastProgressEmitMs = now
                    DownloadProgressBus.update(
                        LiveDownloadProgress(
                            workId = processId,
                            progressPercent = clampedPercent,
                            downloadedMb = downloadedMb,
                            totalMb = latestTotalMb,
                            speed = parsedLine.speed,
                            stage = stage,
                        ),
                    )
                    setProgressAsync(
                        workDataOf(
                            KEY_PROGRESS_PERCENT to clampedPercent,
                            KEY_DOWNLOADED_MB to downloadedMb,
                            KEY_TOTAL_MB to latestTotalMb,
                            KEY_SPEED to parsedLine.speed,
                            KEY_STAGE to stage,
                        ),
                    )
                }

                if (now - lastNotificationUpdateMs >= 450L || stage == STAGE_MERGING) {
                    lastNotificationUpdateMs = now
                    val statusLine = if (stage == STAGE_MERGING) {
                        applicationContext.getString(R.string.status_merging)
                    } else {
                        buildNotificationProgressText(clampedPercent.toInt(), downloadedMb, latestTotalMb, parsedLine.speed)
                    }
                    setForegroundAsync(
                        createForegroundInfo(
                            title = title,
                            percent = clampedPercent.toInt(),
                            indeterminate = stage == STAGE_MERGING || clampedPercent <= 0f,
                            statusText = statusLine,
                        ),
                    )
                }
            }

            setProgress(
                workDataOf(
                    KEY_PROGRESS_PERCENT to 100f,
                    KEY_DOWNLOADED_MB to latestTotalMb,
                    KEY_TOTAL_MB to latestTotalMb,
                    KEY_SPEED to "",
                    KEY_STAGE to STAGE_SAVING,
                ),
            )
            setForeground(
                createForegroundInfo(
                    title = title,
                    percent = 100,
                    indeterminate = true,
                    statusText = applicationContext.getString(R.string.status_saving),
                ),
            )

            val outputFile = tempDir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.sortedByDescending { it.extension.equals("mp4", ignoreCase = true) }
                ?.firstOrNull()
                ?: throw IllegalStateException("No merged MP4 file produced")

            val saved = MediaStoreSaver.saveVideoToDownloads(
                context = applicationContext,
                sourceFile = outputFile,
                desiredBaseName = safeBaseName,
                qualityLabel = qualityLabel,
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

    private suspend fun executeCancellable(
        request: YoutubeDLRequest,
        processId: String,
        onProgress: (Float, Long, String) -> Unit,
    ) = suspendCancellableCoroutine { continuation ->
        val executor = Executors.newSingleThreadExecutor()
        continuation.invokeOnCancellation {
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            executor.shutdownNow()
        }
        executor.execute {
            try {
                YoutubeDL.getInstance().execute(request, processId) { progress, eta, line ->
                    if (continuation.isActive) {
                        onProgress(progress, eta, line)
                    }
                }
                if (continuation.isActive) {
                    continuation.resume(Unit)
                }
            } catch (t: Throwable) {
                if (continuation.isActive) {
                    continuation.resumeWithException(t)
                }
            } finally {
                executor.shutdown()
            }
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
            .setContentTitle(applicationContext.getString(R.string.notification_title_downloading, title))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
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

    private data class ParsedProgressLine(
        val percent: Float,
        val totalMb: Float,
        val speed: String,
    )

    private fun parseYtDlpLine(line: String): ParsedProgressLine {
        val percentMatch = PERCENT_REGEX.find(line)
        val percent = percentMatch?.groupValues?.getOrNull(1)?.toFloatOrNull() ?: 0f
        val sizeMatch = SIZE_REGEX.find(line)
        val totalMb = if (sizeMatch != null) {
            val value = sizeMatch.groupValues[1].toFloatOrNull() ?: 0f
            val unit = sizeMatch.groupValues[2].uppercase(Locale.US)
            when {
                unit.startsWith("G") -> value * 1024f
                unit.startsWith("K") -> value / 1024f
                else -> value
            }
        } else {
            0f
        }
        val speedMatch = SPEED_REGEX.find(line)
        val speed = speedMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return ParsedProgressLine(percent = percent, totalMb = totalMb, speed = speed)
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
        const val KEY_FORMAT_SELECTOR = "format_selector"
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

        const val STAGE_PREPARING = "PREPARING"
        const val STAGE_DOWNLOADING = "DOWNLOADING"
        const val STAGE_MERGING = "MERGING"
        const val STAGE_SAVING = "SAVING"

        private val PERCENT_REGEX = Regex("""(\d{1,3}(?:\.\d+)?)%""")
        private val SIZE_REGEX = Regex("""of\s+~?\s*([\d.]+)\s*([KMG]?i?B)""", RegexOption.IGNORE_CASE)
        private val SPEED_REGEX = Regex("""at\s+([\d.]+\s*[KMG]?i?B/s)""", RegexOption.IGNORE_CASE)
    }
}
