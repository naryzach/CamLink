package com.naryzach.camlink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.ui.CamLinkTheme
import com.naryzach.camlink.ui.CamLinkRoot

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { CamLinkTheme { CamLinkRoot() } }
    }

    override fun onStart() {
        super.onStart()
        // opening the app is a good moment to make sure the link is up if the user wants it on
        val settings = CameraPrefs.current
        if (settings.keepOn && settings.camera != null) LinkService.start(this)
    }

    override fun onDestroy() {
        // backing out of the app leaves the Photos tab too
        if (isFinishing) PhotosController.leave()
        super.onDestroy()
    }
}
