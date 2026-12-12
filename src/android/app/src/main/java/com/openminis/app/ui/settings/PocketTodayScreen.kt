package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.logging.AppLogger
import com.openminis.app.pocketagent.PocketTodayCard
import com.openminis.app.pocketagent.PocketTodayEntry
import com.openminis.app.pocketagent.PocketTodayHidden
import com.openminis.app.ui.theme.ChatColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pocketagent.auth.ChainVerification

/**
 * 今日卡：把账本翻译成用户能看懂的一屏。
 *
 * 账本本身是对的，问题在于只有写它的人读得懂：`approvalRef=user-confirm:once:
 * add_to_cart`、`result=OK selected=…` 回答的是"谁批的、做了什么"，回答不了
 * 用户真正会问的两句话——**今天它替我做了什么？我能不能收回来？**
 *
 * 这一屏只做翻译，不新增任何判定：
 *  - 数字来自账本（次数、成败、链校验）；
 *  - 金额与商品名来自设备侧写下的执行证据，取不到就不显示，不猜；
 *  - 「撤销」只在契约声明了撤销方式时出现，点了给具体做法，
 *    不给"已撤销"这种账本兑现不了的承诺。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PocketTodayScreen(onBack: () -> Unit = {}, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var card by remember { mutableStateOf<PocketTodayCard?>(null) }
    var chain by remember { mutableStateOf<ChainVerification?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var undoFor by remember { mutableStateOf<PocketTodayEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var hiddenCount by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        loading = true
        error = null
        try {
            val loaded = withContext(Dispatchers.IO) { PocketTodayCard.load(context) }
            card = loaded.first
            chain = loaded.second
            hiddenCount = withContext(Dispatchers.IO) { PocketTodayHidden.load(context).size }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (problem: Exception) {
            AppLogger.warning(TAG, "today card failed: ${problem.javaClass.simpleName}: ${problem.message}")
            error = problem.message ?: problem.javaClass.simpleName
        } finally {
            loading = false
        }
    }

    Scaffold(
        modifier = modifier,
        containerColor = ChatColors.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "今天",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = ChatColors.primaryText,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = ChatColors.primaryText,
                        )
                    }
                },
                actions = {
                    if ((card?.entries?.size ?: 0) > 0) {
                        TextButton(onClick = { confirmClear = true }) {
                            Text("清理", fontSize = 13.sp, color = ChatColors.secondaryText)
                        }
                    } else if (hiddenCount > 0) {
                        // 清空之后必须留一条回来的路，否则"只是移出列表"
                        // 和"删掉了"对用户来说没有区别。
                        TextButton(onClick = {
                            PocketTodayHidden.restoreAll(context)
                            reload++
                        }) {
                            Text("恢复 $hiddenCount 条", fontSize = 13.sp, color = ChatColors.secondaryText)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = ChatColors.background),
            )
        },
    ) { insets ->
        Box(modifier = Modifier.fillMaxSize().padding(insets)) {
            when {
                loading -> LoadingState()
                error != null -> ErrorState(error.orEmpty())
                card != null -> TodayContent(
                    card = card!!,
                    chain = chain,
                    onUndo = { undoFor = it },
                    onRemove = { entry ->
                        PocketTodayHidden.hide(context, entry.key)
                        reload++
                    },
                )
                else -> LoadingState()
            }
        }
    }

    if (confirmClear) {
        val count = card?.entries?.size ?: 0
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = ChatColors.secondaryBg,
            title = { Text("清理这 $count 条？", color = ChatColors.primaryText) },
            text = {
                Text(
                    "它们会从这个列表里移走，账本本身不会被删除 —— 记录还在设置 › 日志 › 能力审计里，" +
                        "也还能重新显示出来。删掉证据的话，这张卡片就没有意义了。",
                    color = ChatColors.secondaryText,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    PocketTodayHidden.hideAll(context, card?.entries?.map { it.key }.orEmpty())
                    reload++
                }) { Text("移出列表") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }

    undoFor?.let { entry ->
        AlertDialog(
            onDismissRequest = { undoFor = null },
            containerColor = ChatColors.secondaryBg,
            title = { Text("怎么收回这一步", color = ChatColors.primaryText) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(entry.summary, color = ChatColors.primaryText, fontSize = 14.sp)
                    Text(
                        entry.undoSteps ?: "这份契约没有声明撤销方式，只能到目标 App 里手工处理。",
                        color = ChatColors.secondaryText,
                        fontSize = 13.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    undoFor = null
                    PocketTodayCard.openTarget(context, entry)
                }) { Text("打开目标 App") }
            },
            dismissButton = {
                TextButton(onClick = { undoFor = null }) { Text("知道了") }
            },
        )
    }
}

@Composable
private fun LoadingState() {
    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = ChatColors.secondaryText, strokeWidth = 2.dp)
        Text("正在读今天的记录", color = ChatColors.secondaryText, fontSize = 13.sp)
    }
}

@Composable
private fun ErrorState(message: String) {
    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            "读不到今天的记录",
            color = ChatColors.primaryText,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(message, color = ChatColors.secondaryText, fontSize = 12.sp)
    }
}

@Composable
private fun TodayContent(
    card: PocketTodayCard,
    chain: ChainVerification?,
    onUndo: (PocketTodayEntry) -> Unit,
    onRemove: (PocketTodayEntry) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { SummaryCard(card = card, chain = chain) }

        if (card.entries.isEmpty()) {
            item { EmptyState(cleared = card.hiddenCount > 0) }
        } else {
            item {
                Text(
                    "改动记录",
                    color = ChatColors.tertiaryText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                )
            }
            items(card.entries, key = { it.key }) { entry ->
                EntryCard(entry = entry, onUndo = onUndo, onRemove = onRemove)
            }
        }
    }
}

@Composable
private fun SummaryCard(card: PocketTodayCard, chain: ChainVerification?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(ChatColors.secondaryBg)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatBlock(value = card.totalTasks.toString(), unit = "件事", label = "今天替你办了")
            Box(
                modifier = Modifier
                    .padding(horizontal = 18.dp)
                    .width(1.dp)
                    .height(34.dp)
                    .background(ChatColors.separator.copy(alpha = 0.25f)),
            )
            StatBlock(
                value = card.writeCount.toString(),
                unit = "次改动",
                label = "动了你的账号",
            )
        }
        if (card.writeCount > 0) {
            Text(
                "每一次改动都记在下面：改了什么、前后差多少、怎么收回。",
                color = ChatColors.secondaryText,
                fontSize = 12.sp,
            )
        }
        if (chain != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (chain.ok) SUCCESS else MaterialTheme.colorScheme.error),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    if (chain.ok) "账本自检通过 · 记录首尾相接，没有缺页或被改过"
                    else "账本自检失败 · 第 ${chain.brokenSeq ?: "?"} 条对不上",
                    color = if (chain.ok) ChatColors.tertiaryText else MaterialTheme.colorScheme.error,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun StatBlock(value: String, unit: String, label: String) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                fontSize = 26.sp,
                fontWeight = FontWeight.SemiBold,
                color = ChatColors.primaryText,
            )
            Spacer(Modifier.width(4.dp))
            Text(
                unit,
                fontSize = 12.sp,
                color = ChatColors.secondaryText,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Text(label, fontSize = 11.sp, color = ChatColors.tertiaryText)
    }
}

@Composable
private fun EmptyState(cleared: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(ChatColors.secondaryBg)
            .padding(horizontal = 20.dp, vertical = 26.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "今天还没替你办过事",
            color = ChatColors.primaryText,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
        )
        Text(
            if (cleared) "账本里的记录还在，点右上角可以恢复。"
            else "直接在对话里说一句就行，比如\n「帮我加一瓶可乐到美团外卖购物车」",
            color = ChatColors.secondaryText,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            lineHeight = 18.sp,
        )
    }
}

@Composable
private fun EntryCard(
    entry: PocketTodayEntry,
    onUndo: (PocketTodayEntry) -> Unit,
    onRemove: (PocketTodayEntry) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ChatColors.secondaryBg)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (entry.failed) MaterialTheme.colorScheme.error else SUCCESS),
            )
            Spacer(Modifier.width(9.dp))
            Text(
                entry.title,
                modifier = Modifier.weight(1f),
                color = ChatColors.primaryText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
            Text(entry.timeText, color = ChatColors.tertiaryText, fontSize = 11.sp)
        }

        if (entry.failed) {
            Text(
                entry.failureText ?: "这次没成，目标 App 没有被改动。",
                color = MaterialTheme.colorScheme.error.copy(alpha = 0.9f),
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
        } else {
            entry.product?.let {
                Text(
                    it,
                    color = ChatColors.secondaryText,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 17.sp,
                )
            }
            if (entry.beforeText != null && entry.afterText != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AmountPill(text = entry.beforeText, emphasized = false)
                    Text(
                        "→",
                        modifier = Modifier.padding(horizontal = 8.dp),
                        color = ChatColors.tertiaryText,
                        fontSize = 13.sp,
                    )
                    AmountPill(text = entry.afterText, emphasized = true)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (entry.canUndo) {
                // 用 Text + clickable 而不是 TextButton：TextButton 自带 48dp
                // 最小高度，一条两行文字的卡片会被撑出一大块空白。
                Text(
                    "撤销这一步",
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .border(1.dp, ChatColors.separator.copy(alpha = 0.3f), RoundedCornerShape(9.dp))
                        .background(ChatColors.background.copy(alpha = 0.35f))
                        .clickable { onUndo(entry) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    fontSize = 12.sp,
                    color = ChatColors.primaryText,
                )
                Spacer(Modifier.width(12.dp))
            }
            Text(
                "移除",
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onRemove(entry) }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                fontSize = 12.sp,
                color = ChatColors.tertiaryText,
            )
        }
    }
}

@Composable
private fun AmountPill(text: String, emphasized: Boolean) {
    Text(
        text,
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(
                if (emphasized) ChatColors.background.copy(alpha = 0.55f)
                else ChatColors.background.copy(alpha = 0.25f),
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
        color = if (emphasized) ChatColors.primaryText else ChatColors.tertiaryText,
        fontSize = if (emphasized) 14.sp else 12.sp,
        fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal,
    )
}

private val SUCCESS = Color(0xFF34C759)
private const val TAG = "PocketToday"
