package com.naryzach.camlink.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.naryzach.camlink.ble.BondHelper
import com.naryzach.camlink.canon.CanonProtocol
import com.naryzach.camlink.canon.PhoneIdentity
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.data.SavedCamera
import java.security.SecureRandom

/**
 * Finding and remembering the camera. Android's companion-device picker does the scanning (so no location permission is needed to
 * pair) and, once the user picks the camera, the system treats this app as the camera's companion: it may run in the background
 * and is woken when the camera appears.
 */
object CameraPairing {
    /** Opens the system picker for cameras that are in Bluetooth pairing mode. [onPending] must launch the given IntentSender. */
    fun start(context: Context, onPending: (IntentSender) -> Unit, onError: (String) -> Unit) {
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(CanonProtocol.PAIRING_SERVICE)).build())
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        try {
            manager.associate(request, ContextCompat.getMainExecutor(context), object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = onPending(intentSender)

                override fun onAssociationCreated(associationInfo: AssociationInfo) = saveAndStart(context, associationInfo)

                override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "No camera found")
            })
        } catch (e: Exception) {
            // Android throws (and would kill the app) if the request is refused; say why instead
            LinkBus.log("camera picker refused: ${e.message}")
            onError("Android would not open the camera picker: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun saveAndStart(context: Context, info: AssociationInfo) {
        val address = info.deviceMacAddress?.toString()?.uppercase()
        if (address == null) {
            LinkBus.log("the picked device has no Bluetooth address")
            return
        }
        // a new pairing replaces any old one
        CameraPrefs.current.camera?.let { forget(context) }
        val id = ByteArray(PhoneIdentity.ID_BYTES).also { SecureRandom().nextBytes(it) }
        val name = info.displayName?.toString().orEmpty().ifBlank { "Canon camera" }
        CameraPrefs.update { it.copy(camera = SavedCamera(address, name, info.id, Hex.encode(id), paired = false), keepOn = true) }
        LinkBus.log("picked $name ($address)")
        observePresence(context, info)
        LinkService.start(context)
    }

    @SuppressLint("MissingPermission")
    private fun observePresence(context: Context, info: AssociationInfo) {
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= 36) {
                manager.startObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
            } else {
                @Suppress("DEPRECATION")
                manager.startObservingDevicePresence(info.deviceMacAddress.toString().uppercase())
            }
        }.onFailure { LinkBus.log("could not watch for the camera: ${it.javaClass.simpleName}") }
    }

    /** Stops the service and removes this camera from the app and from Android's lists. The camera keeps its own list: remove the phone there too. */
    @SuppressLint("MissingPermission")
    fun forget(context: Context) {
        val camera = CameraPrefs.current.camera ?: return
        CameraPrefs.update { it.copy(camera = null, keepOn = false) }
        LinkService.stop(context)
        runCatching { context.getSystemService(CompanionDeviceManager::class.java).disassociate(camera.associationId) }
        runCatching {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            adapter?.getRemoteDevice(camera.address)?.let { BondHelper.removeBond(it) }
        }
        LinkBus.setPhase(Phase.NoCamera)
        LinkBus.log("forgot ${camera.name}")
    }
}
