package com.example.data.storage

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer as Media3Mp4Muxer
import org.mp4parser.muxer.Movie
import org.mp4parser.muxer.builder.DefaultMp4Builder
import org.mp4parser.muxer.container.mp4.MovieCreator
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel

object Mp4Muxer {
    // mp4parser loads the full MP4 box/sample table into Java heap; keep it for <= 100 MB
    // streams where it's fastest (~1.4s), and stream larger/long files via Media3 (O(1) RAM).
    private const val MP4PARSER_MAX_BYTES = 100L * 1024L * 1024L

    fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        isAv1: Boolean = false,
        onProgress: (percent: Float) -> Unit = {},
    ) {
        val totalInputBytes = videoFile.length() + audioFile.length()
        if (!isAv1 && totalInputBytes <= MP4PARSER_MAX_BYTES) {
            val mp4ParserOk = runCatching {
                onProgress(5f)
                muxWithMp4Parser(videoFile, audioFile, outputFile, onProgress)
                if (!outputFile.exists() || outputFile.length() <= 0L) {
                    throw IllegalStateException("mp4parser produced empty output")
                }
                onProgress(100f)
            }
            if (mp4ParserOk.isSuccess) return
            val err = mp4ParserOk.exceptionOrNull()
            if (err is InterruptedException) throw err
            runCatching { outputFile.delete() }
        }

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

        // Last-resort framework fallback for non-AV1 streams
        muxWithFrameworkSequential(videoFile, audioFile, outputFile, onProgress)
    }

    private fun muxWithMp4Parser(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        onProgress: (percent: Float) -> Unit,
    ) {
        val videoMovie: Movie = MovieCreator.build(videoFile.absolutePath)
        val audioMovie: Movie = MovieCreator.build(audioFile.absolutePath)
        val combined = Movie()
        videoMovie.tracks.forEach { combined.addTrack(it) }
        audioMovie.tracks.forEach { combined.addTrack(it) }
        onProgress(15f)

        val container = DefaultMp4Builder().build(combined)
        val expectedBytes = (videoFile.length() + audioFile.length()).coerceAtLeast(1L)
        FileOutputStream(outputFile).use { fos ->
            fos.channel.use { fc ->
                val countingChannel = CountingWritableByteChannel(fc, expectedBytes, onProgress)
                container.writeContainer(countingChannel)
            }
        }
    }

    private class CountingWritableByteChannel(
        private val delegate: WritableByteChannel,
        private val expectedTotalBytes: Long,
        private val onProgress: (percent: Float) -> Unit,
    ) : WritableByteChannel by delegate {
        private var writtenBytes = 0L
        private var lastEmitMs = 0L

        override fun write(src: ByteBuffer): Int {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("Merge cancelled")
            }
            val written = delegate.write(src)
            if (written > 0) {
                writtenBytes += written
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 150L) {
                    lastEmitMs = now
                    val fraction = (writtenBytes.toDouble() / expectedTotalBytes.toDouble()).coerceIn(0.0, 1.0)
                    val pct = (15.0 + fraction * 84.0).toFloat().coerceIn(15f, 99f)
                    onProgress(pct)
                }
            }
            return written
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
