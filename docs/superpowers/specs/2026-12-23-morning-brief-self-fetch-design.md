# 晨报快路径自抓取数据 —— 设计稿

日期：2026-12-23
状态：待用户确认（已选方案 B：App 内直抓）

---

## 1. 意图与为什么

去掉对设备上定时任务「晨报预抓 07:30」和 `prefetch.py` 的依赖：用户说「早上好 / 早间播报」时，由本地快路径当场抓取天气、新闻、行情并播报。这样晨报完全由 App 自己完成，不再依赖外部脚本和每日定时任务，任何时间点触发都能拿到最新数据。

---

## 2. 目标 / 非目标 / 反目标

**目标**
- 快路径触发时若当天晨报 JSON 不存在，本地并行抓取天气、新闻（国内/国际/财经）、行情（A股/美股），写成与现有预抓相同结构的 `<date>.json` 并缓存。
- 当天已有 JSON 直接复用，不重复抓取。
- 任一类数据抓取失败时省略该类；全部失败时降级为「日期 + 提醒事项 + 今天的晨报资料暂时没取到，稍后再试一次」。
- 设备侧删除定时任务「晨报预抓 07:30」，`prefetch.py` 不再被调用。

**非目标**
- 不改 `MorningBriefComposer` 的播报文本格式（继续吃同一套 JSON 结构）。
- 不改晨间总结（短信/动态）逻辑。
- 不做 iOS 侧。

**反目标**
- 快路径不经过云端模型（保持纯本地）。
- 抓取失败不阻塞播报、不崩溃。
- 不在同一天每次触发都重复抓取。

---

## 3. 约束与现状（实证）

| 事实 | 位置 |
|---|---|
| 快路径入口 `morningBrief()`：读 `<filesDir>/minis-global/shared/morning-brief/<date>.json`；缺失时由 Composer 降级；`beforePrefetch` 判断 07:30 | `LocalCapabilityExecutor.kt:882-914` |
| 预抓 JSON 真实结构（样本归档）：`weather.data{city,parent,temp,humidity,quality,type,high,low,wind}`、`news{domestic,intl,finance:[{title,date}]}`、`market.a_share{s_sh000001,…{name,price,chg,pct}}`、`market.us{gb_dji,…{name,price,pct,time}}` | `reports/2026-12-22-morning-digest/prefetch-2026-12-22-response.json` |
| 定时任务「晨报预抓 07:30」只是 `python3 /var/minis/shared/morning-brief/prefetch.py` | `reports/2026-12-20-conditional-health/device/prefs_before.json` |
| 天气：`WeatherFastAnswer` 已有最近已知位置（`lastKnownLocation`/2s 短定位）+ 高德 Web 天气优先 + Open-Meteo 兜底 + 15 分钟缓存 | `WeatherFastAnswer.kt:222-243,279-350` |
| 新闻：`NewsSearchTool.searchItems(query, range, limit)` 走 Google News RSS（`hl=zh-CN&gl=CN`）；空 query 返回空列表 | `NewsSearchTool.kt:155-168,246-269` |
| 行情：`StockQuoteTool` 走新浪 `hq.sinajs.cn`（GBK + Referer），目前只解析 A 股 `s_` 前缀；美股 `gb_` 同源但未支持 | `StockQuoteTool.kt:35-36,189-201` |

---

## 4. 考虑过的方案

| 方案 | 说明 | 取舍 |
|---|---|---|
| A. 快路径现跑 `prefetch.py` | 去掉定时任务，当天缺文件时现场 `python3 prefetch.py` | 数据源不变、改动小；但仍依赖设备上的脚本，首次播报要等脚本跑完 |
| **B. App 内直抓（已选）** | 快路径里用 Kotlin 现场抓天气/新闻/行情，写当天 JSON 缓存 | 彻底脱离设备脚本与定时任务；需要实现解析并真机验证数据源可达性 |
| C. 保留定时任务作兜底 | 定时任务照旧，快路径只补缺 | 用户明确不需要 |

用户选择：**B**。

---

## 5. 设计

### 5.1 新增 `MorningBriefFetcher`（`assistant/execution/MorningBriefFetcher.kt`）

`suspend fun fetch(context: Context, now: Long): JSONObject?`：三块并行抓取，单块失败则省略该块（不整体失败）；全部失败返回 `null`。

- **天气**：复用 `WeatherFastAnswer` 的定位与数据源。在 `WeatherFastAnswer` 上新增 internal 结构化入口（返回与预抓一致的 `weather.data` JSON），不改现有「查天气」快答行为：
  - 位置：`lastKnownLocation` → 2s 短定位；没有位置就省略天气。
  - 数据：高德 Web 天气优先（`lives[0]` 的 city/weather/temperature/humidity/winddirection/windpower），失败退 Open-Meteo（current 温度 + daily 最高/最低）。
  - 输出：`{"weather":{"data":{city,type,temp,humidity,wind[,high,low]},"source":"amap|open-meteo"}}`。
- **新闻**：`NewsSearchTool.searchItems(query, range = "24h", limit = 3)`，三个 query 分别取三类：`国内新闻`、`国际新闻`、`财经新闻`；返回 `null`（数据源不可达）视为该类失败并省略；映射为 `news{domestic,intl,finance:[{title,date}]}`。
  - Google News 在设备网络下的可达性需真机验证；若不可达，实现时改用国内可达 RSS 源并在交付说明里写明。
- **行情**：一次请求新浪 `https://hq.sinajs.cn/list=s_sh000001,s_sz399001,s_sz399006,s_sh000300,gb_dji,gb_ixic,gb_inx`（GBK + Referer）。解析 `s_` 前缀（复用 `StockQuoteTool.parseQuotes` 思路）与 `gb_` 前缀（美股：name/price/pct，字段顺序以真机响应为准，实现时实测校准），输出 `market.a_share` / `market.us`，与现有 JSON 结构一致。
- 并行用 `coroutineScope + async`，总耗时 ≈ 最慢一块（约 1–3 秒）。

### 5.2 `morningBrief()` 改造（`LocalCapabilityExecutor.kt`）

1. 读当天缓存文件 `<filesDir>/minis-global/shared/morning-brief/<date>.json`，存在且非空 → 直接用。
2. 不存在 → 调 `MorningBriefFetcher.fetch()`；非空则写入该路径（先写临时文件再 rename，避免半截 JSON），然后照常交给 `MorningBriefComposer`。
3. 抓取全部失败 → `briefJson = null`，Composer 走降级：日期 + 提醒事项 +「今天的晨报资料暂时没取到，稍后再试一次。」
4. 移除 `beforePrefetch`（07:30 预抓时间点）语义与文案。
5. 音乐、TTS、trace 不变；trace 里增加抓取结果标记（如 `fetched=true/false`）。
6. 播报稿标点按 5.3 规则输出。

### 5.3 播报稿标点规则（TTS 连续播放）

TTS 按 `SpeechSentenceSplitter.SENTENCE_ENDERS`（`。！？.!?\n`）切句，每句单独合成/播放，句间停顿长（minimax 尤其明显）。因此播报稿约定：**句号/感叹号/换行只出现在一类信息结束处**，类内用逗号、顿号、分号连接。

- 开头问候与日期合并为一句：`早上好，今天是X月X日 星期X。`（去掉 `！`）
- 提醒事项不换行、不用 `- ` 列表：`今日提醒事项：a；b；c。`
- 天气/新闻/行情各自以句号结束，类间保留换行（位于句号之后，不产生额外切句）；类内不得出现句号/感叹号/换行
- 新闻条目、行情条目之间继续用 `；` 分隔

### 5.4 设备侧清理（设备上线后执行）

- 删除定时任务「晨报预抓 07:30」（scheduled tasks 配置）。
- `/var/minis/shared/morning-brief/prefetch.py` 不再被调用；保留或删除均可，旧日期 JSON 文件无影响。

---

## 6. 测试与验收

**JVM 单测**
- `MorningBriefFetcherTest`：新浪 `s_`/`gb_` 响应解析、天气 JSON 映射、新闻条目映射、单类失败省略、全部失败返回 null。
- 缓存逻辑：当天已有文件不触发抓取；写入用临时文件 rename。

**真机验收（证据归档 `reports/2026-12-23-morning-brief-fetch/`）**
- 删除设备定时任务并移走当天 JSON 后，说「早上好」：本地抓取生成 JSON，播报含天气、新闻、行情；trace 显示 `fetched=true`。
- 再说「早间播报」：直接复用缓存（trace 显示 `fetched=false`，无重复网络请求）。
- 断网或单类失败：对应项省略，其余照常播报，不崩溃。
- 设备定时任务列表里不再有「晨报预抓 07:30」。

---

## 7. 我替你做的决定（可在阅读时纠正）

1. **缓存**：按天缓存——当天第一次触发抓取并写 `<date>.json`，当天后续触发直接复用（不设 TTL）。
2. **新闻源**：先用现有 `NewsSearchTool`（Google News RSS）三类 query；真机不可达时实现中换国内可达源并说明。
3. **天气**：沿用高德优先 / Open-Meteo 兜底；无定位权限或无最近位置时省略天气。
4. **移除 07:30 时间判断**：任何时间说「早上好」都能现场抓取并播报。
5. **设备清理**：定时任务删除留到设备上线后执行（当前设备离线）。
