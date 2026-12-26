package com.openminis.app.assistant.routing

/**
 * The complete local capability surface. This is intentionally separate from
 * AgentTools: life capabilities are local-only and never enter the cloud Agent
 * schema.
 */
object LocalCapabilityRegistry {

    private fun slot(
        name: String,
        type: SlotType,
        required: Boolean = true,
        enumValues: List<String> = emptyList(),
    ) = SlotSpec(name, type, required, enumValues)

    private fun action(
        name: String,
        readOnly: Boolean,
        risk: CapabilityRisk = if (readOnly) CapabilityRisk.LOW else CapabilityRisk.MEDIUM,
        vararg slots: SlotSpec,
        /**
         * [T-low-risk-direct] 覆盖默认的「写=不可撤销」。只有确实能原样改回来
         * 的写操作才声明 true —— 亮度/旋转/勿扰/开关这类，执行完随时能调回。
         */
        reversible: Boolean? = null,
    ) = CapabilityAction(name, readOnly, risk, slots.toList(), reversible ?: readOnly)

    private val capabilities: Map<String, LocalCapability> = listOf(
        LocalCapability(
            "shell_execute", "Shell command",
            mapOf("run" to action("run", false, CapabilityRisk.HIGH, slot("command", SlotType.VERBATIM_TEXT))),
            needsLlm = false,
        ),
        LocalCapability(
            "file_read", "Read file",
            mapOf("read" to action("read", true, slots = arrayOf(slot("path", SlotType.PATH)))),
        ),
        LocalCapability(
            "file_write", "Write file",
            mapOf(
                // [T-assistant-confirm-destructive-only] Writing a file can
                // overwrite what is there: that is destructive, so it keeps
                // asking.
                "write" to action(
                    "write", false, CapabilityRisk.HIGH,
                    slot("path", SlotType.PATH), slot("content", SlotType.TEXT),
                ),
            ),
            needsLlm = true,
        ),
        LocalCapability(
            "file_edit", "Edit file",
            mapOf(
                "edit" to action(
                    "edit", false, CapabilityRisk.HIGH,
                    slot("path", SlotType.PATH),
                    slot("old_string", SlotType.TEXT),
                    slot("new_string", SlotType.TEXT),
                ),
            ),
            needsLlm = true,
        ),
        LocalCapability(
            "browser_use", "Browser",
            mapOf("navigate" to action("navigate", false, slots = arrayOf(slot("url", SlotType.URL)))),
        ),
        LocalCapability(
            "memory_write", "Save memory",
            mapOf("write" to action("write", false, slots = arrayOf(slot("content", SlotType.VERBATIM_TEXT)))),
        ),
        LocalCapability(
            "memory_get", "Recall memory",
            mapOf(
                "search" to action(
                    "search", true,
                    slots = arrayOf(slot("keywords", SlotType.QUERY, required = false)),
                ),
            ),
        ),
        LocalCapability(
            "hub_call", "Remote device",
            mapOf("call" to action("call", false)),
            needsLlm = true,
        ),
        LocalCapability(
            "read_image", "Read image",
            mapOf("read" to action("read", true, slots = arrayOf(slot("path", SlotType.PATH)))),
        ),
        LocalCapability(
            "amap_search", "Places",
            mapOf("search" to action("search", true, slots = arrayOf(slot("query", SlotType.QUERY)))),
        ),
        LocalCapability(
            "news_search", "News",
            mapOf(
                "search" to action(
                    "search", true,
                    slots = arrayOf(slot("query", SlotType.QUERY, required = false)),
                ),
            ),
        ),
        LocalCapability(
            "stock_quote", "Stock quotes",
            mapOf(
                "quote" to action(
                    "quote", true,
                    slots = arrayOf(slot("query", SlotType.QUERY, required = false)),
                ),
            ),
        ),
        LocalCapability(
            // [T-android-train-quote] 12306 余票：只读查询，from/to 是必需槽，
            // date / time_range / only_available 抽得到才带。
            "train_12306", "Train tickets",
            mapOf(
                "query" to action(
                    "query", true,
                    slots = arrayOf(
                        slot("from", SlotType.QUERY),
                        slot("to", SlotType.QUERY),
                        slot("date", SlotType.TIME, required = false),
                        slot("time_range", SlotType.TEXT, required = false),
                        slot("only_available", SlotType.ENUM, required = false),
                    ),
                ),
            ),
        ),
        LocalCapability(
            // [T-android-notification-summary] 最近通知摘要（只读）。
            "notifications", "Notifications",
            mapOf(
                "summary" to action(
                    "summary", true,
                    slots = arrayOf(slot("limit", SlotType.NUMBER, required = false)),
                ),
            ),
        ),
        LocalCapability(
            // [T-android-brave-web-search] 通用网页搜索（只读，需要 Brave Key）。
            // query 是必需槽：工具总会把整句当查询词，标成必需也让路由的
            // 「话题提及」判定把自由文本当成指令而不是讨论。
            "web_search", "Web search",
            mapOf(
                "search" to action(
                    "search", true,
                    slots = arrayOf(slot("query", SlotType.QUERY)),
                ),
            ),
        ),
        LocalCapability(
            "calendar", "Calendar",
            mapOf(
                "list" to action("list", true),
                "create" to action(
                    "create", false,
                    slots = arrayOf(
                        slot("title", SlotType.VERBATIM_TEXT),
                        slot("start", SlotType.TIME),
                        slot("end", SlotType.TIME, required = false),
                    ),
                ),
                "update" to action(
                    "update", false, CapabilityRisk.MEDIUM,
                    slot("id_or_title", SlotType.VERBATIM_TEXT),
                    slot("title", SlotType.VERBATIM_TEXT, required = false),
                    slot("start", SlotType.TIME, required = false),
                ),
                "delete" to action(
                    "delete", false, CapabilityRisk.HIGH,
                    slot("id_or_title", SlotType.VERBATIM_TEXT),
                ),
                "freebusy" to action("freebusy", true),
            ),
        ),
        LocalCapability(
            "alarm", "Alarm and timer",
            mapOf(
                "set" to action(
                    "set", false,
                    slots = arrayOf(slot("time", SlotType.TIME), slot("label", SlotType.VERBATIM_TEXT, required = false)),
                ),
                "timer" to action(
                    "timer", false,
                    slots = arrayOf(slot("duration", SlotType.DURATION), slot("label", SlotType.VERBATIM_TEXT, required = false)),
                ),
                "open" to action("open", true),
            ),
            // [T-alarm-truthful-result] The alarm lives in the **system** Clock
            // app. On OEM clocks (Huawei and friends) that app shows its own
            // screen and the alarm only exists after the user taps the
            // confirm button there — the app cannot click it for them. The
            // tool reports `needs_user_confirmation` in that case, so the
            // model must tell the user to confirm in the Clock app instead
            // of claiming the alarm is set.
            caveat = "Alarms are created in the system Clock app. On some OEM clocks " +
                "the user still has to tap the confirm button there; if the tool reports " +
                "`needs_user_confirmation`, say that the alarm must be confirmed in the " +
                "Clock app instead of claiming it is already set.",
        ),
        LocalCapability(
            "reminder", "Reminder notification",
            mapOf(
                "schedule" to action(
                    "schedule", false,
                    slots = arrayOf(
                        slot("title", SlotType.VERBATIM_TEXT),
                        slot("at", SlotType.TIME, required = false),
                        slot("after", SlotType.DURATION, required = false),
                    ),
                ),
                "list" to action("list", true),
                "pending" to action("pending", true),
                "cancel" to action("cancel", false, CapabilityRisk.HIGH, slot("id", SlotType.VERBATIM_TEXT, required = false)),
            ),
        ),
        LocalCapability(
            "note", "Notes",
            mapOf(
                "create" to action(
                    "create", false,
                    slots = arrayOf(
                        slot("content", SlotType.VERBATIM_TEXT),
                        slot("title", SlotType.VERBATIM_TEXT, required = false),
                    ),
                ),
                "search" to action("search", true, slots = arrayOf(slot("query", SlotType.QUERY))),
                "list" to action("list", true),
                "delete" to action("delete", false, CapabilityRisk.HIGH, slot("id_or_query", SlotType.VERBATIM_TEXT)),
            ),
        ),
        LocalCapability(
            "settings", "System settings",
            mapOf(
                "open" to action("open", true, slots = arrayOf(slot("target", SlotType.ENUM))),
                // [T-low-risk-direct] 改亮度/旋转/勿扰/开关都是可撤销的设置调整：
                // 用户说一句、随手能改回去，不该再拦一张确认卡（真机反馈：
                // 「亮度调到 40%」弹卡，用户觉得比操作本身还费事）。
                // 语义仍是 HIGH（会改系统状态），但 reversible 让确认卡放行。
                "set" to action(
                    "set", false, CapabilityRisk.HIGH,
                    slot("target", SlotType.ENUM), slot("value", SlotType.TEXT),
                    reversible = true,
                ),
            ),
        ),
        LocalCapability(
            "scheduled_task", "Scheduled task",
            mapOf(
                "create" to action(
                    "create", false,
                    slots = arrayOf(
                        slot("prompt", SlotType.VERBATIM_TEXT),
                        slot("at", SlotType.TIME, required = false),
                        slot("after", SlotType.DURATION, required = false),
                    ),
                ),
                "list" to action("list", true),
                "cancel" to action("cancel", false, CapabilityRisk.HIGH, slot("id", SlotType.VERBATIM_TEXT)),
            ),
        ),
        LocalCapability(
            "weather", "Weather",
            mapOf("current" to action("current", true)),
        ),
        LocalCapability(
            "device", "Device status",
            mapOf(
                "info" to action("info", true),
                "battery" to action("battery", true),
                "storage" to action("storage", true),
            ),
        ),
        LocalCapability(
            // [T-local-flashlight] Torch on/off/status. Switching the LED is
            // instantly reversible and not destructive: LOW risk, no
            // confirmation card (the routes use ConfirmMode.NEVER).
            "flashlight", "Flashlight",
            mapOf(
                "on" to action("on", false, CapabilityRisk.LOW),
                "off" to action("off", false, CapabilityRisk.LOW),
                "status" to action("status", true),
            ),
        ),
        LocalCapability(
            // [T-local-volume] 音量直调。set/adjust 都是可瞬间撤销的状态变化，
            // LOW risk + 路由 ConfirmMode.NEVER；percent 是必需槽，抽不到就
            // 说明这句话不是明确的调音量指令（例如「调到 60 分」），退回云端。
            // stream 可选：默认音乐流，说「铃声」时改铃声流。
            "volume", "Volume",
            mapOf(
                "set" to action(
                    "set", false, CapabilityRisk.LOW,
                    slot("percent", SlotType.NUMBER),
                    slot("stream", SlotType.ENUM, required = false),
                ),
                "adjust" to action(
                    "adjust", false, CapabilityRisk.LOW,
                    slot("percent", SlotType.NUMBER),
                    slot("stream", SlotType.ENUM, required = false),
                ),
                "status" to action(
                    "status", true,
                    slots = arrayOf(slot("stream", SlotType.ENUM, required = false)),
                ),
            ),
        ),
        LocalCapability(
            "media", "Media control",
            mapOf(
                // [T-music-player-top] `play` drives the in-app music player
                // (NetEase catalogue on the buntu host). The query is
                // optional: a blank query plays the public chart.
                //
                // [T-music-slot-semantics] kind 是语义维度，不能再把歌名 /
                // 歌手 / 流派 / 场景 / 榜单压成同一个字符串。抽取层负责
                // 判定；抽不出时 needsLlm 让它走已有的模型补齐路径。
                "play" to action(
                    "play", false,
                    slots = arrayOf(
                        slot(
                            "kind", SlotType.ENUM,
                            enumValues = listOf("song", "artist", "genre", "scene", "chart", "none"),
                        ),
                        slot("query", SlotType.QUERY, required = false),
                        slot("artist", SlotType.QUERY, required = false),
                        slot(
                            "chart", SlotType.ENUM, required = false,
                            enumValues = listOf("hot", "new", "rising", "recent", "daily", "liked"),
                        ),
                    ),
                ),
                "pause" to action("pause", false),
                "resume" to action("resume", false),
                "next" to action("next", false),
                "previous" to action("previous", false),
                "stop" to action("stop", false),
                "status" to action("status", true),
                "list" to action("list", true),
            ),
            needsLlm = true,
        ),
        LocalCapability(
            "contacts", "Contacts",
            mapOf(
                "dial" to action("dial", false, CapabilityRisk.HIGH, slot("name", SlotType.VERBATIM_TEXT)),
                "search" to action("search", true, slots = arrayOf(slot("name", SlotType.QUERY))),
            ),
        ),
        LocalCapability(
            "app_launch", "Open app",
            mapOf("open" to action("open", false, slots = arrayOf(slot("app", SlotType.VERBATIM_TEXT)))),
        ),
        // [morning-digest] 晨报快路径：读预抓 JSON 播报日期/天气/新闻/行情/提醒事项，
        // 同时播放音乐；无破坏性副作用，永不确认。
        LocalCapability(
            "morning_brief", "Morning brief",
            mapOf("play" to action("play", false, CapabilityRisk.LOW)),
        ),
        // 晚安快路径：先语音问候，播完再调音量/放助眠音乐/挂 15 分钟定时/开免打扰。
        LocalCapability(
            "good_night", "Good night",
            mapOf("play" to action("play", false, CapabilityRisk.LOW)),
        ),
    ).associateBy { it.id }

    /**
     * [T-cloud-fastpath-catalog] The split between capabilities the in-process
     * executor runs and capabilities that are exposed as first-class agent
     * tools instead. Cloud dispatch (`local_capability`), the prompt catalog and
     * [com.openminis.app.assistant.execution.LocalCapabilityExecutor] read this
     * one set, so the three cannot drift apart.
     *
     * Anything added here must also get an execution branch in the executor;
     * anything left out is expected to have a same-named agent tool.
     */
    val inProcessCapabilities: Set<String> = linkedSetOf(
        "calendar", "alarm", "reminder", "note", "settings",
        "scheduled_task", "weather", "device", "flashlight", "volume",
        "media", "contacts", "app_launch", "morning_brief", "good_night",
    )

    val all: List<LocalCapability> get() = capabilities.values.toList()

    fun get(id: String): LocalCapability? = capabilities[id]

    fun supports(capability: String, action: String): Boolean =
        capabilities[capability]?.action(action) != null

    fun action(capability: String, action: String): CapabilityAction? =
        capabilities[capability]?.action(action)

    /**
     * [T-low-risk-direct] 气泡/卡片上给用户看的动作名。
     *
     * 路由的 label 是英文（"Change system setting"），直接显示在中文界面里
     * 很突兀。这里给出能力 + 动作的中文说法；翻不出来返回 null，调用方
     * 退回原 label。
     */
    fun displayLabel(capability: String, action: String): String? {
        if (capability == "good_night" && action == "play") return "晚安问候"
        if (capability == "morning_brief" && action == "play") return "晨报播报"
        val noun = when (capability) {
            "settings" -> "系统设置"
            "calendar" -> "日程"
            "alarm" -> "闹钟"
            "reminder" -> "提醒"
            "note" -> "笔记"
            "scheduled_task" -> "定时任务"
            "media" -> "播放"
            "contacts" -> "通讯录"
            "weather" -> "天气"
            "device" -> "设备"
            "flashlight" -> "手电筒"
            "volume" -> "音量"
            "app_launch" -> "应用"
            "amap_search" -> "周边搜索"
            "shell_execute" -> "命令"
            "file_read", "file_write", "file_edit" -> "文件"
            "memory_write", "memory_get" -> "记忆"
            else -> null
        } ?: return null
        val verb = when (action) {
            "set" -> "修改"
            "create" -> "新建"
            "update" -> "修改"
            "delete" -> "删除"
            "cancel" -> "取消"
            "run" -> "运行"
            "write" -> "写入"
            "edit" -> "修改"
            "read" -> "读取"
            "dial" -> "拨打"
            "open" -> "打开"
            "search" -> "搜索"
            "play" -> "播放"
            "pause" -> "暂停"
            "next" -> "下一首"
            "previous" -> "上一首"
            else -> null
        } ?: return null
        return verb + noun
    }

    fun isReadOnly(capability: String, action: String): Boolean =
        this.action(capability, action)?.readOnly ?: false

    fun isHighRisk(capability: String, action: String): Boolean =
        this.action(capability, action)?.risk == CapabilityRisk.HIGH
}
