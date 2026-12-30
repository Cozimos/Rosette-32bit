package com.orbit.browser.downloads

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.orbit.browser.R
import com.orbit.browser.ui.DownloadsActivity

/** Notifications of the downloader: one progress notification, one per finished file. */
object DownloadNotifier {

    const val ID_PROGRESS = 7001
    private const val CHANNEL = "downloads"
    private var lastProgressAt = 0L

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.downloads_title), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun open(context: Context, openId: Long): PendingIntent {
        val intent = Intent(context, DownloadsActivity::class.java)
            .putExtra(DownloadsActivity.EXTRA_OPEN, openId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, openId.toInt(), intent, flags)
    }

    fun build(context: Context): Notification {
        ensureChannel(context)
        val active = DownloadCenter.snapshot().filter { it.isActive }
        val known = active.filter { it.total > 0 }
        val total = known.sumOf { it.total }
        val done = known.sumOf { it.done }
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.download_running) + " (" + active.size + ")")
            .setContentText(active.firstOrNull()?.fileName.orEmpty())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(context, 0L))
        if (total > 0) b.setProgress(100, (done * 100 / total).toInt(), false) else b.setProgress(0, 0, true)
        return b.build()
    }

    /** Refreshes the progress notification (at most twice a second). */
    fun progress(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastProgressAt < 500 || DownloadCenter.activeCount() == 0) return
        lastProgressAt = now
        try {
            context.getSystemService(NotificationManager::class.java).notify(ID_PROGRESS, build(context))
        } catch (_: Exception) {
        }
    }

    fun finished(context: Context, item: DownloadItem) {
        ensureChannel(context)
        val ok = item.state == DownloadItem.State.DONE
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(item.fileName)
            .setContentText(context.getString(if (ok) R.string.download_done else R.string.download_failed))
            .setAutoCancel(true)
            .setContentIntent(open(context, item.id))
        try {
            context.getSystemService(NotificationManager::class.java).notify(10_000 + item.id.toInt(), b.build())
        } catch (_: Exception) {
        }
    }
}
