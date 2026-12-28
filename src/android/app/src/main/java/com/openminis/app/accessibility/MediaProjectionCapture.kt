package com.openminis.app.accessibility

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.openminis.app.a11yflow.CaptureSpec
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * JR-10: 用户显式授权后的 MediaProjection 备选采集。主路径仍是
 * AccessibilityService.takeScreenshot；本类只在主路径失败且开关开启时供
 * `ui screenshot` 读取最新帧。采集实例由 [MediaProjectionAuthorization] 持有。
 */
class MediaProjectionCapture(
    private val context: Context,
    private val resultData: Intent,
) {
    /** 最近一帧 JPEG 及其采集规格；未就绪时为 null。访问需同步。 */
    data class Frame(val jpeg: ByteArray, val spec: CaptureSpec)

    @Volatile
    private var latest: Frame? = null
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val main = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "MinisMediaCapture"
        private const val DISPLAY_NAME = "minis-a11y-fallback"
        private const val JPEG_QUALITY = 60
    }

    /** 启动采集；重复调用以最新规格重建。必须在主线程调用。 */
    fun start(spec: CaptureSpec): Boolean {
        stop()
        val app = context.applicationContext
        val manager = app.getSystemService(MediaProjectionManager::class.java) ?: return false
        val mp = try {
            manager.getMediaProjection(Activity.RESULT_OK, resultData)
        } catch (t: SecurityException) {
            Log.w(TAG, "getMediaProjection denied: ${t.message}")
            return false
        } ?: return false
        // Android 14+/targetSdk 34 requires a callback before createVirtualDisplay.
        mp.registerCallback(object : MediaProjection.Callback() {}, main)
        val r = runCatching {
            ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 3)
        }.getOrNull() ?: runCatching { mp.stop() }.let { return false }
        // 只保留最新帧；满队列会让 ImageReader 停止回调。
        r.setOnImageAvailableListener({ rr ->
            val image = rr.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val bmp = toBitmap(
                    plane.buffer.duplicate().apply { rewind() },
                    spec.width,
                    spec.height,
                    plane.rowStride,
                    plane.pixelStride,
                )
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                bmp.recycle()
                synchronized(this) { latest = Frame(out.toByteArray(), spec) }
            } catch (t: Throwable) {
                Log.w(TAG, "frame failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                image.close()
            }
        }, main)
        val vd = mp.createVirtualDisplay(
            DISPLAY_NAME,
            spec.width,
            spec.height,
            app.resources.displayMetrics.densityDpi,
            PixelFormat.RGBA_8888,
            r.surface,
            null,
            main,
        )
        if (vd == null) {
            r.close()
            runCatching { mp.stop() }
            return false
        }
        projection = mp
        reader = r
        display = vd
        return true
    }

    /** 最新帧；未授权/未就绪时返回 null，不阻塞调用方。 */
    fun latestFrame(): Frame? = synchronized(this) { latest }

    /** 幂等释放采集资源；必须在主线程调用。 */
    fun stop() {
        val oldDisplay = display
        val oldReader = reader
        val oldProjection = projection
        display = null
        reader = null
        projection = null
        synchronized(this) { latest = null }
        runCatching { oldDisplay?.release() }
        runCatching { oldReader?.close() }
        runCatching { oldProjection?.stop() }
    }

    /** 按 rowStride 逐行重打包，避开最后一行 padding 造成的花屏。 */
    private fun toBitmap(
        src: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): Bitmap {
        val rowBytes = width * pixelStride
        val packed = ByteBuffer.allocateDirect(rowBytes * height)
        val row = ByteArray(rowBytes)
        for (y in 0 until height) {
            src.position(y * rowStride)
            src.get(row, 0, rowBytes)
            packed.put(row)
        }
        packed.rewind()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(packed)
        }
    }
}
