package com.example.data.storage

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

data class SavedMediaResult(
    val displayPath: String,
    val contentUri: String,
    val fileSizeBytes: Long,
)

data class PendingMediaStoreTarget(
    val uri: Uri,
    val displayPath: String,
    val pfd: ParcelFileDescriptor,
)

object MediaStoreSaver {
    @RequiresApi(Build.VERSION_CODES.Q)
    fun openPendingDownloadsTarget(
        context: Context,
        desiredBaseName: String,
        qualityLabel: String,
    ): PendingMediaStoreTarget {
        val sanitizedBase = sanitizeFilename(desiredBaseName)
        val fileName = "${sanitizedBase}_${qualityLabel}.mp4"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create entry in MediaStore.Downloads")

        val pfd = try {
            resolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Failed to open MediaStore file descriptor")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }

        return PendingMediaStoreTarget(
            uri = uri,
            displayPath = "${Environment.DIRECTORY_DOWNLOADS}/$fileName",
            pfd = pfd,
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun publishPendingTarget(context: Context, target: PendingMediaStoreTarget): SavedMediaResult {
        val resolver = context.contentResolver
        val fileSize = runCatching { target.pfd.statSize.takeIf { it > 0L } }.getOrNull() ?: 0L
        runCatching { target.pfd.close() }

        val publishValues = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
        }
        resolver.update(target.uri, publishValues, null, null)

        val resolvedSize = if (fileSize > 0L) {
            fileSize
        } else {
            runCatching {
                resolver.openAssetFileDescriptor(target.uri, "r")?.use { it.length }
            }.getOrNull()?.takeIf { it > 0L } ?: 0L
        }

        return SavedMediaResult(
            displayPath = target.displayPath,
            contentUri = target.uri.toString(),
            fileSizeBytes = resolvedSize,
        )
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun abortPendingTarget(context: Context, target: PendingMediaStoreTarget) {
        runCatching { target.pfd.close() }
        runCatching { context.contentResolver.delete(target.uri, null, null) }
    }

    fun saveVideoToDownloads(
        context: Context,
        sourceFile: File,
        desiredBaseName: String,
        qualityLabel: String,
        isAudioOnly: Boolean = false,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): SavedMediaResult {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IOException("Output media file is missing or empty")
        }

        val sanitizedBase = sanitizeFilename(desiredBaseName)
        val ext = if (isAudioOnly) "m4a" else "mp4"
        val mimeType = if (isAudioOnly) "audio/mp4" else "video/mp4"
        val fileName = "${sanitizedBase}_${qualityLabel}.$ext"
        val fileSize = sourceFile.length()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQPlus(context, sourceFile, fileName, mimeType, fileSize, onProgress)
        } else {
            saveViaLegacyDownloads(context, sourceFile, fileName, mimeType, fileSize, onProgress)
        }
    }

    fun saveAnyFileToDownloads(
        context: Context,
        sourceFile: File,
        desiredFileName: String,
        mimeType: String,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): SavedMediaResult {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            throw IOException("Downloaded file is missing or empty")
        }
        val cleanName = desiredFileName.trim().ifBlank { sourceFile.name }.let { name ->
            val dot = name.lastIndexOf('.')
            if (dot in 1 until name.lastIndex) {
                val base = sanitizeFilename(name.substring(0, dot))
                val ext = name.substring(dot + 1).replace(Regex("[^a-zA-Z0-9]"), "").lowercase()
                if (ext.isNotBlank()) "$base.$ext" else base
            } else {
                sanitizeFilename(name)
            }
        }
        val safeMime = mimeType.trim().ifBlank { "application/octet-stream" }
        val fileSize = sourceFile.length()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQPlus(context, sourceFile, cleanName, safeMime, fileSize, onProgress)
        } else {
            saveViaLegacyDownloads(context, sourceFile, cleanName, safeMime, fileSize, onProgress)
        }
    }

    private fun saveViaMediaStoreQPlus(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        fileSize: Long,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit,
    ): SavedMediaResult {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Unable to create entry in MediaStore.Downloads")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                copyWithProgress(sourceFile, out, fileSize, onProgress)
            } ?: throw IOException("Failed to open MediaStore output stream")

            val publishValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            val updated = resolver.update(uri, publishValues, null, null)
            if (updated != 1) {
                throw IOException("Failed to publish MediaStore entry")
            }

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
        mimeType: String,
        fileSize: Long,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit,
    ): SavedMediaResult {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS,
        )
        if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
            throw IOException("Cannot access public Downloads directory")
        }

        val destFile = resolveUniqueFile(downloadsDir, fileName)
        try {
            destFile.outputStream().use { out ->
                copyWithProgress(sourceFile, out, fileSize, onProgress)
            }
        } catch (e: Exception) {
            runCatching { destFile.delete() }
            throw e
        }

        MediaScannerConnection.scanFile(
            context.applicationContext,
            arrayOf(destFile.absolutePath),
            arrayOf(mimeType),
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


    private fun copyWithProgress(
        sourceFile: File,
        out: java.io.OutputStream,
        totalBytes: Long,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val buffer = ByteArray(256 * 1024)
        var copied = 0L
        var lastEmitMs = 0L
        sourceFile.inputStream().use { input ->
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("Save cancelled")
                }
                val read = input.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
                copied += read
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 150L) {
                    lastEmitMs = now
                    onProgress(copied, totalBytes)
                }
            }
            out.flush()
        }
        onProgress(copied, totalBytes)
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
