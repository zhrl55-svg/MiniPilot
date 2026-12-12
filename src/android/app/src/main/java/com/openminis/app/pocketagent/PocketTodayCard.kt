package com.openminis.app.pocketagent

import android.content.Context
import android.content.Intent
import com.openminis.app.logging.AppLogger
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.intOrNull
import pocketagent.auth.ActionType
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditRecord
import pocketagent.auth.ChainVerification

/**
 * 今日卡的取数。
 *
 * 只用两种现成的事实来源，**不新增任何记账**：
 *  - 账本（`PocketAuditRepository`）：谁批的、成没成、链有没有断；
 *  - 设备侧执行证据（`filesDir/a11y_flow/evidence/<taskId>.json`）：商品名与
 *    购物车前后金额，是流程自己写下的原始记录。
 *
 * 取不到就留空，不推测。用户读到的每个数字都能在账本或证据文件里找到出处。
 */
data class PocketTodayEntry(
    val key: String,
    val title: String,
    val timeText: String,
    val detail: String?,
    /** 商品名与购物车前后金额，供界面分行排布；null 表示证据里没有。 */
    val product: String? = null,
    val beforeText: String? = null,
    val afterText: String? = null,
    val failed: Boolean,
    val failureText: String?,
    val canUndo: Boolean,
    val undoSteps: String?,
    val summary: String,
    val taskId: String?,
    val contractId: String,
    val capability: String,
)

data class PocketTodayCard(
    val totalTasks: Int,
    val writeCount: Int,
    val entries: List<PocketTodayEntry>,
    /** 被「清理」移出列表、但账本里仍保留的条数。 */
    val hiddenCount: Int = 0,
) {

    companion object {

        private const val EVIDENCE_DIR = "a11y_flow/evidence"
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
        private val WRITE_ACTIONS = setOf(ActionType.FILL, ActionType.SUBMIT, ActionType.TRADE, ActionType.COMMUNICATE)

        suspend fun load(context: Context): Pair<PocketTodayCard, ChainVerification?> {
            val records = PocketAuditRepository.recordsToday(context)
            val chain = runCatching { PocketAuditRepository.verify(context) }.getOrNull()
            // 「删除」只从这个列表里消失：账本是证据，删一条就断了链，那张
            // 卡片想证明的东西反而没了。隐藏键存在别处，账本原样不动。
            val hidden = PocketTodayHidden.load(context)
            return build(context, records, hidden) to chain
        }

        internal fun build(
            context: Context,
            records: List<AuditRecord>,
            hidden: Set<String> = emptySet(),
        ): PocketTodayCard {
            // 一次 a11y 执行会留下两条授权记录：运行时（执行前，证明谁批的）与
            // 设备侧（执行后，带 taskId 与证据）。卡片只认后者，否则同一件事
            // 会被数成两件。
            val picked = records
                .filter { it.auditKind == AuditKind.DECISION && it.actionType in WRITE_ACTIONS }
                .filter { record ->
                    record.taskId != null || records.none { other ->
                        other.taskId != null &&
                            other.contractId == record.contractId &&
                            kotlin.math.abs(other.ts - record.ts) < 5_000
                    }
                }

            val entries = picked.sortedByDescending { it.seq }.map { record ->
                val trace = record.taskId?.let { id ->
                    records.firstOrNull {
                        it.taskId == id && it.auditKind == AuditKind.TRACE
                    }
                }
                val failed = record.result == "denied" ||
                    (trace != null && !trace.result.startsWith("ok", ignoreCase = true) &&
                        !trace.result.startsWith("OK"))
                val evidence = record.taskId?.let { readEvidence(context, it) }
                // 能力名只从证据里取：账本按设计不记能力名（只记契约 + 参数摘要），
                // 从摘要里猜会猜错，而卡片上写错能力名比留空更糟。
                val capability = evidence?.text("capability").orEmpty()
                val product = evidence?.text("product")
                val before = evidence?.int("cart_total_before_cents")
                val after = evidence?.int("cart_total_cents")
                val amount = evidence?.int("amount_cents")

                val detail = when {
                    failed -> null
                    product != null && before != null && after != null ->
                        "$product：购物车 ${money(before)} → ${money(after)}"
                    product != null && amount != null -> "$product：应付 ${money(amount)}"
                    product != null -> product
                    else -> null
                }

                val undo = undoDescription(context, record.contractId, capability)
                PocketTodayEntry(
                    key = "seq:${record.seq}",
                    title = title(capability, record.contractId, failed),
                    timeText = LocalDateTime.ofInstant(Instant.ofEpochMilli(record.ts), SHANGHAI).format(TIME),
                    detail = detail,
                    product = product,
                    beforeText = before?.let(::money),
                    afterText = after?.let(::money),
                    failed = failed,
                    failureText = if (failed) {
                        PocketCapabilityErrorText.human(codeOf(trace?.result), record.contractId)
                    } else null,
                    canUndo = !failed && !undo.isNullOrBlank(),
                    undoSteps = undo,
                    summary = if (detail != null) detail else title(capability, record.contractId, failed),
                    taskId = record.taskId,
                    contractId = record.contractId,
                    capability = capability,
                )
            }

            val visible = entries.filterNot { it.key in hidden }
            return PocketTodayCard(
                totalTasks = visible.size,
                writeCount = visible.count { !it.failed },
                entries = visible,
                hiddenCount = entries.count { it.key in hidden },
            )
        }

        /** 打开目标 App，让用户自己动手撤回；不假装系统能自动回滚。 */
        fun openTarget(context: Context, entry: PocketTodayEntry) {
            val candidates = when {
                entry.contractId.contains("meituan") -> listOf("com.huawei.fastapp", "com.sankuai.meituan")
                else -> emptyList()
            }
            for (name in candidates) {
                val intent = context.packageManager.getLaunchIntentForPackage(name)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                        .onSuccess { return }
                        .onFailure { AppLogger.warning("PocketToday", "launch $name failed: ${it.message}") }
                }
            }
        }

        private fun readEvidence(context: Context, taskId: String): JsonObject? = runCatching {
            val file = File(File(context.filesDir, EVIDENCE_DIR), "$taskId.json")
            if (!file.isFile) return null
            val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
            // 证据文件是 {ok, data:{...}}，商品与金额在 data 里。第一版按顶层读，
            // 结果卡片上所有成功记录都没有金额 —— 明明证据就在那儿。
            root["data"] as? JsonObject
        }.getOrNull()

        private val CODE = Regex("E_[A-Z0-9_]+")

        /** 账本里的 TRACE 结果是 "OK selected=..." / "HANDOFF E_FLOW_..." 这类字符串。 */
        private fun codeOf(result: String?): String? {
            if (result.isNullOrBlank()) return null
            return CODE.find(result)?.value ?: result.takeIf { it.startsWith("E_") }
        }

        /**
         * 撤销方式只从契约里取。契约说 reversible=false 或没有 undo 块时，
         * 卡片就不该给"可以撤回"的暗示。
         */
        private fun undoDescription(context: Context, contractId: String, capability: String): String? = runCatching {
            val raw = context.assets.open("contracts/$contractId.json").readBytes().decodeToString()
            val root = Json.parseToJsonElement(raw).jsonObject
            val caps = root["capabilities"] as? kotlinx.serialization.json.JsonArray ?: return null
            val cap = caps.mapNotNull { it as? JsonObject }.firstOrNull {
                (it["name"] as? JsonPrimitive)?.contentOrNull == capability
            } ?: return null
            (cap["undo"] as? JsonObject)?.get("description")?.let { (it as? JsonPrimitive)?.contentOrNull }
        }.getOrNull()

        /**
         * 能力名没有别的地方存：账本只记 contract + 动作类型 + 参数摘要，
         * 所以从参数摘要里拿不到能力名。这里退一步用动作类型 + 契约的人话，
         * 不编造具体能力。
         */
        private fun title(capability: String, contractId: String, failed: Boolean): String {
            val site = if (contractId.contains("meituan")) "美团外卖" else contractId
            val action = when (capability) {
                "add_to_cart" -> "往购物车加商品"
                "checkout_to_confirm" -> "结算到确认页"
                "" -> "在${site}改东西"
                else -> "执行 $capability"
            }
            // 没成的那条不能写成"改了"：账本记的是"被拒绝/失败"，
            // 标题却替它认了账，等于自己伪造一次执行。
            return if (failed) "$action（没成）" else action
        }

        private fun money(cents: Int): String {
            val abs = kotlin.math.abs(cents)
            return "¥" + (abs / 100) + "." + (abs % 100).toString().padStart(2, '0')
        }

        private fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    }
}
