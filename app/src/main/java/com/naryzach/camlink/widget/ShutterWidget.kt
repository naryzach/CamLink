package com.naryzach.camlink.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.naryzach.camlink.R
import com.naryzach.camlink.link.LinkService

/** A one-tap shutter button for the home screen. It talks to the always-on service, so no app screen opens. */
class ShutterWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val shoot = PendingIntent.getForegroundService(
            context, REQUEST_SHOOT, Intent(context, LinkService::class.java).setAction(LinkService.ACTION_SHOOT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        for (id in ids) {
            val views = RemoteViews(context.packageName, R.layout.widget_shutter)
            views.setOnClickPendingIntent(R.id.widget_root, shoot)
            manager.updateAppWidget(id, views)
        }
    }

    private companion object {
        const val REQUEST_SHOOT = 10
    }
}
