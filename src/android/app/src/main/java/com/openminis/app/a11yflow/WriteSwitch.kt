package com.openminis.app.a11yflow

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 写能力开关（宿主侧，和 pocket-agent 的 `WritePolicy` 同一形态）。
 *
 * 形态固定为“默认关 + 逐能力白名单”，**没有**一键全开：
 *  - [enabled] 默认 false；
 *  - [allow] 默认空；只有列出的能力名才越过开关；
 *  - `read/query/undo` 不受本开关管辖。
 *
 * 配置文件路径固定在 App 私有目录 `pocket-agent/execution/write-switch.json`；
 * 文件缺失或解析失败一律按关闭处理（失败关闭），不抛异常。
 *
 * 这个开关只决定“是否允许进入治理门”，不代替执行面登记：
 * 放行后仍未登记的能力依旧报 `E_CAPABILITY_UNREGISTERED`（A3 阶段的事）。
 */
data class WriteSwitch(
    val enabled: Boolean = false,
    /**
     * 空集合表示"不限能力"，不是"一个都不许" —— 两者靠 [enabled] 区分。
     * 见 [PERMIT_ALL]。
     */
    val allow: Set<String> = emptySet(),
    /**
     * 账本里该怎么写这次放行的依据。只影响**措辞**，不影响权限：
     * 能不能执行仍然只看 [enabled] 与 [allow]。
     *
     * 存在的理由：用户当场点「允许」触发的一次性授权借用同一个开关对象，
     * 账本却写成 `write-switch@add_to_cart` —— 事后读起来像"后台开关一直是
     * 开着的"，而事实是有人当场同意了这一件。留痕可以简略，不能失真。
     */
    val basis: String? = null,
) {
    fun isSwitchable(actionType: String): Boolean =
        actionType.lowercase() !in setOf("read", "query", "undo")

    fun allows(actionType: String, capability: String): Boolean =
        !isSwitchable(actionType) || (enabled && (allow.isEmpty() || capability in allow))

    companion object {
        val DENY_ALL = WriteSwitch()

        /**
         * 普通写能力不再需要一个用户可关的开关。
         *
         * 用户说"加一瓶可乐"就是授权；真正该问的是付款那一步，那由执行面的
         * `confirmation` 决定，不在这里。这个常量让治理门只回答"这次调用有没有
         * 被批准"，而不是"用户有没有打开某个后台开关"。
         */
        val PERMIT_ALL = WriteSwitch(enabled = true)

        fun fromJson(text: String?): WriteSwitch {
            if (text.isNullOrBlank()) return DENY_ALL
            return runCatching {
                val root = JSONObject(text)
                val enabledRaw = root.opt("enabled")
                if (enabledRaw != null && enabledRaw !is Boolean) return DENY_ALL
                val allowRaw = root.opt("allow")
                if (allowRaw != null && allowRaw !is JSONArray) return DENY_ALL
                val allow = (allowRaw as? JSONArray)?.let { array ->
                    (0 until array.length())
                        .mapNotNull { index -> array.optString(index).trim().takeIf(String::isNotEmpty) }
                        .toSet()
                }.orEmpty()
                WriteSwitch(enabled = enabledRaw as? Boolean ?: false, allow = allow)
            }.getOrElse { DENY_ALL }
        }
    }
}

/** 转成 pocket-agent 核心层的同形策略，供 faceted 注册表/工具面使用。 */
fun WriteSwitch.toPolicy(): pocketagent.core.contract.WritePolicy =
    pocketagent.core.contract.WritePolicy(enabled = enabled, allow = allow)

