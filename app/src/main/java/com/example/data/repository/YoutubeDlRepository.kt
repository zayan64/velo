package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.VeloApp
import com.example.data.extractor.FormatParser
import com.example.data.extractor.VideoMetadata
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class YoutubeDlRepository(
    private val context: Context,
) {
    private val prefs by lazy {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val updateMutex = Mutex()

    suspend fun silentlyUpdateIfStale(force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        updateMutex.withLock {
            val app = context.applicationContext as? VeloApp
            if (app != null && !app.ensureEngineInitialized(context)) {
                return@withLock false
            }
            val now = System.currentTimeMillis()
            val lastCheck = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
            if (!force && (now - lastCheck) < UPDATE_INTERVAL_MILLIS) {
                return@withLock false
            }

            return@withLock try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context.applicationContext,
                    YoutubeDL.UpdateChannel.STABLE,
                )
                prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, now).apply()
                Log.d(TAG, "yt-dlp silent update status: $status")
                true
            } catch (e: Exception) {
                Log.w(TAG, "Silent yt-dlp update failed", e)
                false
            }
        }
    }

    suspend fun fetchVideoMetadata(
        rawUrl: String,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("URL cannot be empty"))
        }

        val app = context.applicationContext as? VeloApp
        if (app != null && !app.ensureEngineInitialized(context)) {
            return@withContext Result.failure(IllegalStateException("Video engine failed to initialize"))
        }

        try {
            val metadata = executeGetInfo(url)
            Result.success(metadata)
        } catch (firstError: Exception) {
            Log.w(TAG, "Initial fetch failed; updating extractor and retrying", firstError)
            onUpdatingExtractor()
            silentlyUpdateIfStale(force = true)
            try {
                val retriedMetadata = executeGetInfo(url)
                Result.success(retriedMetadata)
            } catch (retryError: Exception) {
                Result.failure(retryError)
            }
        }
    }

    private fun executeGetInfo(url: String): VideoMetadata {
        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--skip-download")
        }
        val info = YoutubeDL.getInstance().getInfo(request)
        return FormatParser.parse(url, info)
    }

    companion object {
        private const val TAG = "YoutubeDlRepository"
        private const val PREFS_NAME = "velo_extractor_prefs"
        private const val KEY_LAST_UPDATE_CHECK = "last_ytdlp_update_ms"
        private const val UPDATE_INTERVAL_MILLIS = 24L * 60L * 60L * 1000L
    }
}
