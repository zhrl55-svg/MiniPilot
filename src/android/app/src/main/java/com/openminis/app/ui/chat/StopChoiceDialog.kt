package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.openminis.app.R
import com.openminis.app.ui.theme.ChatColors

/**
 * [T-stop-choice] "What should stop?" - shown instead of an immediate Stop
 * when the conversation has background work a Stop would also end (sub
 * agents, scheduled tasks; [StopSummary.hasBackground]).
 *
 * Lists what is running and how many of each, then offers:
 *  - Stop Current Tool Only ([onToolOnly], the safe primary choice, nearest the
 *    thumb) - only when this chat's own turn is running ([canStopToolOnly]);
 *    with only background work there is no "current tool" to stop;
 *  - Stop All ([onStopAll], destructive);
 *  - Cancel.
 *
 * Also used by New Chat's "a task is running" guard, with its own title and
 * button labels and the [body] override.
 *
 * Drawn as the iOS action sheet the same choice uses (ChatSendButton
 * `.confirmationDialog`): a card at the bottom with the centred title and
 * message over full-width, centred buttons divided by hairlines - the safe
 * choice in the accent colour, Stop All in red - and Cancel, bold, on a card
 * of its own below. The Material alert it replaces stacked three text
 * buttons at the right edge under a left-aligned body.
 */
@Composable
internal fun StopChoiceDialog(
    summary: StopSummary,
    canStopToolOnly: Boolean,
    onDismiss: () -> Unit,
    onToolOnly: () -> Unit,
    onStopAll: () -> Unit,
    title: String = stringResource(R.string.chat_stop_choice_title),
    toolOnlyText: String = stringResource(R.string.chat_stop_choice_tool_only),
    stopAllText: String = stringResource(R.string.chat_stop_choice_all),
    body: String? = null,
) {
    val lines = buildList {
        if (canStopToolOnly) {
            add(
                if (summary.runningTools.isEmpty()) {
                    stringResource(R.string.chat_stop_choice_current_reply)
                } else {
                    stringResource(R.string.chat_stop_choice_current_tools, summary.runningTools.distinct().joinToString(", "))
                },
            )
        }
        if (summary.subAgentsRunning > 0) {
            add(pluralStringResource(R.plurals.chat_stop_choice_subagents, summary.subAgentsRunning, summary.subAgentsRunning))
        }
        if (summary.subAgentsQueued > 0) {
            add(pluralStringResource(R.plurals.chat_stop_choice_subagents_queued, summary.subAgentsQueued, summary.subAgentsQueued))
        }
        if (summary.scheduledTasks > 0) {
            add(pluralStringResource(R.plurals.chat_stop_choice_scheduled, summary.scheduledTasks, summary.scheduledTasks))
        }
    }
    val footer = buildList {
        if (canStopToolOnly) add(stringResource(R.string.chat_stop_choice_tool_only_footer))
        add(stringResource(R.string.chat_stop_choice_all_footer))
    }.joinToString(" ")
    val message = buildString {
        body?.let { append(it).append("\n\n") }
        append(lines.joinToString("\n"))
        if (lines.isNotEmpty()) append("\n\n")
        append(footer)
    }
    StopActionSheet(
        title = title,
        message = message,
        onDismiss = onDismiss,
        actions = buildList {
            if (canStopToolOnly) add(SheetAction(toolOnlyText, destructive = false, onToolOnly))
            add(SheetAction(stopAllText, destructive = true, onStopAll))
        },
    )
}

private class SheetAction(val label: String, val destructive: Boolean, val onClick: () -> Unit)

@Composable
private fun StopActionSheet(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    actions: List<SheetAction>,
) {
    // [T-inline-banner] 与审批、「已中断」统一成一条式横幅：不再用 iOS 底部
    // 动作表，横幅贴在顶部，点外面或「取消」都会退出。仍然保持模态（停止
    // 必须是一个明确的选择），只是画法统一。
    val noRipple = remember { MutableInteractionSource() }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(interactionSource = noRipple, indication = null, onClick = onDismiss),
            contentAlignment = Alignment.TopCenter,
        ) {
            InlineActionBanner(
                icon = Icons.Filled.Close,
                tint = MaterialTheme.colorScheme.primary,
                title = title,
                subtitle = message,
                actions = buildList {
                    actions.forEach { action ->
                        add(
                            InlineBannerAction(
                                label = action.label,
                                onClick = action.onClick,
                                primary = !action.destructive,
                                destructive = action.destructive,
                            ),
                        )
                    }
                    add(
                        InlineBannerAction(
                            label = stringResource(R.string.cancel),
                            onClick = onDismiss,
                        ),
                    )
                },
                subtitleMaxLines = 5,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(top = 8.dp)
                    .clickable(interactionSource = noRipple, indication = null) {},
            )
        }
    }
}

@Composable
private fun SheetButton(label: String, color: Color, weight: FontWeight, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 17.sp,
            fontWeight = weight,
            color = color,
            textAlign = TextAlign.Center,
        )
    }
}
