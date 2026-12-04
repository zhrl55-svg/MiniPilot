package com.openminis.app.data

import com.openminis.app.tools.TranslateLanguage

/**
 * [T-translate-text-path] 翻译目标语言的唯一真相。
 *
 * 语音路径（WakeWordService）与聊天页文本路径（ChatViewModel）必须看到
 * 同一个目标语言：用户在语音里说「翻成日语」，随后在输入框打字发送，得到
 * 的译文也必须是日语。此前目标语言是 WakeWordService 的私有字段，文本
 * 路径根本读不到，两条路各说各话。
 *
 * 与 [ChatModeStore] 同级：进程级、不落库。目标语言是「当前这一次翻译会话
 * 的临时选择」，随会话模式存在；重新进入翻译模式时由调用方 [reset] 回
 * 自动方向，和语音口令进入翻译模式时的行为一致。
 */
object TranslateTargetStore {

    @Volatile
    private var value: String = TranslateLanguage.DEFAULT

    /** 当前目标语言：`auto` 或 [TranslateLanguage.SUPPORTED] 中的短码。 */
    fun current(): String = value

    /** 语音口令切换目标语言时写入；文本路径只读。 */
    fun set(target: String) {
        value = target
    }

    /** 重新进入翻译模式时回到 auto（中文→英文、英文→中文）。 */
    fun reset() {
        value = TranslateLanguage.DEFAULT
    }
}
