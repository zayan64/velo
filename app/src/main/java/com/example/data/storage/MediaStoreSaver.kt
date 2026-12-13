package com.example.data.storage

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

data class SavedMediaResult(
    val displayPath: String,
    val contentUri: String,
    val fileSizeBytes: Long,
)

object MediaStoreSaver {
    fun saveVideoToDownloads(
        context: Context,
        sourceFile: File,
        desiredBaseName: String,
        qualityLabel: String,
    ): SavedMediaResult {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IOException("Merged video file is missing or empty")
        }

        val sanitizedBase = sanitizeFilename(desiredBaseName)
        val fileName = "${sanitizedBase}_${qualityLabel}.mp4"
        val fileSize = sourceFile.length()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQPlus(context, sourceFile, fileName, fileSize)
        } else {
            saveViaLegacyDownloads(context, sourceFile, fileName, fileSize)
        }
    }

    private fun saveViaMediaStoreQPlus(
        context: Context,
        sourceFile: File,
        fileName: String,
        fileSize: Long,
    ): SavedMediaResult {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create entry in MediaStore.Downloads")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: throw IOException("Failed to open MediaStore output stream")

            val publishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, publishValues, null, null)

            return SavedMediaResult(
                displayPath = "${Environment.DIRECTORY_DOWNLOADS}/$fileName",
                contentUri = uri.toString(),
                fileSizeBytes = fileSize,
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveViaLegacyDownloads(
        context: Context,
        sourceFile: File,
        fileName: String,
        fileSize: Long,
    ): SavedMediaResult {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS,
        )
        if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
            throw IOException("Cannot access public Downloads directory")
        }

        val destFile = resolveUniqueFile(downloadsDir, fileName)
        sourceFile.inputStream().use { input ->
            destFile.outputStream().use { out ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
        }

        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(destFile.absolutePath),
            arrayOf("video/mp4"),
            null,
        )

        val providerUri = FileProvider.getUriForFile(
            context.applicationContext,
            "${context.packageName}.fileprovider",
            destFile,
        )

        return SavedMediaResult(
            displayPath = destFile.absolutePath,
            contentUri = providerUri.toString(),
            fileSizeBytes = fileSize,
        )
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        val initial = File(dir, fileName)
        if (!initial.exists()) return initial
        val nameWithoutExt = fileName.substringBeforeLast(".")
        val ext = fileName.substringAfterLast(".", "mp4")
        var counter = 1
        while (true) {
            val candidate = File(dir, "${nameWithoutExt}_$counter.$ext")
            if (!candidate.exists()) return candidate
            counter++
        }
    }

    fun sanitizeFilename(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
        return cleaned.ifBlank { "velo_video" }.take(72)
    }
}
