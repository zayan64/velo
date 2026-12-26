package com.example

import android.app.Application
import com.example.data.extractor.NewPipeDownloader
import com.example.data.local.HistoryDatabase
import com.example.data.repository.HistoryRepository
import com.example.data.repository.YoutubeDlRepository
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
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

    @Volatile
    var isAria2cReady: Boolean = false
        private set

    @Volatile
    var isFfmpegReady: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        NewPipe.init(NewPipeDownloader.instance)
        thread(isDaemon = true, name = "velo-ytdlp-init") {
            ensureYoutubeDlInitialized()
        }
        thread(isDaemon = true, name = "velo-cache-clean") {
            runCatching {
                cacheDir.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("dl_") }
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
        if (isYoutubeDlReady && !isFfmpegReady) {
            runCatching {
                FFmpeg.getInstance().init(this)
                isFfmpegReady = true
            }
        }
        if (isYoutubeDlReady && !isAria2cReady) {
            runCatching {
                Aria2c.getInstance().init(this)
                isAria2cReady = true
            }
        }
        return isYoutubeDlReady
    }
}
