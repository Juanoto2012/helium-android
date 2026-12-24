package com.example.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.DownloadEntry
import com.example.downloads.HeliumDownloadManager
import com.example.ui.HeliumPageActivity

object HeliumNotificationHelper {
    const val CHANNEL_DOWNLOADS = "helium_downloads"
    const val CHANNEL_UPDATES = "helium_updates"
    const val CHANNEL_SITE = "helium_site_notifications"
    const val CHANNEL_MEDIA = "helium_media_playback"

    const val ACTION_CANCEL_DOWNLOAD = "com.example.action.CANCEL_DOWNLOAD"
    const val ACTION_MEDIA_TOGGLE = "com.example.action.MEDIA_TOGGLE"
    const val ACTION_MEDIA_PREV = "com.example.action.MEDIA_PREV"
    const val ACTION_MEDIA_NEXT = "com.example.action.MEDIA_NEXT"
    const val ACTION_MEDIA_STOP = "com.example.action.MEDIA_STOP"
    const val EXTRA_DOWNLOAD_ID = "extra_download_id"

    private const val NOTIFICATION_ID_UPDATE = 9001
    const val NOTIFICATION_ID_MEDIA = 9002
    private const val DOWNLOAD_NOTIF_OFFSET = 10_000
    private const val SITE_NOTIF_OFFSET = 20_000

    @Volatile
    var mediaActionListener: ((String) -> Unit)? = null

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DOWNLOADS, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Download progress and completion alerts"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_UPDATES, "Updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Daily Helium release update notifications"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SITE, "Website Notifications", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifications sent by websites you allow"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_MEDIA, "Media Playback", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Controls for playing audio and video"
                setShowBadge(false)
            }
        )
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }

    private fun pendingFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun openDownloadsPendingIntent(context: Context, reqCode: Int): PendingIntent {
        val intent = Intent(context, HeliumPageActivity::class.java).apply {
            putExtra(HeliumPageActivity.EXTRA_PAGE_TYPE, HeliumPageActivity.PAGE_DOWNLOADS)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(context, reqCode, intent, pendingFlags())
    }

    fun showDownloadProgress(
        context: Context,
        entryId: Long,
        fileName: String,
        bytesDownloaded: Long,
        totalBytes: Long
    ) {
        if (!hasNotificationPermission(context)) return
        val notifId = DOWNLOAD_NOTIF_OFFSET + entryId.toInt()
        val cancelIntent = Intent(context, HeliumNotificationReceiver::class.java).apply {
            action = ACTION_CANCEL_DOWNLOAD
            putExtra(EXTRA_DOWNLOAD_ID, entryId)
        }
        val cancelPending = PendingIntent.getBroadcast(context, notifId, cancelIntent, pendingFlags())

        val percent = if (totalBytes > 0L) ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
        val contentText = if (totalBytes > 0L) {
            "$percent% • ${HeliumDownloadManager.formatBytes(bytesDownloaded)} / ${HeliumDownloadManager.formatBytes(totalBytes)}"
        } else {
            "Downloading… ${HeliumDownloadManager.formatBytes(bytesDownloaded)}"
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(fileName)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, totalBytes <= 0L)
            .setContentIntent(openDownloadsPendingIntent(context, notifId))
            .addAction(R.drawable.ic_close, "Cancel", cancelPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    fun showDownloadFinished(
        context: Context,
        entry: DownloadEntry,
        openIntent: Intent?
    ) {
        if (!hasNotificationPermission(context)) return
        val notifId = DOWNLOAD_NOTIF_OFFSET + entry.id.toInt()
        val contentIntent = if (openIntent != null && entry.status == DownloadEntry.STATUS_COMPLETED) {
            PendingIntent.getActivity(context, notifId, openIntent, pendingFlags())
        } else {
            openDownloadsPendingIntent(context, notifId)
        }

        val (title, text) = when (entry.status) {
            DownloadEntry.STATUS_COMPLETED -> {
                val size = if (entry.totalBytes > 0L) HeliumDownloadManager.formatBytes(entry.totalBytes)
                else if (entry.bytesDownloaded > 0L) HeliumDownloadManager.formatBytes(entry.bytesDownloaded)
                else ""
                val isApk = entry.fileName.endsWith(".apk", ignoreCase = true) ||
                    entry.mimeType.equals(HeliumDownloadManager.APK_MIME_TYPE, ignoreCase = true)
                val doneTitle = if (isApk) "APK ready to install" else "Download complete"
                doneTitle to listOf(entry.fileName, size).filter { it.isNotBlank() }.joinToString(" • ")
            }
            DownloadEntry.STATUS_CANCELLED -> "Download cancelled" to entry.fileName
            else -> "Download failed" to entry.fileName
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(if (entry.status == DownloadEntry.STATUS_COMPLETED) R.drawable.ic_download else R.drawable.ic_info)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    fun cancelDownloadNotification(context: Context, entryId: Long) {
        val notifId = DOWNLOAD_NOTIF_OFFSET + entryId.toInt()
        runCatching { NotificationManagerCompat.from(context).cancel(notifId) }
    }

    fun showUpdateAvailable(
        context: Context,
        latestTag: String,
        currentVersion: String,
        releaseUrl: String
    ) {
        if (!hasNotificationPermission(context)) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(releaseUrl)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(context, NOTIFICATION_ID_UPDATE, openIntent, pendingFlags())

        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_notifications)
            .setContentTitle("Helium $latestTag available")
            .setContentText("New update ready (current v$currentVersion). Tap to view release.")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_UPDATE, notification) }
    }

    fun showSiteNotification(
        context: Context,
        originHost: String,
        title: String,
        body: String,
        targetUrl: String
    ) {
        if (!hasNotificationPermission(context)) return
        val notifId = SITE_NOTIF_OFFSET + (originHost + title).hashCode().and(0x7FFF)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            if (targetUrl.startsWith("http://") || targetUrl.startsWith("https://")) {
                action = Intent.ACTION_VIEW
                data = Uri.parse(targetUrl)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(context, notifId, openIntent, pendingFlags())

        val notification = NotificationCompat.Builder(context, CHANNEL_SITE)
            .setSmallIcon(R.drawable.ic_notifications)
            .setContentTitle(title.ifBlank { originHost })
            .setContentText(body.ifBlank { originHost })
            .setSubText(originHost)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body.ifBlank { originHost }))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    fun showMediaNotification(
        context: Context,
        title: String,
        subtitle: String,
        isPlaying: Boolean
    ) {
        if (!hasNotificationPermission(context)) return
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val contentPi = PendingIntent.getActivity(context, NOTIFICATION_ID_MEDIA, openIntent, pendingFlags())

        val toggleIntent = Intent(context, HeliumNotificationReceiver::class.java).apply {
            action = ACTION_MEDIA_TOGGLE
        }
        val togglePi = PendingIntent.getBroadcast(context, NOTIFICATION_ID_MEDIA + 1, toggleIntent, pendingFlags())

        val stopIntent = Intent(context, HeliumNotificationReceiver::class.java).apply {
            action = ACTION_MEDIA_STOP
        }
        val stopPi = PendingIntent.getBroadcast(context, NOTIFICATION_ID_MEDIA + 2, stopIntent, pendingFlags())

        val notification = NotificationCompat.Builder(context, CHANNEL_MEDIA)
            .setSmallIcon(if (isPlaying) R.drawable.ic_play else R.drawable.ic_pause)
            .setContentTitle(title.ifBlank { "Helium Media" })
            .setContentText(subtitle.ifBlank { if (isPlaying) "Playing" else "Paused" })
            .setContentIntent(contentPi)
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                if (isPlaying) "Pause" else "Play",
                togglePi
            )
            .addAction(R.drawable.ic_close, "Close", stopPi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID_MEDIA, notification) }
    }

    fun cancelMediaNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_MEDIA) }
    }
}
