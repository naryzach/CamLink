package com.naryzach.camlink

import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.ptp.PtpIp
import com.naryzach.camlink.ptp.PtpIpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.SocketFactory
import kotlin.concurrent.thread
import org.junit.Test

class PtpIpTest {
    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun ptpString(s: String): ByteArray {
        val chars = (s + "\u0000").toByteArray(Charsets.UTF_16LE)
        return byteArrayOf((chars.size / 2).toByte()) + chars
    }

    @Test
    fun `hello packet has the layout of the PTP IP spec`() {
        val guid = ByteArray(16) { it.toByte() }
        val packet = PtpIp.initCommandRequest(guid, "Hi")
        // length, type 1, 16 bytes of GUID, "Hi" + null in UTF-16LE, version 1.0
        assertEquals(8 + 16 + 6 + 4, packet.size)
        assertEquals("22000000" + "01000000" + Hex.encode(guid) + "480069000000" + "00000100", Hex.encode(packet))
    }

    @Test
    fun `operation request layout`() {
        // OpenSession (0x1002), transaction 0, session id 1
        assertEquals("16000000" + "06000000" + "01000000" + "0210" + "00000000" + "01000000", Hex.encode(PtpIp.operationRequest(0x1002, 0, 1)))
    }

    @Test
    fun `reads one packet and leaves the next`() {
        val bytes = PtpIp.encode(7, byteArrayOf(1, 2, 3)) + PtpIp.encode(8, byteArrayOf())
        val input = ByteArrayInputStream(bytes)
        val first = PtpIp.readPacket(input)
        assertEquals(7, first.type)
        assertEquals(listOf<Byte>(1, 2, 3), first.payload.toList())
        assertEquals(8, PtpIp.readPacket(input).type)
    }

    @Test
    fun `device info is parsed`() {
        val data = le(2 + 4 + 2).putShort(100).putInt(0xB).putShort(100).array() +
            ptpString("Canon") +
            le(2).putShort(0).array() +
            le(4 + 4).putInt(2).putShort(0x1001).putShort(0x9101.toShort()).array() +
            le(4).putInt(0).array() + // events
            le(4 + 2).putInt(1).putShort(0xD101.toShort()).array() + // properties
            le(4).putInt(0).array() + le(4).putInt(0).array() + // capture + image formats
            ptpString("Canon Inc.") + ptpString("Canon EOS R6m2") + ptpString("3-1.7.0") + ptpString("12345")
        val info = PtpIp.parseDeviceInfo(data)!!
        assertEquals("Canon Inc.", info.manufacturer)
        assertEquals("Canon EOS R6m2", info.model)
        assertEquals("3-1.7.0", info.deviceVersion)
        assertEquals(listOf(0x1001, 0x9101), info.operations)
        assertEquals(listOf(0xD101), info.properties)
    }

    @Test
    fun `cut-short device info gives null instead of crashing`() {
        assertEquals(null, PtpIp.parseDeviceInfo(ByteArray(5)))
    }

    /** A pretend camera on the loopback address: answers the hello, the event channel, OpenSession and GetDeviceInfo. */
    @Test
    fun `whole conversation against a fake camera`() {
        val server = ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val deviceInfo = le(2 + 4 + 2).putShort(100).putInt(0xB).putShort(100).array() + ptpString("") + le(2).putShort(0).array() +
            le(4 + 2).putInt(1).putShort(0x1001).array() + le(4).putInt(0).array() + le(4).putInt(0).array() + le(4).putInt(0).array() + le(4).putInt(0).array() +
            ptpString("Canon Inc.") + ptpString("Fake EOS") + ptpString("1") + ptpString("2")
        val cameraThread = thread {
            // command connection
            val cmd = server.accept()
            val cmdIn = cmd.getInputStream()
            val cmdOut = cmd.getOutputStream()
            val hello = PtpIp.readPacket(cmdIn)
            assertEquals(PtpIp.INIT_COMMAND_REQUEST, hello.type)
            val ack = le(4 + 16 + 10 + 4).putInt(7).put(ByteArray(16)).put("Fake\u0000".toByteArray(Charsets.UTF_16LE)).putInt(0x10000).array()
            cmdOut.write(PtpIp.encode(PtpIp.INIT_COMMAND_ACK, ack))
            // event connection
            val evt = server.accept()
            val eventHello = PtpIp.readPacket(evt.getInputStream())
            assertEquals(PtpIp.INIT_EVENT_REQUEST, eventHello.type)
            assertEquals(7, ByteBuffer.wrap(eventHello.payload).order(ByteOrder.LITTLE_ENDIAN).getInt())
            evt.getOutputStream().write(PtpIp.encode(PtpIp.INIT_EVENT_ACK, byteArrayOf()))
            // OpenSession
            val open = PtpIp.readPacket(cmdIn)
            assertEquals(PtpIp.OPERATION_REQUEST, open.type)
            cmdOut.write(PtpIp.encode(PtpIp.OPERATION_RESPONSE, le(2 + 4).putShort(0x2001).putInt(0).array()))
            // GetDeviceInfo with a data phase
            val get = PtpIp.readPacket(cmdIn)
            val transaction = ByteBuffer.wrap(get.payload, 6, 4).order(ByteOrder.LITTLE_ENDIAN).getInt()
            cmdOut.write(PtpIp.encode(PtpIp.START_DATA, le(4 + 8).putInt(transaction).putLong(deviceInfo.size.toLong()).array()))
            cmdOut.write(PtpIp.encode(PtpIp.END_DATA, le(4).putInt(transaction).array() + deviceInfo))
            cmdOut.write(PtpIp.encode(PtpIp.OPERATION_RESPONSE, le(2 + 4).putShort(0x2001).putInt(transaction).array()))
            cmd.close(); evt.close(); server.close()
        }
        PtpIpClient(SocketFactory.getDefault(), "127.0.0.1", server.localPort).use { client ->
            val hello = client.connect(ByteArray(16), "CamLink", answerTimeoutMs = 5_000)
            assertTrue(hello is PtpIpClient.Connected.Yes)
            assertEquals(7, (hello as PtpIpClient.Connected.Yes).connectionNumber)
            assertEquals("Fake", hello.cameraName)
            assertTrue(client.operation(PtpIp.OP_OPEN_SESSION, 1).ok)
            val reply = client.operation(PtpIp.OP_GET_DEVICE_INFO)
            assertTrue(reply.ok)
            assertEquals("Fake EOS", PtpIp.parseDeviceInfo(reply.data)!!.model)
        }
        cameraThread.join(5_000)
    }
}
