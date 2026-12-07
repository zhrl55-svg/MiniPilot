package com.openminis.app.a11yflow

import android.content.Context
import java.io.File

/**
 * 仅本地调试使用的地址注入通道。当前设备装的是非 debuggable 的 perf 包，
 * `adb run-as` 不可用；该对象只写 app 私有目录的固定文件，不进入 agent
 * 工具面，不写日志，也不回显地址内容。
 */
object A11yFlowDebugRpc {
    const val RELATIVE_PATH = "a11y_flow/address_hint.txt"

    fun writeAddress(filesDir: File, value: String): Result<Unit> = runCatching {
        val trimmed = value.trim()
        require(trimmed.isNotEmpty()) { "address hint is blank" }
        val file = filesDir.resolve(RELATIVE_PATH)
        file.parentFile?.mkdirs()
        file.writeText(trimmed, Charsets.UTF_8)
    }

    fun readAddress(filesDir: File): Result<String> = runCatching {
        val file = filesDir.resolve(RELATIVE_PATH)
        require(file.isFile) { "address hint is missing" }
        file.readText(Charsets.UTF_8).trim().also {
            require(it.isNotEmpty()) { "address hint is blank" }
        }
    }

    fun writeAddress(context: Context, value: String): Result<Unit> =
        writeAddress(context.filesDir, value)

    fun readAddress(context: Context): Result<String> =
        readAddress(context.filesDir)
}
