package com.naryzach.camlink.ble

import kotlinx.coroutines.flow.SharedFlow
import java.util.UUID

/** One indication or notification from the camera. */
class Incoming(val characteristic: UUID, val value: ByteArray)

/**
 * What the Canon protocol needs from a Bluetooth LE link. The real one is [AndroidGatt]; the tests use a fake camera, so the
 * whole pairing and location handshake can be checked without hardware.
 *
 * Operations are one at a time (Android allows only one outstanding GATT request); callers may call from several coroutines
 * and the implementation queues them.
 */
interface GattTransport {
    /** Everything the camera sends us. */
    val incoming: SharedFlow<Incoming>

    fun hasService(service: UUID): Boolean

    /** Switch on indications (or notifications, if that is all the characteristic offers). */
    suspend fun enableIndications(service: UUID, characteristic: UUID): Boolean

    /** A write that waits for the camera to acknowledge it. */
    suspend fun write(service: UUID, characteristic: UUID, value: ByteArray): Boolean

    /** The characteristic's current value, or null when it cannot be read. */
    suspend fun read(service: UUID, characteristic: UUID): ByteArray?
}
