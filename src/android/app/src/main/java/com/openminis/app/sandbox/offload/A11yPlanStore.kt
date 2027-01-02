package com.openminis.app.sandbox.offload

import android.content.Context
import com.openminis.app.logging.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * [m-20270101-003] 任务 A：a11y 流程的轨迹沉淀与端侧重放。
 *
 * 一次成功的 `seq`（多步 a11y 流程）可以固化成一条记录：目标语义 → 步骤
 * （含选择器与断言）→ 命中指纹。下次同一目标语义 + 同一前台包名，端侧
 * 直接按序重放，不调云端；任何一步失败就整条放弃、回退原路径。
 *
 * ## 记录格式（`getExternalFilesDir("a11y")/plans.json`，版本 1）
 * `{ "version": 1, "plans": [ { "id", "goal", "package", "steps",
 * "fingerprint", "successCount", "totalMs", "createdAt", "lastUsedAt" } ] }`
 * `id` 是 sha1(goal + "\n" + package) 的前 16 位（同 SkillStore 的做法），
 * 所以同一 goal+package 再次记录是更新，不是重复追加。
 *
 * ## 匹配必须是精确的
 * 重放会真的点屏幕：goal 与包名都必须字面相等才算命中，语义相近不算。
 * 模糊匹配一旦错配，就会把 A 流程的点击落到 B 流程的界面上。逐项断言
 * （assertText / assertGone / waitText）是第二道防线：界面变了，断言
 * 先失败，重放整条放弃。
 *
 * ## 与沙箱侧 aflow.py 的 plans/<name>.json 的关系
 * 沙箱侧（Python）已有 `--name --record` / `run --name X`，格式在
 * `skills/phone-ops/a11y-flow/scripts/aflow.py`（不在本仓库）。本文件的
 * 格式是 Kotlin 侧的等价物：字段一一对应（goal / package / steps /
 * fingerprint），但文件组织不同（沙箱侧是一目标一文件，本侧是单文件多
 * 记录）。两边对齐前不要混用同一份 plans 目录。
 *
 * ## 损坏与为空
 * 文件缺失、为空、损坏、版本不对 → 一律当作「没有记录」，调用方行为与
 * 改动前完全一致（回退原路径）。单条记录损坏只跳过该条，不丢整份文件。
 */
data class A11yPlan(
    val id: String,
    val goal: String,
    val appPackage: String,
    val steps: JSONArray,
    val fingerprint: String?,
    val successCount: Int = 1,
    val totalMs: Long = 0L,
    val createdAt: Long,
    val lastUsedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("goal", goal)
        put("package", appPackage)
        put("steps", steps)
        put("fingerprint", fingerprint ?: JSONObject.NULL)
        put("successCount", successCount)
        put("totalMs", totalMs)
        put("createdAt", createdAt)
        put("lastUsedAt", lastUsedAt)
    }

    companion object {
        fun idFor(goal: String, appPackage: String): String =
            sha1Hex("${goal.trim()}\n${appPackage.trim()}").take(16)

        fun fromJson(o: JSONObject): A11yPlan? {
            val id = o.optString("id", "").trim()
            val goal = o.optString("goal", "").trim()
            val appPackage = o.optString("package", "").trim()
            val steps = o.optJSONArray("steps") ?: return null
            if (id.isEmpty() || goal.isEmpty() || appPackage.isEmpty()) return null
            // id 必须与 goal+package 对得上，否则是手写/外来记录，不认。
            if (id != idFor(goal, appPackage)) return null
            val createdAt = o.optLong("createdAt", 0L)
            return A11yPlan(
                id = id,
                goal = goal,
                appPackage = appPackage,
                steps = steps,
                fingerprint = o.optString("fingerprint", "").takeIf { it.isNotEmpty() },
                successCount = o.optInt("successCount", 1).coerceAtLeast(1),
                totalMs = o.optLong("totalMs", 0L),
                createdAt = createdAt,
                lastUsedAt = o.optLong("lastUsedAt", createdAt),
            )
        }

        private fun sha1Hex(text: String): String = runCatching {
            MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault(Integer.toHexString(text.hashCode()))
    }
}

object A11yPlanStore {
    private const val TAG = "A11yPlanStore"
    private const val VERSION = 1
    private const val MAX_PLANS = 50
    private const val MAX_GOAL_CHARS = 200
    private const val MAX_STEPS = 64

    /**
     * [m-20270101-003] 读写同一把锁（同 SkillStore）：load→算→save 必须是一段
     * 临界区，否则两个并发保存（并行会话各跑一条 `seq --record`，或一次重放
     * 与一次记录撞上）会互相覆盖，丢记录；tmp 文件名固定，并发写还会把
     * tmp 写坏再 rename 进去。
     */
    private val lock = Any()

    /** 纯函数：解码整份文件。空白文件 → 空列表；损坏/版本不对/缺 plans 数组 → null。 */
    internal fun decodeRoot(text: String): List<A11yPlan>? {
        if (text.isBlank()) return emptyList()
        val root = try {
            JSONObject(text)
        } catch (_: Exception) {
            return null
        }
        if (root.optInt("version", -1) != VERSION) return null
        val arr = root.optJSONArray("plans") ?: return null
        val out = mutableListOf<A11yPlan>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { o -> A11yPlan.fromJson(o)?.let(out::add) }
        }
        return out
    }

    /** 纯函数：整份文件编码。 */
    internal fun encodeRoot(plans: List<A11yPlan>): String =
        JSONObject().put("version", VERSION).put(
            "plans",
            JSONArray().also { arr -> plans.forEach { arr.put(it.toJson()) } },
        ).toString()

    /** 纯函数：按 id 合并一条记录（同 goal+package 更新，否则追加），按 lastUsedAt 倒序截到上限。 */
    internal fun upsert(plans: List<A11yPlan>, plan: A11yPlan): List<A11yPlan> {
        val mutable = plans.toMutableList()
        val idx = mutable.indexOfFirst { it.id == plan.id }
        if (idx >= 0) mutable[idx] = plan else mutable.add(plan)
        return mutable.sortedByDescending { it.lastUsedAt }.take(MAX_PLANS)
    }

    /** 与 record() 同一套归一化：查与存用同一个 goal 字符串，否则超长目标永远匹配不到。 */
    internal fun normalizeGoal(goal: String): String = goal.trim().take(MAX_GOAL_CHARS)

    /** 纯函数：精确匹配 goal + package。语义相近但字面不同不算命中。 */
    internal fun find(plans: List<A11yPlan>, goal: String, appPackage: String): A11yPlan? {
        val g = normalizeGoal(goal)
        val p = appPackage.trim()
        if (g.isEmpty() || p.isEmpty()) return null
        return plans.firstOrNull { it.goal == g && it.appPackage == p }
    }

    /** 纯函数：只按 goal 找（快路径的廉价预检：有没有该目标的记录；包名由重放侧再核对）。 */
    internal fun findByGoal(plans: List<A11yPlan>, goal: String): A11yPlan? {
        val g = normalizeGoal(goal)
        if (g.isEmpty()) return null
        return plans.firstOrNull { it.goal == g }
    }

    fun plansFile(context: Context): File? =
        context.getExternalFilesDir("a11y")?.let { File(it, "plans.json") }

    /** 文件缺失/为空/损坏 → 空列表（调用方行为与改动前一致）。 */
    fun load(context: Context): List<A11yPlan> = synchronized(lock) { loadLocked(context) }

    private fun loadLocked(context: Context): List<A11yPlan> {
        val f = plansFile(context) ?: return emptyList()
        if (!f.isFile) return emptyList()
        val decoded = runCatching { decodeRoot(f.readText()) }.getOrNull()
        if (decoded == null) {
            AppLogger.warning(TAG, "a11y plans unreadable — treating as empty")
        }
        return decoded ?: emptyList()
    }

    fun save(context: Context, plans: List<A11yPlan>) = synchronized(lock) { saveLocked(context, plans) }

    private fun saveLocked(context: Context, plans: List<A11yPlan>) {
        val f = plansFile(context) ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "plans.json.tmp")
            tmp.writeText(encodeRoot(plans))
            if (!tmp.renameTo(f)) {
                f.writeText(encodeRoot(plans))
                tmp.delete()
            }
        }.onFailure {
            AppLogger.warning(TAG, "a11y plans not written: ${it.javaClass.simpleName}")
        }
    }

    /**
     * 成功执行后落一条记录。同 goal+package 更新（步骤以最新的为准，
     * successCount+1）；否则追加。goal/包名/步骤非法时返回 null（不写盘）。
     * 只在成功后调用 —— 失败的运行不沉淀，失败的步骤序列不能当模板。
     */
    fun record(
        context: Context,
        goal: String,
        appPackage: String,
        steps: JSONArray,
        fingerprint: String?,
        totalMs: Long,
    ): A11yPlan? {
        val g = normalizeGoal(goal)
        val p = appPackage.trim()
        if (g.isEmpty() || p.isEmpty()) return null
        if (steps.length() == 0 || steps.length() > MAX_STEPS) return null
        // 防御性拷贝：调用方此后改了 steps，也不能改掉已存的模板。
        val storedSteps = JSONArray(steps.toString())
        val now = System.currentTimeMillis()
        val id = A11yPlan.idFor(g, p)
        val plan = synchronized(lock) {
            val plans = loadLocked(context)
            val existing = plans.firstOrNull { it.id == id }
            val merged = if (existing != null) {
                existing.copy(
                    steps = storedSteps,
                    fingerprint = fingerprint ?: existing.fingerprint,
                    successCount = existing.successCount + 1,
                    totalMs = totalMs,
                    lastUsedAt = now,
                )
            } else {
                A11yPlan(
                    id = id,
                    goal = g,
                    appPackage = p,
                    steps = storedSteps,
                    fingerprint = fingerprint,
                    successCount = 1,
                    totalMs = totalMs,
                    createdAt = now,
                    lastUsedAt = now,
                )
            }
            saveLocked(context, upsert(plans, merged))
            merged
        }
        AppLogger.info(
            TAG,
            "a11y plan recorded id=$id goal=\"${g.take(60)}\" package=$p " +
                "steps=${storedSteps.length()} successCount=${plan.successCount}",
        )
        return plan
    }

    /** 重放成功后只刷新使用计数与时间，不改步骤（模板不变）。 */
    fun markUsed(context: Context, plan: A11yPlan, totalMs: Long) {
        val updated = plan.copy(
            successCount = plan.successCount + 1,
            totalMs = totalMs,
            lastUsedAt = System.currentTimeMillis(),
        )
        synchronized(lock) {
            saveLocked(context, upsert(loadLocked(context), updated))
        }
    }

    fun find(context: Context, goal: String, appPackage: String): A11yPlan? =
        synchronized(lock) { find(loadLocked(context), goal, appPackage) }

    fun findByGoal(context: Context, goal: String): A11yPlan? =
        synchronized(lock) { findByGoal(loadLocked(context), goal) }
}
