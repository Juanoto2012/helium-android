package com.example.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.HeliumApplication

class HeliumNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? HeliumApplication ?: return
        when (intent.action) {
            HeliumNotificationHelper.ACTION_CANCEL_DOWNLOAD -> {
                val id = intent.getLongExtra(HeliumNotificationHelper.EXTRA_DOWNLOAD_ID, -1L)
                if (id > 0L) {
                    app.downloadManager.cancel(id)
                }
            }
            HeliumNotificationHelper.ACTION_MEDIA_TOGGLE,
            HeliumNotificationHelper.ACTION_MEDIA_PREV,
            HeliumNotificationHelper.ACTION_MEDIA_NEXT -> {
                HeliumNotificationHelper.mediaActionListener?.invoke(intent.action.orEmpty())
            }
            HeliumNotificationHelper.ACTION_MEDIA_STOP -> {
                HeliumNotificationHelper.mediaActionListener?.invoke(HeliumNotificationHelper.ACTION_MEDIA_STOP)
                HeliumNotificationHelper.cancelMediaNotification(context)
            }
        }
    }
}
