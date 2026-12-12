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
        // 措辞别指路：上一版写"没有在写开关白名单里放行"，模型读完立刻去 shell 里
        // 翻设置项找这个白名单（minis-self settings / minis-config），想自己打开它。
        // 拒绝就是拒绝，不需要顺带告诉对方门锁在哪。
        "E_CAPABILITY_WRITE_DISABLED" to "改东西的操作现在是关着的，我什么都没做。",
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

        // a11y 流程（真机上驱动目标 App）。每一句都要回答同一个问题：
        // **你的东西被动了没有。**「未知错误（错误码 …）」答不了这个，
        // 用户只能自己去购物车里数一遍。
        "E_FLOW_PERMISSION_DENIED" to "无障碍流程没有授权，已拒绝执行，什么都没动。",
        "E_FLOW_CONTRACT_MISMATCH" to "设备上的契约版本和这次请求对不上，已拒绝执行，什么都没动。",
        "E_FLOW_CONTRACT_NOT_DELIVERABLE" to "这份契约处于降级状态，写操作已停用，什么都没动。",
        "E_FLOW_ADDRESS_MISSING" to "还没有设置收货地址，先补地址再下单，什么都没动。",
        "E_FLOW_PARAM_INVALID" to "参数不符合契约要求，已拒绝执行，什么都没动。",
        "E_FLOW_STEP_UNAUTHORIZED" to "这一步不在授权范围内，已停止，什么都没动。",
        "E_FLOW_SENSITIVE_BLOCKED" to "页面出现了支付/验证等敏感环节，我停下了，请你亲自处理。",
        "E_FLOW_SELECTION_NO_MATCH" to "搜索结果里没有你要的那件商品，没有点击。",
        "E_FLOW_SELECTION_AMBIGUOUS" to "搜到多件相似商品，我不敢替你挑，没有点击。",
        "E_FLOW_SELECTION_OUT_OF_STOCK" to "这件商品没货了，没有点击。",
        "E_FLOW_SELECTION_OVER_BUDGET" to "这件商品超出你给的金额上限，没有点击。",
        "E_FLOW_SELECTION_MIN_ORDER" to "这家店有起送门槛，这一单凑不够，没有点击。",
        "E_FLOW_SELECTION_MISSING" to "流程跑完却没有选中商品，请核对目标 App。",
        "E_FLOW_PRICE_UNREADABLE" to "页面上读不到这件商品的价格，我没敢点。",
        "E_FLOW_CART_UNREADABLE" to "购物车金额读不到，我停下来了，请你核对购物车。",
        "E_FLOW_CART_DELTA_MISMATCH" to "加进购物车的数量比预期多，已停止，请你核对购物车。",
        "E_FLOW_ADD_CART_FAILED" to "点了加购但页面没有反应，请核对购物车。",
        "E_FLOW_MULTI_SPEC_UNSUPPORTED" to "这件商品要先选规格，我还不会替你选，没有点击。",
        "E_FLOW_AMOUNT_UNREADABLE" to "确认页金额读不到，我没有提交订单。",
        "E_FLOW_AMOUNT_EXCEEDED" to "应付金额超过你给的额度，没有提交订单。",
        "E_FLOW_AMOUNT_MISMATCH" to "金额和预期不一致，没有提交订单。",
        "E_FLOW_TAP_NOT_FOUND" to "页面上找不到要点的按钮，什么都没做。",
        "E_FLOW_TAP_NOT_CLICKABLE" to "按钮在，但点不动，什么都没做。",
        "E_FLOW_INPUT_FAILED" to "输入框没有接受文字，什么都没做。",
        "E_FLOW_TIMEOUT" to "流程超时了，请核对目标 App 现在的状态。",
        "E_FLOW_DRIVER_ERROR" to "无障碍驱动异常，请核对目标 App 的状态。",
        "E_FLOW_EVIDENCE_WRITE_FAILED" to "证据写不进本地，动作已停止。",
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
