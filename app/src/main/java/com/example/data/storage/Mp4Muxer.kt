package com.example.data.storage

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer as Media3Mp4Muxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer

object Mp4Muxer {
    fun muxAuto(
        context: Context,
        video: File,
        audio: File,
        outDir: File,
        onProgress: (percent: Float) -> Unit = {},
    ): File {
        val videoMime = trackMime(video, "video/")
        val audioMime = trackMime(audio, "audio/")
        val webm = videoMime == MediaFormat.MIMETYPE_VIDEO_VP9 &&
            audioMime == MediaFormat.MIMETYPE_AUDIO_OPUS
        val out = File(outDir, if (webm) "merged.webm" else "merged.mp4")
        if (webm) {
            muxWebm(video, audio, out, onProgress)
        } else {
            mux(context, video, audio, out, isAv1 = videoMime == "video/av01", onProgress = onProgress)
        }
        return out
    }

    private fun trackMime(file: File, prefix: String): String? {
        val x = MediaExtractor()
        return try {
            x.setDataSource(file.path)
            findTrack(x, prefix)?.let { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
        } finally {
            runCatching { x.release() }
        }
    }

    private fun muxWebm(video: File, audio: File, out: File, onProgress: (Float) -> Unit) {
        val inputs = listOf(video to "video/", audio to "audio/").map { (file, prefix) ->
            MediaExtractor().apply {
                setDataSource(file.path)
                val idx = findTrack(this, prefix) ?: throw IllegalStateException("Missing $prefix track")
                selectTrack(idx)
            }
        }
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
        try {
            val tracks = inputs.map { muxer.addTrack(it.getTrackFormat(it.sampleTrackIndex)) }
            muxer.start()
            val buffer = ByteBuffer.allocateDirect(8 shl 20)
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Merge cancelled")
                val i = inputs.indices.filter { inputs[it].sampleTime >= 0L }
                    .minByOrNull { inputs[it].sampleTime } ?: break
                val size = inputs[i].readSampleData(buffer, 0)
                if (size < 0) break
                val key = inputs[i].sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, size, inputs[i].sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(tracks[i], buffer, info)
                inputs[i].advance()
            }
            muxer.stop()
            onProgress(100f)
        } finally {
            runCatching { muxer.release() }
            inputs.forEach { runCatching { it.release() } }
        }
    }

    fun mux(
        @Suppress("UNUSED_PARAMETER") context: Context,
        videoFile: File,
        audioFile: File,
        outputFile: File,
        isAv1: Boolean = false,
        onProgress: (percent: Float) -> Unit = {},
    ) {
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
            throw (media3Err ?: IOException("AV1 muxing failed"))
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

            val buffer = ByteBuffer.allocateDirect(8 shl 20)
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

            val buffer = ByteBuffer.allocateDirect(8 shl 20)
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
