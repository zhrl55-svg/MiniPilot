package com.openminis.app.accessibility

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import com.openminis.app.a11yflow.CaptureSpec
import com.openminis.app.a11yflow.captureSpec

/**
 * JR-10: 备选截屏的授权入口与进程级状态。只有用户显式开启时才会拉起系统
 * 授权弹窗；关闭时立刻释放 MediaProjection，杜绝后台静默采集。
 */
object MediaProjectionAuthorization {
    private const val PREFS = "minis_media_projection"
    private const val KEY_ENABLED = "fallback_enabled"
    private const val KEY_PROJECTION = "projection_token"
    const val EXTRA_REQUEST = "request_fallback"

    /** 由 Activity 在进入时传入，供 offload 线程读取壳体屏幕尺寸。 */
    @Volatile
    var screenSize: Pair<Int, Int>? = null

    @Volatile
    private var capture: MediaProjectionCapture? = null

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun activeCapture(): MediaProjectionCapture? = capture

    /** 从设置/调试入口调用：true 开启并请求授权，false 关闭并释放。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) clearCapture(context)
    }

    /** 供显式入口拉起授权；只对已开启开关的调用方生效。 */
    fun requestPermission(context: Context) {
        if (!isEnabled(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(context, MediaProjectionPermissionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_REQUEST, true)
        context.startActivity(intent)
    }

    internal fun onPermissionResult(context: Context, resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            prefs(context).edit().putBoolean(KEY_ENABLED, false).apply()
            capture?.stop()
            capture = null
            return
        }
        prefs(context).edit().putString(KEY_PROJECTION, data.toUri(0)).apply()
        val w = screenSize?.first ?: context.resources.displayMetrics.widthPixels
        val h = screenSize?.second ?: context.resources.displayMetrics.heightPixels
        val spec = captureSpec(w, h)
        val created = MediaProjectionCapture(context, data)
        if (!created.start(spec)) {
            created.stop()
            capture?.stop()
            capture = null
            return
        }
        capture?.stop()
        capture = created
    }

    private fun clearCapture(context: Context) {
        capture?.stop()
        capture = null
        prefs(context).edit().remove(KEY_PROJECTION).apply()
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
