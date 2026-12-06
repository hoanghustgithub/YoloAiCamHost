package com.tontonyuta.yoloaicam

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight background poller that checks Host /status every 15 seconds
 * and delivers direct Android notifications to the Viewer user even when minimized.
 */
class ViewerAlertService : Service() {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private lateinit var roleManager: AppRoleManager
    private lateinit var directoryClient: CloudDirectoryClient
    private val apiClient = HostApiClient()

    override fun onCreate() {
        super.onCreate()
        roleManager = AppRoleManager(this)
        directoryClient = CloudDirectoryClient(this)
        ViewerNotificationHelper.ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ViewerNotificationHelper.isAlertsEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ViewerActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ViewerNotificationHelper.SERVICE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("YOLO AI Cam")
            .setContentText("Đang trực nhận cảnh báo từ camera")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, 2002, notif, fgsType)

        if (running.compareAndSet(false, true)) {
            worker = Thread({
                var cachedUrl: String? = null
                while (running.get() && ViewerNotificationHelper.isAlertsEnabled(this)) {
                    try {
                        val cfg = roleManager.getHostConnection()
                        var st = cachedUrl?.let { apiClient.fetchStatus(it, cfg.pin) }
                        if (st == null) {
                            val resolved = apiClient.resolveBestEndpoint(cfg, directoryClient, roleManager)
                            cachedUrl = resolved?.first
                            if (cachedUrl != null) {
                                st = apiClient.fetchStatus(cachedUrl, cfg.pin)
                            }
                        }
                        if (st != null) {
                            ViewerNotificationHelper.notifyIfNewAlert(this, st)
                        }
                    } catch (_: Throwable) {
                        cachedUrl = null
                    }
                    try {
                        Thread.sleep(15_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "ViewerAlertPoller").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        worker?.interrupt()
        worker = null
        directoryClient.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
