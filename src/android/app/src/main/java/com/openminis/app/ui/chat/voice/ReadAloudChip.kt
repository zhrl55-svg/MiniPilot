package com.openminis.app.ui.chat.voice

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.text.font.FontWeight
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
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { VoiceOutputState.init(context) }

    val enabled by VoiceOutputState.isEnabled.collectAsState()
    val muted by VoiceOutputState.isMuted.collectAsState()
    val speed by VoiceOutputState.speed.collectAsState()
    val speaking by VoiceOutputState.isSpeaking.collectAsState()
    val synthesizing by VoiceOutputState.isSynthesizing.collectAsState()
    val volume by VoiceOutputState.volume.collectAsState()
    val modelLabel by VoiceOutputState.activeModelLabel.collectAsState()
    val systemVoiceLabel by VoiceOutputState.systemVoiceLabel.collectAsState()

    // 只要开着朗读、或正在播放/合成，就高亮，让“当前会不会读”一眼可见。
    val active = enabled || speaking || synthesizing
    val accent = if (active) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.onSurfaceVariant

    var showControls by remember { mutableStateOf(false) }
    var showVolume by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }

    Box {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(ChatColors.inputIconBg)
                .border(
                    0.5.dp,
                    if (active) MaterialTheme.colorScheme.primary else ChatColors.inputIconBorder,
                    RoundedCornerShape(10.dp),
                )
                .combinedClickable(
                    onClick = { VoiceOutputState.setEnabled(!enabled) },
                    onLongClick = { showControls = true },
                )
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .semantics { contentDescription = "朗读" },
        ) {
            Icon(
                if (muted && active) {
                    Icons.AutoMirrored.Filled.VolumeOff
                } else {
                    Icons.AutoMirrored.Filled.VolumeUp
                },
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "朗读",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = accent,
            )
            // 语速 >1× 时把档位显示出来（原悬浮胶囊的速度徽标）。
            if (active && speed > 1.0f) {
                Spacer(Modifier.width(4.dp))
                Text(
                    VoiceOutputState.speedLabel(speed),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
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
