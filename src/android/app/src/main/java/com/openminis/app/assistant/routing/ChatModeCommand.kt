package com.openminis.app.assistant.routing

import com.openminis.app.data.model.ChatMode

/**
 * [T-android-chat-mode] 语音/文字里的模式口令。
 *
 * 只认整句（允许尾部标点与「吧/啊/呀/哈」这类语气词），避免把普通聊天
 * 里顺口提到的「聊聊」当成切换指令。口令命中后不进模型、不产生一轮
 * 对话，直接在客户端切换模式并给一句提示。
 *
 * 这是语音场景的主通道：确定性、零延迟、零 token。模型自己的
 * `switch_mode` 工具只是兜底（见 ChatMode 的文档）。
 */
object ChatModeCommand {

    private val TO_CHAT = listOf(
        "进入闲聊", "闲聊模式", "切换到闲聊", "切到闲聊", "开始闲聊",
        "随便聊聊", "陪我聊聊", "陪我聊一会", "陪我聊一会儿",
        "和我聊聊", "跟我聊聊", "聊天模式",
        // [T-chat-mode-anywhere] More natural phrasings, still exact-match
        // (after trailing particles) so an incidental mention never switches.
        "咱们聊聊", "我们聊聊", "陪我聊天", "跟我聊天", "和我聊天",
        "聊聊天", "闲聊一会", "闲聊一会儿", "随便聊", "想聊聊",
        "进入聊天",
    )

    // [T-voice-translate-strict] User decision: a mode switch phrase must
    // contain the CONTIGUOUS four characters 翻译模式. "开始翻译" / "实时翻译"
    // / "进入同传" and bare English "translate mode" no longer switch.
    private val TO_TRANSLATE = listOf(
        "进入翻译模式", "翻译模式", "切换到翻译模式", "切到翻译模式",
        "打开翻译模式", "开启翻译模式", "开始翻译模式",
    )

    private val TO_ASSISTANT = listOf(
        "切回助手", "回到助手", "退出闲聊", "结束闲聊", "助手模式",
        "切换到助手", "切到助手", "回到助理", "切回助理",
        // [T-chat-mode-anywhere] "stop chatting, do real work" phrasings.
        "不聊了", "不闲聊了", "别聊了", "开始干活", "开始工作",
        "干正事", "办正事", "切回工作", "进入工作模式",
        "退出聊天", "结束聊天", "帮我干活",
        // [T-voice-translate-strict] Leaving translation ALSO requires the
        // contiguous 翻译模式 four characters. Bare "退出翻译" and the general
        // "切回助手" phrases below do not leave TRANSLATE mode (see
        // isLeaveTranslateCommand — that decision is intentionally separate).
        "退出翻译模式", "关闭翻译模式", "结束翻译模式", "停止翻译模式",
        "切回助手模式", "回到助手模式",
    )

    /**
     * [T-voice-translate-strict] Only these phrases leave translation mode.
     *
     * Kept separate from [TO_ASSISTANT]: phrases such as "退出闲聊" or
     * "切回助手" must NOT kick the user out of a translation conversation —
     * in that mode they are ordinary text to translate.
     */
    fun isLeaveTranslateCommand(text: String): Boolean {
        val normalized = text.trim().trimEnd(*TRAILING).trim()
        return normalized in setOf(
            "退出翻译模式", "关闭翻译模式", "结束翻译模式", "停止翻译模式",
        )
    }

    /** 尾部语气词与标点：识别结果常带，去掉后再做整句比较。 */
    private val TRAILING = charArrayOf(
        '。', '！', '!', '.', '，', ',', '、', ' ', '\t', '\n',
        '～', '~', '…',
        '吧', '啊', '呀', '哈', '呢', '哦', '噢', '嘛',
    )

    /** @return 目标模式；不是口令时返回 null。 */
    fun parse(text: String): ChatMode? {
        val normalized = text.trim().trimEnd(*TRAILING).trim()
        if (normalized.isEmpty()) return null
        return when {
            TO_CHAT.any { normalized.equals(it, ignoreCase = true) } -> ChatMode.CHAT
            TO_TRANSLATE.any { normalized.equals(it, ignoreCase = true) } -> ChatMode.TRANSLATE
            TO_ASSISTANT.any { normalized.equals(it, ignoreCase = true) } -> ChatMode.ASSISTANT
            else -> null
        }
    }
}
