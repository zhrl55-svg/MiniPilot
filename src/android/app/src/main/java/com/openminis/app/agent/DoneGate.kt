package com.openminis.app.agent

/**
 * [m-20270102-003] P0-1 R4：云端主链路的 done 门（Drexcules「失败后 allowed
 * 只剩干活动作，不给停的选项」）。
 *
 * 上一批工具调用失败后，模型如果只回一句「done / 完成 / 好了」就想收尾，
 * 本轮不得结束：`runAgentLoop` 注入一条 [REMINDER] 要求先处理失败（重试、
 * 换工具/换参数、或向用户说明失败原因），同一次失败只提醒一次
 * （[MAX_NUDGES]，避免死循环；第二次仍只回 done 就放行，交给正常收尾）。
 *
 * 纯函数，无 Android 依赖，单测见 `DoneGateTest`。
 */
object DoneGate {

    /** 每次失败后最多提醒多少次。 */
    const val MAX_NUDGES = 1

    /** 注入给模型的提醒（user 角色、system-reminder 包裹）。 */
    const val REMINDER =
        "<system-reminder>上一次工具调用失败了。不能只回复“完成/好了/done”就结束本轮：" +
            "请先处理失败原因——重试、换一个工具或参数，或者向用户明确说明失败原因和下一步。" +
            "只有真的处理完或说明清楚后才能结束。</system-reminder>"

    /**
     * 这句回复是不是「裸的完成确认」：去掉空白和标点后，整句只有 done / 完成 /
     * 好了 这类收尾词。空回复不算（空回合由 EmptyTurnRecovery 处理）。
     */
    fun isBareDone(text: String): Boolean {
        val normalized = text.trim().lowercase()
            .replace(Regex("""[\s，。.!！?？~～、:：;；'"“”‘’()（）\[\]【】]+"""), "")
        if (normalized.isEmpty()) return false
        return normalized in BARE_DONE
    }

    /** 是否该拦下本轮结束并注入提醒。 */
    fun shouldNudge(lastToolBatchFailed: Boolean, nudgesUsed: Int, turnText: String): Boolean =
        lastToolBatchFailed && nudgesUsed < MAX_NUDGES && isBareDone(turnText)

    private val BARE_DONE = setOf(
        "done", "ok", "okay", "finished", "complete", "completed", "alldone",
        "完成", "已完成", "好了", "好啦", "搞定", "搞定了", "结束", "已结束",
        "任务完成", "任务已完成", "完成啦", "全部完成", "处理完成", "已处理完成", "处理完了",
    )
}
