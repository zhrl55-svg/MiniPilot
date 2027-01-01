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
import com.openminis.app.proactive.patrol.PatrolRuntime
import com.openminis.app.proactive.patrol.PatrolRuntimeStore
import com.openminis.app.proactive.patrol.ProactivePatrolEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 顶部「主动巡检」状态行文案（纯函数，便于单测）：
 * 「主动巡检 · 上次 HH:mm · 已汇报/静默/未运行 · 下次 HH:mm」。
 */
internal fun formatPatrolStatusText(
    runtime: PatrolRuntime,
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
    val sb = StringBuilder("主动巡检")
    if (!runtime.enabled && runtime.lastRunAtMs > 0) {
        return sb.append(" · 已停用").toString()
    }
    if (runtime.lastRunAtMs > 0) {
        sb.append(" · 上次 ").append(fmt(runtime.lastRunAtMs))
        sb.append(" · ").append(
            when (runtime.lastDecision) {
                ProactivePatrolEngine.DECISION_REPORTED -> "已汇报"
                ProactivePatrolEngine.DECISION_SILENT -> "静默"
                ProactivePatrolEngine.DECISION_ERROR -> "出错"
                ProactivePatrolEngine.DECISION_DISABLED -> "已停用"
                else -> runtime.lastDecision.ifBlank { "—" }
            },
        )
    } else {
        sb.append(" · 待巡检")
    }
    if (runtime.enabled && runtime.nextDueAtMs > 0) sb.append(" · 下次 ").append(fmt(runtime.nextDueAtMs))
    return sb.toString()
}

/** 顶部「主动巡检」状态行：一眼看出在跑、上次何时、这次结论；点开看详情。 */
@Composable
fun ProactivePatrolTopStatus(
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val runtime by PatrolRuntimeStore.state.collectAsState()
    LaunchedEffect(Unit) { PatrolRuntimeStore.refresh(context.applicationContext) }
    Text(
        text = formatPatrolStatusText(runtime, System.currentTimeMillis()),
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

/** 「主动巡检」详情弹窗：上次结论、为什么没说、规则来源、digest 摘要、立即巡检。 */
@Composable
fun ProactivePatrolDialog(onDismissRequest: () -> Unit) {
    val context = LocalContext.current
    val runtime by PatrolRuntimeStore.state.collectAsState()
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { PatrolRuntimeStore.refresh(context.applicationContext) }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("主动巡检") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    formatPatrolStatusText(runtime, System.currentTimeMillis()),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val timeFmt = DateTimeFormatter.ofPattern("MM-dd HH:mm")
                fun fmt(ms: Long): String = if (ms > 0) Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(timeFmt) else "—"
                Text("上次运行：${fmt(runtime.lastRunAtMs)}（${runtime.lastSource.ifBlank { "—" }}）", fontSize = 12.sp)
                if (runtime.lastConclusion.isNotBlank()) {
                    Text("本次结论：${runtime.lastConclusion}", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                if (runtime.lastReason.isNotBlank()) {
                    Text("原因：${runtime.lastReason}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (runtime.lastReportText.isNotBlank()) {
                    Text("最近一次汇报：", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Text(runtime.lastReportText, fontSize = 12.sp)
                }
                if (runtime.lastRulesPath.isNotBlank()) {
                    Text(
                        "规则：${runtime.lastRulesPath}（sha ${runtime.lastRulesSha}，${runtime.lastRulesChars} 字" +
                            (if (runtime.lastRulesFromFile) "" else "，文件缺失用内置兜底") + "）",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (runtime.lastDigestBytes > 0) {
                    Text("digest：${runtime.lastDigestBytes} 字节 · 只读检查 ${runtime.lastReadonlyCount} 项", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (runtime.lastError.isNotBlank()) {
                    Text("错误：${runtime.lastError}", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                }
                if (runtime.lastDigestText.isNotBlank()) {
                    Text("上次 digest 摘要：", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Text(runtime.lastDigestText, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            ProactivePatrolEngine.runDue(context.applicationContext, source = "manual", force = true)
                        }
                        running = false
                    }
                },
            ) { Text(if (running) "巡检中…" else "立即巡检") }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text("关闭") }
        },
    )
}
