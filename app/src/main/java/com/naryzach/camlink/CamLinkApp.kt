package com.naryzach.camlink

import android.app.Application
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.link.LinkBus
import java.io.File

class CamLinkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CameraPrefs.init(this)
        com.naryzach.camlink.data.PhotoStore.init(this)
        com.naryzach.camlink.edit.EditStore.init(this)
        com.naryzach.camlink.sync.SyncPrefs.init(this)
        com.naryzach.camlink.sync.AutoBackupController.init(this)
        val file = File(filesDir, "camlink.log")
        LinkBus.fileSink = { line ->
            runCatching {
                if (file.length() > MAX_LOG_BYTES) file.renameTo(File(filesDir, "camlink.log.1"))
                file.appendText(line + "\n")
            }
        }
    }

    private companion object {
        const val MAX_LOG_BYTES = 300_000L
    }
}
