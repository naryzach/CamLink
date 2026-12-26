package com.naryzach.camlink

import android.app.Application
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.VpnPause
import com.naryzach.camlink.sync.BackupController
import com.naryzach.camlink.sync.BackupSender
import com.naryzach.camlink.sync.SyncPrefs
import java.io.File

class CamLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CameraPrefs.init(this)
        com.naryzach.camlink.data.PhotoStore.init(this)
        com.naryzach.camlink.edit.EditStore.init(this)
        com.naryzach.camlink.map.PhotoPlaces.init(this)
        com.naryzach.camlink.eos.PhotosController.init(this)
        SyncPrefs.init(this)
        val file = File(filesDir, "camlink.log")
        LinkBus.fileSink = { line ->
            runCatching {
                if (file.length() > MAX_LOG_BYTES) file.renameTo(File(filesDir, "camlink.log.1"))
                file.appendText(line + "\n")
            }
        }
        VpnPause.end(this) // in case the app was killed while the phone was in the camera's network: it no longer is
        BackupController.init(this)
        BackupSender.init(this)
    }

    private companion object {
        const val MAX_LOG_BYTES = 300_000L
    }
}
