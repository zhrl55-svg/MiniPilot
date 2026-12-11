package com.openminis.app.pocketagent

/**
 * [pocket_capability 通用化] Error wording per contract.
 *
 * [PocketCapabilityErrors] lives in the pocket-agent android-adapter and its
 * sentences are 12306-specific ("12306 这次没查成", "没有查询车票的授权").
 * Reusing it verbatim for 豆瓣 / 国务院 / 天气 / V2EX would tell the user the
 * wrong site failed, so the table is dispatched by contract id: cn.12306 keeps
 * the audited wording byte-for-byte, everything else gets a site-neutral
 * sentence. An unknown code is never swallowed.
 */
internal object PocketCapabilityErrorText {

    private val GENERIC: Map<String, String> = mapOf(
        // Authorization.
        "NO_GRANT" to "没有执行这个能力的授权，已拒绝执行。",
        "E_REDLINE_CONFIRM_REQUIRED" to "这条操作触碰红线，需要你确认后才能继续。",
        "E_GRANT_MAJOR_CHANGED" to "授权已因契约大版本变化失效，请重新授权后再试。",
        "E_CAPABILITY_UNKNOWN" to "契约里没有这个能力（或契约声明了多个能力而未指定），已拒绝执行。",
        "E_CREDENTIAL_INCOMPLETE" to "授权凭据不完整，已拒绝执行。",
        "E_AUDIT_WRITE_FAILED" to "审计写入失败，已停止执行。",
        "E_USER_DENIED" to "你取消了这次操作，页面没有被修改。",
        "E_CONFIRM_TIMEOUT" to "确认超时，页面没有被修改。",

        // Execution surface.
        "E_CAPABILITY_UNREGISTERED" to "这个能力还没有登记到执行面（或契约未随包发布），已拒绝执行。",
        "E_CAPABILITY_CONTEXT" to "契约与执行面登记不一致（契约可能被改过），已拒绝执行。",
        "E_CAPABILITY_WRITE_DISABLED" to "这个写能力没有在写开关白名单里放行，已拒绝执行。",
        "E_CAPABILITY_PARAMS" to "参数不完整或与契约声明不符，请按该能力的参数要求重试。",
        "E_CAPABILITY_SCRIPT" to "没能从契约生成可执行脚本。",
        "E_NEEDS_LOGIN" to "需要你先登录豆瓣，登录后我再继续；我不会替你登录。",
        "E_LAYOUT_DRIFT" to "豆瓣页面结构变了，找不到「想看」按钮，已停止，没有点击。",
        "E_CAPABILITY_EXECUTOR_UNAVAILABLE" to "这个能力没有可用的执行器，已拒绝执行。",
        "E_CONTRACT_INVALID" to "契约无效，已停止执行。",

        // Runtime / engines.
        "E_DEVICE_BUSY" to "正在执行上一个能力调用，请稍候。",
        "E_PROXY_ACTIVE" to "当前浏览器代理已开启，请先关闭代理后重试。",
        "E_STATION_DIRECTORY" to "车站表加载失败，请检查网络后重试。",
        "E_TIMEOUT" to "这次没查成：超时。",
        "E_BLOCKED" to "这次没查成：目标站点要求人工验证或拒绝了请求。",
        "E_RESULT_PARSE" to "这次没查成：返回的结果无法解析，请稍后重试。",
        "E_ASSERTION_FAILED" to "这次返回的结果没有通过契约校验，已停止使用这份数据。",
        "E_NETWORK_UNREACHABLE" to "连不上目标站点，请检查网络；境外站点需要先开启代理后重试。",
        "E_UNEXPECTED" to "这次没查成：未知错误。",
    )

    fun human(code: String?, contractId: String?): String {
        if (contractId == PocketCapabilitySelector.TRAIN_CONTRACT_ID) {
            return PocketCapabilityErrors.human(code)
        }
        val value = code?.trim().orEmpty()
        if (value.isEmpty()) return "这次没查成：未知错误。"
        return GENERIC[value] ?: "这次没查成：未知错误（错误码 $value）。"
    }
}
