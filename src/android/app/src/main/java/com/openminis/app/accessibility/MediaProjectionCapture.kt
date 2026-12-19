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
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var display: VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null

    companion object {
        private const val TAG = "MinisMediaCapture"
        private const val DISPLAY_NAME = "minis-a11y-fallback"
        private const val JPEG_QUALITY = 60
        private const val MIN_FRAME_INTERVAL_MS = 300L
    }

    /**
     * 使用一次性授权 token 启动采集。调用方必须确认 FGS 已进入前台后再调用。
     * 成功路径不触碰 stop()；失败路径释放本次全部局部资源并回到关闭态。
     */
    fun start(spec: CaptureSpec): Boolean {
        // 先清掉旧实例状态，再创建全新的 HandlerThread/Handler。
        stop()
        val newThread = try {
            HandlerThread("minis-media-projection").apply { start() }
        } catch (t: Throwable) {
            Log.w(TAG, "handler thread failed: ${t.javaClass.simpleName}")
            return false
        }
        val newHandler = try {
            Handler(newThread.looper)
        } catch (t: Throwable) {
            newThread.quitSafely()
            Log.w(TAG, "handler failed: ${t.javaClass.simpleName}")
            return false
        }
        synchronized(this) {
            thread = newThread
            handler = newHandler
            closed = false
        }
        val myGeneration = synchronized(this) { generation }
        var mp: MediaProjection? = null
        var r: ImageReader? = null
        var vd: VirtualDisplay? = null
        return try {
            val manager = app.getSystemService(MediaProjectionManager::class.java)
                ?: throw IllegalStateException("no MediaProjectionManager")
            mp = try {
                manager.getMediaProjection(Activity.RESULT_OK, resultData)
            } catch (t: SecurityException) {
                throw IllegalStateException("getMediaProjection denied: ${t.message}")
            } ?: throw IllegalStateException("getMediaProjection returned null")
            // Android 14+/targetSdk 34 requires a callback before createVirtualDisplay.
            mp!!.registerCallback(object : MediaProjection.Callback() {}, newHandler)
            r = ImageReader.newInstance(spec.width, spec.height, PixelFormat.RGBA_8888, 3)
            setFrameListener(r!!, spec, myGeneration, newHandler)
            vd = mp!!.createVirtualDisplay(
                DISPLAY_NAME,
                spec.width,
                spec.height,
                app.resources.displayMetrics.densityDpi,
                PixelFormat.RGBA_8888,
                r!!.surface,
                null,
                newHandler,
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            synchronized(this) {
                if (closed || generation != myGeneration) {
                    throw IllegalStateException("capture generation changed during start")
                }
                projection = mp
                reader = r
                display = vd
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "start failed: ${t.javaClass.simpleName}: ${t.message}")
            // 失败时只释放本次创建的局部资源，随后 stop() 清理线程与字段。
            try { vd?.release() } catch (_: Throwable) {}
            try { r?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
            try { r?.close() } catch (_: Throwable) {}
            try { mp?.stop() } catch (_: Throwable) {}
            stop()
            false
        }
    }

    private fun setFrameListener(
        reader: ImageReader,
        spec: CaptureSpec,
        myGeneration: Int,
        frameHandler: Handler,
    ) {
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
        }, frameHandler)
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
        val oldThread: HandlerThread?
        val oldHandler: Handler?
        synchronized(this) {
            generation++
            latest = null
            oldDisplay = display
            oldReader = reader
            oldProjection = projection
            oldThread = thread
            oldHandler = handler
            display = null
            reader = null
            projection = null
            handler = null
            thread = null
        }
        try { oldReader?.setOnImageAvailableListener(null, oldHandler) } catch (_: Throwable) {}
        try { oldDisplay?.release() } catch (_: Throwable) {}
        try { oldReader?.close() } catch (_: Throwable) {}
        try { oldProjection?.stop() } catch (_: Throwable) {}
        oldThread?.quitSafely()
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
