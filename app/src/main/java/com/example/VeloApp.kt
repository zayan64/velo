package com.example

import android.app.Application
import android.content.Context
import android.util.Log
import com.example.data.local.HistoryDatabase
import com.example.data.repository.HistoryRepository
import com.example.data.repository.YoutubeDlRepository
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VeloApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: HistoryDatabase by lazy { HistoryDatabase.getInstance(this) }
    val historyRepository: HistoryRepository by lazy { HistoryRepository(database.historyDao()) }
    val youtubeDlRepository: YoutubeDlRepository by lazy { YoutubeDlRepository(this) }

    @Volatile
    var isEngineReady: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        initEngineAndScheduleUpdate()
    }

    private fun initEngineAndScheduleUpdate() {
        appScope.launch {
            ensureEngineInitialized(this@VeloApp)
            youtubeDlRepository.silentlyUpdateIfStale()
        }
    }

    @Synchronized
    fun ensureEngineInitialized(context: Context): Boolean {
        if (isEngineReady) return true
        return try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            isEngineReady = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize youtubedl-android", t)
            false
        }
    }

    companion object {
        private const val TAG = "VeloApp"
    }
}
