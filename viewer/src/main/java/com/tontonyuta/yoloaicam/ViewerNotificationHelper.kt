package com.tontonyuta.yoloaicam

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Fires native Android push-style notifications directly from the Viewer app
 * whenever the Host detects a new person alert (no Telegram required).
 */
object ViewerNotificationHelper {
    const val ALERT_CHANNEL_ID = "yolo_viewer_alerts"
    const val SERVICE_CHANNEL_ID = "yolo_viewer_bg"
    private const val PREFS = "viewer_alert_prefs"

    fun isAlertsEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("alerts_enabled", true)
    }

    fun setAlertsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("alerts_enabled", enabled).apply()
    }

    fun ensureChannels(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            val alertCh = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Cảnh báo phát hiện người",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Thông báo trực tiếp khi Camera AI phát hiện có người"
                enableVibration(true)
            }
            mgr.createNotificationChannel(alertCh)
        }
        if (mgr.getNotificationChannel(SERVICE_CHANNEL_ID) == null) {
            val bgCh = NotificationChannel(
                SERVICE_CHANNEL_ID,
                "Giám sát cảnh báo nền",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
            }
            mgr.createNotificationChannel(bgCh)
        }
    }

    fun notifyIfNewAlert(context: Context, status: HostStatus) {
        if (!isAlertsEnabled(context)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prevCount = prefs.getInt("last_alert_count", -1)
        val prevTime = prefs.getString("last_alert_time", "") ?: ""

        prefs.edit()
            .putInt("last_alert_count", status.alertCount)
            .putString("last_alert_time", status.lastAlert)
            .apply()

        if (prevCount < 0) return
        val isNew = status.alertCount > prevCount ||
            (status.lastAlert.isNotBlank() && status.lastAlert != "Chưa có" && status.lastAlert != prevTime)
        if (!isNew) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        ensureChannels(context)
        val openIntent = PendingIntent.getActivity(
            context,
            100,
            Intent(context, ViewerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("🚨 Phát hiện người (${status.objects.coerceAtLeast(1)})")
            .setContentText("Camera ghi nhận lúc ${status.lastAlert} • Bấm để xem trực tiếp")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()

        context.getSystemService(NotificationManager::class.java)
            ?.notify((System.currentTimeMillis() and 0x7FFF).toInt(), notif)
    }
}
