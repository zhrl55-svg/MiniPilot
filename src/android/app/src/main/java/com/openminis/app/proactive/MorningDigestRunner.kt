package com.openminis.app.proactive

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.openminis.app.MinisApp
import com.openminis.app.logging.AppLogger
import com.openminis.app.service.SessionUnreadStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 晨间总结的编排：App 回到前台（ProcessLifecycleOwner ON_START）时检查
 * 08:00–11:00 时间窗与当天是否已总结；成功调完模型后把提醒事项写入
 * 专用会话「晨间提醒」（标未读）与 [MorningDigestStore]（今日卡读取）。
 * 没有值得提醒的内容时不发消息、不写动态，但仍记当天已总结。
 */
object MorningDigestRunner {

    private const val TAG = "MorningDigestRunner"
    private const val FIRST_RUN_LOOKBACK_MS = 24 * 60 * 60 * 1000L
    private const val SESSION_TITLE = "晨间提醒"

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var installed = false

    /** 从 MinisApp.onCreate（主线程）调用，幂等。 */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    scope.launch { maybeRun(app) }
                }
            },
        )
    }

    suspend fun maybeRun(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val app = context.applicationContext
        val zone = ZoneId.systemDefault()
        val dateKey = MorningDigestPolicy.dateKey(now, zone)
        val shouldRun = MorningDigestPolicy.shouldRun(
            nowMs = now,
            zone = zone,
            lastDigestDate = MorningDigestStore.lastDigestDate(app),
            attemptsToday = MorningDigestStore.attemptsToday(app, dateKey),
            enabled = MorningDigestStore.isEnabled(app),
            running = running.get(),
        )
        if (!shouldRun) return false
        if (!running.compareAndSet(false, true)) return false
        try {
            val cutoff = MorningDigestStore.lastCutoffMs(app).takeIf { it > 0 }
                ?: (now - FIRST_RUN_LOOKBACK_MS)
            val sms = SmsInboxReader.readSince(app, cutoff)
            val inputs = DailyFeedLoader.loadInputs(app, now)
            val items = MorningDigestSummarizer.summarize(app, sms, inputs, now)
            if (items == null) {
                val attempts = MorningDigestStore.recordAttempt(app, dateKey)
                AppLogger.warning(TAG, "summarize failed date=$dateKey attempts=$attempts")
                return false
            }
            MorningDigestStore.markDone(app, dateKey, now)
            if (items.isEmpty()) {
                AppLogger.info(TAG, "no worthy items date=$dateKey sms=${sms.size}")
                return true
            }
            MorningDigestStore.saveItems(app, dateKey, items)
            val sessionId = ensureSession(app)
            val repo = (app as? MinisApp)?.chatRepositoryOrNull
            if (sessionId.isNotBlank() && repo != null) {
                val text = MorningDigestMessage.format(dateLabel(dateKey), items)
                repo.appendMessage(
                    sessionId = sessionId,
                    role = "assistant",
                    partsJson = MorningDigestMessage.partsJson(text),
                )
                SessionUnreadStore.markUnread(sessionId)
            } else {
                AppLogger.warning(TAG, "chat repository unavailable; skipping session message")
            }
            AppLogger.info(TAG, "delivered items=${items.size} session=${sessionId.take(8)}")
            return true
        } finally {
            running.set(false)
        }
    }

    private suspend fun ensureSession(context: Context): String {
        val minis = context as? MinisApp ?: return ""
        val repo = minis.chatRepositoryOrNull ?: return ""
        MorningDigestStore.sessionId(context)?.let { existing ->
            if (repo.getSession(existing) != null) return existing
        }
        val modelId = runCatching {
            minis.providerRepository.resolvedAgentLoopEntries().firstOrNull()?.id
        }.getOrNull().orEmpty()
        val session = repo.createSession(modelId = modelId, title = SESSION_TITLE)
        MorningDigestStore.saveSessionId(context, session.id)
        return session.id
    }

    internal fun dateLabel(dateKey: String): String {
        val date = runCatching { LocalDate.parse(dateKey) }.getOrNull() ?: return dateKey
        return "${date.monthValue}月${date.dayOfMonth}日"
    }
}
