package com.openminis.app.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.proactive.watch.ProactiveWatchEngine
import com.openminis.app.proactive.watch.WatchRuntime
import com.openminis.app.proactive.watch.WatchRuntimeStore
import com.openminis.app.proactive.watch.WatchSchedule
import com.openminis.app.proactive.watch.WatchlistSnapshot
import com.openminis.app.proactive.watch.WatchlistStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 顶部状态行文案（纯函数，便于单测）：
 * 「关注检查 · N 项 · 上次 HH:mm · 下次 HH:mm」，跨天时带日期。
 */
internal fun formatWatchStatusText(
    runtime: WatchRuntime,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val timeFmt = DateTimeFormatter.ofPattern("HH:mm")
    val dateTimeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm")
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    fun fmt(ms: Long): String {
        val dt = Instant.ofEpochMilli(ms).atZone(zone)
        return if (dt.toLocalDate() == today) dt.format(timeFmt) else dt.format(dateTimeFmt)
    }
    val sb = StringBuilder("关注检查")
    if (runtime.activeItems > 0) sb.append(" · ").append(runtime.activeItems).append(" 项")
    if (runtime.lastRunAtMs > 0) {
        sb.append(" · 上次 ").append(fmt(runtime.lastRunAtMs))
        if (runtime.lastChanged > 0) sb.append(" 发现变化 ").append(runtime.lastChanged)
    } else {
        sb.append(" · 待检查")
    }
    if (runtime.nextDueAtMs > 0) sb.append(" · 下次 ").append(fmt(runtime.nextDueAtMs))
    return sb.toString()
}

/** 顶部「关注检查」状态行：用户一眼能知道常驻检查在跑；点开看详情 / 立即检查。 */
@Composable
fun ProactiveWatchTopStatus(
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val runtime by WatchRuntimeStore.state.collectAsState()
    LaunchedEffect(Unit) { WatchRuntimeStore.refresh(context.applicationContext) }
    Text(
        text = formatWatchStatusText(runtime, System.currentTimeMillis()),
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 1.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 11.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 「关注检查」详情弹窗：清单条目、各自状态与下次到期，带「立即检查」。 */
@Composable
fun ProactiveWatchDialog(onDismissRequest: () -> Unit) {
    val context = LocalContext.current
    val runtime by WatchRuntimeStore.state.collectAsState()
    var snapshot by remember { mutableStateOf<WatchlistSnapshot?>(null) }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun reload() {
        scope.launch {
            snapshot = withContext(Dispatchers.IO) { WatchlistStore.load(context.applicationContext) }
        }
    }
    LaunchedEffect(Unit) {
        WatchRuntimeStore.refresh(context.applicationContext)
        reload()
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("关注检查") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    formatWatchStatusText(runtime, System.currentTimeMillis()),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (runtime.lastSummary.isNotBlank()) {
                    Text(runtime.lastSummary, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val snap = snapshot
                when {
                    snap == null -> Text("读取中…", fontSize = 12.sp)
                    snap.parseError != null -> Text("清单不可读：${snap.parseError}", fontSize = 12.sp)
                    snap.items.isEmpty() -> Text("清单里还没有条目。", fontSize = 12.sp)
                    else -> snap.items.forEach { item ->
                        Column {
                            Text(
                                "${item.title.ifBlank { item.id }} · ${item.frequency}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            val checked = WatchSchedule.parseCheckedAt(item.lastChecked)?.let { ms ->
                                DateTimeFormatter.ofPattern("MM-dd HH:mm")
                                    .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
                            }
                            Text(
                                if (item.isCheckable) {
                                    "状态：${item.lastState.ifBlank { "（未记录）" }} · 上次 ${checked ?: "未检查"}"
                                } else if (item.isActive) {
                                    "未配置结构化 probe，已跳过"
                                } else {
                                    "状态：${item.status}"
                                },
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !running,
                onClick = {
                    if (running) return@TextButton
                    running = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            ProactiveWatchEngine.runDue(context.applicationContext, source = "manual", force = true)
                        }
                        running = false
                        reload()
                    }
                },
            ) { Text(if (running) "检查中…" else "立即检查") }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text("关闭") }
        },
    )
}
