package com.openminis.app.proactive.watch

import android.content.Context
import com.openminis.app.logging.AppLogger
import java.io.File

/**
 * watchlist.json 的读写。
 *
 * 宿主路径：`filesDir/minis-global/shared/proactive/watchlist.json`，即沙箱里的
 * `/var/minis/shared/proactive/watchlist.json`。每次检查前重新读取，所以手机侧
 * 增删改条目不需要重新编译装机。
 */
object WatchlistStore {

    private const val TAG = "ProactiveWatch"
    const val RELATIVE_PATH = "minis-global/shared/proactive/watchlist.json"
    const val DIR_RELATIVE_PATH = "minis-global/shared/proactive"

    private val writeLock = Any()

    fun dir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_RELATIVE_PATH)

    fun file(context: Context): File =
        File(context.applicationContext.filesDir, RELATIVE_PATH)

    fun load(context: Context): WatchlistSnapshot {
        val f = file(context)
        if (!f.isFile) return WatchlistSnapshot(emptyList(), null, "watchlist.json not found")
        val raw = try {
            f.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            return WatchlistSnapshot(emptyList(), null, "read failed: ${t.message}")
        }
        return WatchlistCodec.parse(raw)
    }

    /**
     * 只改这一条的 last_state（非空时）与 last_checked，再写回文件。
     * 读改写在同一把锁里；先写临时文件再 rename，避免半截 JSON。
     */
    fun patchItem(
        context: Context,
        id: String,
        lastState: String?,
        lastCheckedIso: String,
        nowIso: String,
    ): Boolean = synchronized(writeLock) {
        val app = context.applicationContext
        val f = file(app)
        val raw = try {
            f.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "patchItem read failed id=$id: ${t.message}")
            return false
        }
        val updated = WatchlistCodec.updateItem(raw, id, lastState, lastCheckedIso, nowIso) ?: run {
            AppLogger.warning(TAG, "patchItem: id=$id not found in watchlist.json")
            return false
        }
        return try {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(updated, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(updated, Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "patchItem write failed id=$id: ${t.message}")
            false
        }
    }
}
