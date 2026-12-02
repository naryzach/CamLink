package com.naryzach.camlink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * One Bluetooth LE connection to the camera, wrapped so the rest of the app can use plain suspend functions.
 * The caller must hold the BLUETOOTH_CONNECT permission (the service checks it before it gets here).
 */
@SuppressLint("MissingPermission")
class AndroidGatt(
    private val context: Context,
    private val device: BluetoothDevice,
    private val log: (String) -> Unit = {},
) : GattTransport {

    sealed interface State {
        data object Connecting : State
        data object Connected : State
        data class Disconnected(val status: Int) : State
    }

    private val _state = MutableStateFlow<State>(State.Connecting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<Incoming>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<Incoming> = _incoming.asSharedFlow()

    // Android allows one GATT request at a time; each one parks here until its callback arrives
    private val opLock = Mutex()

    @Volatile
    private var pending: CompletableDeferred<Int>? = null

    @Volatile
    private var gatt: BluetoothGatt? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("link: state $newState, status $status")
            when {
                newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS -> _state.value = State.Connected
                newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS -> {
                    _state.value = State.Disconnected(status)
                    pending?.complete(LINK_LOST)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            lastRead = if (status == BluetoothGatt.GATT_SUCCESS) value else null
            pending?.complete(status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            log("camera sent ${characteristic.uuid.short()}: ${value.joinToString("") { "%02x".format(it.toInt() and 0xFF) }}")
            _incoming.tryEmit(Incoming(characteristic.uuid, value))
        }
    }

    /**
     * Opens the link. With [autoConnect] false it tries right now and gives up after [timeoutMs] (fast when the camera is on);
     * with true the phone keeps listening in the background and connects the moment the camera appears (slow to start, no timeout needed).
     */
    suspend fun connect(autoConnect: Boolean, timeoutMs: Long, interruptOn: Flow<Unit>? = null): Boolean {
        closeGatt()
        _state.value = State.Connecting
        val g = device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE) ?: return false
        gatt = g
        // [interruptOn] ends the wait early (returns false) so the caller can try a faster, direct connect
        val outcomes: Flow<Any> = if (interruptOn == null) _state else merge(_state, interruptOn.map { INTERRUPTED })
        val result = withTimeoutOrNull(timeoutMs) { outcomes.first { it !is State.Connecting } }
        if (result is State.Connected) return true
        closeGatt()
        return false
    }

    suspend fun discoverServices(): Boolean {
        val status = op(DISCOVER_TIMEOUT_MS) { it.discoverServices() }
        if (status != BluetoothGatt.GATT_SUCCESS) log("service discovery failed: ${describe(status)}")
        if (status == BluetoothGatt.GATT_SUCCESS) dumpTable()
        return status == BluetoothGatt.GATT_SUCCESS
    }

    @Volatile
    private var lastRead: ByteArray? = null

    /**
     * Reads everything readable and subscribes to everything that notifies, in Canon's services, and logs what comes back. A research
     * aid for working out what Camera Connect does that this app does not (the camera hangs up 44 s after every reconnect).
     */
    suspend fun explore() {
        val services = gatt?.services?.filter { it.uuid.toString().endsWith(CANON_SUFFIX) } ?: return
        for (service in services) {
            for (c in service.characteristics) {
                if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) continue
                lastRead = null
                val status = op(WRITE_TIMEOUT_MS) { it.readCharacteristic(c) }
                val bytes = lastRead
                log("read ${c.uuid.short()}: " + if (status == BluetoothGatt.GATT_SUCCESS && bytes != null) text(bytes) else describe(status))
            }
        }
        for (service in services) {
            for (c in service.characteristics) {
                if (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0) continue
                if (c.uuid == CHR_NAME_ALREADY_SUBSCRIBED || c.uuid == CHR_GEO_STATUS_ALREADY_SUBSCRIBED) continue
                val ok = enableIndications(service.uuid, c.uuid)
                log("subscribed to ${c.uuid.short()}: $ok")
            }
        }
    }

    private fun text(bytes: ByteArray): String {
        val hex = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val ascii = bytes.map { if (it in 32..126) it.toInt().toChar() else '.' }.joinToString("")
        return "$hex  \"$ascii\""
    }

    /** Everything the camera offers, for working out what the real app does. R = read, W = write, w = write without response, N = notify, I = indicate. */
    private fun dumpTable() {
        gatt?.services?.forEach { service ->
            log("service ${service.uuid}")
            service.characteristics.forEach { c ->
                val p = c.properties
                val props = buildString {
                    if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) append('R')
                    if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) append('W')
                    if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) append('w')
                    if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) append('N')
                    if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) append('I')
                }
                log("  char ${c.uuid} $props")
            }
        }
    }

    /** Suspends until the link is gone, whatever the reason. */
    suspend fun awaitDisconnected() {
        _state.first { it is State.Disconnected }
    }

    /** A slower radio schedule: location is only written every few seconds, so save the battery once setup is done. */
    fun saveBattery() {
        gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
    }

    fun close() {
        closeGatt()
        _state.value = State.Disconnected(CLOSED_BY_US)
        pending?.complete(LINK_LOST)
    }

    override fun hasService(service: UUID): Boolean = gatt?.getService(service) != null

    override suspend fun enableIndications(service: UUID, characteristic: UUID): Boolean {
        val g = gatt ?: return false
        val found = g.getService(service)?.getCharacteristic(characteristic) ?: return false
        val indicate = found.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        val notify = found.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        if (!indicate && !notify) return false
        if (!g.setCharacteristicNotification(found, true)) return false
        val cccd = found.getDescriptor(CCCD) ?: return false
        val value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val status = op(WRITE_TIMEOUT_MS) { it.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS }
        if (status != BluetoothGatt.GATT_SUCCESS) log("subscribe to ${characteristic.short()} failed: ${describe(status)}")
        return status == BluetoothGatt.GATT_SUCCESS
    }

    override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray): Boolean {
        val found = gatt?.getService(service)?.getCharacteristic(characteristic)
        if (found == null) {
            log("write: no characteristic ${characteristic.short()}")
            return false
        }
        val type = if (found.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val status = op(WRITE_TIMEOUT_MS) { it.writeCharacteristic(found, value, type) == BluetoothStatusCodes.SUCCESS }
        if (status != BluetoothGatt.GATT_SUCCESS) log("write to ${characteristic.short()} failed: ${describe(status)}")
        return status == BluetoothGatt.GATT_SUCCESS
    }

    override suspend fun read(service: UUID, characteristic: UUID): ByteArray? {
        val found = gatt?.getService(service)?.getCharacteristic(characteristic)
        if (found == null) {
            log("read: no characteristic ${characteristic.short()}")
            return null
        }
        var value: ByteArray? = null
        val status = op(WRITE_TIMEOUT_MS) {
            lastRead = null
            it.readCharacteristic(found)
        }
        if (status == BluetoothGatt.GATT_SUCCESS) value = lastRead else log("read of ${characteristic.short()} failed: ${describe(status)}")
        return value
    }

    private suspend fun op(timeoutMs: Long, start: (BluetoothGatt) -> Boolean): Int = opLock.withLock {
        val g = gatt
        if (g == null || _state.value !is State.Connected) return@withLock NOT_CONNECTED
        val waiting = CompletableDeferred<Int>()
        pending = waiting
        try {
            if (!start(g)) return@withLock START_FAILED
            withTimeoutOrNull(timeoutMs) { waiting.await() } ?: TIMED_OUT
        } finally {
            pending = null
        }
    }

    private fun closeGatt() {
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
    }

    private fun describe(status: Int): String = when (status) {
        NOT_CONNECTED -> "not connected"
        START_FAILED -> "Android refused to start it"
        TIMED_OUT -> "no answer from the camera"
        LINK_LOST -> "the link dropped"
        BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION -> "not bonded (status $status)"
        else -> "status $status"
    }

    private fun UUID.short(): String = toString().substring(0, 8)

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val CANON_SUFFIX = "-0000-1000-0000-d8492fffa821"
        val CHR_NAME_ALREADY_SUBSCRIBED: UUID = UUID.fromString("00010006-0000-1000-0000-d8492fffa821")
        val CHR_GEO_STATUS_ALREADY_SUBSCRIBED: UUID = UUID.fromString("00040003-0000-1000-0000-d8492fffa821")
        const val WRITE_TIMEOUT_MS = 10_000L
        const val DISCOVER_TIMEOUT_MS = 20_000L
        const val NOT_CONNECTED = -100
        const val START_FAILED = -101
        const val TIMED_OUT = -102
        const val LINK_LOST = -103
        const val CLOSED_BY_US = -1
        val INTERRUPTED = Any()
    }
}
