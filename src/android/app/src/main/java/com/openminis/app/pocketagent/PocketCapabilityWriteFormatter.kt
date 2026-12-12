package com.openminis.app.pocketagent

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 写能力的结果不是一张表，是一句「改成了什么」。
 *
 * 在这之前，`add_to_cart` 成功之后走的是通用表格渲染：它拿 `items`，而写能力
 * 根本没有 items，于是用户看到的是一句「没有查到符合条件的数据」——
 * **动作成功、界面说没查到**。这是最坏的一种错：它让人以为没发生，于是不会
 * 去核对购物车。
 *
 * 这里只做一件事：把引擎已经给出的事实（商品、购物车前后金额、应付金额）
 * 翻译成人话，并把撤销方式原样带上。金额只从证据里取，取不到就不猜。
 */
internal object PocketCapabilityWriteFormatter {

    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    fun format(
        contractId: String,
        capabilityName: String,
        data: JsonObject?,
        undoDescription: String?,
    ): String {
        val body = when {
            data == null -> "流程已跑完，但引擎没有返回可读结果。"
            capabilityName == "add_to_cart" -> addToCart(data)
            capabilityName == "checkout_to_confirm" -> checkout(data)
            else -> generic(capabilityName, data)
        }
        return buildString {
            append(body)
            if (!undoDescription.isNullOrBlank()) {
                append("\n撤销：").append(undoDescription)
            } else {
                append("\n撤销：这份契约没有声明撤销方式，只能到目标站点上手工处理。")
            }
            append("\n记录：").append(LocalDateTime.now(SHANGHAI).format(TIME))
            append(" · ").append(contractId).append('/').append(capabilityName)
        }
    }

    private fun addToCart(data: JsonObject): String {
        val product = data.text("product") ?: "该商品"
        val before = data.int("cart_total_before_cents")
        val after = data.int("cart_total_cents")
        val delta = data.int("cart_delta_cents")
        return buildString {
            append("已加入购物车：").append(product)
            when {
                before != null && after != null ->
                    append("\n购物车：").append(money(before)).append(" → ").append(money(after))
                        .append("（").append(signed(delta ?: (after - before))).append("）")
                after != null ->
                    append("\n购物车现在：").append(money(after)).append("（加购前金额未读到）")
                else -> append("\n购物车金额：未读到，请自己确认一下")
            }
        }
    }

    private fun checkout(data: JsonObject): String {
        val product = data.text("product") ?: "所选商品"
        val amount = data.int("amount_cents")
        val limit = data.int("effective_max_cents")
        return buildString {
            append("已到结算确认页：").append(product)
            amount?.let { append("\n应付：").append(money(it)) }
            append("\n**没有提交订单** —— 停在这一页等你确认。")
            if (limit != null && limit > 0) {
                append("本次授权上限 ").append(money(limit)).append("。")
            }
        }
    }

    /** 其它写能力：把引擎给的关键字段原样列出来，不做没有依据的解释。 */
    private fun generic(capabilityName: String, data: JsonObject): String = buildString {
        append("已完成：").append(capabilityName)
        val fields = data.entries
            .filter { it.key !in setOf("run_id", "contract_id", "capability", "evidence", "steps") }
            .mapNotNull { (key, value) ->
                val text = (value as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                text?.let { "$key：$it" }
            }
        if (fields.isNotEmpty()) {
            append('\n').append(fields.joinToString("；"))
        }
    }

    private fun money(cents: Int): String {
        val sign = if (cents < 0) "-" else ""
        val abs = kotlin.math.abs(cents)
        return "¥" + sign.replace("-", "") + (abs / 100) + "." + (abs % 100).toString().padStart(2, '0')
    }

    private fun signed(cents: Int): String = when {
        cents > 0 -> "+" + money(cents)
        cents < 0 -> "-" + money(-cents)
        else -> "无变化"
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
