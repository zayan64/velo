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
import java.util.Locale

data class MuxerBenchmarkEntry(
    val name: String,
    val elapsedMs: Long,
    val outputBytes: Long,
    val error: String? = null,
)

data class MuxerBenchmarkResult(
    val winningFile: File,
    val report: String,
)

object MuxerBenchmark {

    fun runAll(
        videoFile: File,
        audioFile: File,
        tempDir: File,
        safeBaseName: String,
        onStageUpdate: (String) -> Unit = {},
    ): MuxerBenchmarkResult {
        val entries = mutableListOf<MuxerBenchmarkEntry>()
        var winningFile: File? = null

        val runners: List<Pair<String, (File) -> Unit>> = listOf(
            "MediaMuxer (Interleaved)" to { out ->
                Mp4Muxer.mux(videoFile, audioFile, out)
            },
            "MediaMuxer (Sequential)" to { out ->
                muxSequentialMediaMuxer(videoFile, audioFile, out)
            },
            "Media3 Mp4Muxer (1.5.1)" to { out ->
                muxWithMedia3(videoFile, audioFile, out)
            },
            "mp4parser (1.9.41)" to { out ->
                muxWithMp4Parser(videoFile, audioFile, out)
            },
        )

        for ((index, pair) in runners.withIndex()) {
            val (name, runner) = pair
            onStageUpdate("Testing ${index + 1}/${runners.size}: $name")
            val outFile = File(tempDir, "bench_${index}_$safeBaseName.mp4")
            val startNs = System.nanoTime()
            try {
                runner(outFile)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val size = outFile.length()
                if (size <= 0L) {
                    throw IllegalStateException("Empty output")
                }
                entries.add(MuxerBenchmarkEntry(name, elapsedMs, size))
                if (winningFile == null) {
                    winningFile = outFile
                } else {
                    outFile.delete()
                }
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                outFile.delete()
                entries.add(
                    MuxerBenchmarkEntry(
                        name = name,
                        elapsedMs = elapsedMs,
                        outputBytes = 0L,
                        error = t.message?.take(60) ?: t.javaClass.simpleName,
                    ),
                )
            }
        }

        val finalWinner = winningFile
            ?: throw IllegalStateException(
                "All 4 muxers failed: " + entries.joinToString("; ") { "${it.name}: ${it.error}" },
            )

        val reportLines = entries.sortedBy { if (it.error == null) it.elapsedMs else Long.MAX_VALUE }
            .mapIndexed { idx, entry ->
                val sec = String.format(Locale.US, "%.2fs", entry.elapsedMs / 1000.0)
                if (entry.error == null) {
                    val mb = String.format(Locale.US, "%.1f MB", entry.outputBytes / (1024.0 * 1024.0))
                    "${idx + 1}. ${entry.name}: $sec ($mb)"
                } else {
                    "${idx + 1}. ${entry.name}: FAILED after $sec (${entry.error})"
                }
            }

        return MuxerBenchmarkResult(
            winningFile = finalWinner,
            report = reportLines.joinToString("\n"),
        )
    }

    private fun muxSequentialMediaMuxer(videoFile: File, audioFile: File, outputFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)
            val vIdx = findTrack(videoExtractor, "video/") ?: throw IllegalStateException("No video track")
            val aIdx = findTrack(audioExtractor, "audio/") ?: throw IllegalStateException("No audio track")
            videoExtractor.selectTrack(vIdx)
            audioExtractor.selectTrack(aIdx)

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outV = muxer.addTrack(videoExtractor.getTrackFormat(vIdx))
            val outA = muxer.addTrack(audioExtractor.getTrackFormat(aIdx))
            muxer.start()

            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            copyAllSamples(videoExtractor, muxer, outV, buffer, info)
            copyAllSamples(audioExtractor, muxer, outA, buffer, info)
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
        track: Int,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
    ) {
        while (true) {
            info.offset = 0
            info.size = extractor.readSampleData(buffer, 0)
            if (info.size < 0) break
            info.presentationTimeUs = extractor.sampleTime
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(track, buffer, info)
            if (!extractor.advance()) break
        }
    }

    @OptIn(UnstableApi::class)
    private fun muxWithMedia3(videoFile: File, audioFile: File, outputFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: Media3Mp4Muxer? = null
        var fos: FileOutputStream? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)
            val vIdx = findTrack(videoExtractor, "video/") ?: throw IllegalStateException("No video track")
            val aIdx = findTrack(audioExtractor, "audio/") ?: throw IllegalStateException("No audio track")
            videoExtractor.selectTrack(vIdx)
            audioExtractor.selectTrack(aIdx)

            val vFmt = MediaFormatUtil.createFormatFromMediaFormat(videoExtractor.getTrackFormat(vIdx))
            val aFmt = MediaFormatUtil.createFormatFromMediaFormat(audioExtractor.getTrackFormat(aIdx))

            fos = FileOutputStream(outputFile)
            muxer = Media3Mp4Muxer.Builder(fos).build()
            val vToken = muxer.addTrack(vFmt)
            val aToken = muxer.addTrack(aFmt)

            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var hasVideo = videoExtractor.sampleTrackIndex >= 0
            var hasAudio = audioExtractor.sampleTrackIndex >= 0

            while (hasVideo || hasAudio) {
                val videoTime = if (hasVideo) videoExtractor.sampleTime else Long.MAX_VALUE
                val audioTime = if (hasAudio) audioExtractor.sampleTime else Long.MAX_VALUE
                if (hasVideo && videoTime <= audioTime) {
                    info.offset = 0
                    info.size = videoExtractor.readSampleData(buffer, 0)
                    if (info.size < 0) {
                        hasVideo = false
                    } else {
                        info.presentationTimeUs = videoTime
                        info.flags = videoExtractor.sampleFlags
                        buffer.position(0)
                        buffer.limit(info.size)
                        muxer.writeSampleData(vToken, buffer, info)
                        hasVideo = videoExtractor.advance()
                    }
                } else if (hasAudio) {
                    info.offset = 0
                    info.size = audioExtractor.readSampleData(buffer, 0)
                    if (info.size < 0) {
                        hasAudio = false
                    } else {
                        info.presentationTimeUs = audioTime
                        info.flags = audioExtractor.sampleFlags
                        buffer.position(0)
                        buffer.limit(info.size)
                        muxer.writeSampleData(aToken, buffer, info)
                        hasAudio = audioExtractor.advance()
                    }
                }
            }
        } finally {
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }
    }

    private fun muxWithMp4Parser(videoFile: File, audioFile: File, outputFile: File) {
        val videoMovie: Movie = MovieCreator.build(videoFile.absolutePath)
        val audioMovie: Movie = MovieCreator.build(audioFile.absolutePath)
        val combined = Movie()
        videoMovie.tracks.forEach { combined.addTrack(it) }
        audioMovie.tracks.forEach { combined.addTrack(it) }
        val container = DefaultMp4Builder().build(combined)
        FileOutputStream(outputFile).use { fos ->
            fos.channel.use { fc ->
                container.writeContainer(fc)
            }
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
