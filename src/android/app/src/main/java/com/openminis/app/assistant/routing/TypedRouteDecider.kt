package com.openminis.app.assistant.routing

import java.util.Locale

/**
 * [m-20270102-004] P1-1：有类型的两级路由（目的 → 动作）。
 *
 * ## 来源
 * 借鉴 Drexcules 的 typed question（`decisions.py` / `system1/protocol.py`）：
 * 先问**目的组**（gather / work / communicate / yield），再问组内**动作**；
 * 叶子概率 = 组概率 × 组内概率；缺失分支 fail closed（不猜）；最高概率低于
 * 阈值时走固定 fallback（云端），不采用（`threshold_choice`，`decisions.py:274`）。
 *
 * ## 本仓怎么算概率
 * 本仓没有 0.3B 的概率输出，[AssistantRouteMatcher.rank] 给的是关键词/模式
 * 加权分。这里只做归一化，不改打分公式、不改 MIN_SCORE：
 *
 * ```
 * 组原始分        = 组内全部命中路由的分数之和
 * P(目的)         = 组原始分 / 全部命中路由分数之和
 * P(动作 | 目的)  = 该动作分数 / 组原始分
 * P(叶子)         = P(目的) × P(动作 | 目的) = 该路由分数 / 总分
 * ```
 *
 * ## 目的组的类型
 * 由 [LocalCapabilityRegistry] 的元数据决定（不是按能力名硬编码）：
 * - [Purpose.GATHER]（查）：动作 `readOnly == true` 的只读能力（天气、新闻、
 *   行情、读文件、查记忆、设备状态…）。
 * - [Purpose.WORK]（做）：写/改状态能力（设闹钟、调音量、写文件、跑命令、
 *   打开应用、播放控制…）。
 * - [Purpose.ANSWER]（答）与 [Purpose.WAIT]（等）：本仓本地规则路由没有对应
 *   分支 —— 命中不了就 **fail closed** 回云端，绝不硬套到某个本地工具上。
 *
 * ## 缺失分支 fail closed
 * - `ranked` 为空 → `no-match`。
 * - 候选路由的 capability / action 不在注册表里（没有对应的本地分支），或
 *   目的组没有本地分支 → `missing-branch`。
 * - 候选分支一个都不剩 → `missing-branch`。
 * 以上都固定回退云端，不猜。
 *
 * ## 阈值（手机场景重调，不照抄 Drexcules 的 0.5/0.9/0.7/0.35）
 * 调参方法：拿 `DefaultAssistantRoutes.all` + 本仓 90+ 句语料
 * （`AssistantRouteCorpusTest` 里全部预期本地命中的句子）算出每句的叶子
 * 概率，按「本地预期句中最低叶子概率」与「跨目的歧义句的叶子概率」之间
 * 取整。依据见 [LEAF_THRESHOLD] 的注释与 `TypedRouteDeciderTest` 的校准用例。
 * 调整阈值只改 [LEAF_THRESHOLD]；分数公式和 MIN_SCORE 都不动。
 */
object TypedRouteDecider {

    /** 目的组。 */
    enum class Purpose(val wire: String) {
        /** 查：只读信息。 */
        GATHER("gather"),

        /** 做：改状态/执行动作。 */
        WORK("work"),

        /** 答：直接回答/闲聊 —— 本地无路由分支，fail closed → 云端。 */
        ANSWER("answer"),

        /** 等：等待/定时 —— 本地无路由分支，fail closed → 云端。 */
        WAIT("wait"),
    }

    /**
     * 本地规则路由实际实现了分支的目的组。`ANSWER` / `WAIT` 没有本地分支，
     * 任何落到它们上面的判断都必须回退云端（fail closed，不猜）。
     */
    val LOCAL_BRANCHES: Set<Purpose> = setOf(Purpose.GATHER, Purpose.WORK)

    /**
     * `threshold_choice` 阈值：最高叶子概率低于它就固定 fallback 云端。
     *
     * **手机场景调参依据**（2027-01-02，`DefaultAssistantRoutes.all` 全量 60 条
     * 默认路由 + `AssistantRouteCorpusTest` 121 条预期本地命中语料实测，见
     * `TypedRouteDeciderTest` 的校准用例）：
     * - 单一命中（最常见：「读一下 /tmp/a.txt」「把音量调到 30」「打开微信」）：
     *   唯一候选 → 叶子概率 = 1.00（121 条里 112 条是 1.00）。
     * - 两条路由同时命中、top 权重过半（「明天下午3点安排会议」70 vs 58 →
     *   0.547；「修改日程 项目评审」52 vs 50 → 0.510）：**全部 121 条本地语料
     *   最低叶子概率 = 0.5043**（「remind me every day to drink water」：
     *   scheduled_task/create 58 vs reminder/schedule 57），一条都不该回退。
     *   这些多是同目的组内近义路由（同一件事的不同说法），路由器既定排序
     *   （分数 → 优先级 → 最长关键词）已选出赢家。
     * - 多意图/复杂请求一次命中 3 条以上路由，top 权重被其余候选加起来反超：
     *   「明天下午3点安排会议，顺便提醒我带电脑」→ leaf 0.39；
     *   「帮我打开设置，然后播放音乐，再读一下 /tmp/a.txt」→ leaf 0.40；
     *   「帮我查天气和新闻，再放首歌」→ leaf 0.34；
     *   「把今天的会议安排发到远程电脑上并提醒我」→ leaf 0.35。
     *   这类句子本地单步工具只做得了其中一件，必须固定 fallback 云端按整句处理。
     * 取 [LEAF_THRESHOLD] = 0.50：**top 候选必须在全部命中权重里占到至少一半**
     * （恰好一半按 router 的确定性 tie-break 仍算本地），低于一半即判为歧义、
     * 回退云端。这是初值，真机 trace 采到分布后只改这一个常量。
     */
    const val LEAF_THRESHOLD: Double = 0.50

    /** 一个动作分支的归一化概率。 */
    data class ActionScore(
        val routeId: String,
        val capability: String,
        val action: String,
        val score: Int,
        /** P(动作 | 目的组)。 */
        val actionProbability: Double,
        /** P(目的组) × P(动作 | 目的组) = 该路由分数 / 总分。 */
        val leafProbability: Double,
    )

    /** 两级 typed 决策结果。 */
    data class TypedDecision(
        /** 胜出候选所在的目的组；无候选时为 null。 */
        val purpose: Purpose?,
        /** 胜出目的组的概率 P(目的)。 */
        val purposeProbability: Double,
        /** 各目的组的归一化概率（缺失组为 0）。 */
        val purposeScores: Map<Purpose, Double>,
        /** 胜出目的组内的动作候选（按分数降序）。 */
        val actions: List<ActionScore>,
        /** 叶子概率最高的动作；无候选时为 null。 */
        val top: ActionScore?,
        /** threshold_choice 使用的阈值。 */
        val threshold: Double,
        /** 是否固定 fallback 云端。 */
        val fallback: Boolean,
        /** fallback 原因：no-match / missing-branch / low-probability；非 fallback 为 null。 */
        val fallbackReason: String?,
    ) {
        /**
         * 真机 trace 一行，能直接看出决策类型、两级概率、阈值与原因。
         * 例（本地）：`typed: decision=local purpose=gather p=1.00 action=file_read/read
         * pAction=1.00 leaf=1.00 threshold=0.50 reason=ok`
         * 例（回退）：`typed: decision=cloud purpose=work p=0.48 action=... leaf=0.48
         * threshold=0.50 fallback=true reason=low-probability`
         */
        fun traceLine(): String {
            val p = fmt(purposeProbability)
            val act = top
            val actionPart = if (act != null) {
                "action=${act.capability}/${act.action} pAction=${fmt(act.actionProbability)} leaf=${fmt(act.leafProbability)}"
            } else {
                "action=- pAction=0.00 leaf=0.00"
            }
            val decision = if (fallback) "cloud" else "local"
            val reason = fallbackReason ?: "ok"
            return "typed: decision=$decision purpose=${purpose?.wire ?: "none"} p=$p $actionPart " +
                "threshold=${fmt(threshold)} fallback=$fallback reason=$reason"
        }

        /** 诊断 JSONL 用的结构化摘要（AssistantDiagnostics 落盘）。 */
        fun toJson(): org.json.JSONObject = org.json.JSONObject()
            .put("decision", if (fallback) "cloud" else "local")
            .put("purpose", purpose?.wire ?: org.json.JSONObject.NULL)
            .put("purposeP", purposeProbability)
            .put("action", top?.let { "${it.capability}/${it.action}" } ?: org.json.JSONObject.NULL)
            .put("actionP", top?.actionProbability ?: 0.0)
            .put("leafP", top?.leafProbability ?: 0.0)
            .put("threshold", threshold)
            .put("fallback", fallback)
            .also { o -> fallbackReason?.let { o.put("reason", it) } ?: o.put("reason", "ok") }

        private fun fmt(v: Double): String = String.format(Locale.US, "%.2f", v)
    }

    /**
     * 对 [AssistantRouteMatcher.rank] 的结果做两级 typed 决策。纯算术，无副作用。
     */
    fun decide(ranked: List<RouteMatch>): TypedDecision {
        if (ranked.isEmpty()) {
            return TypedDecision(
                purpose = null,
                purposeProbability = 0.0,
                purposeScores = Purpose.values().associateWith { 0.0 },
                actions = emptyList(),
                top = null,
                threshold = LEAF_THRESHOLD,
                fallback = true,
                fallbackReason = "no-match",
            )
        }
        data class Eligible(val match: RouteMatch, val purpose: Purpose)

        val eligible = ArrayList<Eligible>()
        for (m in ranked) {
            if (m.score <= 0) continue
            // 缺失分支 fail closed：注册表里找不到 capability/action，就没有
            // 可执行的分支，不能进两级决策。
            val action = LocalCapabilityRegistry.action(m.route.capability, m.route.action) ?: continue
            val purpose = if (action.readOnly) Purpose.GATHER else Purpose.WORK
            if (purpose !in LOCAL_BRANCHES) continue
            eligible += Eligible(m, purpose)
        }
        if (eligible.isEmpty()) {
            return TypedDecision(
                purpose = null,
                purposeProbability = 0.0,
                purposeScores = Purpose.values().associateWith { 0.0 },
                actions = emptyList(),
                top = null,
                threshold = LEAF_THRESHOLD,
                fallback = true,
                fallbackReason = "missing-branch",
            )
        }
        val total = eligible.sumOf { it.match.score.toDouble() }
        val groupTotals = eligible.groupBy { it.purpose }
            .mapValues { (_, list) -> list.sumOf { it.match.score.toDouble() } }
        val purposeScores = Purpose.values().associateWith { p -> (groupTotals[p] ?: 0.0) / total }

        // 胜出候选是 ranked 里排第一的合格候选（ranked 已按分数/优先级/最长词排序）。
        val winner = eligible.first()
        val winnerPurpose = winner.purpose
        val groupTotal = groupTotals.getValue(winnerPurpose)
        val actions = eligible
            .filter { it.purpose == winnerPurpose }
            .map { e ->
                ActionScore(
                    routeId = e.match.route.id,
                    capability = e.match.route.capability,
                    action = e.match.route.action,
                    score = e.match.score,
                    actionProbability = e.match.score / groupTotal,
                    leafProbability = e.match.score / total,
                )
            }
        val top = actions.first()
        val lowProbability = top.leafProbability < LEAF_THRESHOLD
        return TypedDecision(
            purpose = winnerPurpose,
            purposeProbability = groupTotal / total,
            purposeScores = purposeScores,
            actions = actions,
            top = top,
            threshold = LEAF_THRESHOLD,
            fallback = lowProbability,
            fallbackReason = if (lowProbability) "low-probability" else null,
        )
    }
}
