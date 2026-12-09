package com.openminis.app.accessibility

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 增强 Web 无障碍的运行时开关。
 *
 * XML 里 `canRequestEnhancedWebAccessibility` 必须为 true，否则 WebView / RPK
 * 页面在页内导航后不会重建虚拟节点树（真机店铺页只剩 16 个壳节点）。但某些
 * App 的 DOM 很大，开启后可能变卡，所以保留一个不重编译即可关闭的回退路径：
 * 服务在 onServiceConnected / 调试 RPC 调用时读取本文件，并动态设置
 * `AccessibilityServiceInfo.FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY`。
 *
 * 默认 true：修复默认生效。文件缺失或损坏也按 true 处理，避免静默退回旧行为。
 */
data class A11yWebAccessibility(val enabled: Boolean = true) {
    companion object {
        val DEFAULT = A11yWebAccessibility(enabled = true)

        fun fromJson(text: String?): A11yWebAccessibility {
            if (text.isNullOrBlank()) return DEFAULT
            return runCatching {
                val root = JSONObject(text)
                val raw = root.opt("enabled")
                if (raw !is Boolean) DEFAULT else A11yWebAccessibility(enabled = raw)
            }.getOrElse { DEFAULT }
        }
    }
}

object A11yWebAccessibilityStore {
    const val RELATIVE_PATH = "a11y_flow/web_accessibility.json"

    fun file(context: Context): File = File(context.filesDir, RELATIVE_PATH)

    fun load(context: Context): A11yWebAccessibility = load(file(context))

    fun load(file: File): A11yWebAccessibility {
        if (!file.isFile) return A11yWebAccessibility.DEFAULT
        return A11yWebAccessibility.fromJson(runCatching { file.readText(Charsets.UTF_8) }.getOrNull())
    }

    /** 原子写入；调用方是调试 RPC（DEV_TOOLS）或未来的设置页。 */
    fun save(context: Context, value: A11yWebAccessibility) {
        val target = file(context)
        target.absoluteFile.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(JSONObject().put("enabled", value.enabled).toString() + "\n", Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "web_accessibility.json rename failed" }
        }
    }
}
