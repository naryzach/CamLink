package com.naryzach.camlink.gopro

import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection

/** GoPro's published HTTP API (https://gopro.github.io/OpenGoPro/http): every command is a GET. Calls block. */
class GoProHttp(
    /** The camera's host and port. */
    private val host: String = DEFAULT_HOST,
    /** Opens a connection over the camera's network, which is not the phone's default one. */
    private val open: (URL) -> URLConnection,
) {
    class Reply(val code: Int, val body: ByteArray) {
        val ok: Boolean get() = code == HttpURLConnection.HTTP_OK
        val text: String get() = String(body, Charsets.UTF_8)
    }

    private fun connect(pathAndQuery: String, readTimeoutMs: Int): HttpURLConnection =
        (open(URL("http://$host$pathAndQuery")) as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = readTimeoutMs
            useCaches = false
        }

    /** Asks once. Throws IOException when the camera cannot be reached; a refusal comes back as a [Reply] that is not ok. */
    fun get(pathAndQuery: String, readTimeoutMs: Int = READ_TIMEOUT_MS): Reply {
        val connection = connect(pathAndQuery, readTimeoutMs)
        try {
            val code = connection.responseCode
            val body = (if (code < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
            return Reply(code, body)
        } finally {
            connection.disconnect()
        }
    }

    /** True when the camera did as told. A busy camera refuses with 409 or 503, so those are tried again for a moment. */
    fun command(pathAndQuery: String): Boolean {
        repeat(BUSY_TRIES) { attempt ->
            val reply = get(pathAndQuery)
            if (reply.ok) return true
            if (reply.code != HttpURLConnection.HTTP_CONFLICT && reply.code != HttpURLConnection.HTTP_UNAVAILABLE) return false
            if (attempt < BUSY_TRIES - 1) Thread.sleep(BUSY_WAIT_MS)
        }
        return false
    }

    /** The size of a file if the camera has it, without fetching it. Null when it does not. */
    fun sizeOf(path: String): Long? {
        val connection = connect(path, READ_TIMEOUT_MS)
        try {
            return if (connection.responseCode == HttpURLConnection.HTTP_OK) connection.contentLengthLong else null
        } finally {
            connection.disconnect()
        }
    }

    /** [count] bytes of a file from [offset] on. Null when the camera does not have that. */
    fun part(path: String, offset: Long, count: Int): ByteArray? {
        val connection = connect(path, READ_TIMEOUT_MS)
        try {
            connection.setRequestProperty("Range", "bytes=$offset-${offset + count - 1}")
            // a server that does not know about ranges sends the whole file, which is broken off then
            val before = when (connection.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> 0L
                HttpURLConnection.HTTP_OK -> offset
                else -> return null
            }
            val input = connection.inputStream
            var skipped = 0L
            while (skipped < before) {
                val n = input.skip(before - skipped)
                if (n <= 0) return null
                skipped += n
            }
            return input.readNBytes(count).takeIf { it.size == count }
        } finally {
            connection.disconnect()
        }
    }

    /** Copies a file into [output]. True only when every byte the camera announced has arrived. */
    fun download(path: String, output: OutputStream, knownSize: Long, keepGoing: () -> Boolean = { true }, onProgress: (Long, Long) -> Unit): Boolean {
        val connection = connect(path, DOWNLOAD_TIMEOUT_MS)
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return false
            val announced = connection.contentLengthLong
            val total = if (announced >= 0) announced else knownSize
            var done = 0L
            var reported = 0L
            val buffer = ByteArray(256 * 1024)
            connection.inputStream.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    done += n
                    if (done - reported >= PROGRESS_STEP) {
                        reported = done
                        onProgress(done, maxOf(total, done))
                        if (!keepGoing()) return false
                    }
                }
            }
            onProgress(done, maxOf(total, done))
            return if (announced >= 0) done == announced else done > 0
        } catch (e: IOException) {
            throw IOException("the transfer broke off: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** Every GoPro has this address on its own Wi-Fi network. */
        const val DEFAULT_HOST = "10.5.5.9:8080"
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val DOWNLOAD_TIMEOUT_MS = 20_000
        private const val BUSY_TRIES = 6
        private const val BUSY_WAIT_MS = 500L
        private const val PROGRESS_STEP = 1_000_000L
    }
}
