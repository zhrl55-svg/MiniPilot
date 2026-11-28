package com.openminis.app.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openminis.app.R
import com.openminis.app.ui.components.MinisTextButton

/**
 * Confirmation card for local writes. When a calendar title is ambiguous the
 * user must pick the exact event before the destructive action is enabled.
 *
 * [T-low-risk-direct] 2026-11-28 重排：原来标题是英文路由名（"Change system
 * setting"），正文把路由 id（settings/set）直接摊给用户看，三行字还重复一遍。
 * 现在按「图标 + 中文动作名 + 一句后果说明」排版，倒计时收成一条细进度条。
 */
@Composable
fun LocalActionConfirmDialog(
    action: LocalActionConfirmation,
    voiceStatus: String? = null,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedChoiceId by remember(action.id) { mutableStateOf<String?>(null) }
    val requiresChoice = action.choices.isNotEmpty()
    val canConfirm = !requiresChoice || selectedChoiceId != null

    // [T-confirm-card-auto-dismiss] Second-by-second countdown, restarting
    // whenever a new card takes over. The card closes itself when it
    // reaches zero (the ViewModel's own timeout cancels the action); the
    // number is here so that is never a surprise.
    var remainingSeconds by remember(action.id) { mutableIntStateOf(action.timeoutSeconds) }
    LaunchedEffect(action.id) {
        while (remainingSeconds > 0) {
            kotlinx.coroutines.delay(1_000L)
            remainingSeconds -= 1
        }
    }

    val title = actionTitleZh(action.capability, action.action, action.title)
    val subtitle = action.summary
        .takeIf { it.isNotBlank() && it != action.title && !it.contains('/') }
        ?.take(80)
    val accent = if (action.destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp,
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    shape = RoundedCornerShape(24.dp),
                ),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 顶部：图标徽章 + 标题 + 说明
                Row(
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (action.destructive) Icons.Filled.Warning else Icons.Filled.Info,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (subtitle != null) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(
                                if (action.destructive) {
                                    R.string.assistant_local_action_destructive_hint
                                } else {
                                    R.string.assistant_local_action_reversible_hint
                                },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        )
                    }
                }

                if (voiceStatus != null) {
                    // 一个呼吸的圆点：卡片打开时用户一眼能看出语音确认在跑，
                    // 而不是只看到一行静态说明。
                    val pulse = rememberInfiniteTransition(label = "voiceConfirmPulse")
                    val pulseAlpha by pulse.animateFloat(
                        initialValue = 0.3f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(650),
                            repeatMode = RepeatMode.Reverse,
                        ),
                        label = "voiceConfirmPulseAlpha",
                    )
                    Row(
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .alpha(pulseAlpha)
                                .background(MaterialTheme.colorScheme.primary, CircleShape),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = voiceStatus,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                if (requiresChoice) {
                    Spacer(Modifier.height(16.dp))
                    HorizontalDivider(Modifier.padding(horizontal = 24.dp))
                    Text(
                        text = stringResource(R.string.assistant_local_action_choices),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp),
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp)
                            .padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(action.choices, key = { it.id }) { choice ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedChoiceId = choice.id }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selectedChoiceId == choice.id,
                                    onClick = { selectedChoiceId = choice.id },
                                )
                                Spacer(Modifier.width(4.dp))
                                Column {
                                    Text(
                                        text = choice.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                    if (choice.subtitle.isNotBlank()) {
                                        Text(
                                            text = choice.subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 倒计时：一条细进度条 + 一行小字，不再占大段空间。
                if (remainingSeconds > 0) {
                    val total = action.timeoutSeconds.coerceAtLeast(1)
                    val fraction = (remainingSeconds.toFloat() / total).coerceIn(0f, 1f)
                    Column(modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 18.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fraction)
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(accent.copy(alpha = 0.55f)),
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(
                                R.string.assistant_local_action_auto_cancel,
                                remainingSeconds,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MinisTextButton(onClick = onDismiss) {
                        Text(
                            text = stringResource(R.string.cancel),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { onConfirm(selectedChoiceId) },
                        enabled = canConfirm,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (action.destructive) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            contentColor = if (action.destructive) {
                                MaterialTheme.colorScheme.onError
                            } else {
                                MaterialTheme.colorScheme.onPrimary
                            },
                        ),
                    ) {
                        Text(stringResource(R.string.assistant_local_action_confirm))
                    }
                }
            }
        }
    }
}

/**
 * 路由标签是英文（"Change system setting"），直接给用户看很突兀。
 * 用能力/动作翻成中文；翻不出来才退回原标签。
 */
private fun actionTitleZh(capability: String, action: String, fallback: String): String {
    val noun = when (capability) {
        "settings" -> "系统设置"
        "calendar" -> "日程"
        "alarm" -> "闹钟"
        "reminder" -> "提醒"
        "note" -> "笔记"
        "scheduled_task" -> "定时任务"
        "media" -> "播放"
        "contacts" -> "通讯录"
        "weather" -> "天气"
        "device" -> "设备"
        "flashlight" -> "手电筒"
        "volume" -> "音量"
        "app_launch" -> "应用"
        "amap_search" -> "周边搜索"
        "shell_execute" -> "命令"
        "file_read" -> "文件"
        "file_write" -> "文件"
        "file_edit" -> "文件"
        "memory_write" -> "记忆"
        "memory_get" -> "记忆"
        else -> null
    } ?: return fallback
    val verb = when (action) {
        "set" -> "修改"
        "create" -> "新建"
        "update" -> "修改"
        "delete" -> "删除"
        "cancel" -> "取消"
        "run" -> "运行"
        "write" -> "写入"
        "edit" -> "修改"
        "read" -> "读取"
        "dial" -> "拨打"
        "open" -> "打开"
        "search" -> "搜索"
        "play" -> "播放"
        "pause" -> "暂停"
        "next" -> "切换到下一首"
        "previous" -> "切换到上一首"
        else -> null
    } ?: return fallback
    return verb + noun
}

/**
 * [T-android-approval-overlay] 根布局里的审批宿主。
 *
 * 挂在 MainActivity 的根 Box 上（与 HubApprovalBanner 同层），读的是
 * [LocalActionApprovalCenter]，而不是某个 ChatScreen 的局部状态——所以
 * 用户在任何页面（设置、会话列表、别的聊天）都能看到这张卡。
 *
 * 语音状态（「正在聆听/播报」）只属于发起会话的 ChatScreen，这里不显示；
 * 卡的确认/取消语义与卡内按钮完全一致。
 */
@Composable
fun LocalActionApprovalHost() {
    val pending by LocalActionApprovalCenter.pending.collectAsState()
    val current = pending ?: return
    LocalActionConfirmDialog(
        action = current.action,
        voiceStatus = null,
        onConfirm = { choiceId -> current.confirm(choiceId) },
        onDismiss = { current.cancel() },
    )
}
