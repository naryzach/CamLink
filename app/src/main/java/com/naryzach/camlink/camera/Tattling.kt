package com.naryzach.camlink.camera

import java.io.IOException
import java.io.OutputStream

/** Tells apart the phone failing to write from the camera failing to send: both are IOExceptions. [failed] hears about the phone's. */
class Tattling(private val out: OutputStream, private val failed: (IOException) -> Unit) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) = try {
        out.write(b, off, len)
    } catch (e: IOException) {
        failed(e)
        throw e
    }
}
