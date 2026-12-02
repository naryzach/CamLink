package com.naryzach.camlink.canon

import java.util.UUID

/**
 * The Bluetooth LE side of Canon's "smartphone" protocol, the one Camera Connect speaks.
 *
 * Nothing here comes from Canon documentation. It was reverse engineered by the open-source furble project
 * (https://github.com/gkoh/furble, lib/furble/CanonEOSSmart.cpp) and the location packet by the same author's write-up
 * (https://furble-blog.pages.dev/posts/canon-gps). Verified against the byte example in that write-up (see CanonGeoTest);
 * NOT yet verified against an EOS R6 Mark II.
 */
object CanonProtocol {
    private fun canon(shortId: Long): UUID = UUID.fromString("%08x-0000-1000-0000-d8492fffa821".format(shortId))

    /** The camera advertises this service while it is in Bluetooth pairing mode. */
    val PAIRING_SERVICE: UUID = canon(0x00010000)

    /** Write: 0x01 + our name. Also where the camera sends its answer to the pairing request (an indication). */
    val CHR_NAME: UUID = canon(0x00010006)

    /** Write: 0x03 + our 16-byte id, 0x04 + our name, 0x05 0x02 = "ask the user", later 0x01 = "pairing done". */
    val CHR_IDENTITY: UUID = canon(0x0001000a)

    val MODE_SERVICE: UUID = canon(0x00030000)

    /** Write 0x02 to put the camera in "shoot" mode. */
    val CHR_MODE: UUID = canon(0x00030010)

    /** Write 00 01 = shutter button pressed, 00 02 = released. Lives in the same service as the mode characteristic. */
    val CHR_SHUTTER: UUID = canon(0x00030030)

    val GEO_SERVICE: UUID = canon(0x00040000)

    /** Write: 0x01 to switch location on, then the 20-byte location packets. */
    val CHR_GEO: UUID = canon(0x00040002)

    /** The camera indicates here: 0x03 = "send me location", 0x02 = "location is on". */
    val CHR_GEO_STATUS: UUID = canon(0x00040003)

    /** Read: one byte (01). The first thing Camera Connect reads when it reconnects to a camera that already knows it. */
    val CHR_PAIRING_STATE: UUID = canon(0x00010005)

    /** The camera's Wi-Fi hand-off, found by reading Camera Connect's code and confirmed on an EOS R6 Mark II (2026-12-01). */
    val WIFI_SERVICE: UUID = canon(0x00020000)

    /** Read: feature bits (7f000000 on the R6 Mark II). */
    val CHR_WIFI_CAPS: UUID = canon(0x00020001)

    /** Write 0a = "tell me your access point settings", 01 = start Wi-Fi, 02 = stop. The camera answers the first on this same characteristic. */
    val CHR_WIFI_COMMAND: UUID = canon(0x00020002)

    /** The camera signals here: [1, 3] start accepted, [2, 3] ready, [1, 4..9] refused (7 = busy with its own Wi-Fi use). */
    val CHR_WIFI_STATUS: UUID = canon(0x00020003)

    /** Read: the camera network's name (20 bytes of text). */
    val CHR_WIFI_SSID: UUID = canon(0x00020004)

    /** Read: the security types the camera offers (up to five little-endian 32-bit numbers; 22 is WPA3-SAE, 9 is WPA2-PSK). */
    val CHR_WIFI_SECURITY: UUID = canon(0x00020005)

    /** Read: the camera network's password (8 bytes of text). */
    val CHR_WIFI_PASSWORD: UUID = canon(0x00020006)

    const val WIFI_SECURITY_WPA2 = 9
    const val WIFI_SECURITY_WPA3 = 22

    val WIFI_REQUEST_AP: ByteArray = byteArrayOf(0x0a)
    val WIFI_START: ByteArray = byteArrayOf(0x01)
    val WIFI_STOP: ByteArray = byteArrayOf(0x02)

    /** "Start, and use security type 9 (WPA2-PSK)": the 4-byte number goes out least significant byte first. */
    val WIFI_START_WPA2: ByteArray = byteArrayOf(0x04, 0x09, 0x00, 0x00, 0x00)

    /** Characteristics Camera Connect subscribes to when it reconnects, in the order it does. */
    val RECONNECT_SUBSCRIPTIONS: List<Pair<UUID, UUID>> = listOf(
        PAIRING_SERVICE to CHR_NAME,
        PAIRING_SERVICE to canon(0x0001000c),
        WIFI_SERVICE to CHR_WIFI_STATUS,
        WIFI_SERVICE to CHR_WIFI_COMMAND,
        MODE_SERVICE to canon(0x00030001),
        MODE_SERVICE to canon(0x00030002),
        MODE_SERVICE to canon(0x00030011),
        MODE_SERVICE to canon(0x00030021),
        MODE_SERVICE to canon(0x00030031),
        GEO_SERVICE to CHR_GEO_STATUS,
    )

    const val PAIR_ACCEPT = 0x02
    const val PAIR_REJECT = 0x03

    const val GEO_REQUEST = 0x03
    const val GEO_SUCCESS = 0x02

    val GEO_ENABLE: ByteArray = byteArrayOf(0x01)
    val MODE_SHOOT: ByteArray = byteArrayOf(0x02)
    val PAIRING_DONE: ByteArray = byteArrayOf(0x01)
    val SHUTTER_PRESS: ByteArray = byteArrayOf(0x00, 0x01)
    val SHUTTER_RELEASE: ByteArray = byteArrayOf(0x00, 0x02)

    /** Step numbers used as the first byte of the identity writes. */
    const val STEP_NAME = 0x01
    const val STEP_UUID = 0x03
    const val STEP_NAME_AGAIN = 0x04
    const val STEP_ASK_USER = 0x05
}
