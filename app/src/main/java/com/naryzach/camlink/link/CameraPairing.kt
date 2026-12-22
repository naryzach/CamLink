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
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.canon.CanonProtocol
import com.naryzach.camlink.canon.PhoneIdentity
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.data.SavedCamera
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.gopro.GoProProtocol
import java.security.SecureRandom

/**
 * Finding and remembering the camera. Android's companion-device picker does the scanning (so no location permission is needed to
 * pair) and, once the user picks the camera, the system treats this app as the camera's companion: it may run in the background
 * and is woken when the camera appears.
 */
object CameraPairing {
    /** Opens the system picker for [brand] cameras that are in Bluetooth pairing mode. [onPending] must launch the given IntentSender. */
    fun start(context: Context, brand: CameraBrand, onPending: (IntentSender) -> Unit, onError: (String) -> Unit) {
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        // a Canon advertises this only in pairing mode; a GoPro always does, so its list can show a GoPro that will then refuse to pair
        val service = when (brand) {
            CameraBrand.Canon -> CanonProtocol.PAIRING_SERVICE
            CameraBrand.GoPro -> GoProProtocol.CONTROL_SERVICE
        }
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(service)).build())
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        try {
            manager.associate(request, ContextCompat.getMainExecutor(context), object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = onPending(intentSender)

                override fun onAssociationCreated(associationInfo: AssociationInfo) = saveAndStart(context, brand, associationInfo)

                override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "No camera found")
            })
        } catch (e: Exception) {
            // Android throws (and would kill the app) if the request is refused; say why instead
            LinkBus.log("camera picker refused: ${e.message}")
            onError("Android would not open the camera picker: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun saveAndStart(context: Context, brand: CameraBrand, info: AssociationInfo) {
        val address = info.deviceMacAddress?.toString()?.uppercase()
        if (address == null) {
            LinkBus.log("the picked device has no Bluetooth address")
            return
        }
        // the camera in use until now stays paired; let go of its Wi-Fi before moving on
        CameraWifiHub.disconnectAll()
        // pairing the same camera again: drop the old association, or Android keeps both
        val before = CameraPrefs.current.allCameras.firstOrNull { it.address == address }
        if (before != null && before.associationId != info.id) disassociate(context, before)
        val id = ByteArray(PhoneIdentity.ID_BYTES).also { SecureRandom().nextBytes(it) }
        val name = info.displayName?.toString().orEmpty().ifBlank { brand.defaultName }
        CameraPrefs.update { it.withCamera(SavedCamera(address, name, info.id, Hex.encode(id), paired = false, brand = brand)).copy(keepOn = true) }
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

    /** Switches to another paired camera. [LinkService] sees the change, drops the old link and looks for the new camera. */
    fun use(context: Context, camera: SavedCamera) {
        if (CameraPrefs.current.camera?.address == camera.address) return
        CameraWifiHub.disconnectAll()
        LinkBus.log("switching to ${camera.name}")
        CameraPrefs.update { it.withCamera(camera).copy(keepOn = true) }
        LinkService.start(context)
    }

    private fun disassociate(context: Context, camera: SavedCamera) {
        runCatching { context.getSystemService(CompanionDeviceManager::class.java).disassociate(camera.associationId) }
    }

    /**
     * Removes [camera] from the app and from Android's lists. If it was the one in use, the next paired camera takes over; with none left the
     * service stops. The camera keeps its own list: remove the phone there too.
     */
    @SuppressLint("MissingPermission")
    fun forget(context: Context, camera: SavedCamera) {
        val wasInUse = CameraPrefs.current.camera?.address == camera.address
        if (wasInUse) CameraWifiHub.disconnectAll()
        CameraPrefs.update { s -> s.withoutCamera(camera.address).let { if (it.camera == null) it.copy(keepOn = false) else it } }
        val none = CameraPrefs.current.camera == null
        if (none) LinkService.stop(context)
        disassociate(context, camera)
        runCatching {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            adapter?.getRemoteDevice(camera.address)?.let { BondHelper.removeBond(it) }
        }
        if (none) LinkBus.setPhase(Phase.NoCamera)
        LinkBus.log("forgot ${camera.name}")
    }
}
