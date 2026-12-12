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
        !isSwitchable(actionType) || (enabled && capability in allow)

    companion object {
        val DENY_ALL = WriteSwitch()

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

object WriteSwitchStore {

    const val RELATIVE_PATH = "pocket-agent/execution/write-switch.json"

    fun file(context: Context): File = File(context.filesDir, RELATIVE_PATH)

    fun load(context: Context): WriteSwitch = load(file(context))

    fun load(file: File): WriteSwitch {
        if (!file.isFile) return WriteSwitch.DENY_ALL
        return WriteSwitch.fromJson(runCatching { file.readText(Charsets.UTF_8) }.getOrNull())
    }

    /** 原子写入；调用方是调试 RPC（DEV_TOOLS）或未来的设置页。 */
    fun save(context: Context, switch: WriteSwitch) {
        val target = file(context)
        target.absoluteFile.parentFile?.mkdirs()
        val document = JSONObject()
            .put("enabled", switch.enabled)
            .put("allow", JSONArray(switch.allow.sorted()))
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(document.toString() + "\n", Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "write-switch.json rename failed" }
        }
    }
}
