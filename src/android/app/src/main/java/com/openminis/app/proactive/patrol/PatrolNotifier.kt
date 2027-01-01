package com.openminis.app.proactive.patrol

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

/** 「主动巡检」值得汇报时的本地通知；点击深链到「主动汇报」会话。 */
object PatrolNotifier {

    private const val TAG = "ProactivePatrol"
    const val CHANNEL_ID = "minis_patrol_reports"
    private const val NOTIFY_TAG = "proactive-patrol"
    private const val NOTIFY_ID = 0x5041_5452

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "主动巡检汇报",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "主动巡检判断有值得说的事时提醒"
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun notifyReport(context: Context, conclusion: String, body: String, sessionId: String): Boolean {
        val app = context.applicationContext
        ensureChannel(app)
        val nm = NotificationManagerCompat.from(app)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !nm.areNotificationsEnabled()) {
            AppLogger.info(TAG, "notify skipped: notifications disabled")
            return false
        }
        val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse("minis://session/$sessionId")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            app,
            NOTIFY_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("主动巡检 · ${conclusion.ifBlank { "有值得汇报的事" }.take(40)}")
            .setContentText(conclusion)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        return try {
            nm.notify(NOTIFY_TAG, NOTIFY_ID, notification)
            true
        } catch (se: SecurityException) {
            AppLogger.info(TAG, "notify denied (POST_NOTIFICATIONS not granted)")
            false
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "notify failed: ${t.message}")
            false
        }
    }
}
