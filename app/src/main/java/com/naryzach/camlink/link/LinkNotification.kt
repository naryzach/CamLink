package com.naryzach.camlink.link

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.naryzach.camlink.MainActivity
import com.naryzach.camlink.R
import com.naryzach.camlink.data.CameraPrefs

/** The notification Android requires while the link runs. Quiet: no sound, no popup. Has Pause/Resume and Turn off. */
class LinkNotification(private val context: Context) {
    init {
        val channel = NotificationChannel(CHANNEL_ID, "Camera link", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shows that the phone is connected to your camera, and when it is sharing its location"
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun serviceAction(requestCode: Int, action: String): PendingIntent = PendingIntent.getService(
        context, requestCode, Intent(context, LinkService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun build(status: LinkStatus): Notification {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val settings = CameraPrefs.current
        val camera = settings.camera?.name
        val asleep = !settings.paused && status.phase.resting
        // while the camera sleeps or is off the button connects anyway, which is what the Resume action does
        val paused = settings.paused || asleep
        val text = when {
            status.backup.isNotEmpty() -> status.backup
            settings.paused -> "Paused" + (camera?.let { " · $it" } ?: "")
            asleep -> status.phase.title + (camera?.let { " · $it" } ?: "")
            status.phase == Phase.Sending -> "Sending GPS to ${camera ?: "the camera"}"
            else -> status.phase.title + (camera?.let { " · $it" } ?: "")
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pin)
            .setContentTitle("CamLink")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            // camera asleep or off: "Wake" connects now (the same action as Resume); paused: "Resume"; otherwise "Pause"
            .addAction(
                0,
                when {
                    asleep -> "Wake"
                    paused -> "Resume"
                    else -> "Pause"
                },
                serviceAction(2, if (paused) LinkService.ACTION_RESUME else LinkService.ACTION_PAUSE),
            )
            .addAction(0, "Turn off", serviceAction(1, LinkService.ACTION_STOP))
            .apply { if (status.backup.isNotEmpty()) addAction(0, "Stop backup", serviceAction(3, LinkService.ACTION_STOP_BACKUP)) }
            .build()
    }

    fun update(status: LinkStatus) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationManagerCompat.from(context).notify(ID, build(status))
    }

    companion object {
        const val ID = 41
        private const val CHANNEL_ID = "link"
    }
}
