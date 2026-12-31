package com.openminis.app.proactive.watch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.openminis.app.R
import com.openminis.app.logging.AppLogger

/**
 * 「关注清单」有变化时的本地通知。点击深链到「主动汇报」会话。
 * 自己的 NotificationChannel，和定时任务完成通知互不影响。
 */
object ProactiveWatchNotifier {

    private const val TAG = "ProactiveWatch"
    const val CHANNEL_ID = "minis_watch_updates"
    private const val NOTIFY_TAG = "proactive-watch"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "关注清单更新",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "关注清单里的条目检测到变化时提醒"
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
    }

    /** @return 是否真的投出了通知（权限被关/异常时为 false，调用方只记录不重试）。 */
    fun notifyChange(
        context: Context,
        item: WatchItem,
        previousState: String,
        currentState: String,
        sessionId: String,
    ): Boolean {
        val app = context.applicationContext
        ensureChannel(app)
        val nm = NotificationManagerCompat.from(app)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !nm.areNotificationsEnabled()) {
            AppLogger.info(TAG, "notify skipped: notifications disabled id=${item.id}")
            return false
        }
        val body = "状态变化：$previousState → $currentState"
        val big = buildString {
            if (item.watch.isNotBlank()) append(item.watch).append('\n')
            append(body)
        }
        val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse("minis://session/$sessionId")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            app,
            ("watch:" + item.id).hashCode(),
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("关注更新 · ${item.title.ifBlank { item.id }}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(big))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        return try {
            nm.notify(NOTIFY_TAG, item.id.hashCode(), notification)
            true
        } catch (se: SecurityException) {
            AppLogger.info(TAG, "notify denied (POST_NOTIFICATIONS not granted) id=${item.id}")
            false
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "notify failed id=${item.id}: ${t.message}")
            false
        }
    }
}
