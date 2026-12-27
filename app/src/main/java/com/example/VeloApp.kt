package com.example

import android.app.Application
import com.example.data.extractor.ExtractorUpdater
import com.example.data.extractor.NewPipeDownloader
import com.example.data.local.HistoryDatabase
import com.example.data.repository.HistoryRepository
import com.example.data.repository.YoutubeDlRepository
import com.yausername.youtubedl_android.YoutubeDL
import org.schabi.newpipe.extractor.NewPipe
import kotlin.concurrent.thread

class VeloApp : Application() {
    val database: HistoryDatabase by lazy { HistoryDatabase.getInstance(this) }
    val historyRepository: HistoryRepository by lazy { HistoryRepository(database.historyDao()) }
    val youtubeDlRepository: YoutubeDlRepository by lazy { YoutubeDlRepository(this) }

    @Volatile
    var isYoutubeDlReady: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        NewPipe.init(NewPipeDownloader.instance)
        runCatching { ExtractorUpdater.scheduleUpdates(this) }
        thread(isDaemon = true, name = "velo-ytdlp-init") {
            ensureYoutubeDlInitialized()
        }
        thread(isDaemon = true, name = "velo-cache-clean") {
            runCatching {
                val cutoffMs = System.currentTimeMillis() - 86_400_000L
                cacheDir.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("dl_") && it.lastModified() < cutoffMs }
                    ?.forEach { it.deleteRecursively() }
            }
        }
    }

    @Synchronized
    fun ensureYoutubeDlInitialized(): Boolean {
        if (!isYoutubeDlReady) {
            runCatching {
                YoutubeDL.getInstance().init(this)
                isYoutubeDlReady = true
            }
        }
        return isYoutubeDlReady
    }
}
