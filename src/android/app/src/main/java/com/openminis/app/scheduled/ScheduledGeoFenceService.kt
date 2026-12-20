package com.openminis.app.scheduled

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.openminis.app.logging.AppLogger

/**
 * [T-conditional-trigger] PLAN sec.4.3 -- resident local Service that hosts
 * AMap's `GeoFenceClient` for as long as any enabled CONDITIONAL task has a
 * [ConditionSpec.GeoFence] leaf. AMap's own Location SDK docs are explicit
 * that continuous BACKGROUND geofence monitoring requires the client to run
 * inside a long-lived local Service, not just the bare application process
 * -- that is exactly the role this class plays; [ScheduledConditionTriggers]
 * starts/stops it (see `syncGeoFenceService`) and this class feeds
 * transitions back to [ScheduledConditionTriggers.onGeoFenceTransition].
 *
 * ================================================================================
 * TODO(amap-key) -- REQUIRES MANUAL SETUP, DOES NOT BLOCK ANYTHING ELSE:
 *   This feature needs an AMap "Android platform Key", which only a human
 *   with access to the AMap open-platform console can obtain:
 *     1. Register (or reuse) this app's package name + release signing
 *        certificate SHA1 at https://lbs.amap.com/dev/key/app and generate
 *        an Android location key.
 *     2. The key is injected into the
 *        `<meta-data android:name="com.amap.api.v2.apikey">` entry in
 *        AndroidManifest.xml from the AMAP_API_KEY environment variable at
 *        build time. If GeoFenceClient logs an auth failure at runtime,
 *        verify that the env var was set for that build and that the key's
 *        registered package name + SHA1 match the installed build; only
 *        GeoFence-leaf tasks depend on this key.
 *     3. Confirm the `com.amap.api:location` version pinned in
 *        app/build.gradle.kts (see that file's own TODO) is current.
 * ================================================================================
 *
 * [amap-api-verified 2026-12-20] Every GeoFenceClient / GeoFence / DPoint
 * call below was checked against the real `com.amap.api:location:6.4.9`
 * artifact with javap (constructor, setActivateAction, createPendingIntent,
 * addGeoFence(DPoint, float, String), removeGeoFence, DPoint(double,double),
 * GEOFENCE_IN/OUT/STAYED and GeoFence.BUNDLE_KEY_* / STATUS_* constants) and
 * compiles cleanly. Note the broadcast payload key for the transition is
 * GeoFence.BUNDLE_KEY_FENCESTATUS == "event" (NOT "status"), and its value
 * uses GeoFence.STATUS_IN / STATUS_OUT / STATUS_STAYED / STATUS_LOCFAIL
 * (GEOFENCE_STAYED is a setActivateAction flag with value 4, which collides
 * numerically with STATUS_LOCFAIL -- do not mix the two constant families).
 */
class ScheduledGeoFenceService : Service() {

    private var geoFenceClient: com.amap.api.fence.GeoFenceClient? = null
    private var transitionReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundCompat()
        startClientIfNeeded()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // [T-conditional-trigger] Re-sync on every (re)start: ensureListening()
        // calls startForegroundService/startService again whenever a
        // GeoFence-leaf task is created/edited/enabled/disabled, which is how
        // this service learns about a change without its own IPC surface.
        syncFencesFromStore()
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { transitionReceiver?.let { unregisterReceiver(it) } }
        runCatching { geoFenceClient?.removeGeoFence() }
        geoFenceClient = null
        transitionReceiver = null
        super.onDestroy()
    }

    private fun startClientIfNeeded() {
        if (geoFenceClient != null) return
        val client = try {
            // Verified against location-6.4.9.jar: GeoFenceClient(Context).
            com.amap.api.fence.GeoFenceClient(applicationContext)
        } catch (t: Throwable) {
            AppLogger.error(TAG, "GeoFenceClient construction failed (missing/invalid AMap key? see class doc): ${t.message}")
            stopSelf()
            return
        }
        // Verified flags (GEOFENCE_IN=1, GEOFENCE_OUT=2, GEOFENCE_STAYED=4).
        // ConditionSpec.GeoTransition only models ENTER/EXIT today, so only
        // those two flags are activated; STAYED events are not requested.
        runCatching {
            client.setActivateAction(
                com.amap.api.fence.GeoFenceClient.GEOFENCE_IN or
                    com.amap.api.fence.GeoFenceClient.GEOFENCE_OUT,
            )
            client.createPendingIntent(BROADCAST_ACTION)
        }.onFailure { AppLogger.error(TAG, "GeoFenceClient setup failed: ${it.message}") }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == BROADCAST_ACTION) handleTransition(intent)
            }
        }
        val filter = IntentFilter(BROADCAST_ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        transitionReceiver = receiver
        geoFenceClient = client
    }

    /** Rebuild the fence list from every enabled CONDITIONAL task's GeoFence leaves. */
    private fun syncFencesFromStore() {
        val client = geoFenceClient ?: return
        val leaves = ScheduledConditionTriggers.enabledGeoFenceLeaves(applicationContext)
        if (leaves.isEmpty()) {
            AppLogger.info(TAG, "no enabled GeoFence leaves left -- stopping")
            runCatching { client.removeGeoFence() }
            stopSelf()
            return
        }
        // Verified: removeGeoFence() clears everything so a full add-back is
        // the simplest correct re-sync; fine at this scale
        // (a handful of fences, not hundreds).
        runCatching { client.removeGeoFence() }
        for (leaf in leaves) {
            runCatching {
                // Verified: com.amap.api.location.DPoint(lat, lon) and
                // addGeoFence(DPoint, radiusMeters: Float, customId: String) --
                // customId carries the leaf's own leafId() so handleTransition
                // can map a fence event straight back to the leaf that owns it,
                // with no separate id table to keep in sync.
                val point = com.amap.api.location.DPoint(leaf.lat, leaf.lon)
                client.addGeoFence(point, leaf.radiusMeters.toFloat(), leaf.leafId())
            }.onFailure {
                AppLogger.warning(TAG, "addGeoFence failed for ${leaf.leafId().take(40)}: ${it.message}")
            }
        }
        AppLogger.info(TAG, "synced ${leaves.size} geofence(s)")
    }

    private fun handleTransition(intent: Intent) {
        val bundle = intent.extras ?: return
        // Verified against location-6.4.9.jar: GeoFence.BUNDLE_KEY_CUSTOMID
        // == "customId", GeoFence.BUNDLE_KEY_FENCESTATUS == "event", and the
        // payload value is one of GeoFence.STATUS_IN/OUT/STAYED/LOCFAIL.
        val customId = bundle.getString(com.amap.api.fence.GeoFence.BUNDLE_KEY_CUSTOMID) ?: return
        val status = bundle.getInt(
            com.amap.api.fence.GeoFence.BUNDLE_KEY_FENCESTATUS,
            com.amap.api.fence.GeoFence.STATUS_UNKNOWN,
        )
        val spec = ConditionSpec.decode(customId) as? ConditionSpec.GeoFence ?: run {
            AppLogger.warning(TAG, "geofence transition for unknown customId (not a decodable GeoFence leaf)")
            return
        }
        // STATUS_STAYED / STATUS_LOCFAIL fall through and are ignored.
        val isInside = status == com.amap.api.fence.GeoFence.STATUS_IN
        val isOutside = status == com.amap.api.fence.GeoFence.STATUS_OUT
        if (!isInside && !isOutside) return
        // [T-conditional-trigger] PLAN sec.3.3: GeoFence is a CONTINUOUS leaf.
        // ENTER means "true while inside"; EXIT means "true while outside" --
        // not "true only at the instant of crossing".
        val isTrue = when (spec.transition) {
            ConditionSpec.GeoTransition.ENTER -> isInside
            ConditionSpec.GeoTransition.EXIT -> isOutside
        }
        ScheduledConditionTriggers.onGeoFenceTransition(applicationContext, customId, isTrue)
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Location conditions", NotificationManager.IMPORTANCE_MIN),
                )
            }
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Watching a location-based task")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "ScheduledGeoFence"
        private const val CHANNEL_ID = "minis_scheduled_geofence"
        private const val NOTIFICATION_ID = 0x6e6f6665 // "nofe", arbitrary stable id
        private const val BROADCAST_ACTION = "com.openminis.app.scheduled.GEOFENCE_BROADCAST"
    }
}
