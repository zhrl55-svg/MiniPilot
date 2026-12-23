# 晨报快路径自抓取数据 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 说「早上好 / 早间播报」时，由本地快路径当场抓取天气、新闻、行情并缓存为当天 JSON，不再依赖设备上的定时任务「晨报预抓 07:30」和 `prefetch.py`；同时调整播报稿标点，减少 minimax TTS 的句内停顿。

**Architecture:** 新增 `MorningBriefFetcher`（并行抓天气/新闻/行情 + 纯解析函数）与 `MorningBriefCache`（按天读写、原子写、坏缓存视同缺失）；`LocalCapabilityExecutor.morningBrief()` 改为「读缓存 → 缺失则抓取并写缓存 → 交给现有 `MorningBriefComposer`」；`WeatherFastAnswer` 暴露结构化天气入口；`MorningBriefComposer` 按「一类信息只在一个句号处结束」输出。

**Tech Stack:** Kotlin / Android，OkHttp（新浪行情、复用 NewsSearchTool），coroutines（`coroutineScope + async`），JUnit4 JVM 单测。

**Spec:** `docs/superpowers/specs/2026-12-23-morning-brief-self-fetch-design.md`

## Global Constraints

- 项目根：`D:\minis-src`；Gradle 目录：`src/android`；包名 `com.openminis.app.dev`。
- 构建/测试环境：`GRADLE_USER_HOME=D:\Moved\.gradle`（cmd 下必须写 `set "GRADLE_USER_HOME=D:\Moved\.gradle"`），测试任务 `:app:testGithubPerfUnitTest`（不是 Debug），过滤用 `--tests`。
- 快路径全程本地，不经过云端模型；单类抓取失败只省略该类，不阻塞播报、不崩溃。
- 播报稿标点：`。！？.!?\n` 只允许出现在一类信息结束处；类内用 `，`、`、`、`；` 连接（`SpeechSentenceSplitter.SENTENCE_ENDERS` 会逐句切分导致 minimax 播报停顿）。
- 按天缓存：`<filesDir>/minis-global/shared/morning-brief/<yyyy-MM-dd>.json`，格式与既有预抓 JSON 一致（`weather.data` / `news{domestic,intl,finance}` / `market{a_share,us}`）。
- 抓取失败降级文案：`今天的晨报资料暂时没取到，稍后再试一次。`；不再有 07:30 预抓时间判断。
- 设备当前离线；涉及设备的步骤（删除定时任务、真机验收）放到 Task 6，设备上线后执行。

## Review Focus

1. **同一天重复触发**：当天 JSON 已存在（无论由抓取生成还是历史预抓残留）时必须直接复用，不再发网络请求。
2. **数据源不可达/超时/无定位权限**：任意一类失败（新闻返回 null、行情 HTTP 失败、天气无最近位置）只省略该类，其余照常播报，不崩溃、不拖到超时爆炸。
3. **播报稿句内标点**：除每类结束的句号/换行外，文本里出现 `。！？` 或 `\n`（如提醒事项列表换行、开头 `早上好！`）会让 TTS 在类内停顿，必须由测试钉死。
4. **跨天与坏缓存**：昨天文件不得被今天复用；半截/损坏 JSON 视为缺失并重新抓取，不能让播报永久降级。
5. **写入原子性**：抓取结果先写 `.tmp` 再 rename，进程中途被杀不会留下半截正式文件。

---

### Task 1: 播报稿标点与换行规则（MorningBriefComposer）

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt`

**Interfaces:**
- Consumes: 现有 `MorningBriefComposer.compose(briefJson: String?, reminderLines: List<String>, now: LocalDateTime, beforePrefetch: Boolean = false): String`（本任务保留 `beforePrefetch` 参数，Task 5 再移除）
- Produces: 同签名；输出满足「每类信息恰好一个句号结尾、类内无句号/感叹号/问号/换行」

- [ ] **Step 1: Write the failing test**（加在 `MorningBriefComposerTest` 内，复用 `real` JSON 构造）

```kotlin
@Test
fun `only category ends carry sentence enders or newlines`() {
    val real = """
        {
          "weather": {"data": {"city": "张掖市", "temp": "-13.7", "quality": "良", "type": "多云", "high": "高温 -2℃", "low": "低温 -12℃", "wind": "东南风2级"}},
          "news": {
            "domestic": [{"title": "国内一"}, {"title": "国内二"}],
            "intl": [{"title": "国际一"}],
            "finance": [{"title": "财经一"}, {"title": "财经二"}, {"title": "财经三"}]
          },
          "market": {
            "a_share": {"s_sh000001": {"name": "上证指数", "price": "3624.2613", "chg": "4.5213", "pct": "0.12"}},
            "us": {"gb_dji": {"name": "道琼斯", "price": "49799.8281", "pct": "0.45", "time": "2026-12-22 05:44:04"}}
          }
        }
    """.trimIndent()
    val text = MorningBriefComposer.compose(real, listOf("交电费：今天截止", "牙医 09:30"), now)
    val sentences = com.openminis.app.speech.SpeechSentenceSplitter
        .extractCompleteSentences(StringBuilder(text), streaming = false)
    assertEquals(
        listOf(
            "早上好，今天是12月22日 星期二。",
            "天气：张掖市：多云，-13.7°C（高温 -2℃ / 低温 -12℃），东南风2级，空气良。",
            "今日提醒事项：交电费：今天截止；牙医 09:30。",
            "国内新闻：国内一；国内二。",
            "国际新闻：国际一。",
            "财经新闻：财经一；财经二；财经三。",
            "A股：上证指数 3624.26（+0.12%）。",
            "美股：道琼斯 49799.83（+0.45%）。",
        ),
        sentences,
    )
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefComposerTest.only category ends carry sentence enders or newlines"`
Expected: FAIL（首句为「早上好！」，提醒事项为多行 `- ` 列表，句数与期望不符）

- [ ] **Step 3: Implement in `MorningBriefComposer.kt`**

- `compose` 开头：`append("早上好！今天是")` → `append("早上好，今天是")`。
- `appendReminders` 改为单行、分号分隔、句号收尾：

```kotlin
private fun StringBuilder.appendReminders(reminderLines: List<String>) {
    val lines = reminderLines.map { it.trim() }.filter { it.isNotBlank() }
    if (lines.isEmpty()) return
    append("\n今日提醒事项：").append(lines.joinToString("；")).append("。")
}
```

- 检查其余 append 点：`appendNews` / 天气 / 行情均以 `。` 结尾且位于行尾；类间 `\n` 只出现在句号之后。

- [ ] **Step 4: Run tests to verify they pass**

Run: 同 Step 2 命令（不带方法过滤，跑整个测试类）
Expected: PASS（含既有用例；`missing or broken brief degrades gracefully` 此时仍通过）

- [ ] **Step 5: Commit**

```bash
cd /d/minis-src && git add src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt && git commit -m "fix(fastpath): 晨报播报稿只在每类信息结束处使用句号与换行"
```

---

### Task 2: 结构化天气入口（WeatherFastAnswer）

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/WeatherFastAnswer.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefWeatherDataTest.kt`

**Interfaces:**
- Consumes: `WeatherFastAnswer` 内现有 `locationForFastPath(context)`、`getJson(url)`、`fetchAmap`、`fetchOpenMeteo`、`lineFromAmap`
- Produces:
  - `internal fun weatherDataForBrief(context: Context, now: Long): JSONObject?` — 返回 `{"data":{city,type,temp,high?,low?,wind,humidity?},"source":"amap"|"open-meteo"}`；无位置或两个源都失败返回 `null`
  - `internal fun weatherDataFromAmap(json: JSONObject): JSONObject?`（纯函数）
  - `internal fun weatherDataFromOpenMeteo(json: JSONObject): JSONObject?`（纯函数）

- [ ] **Step 1: Write the failing test**（新文件 `MorningBriefWeatherDataTest.kt`）

```kotlin
package com.openminis.app.assistant.execution

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MorningBriefWeatherDataTest {

    @Test
    fun `amap lives map to weather data block`() {
        val json = JSONObject(
            """{"status":"1","lives":[{"city":"张掖市","weather":"多云","temperature":"-13","humidity":"57","winddirection":"东南","windpower":"2"}]}""",
        )
        val out = WeatherFastAnswer.weatherDataFromAmap(json)!!
        val data = out.getJSONObject("data")
        assertEquals("张掖市", data.getString("city"))
        assertEquals("多云", data.getString("type"))
        assertEquals("-13", data.getString("temp"))
        assertEquals("57%", data.getString("humidity"))
        assertEquals("东南风2级", data.getString("wind"))
        assertEquals("amap", out.getString("source"))
    }

    @Test
    fun `open-meteo current and daily map to weather data block`() {
        val json = JSONObject(
            """{"current":{"temperature_2m":-5.2,"relative_humidity_2m":60,"weather_code":2},
               "daily":{"temperature_2m_max":[1.0],"temperature_2m_min":[-8.0]}}""",
        )
        val out = WeatherFastAnswer.weatherDataFromOpenMeteo(json)!!
        val data = out.getJSONObject("data")
        assertEquals("-5.2", data.getString("temp"))
        assertEquals("60%", data.getString("humidity"))
        assertEquals("多云", data.getString("type"))
        assertEquals("高温 1℃", data.getString("high"))
        assertEquals("低温 -8℃", data.getString("low"))
        assertEquals("open-meteo", out.getString("source"))
    }

    @Test
    fun `missing fields return null instead of throwing`() {
        assertNull(WeatherFastAnswer.weatherDataFromAmap(JSONObject("""{"status":"0"}""")))
        assertNull(WeatherFastAnswer.weatherDataFromOpenMeteo(JSONObject("{}")))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefWeatherDataTest"`
Expected: FAIL / 编译失败（`weatherDataFromAmap` 未定义）

- [ ] **Step 3: Implement in `WeatherFastAnswer.kt`**

- 拆出 JSON 获取：新增 `private fun fetchAmapLives(context: Context, latitude: Double, longitude: Double): JSONObject?`（原 `fetchAmap` 的 adcode + `getJson` 逻辑，返回 weatherInfo JSON），`fetchAmap` 改为 `fetchAmapLives(...)?.let { lineFromAmap(it) }`；新增 `private fun fetchOpenMeteoJson(latitude: Double, longitude: Double): JSONObject?`（原 `fetchOpenMeteo` 的 URL + `getJson`），`fetchOpenMeteo` 改为 `fetchOpenMeteoJson(...)?.let { lineFromOpenMeteo(it) }`。现有行为保持不变。
- 新增解析与入口：

```kotlin
internal fun weatherDataFromAmap(json: JSONObject): JSONObject? {
    val lives = json.optJSONArray("lives")?.optJSONObject(0) ?: return null
    val data = JSONObject()
    lives.optString("city").trim().takeIf { it.isNotBlank() }?.let { data.put("city", it) }
    lives.optString("weather").trim().takeIf { it.isNotBlank() }?.let { data.put("type", it) }
    lives.optString("temperature").trim().takeIf { it.isNotBlank() }?.let { data.put("temp", it) }
    lives.optString("humidity").trim().takeIf { it.isNotBlank() }?.let { data.put("humidity", "$it%") }
    val dir = lives.optString("winddirection").trim()
    val power = lives.optString("windpower").trim()
    if (dir.isNotBlank()) data.put("wind", if (power.isNotBlank()) "${dir}风${power}级" else "${dir}风")
    if (data.length() == 0) return null
    return JSONObject().put("data", data).put("source", "amap")
}

internal fun weatherDataFromOpenMeteo(json: JSONObject): JSONObject? {
    val current = json.optJSONObject("current") ?: return null
    val data = JSONObject()
    if (current.has("temperature_2m")) data.put("temp", current.optDouble("temperature_2m").toString())
    if (current.has("relative_humidity_2m")) data.put("humidity", "${current.optInt("relative_humidity_2m")}%")
    if (current.has("weather_code")) data.put("type", openMeteoCodeToType(current.optInt("weather_code")))
    val daily = json.optJSONObject("daily")
    daily?.optJSONArray("temperature_2m_max")?.optDouble(0)?.takeIf { !it.isNaN() }
        ?.let { data.put("high", "高温 ${formatTemp(it)}℃") }
    daily?.optJSONArray("temperature_2m_min")?.optDouble(0)?.takeIf { !it.isNaN() }
        ?.let { data.put("low", "低温 ${formatTemp(it)}℃") }
    if (!data.has("temp") && !data.has("type")) return null
    return JSONObject().put("data", data).put("source", "open-meteo")
}

/** 整数温度不带小数点（1.0 → "1"），与预抓数据的「高温 -2℃」格式一致。 */
private fun formatTemp(value: Double): String =
    if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()

private fun openMeteoCodeToType(code: Int): String = when (code) {
    0 -> "晴"
    1, 2, 3 -> "多云"
    45, 48 -> "雾"
    in 51..67, in 80..82 -> "雨"
    in 71..77 -> "雪"
    in 95..99 -> "雷雨"
    else -> "阴"
}

internal fun weatherDataForBrief(context: Context, now: Long): JSONObject? {
    val location = locationForFastPath(context) ?: return null
    fetchAmapLives(context, location.latitude, location.longitude)
        ?.let { weatherDataFromAmap(it) }?.let { return it }
    return fetchOpenMeteoJson(location.latitude, location.longitude)
        ?.let { weatherDataFromOpenMeteo(it) }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefWeatherDataTest" --tests "com.openminis.app.assistant.execution.WeatherFastAnswerTest"`
Expected: PASS（若 `WeatherFastAnswerTest` 不存在则只跑前者；现有天气快答相关测试保持通过）

- [ ] **Step 5: Commit**

```bash
cd /d/minis-src && git add src/android/app/src/main/java/com/openminis/app/assistant/execution/WeatherFastAnswer.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefWeatherDataTest.kt && git commit -m "feat(fastpath): 天气快答暴露结构化天气数据供晨报抓取复用"
```

---

### Task 3: MorningBriefFetcher 行情抓取与解析（新浪 s_ / gb_）

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefFetcher.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefFetcherTest.kt`

**Interfaces:**
- Produces:
  - `internal object MorningBriefFetcher`
  - `internal fun parseSinaMarket(raw: String): JSONObject` — 返回 `{"a_share":{code:{name,price,chg,pct}}, "us":{code:{name,price,pct,time}}}`；空对象表示无有效数据
  - `private fun fetchMarket(): JSONObject?`

- [ ] **Step 1: Write the failing test**（新文件 `MorningBriefFetcherTest.kt`）

```kotlin
package com.openminis.app.assistant.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MorningBriefFetcherTest {

    @Test
    fun `sina s_ and gb_ lines parse into a_share and us blocks`() {
        val raw = """
            var hq_str_s_sh000001="上证指数,3624.2613,4.5213,0.12,1000,2000";
            var hq_str_gb_dji="道琼斯,49799.8281,0.45,49799.8281,49799.8281,2026-12-22 05:44:04";
            var hq_str_gb_ixic="纳斯达克,25017.2838,0.52,25017.2838,25017.2838,2026-12-22 06:30:00";
        """.trimIndent()
        val out = MorningBriefFetcher.parseSinaMarket(raw)
        val a = out.getJSONObject("a_share").getJSONObject("s_sh000001")
        assertEquals("上证指数", a.getString("name"))
        assertEquals("3624.2613", a.getString("price"))
        assertEquals("4.5213", a.getString("chg"))
        assertEquals("0.12", a.getString("pct"))
        val us = out.getJSONObject("us").getJSONObject("gb_dji")
        assertEquals("道琼斯", us.getString("name"))
        assertEquals("49799.8281", us.getString("price"))
        assertEquals("0.45", us.getString("pct"))
        assertEquals("2026-12-22 05:44:04", us.getString("time"))
        assertEquals("25017.2838", out.getJSONObject("us").getJSONObject("gb_ixic").getString("price"))
    }

    @Test
    fun `empty or malformed response parses to empty object`() {
        val out = MorningBriefFetcher.parseSinaMarket("not a quote")
        assertEquals(0, out.length())
        assertFalse(out.has("a_share"))
        assertFalse(out.has("us"))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefFetcherTest"`
Expected: FAIL / 编译失败（`MorningBriefFetcher` 未定义）

- [ ] **Step 3: Implement `MorningBriefFetcher.kt`（行情部分）**

```kotlin
package com.openminis.app.assistant.execution

import com.openminis.app.logging.AppLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * 晨报快路径的现场抓取器：天气（复用 WeatherFastAnswer）、新闻（NewsSearchTool）、
 * 行情（新浪 hq.sinajs.cn）。每类失败返回 null，由调用方省略该类。
 */
internal object MorningBriefFetcher {

    private const val TAG = "MorningBriefFetcher"
    private const val SINA_BASE = "https://hq.sinajs.cn/list="
    private const val SINA_REFERER = "https://finance.sina.com.cn"
    private const val SINA_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
    private const val SINA_CODES =
        "s_sh000001,s_sz399001,s_sz399006,s_sh000300,gb_dji,gb_ixic,gb_inx"

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val lineRegex = Regex("""var hq_str_(\w+)="([^"]*)"""")
    private val timeRegex = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")

    internal fun parseSinaMarket(raw: String): JSONObject {
        val aShare = JSONObject()
        val us = JSONObject()
        for (match in lineRegex.findAll(raw)) {
            val code = match.groupValues[1]
            val fields = match.groupValues[2].split(',')
            if (fields.size < 4 || fields[0].isBlank()) continue
            val name = fields[0].trim()
            val price = fields[1].trim()
            when {
                code.startsWith("s_") -> aShare.put(
                    code,
                    JSONObject()
                        .put("name", name)
                        .put("price", price)
                        .put("chg", fields[2].trim())
                        .put("pct", fields[3].trim()),
                )
                code.startsWith("gb_") -> {
                    val time = fields.firstOrNull { timeRegex.matches(it.trim()) }?.trim().orEmpty()
                    us.put(
                        code,
                        JSONObject()
                            .put("name", name)
                            .put("price", price)
                            .put("pct", fields[2].trim())
                            .put("time", time),
                    )
                }
            }
        }
        return JSONObject().apply {
            if (aShare.length() > 0) put("a_share", aShare)
            if (us.length() > 0) put("us", us)
        }
    }

    private fun fetchMarket(): JSONObject? {
        return runCatching {
            val request = Request.Builder()
                .url(SINA_BASE + SINA_CODES)
                .header("Referer", SINA_REFERER)
                .header("User-Agent", SINA_UA)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLogger.warning(TAG, "sina market HTTP ${response.code}")
                    null
                } else {
                    val raw = response.body?.bytes()?.toString(Charset.forName("GBK")).orEmpty()
                    parseSinaMarket(raw).takeIf { it.length() > 0 }
                }
            }
        }.getOrElse {
            AppLogger.warning(TAG, "sina market failed: ${it.javaClass.simpleName}")
            null
        }
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: 同 Step 2 命令
Expected: PASS

- [ ] **Step 5: Commit**

```bash
cd /d/minis-src && git add src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefFetcher.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefFetcherTest.kt && git commit -m "feat(fastpath): 晨报现场抓取新浪 A 股与美股行情"
```

---

### Task 4: MorningBriefFetcher 新闻三类与整体编排

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefFetcher.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefFetcherTest.kt`

**Interfaces:**
- Consumes: `NewsSearchTool.searchItems(query: String, range: String, limit: Int, now: Long): List<NewsSearchTool.NewsItem>?`；`WeatherFastAnswer.weatherDataForBrief(context, now): JSONObject?`；本文件 `fetchMarket()`
- Produces:
  - `suspend fun fetch(context: Context, now: Long): JSONObject?` — 并行抓三块，全失败返回 `null`；成功返回 `{"generated_at","date","weather"?,"news"?,"market"?}`
  - `internal fun newsBlock(domestic: List<NewsSearchTool.NewsItem>?, intl: List<NewsSearchTool.NewsItem>?, finance: List<NewsSearchTool.NewsItem>?): JSONObject?`

- [ ] **Step 1: Write the failing tests**（追加到 `MorningBriefFetcherTest`）

```kotlin
@Test
fun `news block keeps reachable categories and drops unreachable ones`() {
    fun item(title: String) = com.openminis.app.tools.NewsSearchTool.NewsItem(
        title = title, source = "s", link = "", publishedAt = 0L, description = "",
    )
    val out = MorningBriefFetcher.newsBlock(listOf(item("国内一")), null, listOf(item("财经一")))!!
    assertEquals("国内一", out.getJSONArray("domestic").getJSONObject(0).getString("title"))
    assertEquals("财经一", out.getJSONArray("finance").getJSONObject(0).getString("title"))
    assertFalse(out.has("intl"))
}

@Test
fun `news block is null when every category is unreachable or empty`() {
    assertEquals(null, MorningBriefFetcher.newsBlock(null, null, null))
    assertEquals(null, MorningBriefFetcher.newsBlock(emptyList(), null, emptyList()))
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: 同 Task 3 测试命令
Expected: FAIL（`newsBlock` 未定义）

- [ ] **Step 3: Implement in `MorningBriefFetcher.kt`**

```kotlin
internal fun newsBlock(
    domestic: List<NewsSearchTool.NewsItem>?,
    intl: List<NewsSearchTool.NewsItem>?,
    finance: List<NewsSearchTool.NewsItem>?,
): JSONObject? {
    fun arrayOf(items: List<NewsSearchTool.NewsItem>?): JSONArray? {
        val valid = items.orEmpty().filter { it.title.isNotBlank() }
        if (valid.isEmpty()) return null
        return JSONArray().apply {
            valid.forEach { put(JSONObject().put("title", it.title.trim())) }
        }
    }
    val d = arrayOf(domestic)
    val i = arrayOf(intl)
    val f = arrayOf(finance)
    if (d == null && i == null && f == null) return null
    return JSONObject().apply {
        d?.let { put("domestic", it) }
        i?.let { put("intl", it) }
        f?.let { put("finance", it) }
    }
}

private fun fetchNews(now: Long): JSONObject? {
    fun search(query: String) = runCatching {
        NewsSearchTool.searchItems(query, range = "24h", limit = 3, now = now)
    }.getOrNull()
    return newsBlock(search("国内"), search("国际"), search("财经"))
}

suspend fun fetch(context: Context, now: Long): JSONObject? = coroutineScope {
    val app = context.applicationContext ?: context
    val weather = async(Dispatchers.IO) {
        runCatching { WeatherFastAnswer.weatherDataForBrief(app, now) }.getOrNull()
    }
    val news = async(Dispatchers.IO) { runCatching { fetchNews(now) }.getOrNull() }
    val market = async(Dispatchers.IO) { runCatching { fetchMarket() }.getOrNull() }
    val w = weather.await()
    val n = news.await()
    val m = market.await()
    if (w == null && n == null && m == null) return@coroutineScope null
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
    JSONObject().apply {
        put("generated_at", Instant.ofEpochMilli(now).toString())
        put("date", date)
        w?.let { put("weather", it) }
        n?.let { put("news", it) }
        m?.let { put("market", it) }
    }
}
```

补 import：`android.content.Context`、`com.openminis.app.tools.NewsSearchTool`、`kotlinx.coroutines.Dispatchers`、`kotlinx.coroutines.async`、`kotlinx.coroutines.coroutineScope`、`org.json.JSONArray`、`java.time.Instant`、`java.time.ZoneId`。

- [ ] **Step 4: Run tests to verify they pass**

Run: 同 Task 3 测试命令
Expected: PASS

- [ ] **Step 5: Commit**

```bash
cd /d/minis-src && git add src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefFetcher.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefFetcherTest.kt && git commit -m "feat(fastpath): 晨报现场抓取三类新闻并并行编排天气新闻行情"
```

---

### Task 5: 缓存 + `morningBrief()` 改造 + 移除 07:30 语义

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefFetcher.kt`（新增 `MorningBriefCache`）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt:882-914`
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt`（移除 `beforePrefetch`，改降级文案）
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefCacheTest.kt`（新建）
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt`（更新）

**Interfaces:**
- Consumes: `MorningBriefFetcher.fetch(context, now): JSONObject?`（Task 4）；`MorningBriefComposer.compose(briefJson, reminderLines, now)`
- Produces:
  - `internal object MorningBriefCache { fun dir(context: Context): File; fun read(dir: File, dateKey: String): String?; fun write(dir: File, dateKey: String, json: String) }`
  - `MorningBriefComposer.compose(briefJson: String?, reminderLines: List<String>, now: LocalDateTime): String`（不再有 `beforePrefetch`）

- [ ] **Step 1: Write the failing tests**

新建 `MorningBriefCacheTest.kt`：

```kotlin
package com.openminis.app.assistant.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MorningBriefCacheTest {
    private val dir = Files.createTempDirectory("morning-brief-test").toFile()

    @Test
    fun `write then read round trips and leaves no tmp file`() {
        MorningBriefCache.write(dir, "2026-12-23", """{"date":"2026-12-23"}""")
        assertEquals("""{"date":"2026-12-23"}""", MorningBriefCache.read(dir, "2026-12-23"))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun `missing date returns null and yesterday is not reused`() {
        MorningBriefCache.write(dir, "2026-12-22", """{"date":"2026-12-22"}""")
        assertNull(MorningBriefCache.read(dir, "2026-12-23"))
    }

    @Test
    fun `corrupt json is treated as missing`() {
        MorningBriefCache.write(dir, "2026-12-23", "{half")
        assertNull(MorningBriefCache.read(dir, "2026-12-23"))
    }
}
```

更新 `MorningBriefComposerTest` 的 `missing or broken brief degrades gracefully`：去掉 `beforePrefetch = true` 实参与 `assertTrue(text.contains("07:30"))`，改为：

```kotlin
val text = MorningBriefComposer.compose(null, listOf("牙医 09:30"), now)
assertTrue(text.contains("12月22日 星期二"))
assertTrue(text.contains("晨报资料暂时没取到"))
assertTrue(text.contains("稍后再试一次"))
assertTrue(text.contains("牙医 09:30"))
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefCacheTest" --tests "com.openminis.app.assistant.execution.MorningBriefComposerTest"`
Expected: FAIL / 编译失败（`MorningBriefCache` 未定义、`beforePrefetch` 参数不匹配）

- [ ] **Step 3: Implement**

1. `MorningBriefFetcher.kt` 末尾新增：

```kotlin
internal object MorningBriefCache {
    fun dir(context: Context): File =
        File(context.filesDir, "minis-global/shared/morning-brief")

    /** 读当天缓存；文件缺失、为空或不是合法 JSON 一律返回 null（视同缺失，触发重新抓取）。 */
    fun read(dir: File, dateKey: String): String? {
        val file = File(dir, "$dateKey.json")
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return if (runCatching { JSONObject(text) }.isSuccess) text else null
    }

    /** 先写 .tmp 再 rename，避免半截 JSON 落成正式缓存。 */
    fun write(dir: File, dateKey: String, json: String) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$dateKey.json.tmp")
            tmp.writeText(json)
            val target = File(dir, "$dateKey.json")
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(json)
                tmp.delete()
            }
        }
    }
}
```

2. `MorningBriefComposer.kt`：删除 `beforePrefetch` 参数及分支；降级分支改为：

```kotlin
if (obj == null) {
    append("\n今天的晨报资料暂时没取到，稍后再试一次。")
    appendReminders(reminderLines)
    return@buildString
}
```

（删除 import `java.time.LocalTime` 如不再使用。）

3. `LocalCapabilityExecutor.morningBrief()`（`LocalCapabilityExecutor.kt:882-914`）改为：

```kotlin
private suspend fun morningBrief(action: String, args: JSONObject): NativeOffloadResult {
    val now = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val dateKey = today.toString()
    val dir = MorningBriefCache.dir(context)
    var briefJson = MorningBriefCache.read(dir, dateKey)
    var fetched = false
    if (briefJson == null) {
        briefJson = runCatching { MorningBriefFetcher.fetch(context, now) }
            .getOrNull()?.toString()
        if (briefJson != null) {
            MorningBriefCache.write(dir, dateKey, briefJson)
            fetched = true
        }
    }
    val digestItems = MorningDigestStore.loadItems(context, dateKey)
    val reminderLines = if (digestItems.isNotEmpty()) {
        digestItems.map { if (it.detail.isBlank()) it.title else "${it.title}：${it.detail}" }
    } else {
        fallbackReminderLines(context, now, zone)
    }
    val localNow = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()
    val text = MorningBriefComposer.compose(
        briefJson = briefJson,
        reminderLines = reminderLines,
        now = localNow,
    )
    val music = MusicPlayerController.get(context)
    if (MorningBriefComposer.shouldStartMusic(music.state.value.isPlaying)) {
        runCatching {
            withContext(Dispatchers.Main) { music.playRequest("none", "", "", "") }
        }.onFailure {
            AppLogger.warning(TAG, "morning-brief music failed: ${it.message}")
        }
    }
    AssistantFastPath.trace(
        context,
        "morning-brief: cached=${!fetched && briefJson != null} fetched=$fetched reminders=${reminderLines.size}",
    )
    return NativeOffloadResult(0, text)
}
```

移除不再使用的 `LocalTime` import（若只此处使用）。`fallbackReminderLines` 保持不变。

- [ ] **Step 4: Run tests to verify they pass**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefCacheTest" --tests "com.openminis.app.assistant.execution.MorningBriefComposerTest" --tests "com.openminis.app.assistant.execution.MorningBriefFetcherTest" --tests "com.openminis.app.assistant.execution.MorningBriefWeatherDataTest" --tests "com.openminis.app.assistant.routing.MorningBriefRouteTest" --tests "com.openminis.app.assistant.execution.LocalSpokenSummaryTest"`
Expected: PASS（全部 6 个测试类）

- [ ] **Step 5: Commit**

```bash
cd /d/minis-src && git add src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefFetcher.kt src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefCacheTest.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt && git commit -m "feat(fastpath): 晨报快路径现场抓取并缓存，移除 07:30 预抓依赖"
```

---

### Task 6: 构建、真机验收与设备定时任务清理（设备上线后执行）

**Files:**
- Create: `reports/2026-12-23-morning-brief-fetch/SUMMARY.md`（证据归档）
- 设备操作：删除定时任务「晨报预抓 07:30」

**Interfaces:**
- Consumes: Task 1–5 全部产物

- [ ] **Step 1: 构建 perf APK**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:assembleGithubPerf`
Expected: `BUILD SUCCESSFUL`，产物 `src/android/app/build/outputs/apk/perf/app-perf.apk`

- [ ] **Step 2: 设备上线后装机并清理定时任务**

- `adb connect 192.168.2.15:5555`；`adb install -r <apk>`。
- 删除定时任务「晨报预抓 07:30」：在 App 定时任务设置页删除；或用 `debug.prefs.read` 读 `minis_scheduled_tasks_prefs` 的 `tasks_json`，去掉 `label=="晨报预抓 07:30"` 的项后 `debug.prefs.write` 写回，并确认列表中不再出现该任务。
- 移走当天缓存：`adb shell` 经 debug RPC 执行 `mv /var/minis/shared/morning-brief/<today>.json /var/minis/shared/morning-brief/<today>.json.bak`（文件不存在则跳过）。

- [ ] **Step 3: 真机验证「早上好」现场抓取**

- 发送「早上好」：日志/诊断出现 `morning-brief: cached=false fetched=true`；工具卡为本地 `Morning brief`；播报包含日期、天气、三类新闻、A股、美股；无云端请求。
- 听感检查：每类信息内部连续，只在类结束处停顿（对比旧稿）。
- 再用 `debug.shellExecute` 查看当天 JSON 已生成且字段与 `reports/2026-12-22-morning-digest/prefetch-2026-12-22-response.json` 结构一致（尤其 `market.us` 的 name/price/pct/time 字段——若实测字段位置与 Task 3 解析不符，按实测样本修正 `parseSinaMarket` 与测试后重跑 Task 3 测试）。

- [ ] **Step 4: 真机验证缓存复用**

- 再发「早间播报」：trace 为 `cached=true fetched=false`，无重复抓取；播报内容一致。

- [ ] **Step 5: 真机验证失败降级**

- 移走当天 JSON 并断网（或开飞行模式）后发「早上好」：播报为日期 + 提醒事项 +「今天的晨报资料暂时没取到，稍后再试一次。」，不崩溃。
- 恢复网络与文件；把截图、日志摘要写入 `reports/2026-12-23-morning-brief-fetch/SUMMARY.md`。

- [ ] **Step 6: Commit 归档**

```bash
cd /d/minis-src && git add reports/2026-12-23-morning-brief-fetch && git commit -m "docs(fastpath): 晨报快路径自抓取真机验收记录"
```
