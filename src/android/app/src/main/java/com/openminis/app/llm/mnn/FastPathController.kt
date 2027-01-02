package com.openminis.app.llm.mnn

import com.openminis.app.assistant.routing.AssistantRouteMatcher
import com.openminis.app.assistant.routing.RouteMatch

/**
 * [m-20270102-003] P0-1：不对称置信门 + 有序规则表。
 *
 * ## 来源
 * 借鉴 Drexcules 控制器（`runtime.py` 的 `step()` / `carry_on()`，`decisions.py`
 * 的 `threshold_choice`）的形状，按 MiniPilot 端侧快路径裁剪：快路径是**单步**
 * 的，没有「报 done」这个出口 —— 步数预算（`AgentLoopLimits.MAX_AGENT_TURNS`）
 * 与云端主链路的 done 门（[com.openminis.app.agent.DoneGate]，规则 R4）留在主
 * 链路侧，快路径入口只保留真正适用的三条规则（R1–R3）。
 *
 * ## 不对称置信门
 * Drexcules：「停下来要高置信，继续干活不用高置信。」
 * - **低门** [GATE_LOW] = 50（沿用 [AssistantRouteMatcher.MIN_SCORE]，不改既有
 *   路由行为）：路由分 >= 50 才「允许继续本地」。
 * - **高门** [GATE_HIGH] = 85：**结束本地尝试 / 回退云端**前要求的置信度。
 *   - 50 <= score < 85（软门放行，[Gate.SOFT]）：允许本地执行，但这是低置信判断；
 *     抽参失败时不能就此推给云端，先 carry_on —— 换一招（[FailureRoute.CARRY_ON_SWITCH]：
 *     次优路由换个工具再试一次），仍不行才回退云端并标 `fallback=true`。
 *   - score >= 85（[Gate.HIGH]）：规则非常确信这个工具就是用户要的；抽参失败时
 *     本地确实填不出来，直接回退云端（`fallback=true`）。
 *   - score < 50（[Gate.HARD_REJECT]）：硬门拒绝，不本地执行。
 *
 * ### 为什么高门初值是 85（不是照抄 Drexcules 的 0.9 / 0.5）
 * Drexcules 的概率在 0–1 之间；本仓路由分是关键词/模式加权和：
 * `40 + Σ(8 + min(关键词长度, 12)) + 18×模式数 + 6×allKeywords命中数`。
 * 手机端侧最常见的命令句（「运行 ls -la」「读一下 /tmp/a.txt」「记住我喜欢喝咖啡」）
 * 只命中一个 2–3 字关键词，得分落在 50–51；带一个模式或多关键词的句子落在
 * 60–80；只有多关键词 + 模式同时命中的强指令才到 85 以上（如「今天有什么科技新闻」
 * = 40 + 10 + 12 + 18 = 80 仍属软门；「帮我看看今天的科技新闻」类多词多模式才过线）。
 * 所以 85 的含义是「规则里至少两条独立证据同时指向这个工具」。**这是初值**，
 * 真机 trace 采到分布后重调；调整只改本常量，规则表与测试跟着走。
 *
 * ## 有序规则表（编号与 Drexcules `step()` 对应）
 * - **R1 失败后下一轮只留重试 / 换招 / 问云端**：抽参或提案校验失败后不直接判
 *   Cloud；软门下先换招（[findAlternate]），高门或换招无效才回退云端。
 * - **R2 盲区 / stall → 截图通道或停**：a11y 重放前查最近屏幕健康状态
 *   （[com.openminis.app.sandbox.offload.A11yScreenHealth]）；BLIND → 转截图通道
 *   （本路径回退云端，由云端走 `ui screenshot`）；STALLED → 停（不再重放）。
 * - **R3 执行前复核最新用户消息**：执行本地动作前若用户又发了新消息，旧决策不
 *   立即执行，先把新消息排到前面处理，旧指令回到队尾随后再执行。
 * - **R4 云端主链路 done 门**：在 `runAgentLoop` 侧实现，见
 *   [com.openminis.app.agent.DoneGate]；上一批工具失败后，模型只回一句「done /
 *   完成」不能结束本轮，注入一次提醒。
 */
object FastPathController {

    /** 低门（软门）：继续本地执行的最低路由分。沿用既有 MIN_SCORE。 */
    const val GATE_LOW: Int = AssistantRouteMatcher.MIN_SCORE

    /** 高门（硬门）：结束本地尝试 / 回退云端前要求的置信度。初值 85，手机场景重调（依据见类注释）。 */
    const val GATE_HIGH: Int = 85

    /** 路由分档。 */
    enum class Gate {
        /** score >= GATE_HIGH：高置信，抽参失败时可直接回退云端。 */
        HIGH,

        /** GATE_LOW <= score < GATE_HIGH：软门放行；失败时先换招（carry_on）。 */
        SOFT,

        /** score < GATE_LOW：硬门拒绝，不本地执行。 */
        HARD_REJECT,
    }

    /** 本地尝试失败后的去向（R1 的表达）。 */
    enum class FailureRoute {
        /** 先换一招（次优路由 + 工具表里可抽参的工具），仍失败才回退云端。 */
        CARRY_ON_SWITCH,

        /** 回退云端（硬门拒 / 高置信路由仍失败 / 没有可换的招）。 */
        FALLBACK_CLOUD,
    }

    /** 有序规则表（编号与 Drexcules `step()` 对应；命中时 trace 打 `rule[R1 …]`）。 */
    enum class Rule(val id: String, val title: String) {
        R1_FAILURE_NEXT("R1", "失败后下一轮只留重试/换招/问云端"),
        R2_BLIND_OR_STALL("R2", "盲区/stall→截图通道或停"),
        R3_RECHECK_LATEST("R3", "执行前复核最新用户消息"),
        R4_DONE_GATE("R4", "云端主链路done门"),
    }

    fun gateFor(routeScore: Int): Gate = when {
        routeScore >= GATE_HIGH -> Gate.HIGH
        routeScore >= GATE_LOW -> Gate.SOFT
        else -> Gate.HARD_REJECT
    }

    /**
     * R1：失败（抽参失败 / 提案 held / 安全校验拒绝）后往哪走。
     * 只有「软门放行」且「确实有可换的招」时才 carry_on；其余一律回退云端。
     */
    fun failureRoute(routeScore: Int, hasAlternate: Boolean): FailureRoute =
        if (gateFor(routeScore) == Gate.SOFT && hasAlternate) FailureRoute.CARRY_ON_SWITCH
        else FailureRoute.FALLBACK_CLOUD

    /**
     * R1 换招：从 ranked 里挑下一条「过软门、能力不同、工具表里有定义」的路由。
     * 只换一次，按排名顺序取第一条可用的。
     */
    fun <T : Any> findAlternate(
        ranked: List<RouteMatch>,
        triedCapabilities: Set<String>,
        toolFor: (String) -> T?,
    ): Pair<RouteMatch, T>? {
        for (m in ranked) {
            if (m.score < GATE_LOW) continue
            val capability = m.route.capability
            if (capability.isBlank() || capability in triedCapabilities) continue
            val tool = toolFor(capability) ?: continue
            return m to tool
        }
        return null
    }

    /**
     * R3：排队等待处理的新用户消息数 > 0 → 旧决策先让路。
     * 「新用户消息」= 队列里非定时任务火苗的条目（界面手打的 USER 跟进 +
     * RPC/CLI 转发的 PROGRAMMATIC 消息；定时火苗是系统节拍，不算）。
     */
    fun shouldDeferForNewerUserMessage(queuedUserMessages: Int): Boolean = queuedUserMessages > 0

    // ── trace 文本（测试钉住格式，真机日志靠它区分走了哪一档 / 哪条规则） ──

    fun gateName(gate: Gate): String = when (gate) {
        Gate.HIGH -> "high"
        Gate.SOFT -> "soft"
        Gate.HARD_REJECT -> "hard-reject"
    }

    /** 路由阶段的两档门记录：分数 + 档位。 */
    fun routeTrace(routeScore: Int, prefix: String = "gate: route"): String {
        val gate = gateFor(routeScore)
        val verdict = when (gate) {
            Gate.HIGH -> "continue-local(high-confidence)"
            Gate.SOFT -> "soft-allow(continue-local)"
            Gate.HARD_REJECT -> "hard-reject(cloud)"
        }
        return "$prefix score=$routeScore low=$GATE_LOW high=$GATE_HIGH gate=${gateName(gate)} -> $verdict"
    }

    /** 失败阶段的两档门记录：分数 + 换招/回退 + fallback 标记。 */
    fun failureTrace(
        routeScore: Int,
        route: FailureRoute,
        reason: String,
        hasAlternate: Boolean,
    ): String {
        val fallback = route == FailureRoute.FALLBACK_CLOUD
        return "gate: failure score=$routeScore low=$GATE_LOW high=$GATE_HIGH " +
            "gate=${gateName(gateFor(routeScore))} hasAlternate=$hasAlternate " +
            "route=$route fallback=$fallback reason=$reason"
    }

    /** 规则命中记录：`rule[R1 failure-next]: …`，能直接看出命中的规则序号。 */
    fun ruleTrace(rule: Rule, detail: String): String = "rule[${rule.id} ${ruleTitle(rule)}]: $detail"

    fun ruleHit(rule: Rule): String = "${rule.id}:${ruleTitle(rule)}"

    fun ruleTitle(rule: Rule): String = when (rule) {
        Rule.R1_FAILURE_NEXT -> "failure-next"
        Rule.R2_BLIND_OR_STALL -> "blind-or-stall"
        Rule.R3_RECHECK_LATEST -> "recheck-latest"
        Rule.R4_DONE_GATE -> "done-gate"
    }
}
