package com.naryzach.camlink.sync

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UserInfo
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import javax.net.SocketFactory

/** The server is not the one it was the first time. Raised before anything secret has been sent to it. */
class HostKeyChanged(expected: String, got: String) : IOException(
    "SSH host key changed! Expected $expected, got $got. Reset the host key in Sync settings only if you reinstalled the server.",
)

/** The user's SSH key cannot be used the way it is. */
class KeyUnusable(message: String) : IOException(message)

/** The server does not let this user in. */
class LoginRefused(message: String, cause: Throwable) : IOException(message, cause)

/** An upload that was broken off because it was asked to. What has arrived stays on the server for the next time. */
class UploadStopped : IOException("Stopped.")

/** An open connection to the user's SFTP server, already logged in. Everything here blocks, and only one thread at a time may use it. */
class SftpSession private constructor(private val session: Session, private val sftp: ChannelSftp, val fingerprint: String) : Closeable {
    class Entry(val name: String, val isDir: Boolean, val sizeBytes: Long, val mtimeSec: Long)

    /** Where a file ended up. [wasThere]: the server had it already, so nothing was sent. */
    class Stored(val path: String, val wasThere: Boolean)

    private val made = HashSet<String>()

    /** False once the connection is lost. */
    val alive: Boolean get() = session.isConnected && sftp.isConnected

    /** What is in [dir], without "." and "..". */
    fun list(dir: String): List<Entry> = sftp.ls(quote(dir)).mapNotNull { raw ->
        val name = raw.filename ?: return@mapNotNull null
        if (name == "." || name == "..") null else Entry(name, raw.attrs.isDir, raw.attrs.size, raw.attrs.mTime.toLong())
    }

    /** The size of the file at [path], or null when there is none. */
    fun sizeOf(path: String): Long? = try {
        sftp.stat(quote(path)).size
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    /** Room left on the server for [dir], or null when the server does not say. */
    fun freeBytes(dir: String): Long? = runCatching { sftp.statVFS(quote(dir)).availForNonRoot * 1024 }.getOrNull()

    /** Makes the folder [path] and the ones above it, as far as they are missing. */
    fun makeDir(path: String) {
        if (path == "/" || path == "." || path in made) return
        var at = if (path.startsWith("/")) "" else "."
        for (part in path.split('/').filter { it.isNotEmpty() }) {
            at = if (at == ".") part else "$at/$part"
            if (at in made) continue
            val there = try {
                sftp.stat(quote(at))
            } catch (e: SftpException) {
                if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
                null
            }
            when {
                there == null -> try {
                    sftp.mkdir(quote(at))
                } catch (e: SftpException) {
                    throw IOException("The server does not let you make the folder $at (${e.message}).", e)
                }
                !there.isDir -> throw IOException("$at on the server is a file, not a folder.")
            }
            made += at
        }
    }

    /** Fails when files cannot be written to [dir], which is better learned now than when the first photo comes. */
    fun tryWriting(dir: String) {
        val path = join(dir, ".camlink-test")
        try {
            sftp.put(ByteArray(0).inputStream(), quote(path), ChannelSftp.OVERWRITE)
        } catch (e: SftpException) {
            throw IOException("The server does not let you write to $dir (${e.message}).", e)
        }
        runCatching { sftp.rm(quote(path)) }
    }

    /**
     * Puts a file into [dir] as [name], and never replaces one: cameras start their numbers again after 9999. When there is another file of that
     * name, this one becomes name_2; when there is one of the same size, it is this photo and nothing is sent.
     *
     * Until it is complete the file has another name that starts with a dot, so that a photo library on the server does not pick up half of it. If the
     * connection breaks, the next call goes on where this one stopped. [open] gives the file from its beginning.
     */
    fun store(
        dir: String,
        name: String,
        sizeBytes: Long,
        takenSec: Long,
        keepGoing: () -> Boolean = { true },
        onProgress: (Long) -> Unit = {},
        open: () -> InputStream,
    ): Stored {
        val safe = safeName(name)
        makeDir(dir)
        placeFor(dir, safe, sizeBytes).let { if (it.wasThere) return it }

        val part = join(dir, ".$safe.$sizeBytes.part")
        var have = sizeOf(part) ?: 0L
        if (have > sizeBytes) {
            sftp.rm(quote(part))
            have = 0L
        }
        if (have < sizeBytes || sizeBytes == 0L) {
            var sent = have
            onProgress(sent)
            val monitor = object : SftpProgressMonitor {
                override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit
                override fun end() = Unit
                override fun count(count: Long): Boolean {
                    sent += count
                    onProgress(minOf(sent, sizeBytes))
                    return true
                }
            }
            open().use { input ->
                // the library would do this too, but it takes a stream that skips less than asked for a broken one
                skipFully(input, have)
                val out = sftp.put(quote(part), monitor, if (have > 0) ChannelSftp.RESUME else ChannelSftp.OVERWRITE, 0L)
                out.use { copy(input, it, keepGoing) }
            }
            val arrived = sizeOf(part) ?: 0L
            if (arrived != sizeBytes) {
                runCatching { sftp.rm(quote(part)) }
                throw IOException("Only $arrived of $sizeBytes bytes of $safe arrived.")
            }
        }
        if (takenSec > 0) runCatching { sftp.setMtime(quote(part), takenSec.toInt()) }
        val place = placeFor(dir, safe, sizeBytes)
        if (place.wasThere) runCatching { sftp.rm(quote(part)) } else sftp.rename(quote(part), quote(place.path))
        return place
    }

    /** The first name in [dir] that is free, or the one under which the file is there already. */
    private fun placeFor(dir: String, name: String, sizeBytes: Long): Stored {
        for (n in 1..MAX_SAME_NAME) {
            val path = join(dir, numbered(name, n))
            val there = sizeOf(path) ?: return Stored(path, wasThere = false)
            if (there == sizeBytes) return Stored(path, wasThere = true)
        }
        throw IOException("There are too many different files named $name in $dir.")
    }

    /** Copies the file at [path] into [output]. */
    fun fetch(path: String, output: OutputStream, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val total = sizeOf(path) ?: throw IOException("${path.substringAfterLast('/')} is no longer on the server.")
        var received = 0L
        onProgress(0L, total)
        sftp.get(
            quote(path), output,
            object : SftpProgressMonitor {
                override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit
                override fun end() = Unit
                override fun count(count: Long): Boolean {
                    received += count
                    onProgress(received, total)
                    return true
                }
            },
        )
        if (received != total) throw IOException("Only $received of $total bytes arrived.")
    }

    override fun close() {
        runCatching { sftp.disconnect() }
        runCatching { session.disconnect() }
    }

    /** Compares the server's key with the one it had the first time. The SSH library asks during the key exchange, before it logs in. */
    private class PinnedKey(private val expected: String) : HostKeyRepository {
        var seen = ""
            private set
        val changed: Boolean get() = seen.isNotEmpty() && expected.isNotEmpty() && seen != expected

        override fun check(host: String?, key: ByteArray): Int {
            seen = fingerprintOf(key)
            return if (changed) HostKeyRepository.CHANGED else HostKeyRepository.OK
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
        override fun getKnownHostsRepositoryID(): String = "CamLink"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val SSH_PORT = 22

        /** A connection that has gone silent is given up after about three of these. */
        private const val ALIVE_EVERY_MS = 10_000
        private const val MAX_SAME_NAME = 50

        /**
         * The kinds of keys that a server may show, the one to ask for first in front. Ed25519 is last, although it is as good: CamLink could not always
         * check those, and a server that it knows by another key must go on showing that one, or it would be taken for a stranger.
         */
        private const val HOST_KEYS = "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256,${Ed25519.SSH_NAME}"
        private const val BUFFER = 256 * 1024

        /** Connects and logs in. An empty [SftpConfig.hostFingerprint] trusts the key the server shows now; keep [fingerprint] for the next time. */
        fun open(config: SftpConfig, socketFactory: SocketFactory? = null): SftpSession {
            Ed25519.install()
            val jsch = JSch()
            if (config.authMode == SftpAuthMode.PrivateKey) addKey(jsch, config)
            val pin = PinnedKey(config.hostFingerprint.trim())
            val session = jsch.getSession(config.username.trim(), config.host.trim(), config.port)
            session.hostKeyRepository = pin
            if (socketFactory != null) {
                session.setSocketFactory(
                    object : com.jcraft.jsch.SocketFactory {
                        override fun createSocket(host: String, port: Int): Socket = socketFactory.createSocket(host, port)
                        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
                        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
                    },
                )
            }
            if (config.authMode == SftpAuthMode.Password) session.setPassword(config.password)
            session.setConfig(
                Properties().apply {
                    put("StrictHostKeyChecking", "yes")
                    put("server_host_key", HOST_KEYS)
                    put("PreferredAuthentications", if (config.authMode == SftpAuthMode.PrivateKey) "publickey" else "password,keyboard-interactive")
                },
            )
            session.serverAliveInterval = ALIVE_EVERY_MS
            session.serverAliveCountMax = 3
            try {
                session.connect(CONNECT_TIMEOUT_MS)
                val sftp = session.openChannel("sftp") as ChannelSftp
                sftp.setBulkRequests(64) // how many pieces may be on their way at once; a server far away needs more than the usual 16
                sftp.connect(CONNECT_TIMEOUT_MS)
                return SftpSession(session, sftp, pin.seen)
            } catch (e: Exception) {
                runCatching { session.disconnect() }
                throw if (pin.changed) HostKeyChanged(config.hostFingerprint.trim(), pin.seen) else refusal(config, e) ?: e
            }
        }

        /** Why the login failed, if it did. The library's message ends with the ways to log in that the server offers: "for methods 'publickey,password'". */
        internal fun refusal(config: SftpConfig, e: Exception): LoginRefused? {
            val message = e.message.orEmpty()
            if (!message.startsWith("Auth fail") && !message.startsWith("Auth cancel")) return null
            val offered = message.substringAfter('\'', "").substringBefore('\'').split(',')
            val user = config.username.trim()
            val why = when {
                config.authMode == SftpAuthMode.PrivateKey ->
                    if ("publickey" !in offered) "The server takes no SSH keys. Log in with a password instead."
                    else "The server does not accept this SSH key for the user $user. Its public half has to be on the server: in that user's file .ssh/authorized_keys, " +
                        "or, with a program like SFTPGo, in the user's settings there."
                "password" !in offered && "keyboard-interactive" !in offered -> "The server takes no passwords, only SSH keys. Choose \"SSH key\" and import one."
                user == "root" -> "The server does not let root in with this password. Many servers want an SSH key for root. Better make a user just for CamLink there."
                else ->
                    "The server does not accept the user $user with this password. It has to be a login for SSH or SFTP: one that is only meant for a web page, as on " +
                        "Proxmox, or for shared folders does not work here."
            }
            // the server's own SSH answers there, and does not know the users of a program that runs beside it
            val port = if (config.port == SSH_PORT) " Check the port too: a program like SFTPGo has its own, often 2022." else ""
            return LoginRefused(why + port, e)
        }

        /** Without these checks the login would just fail, as if the server did not know the key. */
        private fun addKey(jsch: JSch, config: SftpConfig) {
            jsch.addIdentity("camlink-key", config.privateKeyPem.trim().toByteArray(), null, config.keyPassphrase.takeIf { it.isNotEmpty() }?.toByteArray())
            val key = jsch.identityRepository.identities.firstOrNull() ?: throw KeyUnusable("The SSH key cannot be read.")
            if (key.isEncrypted) {
                throw KeyUnusable(if (config.keyPassphrase.isEmpty()) "The SSH key is protected. Enter its passphrase." else "That is not the passphrase of the SSH key.")
            }
            if (key.algName == Ed25519.SSH_NAME && !Ed25519.available) {
                throw KeyUnusable("This phone's Android cannot use Ed25519 keys. Make an ECDSA key instead (ssh-keygen -t ecdsa), or log in with a password.")
            }
        }

        fun fingerprintOf(key: ByteArray): String =
            "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))

        fun join(dir: String, name: String): String = if (dir.endsWith("/")) dir + name else "$dir/$name"

        fun safeName(name: String): String = name.replace('/', '_').replace('\\', '_').ifEmpty { "file" }

        /** IMG_1234.CR3, then IMG_1234_2.CR3, IMG_1234_3.CR3 and so on. */
        fun numbered(name: String, n: Int): String {
            if (n == 1) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return name.substring(0, dot) + "_$n" + name.substring(dot)
        }

        /** The library takes * and ? in a path for patterns. */
        private fun quote(path: String): String = path.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?")

        private fun skipFully(input: InputStream, count: Long) {
            var left = count
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped > 0) {
                    left -= skipped
                } else {
                    if (input.read() < 0) throw IOException("The file on the phone is shorter than what the server has of it.")
                    left--
                }
            }
        }

        private fun copy(input: InputStream, output: OutputStream, keepGoing: () -> Boolean) {
            val buffer = ByteArray(BUFFER)
            while (true) {
                if (!keepGoing()) throw UploadStopped()
                val n = input.read(buffer)
                if (n < 0) return
                output.write(buffer, 0, n)
            }
        }
    }
}
