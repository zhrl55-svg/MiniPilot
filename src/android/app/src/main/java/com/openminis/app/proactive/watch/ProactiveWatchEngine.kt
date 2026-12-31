package com.openminis.app.proactive.watch

import android.content.Context
import com.openminis.app.MinisApp
import com.openminis.app.logging.AppLogger
import com.openminis.app.service.SessionUnreadStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「关注检查」的执行器：读 watchlist.json → 挑出到期的 active 条目 →
 * 逐个求实际状态 → 和 last_state 比较：
 *
 *  - last_state 为空（新条目）→ 记基线，不打扰；
 *  - 相同 → 只更新 last_checked，完全静默；
 *  - 不同 → 本地通知 + 往「主动汇报」会话投一条简短消息 + 更新 last_state。
 *
 * 不引用 ScheduledTaskManager / ScheduledAgentRunner / HeadlessChatRunner，
 * 和 minis-scheduled 定时任务是两条独立的路。
 */
object ProactiveWatchEngine {

    private const val TAG = "ProactiveWatch"
    private const val ALARM_HTTP_TIMEOUT_CAP_SEC = 5

    private val running = AtomicBoolean(false)

    data class ItemResult(
        val id: String,
        val title: String,
        val outcome: String,
        val previousState: String,
        val currentState: String,
        val detail: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("outcome", outcome)
            .put("previousState", previousState)
            .put("currentState", currentState)
            .put("detail", detail)
    }

    data class RunResult(
        val atMs: Long,
        val source: String,
        val busy: Boolean = false,
        val considered: Int = 0,
        val checked: Int = 0,
        val changed: Int = 0,
        val errors: Int = 0,
        val skipped: Int = 0,
        val activeItems: Int = 0,
        val nextDueAtMs: Long = 0L,
        val results: List<ItemResult> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("atMs", atMs)
            .put("source", source)
            .put("busy", busy)
            .put("considered", considered)
            .put("checked", checked)
            .put("changed", changed)
            .put("errors", errors)
            .put("skipped", skipped)
            .put("activeItems", activeItems)
            .put("nextDueAtMs", nextDueAtMs)
            .put("results", JSONArray().apply { results.forEach { put(it.toJson()) } })
    }

    const val OUTCOME_BASELINE = "baseline"
    const val OUTCOME_UNCHANGED = "unchanged"
    const val OUTCOME_CHANGED = "changed"
    const val OUTCOME_ERROR = "error"
    const val OUTCOME_UNSUPPORTED = "unsupported"

    /**
     * 检查所有到期条目（force=true 时忽略频率，立刻检查所有可检查条目）。
     * source 只用于日志与状态展示：alarm / timer / foreground / manual / debug。
     */
    suspend fun runDue(
        context: Context,
        now: Long = System.currentTimeMillis(),
        source: String = "manual",
        force: Boolean = false,
    ): RunResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) {
            AppLogger.info(TAG, "run skipped: already running source=$source")
            return@withContext RunResult(atMs = now, source = source, busy = true)
        }
        try {
            runLocked(app, now, source, force)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLogger.error(TAG, "run failed source=$source: ${t.javaClass.simpleName}: ${t.message}")
            RunResult(atMs = now, source = source)
        } finally {
            running.set(false)
        }
    }

    private suspend fun runLocked(app: Context, now: Long, source: String, force: Boolean): RunResult {
        val snapshot = WatchlistStore.load(app)
        if (snapshot.parseError != null) {
            AppLogger.warning(TAG, "watchlist unreadable: ${snapshot.parseError}")
            val next = ProactiveWatchScheduler.replan(app, now)
            WatchRuntimeStore.record(app, now, source, 0, 0, 1, 0, 0, next ?: 0L, "清单不可读：${snapshot.parseError}")
            return RunResult(atMs = now, source = source, errors = 1, nextDueAtMs = next ?: 0L)
        }
        val zone = ZoneId.systemDefault()
        val nowIso = WatchSchedule.formatCheckedAt(now, zone)
        val activeItems = snapshot.items.count { it.isActive }
        val results = mutableListOf<ItemResult>()
        var checked = 0
        var changed = 0
        var errors = 0
        var skipped = 0

        for (item in snapshot.items) {
            if (!item.isActive) continue
            val probe = item.probe
            if (item.id.isBlank() || probe == null || !probe.supported) {
                skipped++
                results += ItemResult(item.id, item.title, OUTCOME_UNSUPPORTED, item.lastState, item.lastState, "缺少受支持的结构化 probe")
                continue
            }
            if (!force && !WatchSchedule.isDue(item, now)) continue

            checked++
            val actual: String = try {
                val effective = if (source == "alarm" && probe.timeoutSec > ALARM_HTTP_TIMEOUT_CAP_SEC) {
                    probe.copy(timeoutSec = ALARM_HTTP_TIMEOUT_CAP_SEC)
                } else {
                    probe
                }
                WatchProbeEvaluator.evaluate(effective, app.filesDir, now, zone)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errors++
                // 出错也推进 last_checked，避免同一个失败条目被反复立即重试；
                // last_state 不动，下次窗口再比。
                WatchlistStore.patchItem(app, item.id, lastState = null, lastCheckedIso = nowIso, nowIso = nowIso)
                AppLogger.warning(TAG, "check error id=${item.id} kind=${probe.kind} mode=${probe.mode}: ${t.message}")
                results += ItemResult(item.id, item.title, OUTCOME_ERROR, item.lastState, item.lastState, t.message.orEmpty())
                continue
            }

            val previous = item.lastState
            when (WatchSchedule.classify(previous, actual)) {
                WatchSchedule.Transition.BASELINE -> {
                    WatchlistStore.patchItem(app, item.id, lastState = actual, lastCheckedIso = nowIso, nowIso = nowIso)
                    AppLogger.info(TAG, "checked id=${item.id} state=\"$actual\" baseline (first observation, no notify)")
                    results += ItemResult(item.id, item.title, OUTCOME_BASELINE, previous, actual)
                }
                WatchSchedule.Transition.UNCHANGED -> {
                    WatchlistStore.patchItem(app, item.id, lastState = null, lastCheckedIso = nowIso, nowIso = nowIso)
                    AppLogger.info(TAG, "checked id=${item.id} state=\"$actual\" unchanged")
                    results += ItemResult(item.id, item.title, OUTCOME_UNCHANGED, previous, actual)
                }
                WatchSchedule.Transition.CHANGED -> {
                    val sessionId = snapshot.reportSessionId
                    val messageDelivered = deliverMessage(app, sessionId, item, previous, actual, now, zone)
                    val notified = ProactiveWatchNotifier.notifyChange(app, item, previous, actual, sessionId)
                    WatchlistStore.patchItem(app, item.id, lastState = actual, lastCheckedIso = nowIso, nowIso = nowIso)
                    changed++
                    AppLogger.info(
                        TAG,
                        "CHANGED id=${item.id} old=\"${previous}\" new=\"$actual\" notified=$notified " +
                            "message=$messageDelivered session=${sessionId.take(8)}",
                    )
                    results += ItemResult(
                        item.id, item.title, OUTCOME_CHANGED, previous, actual,
                        "notified=$notified message=$messageDelivered",
                    )
                }
            }
        }

        val next = ProactiveWatchScheduler.replan(app, now)
        val summary = if (checked == 0 && errors == 0) {
            "暂无到期条目"
        } else {
            "检查 $checked 项：变化 $changed，错误 $errors" + if (skipped > 0) "，跳过 $skipped" else ""
        }
        WatchRuntimeStore.record(
            app, now, source, checked, changed, errors, skipped, activeItems, next ?: 0L, summary,
        )
        AppLogger.info(
            TAG,
            "run done source=$source checked=$checked changed=$changed errors=$errors skipped=$skipped " +
                "active=$activeItems nextDue=${next ?: 0L}",
        )
        return RunResult(
            atMs = now, source = source, considered = activeItems, checked = checked, changed = changed,
            errors = errors, skipped = skipped, activeItems = activeItems, nextDueAtMs = next ?: 0L,
            results = results,
        )
    }

    /** 往「主动汇报」会话追加一条简短消息并标未读，照搬 MorningDigestRunner 的投递方式。 */
    private suspend fun deliverMessage(
        app: Context,
        sessionId: String,
        item: WatchItem,
        previous: String,
        actual: String,
        now: Long,
        zone: ZoneId,
    ): Boolean {
        val minis = app as? MinisApp ?: return false
        val repo = minis.chatRepositoryOrNull ?: return false
        val session = runCatching { repo.getSession(sessionId) }.getOrNull()
        if (session == null) {
            AppLogger.warning(TAG, "report session ${sessionId.take(8)} not found; message skipped id=${item.id}")
            return false
        }
        val time = java.time.Instant.ofEpochMilli(now).atZone(zone)
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        val text = buildString {
            append("【关注更新】").append(item.title.ifBlank { item.id }).append('\n')
            if (item.watch.isNotBlank()) append("盯的是：").append(item.watch).append('\n')
            append("状态变化：").append(previous).append(" → ").append(actual).append('\n')
            append("（关注检查 ").append(time).append("）")
        }
        val partsJson = JSONArray().put(JSONObject().put("type", "text").put("value", text)).toString()
        return try {
            repo.appendMessage(sessionId = sessionId, role = "assistant", partsJson = partsJson)
            SessionUnreadStore.markUnread(sessionId)
            true
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "append message failed id=${item.id}: ${t.message}")
            false
        }
    }
}
