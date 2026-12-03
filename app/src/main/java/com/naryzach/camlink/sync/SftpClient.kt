package com.naryzach.camlink.sync

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.Properties
import javax.net.SocketFactory

enum class SftpAuthMode { Password, PrivateKey }

data class SftpConfig(
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authMode: SftpAuthMode = SftpAuthMode.Password,
    val password: String = "",
    val privateKeyPem: String = "",
    val keyPassphrase: String = "",
    val remoteDir: String = "/photos",
    /** Pinned SHA-256 host key fingerprint (`SHA256:...`), or empty before first verified connection (TOFU). */
    val hostFingerprint: String = "",
    /** Optional web gallery URL (e.g. Immich at http://nas.local:2283) for 1-tap viewing. */
    val galleryUrl: String = "",
    val autoSync: Boolean = false,
    val wifiOnly: Boolean = true,
    /** When enabled, pulls every photo in untouched full quality as you shoot and backs it up via SFTP. */
    val autoBackupWhileShooting: Boolean = false,
) {
    val isConfigured: Boolean
        get() = host.isNotBlank() && username.isNotBlank() && port in 1..65535 &&
            (if (authMode == SftpAuthMode.Password) password.isNotEmpty() else privateKeyPem.isNotBlank())
}

/** One media file present on the remote SFTP/NAS server. */
data class RemoteFile(
    val filename: String,
    val remotePath: String,
    val sizeBytes: Long,
    val mtimeEpochSec: Long,
) {
    val extLower: String get() = filename.substringAfterLast('.', "").lowercase(Locale.US)
    val isRaw: Boolean get() = extLower in setOf("cr3", "cr2", "dng", "arw", "nef", "raf")
    val isJpeg: Boolean get() = extLower in setOf("jpg", "jpeg")
    val isHeif: Boolean get() = extLower in setOf("hif", "heif", "heic")
    val isVideo: Boolean get() = extLower in setOf("mp4", "mov", "mkv")
    val formatBadge: String
        get() = when {
            isRaw -> "RAW"
            isJpeg -> "JPG"
            isHeif -> "HEIF"
            isVideo -> "VID"
            else -> extLower.uppercase(Locale.US).ifEmpty { "FILE" }
        }
    val mimeType: String
        get() = when {
            isJpeg -> "image/jpeg"
            isHeif -> "image/heif"
            isVideo -> "video/mp4"
            else -> "application/octet-stream"
        }
}

/**
 * Pure-JVM SFTP client using JSch (mwiede fork) with TOFU SHA-256 host key pinning,
 * recursive remote directory creation, atomic `.part` -> final rename uploads,
 * and remote directory listing + downloads for browsing NAS backups in-app.
 */
object SftpClient {
    private const val CONNECT_TIMEOUT_MS = 12_000

    sealed interface TestResult {
        data class Ok(val fingerprint: String, val remoteDir: String, val fileCount: Int) : TestResult
        data class Failed(val reason: String) : TestResult
    }

    sealed interface UploadResult {
        data class Ok(val remotePath: String, val fingerprint: String) : UploadResult
        data class Failed(val reason: String) : UploadResult
    }

    sealed interface ListResult {
        data class Ok(val fingerprint: String, val remoteDir: String, val files: List<RemoteFile>) : ListResult
        data class Failed(val reason: String) : ListResult
    }

    sealed interface DownloadResult {
        data class Ok(val file: File, val fingerprint: String) : DownloadResult
        data class Failed(val reason: String) : DownloadResult
    }

    fun testConnection(config: SftpConfig, socketFactory: SocketFactory? = null): TestResult {
        if (!config.isConfigured) return TestResult.Failed("Fill in host, username, and password or SSH key first.")
        return try {
            withSftp(config, socketFactory) { sftp, fingerprint ->
                val dir = normalizeRemoteDir(config.remoteDir)
                ensureDir(sftp, dir)
                val entries = sftp.ls(dir)
                val count = entries.count { e ->
                    val entry = e as? ChannelSftp.LsEntry
                    val name = entry?.filename ?: ""
                    name != "." && name != ".." && !name.startsWith(".") && entry?.attrs?.isDir == false
                }
                TestResult.Ok(fingerprint, dir, count)
            }
        } catch (e: Exception) {
            TestResult.Failed(friendlyError(e))
        }
    }

    /** Lists all non-hidden regular files in [SftpConfig.remoteDir], newest first. */
    fun listFiles(config: SftpConfig, socketFactory: SocketFactory? = null): ListResult {
        if (!config.isConfigured) return ListResult.Failed("SFTP server is not configured.")
        return try {
            withSftp(config, socketFactory) { sftp, fingerprint ->
                val dir = normalizeRemoteDir(config.remoteDir)
                ensureDir(sftp, dir)
                val out = mutableListOf<RemoteFile>()
                for (raw in sftp.ls(dir)) {
                    val entry = raw as? ChannelSftp.LsEntry ?: continue
                    val name = entry.filename ?: continue
                    if (name == "." || name == ".." || name.startsWith(".") || name.endsWith(".part")) continue
                    val attrs = entry.attrs ?: continue
                    if (attrs.isDir) continue
                    val fullPath = if (dir == "/") "/$name" else "$dir/$name"
                    out += RemoteFile(
                        filename = name,
                        remotePath = fullPath,
                        sizeBytes = attrs.size,
                        mtimeEpochSec = attrs.mTime.toLong(),
                    )
                }
                out.sortWith(compareByDescending<RemoteFile> { it.mtimeEpochSec }.thenByDescending { it.filename })
                ListResult.Ok(fingerprint, dir, out)
            }
        } catch (e: Exception) {
            ListResult.Failed(friendlyError(e))
        }
    }

    /** Downloads [remotePath] atomically into [destFile] with optional progress updates. */
    fun downloadFile(
        config: SftpConfig,
        remotePath: String,
        destFile: File,
        socketFactory: SocketFactory? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): DownloadResult {
        if (!config.isConfigured) return DownloadResult.Failed("SFTP server is not configured.")
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, ".${destFile.name}.dl")
        return try {
            withSftp(config, socketFactory) { sftp, fingerprint ->
                val total = runCatching { sftp.stat(remotePath).size }.getOrDefault(0L)
                var received = 0L
                val monitor = object : SftpProgressMonitor {
                    override fun init(op: Int, src: String?, dest: String?, max: Long) =
                        onProgress(0L, if (max > 0) max else total)
                    override fun count(count: Long): Boolean {
                        received += count
                        onProgress(received, total)
                        return true
                    }
                    override fun end() = onProgress(total.coerceAtLeast(received), total.coerceAtLeast(received))
                }
                FileOutputStream(tmp).use { out ->
                    sftp.get(remotePath, out, monitor)
                }
                if (destFile.exists()) destFile.delete()
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
                DownloadResult.Ok(destFile, fingerprint)
            }
        } catch (e: Exception) {
            tmp.delete()
            DownloadResult.Failed(friendlyError(e))
        }
    }

    fun uploadStream(
        config: SftpConfig,
        filename: String,
        input: InputStream,
        sizeBytes: Long,
        socketFactory: SocketFactory? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): UploadResult {
        if (!config.isConfigured) return UploadResult.Failed("SFTP server is not configured.")
        val safeName = filename.replace("/", "_").replace("\\", "_")
        return try {
            withSftp(config, socketFactory) { sftp, fingerprint ->
                val dir = normalizeRemoteDir(config.remoteDir)
                ensureDir(sftp, dir)
                val finalPath = if (dir == "/") "/$safeName" else "$dir/$safeName"
                val partPath = if (dir == "/") "/.$safeName.part" else "$dir/.$safeName.part"
                var sent = 0L
                val monitor = object : SftpProgressMonitor {
                    override fun init(op: Int, src: String?, dest: String?, max: Long) = onProgress(0L, sizeBytes)
                    override fun count(count: Long): Boolean {
                        sent += count
                        onProgress(sent, sizeBytes)
                        return true
                    }
                    override fun end() = onProgress(sizeBytes, sizeBytes)
                }
                sftp.put(input, partPath, monitor, ChannelSftp.OVERWRITE)
                // Atomic replace on POSIX SFTP servers (remove existing target first for servers without posix-rename)
                runCatching { sftp.rm(finalPath) }
                sftp.rename(partPath, finalPath)
                UploadResult.Ok(finalPath, fingerprint)
            }
        } catch (e: Exception) {
            UploadResult.Failed(friendlyError(e))
        }
    }

    private fun <T> withSftp(config: SftpConfig, socketFactory: SocketFactory?, block: (ChannelSftp, String) -> T): T {
        val jsch = JSch()
        if (config.authMode == SftpAuthMode.PrivateKey) {
            val keyBytes = config.privateKeyPem.trim().toByteArray(Charsets.UTF_8)
            val passBytes = config.keyPassphrase.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity("camlink-key", keyBytes, null, passBytes)
        }
        val session: Session = jsch.getSession(config.username.trim(), config.host.trim(), config.port)
        if (socketFactory != null) {
            session.setSocketFactory(
                object : com.jcraft.jsch.SocketFactory {
                    override fun createSocket(host: String, port: Int): Socket = socketFactory.createSocket(host, port)
                    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
                    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
                },
            )
        }
        if (config.authMode == SftpAuthMode.Password) {
            session.setPassword(config.password)
        }
        val props = Properties().apply {
            // We do explicit SHA-256 TOFU verification immediately after key exchange
            put("StrictHostKeyChecking", "no")
            put("PreferredAuthentications", if (config.authMode == SftpAuthMode.PrivateKey) "publickey,password" else "password,keyboard-interactive")
        }
        session.setConfig(props)
        session.connect(CONNECT_TIMEOUT_MS)
        try {
            val hostKey = session.hostKey ?: throw SecurityException("Server presented no SSH host key.")
            val fingerprint = sha256Fingerprint(hostKey.key)
            val expected = config.hostFingerprint.trim()
            if (expected.isNotEmpty() && expected != fingerprint) {
                throw SecurityException(
                    "SSH host key changed! Expected $expected, got $fingerprint. Reset the host key in Sync settings only if you reinstalled the server.",
                )
            }
            val channel = session.openChannel("sftp") as ChannelSftp
            channel.connect(CONNECT_TIMEOUT_MS)
            try {
                return block(channel, fingerprint)
            } finally {
                runCatching { channel.disconnect() }
            }
        } finally {
            runCatching { session.disconnect() }
        }
    }

    internal fun sha256Fingerprint(rawBase64OrKey: String): String {
        val decoded = Base64.getDecoder().decode(rawBase64OrKey)
        val digest = MessageDigest.getInstance("SHA-256").digest(decoded)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    internal fun normalizeRemoteDir(raw: String): String {
        val trimmed = raw.trim().ifEmpty { "." }
        if (trimmed == "/" || trimmed == ".") return trimmed
        return trimmed.trimEnd('/')
    }

    private fun ensureDir(sftp: ChannelSftp, path: String) {
        if (path == "/" || path == ".") return
        val absolute = path.startsWith("/")
        val parts = path.split('/').filter { it.isNotEmpty() }
        var cur = if (absolute) "" else "."
        for (part in parts) {
            cur = if (cur == ".") part else "$cur/$part"
            val attrs: SftpATTRS? = try {
                sftp.stat(cur)
            } catch (_: SftpException) {
                null
            }
            if (attrs == null) {
                sftp.mkdir(cur)
            } else if (!attrs.isDir) {
                throw IllegalStateException("Remote path '$cur' exists and is not a directory.")
            }
        }
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("Auth fail", ignoreCase = true) || msg.contains("Auth cancel", ignoreCase = true) ->
                "Authentication failed. Check username and password / SSH key."
            msg.contains("UnknownHostException", ignoreCase = true) || e is java.net.UnknownHostException ->
                "Could not resolve host. Check the address (and Tailscale / Wi-Fi)."
            msg.contains("Connection refused", ignoreCase = true) ->
                "Connection refused. Is SSH/SFTP running on that port?"
            msg.contains("timed out", ignoreCase = true) ->
                "Timed out reaching the server."
            else -> msg.ifBlank { e.javaClass.simpleName }
        }
    }
}
