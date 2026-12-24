package com.naryzach.camlink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Android quietly weakens a search that goes on for long (a OnePlus 12 does after 5 minutes, others after 30), so it is started again now and then. */
private const val RESTART_SCAN_MS = 25 * 60_000L

/** If a search cannot be started (Android limits how often), try again after this. */
private const val RETRY_SCAN_MS = 35_000L

/**
 * How often Android is to hand over what it has collected. With the screen off it takes up to 80 seconds, and this search does not listen all the time, so
 * a camera that is far away may be heard only every few minutes.
 */
private const val COLLECT_MS = 30_000L

/** So long the collecting goes on after the screen has come on, so that switching it on and off does not use up the starts that Android allows. */
private const val COLLECT_LONGER_MS = 30_000L

/** Android lets the phone fall asleep again right after it has handed over what it has collected. */
private const val AWAKE_MS = 2_000L

/**
 * What a camera says about itself, and how strong its signal was in dBm: some -50 next to it, -90 at the end of its reach. Not [current] if it has said
 * something else since: Android may hand over several of them at once.
 */
class Advertisement(val data: ByteArray, val signal: Int, val current: Boolean)

/**
 * Listens for one camera's advertisements and gives the maker's data of each. Listening sends nothing to the camera, so it cannot wake it.
 * Needs the BLUETOOTH_SCAN permission (the caller checks it). [companyIds] are the Bluetooth company ids the maker's data may be filed under.
 *
 * There are two searches. The first one tells at once. But some phones (a OnePlus 12 does) pause every search like it when they have been lying still for
 * a while with the screen off, until they are moved: just when the backup wants to know about the camera. They spare a search whose results are collected
 * by the Bluetooth chip and handed over now and then, so that is the second one, while the screen is off.
 */
@SuppressLint("MissingPermission")
fun Context.cameraAdvertisements(address: String, companyIds: List<Int>, log: (String) -> Unit = {}): Flow<Advertisement> = callbackFlow {
    val adapter = getSystemService(BluetoothManager::class.java)?.adapter
    val scanner = adapter?.bluetoothLeScanner
    if (scanner == null) {
        log("cannot listen for the camera: no Bluetooth scanner")
        close()
        return@callbackFlow
    }
    var newest = 0L

    /** Both searches report on the main thread. What was collected may be older than what the other one has told already. */
    fun heard(results: List<ScanResult>) {
        val now = SystemClock.elapsedRealtimeNanos()
        val said = results.sortedBy { it.timestampNanos }.mapNotNull { result ->
            val at = minOf(result.timestampNanos, now)
            val data = companyIds.firstNotNullOfOrNull { result.scanRecord?.getManufacturerSpecificData(it) }
            if (data == null || at < newest) null else (data to result.rssi).also { newest = at }
        }
        said.forEachIndexed { i, (data, signal) -> trySend(Advertisement(data, signal, current = i == said.lastIndex)) }
    }

    val filter = ScanFilter.Builder().setDeviceAddress(address).build()
    launch { scanner.keepSearching(filter, 0, log, ::heard) }
    if (adapter.isOffloadedScanBatchingSupported) {
        val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camlink:heard").apply { setReferenceCounted(false) }
        launch {
            whileScreenIsOff(COLLECT_LONGER_MS) {
                scanner.keepSearching(filter, COLLECT_MS, log) {
                    if (it.isNotEmpty()) awake.acquire(AWAKE_MS)
                    heard(it)
                }
            }
        }
    }
    awaitClose()
}

/** Searches until it is canceled. [collectMs] is how often Android hands over the results, 0 for at once. Ends if the phone cannot collect them after all. */
@SuppressLint("MissingPermission")
private suspend fun BluetoothLeScanner.keepSearching(filter: ScanFilter, collectMs: Long, log: (String) -> Unit, heard: (List<ScanResult>) -> Unit) {
    val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).setReportDelay(collectMs).build()
    while (true) {
        val failed = CompletableDeferred<Int>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = heard(listOf(result))

            override fun onBatchScanResults(results: List<ScanResult>) = heard(results)

            override fun onScanFailed(errorCode: Int) {
                log("listening for the camera failed: code $errorCode")
                failed.complete(errorCode)
            }
        }
        val error = try {
            runCatching { startScan(listOf(filter), settings, callback) }.onFailure {
                log("could not start listening: ${it.javaClass.simpleName}")
                failed.complete(0)
            }
            withTimeoutOrNull(RESTART_SCAN_MS) { failed.await() }
        } finally {
            runCatching { stopScan(callback) }
        }
        if (error == ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED && collectMs > 0) return
        if (error != null) delay(RETRY_SCAN_MS)
    }
}

/** Does [work] while the screen is off, and for [longerMs] after it has come on again. */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun Context.whileScreenIsOff(longerMs: Long, work: suspend () -> Unit) {
    screenIsOff().transformLatest { off ->
        if (!off) delay(longerMs)
        emit(off)
    }.distinctUntilChanged().collectLatest { if (it) work() }
}

/** Whether the screen is off, now and after every change. */
private fun Context.screenIsOff(): Flow<Boolean> = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            trySend(intent.action == Intent.ACTION_SCREEN_OFF)
        }
    }
    registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) })
    trySend(!getSystemService(PowerManager::class.java).isInteractive)
    awaitClose { unregisterReceiver(receiver) }
}
