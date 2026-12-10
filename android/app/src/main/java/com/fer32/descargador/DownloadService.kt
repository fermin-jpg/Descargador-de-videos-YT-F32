package com.fer32.descargador

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Mantiene la app viva mientras hay descargas (aunque bloquees el móvil o cambies de app)
 * y muestra el progreso en una notificación.
 */
class DownloadService : Service() {

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val DONE_CHANNEL_ID = "downloads_done"
        private const val NOTIF_ID = 32
        private const val DONE_NOTIF_ID = 33

        /** Se llama cada vez que empieza o termina una descarga. */
        fun refresh(context: Context) {
            val app = context.applicationContext
            if (Downloader.activeCount.get() > 0) {
                try {
                    ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
                } catch (_: Exception) {
                    // Si Android no deja arrancarlo (app en segundo plano), la descarga sigue igualmente.
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false
    private val startedAt = System.currentTimeMillis()

    private val ticker = object : Runnable {
        override fun run() {
            val active = Downloader.activeCount.get()
            if (active <= 0) {
                finish()
                return
            }
            notificationManager().notify(NOTIF_ID, buildProgressNotification(active))
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        if (!started) {
            started = true
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildProgressNotification(Downloader.activeCount.get().coerceAtLeast(1)),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            )
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "F32:downloads").apply { acquire(6 * 60 * 60 * 1000L) }
            handler.post(ticker)
        }
        return START_NOT_STICKY
    }

    private fun finish() {
        handler.removeCallbacks(ticker)
        // Solo las de esta tanda, no las que ya se avisaron antes.
        fun count(status: String) = Downloader.jobs.values.count {
            synchronized(it) { it.optString("status") == status && it.optLong("finished") >= startedAt }
        }
        val failed = count("failed")
        val done = count("completed")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (failed + done > 0) notificationManager().notify(DONE_NOTIF_ID, NotificationCompat.Builder(this, DONE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Descargas terminadas")
            .setContentText(if (failed > 0) "$done completadas · $failed con error" else "$done guardadas en Descargas/${Downloader.FOLDER_NAME}")
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build())
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun buildProgressNotification(active: Int): Notification {
        // Toma la primera descarga en curso para mostrar su porcentaje.
        val current = Downloader.jobs.values.firstOrNull {
            synchronized(it) { it.optString("status") in setOf("downloading", "processing") }
        }
        val percent = current?.let { synchronized(it) { it.optDouble("percent", 0.0) } } ?: 0.0
        val detail = current?.let { synchronized(it) { "${it.optString("speed")} · ${it.optString("eta")}" } } ?: "Preparando..."
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (active == 1) "Descargando 1 archivo" else "Descargando $active archivos")
            .setContentText(detail)
            .setProgress(100, percent.toInt(), current == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .build()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun notificationManager() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Descargas en curso", NotificationManager.IMPORTANCE_LOW))
        notificationManager().createNotificationChannel(
            NotificationChannel(DONE_CHANNEL_ID, "Descargas terminadas", NotificationManager.IMPORTANCE_DEFAULT))
    }
}
