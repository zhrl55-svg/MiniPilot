package com.openminis.app.sandbox.offload

import java.security.MessageDigest

/**
 * [m-20270102-004] P1-2：两级 stall 判定（连续步骤 + 重复动作/结果 + 内容不变）。
 *
 * ## 来源
 * 借鉴 Drexcules `abilities/floor.py` / `runtime.py` 的 STALLED 定义：调用签名
 * + 状态 + 内容的哈希，在最近 6 次观察里找长度 1–3 的精确重复窗口，再比内容
 * 快照；内容不变才计数（排除「成功动作反复写相同字节」和「安静命令真有进展」
 * 的假阳性）；**第 2 次重复先警告（给换招机会），第 4 次才停**；用户明确要求
 * 重复/轮询、后台任务进行中时豁免。
 *
 * ## 判定规则（每步动作步 feed 一次 [Step]）
 * 只有 *action* 步（tap / input …）喂给本类：观察步（wait / assert / sleep）
 * 既不重置也不推进计数，等一个慢加载不会被当成停滞。
 *
 * 1. 先把一步的动作签名（op + 参数）和结果签名（成功/失败 + 详情摘要）各自
 *    哈希，连同动作后的屏幕内容哈希一起记进最近 [HISTORY_LIMIT]=6 条历史。
 * 2. **重复窗口**：在最近 2..2*[MAX_WINDOW] 条历史里找「刚发生的 w 步」与
 *    「紧挨着它们之前的 w 步」（w = 1..3）动作哈希与结果哈希完全相同，且
 *    刚发生的这 w 步屏幕内容哈希全部相同、且都没有发生界面变化 → 记一次重复。
 * 3. 只有**连续**的重复才累计 [repeats]；屏幕内容变了（有进展）或出现了
 *    不构成重复的步 → [repeats] 清零。
 * 4. [Verdict]：repeats >= [stopAt] → STALLED（调用方停）；repeats >= [warnAt]
 *    → WARN（调用方记录/提示换招，不中断）；否则 OK。
 *
 * ## 错误计数与无变化计数分开
 * - [errors]：只统计失败的动作步（[Step.ok]=false）。失败步不会混进重复
 *   计数：它让 repeats 归零并清空重复窗口历史，单独累加 errors；屏幕没变时
 *   [unchangedStreak] 照旧保留。
 * - [unchangedStreak]：连续「屏幕内容未变」的动作步数（不论动作是否重复、
 *   成功失败）—— 与旧逻辑同名的计数器，保留在 trace 里用于对照；它**不**
 *   决定是否 STALLED。
 * - [repeats]：连续重复窗口次数 —— 唯一决定 WARN / STALLED 的计数器。
 * 三者分开记录、分开打印，trace 能直接看出是「错误多了」还是「重复多了」。
 *
 * ## 阈值（[DEFAULT_WARN_AT]=2 / [DEFAULT_STOP_AT]=4）：初值与手机场景依据
 * 2/4 取自 Drexcules 的初值，按手机 seq 的实测开销标定（2027-01-02，ELS-AN00
 * 设置页，见 `reports/2027-01-02-drexcules-p0/evidence/a11y_d_stalled.json`）：
 * - 手机上一个动作步（tapText / inputText）实测约 0.22–1.1 秒，且**单步界面
 *   不变是常态**：tapText 聚焦搜索框实测 `changed=false`、settleMs≈1.01s。
 *   旧逻辑「连续 3 步不变」会把 2–3 步的慢加载或聚焦点击误判成停滞。
 * - 改为「同一 (动作+结果) 重复 + 内容不变」后：1 次重复（约 1–2 秒无可见
 *   效果）仍属正常；**第 2 次重复（约 2–3 秒）只警告**，让模型/用户有机会换招；
 *   **第 4 次重复（约 4–6 秒）才停**，仍远短于把一个长流程空转到超时。
 * - 这三个数字都是初值，真机 trace 采到重复分布后只改 [DEFAULT_WARN_AT] /
 *   [DEFAULT_STOP_AT]（以及 seq 的 --stall-warn / --stall-stop）。
 *
 * ## 豁免
 * - 用户明确要求重复/轮询（[isRepeatRequested] 命中目标语句，或 seq 的
 *   `--repeat-ok`）。
 * - 后台任务进行中（由调用方检查 `AgentJobRegistry` 活动 job 后传 exempt）。
 * 豁免时 observe 恒返回 OK，不计数。
 *
 * Pure logic, no Android dependency — unit-tested in [StallTrackerTest].
 */
internal class StallTracker(
    private val warnAt: Int = DEFAULT_WARN_AT,
    private val stopAt: Int = DEFAULT_STOP_AT,
    val exempt: Boolean = false,
    val exemptReason: String? = null,
) {

    init {
        require(warnAt >= 1) { "warnAt must be >= 1" }
        require(stopAt >= warnAt) { "stopAt must be >= warnAt" }
    }

    /** 一步观察的判定。 */
    enum class Verdict { OK, WARN, STALLED }

    /**
     * 一次动作步骤的观察结果。
     *
     * @param actionHash 动作签名哈希（op + 该步参数规范化后的哈希）
     * @param resultHash 结果签名哈希（步骤成败 + 结果摘要的哈希）
     * @param screenHash 动作后的屏幕内容哈希
     * @param changed true = 与动作前相比屏幕内容变了（有进展）
     * @param ok false = 这一步执行失败（只进 errors，不进重复/无变化计数）
     * @param screenKnown false = 屏幕签名暂时观测不到（Unknown）→ 只更新
     *   [unchangedStreak]（按 [changed]），跳过重复窗口判定并打断连续重复链
     */
    data class Step(
        val actionHash: String,
        val resultHash: String,
        val screenHash: String,
        val changed: Boolean,
        val ok: Boolean = true,
        val screenKnown: Boolean = true,
    )

    /** 当前计数快照（trace / 诊断用）。 */
    data class Snapshot(
        val repeats: Int,
        val unchangedStreak: Int,
        val errors: Int,
        val warnings: Int,
        val exemptReason: String?,
    )

    private data class Entry(
        val actionHash: String,
        val resultHash: String,
        val screenHash: String,
        val changed: Boolean,
    )

    private val history = ArrayDeque<Entry>()

    private var repeats = 0
    private var unchangedStreak = 0
    private var errors = 0
    private var warnings = 0
    private var stalled = false

    /** 记录一步动作，返回这一步之后的判定。 */
    fun observe(step: Step): Verdict {
        if (exempt) return Verdict.OK
        if (!step.ok) {
            // 错误单独计数：errors 累加、连续重复链打断（repeats 归零）；
            // unchangedStreak 是「屏幕连续未变的动作步数」，屏幕没变就保留，
            // 这样错误数与无变化步数各自独立、互不清空。
            errors += 1
            repeats = 0
            if (!step.changed) unchangedStreak += 1 else unchangedStreak = 0
            history.clear()
            return Verdict.OK
        }
        unchangedStreak = if (step.changed) 0 else unchangedStreak + 1
        if (!step.screenKnown) {
            // 屏幕暂时观测不到：不判重复，打断连续重复链。
            repeats = 0
            history.clear()
            return Verdict.OK
        }
        history.addLast(
            Entry(step.actionHash, step.resultHash, step.screenHash, step.changed),
        )
        while (history.size > HISTORY_LIMIT) history.removeFirst()

        val repeated = !step.changed && hasRepeatWindow()
        repeats = if (repeated) repeats + 1 else 0

        return when {
            repeats >= stopAt -> {
                stalled = true
                Verdict.STALLED
            }
            repeats >= warnAt -> {
                warnings += 1
                Verdict.WARN
            }
            else -> Verdict.OK
        }
    }

    /**
     * 在最近历史里找精确重复窗口（长度 1–[MAX_WINDOW]）：刚发生的 w 步与紧挨
     * 着它们之前的 w 步 (动作+结果) 哈希完全相同，且刚发生的 w 步屏幕内容哈希
     * 全部相同、全部没有发生界面变化。
     */
    private fun hasRepeatWindow(): Boolean {
        val n = history.size
        for (w in 1..MAX_WINDOW) {
            if (n < 2 * w) continue
            val curStart = n - w
            val prevStart = n - 2 * w
            var same = true
            for (k in 0 until w) {
                val prev = history[prevStart + k]
                val cur = history[curStart + k]
                if (prev.actionHash != cur.actionHash || prev.resultHash != cur.resultHash) {
                    same = false
                    break
                }
                if (cur.changed || cur.screenHash != prev.screenHash) {
                    same = false
                    break
                }
            }
            if (same) return true
        }
        return false
    }

    fun snapshot(): Snapshot = Snapshot(
        repeats = repeats,
        unchangedStreak = unchangedStreak,
        errors = errors,
        warnings = warnings,
        exemptReason = exemptReason,
    )

    /** 一行 trace：错误计数与无变化计数/重复计数分开显示。 */
    fun countersLine(): String = buildString {
        val s = snapshot()
        append("repeats=").append(s.repeats)
        append(" unchangedStreak=").append(s.unchangedStreak)
        append(" errors=").append(s.errors)
        append(" warnings=").append(s.warnings)
        append(" warnAt=").append(warnAt)
        append(" stopAt=").append(stopAt)
        append(" exempt=").append(if (exempt) (exemptReason ?: "true") else "-")
    }

    companion object {
        const val DEFAULT_WARN_AT = 2
        const val DEFAULT_STOP_AT = 4

        /** 最近观察窗口上限：2 × MAX_WINDOW。 */
        const val HISTORY_LIMIT = 6
        const val MAX_WINDOW = 3

        /** 动作步的 op 集合（只有这些喂给 StallTracker）。 */
        val ACTION_OPS: Set<String> = setOf("tapText", "tapFingerprint", "inputText")

        /** 动作/结果签名的哈希（sha1 十六进制，与屏幕签名同一量纲）。 */
        fun hash(text: String): String = try {
            val md = MessageDigest.getInstance("SHA-1")
            md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            text.hashCode().toString(16)
        }

        private val ASCII_REPEAT_REQUEST = Regex(
            """(?<![a-z0-9_])(repeat|repeatedly|poll|polling|loop|keep\s+refreshing)(?![a-z0-9_])""",
        )
        private val ZH_REPEAT_REQUESTS = listOf(
            "重复", "轮询", "反复", "每隔", "一直刷新", "持续刷新", "不断刷新",
        )

        /**
         * 用户明确要求重复/轮询 → STALLED 豁免。只用于目标语句（seq --name 的
         * 目标文本）；显式 `--repeat-ok` 也可豁免。
         */
        fun isRepeatRequested(text: String): Boolean {
            val t = text.trim().lowercase()
            if (t.isEmpty()) return false
            if (ZH_REPEAT_REQUESTS.any { t.contains(it) }) return true
            return ASCII_REPEAT_REQUEST.containsMatchIn(t)
        }
    }
}
