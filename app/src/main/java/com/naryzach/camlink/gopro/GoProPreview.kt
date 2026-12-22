package com.naryzach.camlink.gopro

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/** Where the Live View screen wants the picture drawn. Null while that screen is closed. */
object PreviewSurface {
    val current = MutableStateFlow<Surface?>(null)
}

/**
 * Receives the camera's preview (an MPEG transport stream sent to the phone's UDP port 8554) and draws it on [PreviewSurface]. One thread does
 * both; the socket's buffer covers the moments the decoder takes.
 */
class GoProPreview(
    /** Ties the socket to the camera's network. */
    private val bind: (DatagramSocket) -> Unit,
    private val onSize: (Int, Int) -> Unit,
    private val log: (String) -> Unit,
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null

    /** When the last piece of video arrived (System.nanoTime), or when we started listening. */
    @Volatile
    private var lastDataNs = 0L
    val silentMs: Long get() = (System.nanoTime() - lastDataNs) / 1_000_000

    /** Starts the wait for video over, after asking the camera for it again. */
    fun expectData() {
        lastDataNs = System.nanoTime()
    }

    /** Opens the port. Do this before asking the camera to send. False when another app (GoPro Quik, for one) has the port. */
    fun start(): Boolean {
        if (running) return true
        val opened = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 2 * 1024 * 1024
                soTimeout = 500
                bind(InetSocketAddress(PORT))
            }
        } catch (e: Exception) {
            log("preview: port $PORT is not free (${e.message})")
            return false
        }
        try {
            bind(opened)
        } catch (e: Exception) {
            log("preview: could not tie the port to the camera's network (${e.message})")
        }
        socket = opened
        expectData()
        running = true
        thread = Thread({ receive(opened) }, "gopro-preview").apply { start() }
        return true
    }

    fun stop() {
        running = false
        socket?.close()
        socket = null
        thread?.join(1_500)
        thread = null
    }

    private fun receive(from: DatagramSocket) {
        val screen = Screen()
        val demuxer = TsDemuxer { codec, _, picture -> screen.show(codec, picture) }
        val buffer = ByteArray(65_536)
        val packet = DatagramPacket(buffer, buffer.size)
        var first = true
        try {
            while (running) {
                try {
                    packet.length = buffer.size
                    from.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                lastDataNs = System.nanoTime()
                if (first) log("preview: video is arriving")
                first = false
                demuxer.feed(buffer, packet.length)
            }
        } catch (e: Exception) {
            if (running) log("preview: stopped receiving (${e.javaClass.simpleName} ${e.message ?: ""})")
        } finally {
            screen.release()
            from.close()
        }
    }

    /** The decoder and the surface it draws on. Used by the receiving thread only. */
    private inner class Screen {
        private var decoder: MediaCodec? = null
        private var surface: Surface? = null
        private var codec: VideoCodec? = null
        private val info = MediaCodec.BufferInfo()

        /** When the decoder last gave a picture back, or was made. */
        private var lastOutputNs = 0L

        fun show(newCodec: VideoCodec, picture: ByteArray) {
            val wanted = PreviewSurface.current.value?.takeIf { it.isValid }
            if (decoder != null && (wanted !== surface || newCodec != codec)) release()
            if (wanted == null) return
            try {
                if (decoder == null && !open(newCodec, picture, wanted)) return
                val d = decoder ?: return
                // our own clock, not the stream's: that one jumps when the camera restarts its preview, and pictures are shown at once anyway
                val timeUs = System.nanoTime() / 1_000
                val input = d.dequeueInputBuffer(INPUT_WAIT_US)
                if (input >= 0) {
                    val room = d.getInputBuffer(input)
                    if (room != null && room.capacity() >= picture.size) {
                        room.clear()
                        room.put(picture)
                        d.queueInputBuffer(input, 0, picture.size, timeUs, 0)
                    } else {
                        d.queueInputBuffer(input, 0, 0, timeUs, 0)
                    }
                }
                draw(d)
                if (System.nanoTime() - lastOutputNs > STUCK_NS) {
                    log("preview: the decoder is stuck, starting it again")
                    release()
                }
            } catch (e: IllegalStateException) {
                // also how a surface that has just gone away shows itself; the next picture that can start a decoder makes a new one
                log("preview: decoder reset (${e.javaClass.simpleName})")
                release()
            }
        }

        /** A decoder can only begin at a picture that carries the stream's parameters; the camera sends one about every second. */
        private fun open(newCodec: VideoCodec, picture: ByteArray, target: Surface): Boolean {
            val format = NalUnits.formatOf(newCodec, picture) ?: return false
            val mediaFormat = MediaFormat.createVideoFormat(newCodec.mime, format.width, format.height)
            format.parameterSets.forEachIndexed { i, set -> mediaFormat.setByteBuffer("csd-$i", ByteBuffer.wrap(set)) }
            mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
            mediaFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val made = try {
                MediaCodec.createDecoderByType(newCodec.mime)
            } catch (e: java.io.IOException) {
                log("preview: this phone has no ${newCodec.name} decoder")
                return false
            }
            try {
                made.configure(mediaFormat, target, null, 0)
                made.start()
            } catch (e: Exception) {
                made.release()
                throw IllegalStateException(e)
            }
            decoder = made
            surface = target
            codec = newCodec
            lastOutputNs = System.nanoTime()
            log("preview: ${newCodec.name} ${format.width}x${format.height}")
            onSize(format.width, format.height)
            return true
        }

        private fun draw(d: MediaCodec) {
            while (true) {
                val output = d.dequeueOutputBuffer(info, 0)
                if (output >= 0) {
                    lastOutputNs = System.nanoTime()
                    d.releaseOutputBuffer(output, lastOutputNs)
                } else if (output != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    return
                }
            }
        }

        fun release() {
            decoder?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            decoder = null
            surface = null
            codec = null
        }
    }

    private companion object {
        const val PORT = 8554
        const val INPUT_WAIT_US = 15_000L

        /** Pictures keep going in and none has come out for this long. */
        const val STUCK_NS = 2_000_000_000L
    }
}
