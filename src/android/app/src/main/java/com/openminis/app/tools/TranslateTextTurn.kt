package com.openminis.app.tools

/**
 * [T-translate-text-path] 聊天页文本路径的翻译计划（纯函数，便于单测）。
 *
 * 与语音路径的区别只有一处，且是刻意保留的：**文本正文不参与目标语言
 * 解析**。语音路径用 [TranslateLanguage.parseTarget] 把「翻成日语」这类
 * 口令解析成目标语言，但它会把「帮我把这句话翻成英文」误判为切语言（已知
 * 残留缺陷）。打字时用户输入的就是要翻译的内容，若再做同样解析，用户想翻
 * 的那句话本身会被吃掉。所以这里只沿用会话已经选定的目标语言；auto 模式
 * 按字形逐句判方向。
 */
object TranslateTextTurn {

    data class Plan(
        /** 解析后的目标语言，永远不是 AUTO。 */
        val target: String,
        /** 用户气泡：原文 + 源语标签。 */
        val userText: String,
        /** 助手气泡前缀，译文拼在其后。 */
        val assistantPrefix: String,
    ) {
        fun assistantText(translation: String): String = assistantPrefix + translation
    }

    /**
     * @param text 用户输入的正文（已 trim）。
     * @param sessionTarget 会话当前目标语言（[TranslateTargetStore] 的值）。
     */
    fun plan(text: String, sessionTarget: String): Plan {
        val target = if (sessionTarget == TranslateLanguage.AUTO) {
            TranslateLanguage.autoTargetFor(text)
        } else {
            sessionTarget
        }
        return Plan(
            target = target,
            userText = "原文（${TranslateLanguage.sourceLabel(text)}）：$text",
            assistantPrefix = "译文（${TranslateLanguage.display(target)}）：",
        )
    }
}
