package com.openminis.app.accessibility

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import com.openminis.app.a11yflow.captureSpec

/**
 * JR-10: 备选截屏的授权入口与进程级状态。只有用户显式开启时才会拉起系统
 * 授权弹窗；关闭时立刻释放 MediaProjection，杜绝后台静默采集。
 */
object MediaProjectionAuthorization {
    private const val PREFS = "minis_media_projection"
    private const val KEY_ENABLED = "fallback_enabled"
    const val EXTRA_REQUEST = "request_fallback"

    /** 由 Activity 在进入时传入，供 offload 线程读取壳体屏幕尺寸。 */
    @Volatile
    var screenSize: Pair<Int, Int>? = null

    @Volatile
    private var capture: MediaProjectionCapture? = null

    /** UI 在每次进入设置页时读取，与 pref 保持一致；授权失败/拒绝也会回写 false。 */
    @Volatile
    private var enabled: Boolean = false

    fun isEnabled(context: Context): Boolean {
        val stored = prefs(context).getBoolean(KEY_ENABLED, false)
        if (stored != enabled) enabled = stored
        return enabled
    }

    fun activeCapture(): MediaProjectionCapture? = capture

    /** 从设置/调试入口调用：true 开启并请求授权，false 关闭并释放。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        this.enabled = enabled
        if (!enabled) {
            MediaProjectionForegroundService.stop(context)
            clearCapture(context)
        }
    }

    /** 供显式入口拉起授权；只对已开启开关的调用方生效。 */
    fun requestPermission(context: Context): Boolean {
        if (!isEnabled(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val intent = Intent(context, MediaProjectionPermissionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_REQUEST, true)
        return try {
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            setEnabled(context, false)
            false
        }
    }

    internal fun onPermissionResult(context: Context, resultCode: Int, data: Intent?) {
        val app = context.applicationContext
        if (resultCode != Activity.RESULT_OK || data == null) {
            setEnabled(app, false)
            return
        }
        // Android 14 要求 FGS 在进入前台后才允许 getMediaProjection/createVirtualDisplay。
        MediaProjectionForegroundService.stop(app)
        if (!MediaProjectionForegroundService.start(app)) {
            setEnabled(app, false)
            return
        }
        capture?.stop()
        capture = null
        val w = screenSize?.first ?: app.resources.displayMetrics.widthPixels
        val h = screenSize?.second ?: app.resources.displayMetrics.heightPixels
        val spec = captureSpec(w, h)
        val created = MediaProjectionCapture(app, data)
        if (!created.start(spec)) {
            created.stop()
            MediaProjectionForegroundService.stop(app)
            setEnabled(app, false)
            return
        }
        capture = created
        // 若系统延迟回调使 start() 先于 onStartCommand 完成，二次确认已在前台。
        if (!MediaProjectionForegroundService.confirmRunning()) {
            created.stop()
            capture = null
            MediaProjectionForegroundService.stop(app)
            setEnabled(app, false)
        }
    }

    private fun clearCapture(context: Context) {
        capture?.stop()
        capture = null
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** 透明授权中转页：只在用户开启「备选截屏」时由 [MediaProjectionAuthorization] 拉起。 */
class MediaProjectionPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!intent.getBooleanExtra(MediaProjectionAuthorization.EXTRA_REQUEST, false)) {
            finish()
            return
        }
        MediaProjectionAuthorization.screenSize =
            resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            MediaProjectionAuthorization.setEnabled(applicationContext, false)
            finish()
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CODE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE) {
            MediaProjectionAuthorization.onPermissionResult(this, resultCode, data)
        }
        finish()
    }

    private companion object {
        const val REQUEST_CODE = 4101
    }
}
