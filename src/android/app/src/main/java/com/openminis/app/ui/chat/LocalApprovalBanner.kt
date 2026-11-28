package com.openminis.app.ui.chat

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import com.openminis.app.assistant.routing.LocalCapabilityRegistry

/**
 * [T-inline-banner] 本地写操作审批的根级入口 —— 内联横幅版。
 *
 * 2026-11-28 用户口径：提醒类卡片统一成「已中断 - 点击继续」那种一条式
 * 横幅，不再弹居中大对话框。这里保留原出口（LocalActionApprovalCenter），
 * 只换画法：
 *  - 一般操作 → 顶部一条 InlineActionBanner（图标 + 中文动作名 + 后果 +
 *    倒计时 + 取消/执行）；
 *  - 需要用户在多个日程里挑一个时，仍然回落到对话框 —— 那是多选题，
 *    一条横幅塞不下。
 *
 * 确认/取消仍然走 ChatViewModel 的同一条闭包，不存在第二套审批机制。
 */
@Composable
fun LocalActionApprovalHost(modifier: Modifier = Modifier) {
    val pending by LocalActionApprovalCenter.pending.collectAsState()
    val current = pending ?: return

    if (current.action.choices.isNotEmpty()) {
        LocalActionConfirmDialog(
            action = current.action,
            voiceStatus = null,
            onConfirm = { choiceId -> current.confirm(choiceId) },
            onDismiss = { current.cancel() },
        )
        return
    }

    var remaining by remember(current.action.id) {
        mutableIntStateOf(current.action.timeoutSeconds)
    }
    LaunchedEffect(current.action.id) {
        while (remaining > 0) {
            kotlinx.coroutines.delay(1_000L)
            remaining -= 1
        }
    }

    val action = current.action
    val destructive = action.destructive
    val tint = if (destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val title = LocalCapabilityRegistry.displayLabel(action.capability, action.action)
        ?: action.title
    val subtitle = action.summary
        .takeIf { it.isNotBlank() && it != action.title && !it.contains('/') }
        ?.take(80)
        ?: stringResource(
            if (destructive) {
                R.string.assistant_local_action_destructive_hint
            } else {
                R.string.assistant_local_action_reversible_hint
            },
        )
    val total = action.timeoutSeconds.coerceAtLeast(1)

    InlineActionBanner(
        icon = if (destructive) Icons.Filled.Warning else Icons.Filled.Info,
        tint = tint,
        title = title,
        subtitle = subtitle,
        progress = remaining.toFloat() / total,
        footer = if (remaining > 0) {
            stringResource(R.string.assistant_local_action_auto_cancel, remaining)
        } else {
            null
        },
        actions = listOf(
            InlineBannerAction(
                label = stringResource(R.string.cancel),
                onClick = { current.cancel() },
            ),
            InlineBannerAction(
                label = stringResource(R.string.assistant_local_action_confirm),
                onClick = { current.confirm(null) },
                primary = true,
                destructive = destructive,
            ),
        ),
        modifier = modifier,
    )
}
