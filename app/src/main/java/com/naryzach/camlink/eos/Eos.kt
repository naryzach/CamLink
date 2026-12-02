package com.naryzach.camlink.eos

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Canon's EOS extension of PTP, as seen in the capture of EOS Utility talking to an EOS R6 Mark II (and documented, for older bodies, by libgphoto2).
 * Operation and property codes below were each seen on the wire unless marked "from libgphoto2".
 */
object Eos {
    const val OP_SET_PROP = 0x9110
    const val OP_SET_REMOTE_MODE = 0x9114
    const val OP_SET_EVENT_MODE = 0x9115
    const val OP_GET_EVENT = 0x9116
    const val OP_SET_UI_LOCK = 0x911B
    const val OP_RESET_UI_LOCK = 0x911C
    const val OP_REMOTE_RELEASE_ON = 0x9128
    const val OP_REMOTE_RELEASE_OFF = 0x9129
    const val OP_GET_VIEWFINDER = 0x9153
    const val OP_ZOOM = 0x9158

    const val PROP_AV = 0xD101
    const val PROP_TV = 0xD102
    const val PROP_ISO = 0xD103
    const val PROP_EXP_COMP = 0xD104
    const val PROP_AE_MODE = 0xD105 // from libgphoto2
    const val PROP_DRIVE_MODE = 0xD106 // from libgphoto2
    const val PROP_METERING = 0xD107 // from libgphoto2
    const val PROP_FOCUS_MODE = 0xD108 // from libgphoto2
    const val PROP_WB = 0xD109
    const val PROP_PICTURE_STYLE = 0xD110
    const val PROP_CAPTURE_DEST = 0xD11C
    const val PROP_CLOCK = 0xD17C
    const val PROP_EVF_OUTPUT = 0xD1B0
    const val PROP_AF_METHOD = 0xD1BA
    const val PROP_LEVEL = 0xD1C9

    const val EVF_OFF = 0
    const val EVF_PC_AND_CAMERA = 3
    const val DEST_CARD = 1
    const val DEST_PC = 4

    const val EVENT_OBJECT_ADDED_EX = 0xC181
    const val EVENT_PROP_CHANGED = 0xC189
    const val EVENT_AVAIL_LIST = 0xC18A
    const val EVENT_OBJECT_ADDED_EX64 = 0xC1A7
    const val EVENT_OBJECT_ADDED_NEW = 0xC1A9

    /** The data of SetDevicePropValueEx: its own length (12), the property, the new value. */
    fun setPropPayload(prop: Int, value: Int): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(12).putInt(prop).putInt(value).array()
}

sealed interface EosEvent {
    data class PropChanged(val prop: Int, val value: Int) : EosEvent

    /** The values the camera will currently accept for [prop], as codes. */
    data class AvailList(val prop: Int, val values: List<Int>) : EosEvent

    /** Emitted when the camera writes a new photo/video to its card (0xC1A9, 0xC1A7, or 0xC181). */
    data class ObjectAdded(val handle: Int, val storageId: Int, val format: Int, val sizeBytes: Long) : EosEvent

    data class Other(val type: Int, val payload: ByteArray) : EosEvent
}

object EosEvents {
    /** The data of a GetEvent reply: records of (size, type, payload), ended by a record of type 0. */
    fun parse(data: ByteArray): List<EosEvent> {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val events = ArrayList<EosEvent>()
        var offset = 0
        while (offset + 8 <= data.size) {
            val size = b.getInt(offset)
            val type = b.getInt(offset + 4)
            if (size < 8 || offset + size > data.size || type == 0) break
            val end = offset + size
            when (type) {
                Eos.EVENT_PROP_CHANGED -> if (size >= 16) events += EosEvent.PropChanged(b.getInt(offset + 8), b.getInt(offset + 12))
                Eos.EVENT_AVAIL_LIST -> if (size >= 20) {
                    val prop = b.getInt(offset + 8)
                    val count = b.getInt(offset + 16)
                    val values = ArrayList<Int>()
                    var p = offset + 20
                    while (values.size < count && p + 4 <= end) {
                        values += b.getInt(p)
                        p += 4
                    }
                    events += EosEvent.AvailList(prop, values)
                }
                Eos.EVENT_OBJECT_ADDED_NEW -> if (size >= 28) {
                    // Verified in R6 II capture: +8 handle(u32), +12 format(u16/u32), +20 size(u64)
                    val handle = b.getInt(offset + 8)
                    val format = b.getShort(offset + 12).toInt() and 0xFFFF
                    val sizeBytes = b.getLong(offset + 20)
                    events += EosEvent.ObjectAdded(handle, 0, format, sizeBytes)
                }
                Eos.EVENT_OBJECT_ADDED_EX64 -> if (size >= 32) {
                    val handle = b.getInt(offset + 8)
                    val storageId = b.getInt(offset + 12)
                    val format = b.getShort(offset + 16).toInt() and 0xFFFF
                    val sizeBytes = b.getLong(offset + 24)
                    events += EosEvent.ObjectAdded(handle, storageId, format, sizeBytes)
                }
                Eos.EVENT_OBJECT_ADDED_EX -> if (size >= 28) {
                    val handle = b.getInt(offset + 8)
                    val storageId = b.getInt(offset + 12)
                    val format = b.getShort(offset + 16).toInt() and 0xFFFF
                    val sizeBytes = b.getInt(offset + 24).toLong() and 0xFFFF_FFFFL
                    events += EosEvent.ObjectAdded(handle, storageId, format, sizeBytes)
                }
                else -> events += EosEvent.Other(type, data.copyOfRange(offset + 8, end))
            }
            offset = end
        }
        return events
    }
}

/** Turns the camera's setting codes into what a photographer reads (and back). The camera only ever offers codes, so there is no reverse table. */
object EosValues {
    private val ISO_STEPS = doubleArrayOf(
        100.0, 125.0, 160.0, 200.0, 250.0, 320.0, 400.0, 500.0, 640.0, 800.0, 1000.0, 1250.0, 1600.0, 2000.0, 2500.0, 3200.0, 4000.0, 5000.0,
        6400.0, 8000.0, 10000.0, 12800.0, 16000.0, 20000.0, 25600.0, 32000.0, 40000.0, 51200.0, 64000.0, 80000.0, 102400.0,
    )
    private val F_STOPS = doubleArrayOf(
        1.0, 1.1, 1.2, 1.4, 1.6, 1.8, 2.0, 2.2, 2.5, 2.8, 3.2, 3.5, 4.0, 4.5, 5.0, 5.6, 6.3, 7.1, 8.0, 9.0, 10.0, 11.0, 13.0, 14.0, 16.0, 18.0, 20.0, 22.0, 25.0,
        29.0, 32.0, 36.0, 40.0, 45.0, 51.0, 57.0, 64.0,
    )
    private val SHUTTER_STEPS = doubleArrayOf( // seconds, longest first
        30.0, 25.0, 20.0, 15.0, 13.0, 10.0, 8.0, 6.0, 5.0, 4.0, 3.2, 2.5, 2.0, 1.6, 1.3, 1.0, 0.8, 0.6, 0.5, 0.4, 0.3, 1 / 4.0, 1 / 5.0, 1 / 6.0, 1 / 8.0,
        1 / 10.0, 1 / 13.0, 1 / 15.0, 1 / 20.0, 1 / 25.0, 1 / 30.0, 1 / 40.0, 1 / 50.0, 1 / 60.0, 1 / 80.0, 1 / 100.0, 1 / 125.0, 1 / 160.0, 1 / 200.0,
        1 / 250.0, 1 / 320.0, 1 / 400.0, 1 / 500.0, 1 / 640.0, 1 / 800.0, 1 / 1000.0, 1 / 1250.0, 1 / 1600.0, 1 / 2000.0, 1 / 2500.0, 1 / 3200.0,
        1 / 4000.0, 1 / 5000.0, 1 / 6400.0, 1 / 8000.0, 1 / 10000.0, 1 / 12800.0, 1 / 16000.0, 1 / 20000.0,
    )

    private fun nearest(steps: DoubleArray, x: Double): Double = steps.minBy { abs(ln(it) - ln(x)) }

    /** 0 is Auto; otherwise 100 x 2^((code - 0x48) / 8), a code step of 8 being one stop. */
    fun iso(code: Int): String = if (code == 0) "Auto" else nearest(ISO_STEPS, 100.0 * 2.0.pow((code - 0x48) / 8.0)).roundToInt().toString()

    /** f-number = 2^((code - 8) / 16): 0x08 is f/1.0, 0x18 f/2, 0x28 f/4, 0x38 f/8. */
    fun aperture(code: Int): String {
        val f = nearest(F_STOPS, 2.0.pow((code - 8) / 16.0))
        return "f/" + if (f == f.roundToInt().toDouble()) f.roundToInt().toString() else "%.1f".format(java.util.Locale.US, f)
    }

    /** Seconds = 2^(-(code - 0x38) / 8): 0x38 is 1 s, 0x70 about 1/125 s, 0x10 about 30 s. 0x0C is Bulb. */
    fun shutter(code: Int): String {
        if (code == 0x0C) return "Bulb"
        val s = nearest(SHUTTER_STEPS, 2.0.pow(-(code - 0x38) / 8.0))
        return if (s >= 0.29) {
            (if (s == s.roundToInt().toDouble()) s.roundToInt().toString() else "%.1f".format(java.util.Locale.US, s)) + "\""
        } else {
            "1/" + (1 / s).roundToInt()
        }
    }

    /** A signed byte in eighths of a stop. */
    fun exposureComp(code: Int): String {
        val eighths = code.toByte().toInt()
        if (eighths == 0) return "0"
        val stops = eighths / 8.0
        val third = (stops * 3).roundToInt()
        val whole = abs(third) / 3
        val frac = abs(third) % 3
        val text = when (frac) {
            0 -> "$whole"
            1 -> if (whole == 0) "1/3" else "$whole 1/3"
            else -> if (whole == 0) "2/3" else "$whole 2/3"
        }
        return (if (third < 0) "−" else "+") + text
    }

    fun whiteBalance(code: Int): String = when (code) {
        0 -> "Auto"
        1 -> "Daylight"
        2 -> "Cloudy"
        3 -> "Tungsten"
        4 -> "Fluorescent"
        5 -> "Flash"
        6 -> "Custom"
        8 -> "Shade"
        9 -> "Color temp"
        0x17 -> "Auto (white)"
        else -> "WB %02x".format(code)
    }

    fun driveMode(code: Int): String = when (code) {
        0 -> "Single"
        1 -> "Continuous"
        4 -> "Continuous H+"
        5 -> "Continuous L"
        6 -> "Continuous H"
        0x10 -> "Timer 10s"
        0x11 -> "Timer 2s"
        else -> "Drive %02x".format(code)
    }

    fun metering(code: Int): String = when (code) {
        1 -> "Spot"
        3 -> "Evaluative"
        4 -> "Partial"
        5 -> "Center-weighted"
        else -> "Meter %02x".format(code)
    }

    fun afMethod(code: Int): String = when (code) {
        0x00 -> "1-point AF"
        0x01 -> "Expand AF"
        0x02 -> "Expand AF around"
        0x04 -> "Flexible Zone 1"
        0x05 -> "Flexible Zone 2"
        0x06 -> "Flexible Zone 3"
        0x08 -> "Whole area AF"
        0x0A -> "Spot AF"
        0x0E -> "Tracking"
        else -> "AF %02x".format(code)
    }

    fun label(prop: Int, code: Int): String = when (prop) {
        Eos.PROP_ISO -> iso(code)
        Eos.PROP_AV -> aperture(code)
        Eos.PROP_TV -> shutter(code)
        Eos.PROP_EXP_COMP -> exposureComp(code)
        Eos.PROP_WB -> whiteBalance(code)
        Eos.PROP_DRIVE_MODE -> driveMode(code)
        Eos.PROP_METERING -> metering(code)
        Eos.PROP_AF_METHOD -> afMethod(code)
        else -> "0x%x".format(code)
    }
}

object LiveView {
    /** The JPEG inside a GetViewFinderData reply: from the first start-of-image to the last end-of-image. Null when the camera sent no frame. */
    fun jpegOf(reply: ByteArray): ByteArray? {
        var start = -1
        for (i in 0 until reply.size - 2) {
            if (reply[i] == 0xFF.toByte() && reply[i + 1] == 0xD8.toByte() && reply[i + 2] == 0xFF.toByte()) {
                start = i
                break
            }
        }
        if (start < 0) return null
        var end = -1
        for (i in reply.size - 2 downTo start + 2) {
            if (reply[i] == 0xFF.toByte() && reply[i + 1] == 0xD9.toByte()) {
                end = i + 2
                break
            }
        }
        return if (end > start) reply.copyOfRange(start, end) else null
    }
}
