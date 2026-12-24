package com.naryzach.camlink.sync

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchAlgoNegoFailException
import com.jcraft.jsch.SftpException
import java.util.Locale
import javax.net.SocketFactory

enum class SftpAuthMode { Password, PrivateKey }

/** The user's server and how to log in to it. */
data class SftpConfig(
    val host: String = "",
    val port: Int = 22,
    val username: String = "",
    val authMode: SftpAuthMode = SftpAuthMode.Password,
    val password: String = "",
    val privateKeyPem: String = "",
    val keyPassphrase: String = "",
    val remoteDir: String = "/photos",
    /** The server's key as it was the first time (`SHA256:...`), or empty before that. */
    val hostFingerprint: String = "",
    /** Optional web gallery URL (e.g. Immich at http://nas.local:2283) for 1-tap viewing. */
    val galleryUrl: String = "",
) {
    val isConfigured: Boolean
        get() = host.isNotBlank() && username.isNotBlank() && port in 1..65535 &&
            (if (authMode == SftpAuthMode.Password) password.isNotEmpty() else privateKeyPem.isNotBlank())

    /** [remoteDir] without a slash at its end. */
    val folder: String
        get() {
            val trimmed = remoteDir.trim().ifEmpty { "." }
            return if (trimmed == "/") trimmed else trimmed.trimEnd('/')
        }
}

/** One media file present on the remote SFTP/NAS server. */
data class RemoteFile(
    val filename: String,
    val remotePath: String,
    val sizeBytes: Long,
    val mtimeEpochSec: Long,
) {
    val extLower: String get() = filename.substringAfterLast('.', "").lowercase(Locale.US)
    val isRaw: Boolean get() = extLower in setOf("cr3", "cr2", "dng", "gpr", "arw", "nef", "raf")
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

object SftpClient {
    class Tested(val fingerprint: String, val folder: String, /** Room left on the server, if it says. */ val freeBytes: Long?)

    /** Logs in, makes the folder if it is missing, and tries whether files can be written to it. */
    fun test(config: SftpConfig, socketFactory: SocketFactory? = null): Tested = SftpSession.open(config, socketFactory).use { session ->
        session.makeDir(config.folder)
        session.tryWriting(config.folder)
        Tested(session.fingerprint, config.folder, session.freeBytes(config.folder))
    }

    /** What went wrong, in words that help. */
    fun explain(e: Throwable): String {
        val message = e.message.orEmpty()
        fun has(vararg words: String) = words.any { message.contains(it, ignoreCase = true) }
        return when {
            e is HostKeyChanged || e is KeyUnusable -> message
            e is JSchAlgoNegoFailException -> "The server allows none of the methods that CamLink knows (${e.algorithmName}: ${e.jSchProposal})."
            has("Auth fail", "Auth cancel") -> "Authentication failed. Check the username and the password or SSH key."
            has("invalid privatekey") -> "The SSH key cannot be read. Paste all of it, from its first to its last line."
            e is java.net.UnknownHostException || has("UnknownHostException") -> "Could not find the server. Check its address, and whether the phone is in the right Wi-Fi or VPN."
            has("Connection refused") -> "Connection refused. Is SSH/SFTP running on that port?"
            has("timed out", "timeout") -> "The server does not answer. Check whether the phone is in the right Wi-Fi or VPN."
            e is SftpException && e.id == ChannelSftp.SSH_FX_PERMISSION_DENIED -> "The server does not allow that (${message.ifEmpty { "permission denied" }})."
            e is SftpException && e.id == ChannelSftp.SSH_FX_FAILURE -> "The server could not store the file. Its disk may be full."
            has("session is down", "closed", "reset", "broken pipe", "abort", "unreachable") -> "The connection to the server was lost."
            else -> message.ifBlank { e.javaClass.simpleName }
        }
    }

    /** Whether trying again later can help without the user doing something. */
    fun mayPass(e: Throwable): Boolean {
        val message = e.message.orEmpty()
        return !(e is HostKeyChanged || e is KeyUnusable || e is JSchAlgoNegoFailException || message.contains("Auth fail", true) || message.contains("Auth cancel", true) || message.contains("invalid privatekey", true) ||
            generateSequence(e) { it.cause }.any { it is SftpException && it.id == ChannelSftp.SSH_FX_PERMISSION_DENIED })
    }
}

/**
 * Goes through the folders on the server, newest first, only as far as it is asked to. The backup names its folders by date, so the name tells which
 * is the newest.
 */
class NasWalk(base: String) {
    private class Folder(val path: String, val depth: Int)

    private val folders = ArrayDeque(listOf(Folder(base, 0)))
    val finished: Boolean get() = folders.isEmpty()

    /** The next files, a folder at a time, until there are [atLeast] or no more. */
    fun next(session: SftpSession, atLeast: Int): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        while (out.size < atLeast && folders.isNotEmpty()) {
            val folder = folders.first()
            val entries = try {
                session.list(folder.path)
            } catch (e: SftpException) {
                // a folder that is not ours to read, or was deleted since; without the first one there is nothing at all
                if (folder.depth == 0 || (e.id != ChannelSftp.SSH_FX_PERMISSION_DENIED && e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE)) throw e
                emptyList()
            }
            folders.removeFirst()
            // .hidden, and what a NAS keeps next to the user's files (@eaDir, #recycle, $RECYCLE.BIN)
            val shown = entries.filterNot { it.name.first() in ".@#$" || it.name == "lost+found" }
            out += shown.filter { !it.isDir && !it.name.endsWith(".part") }.map { RemoteFile(it.name, SftpSession.join(folder.path, it.name), it.sizeBytes, it.mtimeSec) }
            if (folder.depth < MAX_DEPTH) shown.filter { it.isDir }.sortedBy { it.name }.forEach { folders.addFirst(Folder(SftpSession.join(folder.path, it.name), folder.depth + 1)) }
        }
        return out.sortedWith(compareByDescending<RemoteFile> { it.mtimeEpochSec }.thenByDescending { it.filename })
    }

    private companion object {
        const val MAX_DEPTH = 4
    }
}
