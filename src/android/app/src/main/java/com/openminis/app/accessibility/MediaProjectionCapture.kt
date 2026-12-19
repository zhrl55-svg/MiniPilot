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
import android.os.HandlerThread
import android.util.Log
import com.openminis.app.a11yflow.CaptureSpec
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * JR-10: 用户显式授权后的 MediaProjection 备选采集。主路径仍是
 * AccessibilityService.takeScreenshot；本类只在主路径失败且开关开启时供
 * `ui screenshot` 读取最新帧。
 *
 * 注意：MediaProjection 的 resultData 是一次性授权 token，重复调用
 * [start] 不能复用同一 token；重新授权时请创建新实例。
 */
class MediaProjectionCapture(
    context: Context,
    private val resultData: Intent,
) {
    /** 最近一帧 JPEG 及其采集规格；未就绪时为 null。访问需同步。 */
    data class Frame(val jpeg: ByteArray, val spec: CaptureSpec)

    @Volatile
    private var latest: Frame? = null
    @Volatile
    private var closed = false
    private var generation = 0
    private val app = context.applicationContext
    private val thread = HandlerThread("minis-media-projection").apply { start() }
    private val handler = Handler(thread.looper)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null

    companion object {
        private const val TAG = "MinisMediaCapture"
        private const val DISPLAY_NAME = "minis-a11y-fallback"
        private const val JPEG_QUALITY = 60
        private const val MIN_FRAME_INTERVAL_MS = 300L
    }

    /** 使用当前授权 token 启动一次采集；失败时释放全部资源并返回 false。 */
    fun start(spec: CaptureSpec): Boolean {
        val mp: MediaProjection
        val r: ImageReader
        val vd: VirtualDisplay
        try {
            stop()
            closed = false
            val myGeneration = synchronized(this) { generation }
            val manager = app.getSystemService(MediaProjectionManager::class.java)
                ?: return false
            mp = try {
                manager.getMediaProjection(Activity.RESULT_OK, resultData)
            } catch (t: SecurityException) {
                Log.w(TAG, "getMediaProjection denied: ${t.message}")
                return false
            } ?: return false
            // Android 14+/targetSdk 34 requires a callback before createVirtualDisplay.
            mp.registerCallback(object : MediaProjection.Callback() {}, handler)
            r = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 3)
            setFrameListener(r, spec, myGeneration)
            vd = mp.createVirtualDisplay(
                DISPLAY_NAME,
                spec.width,
                spec.height,
                app.resources.displayMetrics.densityDpi,
                PixelFormat.RGBA_8888,
                r.surface,
                null,
                handler,
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            synchronized(this) {
                if (closed || generation != myGeneration) {
                    throw IllegalStateException("capture generation changed during start")
                }
                projection = mp
                reader = r
                display = vd
            }
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "start failed: ${t.javaClass.simpleName}: ${t.message}")
            stop()
            return false
        }
    }

    private fun setFrameListener(reader: ImageReader, spec: CaptureSpec, myGeneration: Int) {
        var lastFrameAt = 0L
        reader.setOnImageAvailableListener({ rr ->
            if (closed || !stillCurrent(myGeneration)) return@setOnImageAvailableListener
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastFrameAt < MIN_FRAME_INTERVAL_MS) return@setOnImageAvailableListener
            val image = try {
                rr.acquireLatestImage()
            } catch (t: Throwable) {
                Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}")
                return@setOnImageAvailableListener
            } ?: return@setOnImageAvailableListener
            try {
                if (closed || !stillCurrent(myGeneration)) return@setOnImageAvailableListener
                lastFrameAt = now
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
                if (closed || !stillCurrent(myGeneration)) return@setOnImageAvailableListener
                synchronized(this) {
                    if (!closed && generation == myGeneration) {
                        latest = Frame(out.toByteArray(), spec)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "frame failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                try { image.close() } catch (_: Throwable) {}
            }
        }, handler)
    }

    private fun stillCurrent(myGeneration: Int): Boolean = synchronized(this) {
        !closed && generation == myGeneration
    }

    /** 最新帧；未授权/未就绪时返回 null，不阻塞调用方。 */
    fun latestFrame(): Frame? = synchronized(this) { if (closed) null else latest }

    /** 幂等释放采集资源；必须在 start/stop 的配对调用中执行。 */
    fun stop() {
        closed = true
        val oldDisplay: VirtualDisplay?
        val oldReader: ImageReader?
        val oldProjection: MediaProjection?
        synchronized(this) {
            generation++
            latest = null
            oldDisplay = display
            oldReader = reader
            oldProjection = projection
            display = null
            reader = null
            projection = null
        }
        try { oldReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { oldDisplay?.release() } catch (_: Throwable) {}
        try { oldReader?.close() } catch (_: Throwable) {}
        try { oldProjection?.stop() } catch (_: Throwable) {}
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
