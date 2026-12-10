package com.naryzach.camlink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import com.naryzach.camlink.canon.CameraAdvert
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Android quietly weakens a scan that has run for 30 minutes, so it is started again before that. */
private const val RESTART_SCAN_MS = 25 * 60_000L

/** If the scan cannot be started (Android limits how often), try again after this. */
private const val RETRY_SCAN_MS = 35_000L

/**
 * Listens for one camera's advertisements and gives the maker's data of each. Listening sends nothing to the camera, so it cannot wake it.
 * Needs the BLUETOOTH_SCAN permission (the caller checks it).
 */
@SuppressLint("MissingPermission")
fun Context.cameraAdvertisements(address: String, log: (String) -> Unit = {}): Flow<ByteArray> = callbackFlow {
    val scanner = getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
    if (scanner == null) {
        log("cannot listen for the camera: no Bluetooth scanner")
        close()
        return@callbackFlow
    }
    var failed = false
    var bare = 0
    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getManufacturerSpecificData(CameraAdvert.COMPANY_ID)
            if (data != null) {
                trySend(data)
            } else if (bare++ < 30) {
                // TEMPORARY (2026-12-09): what arrives without a status; not to be committed
                val raw = result.scanRecord?.bytes?.take(40)?.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                log("TEMP no status: connectable=${result.isConnectable} legacy=${result.isLegacy} type=${result.dataStatus} rssi=${result.rssi} raw=$raw")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            log("listening for the camera failed: code $errorCode")
            failed = true
        }
    }
    val filters = listOf(ScanFilter.Builder().setDeviceAddress(address).build())
    val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
    val keeper = launch {
        while (isActive) {
            failed = false
            runCatching { scanner.startScan(filters, settings, callback) }
                .onFailure { log("could not start listening: ${it.javaClass.simpleName}"); failed = true }
            var ran = 0L
            while (!failed && ran < RESTART_SCAN_MS) {
                delay(1_000)
                ran += 1_000
            }
            runCatching { scanner.stopScan(callback) }
            if (failed) delay(RETRY_SCAN_MS)
        }
    }
    awaitClose {
        keeper.cancel()
        runCatching { scanner.stopScan(callback) }
    }
}
