package com.keypet.pip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/** A user-initiated transfer stays foreground even before the first Bluetooth pairing. */
internal class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "pip_download"
        private const val ID = 12
        private const val CANCEL = "com.keypet.pip.CANCEL_DOWNLOAD"
        private var active: DownloadService? = null
        private var current: Transfer? = null

        class Transfer(val title: String, val cancel: () -> Unit) {
            val id = System.currentTimeMillis()
            var percent = 0

            fun start(context: Context) {
                context.startForegroundService(Intent(context, DownloadService::class.java))
                current = this
            }

            fun update(value: Int) {
                if (current !== this) return
                percent = value
                active?.refresh(this)
            }

            fun finish(status: String? = null) {
                if (current !== this) return
                current = null
                active?.apply {
                    if (status != null && !PipService.panelVisible) {
                        refresh(this@Transfer, status)
                        stopForeground(STOP_FOREGROUND_DETACH)
                    } else stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        active = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Загрузка обновлений", NotificationManager.IMPORTANCE_LOW)
        )
        val item = current
        startForeground(ID, notification(item, null))
        if (item == null) stopSelf(startId)
        else if (intent?.action == CANCEL && intent.getLongExtra("id", -1) == item.id) item.cancel()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        current?.cancel?.invoke()
        stopSelf()
    }

    private fun refresh(item: Transfer, status: String? = null) {
        getSystemService(NotificationManager::class.java).notify(ID, notification(item, status))
    }

    private fun notification(item: Transfer?, status: String?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_pip_notification)
            .setContentTitle(item?.title ?: "Pip").setContentIntent(open).setOnlyAlertOnce(true)
        if (item != null && status == null) {
            val cancel = PendingIntent.getService(this, item.id.toInt(),
                Intent(this, DownloadService::class.java).setAction(CANCEL).putExtra("id", item.id),
                PendingIntent.FLAG_IMMUTABLE)
            // Keep cancellation accessible even for downloads shorter than the system's notification delay.
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentText("Скачивание · ${item.percent}%").setProgress(100, item.percent, false)
                .setOngoing(true).addAction(Notification.Action.Builder(null, "Отменить", cancel).build())
        } else builder.setContentText(status).setAutoCancel(true)
        return builder.build()
    }
}
