package com.openminis.app.pocketagent

/**
 * [P1-1/P1-2 pocket_capability] Error code → user-facing Chinese wording.
 *
 * The table follows design §5.10. Governance failures (surface gate,
 * authorization, audit) must surface as explicit refusals; execution failures
 * are framed as "12306 这次没查成". Callers pass either a `ToolError.code` or
 * an `AuthorizationDecision.reasonCode`. An unknown code is never swallowed:
 * the fallback keeps the raw code so logs and the user see the same value.
 */
object PocketCapabilityErrors {

    private val MESSAGES: Map<String, String> = mapOf(
        // Authorization (pocket-agent AuthErrors).
        "NO_GRANT" to "没有查询车票的授权，已拒绝执行。",
        "E_REDLINE_CONFIRM_REQUIRED" to "这条操作触碰红线，需要你确认后才能继续。",
        "E_GRANT_MAJOR_CHANGED" to "车票查询授权已因契约大版本变化失效，请重新授权后再试。",
        "E_CAPABILITY_UNKNOWN" to "这个能力不在契约里，已拒绝执行。",
        "E_CREDENTIAL_INCOMPLETE" to "授权凭据不完整，已拒绝执行。",
        "E_AUDIT_WRITE_FAILED" to "审计写入失败，已停止执行。",

        // Execution surface (ExecutionSurfaceRegistry / PocketToolFacade).
        "E_CAPABILITY_UNREGISTERED" to "这个能力还没有登记到执行面，已拒绝执行。",
        "E_CAPABILITY_CONTEXT" to "契约与执行面登记不一致（契约可能被改过），已拒绝执行。",
        "E_CAPABILITY_WRITE_DISABLED" to "当前只开放只读能力。",
        "E_CAPABILITY_PARAMS" to "参数不完整，请检查出发站、到达站和日期后重试。",
        "E_CAPABILITY_SCRIPT" to "没能从契约生成可执行脚本。",
        "E_CAPABILITY_EXECUTOR_UNAVAILABLE" to "执行器不可用。",
        "E_CONTRACT_INVALID" to "车票查询契约无效，已停止执行。",

        // Runtime / BrowserRun.
        "E_DEVICE_BUSY" to "正在查询上一趟车票，请稍候。",
        "E_PROXY_ACTIVE" to "当前浏览器代理已开启，请先关闭代理后重试。",
        "E_STATION_DIRECTORY" to "12306 这次没查成：车站表加载失败，请检查网络后重试。",
        "E_TIMEOUT" to "12306 这次没查成：超时。",
        "E_BLOCKED" to "12306 这次没查成：要求人工验证。",
        "E_RESULT_PARSE" to "12306 这次没查成：返回的结果无法解析，请稍后重试。",
    )

    fun human(code: String?): String {
        val value = code?.trim().orEmpty()
        if (value.isEmpty()) return "12306 这次没查成：未知错误。"
        return MESSAGES[value] ?: "12306 这次没查成：未知错误（错误码 $value）。"
    }
}
