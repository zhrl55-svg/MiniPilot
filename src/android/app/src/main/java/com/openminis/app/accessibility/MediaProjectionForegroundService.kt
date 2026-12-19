package com.openminis.app.accessibility

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong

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
        val token = intent?.getLongExtra(EXTRA_TOKEN, -1L) ?: -1L
        var ok = false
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
            ok = true
        } catch (t: Throwable) {
            stopSelf()
        }
        if (token >= 0L) settle(token, ok)
        // 无 token 时不重建：进程重启后不能再次进入 mediaProjection 前台。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val token = activeToken.get()
        if (token >= 0L && activeToken.compareAndSet(token, -1L)) {
            settle(token, false)
        }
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
        private const val EXTRA_TOKEN = "settled_token"
        private val activeToken = AtomicLong(-1L)
        private val callbacks = java.util.concurrent.ConcurrentHashMap<Long, (Boolean) -> Unit>()
        private val settledTokens = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        private val nextToken = AtomicLong(0L)
        private val main = Handler(Looper.getMainLooper())

        /**
         * 非阻塞启动：由服务 onStartCommand 完成 startForeground 后回调 onSettled。
         * token 单调递增，只有当前轮次的结果能 resolve；旧 onDestroy/旧回调被忽略。
         */
        fun start(context: Context, onSettled: (Boolean) -> Unit) {
            val app = context.applicationContext
            val token = nextToken.incrementAndGet()
            activeToken.set(token)
            callbacks[token] = onSettled
            settledTokens.remove(token)
            val intent = Intent(app, MediaProjectionForegroundService::class.java)
                .putExtra(EXTRA_TOKEN, token)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            } catch (t: Throwable) {
                settle(token, false)
            }
        }

        private fun settle(token: Long, ok: Boolean) {
            if (activeToken.get() != token || !settledTokens.add(token)) return
            val cb = callbacks.remove(token) ?: return
            main.post { cb(ok) }
        }

        fun stop(context: Context) {
            val token = activeToken.getAndSet(-1L)
            if (token >= 0L) {
                callbacks.remove(token)
                settledTokens.add(token)
            }
            context.applicationContext.stopService(
                Intent(context.applicationContext, MediaProjectionForegroundService::class.java),
            )
        }
    }
}
