package com.openminis.app.sandbox.offload

import java.util.concurrent.ConcurrentHashMap

/**
 * [m-20270102-003] P0-1 R2：最近一次 a11y 屏幕健康状态（按前台包名）。
 *
 * `AccessibilityOffloadHandler` 的 `ui dump` / `seq` 循环在报 `A11Y_BLIND` /
 * `STALLED` 时写入，seq 成功时写 `HEALTHY`；端侧快路径在重放 a11y 计划之前
 * 读取（`ChatViewModel.tryReplayA11yPlan`），对着盲区 / 停滞的屏幕不再继续点：
 * - BLIND → 转截图通道（本路径回退云端，由云端 `ui screenshot`）；
 * - STALLED → 停（不再重放同一条）。
 *
 * 纯状态对象，无 Android 依赖，单测见 `A11yScreenHealthTest`。
 */
object A11yScreenHealth {

    enum class State { UNKNOWN, HEALTHY, BLIND, STALLED }

    private val states = ConcurrentHashMap<String, State>()

    fun recordBlind(packageName: String) = put(packageName, State.BLIND)

    fun recordStalled(packageName: String) = put(packageName, State.STALLED)

    fun recordHealthy(packageName: String) = put(packageName, State.HEALTHY)

    fun stateOf(packageName: String): State = states[packageName.trim()] ?: State.UNKNOWN

    /** 单测 / 切换会话时清空。 */
    fun clear() = states.clear()

    private fun put(packageName: String, state: State) {
        val key = packageName.trim()
        if (key.isNotEmpty()) states[key] = state
    }
}
