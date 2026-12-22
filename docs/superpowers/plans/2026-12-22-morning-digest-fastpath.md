# 晨间提醒总结 + 晨报快路径 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 每天 08:00–11:00 首次打开 App 时用云端单轮模型从短信与动态来源里总结值得提醒的事项，有内容则写入专用会话与今日卡；说「早上好」「早间播报」走本地快路径播报晨报并播放音乐。

**Architecture:** 新增 `proactive` 下的 `SmsInboxReader`、`MorningDigest`（纯逻辑）、`MorningDigestStore`、`MorningDigestSummarizer`、`MorningDigestRunner`，由 `MinisApp.onCreate` 安装 `ProcessLifecycleOwner` 监听；结果写入 `ChatRepository` 专用会话 + `MorningDigestStore`，由 `DailyFeedLoader` 读入 `DailyFeedBuilder` 的新 `DIGEST` 类型。晨报快路径在 `DefaultAssistantRoutes` + `LocalCapabilityRegistry` + `LocalCapabilityExecutor` 新增 `morning_brief/play`，读 `<filesDir>/minis-global/shared/morning-brief/<日期>.json`，纯函数 `MorningBriefComposer` 拼播报文本，执行器启动音乐，`LocalSpokenSummary` 交给现有 `announceSummary` 播报。

**Tech Stack:** Kotlin、Android（ContentResolver/SharedPreferences/ProcessLifecycleOwner）、org.json、JUnit4（JVM 单测）。

**Spec:** `docs/superpowers/specs/2026-12-22-morning-digest-fastpath-design.md`

## Global Constraints

- 所有用户可见文案用中文；代码注释沿用项目风格（简短、说明为什么）。
- 单测任务：`:app:testGithubPerfUnitTest`，必须带 `GRADLE_USER_HOME=D:\Moved\.gradle`：
  `cmd /c set "GRADLE_USER_HOME=D:\Moved\.gradle" && cd /d D:\minis-src\src\android && call .\gradlew.bat :app:testGithubPerfUnitTest --tests "<FQCN>" --console=plain`
- 短信原文与通知正文不落盘；只持久化模型产出的 `DigestItem`。
- 时间窗 `[08:00, 11:00)` 本地时区；每天最多一次成功总结；失败重试每天最多 3 次。
- 快路径 `keywords` 必须留空，只靠锚定 `patterns` 命中（`AssistantRouteMatcher` 关键词单独命中即算命中）。
- 会话消息 partsJson 形状固定为 `[{"type":"text","value":"..."}]`（键是 `value` 不是 `text`）。
- 提交信息用中文短句，结尾带 `Co-Authored-By: Claude Code <noreply@anthropic.com>`。

## Review Focus

1. 短信/摘要文本含换行、双引号、反斜杠 → `MorningDigestMessage.partsJson` 必须正确转义，会话气泡显示原文。
2. 模型返回被 ```` ```json ```` 围栏包裹或前后带解释文字 → `MorningDigestParser.parse` 仍能解析出 items，而不是失败重试。
3. 晨报 JSON 字段缺失或类型不符（`news` 是字符串不是数组、`weather` 为 null、整个文件损坏）→ `MorningBriefComposer.compose` 不崩溃，缺项省略。
4. 同一天重复前台 / 两个 ON_START 并发 → `MorningDigestPolicy.shouldRun` 与 `running` 守卫保证不重复调用模型、不重复发消息。
5. 用户已有音乐正在播放时「早上好」→ 不切歌（`shouldStartMusic(isPlaying)` 为 false）。

---

### Task 1: 短信读取 `SmsInboxReader` + `READ_SMS` 权限

**Files:**
- Modify: `src/android/app/src/main/AndroidManifest.xml`（`READ_CALENDAR` 附近加 `<uses-permission android:name="android.permission.READ_SMS" />`）
- Create: `src/android/app/src/main/java/com/openminis/app/proactive/SmsInboxReader.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/proactive/SmsInboxReaderTest.kt`

**Interfaces:**
- Produces: `data class SmsInput(val id: Long, val address: String, val body: String, val dateMs: Long)`；`object SmsInboxReader { const val MAX_MESSAGES = 100; const val MAX_BODY_CHARS = 500; fun hasPermission(context: Context): Boolean; fun readSince(context: Context, cutoffMs: Long, limit: Int = MAX_MESSAGES): List<SmsInput>; internal fun toCandidates(messages: List<SmsInput>, cutoffMs: Long, limit: Int = MAX_MESSAGES, maxBodyChars: Int = MAX_BODY_CHARS): List<SmsInput> }`

- [ ] **Step 1: Write the failing test** — `SmsInboxReaderTest.kt`

```kotlin
package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Test

class SmsInboxReaderTest {
    @Test
    fun `toCandidates filters by cutoff, sorts newest first, truncates and caps`() {
        val messages = listOf(
            SmsInput(1, "10086", "old", 999),
            SmsInput(2, "10010", "a".repeat(600), 2_000),
            SmsInput(3, "95588", "at-cutoff", 1_000),
            SmsInput(4, "1069", "newest", 3_000),
        )
        val out = SmsInboxReader.toCandidates(messages, cutoffMs = 1_000, limit = 2, maxBodyChars = 500)
        assertEquals(listOf(4L, 2L), out.map { it.id })
        assertEquals(500, out[1].body.length)
        assertEquals(3_000L, out[0].dateMs)
        assertEquals("1069", out[0].address)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cmd /c set "GRADLE_USER_HOME=D:\Moved\.gradle" && cd /d D:\minis-src\src\android && call .\gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.proactive.SmsInboxReaderTest" --console=plain`
Expected: 编译失败（`SmsInboxReader` 未定义）。

- [ ] **Step 3: Implement `SmsInboxReader.kt` 与 Manifest 权限**

`readSince`：无 `READ_SMS` 权限时 `AppLogger.info` 并返回空列表；否则 `context.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, arrayOf(_ID, ADDRESS, BODY, DATE), "date >= ?", arrayOf(cutoffMs.toString()), "date DESC")`，逐行构造 `SmsInput`（`getString(...).orEmpty()`），读完调用 `toCandidates`；整体包 `runCatching`，失败 `AppLogger.warning` 返回空列表。`toCandidates`：过滤 `dateMs >= cutoffMs`、按 `dateMs` 降序、`take(limit)`、`body.take(maxBodyChars)`。

- [ ] **Step 4: Run test to verify it passes** — 同上命令，Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/AndroidManifest.xml src/android/app/src/main/java/com/openminis/app/proactive/SmsInboxReader.kt src/android/app/src/test/java/com/openminis/app/proactive/SmsInboxReaderTest.kt
git commit -m "feat(proactive): 短信收件箱读取与 READ_SMS 权限"
```

---

### Task 2: `MorningDigest` 纯逻辑（策略 / Prompt / 解析 / 消息格式）

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/proactive/MorningDigest.kt`
- Modify: `src/android/app/src/main/java/com/openminis/app/proactive/DailyFeedLoader.kt`（新增 `DailyFeedInputs` 与 `suspend fun loadInputs(context, now)`；`load` 改为复用 `loadInputs`，行为不变）
- Test: `src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestTest.kt`

**Interfaces:**
- Consumes: `SmsInput`（Task 1）；`CalendarEventInput/ReminderInput/HealthInput/TopicFollowUpInput`（`DailyFeed.kt`/`TopicTracker.kt` 已有）。
- Produces:
  - `data class DailyFeedInputs(val events: List<CalendarEventInput> = emptyList(), val reminders: List<ReminderInput> = emptyList(), val health: HealthInput? = null, val topics: List<TopicFollowUpInput> = emptyList())`
  - `suspend fun DailyFeedLoader.loadInputs(context: Context, now: Long = System.currentTimeMillis()): DailyFeedInputs`
  - `data class DigestItem(val title: String, val detail: String = "", val source: String = "", val timeHint: String = "")`
  - `internal object MorningDigestPolicy { const val WINDOW_START_HOUR = 8; const val WINDOW_END_HOUR = 11; const val MAX_ATTEMPTS_PER_DAY = 3; fun dateKey(nowMs: Long, zone: ZoneId): String; fun shouldRun(nowMs: Long, zone: ZoneId, lastDigestDate: String?, attemptsToday: Int, enabled: Boolean, running: Boolean): Boolean }`
  - `internal object MorningDigestPrompt { fun system(): String; fun user(sms: List<SmsInput>, inputs: DailyFeedInputs, nowMs: Long, zone: ZoneId): String }`
  - `internal object MorningDigestParser { const val MAX_ITEMS = 8; fun parse(raw: String): List<DigestItem>? }`
  - `internal object MorningDigestMessage { fun format(dateLabel: String, items: List<DigestItem>): String; fun partsJson(text: String): String }`

- [ ] **Step 1: Write the failing tests** — `MorningDigestTest.kt`

```kotlin
package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class MorningDigestTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(h: Int, m: Int) = ZonedDateTime.of(2026, 12, 22, h, m, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `shouldRun only inside 08 to 11 window and once per day`() {
        assertFalse(MorningDigestPolicy.shouldRun(at(7, 59), zone, null, 0, true, false))
        assertTrue(MorningDigestPolicy.shouldRun(at(8, 0), zone, null, 0, true, false))
        assertTrue(MorningDigestPolicy.shouldRun(at(10, 59), zone, null, 0, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(11, 0), zone, null, 0, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, "2026-12-22", 0, true, false))
        assertTrue(MorningDigestPolicy.shouldRun(at(9, 0), zone, "2026-12-21", 0, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, null, 3, true, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, null, 0, false, false))
        assertFalse(MorningDigestPolicy.shouldRun(at(9, 0), zone, null, 0, true, true))
    }

    @Test
    fun `parser accepts fenced json, empty items, rejects garbage`() {
        val fenced = "```json\n{\"items\":[{\"title\":\"交电费\",\"detail\":\"今天截止\",\"source\":\"sms\"}]}\n```"
        assertEquals(listOf(DigestItem("交电费", "今天截止", "sms", "")), MorningDigestParser.parse(fenced))
        assertEquals(emptyList<DigestItem>(), MorningDigestParser.parse("{\"items\":[]}"))
        assertNull(MorningDigestParser.parse("not json at all"))
        assertNull(MorningDigestParser.parse("{\"other\":1}"))
        val noTitle = MorningDigestParser.parse("{\"items\":[{\"detail\":\"x\"},{\"title\":\"ok\"}]}")
        assertEquals(listOf(DigestItem("ok")), noTitle)
        val many = (1..12).joinToString(",") { "{\"title\":\"t$it\"}" }
        assertEquals(MorningDigestParser.MAX_ITEMS, MorningDigestParser.parse("{\"items\":[$many]}")!!.size)
    }

    @Test
    fun `format renders markdown and partsJson escapes quotes and newlines`() {
        val text = MorningDigestMessage.format(
            "12月22日",
            listOf(
                DigestItem("交电费", "今天截止", "sms"),
                DigestItem("牙医", "", "calendar"),
            ),
        )
        assertEquals(
            "### 早上好，今天值得留意的事（12月22日）\n\n" +
                "- **交电费**：今天截止（来源：短信）\n" +
                "- **牙医**（来源：日程）",
            text,
        )
        val json = MorningDigestMessage.partsJson("说\"你好\"\n第二行")
        assertEquals("""[{"type":"text","value":"说\"你好\"\n第二行"}]""", json)
    }

    @Test
    fun `prompt includes every source section`() {
        val inputs = DailyFeedInputs(
            events = listOf(CalendarEventInput(1, "牙医", at(9, 30), null, false, "诊所")),
            reminders = listOf(ReminderInput("r1", "交电费", null, at(15, 0), ReminderState.PENDING)),
            health = HealthInput(stepsYesterday = 5000, sleepLastNightMinutes = 440),
            topics = listOf(TopicFollowUpInput("t1", "tp1", "AI", "新模型发布", "摘要", null, at(7, 0), at(7, 0), null)),
        )
        val prompt = MorningDigestPrompt.user(
            sms = listOf(SmsInput(1, "10086", "话费余额不足", at(8, 2))),
            inputs = inputs,
            nowMs = at(8, 15),
            zone = zone,
        )
        assertTrue(prompt.contains("话费余额不足"))
        assertTrue(prompt.contains("牙医"))
        assertTrue(prompt.contains("交电费"))
        assertTrue(prompt.contains("5000"))
        assertTrue(prompt.contains("新模型发布"))
        assertTrue(MorningDigestPrompt.system().contains("items"))
        assertNotNull(MorningDigestPrompt.system())
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.proactive.MorningDigestTest"`，Expected: 编译失败。

- [ ] **Step 3: Implement `DailyFeedLoader.kt` 的 `DailyFeedInputs/loadInputs` 与 `MorningDigest.kt`**

- `DailyFeedLoader.kt`：新增 `data class DailyFeedInputs(...)`；新增 `suspend fun loadInputs(context, now = System.currentTimeMillis()): DailyFeedInputs = withContext(Dispatchers.IO) { ... }`，内部复用现有 `readCalendarEvents/readReminders/readHealth/TopicTracker.loadFollowUps` 及同样的 `runCatching` 兜底；`load` 改为调用 `loadInputs` 取 `events/reminders/health/topics`（行为不变）。
- `MorningDigestPolicy.dateKey`：`Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()`（yyyy-MM-dd）。`shouldRun`：`enabled && !running && attemptsToday < MAX_ATTEMPTS_PER_DAY && lastDigestDate != dateKey && hour in WINDOW_START_HOUR until WINDOW_END_HOUR`。
- `MorningDigestPrompt.system()`：中文系统提示，说明只挑今天真正值得提醒的事项、忽略广告/验证码/营销/闲聊，无内容返回空数组，严格输出 `{"items":[{"title":"...","detail":"...","source":"sms|calendar|reminder|health|topic","timeHint":"..."}]}`，不要任何额外文字。
- `MorningDigestPrompt.user(...)`：按「当前时间 / 短信 / 日程 / 提醒 / 健康 / 话题后续」分节列出；短信行 `- [HH:mm] 发送方：正文`；日程只取今天的事件（`startMs` 落在当天），提醒取 PENDING/DELIVERING 且当天；健康有值才出现；话题取 title/detail。空节写「无」或省略。
- `MorningDigestParser.parse`：去首尾空白；若含 ` ``` ` 取围栏内文本；截取第一个 `{` 到最后一个 `}`；`JSONObject` 解析失败返回 null；必须有 `JSONArray` `items`，否则 null；逐项要求 `title` 非空，`detail/source/timeHint` 缺省 `""`；最多 `MAX_ITEMS` 项。
- `MorningDigestMessage.format`：标题行 `### 早上好，今天值得留意的事（{dateLabel}）` + 空行 + 每条 `- **title**` + `：detail`（detail 非空时）+ `（来源：X）`（source 非空时，映射 `sms→短信、calendar→日程、reminder→提醒、health→健康、topic→话题、job→后台任务`，其余原样）。`partsJson`：`JSONArray().put(JSONObject().put("type","text").put("value", text)).toString()`。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/proactive/MorningDigest.kt src/android/app/src/main/java/com/openminis/app/proactive/DailyFeedLoader.kt src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestTest.kt
git commit -m "feat(proactive): 晨间总结策略、提示词、解析与消息格式"
```

---

### Task 3: `MorningDigestStore`（持久化 / 编码 / 7 天清理）

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/proactive/MorningDigestStore.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestStoreCodecTest.kt`

**Interfaces:**
- Produces: `object MorningDigestStore { const val PREFS = "morning_digest_prefs"; fun isEnabled(context): Boolean; fun setEnabled(context, enabled: Boolean); fun lastDigestDate(context): String?; fun lastCutoffMs(context): Long; fun attemptsToday(context, dateKey: String): Int; fun recordAttempt(context, dateKey: String): Int; fun markDone(context, dateKey: String, cutoffMs: Long); fun sessionId(context): String?; fun saveSessionId(context, sessionId: String); fun loadItems(context, dateKey: String): List<DigestItem>; fun saveItems(context, dateKey: String, items: List<DigestItem>); internal fun encodeItems(items: List<DigestItem>): String; internal fun decodeItems(raw: String): List<DigestItem>; internal fun pruneDates(dates: Set<String>, today: String, keepDays: Int = 7): Set<String> }`

- [ ] **Step 1: Write the failing test** — `MorningDigestStoreCodecTest.kt`

```kotlin
package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Test

class MorningDigestStoreCodecTest {
    @Test
    fun `items round trip through json`() {
        val items = listOf(DigestItem("交电费", "今天截止", "sms", "15:00"), DigestItem("牙医"))
        assertEquals(items, MorningDigestStore.decodeItems(MorningDigestStore.encodeItems(items)))
        assertEquals(emptyList<DigestItem>(), MorningDigestStore.decodeItems("broken"))
    }

    @Test
    fun `pruneDates keeps seven days including today`() {
        val dates = setOf("2026-12-15", "2026-12-16", "2026-12-22", "2026-12-23")
        assertEquals(
            setOf("2026-12-16", "2026-12-22"),
            MorningDigestStore.pruneDates(dates, today = "2026-12-22", keepDays = 7),
        )
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.proactive.MorningDigestStoreCodecTest"`，Expected: 编译失败。

- [ ] **Step 3: Implement `MorningDigestStore.kt`**

- SharedPreferences：`enabled` 默认 true；`last_digest_date`；`last_cutoff_ms` 默认 0；`attempts_date` + `attempts_count`；`session_id`；`items_<dateKey>`。
- `attemptsToday`：`attempts_date == dateKey` 才返回 `attempts_count`，否则 0。`recordAttempt`：日期不同则从 1 开始，否则 +1，写回并返回新值。
- `markDone`：写 `last_digest_date=dateKey`、`last_cutoff_ms=cutoffMs`、`attempts_count=0`、`attempts_date=dateKey`。
- `saveItems`：扫描 `prefs.all.keys` 中以 `items_` 开头的键得到已有日期集合，`pruneDates(existing + dateKey, dateKey)` 后删除不在集合内的 `items_<old>`，再写 `items_<dateKey>`。
- `encodeItems/decodeItems`：JSON 数组，元素 `{"title","detail","source","timeHint"}`；解析失败返回空列表。
- `pruneDates`：`LocalDate.parse`，保留 `date >= today.minusDays(keepDays - 1) && date <= today`；解析失败的日期丢弃。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/proactive/MorningDigestStore.kt src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestStoreCodecTest.kt
git commit -m "feat(proactive): 晨间总结偏好存储与摘要编解码"
```

---

### Task 4: 云端单轮总结 `MorningDigestSummarizer`

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/proactive/MorningDigestSummarizer.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestSummarizerTest.kt`

**Interfaces:**
- Consumes: `MorningDigestPrompt`、`MorningDigestParser`、`DigestItem`（Task 2）；`ProviderRepository.resolvedAgentLoopEntries()`、`TitleCandidates.providerFor(repo, context, entry, sessionId)`、`LLMProvider.sendMessage(messages, systemPrompt, maxTokens, temperature, thinkingLevel)`。
- Produces: `object MorningDigestSummarizer { suspend fun summarize(context: Context, sms: List<SmsInput>, inputs: DailyFeedInputs, nowMs: Long): List<DigestItem>?; internal suspend fun <T, R : Any> walk(entries: List<T>, tryOne: suspend (T) -> R?): R? }`

- [ ] **Step 1: Write the failing test** — `MorningDigestSummarizerTest.kt`

```kotlin
package com.openminis.app.proactive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MorningDigestSummarizerTest {
    @Test
    fun `walk falls through throwing and null candidates to the first usable result`() = runBlocking {
        val calls = mutableListOf<Int>()
        val result = MorningDigestSummarizer.walk(listOf(1, 2, 3, 4)) { entry ->
            calls += entry
            when (entry) {
                1 -> throw IllegalStateException("boom")
                2 -> null
                else -> listOf(DigestItem("hit$entry"))
            }
        }
        assertEquals(listOf(DigestItem("hit3")), result)
        assertEquals(listOf(1, 2, 3), calls)
    }

    @Test
    fun `walk returns null when every candidate fails`() = runBlocking {
        assertNull(MorningDigestSummarizer.walk(listOf(1, 2)) { null })
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.proactive.MorningDigestSummarizerTest"`，Expected: 编译失败。

- [ ] **Step 3: Implement `MorningDigestSummarizer.kt`**

- `walk`：顺序遍历 `entries`，`runCatching { tryOne(e) }.getOrNull()` 非 null 即返回；全部失败返回 null（`CancellationException` 要重新抛出，参考 `TitleCandidates.isRealCancellation` 的判断或直接只吞普通异常）。
- `summarize`：`context.applicationContext as? MinisApp` 为空或 `!subsystemsReady()` 返回 null；`repo.resolvedAgentLoopEntries()` 为空返回 null；构造 `userPrompt = MorningDigestPrompt.user(sms, inputs, nowMs, ZoneId.systemDefault())`；`walk(entries)` 中每项：`TitleCandidates.providerFor(repo, context, entry, sessionId = "morning-digest") ?: return@walk null`，`provider.sendMessage(listOf(LLMMessage(role = LLMMessage.Role.USER, content = userPrompt)), systemPrompt = MorningDigestPrompt.system(), maxTokens = 600, temperature = null, thinkingLevel = ThinkingLevel.OFF)`，`MorningDigestParser.parse(response.text)`（解析失败返回 null 让 walk 试下一个候选）。全部失败记 `AppLogger.warning` 返回 null。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/proactive/MorningDigestSummarizer.kt src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestSummarizerTest.kt
git commit -m "feat(proactive): 云端单轮模型总结晨间提醒"
```

---

### Task 5: `DailyFeed` 新增 `DIGEST` 类型与 `DailyFeedLoader` 接入

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/proactive/DailyFeed.kt`（`DailyFeedKind` 加 `DIGEST("digest")`；新增 `DigestItemInput`；`DailyFeedBuilder.build` 加参数 `digestItems: List<DigestItemInput> = emptyList()` 并产出条目）
- Modify: `src/android/app/src/main/java/com/openminis/app/proactive/DailyFeedLoader.kt`（`load` 里从 `MorningDigestStore` 读今天 `items` 并传给 `build(digestItems = ...)`）
- Test: `src/android/app/src/test/java/com/openminis/app/proactive/DailyFeedTest.kt`（追加用例）

**Interfaces:**
- Consumes: `MorningDigestStore.loadItems/sessionId`（Task 3）、`DigestItem`（Task 2）、`DailyFeedInputs`/`loadInputs`（Task 2 已定义）。
- Produces: `enum class DailyFeedKind { ..., DIGEST("digest") }`；`data class DigestItemInput(val id: String, val title: String, val detail: String? = null, val sourceLabel: String = "提醒事项", val timeMs: Long? = null, val sessionId: String? = null)`。

- [ ] **Step 1: Write the failing tests** — 在 `DailyFeedTest.kt` 追加

```kotlin
@Test
fun `digest items render as important reminder entries linking to the digest session`() {
    val card = DailyFeedBuilder.build(
        now = now,
        zone = zone,
        digestItems = listOf(
            DigestItemInput(id = "0", title = "交电费", detail = "今天截止", sessionId = "sess-1"),
            DigestItemInput(id = "1", title = "快递到驿站"),
        ),
    )
    val digest = card.items.filter { it.kind == DailyFeedKind.DIGEST }
    assertEquals(2, digest.size)
    assertTrue(digest.all { it.important })
    assertEquals("提醒事项", digest.first().sourceLabel)
    assertEquals(DailyFeedAction.OpenChat("sess-1"), digest.first { it.title == "交电费" }.action)
    assertEquals(null, digest.first { it.title == "快递到驿站" }.action)
}

@Test
fun `digest kind respects mute and hidden filters`() {
    val muted = DailyFeedBuilder.build(
        now = now,
        zone = zone,
        digestItems = listOf(DigestItemInput(id = "0", title = "交电费")),
        mutedKinds = setOf(DailyFeedKind.DIGEST),
    )
    assertTrue(muted.items.none { it.kind == DailyFeedKind.DIGEST })
    assertEquals(1, muted.hiddenCount)
    val hidden = DailyFeedBuilder.build(
        now = now,
        zone = zone,
        digestItems = listOf(DigestItemInput(id = "0", title = "交电费")),
        hiddenKeys = setOf("digest:${cardDateKey()}:0"),
    )
    assertTrue(hidden.items.none { it.kind == DailyFeedKind.DIGEST })
}
```

（`cardDateKey()` 用 `java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()`，可写成私有辅助函数 `private fun cardDateKey() = "2026-12-20"` 对应本测试类的 `now`。）

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.proactive.DailyFeedTest"`，Expected: 编译失败。

- [ ] **Step 3: Implement**

- `DailyFeed.kt`：枚举加 `DIGEST("digest")`；新增 `DigestItemInput`；`build` 参数表在 `topics` 之后、`hiddenKeys` 之前加 `digestItems: List<DigestItemInput> = emptyList()`；在话题段之后、`val filtered = ...` 之前生成条目：`key = "digest:$dateKey:${d.id}"`、`kind = DailyFeedKind.DIGEST`、`sourceLabel = d.sourceLabel`、`title = d.title`、`detail = d.detail?.trim()?.takeIf { it.isNotBlank() }?.take(160)`、`timeText = d.timeMs?.let(::displayTime) ?: "今天"`、`timeMs = d.timeMs`、`important = true`、`action = d.sessionId?.let { DailyFeedAction.OpenChat(it) }`。
- `DailyFeedLoader.kt`：`load` 中已有 `inputs = loadInputs(app, now)`，再加 `digestItems`：从 `MorningDigestStore` 读今天 `items` 映射为 `DigestItemInput(id = index.toString(), title = item.title, detail = item.detail.ifBlank { null }, sessionId = MorningDigestStore.sessionId(app))`，传给 `build(digestItems = ...)`。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS（既有 DailyFeedTest 用例也不能回归）。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/proactive/DailyFeed.kt src/android/app/src/main/java/com/openminis/app/proactive/DailyFeedLoader.kt src/android/app/src/test/java/com/openminis/app/proactive/DailyFeedTest.kt
git commit -m "feat(proactive): 动态卡新增提醒事项类型并接入晨间总结"
```

---

### Task 6: `MorningDigestRunner` 编排与 `MinisApp` 安装

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/proactive/MorningDigestRunner.kt`
- Modify: `src/android/app/src/main/java/com/openminis/app/MinisApp.kt`（`UpdateAutoChecker.install(this)` 之后加 `runCatching { com.openminis.app.proactive.MorningDigestRunner.install(this) }.onFailure { Log.w("MinisApp", "morning digest install failed: ${it.message}") }`）
- Test: `src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestRunnerTest.kt`

**Interfaces:**
- Consumes: Task 1–5 全部；`ChatRepository.createSession(modelId, title)`、`ChatRepository.getSession(id)`、`ChatRepository.appendMessage(sessionId, role, partsJson)`、`SessionUnreadStore.markUnread(sessionId)`、`MinisApp.chatRepositoryOrNull`、`MinisApp.providerRepository`、`MinisApp.subsystemsReady()`。
- Produces: `object MorningDigestRunner { fun install(context: Context); suspend fun maybeRun(context: Context, now: Long = System.currentTimeMillis()): Boolean; internal fun dateLabel(dateKey: String): String }`

- [ ] **Step 1: Write the failing test** — `MorningDigestRunnerTest.kt`

```kotlin
package com.openminis.app.proactive

import org.junit.Assert.assertEquals
import org.junit.Test

class MorningDigestRunnerTest {
    @Test
    fun `dateLabel formats a yyyy-MM-dd date for the message title`() {
        assertEquals("12月22日", MorningDigestRunner.dateLabel("2026-12-22"))
        assertEquals("1月5日", MorningDigestRunner.dateLabel("2027-01-05"))
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.proactive.MorningDigestRunnerTest"`，Expected: 编译失败。

- [ ] **Step 3: Implement `MorningDigestRunner.kt` 并在 `MinisApp.kt` 安装**

- `install`：幂等（`@Volatile installed`），`ProcessLifecycleOwner.get().lifecycle.addObserver(DefaultLifecycleObserver { onStart -> scope.launch { maybeRun(app) } })`，`scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)`。
- `maybeRun`：用 `MorningDigestPolicy.shouldRun`（`lastDigestDate = MorningDigestStore.lastDigestDate(app)`、`attemptsToday = MorningDigestStore.attemptsToday(app, dateKey)`、`enabled = MorningDigestStore.isEnabled(app)`、`running = running.get()`）先判；再用 `running.compareAndSet(false, true)` 守卫，`try/finally` 复位。
  - `cutoff = MorningDigestStore.lastCutoffMs(app).takeIf { it > 0 } ?: (now - 24h)`
  - `sms = SmsInboxReader.readSince(app, cutoff)`；`inputs = DailyFeedLoader.loadInputs(app, now)`；`items = MorningDigestSummarizer.summarize(app, sms, inputs, now)`
  - `items == null` → `recordAttempt(app, dateKey)`，`AppLogger.warning`，返回 false。
  - 成功 → `MorningDigestStore.markDone(app, dateKey, now)`；`items.isEmpty()` → `AppLogger.info`，返回 true（不发消息不写动态）。
  - `items` 非空 → `saveItems(app, dateKey, items)`；`sessionId = ensureSession(app)`；`repo.appendMessage(sessionId, "assistant", MorningDigestMessage.partsJson(MorningDigestMessage.format(dateLabel(dateKey), items)))`；`SessionUnreadStore.markUnread(sessionId)`；日志 `delivered items=… session=…`。
- `ensureSession(app)`：已有 `sessionId` 且 `chatRepositoryOrNull.getSession(id) != null` 则复用；否则 `createSession(modelId = providerRepository.resolvedAgentLoopEntries().firstOrNull()?.id ?: "", title = "晨间提醒")`，`saveSessionId` 后返回新 id；`MinisApp`/`chatRepositoryOrNull` 为空返回空串（调用方跳过会话投递但仍写动态）。
- `dateLabel`：`LocalDate.parse(dateKey)` → `"${monthValue}月${dayOfMonth}日"`。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/proactive/MorningDigestRunner.kt src/android/app/src/main/java/com/openminis/app/MinisApp.kt src/android/app/src/test/java/com/openminis/app/proactive/MorningDigestRunnerTest.kt
git commit -m "feat(proactive): 首次前台激活触发晨间总结并投递到会话与动态"
```

---

### Task 7: 今日卡顶部「晨间提醒」设置区（开关 + 短信授权）

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/ui/settings/PocketTodayScreen.kt`（`TodayContent` 的 `LazyColumn` 中 `SummaryCard` 之后加 `item { MorningDigestSettingsCard() }`；文件末尾新增私有 `@Composable private fun MorningDigestSettingsCard()`）

**Interfaces:**
- Consumes: `MorningDigestStore.isEnabled/setEnabled`（Task 3）、`SmsInboxReader.hasPermission`（Task 1）。

- [ ] **Step 1: Implement `MorningDigestSettingsCard()`**

用 `remember { mutableStateOf(MorningDigestStore.isEnabled(context)) }`、`remember { mutableStateOf(SmsInboxReader.hasPermission(context)) }`、`rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasSms = it }`。卡片样式沿用 `FeedEmptyCard`（圆角 14.dp、`ChatColors.secondaryBg`、水平 16.dp / 垂直 14.dp）：标题「晨间提醒」，副标题「每天 08:00–11:00 首次打开时，从短信、日程、提醒、健康、话题中总结值得提醒的事」，右侧 `Switch`；未授权时显示一行「未授权读取短信，总结将不包含短信」+ `TextButton("授权读取短信")` 调 `permissionLauncher.launch(Manifest.permission.READ_SMS)`。所需 import：`android.Manifest`、`androidx.activity.compose.rememberLauncherForActivityResult`、`androidx.activity.result.contract.ActivityResultContracts`、`androidx.compose.material3.Switch`。

- [ ] **Step 2: 编译验证**

Run: `cmd /c set "GRADLE_USER_HOME=D:\Moved\.gradle" && cd /d D:\minis-src\src\android && call .\gradlew.bat :app:compileGithubPerfKotlin --console=plain`
Expected: BUILD SUCCESSFUL。

- [ ] **Step 3: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/ui/settings/PocketTodayScreen.kt
git commit -m "feat(ui): 今日卡增加晨间提醒开关与短信授权入口"
```

---

### Task 8: 晨报播报文本 `MorningBriefComposer`（纯函数）

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt`

**Interfaces:**
- Produces: `internal object MorningBriefComposer { fun compose(briefJson: String?, reminderLines: List<String>, now: LocalDateTime, beforePrefetch: Boolean = false): String; fun shouldStartMusic(isPlaying: Boolean): Boolean }`

- [ ] **Step 1: Write the failing tests** — `MorningBriefComposerTest.kt`

```kotlin
package com.openminis.app.assistant.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class MorningBriefComposerTest {
    private val now = LocalDateTime.of(2026, 12, 22, 8, 30) // 星期二

    private val brief = """
        {
          "weather": {"source": "open-meteo", "data": {"summary": "晴，5~12°C"}},
          "news": {
            "国内": [{"title": "国内一"}, {"title": "国内二"}],
            "国际": [{"title": "国际一"}],
            "财经": [{"title": "财经一"}, {"title": "财经二"}, {"title": "财经三"}]
          },
          "market": {
            "a_share": {"上证指数": "3672 +0.54%"},
            "us": ["纳斯达克 +0.8%"]
          }
        }
    """.trimIndent()

    @Test
    fun `compose includes date weather news market and reminders`() {
        val text = MorningBriefComposer.compose(brief, listOf("交电费：今天截止"), now)
        assertTrue(text.contains("12月22日 星期二"))
        assertTrue(text.contains("晴，5~12°C"))
        assertTrue(text.contains("国内一"))
        assertTrue(text.contains("国际一"))
        assertTrue(text.contains("财经三"))
        assertTrue(text.contains("上证指数"))
        assertTrue(text.contains("纳斯达克 +0.8%"))
        assertTrue(text.contains("交电费：今天截止"))
    }

    @Test
    fun `missing or broken brief degrades gracefully`() {
        val text = MorningBriefComposer.compose(null, listOf("牙医 09:30"), now, beforePrefetch = true)
        assertTrue(text.contains("12月22日 星期二"))
        assertTrue(text.contains("晨报资料还没准备好"))
        assertTrue(text.contains("07:30"))
        assertTrue(text.contains("牙医 09:30"))
        val broken = MorningBriefComposer.compose("{not json", emptyList(), now)
        assertTrue(broken.contains("晨报资料还没准备好"))
        assertFalse(broken.contains("提醒事项"))
    }

    @Test
    fun `wrong field types do not crash and are omitted`() {
        val odd = """{"weather": null, "news": "should be object", "market": {"a_share": 123}}"""
        val text = MorningBriefComposer.compose(odd, emptyList(), now)
        assertTrue(text.contains("12月22日 星期二"))
    }

    @Test
    fun `music starts only when nothing is playing`() {
        assertFalse(MorningBriefComposer.shouldStartMusic(isPlaying = true))
        assertTrue(MorningBriefComposer.shouldStartMusic(isPlaying = false))
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.assistant.execution.MorningBriefComposerTest"`，Expected: 编译失败。

- [ ] **Step 3: Implement `MorningBriefComposer.kt`**

- 标题：`早上好！今天是${month}月${day}日 ${weekdayZh}。`（`星期一`…`星期日`）。
- `briefJson` 为空或 JSON 解析失败：输出标题 + `今天的晨报资料还没准备好`（`beforePrefetch` 时加 `（预抓任务 07:30 才开始运行）`，否则 `，稍后再试一次。`）+ 提醒事项段（若有）。
- 解析成功时按序拼：
  - 天气：`weather` 为字符串直接用；对象时依次尝试 `data`（字符串）、`data.summary`、`data.text`、`data.description`、`summary`、`text`、`description`；取不到则省略该行。
  - 新闻：`news` 为对象时按键名匹配：含「国内」或 `domestic` → 国内；含「国际」或 `international`/`world` → 国际；含「财经」或 `finance`/`economy` → 财经；每类取前 3 条标题（元素为对象取 `title`，字符串直接取）。行格式 `国内新闻：国内一；国内二。`
  - 行情：`market.a_share`、`market.us`：字符串直接用；数组取前 3 个元素字符串用「；」连接；对象取前 4 个 `key：value` 用「；」连接；其他类型忽略。行格式 `A股：…。美股：…。`
  - 提醒事项：`reminderLines` 非空时加空行 + `今日提醒事项：` + 每条 `- …`。
- 所有类型不符字段静默忽略，不抛异常（`optJSONObject/optJSONArray/optString` 前先判类型）。
- `shouldStartMusic(isPlaying) = !isPlaying`。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt
git commit -m "feat(fastpath): 晨报播报文本拼装纯函数"
```

---

### Task 9: 晨报本地路由与能力注册

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/routing/DefaultAssistantRoutes.kt`（`all` 列表新增 `life.morning-brief` 路由；`SEED_VERSION` 从 `15` 提到 `16`，让已安装设备经 `migrate` 合并新内置路由）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/routing/LocalCapabilityRegistry.kt`（新增 `morning_brief` 能力；`inProcessCapabilities` 加 `"morning_brief"`）
- Modify: `src/android/app/src/test/java/com/openminis/app/assistant/routing/LocalCapabilityCatalogTest.kt`（`totalCapabilityCount` 28→29；in-process 数量 13→14；direct 仍 15）
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/routing/MorningBriefRouteTest.kt`

**Interfaces:**
- Produces: 路由 id `life.morning-brief`，capability `morning_brief`，action `play`，priority `230`，`ConfirmMode.NEVER`，`keywords = emptyList()`。

- [ ] **Step 1: Write the failing tests** — `MorningBriefRouteTest.kt`

```kotlin
package com.openminis.app.assistant.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MorningBriefRouteTest {
    private val router = AssistantRouter()
    private fun route(text: String): RouteDecision = router.route(text, DefaultAssistantRoutes.all)

    @Test
    fun `greeting trigger words hit the local morning brief route`() {
        listOf("早上好", "早上好！", "早间播报", "早安", "晨报").forEach { text ->
            val d = route(text)
            assertTrue("expected local for $text, got $d", d is RouteDecision.Local)
            d as RouteDecision.Local
            assertEquals("morning_brief", d.capability)
            assertEquals("play", d.action)
            assertFalse(d.needsConfirmation)
            assertFalse(d.needsModelExtraction)
        }
    }

    @Test
    fun `discussion sentences stay in the cloud`() {
        listOf(
            "早上好，帮我写个晨报文案",
            "我们讨论一下晨报功能",
            "每天定时发早间播报的方案",
        ).forEach { text ->
            val d = route(text)
            assertFalse("must stay on cloud: $text -> $d", d is RouteDecision.Local && d.capability == "morning_brief")
        }
    }

    @Test
    fun `news and weather routes are not stolen`() {
        val news = route("今天有什么科技新闻") as RouteDecision.Local
        assertEquals("news_search", news.capability)
        val weather = route("今天天气怎么样") as RouteDecision.Local
        assertEquals("weather", weather.capability)
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.assistant.routing.MorningBriefRouteTest"`，Expected: FAIL（路由不存在）。

- [ ] **Step 3: Implement**

- `DefaultAssistantRoutes.kt`：

```kotlin
r(
    "life.morning-brief", "Morning brief", "life", "morning_brief", "play", 230,
    keywords = emptyList(),
    patterns = listOf(
        """^(?:早上好|早安|早间播报|晨报|morning brief)[!.,~～\s]*$""",
        """^(?:来|开始|播放|播报|放一下)?\s*(?:早间播报|晨报|morning brief)\s*[!.,~～]?$""",
        """^(?:早上好|早安)[,!.!\s]*(?:播报|早间播报|晨报).*$""",
    ),
    exclude = listOf("讨论", "代码", "功能", "实现", "方案", "定时", "每天", "文案", "设计", "接口"),
    examples = listOf("早上好", "早间播报"),
    confirm = ConfirmMode.NEVER,
),
```

- `LocalCapabilityRegistry.kt`：`capabilities` 列表新增

```kotlin
LocalCapability(
    "morning_brief", "Morning brief",
    mapOf("play" to action("play", false, CapabilityRisk.LOW)),
),
```

并在 `inProcessCapabilities` 集合加 `"morning_brief"`。
- `DefaultAssistantRoutes.kt`：`SEED_VERSION = 16`。
- `LocalCapabilityCatalogTest.kt`：总数 28→29、in-process 13→14（`SUPPORTED_CAPABILITIES` 由 `inProcessCapabilities` 派生，无需改执行器常量）。

- [ ] **Step 4: Run tests to verify they pass** — `--tests "com.openminis.app.assistant.routing.MorningBriefRouteTest" --tests "com.openminis.app.assistant.routing.LocalCapabilityCatalogTest" --tests "com.openminis.app.assistant.routing.AssistantRouteStoreTest"`，Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/routing/DefaultAssistantRoutes.kt src/android/app/src/main/java/com/openminis/app/assistant/routing/LocalCapabilityRegistry.kt src/android/app/src/test/java/com/openminis/app/assistant/routing/LocalCapabilityCatalogTest.kt src/android/app/src/test/java/com/openminis/app/assistant/routing/MorningBriefRouteTest.kt
git commit -m "feat(fastpath): 早上好/早间播报本地路由与晨报能力注册"
```

---

### Task 10: 执行器 `morning_brief` 分支、音乐与语音摘要

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt`（`execute` 的 `when` 加 `"morning_brief" -> morningBrief(decision.action, args)`；新增 `private suspend fun morningBrief(...)` 与 `private suspend fun fallbackReminderLines(...)`）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalSpokenSummary.kt`（新增 `"morning_brief" -> answer` 与 800 字符上限）
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/LocalSpokenSummaryTest.kt`（追加用例）

**Interfaces:**
- Consumes: `MorningBriefComposer.compose/shouldStartMusic`（Task 8）、`MorningDigestStore.loadItems`（Task 3）、`DailyFeedLoader.loadInputs`（Task 5）、`MusicPlayerController.get(context).state.value.isPlaying` / `playRequest("none", "", "", "")`。

- [ ] **Step 1: Write the failing test** — 在 `LocalSpokenSummaryTest.kt` 追加

```kotlin
@Test
fun `morning brief speaks the whole answer up to its longer cap`() {
    val long = "早".repeat(700)
    assertEquals(
        long,
        LocalSpokenSummary.forCapability(
            capability = "morning_brief",
            action = "play",
            output = long,
            answer = long,
            success = true,
        ),
    )
    assertEquals(800, LocalSpokenSummary.forCapability("morning_brief", "play", "", "早".repeat(900), true).length)
    assertEquals("", LocalSpokenSummary.forCapability("morning_brief", "play", "", "早报", false))
}
```

- [ ] **Step 2: Run test to verify it fails** — `--tests "com.openminis.app.assistant.execution.LocalSpokenSummaryTest"`，Expected: FAIL（返回空串）。

- [ ] **Step 3: Implement**

- `LocalSpokenSummary.kt`：`when (capability)` 加 `"morning_brief" -> answer`；末尾改为 `val cap = if (capability == "morning_brief") 800 else MAX_CHARS; return text.trim().take(cap)`。
- `LocalCapabilityExecutor.kt`：
  - `morningBrief`：`now = System.currentTimeMillis()`，`zone = ZoneId.systemDefault()`，`today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()`；`file = File(File(context.filesDir, "minis-global/shared/morning-brief"), "$today.json")`，`briefJson = if (file.isFile) runCatching { file.readText() }.getOrNull() else null`；`digestItems = MorningDigestStore.loadItems(context, today.toString())`；`reminderLines`：digestItems 非空 → 每条 `title` 或 `title：detail`；否则 `fallbackReminderLines(context, now, zone)`；`localNow = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()`；`text = MorningBriefComposer.compose(briefJson, reminderLines, localNow, beforePrefetch = localNow.toLocalTime().isBefore(LocalTime.of(7, 30)))`；若 `MorningBriefComposer.shouldStartMusic(music.state.value.isPlaying)` 则 `runCatching { withContext(Dispatchers.Main) { MusicPlayerController.get(context).playRequest("none", "", "", "") } }`（失败只 `AppLogger.warning`）；`AssistantFastPath.trace(context, "morning-brief: file=${file.isFile} reminders=${reminderLines.size}")`；返回 `NativeOffloadResult(0, text)`（纯文本，`LocalResultFormatter` 会原样作为气泡正文，`spokenSummary` 交给现有 `announceSummary` 播报）。
  - `fallbackReminderLines`：`DailyFeedLoader.loadInputs(context, now)`；取今天 `events` 的标题 + `state in (PENDING, DELIVERING)` 且今天触发的 `reminders` 标题，`distinct()` 后返回。
  - 需要新增 import：`java.io.File`、`java.time.Instant`、`java.time.LocalTime`、`java.time.ZoneId`、`com.openminis.app.proactive.MorningDigestStore`、`com.openminis.app.proactive.DailyFeedLoader`、`com.openminis.app.proactive.ReminderState`、`com.openminis.app.media.music.MusicPlayerController`。

- [ ] **Step 4: Run test to verify it passes** — Expected: PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalSpokenSummary.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/LocalSpokenSummaryTest.kt
git commit -m "feat(fastpath): 晨报本地执行器分支、播放音乐与语音播报"
```

---

### Task 11: 真机验收与证据归档

**Files:**
- Create: `reports/2026-12-22-morning-digest/SUMMARY.md`（验收记录 + 证据路径）

- [ ] **Step 1: 构建并安装**（先确认设备在线 `adb devices`；`com.openminis.app.dev` 为 perf 包）

Run: `cmd /c set "GRADLE_USER_HOME=D:\Moved\.gradle" && cd /d D:\minis-src\src\android && call .\gradlew.bat :app:assembleGithubPerf --console=plain`，然后 `adb -s 192.168.2.15:5555 install -r <apk>`。

- [ ] **Step 2: 授予 `READ_SMS`**：`adb -s 192.168.2.15:5555 shell pm grant com.openminis.app.dev android.permission.READ_SMS`（或在今日卡顶部点「授权读取短信」）。

- [ ] **Step 3: 验收晨间总结**（需在 08:00–11:00 窗口内；若不在窗口内，与用户约时间或说明未验项）：
  - 在设备上造一条可被总结的日程/提醒（或请用户发一条短信给自己），清掉当天 `morning_digest_prefs`（debug RPC `debug.prefs` 或卸载重装不必要——用 `debug.prefs.write` 删 `last_digest_date`）。
  - 把 App 切到后台再切回前台（触发 `ProcessLifecycleOwner ON_START`），观察日志 `MorningDigestRunner` / `MorningDigestSummarizer`。
  - 预期：会话列表出现「晨间提醒」会话（未读点），打开后有总结消息；今日卡顶部出现「晨间提醒」设置卡，动态区出现「提醒事项」条目（红点、点击跳到该会话）。
  - 同一天再次切前台：日志无新的 summarize 调用、无重复消息。
  - 无值得提醒内容时：不发消息、不写动态，`last_digest_date` 仍更新。

- [ ] **Step 4: 验收晨报快路径**：
  - 先确认 07:30 预抓已产出当天 JSON（`/var/minis/shared/morning-brief/<日期>.json`；在 App 的 `filesDir/minis-global/shared/morning-brief/` 下）。
  - 在会话输入「早上好」发送（打字场景）：日志/诊断（`AssistantFastPath.trace`）显示 `route: local morning_brief/play`，无云端请求；助手气泡显示完整播报文本；TTS 开始播报；音乐开始播放（公共榜单）；若已有音乐正在播放则不切歌。
  - 再发「早间播报」同样命中；发「早上好，帮我写个晨报文案」走云端。
  - 把当天 JSON 临时改名验证缺文件降级：播报日期 + 提醒事项 + 「晨报资料还没准备好」。
  - 验证完把 JSON 名改回。

- [ ] **Step 5: 写 `reports/2026-12-22-morning-digest/SUMMARY.md`**：记录命令、关键日志行、截图路径、每项通过/未验证原因；提交报告。

```bash
git add reports/2026-12-22-morning-digest/SUMMARY.md
git commit -m "test: 晨间提醒总结与晨报快路径真机验收记录"
```
