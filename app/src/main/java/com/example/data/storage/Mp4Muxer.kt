package com.example.data.storage

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer

object Mp4Muxer {
    fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        onProgress: (percent: Float) -> Unit = {},
    ) {
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxInternal(videoFile, audioFile, muxer, onProgress)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    fun muxToFd(
        videoFile: File,
        audioFile: File,
        outputFd: FileDescriptor,
        onProgress: (percent: Float) -> Unit = {},
    ) {
        val muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxInternal(videoFile, audioFile, muxer, onProgress)
    }

    private fun muxInternal(
        videoFile: File,
        audioFile: File,
        muxer: MediaMuxer,
        onProgress: (percent: Float) -> Unit,
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIndex = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("No video track found")
            val audioTrackIndex = findTrack(audioExtractor, "audio/")
                ?: throw IllegalStateException("No audio track found")

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIndex)

            val totalDurationUs = maxOf(
                runCatching { videoFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L),
                runCatching { audioFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L),
            )

            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()

            var hasVideo = videoExtractor.sampleTrackIndex >= 0
            var hasAudio = audioExtractor.sampleTrackIndex >= 0
            var lastProgressMs = 0L

            // Interleave video and audio samples chronologically to avoid MPEG4Writer
            // buffering/reordering huge multi-hour track gaps.
            while (hasVideo || hasAudio) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("Merge cancelled")
                }

                val videoTime = if (hasVideo) videoExtractor.sampleTime else Long.MAX_VALUE
                val audioTime = if (hasAudio) audioExtractor.sampleTime else Long.MAX_VALUE

                if (hasVideo && videoTime <= audioTime) {
                    bufferInfo.offset = 0
                    bufferInfo.size = videoExtractor.readSampleData(buffer, 0)
                    if (bufferInfo.size < 0) {
                        hasVideo = false
                    } else {
                        bufferInfo.presentationTimeUs = videoTime
                        bufferInfo.flags = videoExtractor.sampleFlags
                        muxer.writeSampleData(outVideoTrack, buffer, bufferInfo)
                        hasVideo = videoExtractor.advance()
                    }
                } else if (hasAudio) {
                    bufferInfo.offset = 0
                    bufferInfo.size = audioExtractor.readSampleData(buffer, 0)
                    if (bufferInfo.size < 0) {
                        hasAudio = false
                    } else {
                        bufferInfo.presentationTimeUs = audioTime
                        bufferInfo.flags = audioExtractor.sampleFlags
                        muxer.writeSampleData(outAudioTrack, buffer, bufferInfo)
                        hasAudio = audioExtractor.advance()
                    }
                }

                if (totalDurationUs > 0L) {
                    val now = System.currentTimeMillis()
                    if (now - lastProgressMs >= 250L) {
                        lastProgressMs = now
                        val currentUs = minOf(videoTime, audioTime).coerceAtLeast(0L)
                        val pct = ((currentUs.toDouble() / totalDurationUs.toDouble()) * 100.0)
                            .toFloat()
                            .coerceIn(0f, 99f)
                        onProgress(pct)
                    }
                }
            }
            onProgress(100f)
        } finally {
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(prefix)) return i
        }
        return null
    }
}
