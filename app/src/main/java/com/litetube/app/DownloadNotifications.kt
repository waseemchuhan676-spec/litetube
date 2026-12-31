package com.litetube.app

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * (v1.15.32) Download notification in the mobile notification bar:
 * title, percent, progress bar, downloaded/total + speed, with
 * Pause/Resume and Cancel actions that work without opening the
 * app. Complete and failed get their own final notification.
 *
 * POST_NOTIFICATIONS (Android 13+) is requested when the user
 * starts a download. If it is denied the download still runs —
 * only the notification is missing, never the download.
 */
object DownloadNotifications {

    private const val CHANNEL_ID = "litetube_downloads"
    private const val REQUEST_CODE = 4711
    const val ACTION_PAUSE = "com.litetube.app.DOWNLOAD_PAUSE"
    const val ACTION_RESUME = "com.litetube.app.DOWNLOAD_RESUME"
    const val ACTION_CANCEL = "com.litetube.app.DOWNLOAD_CANCEL"
    const val EXTRA_ITEM_ID = "item_id"

    /** One notification per queue item, stable across updates. */
    private fun notificationId(itemId: String): Int =
        20000 + (itemId.hashCode() and 0x3FFF)

    fun requestPermissionIfNeeded(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(
                activity, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_CODE
        )
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun manager(context: Context): NotificationManager {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notif_channel_downloads),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        return manager
    }

    private fun openFilesIntent(context: Context): PendingIntent {
        val intent = Intent(context, FilesActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun actionIntent(
        context: Context,
        action: String,
        itemId: String
    ): PendingIntent {
        val intent = Intent(context, DownloadActionReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_ITEM_ID, itemId)
        }
        return PendingIntent.getBroadcast(
            context,
            (action + itemId).hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.0f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }

    /** Live progress (downloading or paused) with actions. */
    fun showProgress(context: Context, item: QueueItem) {
        if (!canPost(context)) return
        val paused = item.status == QueueStatus.PAUSED
        val percent = if (item.totalBytes > 0) {
            (item.bytesDownloaded * 100 / item.totalBytes).toInt()
                .coerceIn(0, 100)
        } else {
            -1
        }
        val detail = when {
            paused && percent >= 0 -> context.getString(
                R.string.notif_paused_detail, percent,
                formatBytes(item.bytesDownloaded),
                formatBytes(item.totalBytes)
            )
            paused -> context.getString(
                R.string.notif_paused_unknown,
                formatBytes(item.bytesDownloaded)
            )
            percent >= 0 -> context.getString(
                R.string.queue_downloading_detail, percent,
                formatBytes(item.bytesDownloaded),
                formatBytes(item.totalBytes),
                formatBytes(item.speedBytesPerSec)
            )
            else -> context.getString(
                R.string.queue_downloading_unknown_total,
                formatBytes(item.bytesDownloaded),
                formatBytes(item.speedBytesPerSec)
            )
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_white)
            .setContentTitle(item.title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setOngoing(!paused)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openFilesIntent(context))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (percent >= 0) {
            builder.setProgress(100, percent, false)
        } else if (!paused) {
            builder.setProgress(0, 0, true)
        }
        if (paused) {
            builder.addAction(
                0, context.getString(R.string.queue_resume),
                actionIntent(context, ACTION_RESUME, item.id)
            )
        } else {
            builder.addAction(
                0, context.getString(R.string.queue_pause),
                actionIntent(context, ACTION_PAUSE, item.id)
            )
        }
        builder.addAction(
            0, context.getString(R.string.notif_cancel),
            actionIntent(context, ACTION_CANCEL, item.id)
        )
        manager(context).notify(notificationId(item.id), builder.build())
    }

    fun showComplete(context: Context, item: QueueItem) {
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_white)
            .setContentTitle(context.getString(R.string.notif_complete))
            .setContentText(item.title)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(item.title)
            )
            .setAutoCancel(true)
            .setContentIntent(openFilesIntent(context))
            .build()
        manager(context).notify(notificationId(item.id), notification)
    }

    fun showFailed(context: Context, item: QueueItem) {
        if (!canPost(context)) return
        val text = context.getString(
            R.string.queue_failed, item.error ?: "?"
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_white)
            .setContentTitle(item.title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openFilesIntent(context))
            .addAction(
                0, context.getString(R.string.queue_resume),
                actionIntent(context, ACTION_RESUME, item.id)
            )
            .addAction(
                0, context.getString(R.string.notif_cancel),
                actionIntent(context, ACTION_CANCEL, item.id)
            )
            .build()
        manager(context).notify(notificationId(item.id), notification)
    }

    fun cancel(context: Context, itemId: String) {
        manager(context).cancel(notificationId(itemId))
    }
}

/**
 * Pause / Resume / Cancel tapped on the download notification.
 * Same queue writes as the My Files card buttons.
 */
class DownloadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val itemId = intent.getStringExtra(
            DownloadNotifications.EXTRA_ITEM_ID
        ) ?: return
        val queue = DownloadQueue(context)
        when (intent.action) {
            DownloadNotifications.ACTION_PAUSE -> {
                queue.update(itemId) {
                    if (it.status == QueueStatus.DOWNLOADING ||
                        it.status == QueueStatus.QUEUED
                    ) {
                        it.copy(
                            status = QueueStatus.PAUSED,
                            speedBytesPerSec = 0
                        )
                    } else {
                        it
                    }
                }
                queue.load().firstOrNull { it.id == itemId }?.let {
                    DownloadNotifications.showProgress(context, it)
                }
            }
            DownloadNotifications.ACTION_RESUME -> {
                queue.update(itemId) {
                    it.copy(
                        status = QueueStatus.QUEUED,
                        error = null,
                        speedBytesPerSec = 0
                    )
                }
                DownloadWorker.enqueueDrainWork(
                    context, AppSettings(context).wifiOnlyDownloads
                )
                queue.load().firstOrNull { it.id == itemId }?.let {
                    DownloadNotifications.showProgress(
                        context,
                        it.copy(status = QueueStatus.DOWNLOADING)
                    )
                }
            }
            DownloadNotifications.ACTION_CANCEL -> {
                queue.remove(itemId)
                DownloadNotifications.cancel(context, itemId)
            }
        }
    }
}
