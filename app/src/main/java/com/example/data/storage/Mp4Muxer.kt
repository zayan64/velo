package com.example.data.storage

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer as Media3Mp4Muxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.concurrent.thread

object Mp4Muxer {
    fun mux(
        context: Context,
        videoFile: File,
        audioFile: File,
        outputFile: File,
        isAv1: Boolean = false,
        onProgress: (percent: Float) -> Unit = {},
    ) {
        val ffmpegResult = runCatching {
            muxWithFfmpeg(context, videoFile, audioFile, outputFile, onProgress)
            if (!outputFile.exists() || outputFile.length() <= 0L) {
                throw IllegalStateException("FFmpeg produced empty output")
            }
        }
        if (ffmpegResult.isSuccess) return
        val ffmpegErr = ffmpegResult.exceptionOrNull()
        if (ffmpegErr is InterruptedException) throw ffmpegErr
        runCatching { outputFile.delete() }

        val media3Result = runCatching {
            muxWithMedia3(videoFile, audioFile, outputFile, onProgress)
            if (!outputFile.exists() || outputFile.length() <= 0L) {
                throw IllegalStateException("Media3 Mp4Muxer produced empty output")
            }
        }
        if (media3Result.isSuccess) return
        val media3Err = media3Result.exceptionOrNull()
        if (media3Err is InterruptedException) throw media3Err
        runCatching { outputFile.delete() }

        if (!isAv1) {
            muxWithFrameworkSequential(videoFile, audioFile, outputFile, onProgress)
        } else {
            throw (media3Err ?: ffmpegErr ?: IOException("AV1 muxing failed"))
        }
    }

    private fun muxWithFfmpeg(
        context: Context,
        videoFile: File,
        audioFile: File,
        outputFile: File,
        onProgress: (percent: Float) -> Unit,
    ) {
        val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        if (!ffmpegBin.exists() || !ffmpegBin.canExecute()) {
            throw IllegalStateException("Native FFmpeg binary unavailable")
        }

        val totalDurationUs = readDurationUs(videoFile).coerceAtLeast(readDurationUs(audioFile))
        val expectedTotalBytes = (videoFile.length() + audioFile.length()).coerceAtLeast(1L)

        onProgress(1f)
        val process = ProcessBuilder(
            ffmpegBin.absolutePath,
            "-y",
            "-v", "error",
            "-i", videoFile.absolutePath,
            "-i", audioFile.absolutePath,
            "-c", "copy",
            "-map", "0:v:0",
            "-map", "1:a:0",
            "-progress", "pipe:1",
            "-nostats",
            outputFile.absolutePath,
        ).start()

        val errorBuffer = StringBuilder()
        val stderrThread = thread(start = true, isDaemon = true, name = "ffmpeg-stderr") {
            runCatching {
                process.errorStream.bufferedReader().use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        if (errorBuffer.length < 1000) {
                            errorBuffer.append(line).append('\n')
                        }
                        line = reader.readLine()
                    }
                }
            }
        }

        try {
            var lastEmitMs = 0L
            process.inputStream.bufferedReader().use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (Thread.currentThread().isInterrupted) {
                        killProcess(process)
                        throw InterruptedException("Merge cancelled")
                    }
                    if (totalDurationUs > 0L && line.startsWith("out_time_us=")) {
                        val us = line.substringAfter('=').trim().toLongOrNull()
                        if (us != null && us >= 0L) {
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 150L) {
                                lastEmitMs = now
                                val pct = ((us.toDouble() / totalDurationUs.toDouble()) * 98.0 + 1.0)
                                    .toFloat()
                                    .coerceIn(1f, 99f)
                                onProgress(pct)
                            }
                        }
                    } else if (totalDurationUs <= 0L && line.startsWith("total_size=")) {
                        val bytes = line.substringAfter('=').trim().toLongOrNull()
                        if (bytes != null && bytes >= 0L) {
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 150L) {
                                lastEmitMs = now
                                val pct = ((bytes.toDouble() / expectedTotalBytes.toDouble()) * 98.0 + 1.0)
                                    .toFloat()
                                    .coerceIn(1f, 99f)
                                onProgress(pct)
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }

            if (Thread.currentThread().isInterrupted) {
                killProcess(process)
                throw InterruptedException("Merge cancelled")
            }

            val exitCode = process.waitFor()
            runCatching { stderrThread.join(500L) }
            if (exitCode != 0) {
                throw IOException("FFmpeg failed (exit $exitCode): ${errorBuffer.toString().trim()}")
            }
            onProgress(100f)
        } catch (e: InterruptedException) {
            killProcess(process)
            throw e
        } finally {
            runCatching { killProcess(process) }
        }
    }


    private fun killProcess(process: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.destroyForcibly()
        } else {
            process.destroy()
        }
    }

    private fun readDurationUs(file: File): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var maxUs = 0L
            for (i in 0 until extractor.trackCount) {
                val dur = runCatching {
                    extractor.getTrackFormat(i).getLong(MediaFormat.KEY_DURATION)
                }.getOrDefault(0L)
                if (dur > maxUs) maxUs = dur
            }
            maxUs
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { extractor.release() }
        }
    }

    @OptIn(UnstableApi::class)
    private fun muxWithMedia3(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        onProgress: (percent: Float) -> Unit,
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: Media3Mp4Muxer? = null
        var fos: FileOutputStream? = null

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIndex = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("No video track found")
            val audioTrackIndex = findTrack(audioExtractor, "audio/")
                ?: throw IllegalStateException("No audio track found")

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            val rawVideoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val rawAudioFormat = audioExtractor.getTrackFormat(audioTrackIndex)

            val totalDurationUs = maxOf(
                runCatching { rawVideoFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L),
                runCatching { rawAudioFormat.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L),
            )
            val expectedTotalBytes = (videoFile.length() + audioFile.length()).coerceAtLeast(1L)

            val vFmt = MediaFormatUtil.createFormatFromMediaFormat(rawVideoFormat)
            val aFmt = MediaFormatUtil.createFormatFromMediaFormat(rawAudioFormat)

            fos = FileOutputStream(outputFile)
            muxer = Media3Mp4Muxer.Builder(fos).build()
            val vToken = muxer.addTrack(vFmt)
            val aToken = muxer.addTrack(aFmt)
            onProgress(1f)

            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()

            var hasVideo = videoExtractor.sampleTrackIndex >= 0
            var hasAudio = audioExtractor.sampleTrackIndex >= 0
            var bytesWritten = 0L
            var lastProgressMs = 0L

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
                        buffer.position(0)
                        buffer.limit(bufferInfo.size)
                        muxer.writeSampleData(vToken, buffer, bufferInfo)
                        bytesWritten += bufferInfo.size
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
                        buffer.position(0)
                        buffer.limit(bufferInfo.size)
                        muxer.writeSampleData(aToken, buffer, bufferInfo)
                        bytesWritten += bufferInfo.size
                        hasAudio = audioExtractor.advance()
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastProgressMs >= 200L) {
                    lastProgressMs = now
                    val pct = if (totalDurationUs > 0L) {
                        val currentUs = minOf(videoTime, audioTime).coerceAtLeast(0L)
                        ((currentUs.toDouble() / totalDurationUs.toDouble()) * 98.0 + 1.0)
                            .toFloat()
                            .coerceIn(1f, 99f)
                    } else {
                        ((bytesWritten.toDouble() / expectedTotalBytes.toDouble()) * 98.0 + 1.0)
                            .toFloat()
                            .coerceIn(1f, 99f)
                    }
                    onProgress(pct)
                }
            }

            muxer.close()
            muxer = null
            fos.close()
            fos = null
            onProgress(100f)
        } finally {
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun muxWithFrameworkSequential(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        onProgress: (percent: Float) -> Unit,
    ) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIndex = findTrack(videoExtractor, "video/")
                ?: throw IllegalStateException("No video track found")
            val audioTrackIndex = findTrack(audioExtractor, "audio/")
                ?: throw IllegalStateException("No audio track found")

            videoExtractor.selectTrack(videoTrackIndex)
            audioExtractor.selectTrack(audioTrackIndex)

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoTrackIndex))
            val outAudioTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioTrackIndex))
            muxer.start()

            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            copyAllSamples(videoExtractor, muxer, outVideoTrack, buffer, bufferInfo)
            onProgress(70f)
            copyAllSamples(audioExtractor, muxer, outAudioTrack, buffer, bufferInfo)
            onProgress(100f)
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun copyAllSamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        destTrack: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
    ) {
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("Merge cancelled")
            }
            bufferInfo.offset = 0
            bufferInfo.size = extractor.readSampleData(buffer, 0)
            if (bufferInfo.size < 0) break
            bufferInfo.presentationTimeUs = extractor.sampleTime
            bufferInfo.flags = extractor.sampleFlags
            muxer.writeSampleData(destTrack, buffer, bufferInfo)
            if (!extractor.advance()) break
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
