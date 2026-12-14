package com.openminis.app.pocketagent

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * [pocket_capability 通用化] Contract / capability selection and argument
 * parsing for the governed runtime.
 *
 * The runtime used to hard-code `cn.12306` / `query_tickets` and parse only
 * `from` / `to` / `date`. This object owns the two decisions that must stay
 * fail-closed now that the tool can address every deliverable capability:
 *
 *  1. **Which contract** — `contract_id` from the model, validated against a
 *     strict id grammar (it becomes an asset path, so `/` and `..` must never
 *     survive). A call that carries no `contract_id` but the historical
 *     `from`/`to` slots is the legacy `train_12306` dispatch and resolves to
 *     [TRAIN_CONTRACT_ID]; nothing else is ever inferred.
 *  2. **Which capability** — `capability` from the model, matched by exact
 *     name against the contract. When it is omitted the contract must declare
 *     exactly one read/query capability; an ambiguous contract is refused
 *     instead of guessed.
 *
 * Everything else (registration, signature, status, hash) is still decided by
 * the execution-surface gate in [PocketAgentRuntime]; nothing here can make an
 * unregistered capability runnable.
 */
internal object PocketCapabilitySelector {

    const val TRAIN_CONTRACT_ID = "cn.12306"
    const val TRAIN_CAPABILITY = "query_tickets"

    const val DEFAULT_MAX_RESULTS = 8
    const val MAX_RESULTS = 100
    /** 12306 only sells tickets inside this window. */
    const val MAX_SALE_DAYS = 15L

    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")

    /**
     * The contract id is interpolated into `assets/contracts/<id>.json`, so the
     * grammar is deliberately narrow: lowercase segments joined by `.`, `_` or
     * `-`. No slash, no dot-dot, no uppercase, no whitespace.
     */
    private val CONTRACT_ID = Regex("^[a-z0-9]+(?:[._-][a-z0-9]+)*$")
    private val CAPABILITY_NAME = Regex("^[A-Za-z0-9_]+$")
    private val ISO_DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val TIME_WINDOW =
        Regex("""^([01]\d|2[0-3]):([0-5]\d)-([01]\d|2[0-3]):([0-5]\d)$""")

    /** Host-level keys every capability accepts. */
    private val COMMON_KEYS = setOf("tool_title", "contract_id", "capability", "params", "max_results")

    /** Host-level keys only the 12306 capability understands. */
    private val TRAIN_KEYS = setOf("from", "to", "date", "only_available", "time_range")

    /**
     * What the tool description advertises. The execution surface remains the
     * authority — this table only tells the model what to ask for, and
     * [PocketCapabilitySelectorTest] proves it does not drift from the shipped
     * contracts / surface.
     */
    data class Advertised(
        val contractId: String,
        val capability: String,
        /**
         * 模型看到的清单按这个分块。20 条时它只是"好看一点"；200 条时这是
         * 唯一的杠杆 —— 模型先定位一块，再在块内比选，而不是在 200 行里
         * 扫一遍就下注。分类错了只会让它站错分组，不会让能力消失。
         */
        val area: String,
        val summary: String,
        val params: String,
    )

    val ADVERTISED: List<Advertised> = listOf(
        Advertised(
            TRAIN_CONTRACT_ID,
            TRAIN_CAPABILITY,
            "交通",
            "12306 余票（时刻/站名/席别/价格）",
            "from, to (必填), date, max_results, only_available, time_range —— 顶层参数，不要放进 params",
        ),
        Advertised(
            "cn.douban.top250",
            "list_top250",
            "内容",
            "豆瓣电影 Top250 榜单",
            "无",
        ),
        Advertised(
            "cn.douban.want",
            "mark_want",
            "内容",
            "豆瓣电影标记「想看」（L2 写，必须用户确认）",
            "params={\"subject_id\":\"<豆瓣条目 id，从搜索结果取>\"}",
        ),
        Advertised(
            "cn.douban.want",
            "undo_mark_want",
            "内容",
            "撤销豆瓣电影「想看」（L2 写，必须用户确认）",
            "params={\"subject_id\":\"<豆瓣条目 id，从搜索结果取>\"}",
        ),
        Advertised(
            "cn.gov.zuixin",
            "list_latest_policies",
            "内容",
            "中国政府网最新政策",
            "无",
        ),
        Advertised(
            "cn.weather.forecast",
            "forecast",
            "数据",
            "中国天气网城市 15 日预报",
            "params={\"city_code\":\"<中国天气网城市编码，按用户说的城市映射>\"}",
        ),
        Advertised(
            "cn.v2ex.hot",
            "hot_topics",
            "内容",
            "V2EX 热门话题",
            "无",
        ),
        Advertised(
            "crypto.coingecko.markets",
            "list_markets",
            "数据",
            "CoinGecko 主流币种市值",
            "params={\"per_page\":\"5\"}（可选，1-250）",
        ),
        Advertised(
            "intl.nbp.exchange",
            "list_rates",
            "数据",
            "波兰央行 NBP 汇率表",
            "无",
        ),
        Advertised(
            "intl.hn.frontpage",
            "list_frontpage",
            "内容",
            "Hacker News 首页",
            "params={\"hits\":\"5\"}（可选）",
        ),
        Advertised(
            "cn.weibo.hotsearch",
            "hot_search",
            "内容",
            "微博实时热搜",
            "无",
        ),
        Advertised(
            "cn.bilibili.ranking",
            "list_ranking",
            "内容",
            "B站全站排行榜",
            "无",
        ),
        Advertised(
            "cn.cwl.ssq",
            "list_draws",
            "数据",
            "双色球往期开奖",
            "无",
        ),
        Advertised(
            "cn.jd",
            "search_goods",
            "购物",
            "京东移动版商品搜索",
            "params={\"keyword\":\"<搜索词>\"}",
        ),
        Advertised(
            "cn.jd",
            "goods_detail",
            "购物",
            "京东移动版商品详情（价格/店铺/承诺）",
            "params={\"sku\":\"<商品 SKU，从搜索结果取>\"}",
        ),
        Advertised(
            "intl.github.trending",
            "list_trending",
            "内容",
            "GitHub 新晋高星仓库",
            "params={\"since\":\"<起始日期 YYYY-MM-DD>\"}",
        ),
        Advertised(
            "intl.polymarket.markets",
            "list_markets",
            "数据",
            "Polymarket 预测市场（按成交量）",
            "无",
        ),
        Advertised(
            "intl.x.timeline",
            "list_timeline",
            "内容",
            "X 首页时间线（登录态，凭据不离开 WebView）",
            "无；先在 App 内置浏览器登录 x.com",
        ),
        // 真机上唯一的写能力。它不是在"读网页"，而是在目标 App 里改状态，
        // 所以执行前必须由用户当场点一次允许 —— 广告出来只是让模型知道
        // 这条路存在，放不放行不在这里决定。
        Advertised(
            "cn.meituan.waimai.quickapp",
            "browse_offers",
            "购物",
            "美团外卖首页商品/商家（只读，不接参数）",
            "无",
        ),
        Advertised(
            "cn.meituan.waimai.quickapp",
            "add_to_cart",
            "购物",
            "美团外卖搜索指定商品并加入购物车（L2 写，执行前用户当场确认一次）",
            "params={\"keyword\":\"<搜索词=用户说的商品名>\",\"product_query\":\"<品牌+规格>\",\"quantity\":\"1\"}（keyword 必须是具体的商品名，不要退成「饮料」「零食」这类大类——大类搜出来是店铺列表，选不中单品；规格写法如 500ml、330ml/罐、500ml*3瓶）",
        ),
        Advertised(
            "cn.meituan.waimai.quickapp",
            "checkout_to_confirm",
            "购物",
            "美团外卖结算并停在确认页（L2 写，不提交订单；max_amount 为金额上限，单位元）",
            "params={\"keyword\":\"<搜索词=用户说的商品名>\",\"product_query\":\"<品牌+规格>\",\"max_amount\":\"<金额上限，元>\"}（keyword 同上，必须是具体商品名，不用大类）",
        ),
    )

    /** 12306's own slots; only present for the legacy/12306 call shape. */
    data class TrainArgs(val from: String, val to: String, val date: String)

    data class ParsedArgs(
        val toolTitle: String,
        val contractId: String,
        /** Null means "the contract must declare exactly one read capability". */
        val capabilityName: String?,
        /** Contract params for non-12306 capabilities (validated later). */
        val params: JsonObject,
        val maxResults: Int,
        val onlyAvailable: Boolean,
        val timeRange: String?,
        /** Non-null only for [TRAIN_CONTRACT_ID]. */
        val train: TrainArgs?,
    )

    fun isValidContractId(id: String): Boolean = id.length in 1..64 && CONTRACT_ID.matches(id)

    fun isValidCapabilityName(name: String): Boolean =
        name.length in 1..64 && CAPABILITY_NAME.matches(name)

    /**
     * Parses the model's raw arguments. `null` means E_CAPABILITY_PARAMS: the
     * runtime never guesses a contract or a capability from a broken call.
     */
    fun parse(
        argsJson: String,
        today: LocalDate = LocalDate.now(SHANGHAI),
    ): ParsedArgs? {
        val root = runCatching { Json.parseToJsonElement(argsJson) }.getOrNull() as? JsonObject
            ?: return null
        val toolTitle = root.string("tool_title").orEmpty()
        val rawContractId = root.string("contract_id")?.trim().orEmpty()
        val rawCapability = root.string("capability")?.trim().orEmpty()
        if (rawCapability.isNotEmpty() && !isValidCapabilityName(rawCapability)) return null

        // The historical `train_12306` dispatch sends from/to and no
        // contract_id; that — and only that — resolves to cn.12306.
        val legacyTrainShape = root.string("from") != null || root.string("to") != null
        val contractId = when {
            rawContractId.isNotEmpty() -> rawContractId
            legacyTrainShape -> TRAIN_CONTRACT_ID
            else -> return null
        }
        if (!isValidContractId(contractId)) return null

        val allowed = if (contractId == TRAIN_CONTRACT_ID) COMMON_KEYS + TRAIN_KEYS else COMMON_KEYS
        if (root.keys.any { it !in allowed }) return null

        val maxResults = (root.int("max_results") ?: DEFAULT_MAX_RESULTS).coerceIn(1, MAX_RESULTS)
        val capabilityName = rawCapability.takeIf { it.isNotEmpty() }

        return if (contractId == TRAIN_CONTRACT_ID) {
            parseTrain(root, today, toolTitle, capabilityName, maxResults)
        } else {
            parseGeneric(root, toolTitle, contractId, capabilityName, maxResults)
        }
    }

    private fun parseTrain(
        root: JsonObject,
        today: LocalDate,
        toolTitle: String,
        capabilityName: String?,
        maxResults: Int,
    ): ParsedArgs? {
        val from = root.string("from")?.trim().orEmpty()
        val to = root.string("to")?.trim().orEmpty()
        if (from.isEmpty() || to.isEmpty()) return null

        // 12306 takes its slots at the top level; a `params` object would be a
        // second, contradictory source of truth, so it is refused.
        val params = root["params"]
        if (params != null && params !is kotlinx.serialization.json.JsonNull &&
            !(params is JsonObject && params.isEmpty())
        ) {
            return null
        }

        val rawDate = root.string("date")?.trim().orEmpty()
        val date = if (rawDate.isEmpty()) {
            today
        } else {
            runCatching { LocalDate.parse(rawDate) }.getOrNull() ?: return null
        }
        if (date.isBefore(today) || date.isAfter(today.plusDays(MAX_SALE_DAYS))) return null

        val onlyAvailable = root.boolean("only_available") ?: false
        val timeRange = root.string("time_range")?.trim()?.takeIf { it.isNotEmpty() }
        if (timeRange != null && !isValidTimeWindow(timeRange)) return null

        return ParsedArgs(
            toolTitle = toolTitle,
            contractId = TRAIN_CONTRACT_ID,
            capabilityName = capabilityName,
            params = JsonObject(emptyMap()),
            maxResults = maxResults,
            onlyAvailable = onlyAvailable,
            timeRange = timeRange,
            train = TrainArgs(from, to, date.toString()),
        )
    }

    private fun parseGeneric(
        root: JsonObject,
        toolTitle: String,
        contractId: String,
        capabilityName: String?,
        maxResults: Int,
    ): ParsedArgs? {
        // `only_available` / `time_range` are 12306 filters; silently ignoring
        // them for another capability would answer a question nobody asked.
        if (root["only_available"] != null || root["time_range"] != null) return null

        val params = when (val raw = root["params"]) {
            null, kotlinx.serialization.json.JsonNull -> JsonObject(emptyMap())
            is JsonObject -> raw
            is JsonPrimitive -> if (raw.isString) {
                runCatching { Json.parseToJsonElement(raw.content).jsonObject }.getOrNull()
                    ?: return null
            } else {
                return null
            }
            else -> return null
        }

        return ParsedArgs(
            toolTitle = toolTitle,
            contractId = contractId,
            capabilityName = capabilityName,
            params = params,
            maxResults = maxResults,
            onlyAvailable = false,
            timeRange = null,
            train = null,
        )
    }

    /** True when [window] is `HH:mm-HH:mm` with start not after end. */
    fun isValidTimeWindow(window: String): Boolean {
        val match = TIME_WINDOW.matchEntire(window) ?: return false
        val from = match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
        val to = match.groupValues[3].toInt() * 60 + match.groupValues[4].toInt()
        return from <= to
    }

    /**
     * The capability to execute. An explicit name must exist in the contract;
     * without one the contract must declare exactly one read/query capability.
     * `null` is a refusal (E_CAPABILITY_UNKNOWN), never a guess.
     */
    fun selectCapability(contract: JsonObject, requested: String?): JsonObject? {
        val capabilities = (contract["capabilities"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            .orEmpty()
        if (requested != null) {
            return capabilities.firstOrNull { it.string("name") == requested }
        }
        val readable = capabilities.filter { it.string("action_type") in setOf("read", "query") }
        return readable.singleOrNull()
    }

    /**
     * Validates the supplied params against the capability's declarations.
     * Returns null when they are usable, otherwise a human reason. Unknown
     * names are refused rather than dropped: a param the contract does not
     * declare cannot reach the page.
     */
    fun validateParams(capability: JsonObject, params: JsonObject): String? {
        val declared = capability["params"] as? JsonObject ?: JsonObject(emptyMap())
        val unknown = params.keys.filter { it !in declared.keys }
        if (unknown.isNotEmpty()) {
            return "能力未声明参数：${unknown.sorted().joinToString("、")}"
        }
        for ((name, declaration) in declared) {
            val spec = declaration as? JsonObject ?: continue
            val required = spec.boolean("required") == true
            val element = params[name]
            val primitive = element as? JsonPrimitive
            val value = primitive?.contentOrNull?.trim().orEmpty()
            if (element == null || element is kotlinx.serialization.json.JsonNull || value.isEmpty()) {
                if (required) return "缺少必填参数 $name"
                continue
            }
            when (spec.string("type")) {
                "date" -> if (!ISO_DATE.matches(value)) return "参数 $name 应为 YYYY-MM-DD，收到：$value"
                "integer", "number" -> if (value.toDoubleOrNull() == null) return "参数 $name 应为数字，收到：$value"
                "boolean" -> if (primitive?.booleanOrNull == null) return "参数 $name 应为布尔值，收到：$value"
                else -> Unit
            }
        }
        return null
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
