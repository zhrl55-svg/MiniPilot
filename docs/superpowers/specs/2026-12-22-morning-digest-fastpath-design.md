# 晨间提醒总结 + 晨报快路径 —— 设计稿

日期：2026-12-22
状态：待用户确认（已选方案：原生本地实现；云端单轮模型；加 READ_SMS；时间窗 08:00–11:00）

---

## 1. 意图与为什么

两件相关的事：

1. **晨间主动提醒**：每天 08:00–11:00 第一次激活 App 时，MiniPilot 自动汇总夜里到早上的短信、通知与「动态」里的本地来源（日程、提醒、健康、话题、后台任务），用云端模型单轮判断哪些**值得提醒**；有内容就主动发到会话里，并写入「今日卡 · 动态」。没有值得提醒的就什么都不发。
2. **晨报快路径**：设备上已有定时任务「晨报预抓 07:30」运行 `prefetch.py`，把天气、新闻、A 股、美股写进 `/var/minis/shared/morning-brief/<日期>.json`。现在说「早上好」走的是完整云端 agent 回合，慢且耗额度。新增本地路由，触发词「早上好」「早间播报」，直接读预抓 JSON，播报日期、天气、新闻、行情与提醒事项，同时播放音乐，全程不经过云端。

---

## 2. 目标 / 非目标 / 反目标

**目标**
- 08:00–11:00 首次前台激活触发一次总结，每天最多一次（成功调完模型即记为当天已做）。
- 来源：短信收件箱（`READ_SMS`）+ 动态本地来源（日程、提醒、健康、话题后续）。**不包含通知监听缓存**（仅内存、清晨多半为空，且避免通知正文进入摘要链路）。
- 云端单轮模型输出 0–N 条提醒事项；无内容不发消息、不写动态。
- 有内容：追加到专用会话 + 写入今日卡「提醒事项」条目。
- 「早上好」「早间播报」命中本地快路径：读晨报 JSON → 播报日期/天气/新闻/行情/提醒事项 → 播放音乐；不经过云端 agent 回合。

**非目标**
- 不做常驻后台定时总结（只在 App 前台首次激活时跑）。
- 不把通知正文、短信原文落盘。
- 不改晨报预抓脚本 `prefetch.py`（源码在设备上，不在本仓库）。
- 不做 iOS 侧。

**反目标**
- 同一天重复打扰；没有内容也发消息。
- 短信原文/通知正文进入持久化存储或聊天记录（只有模型产出的摘要进入）。
- 快路径误触发讨论句（如「早上好，帮我写个晨报文案」）。

---

## 3. 约束与现状（实证）

| 事实 | 位置 |
|---|---|
| 前台回调范式：`ProcessLifecycleOwner` `ON_START` observer，从 `MinisApp.onCreate` 安装 | `data/UpdateAutoChecker.kt:30-46` |
| 通知缓存 `NotificationInbox`：内存 50 条，含 title/text，进程重启清空 | `offload/NotificationInbox.kt` |
| 动态卡：`DailyFeedKind` / `DailyFeedBuilder.build` / `DailyFeedLoader.load`，打开今日卡时现算 | `proactive/DailyFeed.kt`、`proactive/DailyFeedLoader.kt`、`ui/settings/PocketTodayScreen.kt` |
| 单轮模型判定范式：裸 `provider.sendMessage(...)`，无工具、不建会话、不落聊天历史 | `scheduled/ScheduledConditionJudge.kt:77-139` |
| 模型候选遍历：`TitleCandidates.walk` / `providerFor` | `ui/chat/TitleCandidates.kt:43,157,201` |
| 会话追加消息：`ChatRepository.appendMessage(sessionId, role, partsJson, ...)`；建会话 `createSession(modelId, title, ...)` | `data/repository/ChatRepository.kt:19,564` |
| 本地快路径：`DefaultAssistantRoutes.all`、`LocalCapabilityRegistry`（含 `inProcessCapabilities`）、`LocalCapabilityExecutor.execute` | `assistant/routing/DefaultAssistantRoutes.kt:97`、`assistant/routing/LocalCapabilityRegistry.kt`、`assistant/execution/LocalCapabilityExecutor.kt:149` |
| 沙箱路径映射：`/var/minis/shared` → `<filesDir>/minis-global/shared` | `sandbox/PRootKernel.kt:280-292` |
| 音乐播放：`MusicPlayerController.playRequest(kind, query, artist, chart)`；`LocalCapabilityExecutor.musicControl` 现有调用方式 | `media/music/MusicPlayerController.kt:162`、`assistant/execution/LocalCapabilityExecutor.kt:923-1060` |
| TTS：`TextToSpeechManager.speak` / `ReadAloudPlayer`（带音频焦点） | `speech/TextToSpeechManager.kt:270`、`speech/ReadAloudPlayer.kt:357` |
| 运行时权限请求范式：`ActivityResultContracts.RequestPermission` | `ui/settings/VoiceWakeSettingsScreen.kt:104` |
| Manifest 目前无 `READ_SMS` | `src/android/app/src/main/AndroidManifest.xml` |

**晨报数据**：设备定时任务「晨报预抓 07:30」写 `/var/minis/shared/morning-brief/<yyyy-MM-dd>.json`。已知字段：`weather`（source + data）、`news`（国内/国际/财经三类，各 ≥3 条）、`market.a_share`、`market.us`。**确切字段结构在实现时以设备上 `prefetch.py` 为准**。

---

## 4. 考虑过的方案

| 方案 | 说明 | 取舍 |
|---|---|---|
| A. 全用现有条件触发器/定时任务 | 晨间总结做成定时或条件任务，快路径只改 prompt | 改动最少；但没有「App 首次激活」触发源，只能固定时间跑；每次仍起一轮云端 agent，不算快路径 |
| **B. 原生本地实现（已选）** | 新增 `MorningDigest` 模块 + 新本地路由 `life.morning-brief` | 触发准确、快路径真正本地；改动集中在新模块和两处注册点 |
| C. 混合轻量版 | 首启只做本地规则筛选，打开今日卡/晨报时再由模型精炼 | 零成本零等待，但「值得提醒」判断偏机械 |

用户决定：方案 B；总结用**云端模型**；**加 `READ_SMS` 读收件箱**；时间窗 **08:00–11:00**。

---

## 5. 设计

### 5.1 短信读取 `SmsInboxReader`（新文件 `proactive/SmsInboxReader.kt`）

- Manifest 增加 `<uses-permission android:name="android.permission.READ_SMS" />`。
- 读 `Telephony.Sms.Inbox.CONTENT_URI`，projection `_id, address, body, date`，selection `date >= ?`，按 `date DESC`，上限 100 条。
- 输入数据类：`SmsInput(id: Long, address: String, body: String, dateMs: Long)`。
- 未授权（`ContextCompat.checkSelfPermission` 非 GRANTED）→ 返回空列表并记日志，不抛异常。
- 只存在于内存，用于当次模型请求；不写磁盘。
- **未授权时不算失败**：总结照常完成（不含短信来源），`lastDigestDate` 照常记为当天；今日卡顶部显示「授权读取短信」引导条，不弹窗打断。

### 5.2 晨间总结 `MorningDigest`（新文件 `proactive/MorningDigest.kt` + 纯函数部件）

**触发与调度**
- `MorningDigestTrigger.install(context)` 从 `MinisApp.onCreate` 调用（仿 `UpdateAutoChecker.install`），幂等。
- `ProcessLifecycleOwner` `ON_START` → `maybeRun()`：
  - 本地时间在 `[08:00, 11:00)`；当前日期 != `lastDigestDate`；开关开启；不在运行中（`AtomicBoolean`）。
  - 在 `Dispatchers.IO` 协程执行，不阻塞前台。

**收集候选（只读，全部内存）**
- cutoff = `lastCutoffMs`；首次运行取 `now - 24h`。
- 短信：`SmsInboxReader.readSince(cutoff)`。
- 动态本地来源：复用 `DailyFeedLoader` 的读取逻辑——今日日程、待处理提醒、健康、话题后续；抽成可复用函数或在 `DailyFeedLoader` 暴露原始输入。
- 通知监听缓存 `NotificationInbox` 不纳入本功能来源（只在内存、进程重启即空）。
- 每条正文截断到约 500 字符，控制 token；候选总数上限：短信 100、其余按现有上限。

**模型调用（云端单轮）**
- 复用 `ScheduledConditionJudge` 的形态：裸 `provider.sendMessage(messages = [USER], systemPrompt = ..., maxTokens ≈ 600, thinkingLevel = OFF)`，无工具、不建会话、不写聊天历史。
- 模型候选：`providerRepository.resolvedAgentLoopEntries()`（用户主模型组顺序），按候选依次尝试；全部失败视为本次失败。候选解析复用 `TitleCandidates.walk` / `providerFor` 思路。
- Prompt 约定（system）：从候选信息中挑出**今天真正值得提醒**的事项（待办/截止时间/账单/快递/预约/重要联系人消息/日程冲突等），忽略广告营销、验证码、闲聊、系统推送；没有就返回空。严格 JSON：
  ```json
  {"items":[{"title":"...","detail":"...","source":"sms|notification|calendar|reminder|health|topic|job","timeHint":"..."}]}
  ```
- 解析失败/非法 JSON → 本次失败：不写任何消息和动态，记录日志与当天尝试次数。

**状态与持久化（`morning_digest_prefs`，SharedPreferences）**
- `lastDigestDate`（yyyy-MM-dd）、`lastCutoffMs`、`attemptsToday`、`enabled`（默认 true）。
- `items_<date>`：当天模型产出的提醒事项 JSON（保留最近 7 天）。
- 失败重试：时间窗内下次前台激活重试，每天最多 3 次尝试；超限后当天不再尝试。
- 成功（包括 `items` 为空）→ 写 `lastDigestDate = today`、`lastCutoffMs = now`、`attemptsToday = 0`。

**投递（仅当 items 非空）**
1. **会话消息**：确保存在专用会话「晨间提醒」（首次用 `ChatRepository.createSession(modelId = 首选候选模型 id, title = "晨间提醒")` 创建，id 存进 prefs；之后复用），用 `ChatRepository.appendMessage(sessionId, role = "assistant", partsJson = [{"type":"text","text": <markdown 列表>}])` 追加，随后调 `SessionUnreadStore.markUnread(sessionId)` 让会话列表出现未读点（`SessionUnreadStore` 为内存态，进程重启后未读点丢失属现有行为）。**不额外发系统通知**。消息格式：日期标题 + 每条 `- **title**：detail`（带来源标签）。
2. **写入动态**：`DailyFeedKind` 新增 `DIGEST("digest")`（展示标签「提醒事项」）；`DailyFeedLoader.load` 读取今天 `items_<date>` 传给 `DailyFeedBuilder`，生成 `kind = DIGEST`、`important = true`、`action = DailyFeedAction.OpenChat(sessionId)` 的条目；受现有隐藏/「少看此类」机制约束。

**设置入口**
- `PocketTodayScreen` 顶部加一块「晨间提醒」区域：开关（写 `enabled`）+ 短信权限状态与授权按钮（未授权时 `ActivityResultContracts.RequestPermission` 申请 `READ_SMS`，附说明「用于每天早上总结值得提醒的短信」）。

### 5.3 晨报快路径

**路由（`DefaultAssistantRoutes.all` 新增）**
- id `life.morning-brief`，标题 `Morning brief`，分类 `life`，capability `morning_brief`，action `play`，priority `230`（高于 `info.news` 168 与 `life.weather` 160），`ConfirmMode.NEVER`。
- **命中只靠锚定 patterns，`keywords` 留空**：`AssistantRouteMatcher` 里关键词单独命中即算命中（`AssistantRouteMatcher.kt:57-72`），若把「早上好」放进 keywords，含该词的长句也会误触发；锚定 patterns 才能保证整句匹配。匹配文本已经过 `normalizeText`（全角标点转半角、空白折叠、trim），patterns 用半角标点。
- patterns（锚定整句，避免命中长句中的话题提及）：
  - `^(?:早上好|早安|早间播报|晨报|morning brief)[!.,~～\s]*$`
  - `^(?:来|开始|播放|播报|放一下)?\s*(?:早间播报|晨报|morning brief)\s*[!.,~～]?$`
  - `^(?:早上好|早安)[,!.!\s]*(?:播报|早间播报|晨报).*$`
- exclude：`讨论`、`代码`、`功能`、`实现`、`方案`、`定时`、`每天`、`文案`、`设计`、`接口`。
- examples：`早上好`、`早间播报`。
- 依赖现有「助理模式」开关**（`LocalAssistantPrefs`，默认关闭；设备上已确认 `enabled=true`）。开关关闭时按现有语义全部回云端，不另做绕行入口。
- 触发词**不区分打字和语音**：打字说「早上好」同样自动播放音乐 + 语音播报（与现有带 `spokenSummary` 的只读结果在打字场景也会播报的行为一致）。

**能力注册（`LocalCapabilityRegistry`）**
- 新增 `morning_brief`：action `play`（`CapabilityRisk.LOW`，非只读但无破坏性）；加入 `inProcessCapabilities`。

**执行（`LocalCapabilityExecutor` 新增分支 `morningBrief()`）**
1. 读当天文件：`File(context.filesDir, "minis-global/shared/morning-brief/${LocalDate.now()}.json")`。
2. **组装播报文本（纯函数 `MorningBriefComposer`，可单测）**——已确认现有云端晨报只含以下内容，快路径不丢项：
   - 日期（X月X日 星期X）
   - 天气一句话（取 `weather`）
   - 新闻：国内/国际/财经各 2–3 条标题（取 `news`）
   - 行情：A 股、美股要点（取 `market`）
   - 提醒事项：优先取今天 `morning_digest_prefs` 的 items；若今天总结尚未生成，则取今日日程 + 待处理提醒（去重）
   - 文件缺失或字段缺失：不报错；仍播日期与提醒事项，并加一句「今天的晨报资料还没准备好」（当前时间早于 07:30 时说明预抓尚未运行）
3. 播放：
   - 音乐：`MusicPlayerController.get(context).playRequest(kind = "none", query = "", artist = "", chart = "")`（空 query 播公共榜单）；若已有 `PLAYING` 会话则不切歌。
   - TTS：用现有朗读入口（`TextToSpeechManager.speak` 或 `ReadAloudPlayer`，音频焦点自动压低音乐）。
   - 音乐失败不影响播报；TTS 不可用只返回文本。
4. 返回给会话的文本结果 = 完整播报内容。

### 5.4 与现有晨报的关系

- 定时任务「晨报预抓 07:30」保持不变，继续写 JSON。
- 若用户早于 07:30 说「早上好」，按缺文件降级处理。

---

## 6. 测试与验收

**JVM 单测（纯函数部分抽离）**
- `MorningDigestPolicyTest`：时间窗 07:59/08:00/10:59/11:00 边界；当天已做不重复；开关关闭不跑；失败重试上限 3。
- `MorningDigestPromptTest` / 输出解析：有效 JSON、空 items、非法 JSON → 失败、超长截断。
- `MorningDigestStoreTest`：按日期存取、7 天清理、lastCutoff 更新。
- `SmsInboxReaderTest`（映射部分）：游标字段映射、截断。
- `DailyFeedTest` 扩展：新 kind `DIGEST` 条目渲染、hidden/muted 生效。
- `MorningBriefComposerTest`：完整 JSON、缺字段、缺文件、提醒事项合并去重。
- `DefaultAssistantRoutesTest`：`早上好`/`早间播报` 命中 `life.morning-brief`；`早上好，帮我写个晨报文案`、`今天有什么新闻` 不误命中。

**真机验收（证据归档 `reports/2026-12-22-morning-digest/`）**
- 装机并授予 `READ_SMS`；制造一条短信 + 一条通知；在 08:00–11:00 内首启 → 会话「晨间提醒」出现消息，今日卡出现「提醒事项」条目；同一天第二次前台不再总结。
- 无值得提醒内容时：不发消息、不写动态。
- 说「早上好」「早间播报」→ 日志/诊断显示命中本地路由（无云端请求），TTS 播报日期/天气/新闻/行情/提醒事项，音乐开始播放。
- 07:30 预抓未完成时缺文件降级正常。

---

## 7. 我替你做的决定（可在阅读时纠正）

1. **会话落点**：专用会话「晨间提醒」（首次自动创建，之后每天追加），不污染其他对话；今日卡条目点击跳到该会话。
2. **无内容时**：不发消息、不写动态，但仍标记当天已总结（避免重复调模型）。
3. **首次运行短信 cutoff**：过去 24 小时；之后用上次成功总结时间。
4. **快路径音乐**：播公共榜单；若已有正在播放的音乐则不切歌。
5. **设置入口**：放在「今日卡」页面顶部（开关 + 短信权限授权按钮）。
6. **模型候选**：按 `resolvedAgentLoopEntries()` 顺序依次尝试，全部失败才算失败。
7. **触达范围**：只写专用会话（并标记未读点）+ 今日卡，不发系统通知。
8. **短信未授权**：照常总结、不算失败；今日卡顶部给授权引导，不弹窗打断。
9. **快路径依赖「助理模式」开关**：沿用现有开关（设备已开启），关闭时回云端。
10. **触发词不分输入方式**：打字或语音说「早上好」「早间播报」都播放音乐 + 语音播报。
11. **总结来源不含通知监听缓存**：只用短信 + 日程/提醒/健康/话题。

---

## 8. 留给实现者确认的细节

- `prefetch.py` 产出 JSON 的确切字段结构（读设备上 `/var/minis/shared/morning-brief/<日期>.json` 或脚本源码）。
- `ProviderRepository` 在无会话场景下把 `ModelEntry` 解析为 `LLMProvider` 的确切 API（复用 `TitleCandidates.providerFor` 时 `sessionId` 传什么）。
- TTS 具体走 `TextToSpeechManager` 还是 `ReadAloudPlayer`，以及与音乐的音频焦点/并发关系。
- 追加消息后是否需要额外刷新会话列表/未读角标（Room Flow 是否已足够）。
- `DailyFeedLoader` 中抽离「原始输入」函数的边界，避免影响现有调用方。
