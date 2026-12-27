package com.example.data.extractor

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.rtmp.RtmpDataSource
import com.example.data.network.cancelling
import com.example.data.storage.MediaStoreSaver
import com.example.data.storage.SavedMediaResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SecurityUtils
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.libtorrent4j.AlertListener
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.StateUpdateAlert
import org.libtorrent4j.alerts.TorrentFinishedAlert
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.security.PublicKey
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Handlers for non-HTTP download protocols: data:, content:, FTP/FTPS, SFTP (TOFU host-key verification),
 * RTMP (.flv), UDP/RTP (with RTP header stripping), and Magnet/Torrent via libtorrent4j.
 */
object ProtocolDownloaders {
    private const val MAX_DATA_URI_BYTES = 50L * 1024L * 1024L
    private const val SFTP_KNOWN_HOSTS_PREFS = "velo_sftp_known_hosts"

    suspend fun decodeDataUri(
        dataUri: String,
        outputDir: File,
    ): Triple<File, String, String> = withContext(Dispatchers.IO) {
        val commaIndex = dataUri.indexOf(',')
        if (commaIndex <= 5) {
            throw IllegalArgumentException("Invalid data URI")
        }
        val meta = dataUri.substring(5, commaIndex)
        val payload = dataUri.substring(commaIndex + 1)
        val isBase64 = meta.endsWith(";base64", ignoreCase = true)
        val mimeType = meta.substringBefore(';').trim().ifBlank { "application/octet-stream" }
        val bytes = if (isBase64) {
            Base64.decode(payload, Base64.DEFAULT)
        } else {
            URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
        }
        if (bytes.size.toLong() > MAX_DATA_URI_BYTES) {
            throw IOException("Decoded data URI exceeds 50 MB limit")
        }
        if (bytes.isEmpty()) {
            throw IOException("Decoded data URI is empty")
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.takeIf { it.isNotBlank() } ?: "bin"
        val fileName = "data_${System.currentTimeMillis()}.$ext"
        val outFile = File(outputDir, fileName)
        outFile.writeBytes(bytes)
        Triple(outFile, fileName, mimeType)
    }

    suspend fun copyContentUriToDownloads(
        context: Context,
        uri: Uri,
        tempDir: File,
        onProgress: (done: Long, total: Long) -> Unit,
    ): SavedMediaResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var displayName = "shared_file"
        var totalSize = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) totalSize = c.getLong(sizeIdx)
            }
        }
        val mimeType = resolver.getType(uri)?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val tempFile = File(tempDir, MediaStoreSaver.sanitizeFilename(displayName))
        val buffer = ByteArray(128 * 1024)
        var copied = 0L
        resolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().buffered().use { out ->
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    copied += read
                    onProgress(copied, totalSize.coerceAtLeast(0L))
                }
            }
        } ?: throw IOException("Unable to open shared content URI")
        MediaStoreSaver.saveAnyFileToDownloads(context, tempFile, displayName, mimeType)
    }

    suspend fun downloadFtp(
        rawUrl: String,
        outputFile: File,
        onProgress: (done: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val uri = URI(rawUrl.trim())
        val isFtps = uri.scheme.equals("ftps", ignoreCase = true)
        val host = uri.host ?: throw IllegalArgumentException("Missing FTP host")
        val port = if (uri.port > 0) uri.port else 21
        val remotePath = uri.path.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing FTP file path")
        val userInfo = uri.userInfo.orEmpty()
        val user = if (userInfo.contains(':')) userInfo.substringBefore(':') else userInfo.ifBlank { "anonymous" }
        val pass = if (userInfo.contains(':')) userInfo.substringAfter(':') else "anonymous@"

        val client = if (isFtps) FTPSClient() else FTPClient()
        cancelling({ runCatching { client.disconnect() } }) {
            client.connectTimeout = 15_000
            client.defaultTimeout = 30_000
            client.connect(host, port)
            if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                throw IOException("FTP server refused connection (${client.replyCode})")
            }
            if (!client.login(user, pass)) {
                throw IOException("FTP login failed")
            }
            client.enterLocalPassiveMode()
            client.setFileType(FTP.BINARY_FILE_TYPE)
            val totalSize = runCatching { client.mlistFile(remotePath)?.size ?: -1L }.getOrDefault(-1L)

            var done = 0L
            val buffer = ByteArray(128 * 1024)
            client.retrieveFileStream(remotePath)?.use { input ->
                outputFile.outputStream().buffered().use { out ->
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        done += read
                        onProgress(done, totalSize.coerceAtLeast(0L))
                    }
                }
            } ?: throw IOException("FTP could not open remote file")

            if (!client.completePendingCommand()) {
                throw IOException("FTP transfer incomplete")
            }
            runCatching { client.logout() }
            runCatching { client.disconnect() }
            outputFile
        }
    }

    suspend fun downloadSftp(
        context: Context,
        rawUrl: String,
        outputFile: File,
        onProgress: (done: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val uri = URI(rawUrl.trim())
        val host = uri.host ?: throw IllegalArgumentException("Missing SFTP host")
        val port = if (uri.port > 0) uri.port else 22
        val remotePath = uri.path.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing SFTP file path")
        val userInfo = uri.userInfo.orEmpty()
        val user = if (userInfo.contains(':')) userInfo.substringBefore(':') else userInfo.ifBlank { "anonymous" }
        val pass = if (userInfo.contains(':')) userInfo.substringAfter(':') else ""

        val prefs = context.getSharedPreferences(SFTP_KNOWN_HOSTS_PREFS, Context.MODE_PRIVATE)
        val keyId = "$host:$port"
        val ssh = SSHClient()
        ssh.connectTimeout = 15_000
        ssh.timeout = 30_000
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, p: Int, key: PublicKey): Boolean {
                val fingerprint = SecurityUtils.getFingerprint(key)
                val saved = prefs.getString(keyId, null)
                return if (saved == null) {
                    // Trust-on-first-use: pin fingerprint for future connections
                    prefs.edit().putString(keyId, fingerprint).apply()
                    true
                } else {
                    saved == fingerprint
                }
            }

            override fun findExistingAlgorithms(hostname: String, p: Int): List<String> = emptyList()
        })

        cancelling({ runCatching { ssh.disconnect() } }) {
            ssh.connect(host, port)
            ssh.authPassword(user, pass)
            ssh.newSFTPClient().use { sftp ->
                val totalSize = runCatching { sftp.stat(remotePath).size }.getOrDefault(-1L)
                sftp.open(remotePath).use { remoteFile ->
                    remoteFile.ReadAheadRemoteFileInputStream(16).use { input ->
                        var done = 0L
                        val buffer = ByteArray(128 * 1024)
                        outputFile.outputStream().buffered().use { out ->
                            while (true) {
                                ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                done += read
                                onProgress(done, totalSize.coerceAtLeast(0L))
                            }
                        }
                    }
                }
            }
            runCatching { ssh.disconnect() }
            outputFile
        }
    }

    suspend fun downloadRtmp(
        rawUrl: String,
        outputFile: File,
        onProgress: (done: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dataSource = RtmpDataSource.Factory().createDataSource()
        val dataSpec = DataSpec(Uri.parse(rawUrl.trim()))
        cancelling({ runCatching { dataSource.close() } }) {
            dataSource.open(dataSpec)
            var done = 0L
            val buffer = ByteArray(64 * 1024)
            outputFile.outputStream().buffered().use { out ->
                while (true) {
                    ensureActive()
                    val read = dataSource.read(buffer, 0, buffer.size)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    done += read
                    onProgress(done, 0L)
                }
            }
            runCatching { dataSource.close() }
            outputFile
        }
    }

    suspend fun downloadUdpOrRtp(
        rawUrl: String,
        outputFile: File,
        onProgress: (done: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val uri = URI(rawUrl.trim())
        val isRtp = uri.scheme.equals("rtp", ignoreCase = true)
        val host = uri.host.orEmpty()
        val port = if (uri.port > 0) uri.port else throw IllegalArgumentException("UDP/RTP link must include a port")

        val groupAddr = if (host.isNotBlank() && host != "0.0.0.0") {
            runCatching { InetAddress.getByName(host) }.getOrNull()
        } else null

        val socket: DatagramSocket = if (groupAddr != null && groupAddr.isMulticastAddress) {
            MulticastSocket(port).apply {
                reuseAddress = true
                soTimeout = 1_500
                @Suppress("DEPRECATION")
                joinGroup(groupAddr)
            }
        } else {
            DatagramSocket(port).apply {
                reuseAddress = true
                soTimeout = 1_500
            }
        }

        cancelling({ runCatching { socket.close() } }) {
            val packetBuf = ByteArray(65_535)
            val packet = DatagramPacket(packetBuf, packetBuf.size)
            var done = 0L
            var idleCount = 0

            outputFile.outputStream().buffered().use { out ->
                while (true) {
                    ensureActive()
                    try {
                        socket.receive(packet)
                        idleCount = 0
                        val len = packet.length
                        if (len <= 0) continue
                        val offset = if (isRtp) rtpHeaderLength(packetBuf, len) else 0
                        val payloadLen = len - offset
                        if (payloadLen > 0) {
                            out.write(packetBuf, offset, payloadLen)
                            done += payloadLen
                            onProgress(done, 0L)
                        }
                    } catch (_: SocketTimeoutException) {
                        idleCount++
                        // Stop cleanly after 15 s of silence if we already received data
                        if (done > 0L && idleCount >= 10) break
                    }
                }
            }
            if (groupAddr != null && groupAddr.isMulticastAddress && socket is MulticastSocket) {
                @Suppress("DEPRECATION")
                runCatching { socket.leaveGroup(groupAddr) }
            }
            runCatching { socket.close() }
            if (done <= 0L) {
                throw IOException("No UDP/RTP packets received on port $port")
            }
            outputFile
        }
    }

    private fun rtpHeaderLength(data: ByteArray, length: Int): Int {
        if (length < 12) return length
        val first = data[0].toInt() and 0xFF
        val version = (first ushr 6) and 0x03
        if (version != 2) return 0
        val hasExtension = (first and 0x10) != 0
        val csrcCount = first and 0x0F
        var headerLen = 12 + (csrcCount * 4)
        if (headerLen > length) return length
        if (hasExtension) {
            if (headerLen + 4 > length) return length
            val extWords = ((data[headerLen + 2].toInt() and 0xFF) shl 8) or (data[headerLen + 3].toInt() and 0xFF)
            headerLen += 4 + (extWords * 4)
        }
        return headerLen.coerceAtMost(length)
    }

    suspend fun downloadTorrent(
        magnetOrTorrentUrl: String,
        outputDir: File,
        torrentFile: File? = null,
        onProgress: (done: Long, total: Long, speedBps: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (!outputDir.exists()) outputDir.mkdirs()
        val session = SessionManager()
        val finishedLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        val doneRef = AtomicLong(0L)
        val totalRef = AtomicLong(0L)

        session.addListener(object : AlertListener {
            override fun types(): IntArray = intArrayOf(
                AlertType.ADD_TORRENT.swig(),
                AlertType.STATE_UPDATE.swig(),
                AlertType.TORRENT_FINISHED.swig(),
            )

            override fun alert(alert: Alert<*>) {
                when (alert) {
                    is AddTorrentAlert -> if (alert.error().value() != 0) {
                        errorRef.compareAndSet(null, IOException(alert.error().message()))
                        finishedLatch.countDown()
                    }
                    is StateUpdateAlert -> {
                        val s = alert.status().firstOrNull()
                        if (s != null) {
                            doneRef.set(s.totalWantedDone())
                            totalRef.set(s.totalWanted().coerceAtLeast(0L))
                        }
                    }
                    is TorrentFinishedAlert -> finishedLatch.countDown()
                }
            }
        })

        cancelling({ runCatching { session.stop() } }) {
            session.start()
            if (torrentFile != null && torrentFile.exists()) {
                val ti = TorrentInfo(torrentFile)
                session.download(ti, outputDir)
            } else {
                session.download(magnetOrTorrentUrl.trim(), outputDir)
            }

            while (!finishedLatch.await(500, TimeUnit.MILLISECONDS)) {
                ensureActive()
                val err = errorRef.get()
                if (err != null) throw err
                val downRate = session.stats().downloadRate()
                onProgress(doneRef.get(), totalRef.get(), downRate)
            }
            val err = errorRef.get()
            if (err != null) throw err
            runCatching { session.stop() }
            val largest = outputDir.walkTopDown()
                .filter { it.isFile && it.length() > 0L }
                .maxByOrNull { it.length() }
                ?: throw IOException("Torrent completed with no downloaded files")
            largest
        }
    }

    fun fileNameFromUri(rawUrl: String, fallback: String): String {
        val clean = rawUrl.substringBefore('?').substringBefore('#')
        val name = clean.substringAfterLast('/', "").trim()
        return name.ifBlank { fallback }
    }

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
