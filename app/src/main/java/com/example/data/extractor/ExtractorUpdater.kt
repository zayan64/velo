package com.example.data.extractor

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

object ExtractorUpdater {
    private const val WORK_NAME = "yt-dlp-update"
    private const val PREFS_NAME = "velo_extractor_prefs"
    private const val KEY_LAST_ERROR_UPDATE_MS = "last_error_update_ms"
    private const val ERROR_UPDATE_COOLDOWN_MS = 6L * 60L * 60L * 1000L

    private val lock = Mutex()

    suspend fun update(
        context: Context,
        channel: YoutubeDL.UpdateChannel = YoutubeDL.UpdateChannel.NIGHTLY,
    ): YoutubeDL.UpdateStatus? = lock.withLock {
        withContext(Dispatchers.IO) {
            val binary = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
            val backup = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp.bak")
            runCatching {
                if (binary.exists() && binary.length() > 0L) {
                    binary.copyTo(backup, overwrite = true)
                }
            }

            val status = runCatching {
                YoutubeDL.getInstance().updateYoutubeDL(context, channel)
            }.getOrNull()

            if (status == null) {
                runCatching {
                    if (backup.exists() && backup.length() > 0L) {
                        backup.copyTo(binary, overwrite = true)
                    }
                }
            } else {
                runCatching { backup.delete() }
            }
            status
        }
    }

    suspend fun updateIfCooldownElapsed(
        context: Context,
        channel: YoutubeDL.UpdateChannel = YoutubeDL.UpdateChannel.NIGHTLY,
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_ERROR_UPDATE_MS, 0L)
        if (now - last < ERROR_UPDATE_COOLDOWN_MS) return false
        val status = update(context, channel)
        if (status != null) {
            prefs.edit().putLong(KEY_LAST_ERROR_UPDATE_MS, now).apply()
        }
        return status == YoutubeDL.UpdateStatus.DONE
    }

    fun scheduleUpdates(context: Context) {
        val request = PeriodicWorkRequestBuilder<UpdateWorker>(12L, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }
}

class UpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return if (ExtractorUpdater.update(applicationContext) != null) {
            Result.success()
        } else {
            Result.retry()
        }
    }
}
