package com.example.data.repository

import com.example.data.local.DownloadHistoryEntity
import com.example.data.local.HistoryDao
import kotlinx.coroutines.flow.Flow

class HistoryRepository(
    private val historyDao: HistoryDao,
) {
    val historyItems: Flow<List<DownloadHistoryEntity>> = historyDao.observeAll()

    suspend fun insert(entry: DownloadHistoryEntity): Long = historyDao.insert(entry)

    suspend fun deleteById(id: Long) = historyDao.deleteById(id)
}
