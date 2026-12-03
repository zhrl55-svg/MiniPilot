package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * [T-inline-banner] 全应用统一的「一条式」提醒卡。
 *
 * 2026-11-28 用户口径：审批、远程审批、已中断这类提醒统一成内联横幅 ——
 * 一条卡片、一个主按钮、不遮挡聊天内容，而不是每个都弹一个居中大对话框。
 *
 * 结构固定：图标徽章 + 标题 + 一行说明（+ 可选倒计时/进度）+ 右侧按钮组。
 * 颜色随调用方给的 tint 走（危险=error，提醒=orange，审批=primary）。
 */
data class InlineBannerAction(
    val label: String,
    val onClick: () -> Unit,
    /** 主按钮：填充色；否则是文字按钮。 */
    val primary: Boolean = false,
    /** 破坏性主按钮用 error 色。 */
    val destructive: Boolean = false,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InlineActionBanner(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String? = null,
    /** 0..1；给了就画一条细进度（倒计时）。 */
    progress: Float? = null,
    footer: String? = null,
    actions: List<InlineBannerAction>,
    modifier: Modifier = Modifier,
    subtitleMaxLines: Int = 2,
    /** 覆盖标题字号；null = 主题 titleSmall。 */
    titleSize: androidx.compose.ui.unit.TextUnit? = null,
    /**
     * 单行模式：图标 + 标题 + 按钮挤在一行，没有副标题/进度/页脚。
     * 给「已中断 - 点击继续」这种一句话提醒用。
     */
    compact: Boolean = false,
) {
    val shape = RoundedCornerShape(if (compact) 12.dp else 18.dp)
    if (compact) {
        Surface(
            shape = shape,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            shadowElevation = 4.dp,
            modifier = modifier
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .border(1.dp, tint.copy(alpha = 0.32f), shape),
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(tint.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
                }
                Spacer(Modifier.size(8.dp))
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Medium,
                    fontSize = titleSize ?: 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.size(6.dp))
                actions.forEachIndexed { index, action ->
                    if (index > 0) Spacer(Modifier.size(6.dp))
                    if (action.primary) {
                        Button(
                            onClick = action.onClick,
                            shape = RoundedCornerShape(9.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (action.destructive) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    tint
                                },
                                contentColor = if (action.destructive) {
                                    MaterialTheme.colorScheme.onError
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                            ),
                        ) {
                            Text(action.label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        TextButton(onClick = action.onClick, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text(action.label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        return
    }

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 8.dp,
        shadowElevation = 8.dp,
        modifier = modifier
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .widthIn(max = 520.dp)
            .fillMaxWidth()
            .border(1.dp, tint.copy(alpha = 0.32f), shape),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(tint.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f).padding(top = 1.dp)) {
                    Text(
                        text = title,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleSmall,
                        fontSize = titleSize ?: androidx.compose.ui.unit.TextUnit.Unspecified,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Spacer(Modifier.size(3.dp))
                        Text(
                            text = subtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            lineHeight = 17.sp,
                            maxLines = subtitleMaxLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (progress != null) {
                Spacer(Modifier.size(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0f, 1f))
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(tint.copy(alpha = 0.55f)),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!footer.isNullOrBlank()) {
                    Text(
                        text = footer,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                // [T-banner-four-actions] 审批卡有四个选项（允许一次 / 10 分钟 /
                // 总是允许 / 拒绝）。原来的单行 Row 会把最后一个按钮挤出卡片，
                // 「拒绝」直接看不见 —— FlowRow 让按钮换行，顺序与选项一致。
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    actions.forEach { action ->
                        if (action.primary) {
                            Button(
                                onClick = action.onClick,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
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
                                Text(action.label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            }
                        } else {
                            TextButton(
                                onClick = action.onClick,
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text(
                                    action.label,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    color = if (action.destructive) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
