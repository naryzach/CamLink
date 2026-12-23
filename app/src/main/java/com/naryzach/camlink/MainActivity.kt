package com.naryzach.camlink

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.link.LinkService
import com.naryzach.camlink.ui.CamLinkTheme
import com.naryzach.camlink.ui.CamLinkRoot

class MainActivity : ComponentActivity() {
    /** A notification of the backup was tapped, and the Sync page has not been opened yet. */
    private var openSync by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openSync = intent.getBooleanExtra(OPEN_SYNC, false)
        setContent { CamLinkTheme { CamLinkRoot(openSync, onSyncOpened = { openSync = false }) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(OPEN_SYNC, false)) openSync = true
    }

    override fun onStart() {
        super.onStart()
        onScreen = true
        // opening the app is a good moment to make sure the link is up if the user wants it on
        val settings = CameraPrefs.current
        if (settings.keepOn && settings.camera != null) LinkService.start(this)
    }

    override fun onStop() {
        onScreen = false
        super.onStop()
    }

    override fun onDestroy() {
        // backing out of the app leaves the Photos tab too
        if (isFinishing) PhotosController.leave()
        super.onDestroy()
    }

    companion object {
        /** Put in the intent to open the Sync page. */
        const val OPEN_SYNC = "open_sync"

        /** The user is looking at CamLink. */
        @Volatile
        var onScreen = false
            private set
    }
}
