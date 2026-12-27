package com.example.data.extractor

import com.github.junrar.Archive
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * Safe archive unpackers with strict zip-slip canonical path checks and zip-bomb limits.
 */
object ArchiveExtractor {
    private const val DEFAULT_MAX_FILES = 200
    private const val DEFAULT_MAX_TOTAL_BYTES = 500L * 1024L * 1024L

    fun extractZipSafely(
        zipFile: File,
        targetDir: File,
        maxFiles: Int = DEFAULT_MAX_FILES,
        maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    ): List<File> {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Cannot create extraction directory")
        }
        val rootCanonical = targetDir.canonicalPath + File.separator
        val extracted = mutableListOf<File>()
        var totalWritten = 0L
        var fileCount = 0
        val buffer = ByteArray(64 * 1024)

        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith(rootCanonical)) {
                    zis.closeEntry()
                    throw SecurityException("Blocked unsafe archive path: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                    zis.closeEntry()
                    continue
                }
                fileCount++
                if (fileCount > maxFiles) {
                    zis.closeEntry()
                    throw IOException("Archive exceeds max file limit ($maxFiles)")
                }
                outFile.parentFile?.mkdirs()
                outFile.outputStream().buffered().use { out ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Extraction cancelled")
                        }
                        val read = zis.read(buffer)
                        if (read == -1) break
                        totalWritten += read
                        if (totalWritten > maxTotalBytes) {
                            throw IOException("Archive exceeds max uncompressed size limit")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                extracted.add(outFile)
                zis.closeEntry()
            }
        }
        return extracted
    }

    fun extractRarSafely(
        rarFile: File,
        targetDir: File,
        maxFiles: Int = DEFAULT_MAX_FILES,
        maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    ): List<File> {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Cannot create extraction directory")
        }
        val rootCanonical = targetDir.canonicalPath + File.separator
        val extracted = mutableListOf<File>()
        var totalWritten = 0L
        var fileCount = 0

        Archive(rarFile).use { archive ->
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("Extraction cancelled")
                }
                val header = archive.nextFileHeader() ?: break
                val entryName = header.fileName.replace('\\', '/')
                val outFile = File(targetDir, entryName)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith(rootCanonical)) {
                    throw SecurityException("Blocked unsafe RAR entry path: $entryName")
                }
                if (header.isDirectory) {
                    outFile.mkdirs()
                    continue
                }
                fileCount++
                if (fileCount > maxFiles) {
                    throw IOException("RAR archive exceeds max file limit ($maxFiles)")
                }
                if (header.fullUnpackSize > 0 && totalWritten + header.fullUnpackSize > maxTotalBytes) {
                    throw IOException("RAR archive exceeds max uncompressed size limit")
                }
                outFile.parentFile?.mkdirs()
                outFile.outputStream().buffered().use { out ->
                    archive.extractFile(header, out)
                }
                totalWritten += outFile.length()
                if (totalWritten > maxTotalBytes) {
                    outFile.delete()
                    throw IOException("RAR archive exceeds max uncompressed size limit")
                }
                extracted.add(outFile)
            }
        }
        return extracted
    }
}
