package com.openminis.app.pocketagent

import android.content.Context
import org.json.JSONObject
import pocketagent.auth.PaymentLimits
import pocketagent.auth.PaymentMode
import pocketagent.auth.PaymentPreference
import java.io.File

/**
 * 任务级支付方式选择（scope=`task:<id>`）的持久化。
 *
 * 路径：App 私有目录 `pocket-agent/payment/preferences.json`。
 * 文件缺失/损坏时返回默认策略“只到付款页”；旧的未知选择也回落到默认，
 * 不会把用户带进直接支付。
 *
 * 选择在**任务发起时**写入一次，执行过程中只读取，不再重复询问。
 */
object PaymentPreferenceStore {

    const val RELATIVE_PATH = "pocket-agent/payment/preferences.json"

    fun file(context: Context): File = File(context.filesDir, RELATIVE_PATH)

    fun defaultFor(taskId: String?): PaymentPreference = PaymentPreference(taskId = taskId)

    fun get(context: Context, taskId: String?): PaymentPreference {
        val key = taskId?.trim().orEmpty()
        if (key.isEmpty()) return defaultFor(taskId)
        val row = read(context)?.optJSONObject("tasks")?.optJSONObject(key)
            ?: return defaultFor(taskId)
        val mode = when (row.optString("mode")) {
            PaymentPreference.CHOICE_DIRECT -> PaymentMode.DIRECT_PAY
            else -> PaymentMode.CONFIRM_AT_PAGE
        }
        // 缺失/非法值回落默认 ¥20；正数按任务发起时的选择生效。
        val max = PaymentLimits.sanitize(
            row.optLong("max_amount_cents", PaymentLimits.DEFAULT_MAX_SINGLE_CENTS),
        )
        return PaymentPreference(mode = mode, maxAmountCents = max, taskId = taskId)
    }

    /** 写入并返回最终生效的策略；无 taskId 时不落盘（仍返回当前选择）。 */
    fun save(context: Context, preference: PaymentPreference): PaymentPreference {
        val key = preference.taskId?.trim().orEmpty()
        if (key.isEmpty()) return preference
        val root = read(context) ?: JSONObject()
        val tasks = root.optJSONObject("tasks") ?: JSONObject().also { root.put("tasks", it) }
        tasks.put(
            key,
            JSONObject()
                .put(
                    "mode",
                    if (preference.mode == PaymentMode.DIRECT_PAY) {
                        PaymentPreference.CHOICE_DIRECT
                    } else {
                        PaymentPreference.CHOICE_PAGE
                    },
                )
                .put("max_amount_cents", preference.maxAmountCents)
                .put("chosen_at", System.currentTimeMillis()),
        )
        write(context, root)
        return preference
    }

    private fun read(context: Context): JSONObject? {
        val file = file(context)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun write(context: Context, root: JSONObject) {
        val target = file(context)
        target.absoluteFile.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(root.toString() + "\n", Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "payment preferences rename failed" }
        }
    }
}
