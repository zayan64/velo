package com.example

import android.app.Application
import com.example.data.extractor.NewPipeDownloader
import com.example.data.local.HistoryDatabase
import com.example.data.repository.HistoryRepository
import com.example.data.repository.YoutubeDlRepository
import org.schabi.newpipe.extractor.NewPipe
import kotlin.concurrent.thread

class VeloApp : Application() {
    val database: HistoryDatabase by lazy { HistoryDatabase.getInstance(this) }
    val historyRepository: HistoryRepository by lazy { HistoryRepository(database.historyDao()) }
    val youtubeDlRepository: YoutubeDlRepository by lazy { YoutubeDlRepository(this) }

    override fun onCreate() {
        super.onCreate()
        NewPipe.init(NewPipeDownloader.instance)
        thread(isDaemon = true, name = "velo-cache-clean") {
            runCatching {
                cacheDir.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("dl_") }
                    ?.forEach { it.deleteRecursively() }
            }
        }
    }
}
