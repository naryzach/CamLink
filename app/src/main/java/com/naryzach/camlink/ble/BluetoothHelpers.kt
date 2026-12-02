package com.naryzach.camlink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withTimeoutOrNull

/** True whenever Bluetooth is on, false when it is off; emits the current state first. */
fun Context.bluetoothEnabled(): Flow<Boolean> = callbackFlow {
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            trySend(adapter?.isEnabled == true)
        }
    }
    registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED)
    trySend(adapter?.isEnabled == true)
    awaitClose { unregisterReceiver(receiver) }
}

@SuppressLint("MissingPermission")
object BondHelper {
    /** Makes sure the phone has the camera's encryption keys (Android's "pairing"). The camera does not ask for a code. */
    suspend fun ensureBonded(context: Context, device: BluetoothDevice, timeoutMs: Long): Boolean {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return true
        val outcome = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val who = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                if (who.address != device.address) return
                val now = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                val before = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                if (now == BluetoothDevice.BOND_BONDED) outcome.complete(true)
                if (now == BluetoothDevice.BOND_NONE && before == BluetoothDevice.BOND_BONDING) outcome.complete(false)
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        try {
            if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond()) return false
            return withTimeoutOrNull(timeoutMs) { outcome.await() } ?: false
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    /** Forgets the bond. Android hides this call, so it can fail; then the user removes the camera in system Bluetooth settings. */
    fun removeBond(device: BluetoothDevice): Boolean = runCatching {
        device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
    }.getOrDefault(false)
}
