package com.openminis.app.ui.chat.voice

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.MinisApp
import com.openminis.app.R
import com.openminis.app.icons.automirrored.filled.VolumeOff
import com.openminis.app.icons.automirrored.filled.VolumeUp
import com.openminis.app.speech.VoiceOutputState
import com.openminis.app.ui.components.rememberReopenOnResume
import com.openminis.app.ui.theme.ChatColors

/**
 * [T-readaloud-relocate] 常驻的“回复自动朗读”入口。
 *
 * 历史：朗读入口原本是一个位于聊天区右下角、可拖动的悬浮胶囊
 * ([SpeechPlayerCapsule])。用户反馈“我这里没有按钮 / 不想要这个悬浮球”，
 * 所以把入口改成这个常驻 chip，紧挨在输入框按钮行的「助手 / 闲聊 / 翻译」
 * 模式切换按钮旁边（ChatScreen 的 composer row）。
 *
 * 交互：
 *  • 单击 → 开 / 关自动朗读（[VoiceOutputState.setEnabled]，即 voice_prefs
 *    的 readReplies；关闭时会调用 activePlayer.stop() 立即停止当前播报）。
 *    按钮是 38.dp 圆形，与旁边的 + / 圆形按钮同款：播报开启时显示小喇叭
 *    (VolumeUp)，关闭/不播报时显示带斜杠的小喇叭 (VolumeOff)。
 *  • 长按 → 打开高级控制浮层，复用原来的 [ExpandedCapsule] + [VolumeBar]，
 *    保持原有的语速循环、音量 0–200 %、静音、音色/模型切换、关闭。
 *
 * 朗读既有行为（开/关状态、语速、音量、点击停止/静音、状态持久化）全部
 * 沿用 [VoiceOutputState]，本 chip 只是把入口从悬浮胶囊挪到了常驻位置。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ReadAloudChip(
    /** [T-android-picker-provider-edit] 从音色选择器打开 provider 设置；null 隐藏按钮。 */
    onEditProvider: ((instanceId: String) -> Unit)? = null,
    /** [T-readaloud-per-session] 当前会话，用于按会话开关；null 退回全局开关。 */
    sessionId: String? = null,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { VoiceOutputState.init(context) }

    val enabled by VoiceOutputState.isEnabled.collectAsState()
    // 这两张名单变化时本组件需要重组，才能在图标与菜单上反映“本会话”状态。
    val allowSet by VoiceOutputState.sessionAllow.collectAsState()
    val denySet by VoiceOutputState.sessionDeny.collectAsState()
    val muted by VoiceOutputState.isMuted.collectAsState()
    val speed by VoiceOutputState.speed.collectAsState()
    val speaking by VoiceOutputState.isSpeaking.collectAsState()
    val synthesizing by VoiceOutputState.isSynthesizing.collectAsState()
    val volume by VoiceOutputState.volume.collectAsState()
    val modelLabel by VoiceOutputState.activeModelLabel.collectAsState()
    val systemVoiceLabel by VoiceOutputState.systemVoiceLabel.collectAsState()

    // [T-readaloud-per-session] 本会话实际会不会读：全局开关 + 本会话覆盖。
    // 读 allowSet/denySet 也是重组依赖——名单一变图标就要跟着变。
    val sessionOn = sessionId != null && allowSet.contains(sessionId)
    val sessionOff = sessionId != null && denySet.contains(sessionId)
    val audibleHere = when {
        sessionOff -> false
        sessionOn -> true
        else -> enabled
    }
    // 只要本会话会读、或正在播放/合成，就高亮，让“当前会不会读”一眼可见。
    val active = audibleHere || speaking || synthesizing
    val accent = if (active) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.onSurfaceVariant

    var showControls by remember { mutableStateOf(false) }
    var showVolume by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }

    Box {
        // 圆形按钮，与输入框旁的 + / 圆形按钮同尺寸（38.dp）。
        // 播报开启/进行中 → 小喇叭；关闭/不播报 → 带斜杠的小喇叭。
        Box(
            modifier = Modifier
                .size(38.dp)
                .background(ChatColors.inputIconBg, CircleShape)
                .border(
                    0.5.dp,
                    if (active) MaterialTheme.colorScheme.primary else ChatColors.inputIconBorder,
                    CircleShape,
                )
                .clip(CircleShape)
                .combinedClickable(
                    onClick = {
                        // [T-readaloud-per-session] 有会话归属时只翻本会话，
                        // 不把别的会话一起打开/关掉。
                        if (sessionId != null) VoiceOutputState.toggleForSession(sessionId)
                        else VoiceOutputState.setEnabled(!enabled)
                    },
                    onLongClick = { showControls = true },
                )
                .semantics { contentDescription = "朗读" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (active && !muted) {
                    Icons.AutoMirrored.Filled.VolumeUp
                } else {
                    Icons.AutoMirrored.Filled.VolumeOff
                },
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(20.dp),
            )
        }

        DropdownMenu(
            expanded = showControls,
            onDismissRequest = {
                showControls = false
                showVolume = false
            },
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalAlignment = Alignment.End,
            ) {
                // [T-readaloud-per-session] 三态：跟随全局 → 始终朗读 → 始终不读。
                // 点击不关闭菜单，方便连续切换并立即看到当前状态。
                if (sessionId != null) {
                    val modeLabel = when {
                        sessionOn -> "本会话：始终朗读"
                        sessionOff -> "本会话：始终不朗读"
                        else -> "本会话：跟随全局"
                    }
                    DropdownMenuItem(
                        text = { Text(modeLabel, fontSize = 13.sp) },
                        onClick = { VoiceOutputState.cycleSessionMode(sessionId) },
                    )
                    // 有任意会话自定义时才显示；一键把所有会话恢复成「跟随全局」。
                    if (allowSet.isNotEmpty() || denySet.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text("清除所有会话设置", fontSize = 13.sp) },
                            onClick = { VoiceOutputState.clearAllSessionOverrides() },
                        )
                    }
                }
                if (showVolume) {
                    VolumeBar(
                        volume = volume,
                        muted = muted,
                        width = 260.dp,
                        onMuteToggle = { VoiceOutputState.setMuted(!muted) },
                        onVolumeChange = { VoiceOutputState.setVolume(it, persist = false) },
                        onVolumeChangeFinished = { VoiceOutputState.persistVolume() },
                    )
                    Spacer(Modifier.size(8.dp))
                }
                ExpandedCapsule(
                    muted = muted,
                    synthesizing = synthesizing,
                    speed = speed,
                    volumeOpen = showVolume,
                    modelLabel = modelLabel
                        ?: systemVoiceLabel
                        ?: stringResource(R.string.tts_capsule_system_engine),
                    onSpeakerTap = { showVolume = !showVolume },
                    onModelTap = {
                        showControls = false
                        showPicker = true
                    },
                    onSpeedTap = { VoiceOutputState.nextSpeed() },
                    onClose = {
                        VoiceOutputState.setEnabled(false)
                        showControls = false
                    },
                )
            }
        }
    }

    val reopenPickerOnResume = rememberReopenOnResume { showPicker = true }
    if (showPicker) {
        val repo = (LocalContext.current.applicationContext as? MinisApp)?.providerRepository
        if (repo != null) {
            VoiceOutputPickerSheet(
                providerRepository = repo,
                onDismiss = { showPicker = false },
                onEditProvider = onEditProvider?.let { open ->
                    { id: String ->
                        showPicker = false
                        reopenPickerOnResume()
                        open(id)
                    }
                },
            )
        }
    }
}
