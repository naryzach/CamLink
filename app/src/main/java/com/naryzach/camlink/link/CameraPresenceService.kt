package com.naryzach.camlink.link

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import com.naryzach.camlink.data.CameraPrefs

/**
 * Android calls this when the paired camera comes into range or is switched on, even if the app was killed. It is the safety net
 * for phones that stop background apps: the always-on service is restarted from here.
 */
class CameraPresenceService : CompanionDeviceService() {
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        val settings = CameraPrefs.current
        // another paired camera, not the one in use: switching is the user's decision
        if (settings.camera != null && associationInfo.id != settings.camera.associationId) return
        LinkBus.log("the system says the camera is nearby")
        LinkBus.cameraNearby()
        if (settings.keepOn && settings.camera != null) LinkService.start(this)
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        // Android missing a few advertisements looks the same as the camera going: nothing is decided from this
        LinkBus.log("the system says the camera went away")
    }
}
