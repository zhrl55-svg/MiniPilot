package com.openminis.app.accessibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * JR-10: Android 14+ 使用 mediaProjection 前台服务承载用户授权的采集会话。
 * 只由 [MediaProjectionAuthorization] 显式开启，stop() 时同步停止。
 */
class MediaProjectionForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification())
            }
            foregroundReady = true
            startedSignal.countDown()
        } catch (t: Throwable) {
            foregroundReady = false
            startedSignal.countDown()
            stopSelf()
        }
        // 无 token 时不重建：进程重启后不能再次进入 mediaProjection 前台。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        foregroundReady = false
        startedSignal.countDown()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Fallback screenshot", NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Fallback screenshot")
            .setContentText("MediaProjection capture is active")
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "media_projection_fallback"
        private const val NOTIFICATION_ID = 9104
        private var startedSignal = java.util.concurrent.CountDownLatch(1)
        @Volatile private var foregroundReady = false

        /** 同步启动并确认已进入前台；失败返回 false，绝不调用 getMediaProjection。 */
        fun start(context: Context): Boolean {
            val app = context.applicationContext
            startedSignal = java.util.concurrent.CountDownLatch(1)
            foregroundReady = false
            val intent = Intent(app, MediaProjectionForegroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
                if (!startedSignal.await(5, java.util.concurrent.TimeUnit.SECONDS)) return false
                return foregroundReady
            } catch (t: Throwable) {
                return false
            }
        }

        fun confirmRunning(): Boolean = foregroundReady

        fun stop(context: Context) {
            foregroundReady = false
            context.applicationContext.stopService(
                Intent(context.applicationContext, MediaProjectionForegroundService::class.java),
            )
        }
    }
}
