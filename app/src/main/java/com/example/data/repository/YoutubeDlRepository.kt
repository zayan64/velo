package com.example.data.repository

import com.example.data.extractor.FormatParser
import com.example.data.extractor.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo

class YoutubeDlRepository {
    suspend fun fetchVideoMetadata(
        rawUrl: String,
        onUpdatingExtractor: () -> Unit = {},
    ): Result<VideoMetadata> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (url.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("URL cannot be empty"))
        }

        try {
            val streamInfo = StreamInfo.getInfo(ServiceList.YouTube, url)
            val metadata = FormatParser.fromStreamInfo(url, streamInfo)
            Result.success(metadata)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
