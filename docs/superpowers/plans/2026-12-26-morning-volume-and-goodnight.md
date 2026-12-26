# 晨报音量/轻音乐与晚安快路径 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 晨报快路径播报前把媒体音量调到 86% 并在未播放音乐时播放轻音乐；新增「晚安」快路径，先语音播报晚安问候，播完后把音量调到 50%、播放助眠音乐 15 分钟后自动停止，并开启免打扰（保持不自动关闭）。

**Architecture:** 复用现有本地路由 `AssistantRouter` + `LocalCapabilityRegistry` + `LocalCapabilityExecutor` 进程内执行链。晨报只改 `morningBrief()` 内音量与音乐参数；晚安通过 `good_night` 能力返回问候文本作为 `spokenSummary`，在 `LocalActionVoiceConfirmer.announceSummary` 增加 `onFinished` 回调（带播完/超时/取消兜底），由应用级单例 `GoodNightCoordinator` 串行执行音量 → 睡眠歌单回退链 → 15 分钟 `SleepTimer` → 静默 DND。`MusicPlayerController` 新增可取消的 15 分钟睡眠定时器，用户显式点歌/切歌时取消。

**Tech Stack:** Kotlin、Android `AudioManager`/`NotificationManager`、ExoPlayer（`MusicPlayerController` 内部）、`kotlinx.coroutines`（含 `coroutines-test` 的 `runTest`/`advanceTimeBy`）、JUnit4、`ShizukuManager`/`SystemSettingsBridge`。

**Spec:** `docs/superpowers/specs/2026-12-26-morning-volume-and-goodnight-design.md`

## Global Constraints

- 晨报音量：`86`（`VolumeController.get(context).set(86)`，媒体流 `STREAM_MUSIC`）。
- 晨报音乐：`music.playRequest("genre", "轻音乐", "", "")`，仅在 `!music.state.value.isPlaying` 时触发；其他晨报逻辑（抓取/缓存/文案/800 字上限）一律不变。
- 晚安问候原文（播报与气泡一致）：`晚安，辛苦了一天，祝你今晚好梦，睡个好觉。`（只有句末一个句号）。
- 晚安顺序严格为：问候 TTS 播完（或超时/手动停止兜底）→ 音量 `50` → 睡眠音乐（候选顺序 `("scene","助眠")` → `("scene","睡眠")` → `("genre","轻音乐")`）→ 15 分钟（`900_000L` ms）睡眠定时器 → DND on。
- 15 分钟到点只停音乐（`music.stop()`），**不**关闭免打扰；15 分钟内用户显式点歌/切歌取消该定时器。
- DND 失败绝不弹系统设置页、不抛异常中断后续流程；免打扰不影响媒体音乐播放。
- 睡眠歌单命中判据：`result != null && result.contextLabel.startsWith("歌单")`（排除 `playPlaylist` 内部回退热歌榜的情况）。
- 晚安路由 `keywords = emptyList()`、`confirm = ConfirmMode.NEVER`，只靠整句 `patterns` 命中；`DefaultAssistantRoutes.SEED_VERSION` 从 `16` 升到 `17`（`migrate` 已有 `fromVersion < SEED_VERSION` 自动追加缺失默认路由逻辑，`DefaultAssistantRoutes.kt:763`）。
- `good_night` 必须加入 `LocalCapabilityRegistry.inProcessCapabilities`（`LocalCapabilityExecutor.SUPPORTED_CAPABILITIES` 直接引用它，`ChatViewModel.executeLocalCapability` 才会走进程内执行器）。
- 环境：`GRADLE_USER_HOME=D:\Moved\.gradle`；测试任务 `:app:testGithubPerfUnitTest`（支持 `--tests` 过滤；若遇 `No tests found` 再退 `JUnitCore`）；APK 构建 `assembleGithubPerf` 必须隐藏运行（直接 `wscript.exe //nologo <vbs>` 调 `call .\gradlew.bat`，不弹窗、不新建计划任务）。
- Git：只推 `minipilot`（`git push minipilot main`），**永不推 `origin`**。包名验证槽位：`com.openminis.app.dev`（不动 `com.openminis.app`）。当前 ADB 有多台设备在线，所有 `adb` 命令必须显式 `-s <serial>` 并先核实设备型号/已装包。

## Review Focus

1. **TTS 根本不朗读（引擎未就绪、静音开关关闭、文本瞬间播完）**：`reader.isSpeaking.value` 立即为 false 时也必须触发 `onFinished`，不能永远挂起晚安后续。→ Task 4 测试。
2. **用户手动停掉播报或发起新一轮播报把晚安播报顶掉**：晚安后续仍应执行且只执行一次（用 token 去重），不能因协程 `CancellationException` 导致永不执行或执行两次。→ Task 4 测试。
3. **「晚安故事」「晚安文案」「晚安模式」或带「晚安」的长句误触发**：整句正则 + `exclude` + `keywords` 为空保证不误伤。→ Task 2 测试。
4. **老设备已持久化 `routes.json`（`defaultsVersion=16`）**：升 `SEED_VERSION=17` 后 `AssistantRouteStore.migrate` 自动补入 `life.good-night`；`migrate` 不会重复添加已存在的 id。→ Task 2 测试。
5. **15 分钟定时期间自动切下一首 vs 用户手动切歌**：自动连播 `advance(automatic = true)` 不取消定时器；用户手动 `next()/previous()/playAt()/playTracks()/playRequest()` 取消定时器；重新晚安覆盖旧定时器。→ Task 3 测试。

---

### Task 1: 晨报播报前音量 86% + 轻音乐歌单

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt:66`（`shouldStartMusic` 附近）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt:877-917`（`morningBrief` 方法）
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt`（追加测试）

**Interfaces:**
- Consumes: `VolumeController.get(context).set(percent: Int, streamName: String? = null): VolumeController.VolumeResult`（`VolumeResult.success: Boolean`）；`MusicPlayerController.get(context).playRequest(kind, query, artist, chart)`（`suspend`，需在 `Dispatchers.Main` 调用）。
- Produces:
  - `MorningBriefComposer.VOLUME_PERCENT: Int = 86`
  - `MorningBriefComposer.MUSIC_KIND: String = "genre"`
  - `MorningBriefComposer.MUSIC_QUERY: String = "轻音乐"`
  - `MorningBriefComposer.musicRequest(isPlaying: Boolean): Pair<String, String>?`（`isPlaying=true` 返回 `null`，否则返回 `"genre" to "轻音乐"`；替代 `shouldStartMusic` 在 `LocalCapabilityExecutor` 中的用途，`shouldStartMusic` 可保留委托给 `musicRequest(isPlaying) != null` 以免破坏既有测试）。

- [ ] **Step 1: Write the failing test**

在 `MorningBriefComposerTest.kt` 类内追加：
```kotlin
@Test
fun `morning brief volume target is 86 percent and idle music is light music genre`() {
    assertEquals(86, MorningBriefComposer.VOLUME_PERCENT)
    assertEquals("genre" to "轻音乐", MorningBriefComposer.musicRequest(isPlaying = false))
    assertEquals(null, MorningBriefComposer.musicRequest(isPlaying = true))
}
```
同时检查 `MorningBriefComposerTest.kt` 中若有针对 `shouldStartMusic` 的旧测试，确认其继续通过。

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefComposerTest"`
Expected: 编译失败，`Unresolved reference: VOLUME_PERCENT` / `musicRequest`。

- [ ] **Step 3: Implement in `MorningBriefComposer.kt` and `LocalCapabilityExecutor.kt`**

`MorningBriefComposer.kt` 增加常量与 `musicRequest(isPlaying: Boolean): Pair<String, String>?`，`shouldStartMusic(isPlaying)` 改为 `musicRequest(isPlaying) != null`。

`LocalCapabilityExecutor.morningBrief` 中替换原 `val music = ...` 到 `shouldStartMusic` 的代码块（放在拼好 `text` 之后、`return NativeOffloadResult(0, text)` 之前）：
- 先 `runCatching { VolumeController.get(context).set(MorningBriefComposer.VOLUME_PERCENT) }`，结果 `!it.success` 或异常时用 `AppLogger.warning(TAG, ...)` 记录（音量失败不影响晨报正文）。`VolumeController` 与 `LocalCapabilityExecutor` 同包，无需 import。
- 再按 `MorningBriefComposer.musicRequest(music.state.value.isPlaying)` 取 `(kind, query)`，非空时 `withContext(Dispatchers.Main) { music.playRequest(kind, query, "", "") }`，异常 catch 记 `AppLogger.warning`。
- `AssistantFastPath.trace` 里补上 `volume=86` 与音乐 kind/query（便于真机取证）。

- [ ] **Step 4: Run test to verify it passes**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.MorningBriefComposerTest"`
Expected: BUILD SUCCESSFUL。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/execution/MorningBriefComposer.kt src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/MorningBriefComposerTest.kt
git commit -m "feat(fastpath): 晨报播报前音量调至86%并播放轻音乐"
```

---

### Task 2: 晚安能力注册、整句路由与持久化迁移（SEED_VERSION 16 → 17）

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/routing/LocalCapabilityRegistry.kt:356-376`（`morning_brief` 声明与 `inProcessCapabilities`）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/routing/DefaultAssistantRoutes.kt:4`（`SEED_VERSION`）与 `:453-466`（`life.morning-brief` 之后追加 `life.good-night`）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalSpokenSummary.kt:76`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/routing/GoodNightRouteTest.kt`（新建）
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/LocalSpokenSummaryTest.kt`（追加）

**Interfaces:**
- Consumes: `DefaultAssistantRoutes.migrate(loaded: List<AssistantRoute>, fromVersion: Int): List<AssistantRoute>`；`LocalSpokenSummary.forCapability(capability, action, output, answer, success)`。
- Produces:
  - 能力 id `"good_night"`、action `"play"`（`readOnly=false`, `risk=LOW`, 无必需槽位），在 `inProcessCapabilities` 内。
  - 路由 id `"life.good-night"`，capability `"good_night"`、action `"play"`、priority `240`（高于晨报 230，无冲突关键词）、`confirm = ConfirmMode.NEVER`、`keywords = emptyList()`、`SEED_VERSION = 17`。
  - 晚安文案常量放在 Task 4 的 `GoodNightCoordinator.GREETING`；本任务 `goodNight` 执行函数直接引用该常量（若并行开发先用同一字符串字面量，Task 4 落地常量后统一引用）。

- [ ] **Step 1: Write the failing test**

新建 `GoodNightRouteTest.kt`（风格对齐 `MorningBriefRouteTest.kt`）：
- `greeting triggers hit local good night route`：对 `"晚安"`, `"晚安！"`, `"晚安啦"`, `"晚安，好梦"`, `"晚安好梦"`, `"good night"`, `"Good Night!"`, `"goodnight"`, `"night"` 断言 `RouteDecision.Local`，`capability == "good_night"`、`action == "play"`、`needsConfirmation == false`、`needsModelExtraction == false`。
- `non command mentions stay out of good night route`：对 `"给我讲个晚安故事"`, `"晚安文案怎么写"`, `"我们讨论一下晚安功能"`, `"晚安模式是什么"`, `"每天定时说晚安"`, `"他说晚安之后就挂了电话"` 断言 `!(d is RouteDecision.Local && d.capability == "good_night")`。
- `existing morning brief and other routes not stolen`：断言 `"早上好"` 仍路由到 `morning_brief`。
- `migrate from 16 adds good night once and keeps user edits`：从 `DefaultAssistantRoutes.all.filter { it.id != "life.good-night" }` 调 `migrate(list, 16)`，断言结果包含 `life.good-night` 恰好一次；对已含 `life.good-night` 的列表再调 `migrate(list, 16)` 仍恰好一次。
- `good_night registered in process capability`：断言 `LocalCapabilityRegistry.supports("good_night", "play")` 为 true 且 `"good_night" in LocalCapabilityRegistry.inProcessCapabilities`。

在 `LocalSpokenSummaryTest.kt` 追加：`forCapability("good_night", "play", greeting, greeting, true)` 返回 `greeting`（用与 `GoodNightCoordinator.GREETING` 相同的字面量 `"晚安，辛苦了一天，祝你今晚好梦，睡个好觉。"`；若 Task 4 尚未建该类则此处先用字面量，Task 4 可再补一条引用常量的一致性断言）。

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.routing.GoodNightRouteTest" --tests "com.openminis.app.assistant.execution.LocalSpokenSummaryTest"`
Expected: 编译失败或断言失败（`good_night` 不存在）。

- [ ] **Step 3: Implement registry, route, seed version, spoken summary**

1. `LocalCapabilityRegistry.kt`：在 `morning_brief` 后添加：
   `LocalCapability("good_night", "Good night", mapOf("play" to action("play", false, CapabilityRisk.LOW)))`
   并在 `inProcessCapabilities` 的 `"morning_brief"` 后加 `"good_night"`。
2. `DefaultAssistantRoutes.kt`：`SEED_VERSION = 17`。在 `life.morning-brief` 后追加：
   - `id = "life.good-night"`, `label = "Good night"`, `category = "life"`, `capability = "good_night"`, `action = "play"`, `priority = 240`
   - `keywords = emptyList()`
   - `patterns`（`RegexOption.IGNORE_CASE` 由 `AssistantRouteMatcher.kt:65` 保证；注意 `normalizeText` 会把全角标点转半角、压缩空白）：
     - `"""^(?:晚安|晚安啦|晚安咯|晚安好梦|晚安，好梦|晚安安)[!.,~～\s啦咯吧呀啊呢]*$"""`
     - `"""^(?:good\s*night|nighty\s*night|night)[!.,~～\s]*$"""`
     - 检查第一条 pattern 与 `exclude`：`patterns` 已锚定整句，`exclude` 再配 `listOf("讨论", "文案", "功能", "实现", "方案", "定时", "每天", "故事", "模式")`。注意 `"晚安，好梦"` 里的逗号经 `normalizeText` 后仍是 ASCII `,`（`normalizeText` 只把 `。；：！？` 转半角——**须先核实 `normalizeText` 是否把 `，` 也转成 `,`**，所以 pattern 用 `^(?:晚安[，,]?\s*(?:好梦)?|...)` 形式同时兼容 `，` 和 `,`）。建议在 pattern 中用 `[，,]?` 写死两种逗号，避免依赖归一化细节。
   - `examples = listOf("晚安", "晚安好梦")`，`confirm = ConfirmMode.NEVER`。
3. `LocalSpokenSummary.kt`：在 `"morning_brief" -> answer` 后加 `"good_night" -> answer`。

- [ ] **Step 4: Run test to verify it passes**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.routing.GoodNightRouteTest" --tests "com.openminis.app.assistant.routing.MorningBriefRouteTest" --tests "com.openminis.app.assistant.execution.LocalSpokenSummaryTest" --tests "com.openminis.app.assistant.routing.AssistantRouteStoreTest"`
Expected: BUILD SUCCESSFUL（若 `AssistantRouteStoreTest` 因基线既有失败而红，按仓库规则对比 pristine 树确认非本次引入）。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/routing/ src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalSpokenSummary.kt src/android/app/src/test/java/com/openminis/app/assistant/routing/GoodNightRouteTest.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/LocalSpokenSummaryTest.kt
git commit -m "feat(fastpath): 新增晚安本地路由与 good_night 能力注册"
```

---

### Task 3: `MusicPlayerController` 15 分钟睡眠定时器

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/media/music/MusicPlayerController.kt`（字段区 ~:97、transport 区 ~:349-470、`playRequest` ~:162）
- Create: `src/android/app/src/main/java/com/openminis/app/media/music/SleepTimer.kt`（纯协程计时封装，便于用 `runTest` 虚拟时钟单测）
- Test: `src/android/app/src/test/java/com/openminis/app/media/music/SleepTimerTest.kt`（新建；先确认 `src/android/app/build.gradle.kts` 已有 `kotlinx-coroutines-test` 测试依赖，若没有则补上）

**Interfaces:**
- Consumes: `kotlinx.coroutines.CoroutineScope`、`delay`、`Job`。
- Produces:
  - `class SleepTimer(private val scope: CoroutineScope)`：
    - `fun start(durationMs: Long, onExpire: () -> Unit)`（取消旧计时，到点调用 `onExpire` 并清空当前 job 引用）
    - `fun cancel()`（取消计时；幂等）
    - `val isActive: Boolean`（当前是否有未到期计时；到期触发后变回 false）
  - `MusicPlayerController` 公开方法：
    - `fun scheduleSleepTimer(durationMs: Long)`：内部委托 `sleepTimer.start(durationMs) { stop() }`
    - `fun cancelSleepTimer()`：委托 `sleepTimer.cancel()`

- [ ] **Step 1: Write the failing test**

`SleepTimerTest.kt` 使用 `kotlinx.coroutines.test.runTest`：
- `expires after duration and invokes callback once`：`start(900_000L)`，`advanceTimeBy(899_999)` 后 `assertTrue(t.isActive)` 且回调未触发；再 `advanceTimeBy(1)` 后回调恰好 1 次、`!t.isActive`。
- `restart resets the deadline`：`start(10_000)` 后 `advanceTimeBy(8_000)` 再 `start(10_000)`，再 `advanceTimeBy(5_000)` 不触发，再 `advanceTimeBy(5_000)` 触发一次。
- `cancel prevents expiry and is idempotent`：`start` 后 `cancel()`、`cancel()`，`advanceTimeBy(20_000)` 回调 0 次、`!t.isActive`。

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.media.music.SleepTimerTest"`
Expected: 编译失败 `Unresolved reference: SleepTimer`。

- [ ] **Step 3: Implement `SleepTimer` and wire into `MusicPlayerController`**

1. `SleepTimer.kt`：`private var job: Job? = null`；`isActive` 返回 `job?.isActive == true`。`start` 先 `job?.cancel()`，再 `job = scope.launch { try { delay(durationMs); onExpire() } finally { /* 仅当仍是当前 job 时清空 */ } }`。注意清理引用时用局部变量捕获当前 `Job` 比较，避免旧 job 的 `finally` 清掉新 job（或者简单地在 `start` 覆盖、`cancel` 置 null，到期后 `job` 自然 completed 使 `isActive == false`——用 `job?.isActive == true` 判断最简单可靠）。
2. `MusicPlayerController.kt`：
   - 新增 `private val sleepTimer = SleepTimer(scope)`。
   - 新增 `fun scheduleSleepTimer(durationMs: Long) = sleepTimer.start(durationMs) { stop() }` 与 `fun cancelSleepTimer() = sleepTimer.cancel()`。`release()` 里加 `sleepTimer.cancel()`。
   - 在以下**用户显式操作**公开入口首行调用 `sleepTimer.cancel()`（`playRequest` 内部调 `playChart`/`playRecent` 等重复 cancel 无害且幂等）：
     - `playRequest(...)`、`playRecent()`、`playDaily()`、`playLiked()`、`playChart(...)`、`playTracks(...)`、`next()`、`previous()`、`playAt(...)`、`resume()`（用户在睡前定时内手动恢复播放也应取消自动停止）。
     - **不**在 `advance(automatic = true)`、`startQueue`、`startCurrent` 里 cancel，保证自动连播与晚安内部 `playRequest` 之后调用 `scheduleSleepTimer` 的顺序不受影响（晚安总是在 `playRequest` 返回**之后**才调 `scheduleSleepTimer`，因此 `playRequest` 里的 cancel 不会误杀新定时器）。

- [ ] **Step 4: Run test to verify it passes**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.media.music.SleepTimerTest"`
Expected: BUILD SUCCESSFUL，3 tests PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/media/music/SleepTimer.kt src/android/app/src/main/java/com/openminis/app/media/music/MusicPlayerController.kt src/android/app/src/test/java/com/openminis/app/media/music/SleepTimerTest.kt src/android/app/build.gradle.kts
git commit -m "feat(music): 播放器支持可取消的睡眠定时器，手动点歌自动取消"
```
（若 `build.gradle.kts` 未改动，`git add` 不报错会自动忽略未变更文件。）

---

### Task 4: 晚安核心编排 `GoodNightRoutine`（纯逻辑，可单测顺序与兜底）

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/assistant/execution/GoodNightRoutine.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/assistant/execution/GoodNightRoutineTest.kt`

**Interfaces:**
- Consumes: 纯 Kotlin 函数接口（不依赖 Android `Context`，便于 JVM `runTest`）。
- Produces:
  - 常量：`const val GREETING = "晚安，辛苦了一天，祝你今晚好梦，睡个好觉。"`、`const val VOLUME_PERCENT = 50`、`const val SLEEP_DURATION_MS = 15 * 60 * 1000L`（900_000L）、`CANDIDATE_MUSIC: List<Pair<String, String>> = listOf("scene" to "助眠", "scene" to "睡眠", "genre" to "轻音乐")`。
  - `data class MusicAttempt(val kind: String, val query: String, val foundPlaylist: Boolean, val startedTrack: Boolean)`
  - `data class GoodNightHooks(...)`（函数类型字段，构造时全部注入）：
    - `setVolume: suspend (Int) -> Boolean`
    - `playMusic: suspend (kind: String, query: String) -> MusicAttempt`
    - `scheduleStop: (Long) -> Unit`
    - `enableDnd: suspend () -> Boolean`
    - `onLog: (String) -> Unit = {}`
  - `class GoodNightRoutine(private val scope: CoroutineScope, private val hooks: GoodNightHooks, private val fallbackDelayMs: Long = 20_000L)`：
    - `fun onGreetingReady(): Long`：登记一次「待执行」并返回本次 `token: Long`（`Long` 递增）。同时启动一个 `scope.launch` 兜底协程：`delay(fallbackDelayMs)` 后若该 token 仍未执行则执行。若重复调用 `onGreetingReady()`，新 token 取代旧 token（旧 token 再触发无效）。
    - `fun onGreetingFinished(token: Long)`：取消该 token 的兜底等待，立即在 `scope` 中触发执行（与兜底协程通过同一 `synchronized(lock)` 标记 `consumedToken` 保证全局恰好执行一次）。
    - 执行体 `private suspend fun executeRoutine()` 严格顺序：
      1. `hooks.setVolume(VOLUME_PERCENT)`（异常 catch 记 `onLog`，继续）
      2. 遍历 `CANDIDATE_MUSIC` 调 `hooks.playMusic(kind, query)`：
         - 若 `attempt.foundPlaylist` 为 true：停止遍历，`hooks.scheduleStop(SLEEP_DURATION_MS)`，break。
         - 若循环完三个都没 `foundPlaylist`：若有 `startedTrack == true` 的候选也调一次 `hooks.scheduleStop(SLEEP_DURATION_MS)`；若三个全 `startedTrack == false`（彻底没放出来歌）**不**挂定时器，记 `onLog("no-sleep-music")`。
      3. `hooks.enableDnd()`（放在放歌之后立即开启；15 分钟定时器已经挂好，定时器到期只停音乐不影响 DND）。异常 catch 记 `onLog`。

- [ ] **Step 1: Write the failing test**

`GoodNightRoutineTest.kt` 用 `runTest` + `UnconfinedTestDispatcher()`（或 `StandardTestDispatcher` + `runCurrent()`）记录事件到 `mutableListOf<String>()`：
1. `executes volume music timer dnd in exact order once`：
   - `setVolume` 记录 `"volume:$it"` 返回 true；`playMusic` 记录 `"music:$kind/$query"` 并在第一个候选返回 `MusicAttempt(kind, query, foundPlaylist = true, startedTrack = true)`；`scheduleStop` 记录 `"timer:$it"`；`enableDnd` 记录 `"dnd"` 返回 true。
   - `val token = routine.onGreetingReady()`；先断言事件列表为空（`onGreetingReady` 本身不执行任何动作）。
   - 调 `routine.onGreetingFinished(token)` 后 `runCurrent()` / `advanceUntilIdle()`：断言事件顺序恰好为 `["volume:50", "music:scene/助眠", "timer:900000", "dnd"]`。再次调 `onGreetingFinished(token)` 或推进超过 `fallbackDelayMs`，事件列表不变（不重复执行）。
2. `fallback timer runs routine if announcement callback never arrives`：
   - `onGreetingReady()` 后不手动调 `onGreetingFinished`，`advanceTimeBy(fallbackDelayMs + 1)` 后动作恰好执行一遍。
3. `fallback playlist chain skips non-playlist chart fallback`：
   - `playMusic` 第一次返回 `MusicAttempt("scene","助眠", foundPlaylist = false, startedTrack = true)`（模拟回退热歌榜），第二次返回 `foundPlaylist = true`：断言调用了「助眠」和「睡眠」，未调用「轻音乐」，且只挂一次 `timer:900000`。
4. `all candidates fail playlist match but started a track still schedules stop`：
   - 三次 `foundPlaylist = false, startedTrack = true`：三次都尝试，挂一次 `timer:900000`，随后执行 `dnd`。
5. `all candidates fail to start any track skips timer but still enables dnd`：
   - 三次 `startedTrack = false`：无 `timer:` 事件，仍有 `volume:50` 与 `dnd`。
6. `newer greeting token invalidates older one`：
   - 连续两次 `onGreetingReady()` 得 `t1`、`t2`，`onGreetingFinished(t1)` 不触发执行；`onGreetingFinished(t2)` 执行一次；之后推进时间不再执行。
7. `hook exceptions do not break subsequent steps`：
   - `setVolume` 抛异常、`playMusic` 第一个候选抛异常（其余成功）时，`dnd` 与 `timer` 依然被调用。

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.GoodNightRoutineTest"`
Expected: 编译失败 `Unresolved reference: GoodNightRoutine`。

- [ ] **Step 3: Implement `GoodNightRoutine.kt`**

按上述接口实现，关键点：
- 用 `private val lock = Any()`、`private var pendingToken = 0L`、`private var nextToken = 0L`、`private var fallbackJob: Job? = null` 保护状态。
- `onGreetingReady()`：synchronized 内 `nextToken++`、赋给 `pendingToken`、取消 `fallbackJob`、启动新 `fallbackJob = scope.launch { delay(fallbackDelayMs); trigger(token) }`，返回 `token`。
- `onGreetingFinished(token)` 直接调内部 `trigger(token)`。
- `trigger(token)`：synchronized 内检查 `token == pendingToken`（仅当前最新 token 有效且未消费），满足则 `pendingToken = 0L`、`fallbackJob?.cancel()`（注意：若当前就在 `fallbackJob` 协程里调用，`cancel()` 会取消自身协程导致后续 `suspend` 立即抛 `CancellationException`！**必须先把要跑的 body 通过 `scope.launch(start = CoroutineStart.UNDISPATCHED)` 或在 launch 前先把 `fallbackJob` 的取消逻辑剥离：只记录 job 引用，取消时判断 `fallbackJob !== currentCoroutineJob`；更稳妥的做法是 `fallbackJob` 里只做 `delay(fallbackDelayMs)`，循环外再调 `trigger(token)`**——即 `fallbackJob = scope.launch { delay(fallbackDelayMs); trigger(token) }` 中 `trigger` 不在 `delay` 所在的 cancellable context 里继续跑 suspend，而是 `scope.launch { executeRoutineSafely() }` 新起一个独立子协程执行 `executeRoutine()`）。实现时让 `trigger` 只做状态翻转并 `scope.launch { runCatching { executeRoutine() } }`，绝不在被取消的 job 上下文里执行 `executeRoutine()`。
- 把 `LocalCapabilityExecutor.goodNight` 要用的文案引用改到 `GoodNightCoordinator`（Task 5）或直接用 `GoodNightRoutine.GREETING`；在 `LocalSpokenSummaryTest` 补一条 `assertEquals(GoodNightRoutine.GREETING, ...)`。

- [ ] **Step 4: Run test to verify it passes**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.GoodNightRoutineTest"`
Expected: 7 tests PASS。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/execution/GoodNightRoutine.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/GoodNightRoutineTest.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/LocalSpokenSummaryTest.kt
git commit -m "feat(fastpath): 晚安后续动作纯逻辑编排与单次/兜底/回退测试"
```

---

### Task 5: 晚安接入执行器、播报完成回调与真实设备动作

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/assistant/execution/GoodNightCoordinator.kt`（Android 侧单例：持有 `GoodNightRoutine` 并提供真实 `GoodNightHooks`）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/execution/LocalCapabilityExecutor.kt`（`execute` 分发 `"good_night"`、`morningBrief` 下方新增 `goodNight()` 与静默 DND）
- Modify: `src/android/app/src/main/java/com/openminis/app/assistant/routing/LocalCapabilityRegistry.kt`（`displayLabel` 的 noun 补 `"good_night" -> "晚安"` 或复用 `"morning_brief"` 一并处理；`action` 的 `"play"` 已有 `"播放"`，若嫌「播放晚安」别扭可让 `displayLabel` 对 `good_night` 返回 `"晚安问候"`）
- Modify: `src/android/app/src/main/java/com/openminis/app/ui/chat/voice/LocalActionVoiceConfirmer.kt:200-279`（`announceSummary` 与 `announce` 增加可选 `onFinished: () -> Unit = {}`）
- Modify: `src/android/app/src/main/java/com/openminis/app/ui/chat/ChatViewModel.kt:11988-11990`（`local.capability == "good_night"` 时传 `onFinished`）

**Interfaces:**
- Consumes:
  - Task 4 的 `GoodNightRoutine`、`GoodNightHooks`、`MusicAttempt`、`GREETING`。
  - Task 3 的 `MusicPlayerController.scheduleSleepTimer(durationMs)` / `playRequest(...)`。
  - `VolumeController.get(context).set(50)`。
  - `ShizukuManager.runProcess(arrayOf("cmd", "notification", "set_dnd", "on"))`、`Settings.Global` 的 `zen_mode`（0=关，非 0=开；`cmd notification set_dnd on` 在 Android 上通常映射为 priority/alarms 模式，非 0 即算开启，读回逻辑与 `LocalCapabilityExecutor.settingApplied` 中 `dnd` 一致）。
- Produces:
  - `GoodNightCoordinator.get(context: Context): GoodNightCoordinator`
  - `GoodNightCoordinator.routine: GoodNightRoutine`（内部 scope 为 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`）
  - `LocalCapabilityExecutor` 私有方法 `private fun goodNight(): NativeOffloadResult` 返回 `NativeOffloadResult(0, GoodNightRoutine.GREETING)`，并调用 `GoodNightCoordinator.get(context).arm()` 登记 pending token。
  - `GoodNightCoordinator.onGreetingFinished(token: Long)` 供 `ChatViewModel` 回调调用。
  - `LocalActionVoiceConfirmer.announceSummary(text: String, onFinished: () -> Unit = {})`（默认参数保持其他调用点二进制/源码兼容；`announce(text, onFinished)` 在播报结束、超时或手动停止后在 `finally` 之后用 `runCatching { onFinished() }` 回调，仅当前最新 `generation` 或自然结束时回调）。

- [ ] **Step 1: Write the failing test / source-contract checks**

本任务涉及 Android framework（`AudioManager`、`ShizukuManager`、`ReadAloudPlayer`），JVM 单测覆盖以下纯逻辑与契约：
- 在 `GoodNightRoutineTest` 追加 `greeting constant is the exact approved sentence`：断言 `GoodNightRoutine.GREETING == "晚安，辛苦了一天，祝你今晚好梦，睡个好觉。"`，且只有一个 `。`。
- 新建 `GoodNightWiringSourceTest.kt`（源码契约测试，注意读文件时统一 `.replace("\r\n", "\n")` 防 CRLF，参考仓库已有 source-grep 测试）：
  - `LocalCapabilityExecutor.kt` 包含 `"good_night" -> goodNight(`。
  - `LocalCapabilityExecutor.morningBrief` 源码段（截取 `private suspend fun morningBrief` 到下一个 `private fun` 之间）包含 `MorningBriefComposer.VOLUME_PERCENT` 与 `MorningBriefComposer.musicRequest`。
  - `ChatViewModel.kt` 中 `announceSummary` 调用处包含 `local.capability == "good_night"` 与 `onFinished`。

- [ ] **Step 2: Run test to verify it fails**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.GoodNightWiringSourceTest" --tests "com.openminis.app.assistant.execution.GoodNightRoutineTest"`
Expected: `GoodNightWiringSourceTest` 失败（源码尚未接线）。

- [ ] **Step 3: Implement coordinator, executor branch, announce callback, ChatViewModel hook**

1. `GoodNightCoordinator.kt`：
   - `arm(): Long` 返回 `routine.onGreetingReady()`，并存 `lastToken`（供 `onGreetingFinished(token)` 转发给 `routine.onGreetingFinished(token)`）。
   - `routine` 的 `hooks` 实现：
     - `setVolume = { pct -> VolumeController.get(appContext).set(pct).success }`（无需主线程，`AudioManager` 线程安全）。
     - `playMusic = { kind, query -> withContext(Dispatchers.Main) { MusicPlayerController.get(appContext).playRequest(kind, query, "", "") } }` 结果映射为 `MusicAttempt(kind, query, foundPlaylist = r?.contextLabel?.startsWith("歌单") == true, startedTrack = r != null)`。
     - `scheduleStop = { ms -> MusicPlayerController.get(appContext).scheduleSleepTimer(ms) }`。
     - `enableDnd = { enableDndSilently(appContext) }`：`suspend`，内部逻辑：
       1. 若 `ShizukuManager.isReady()`：`ShizukuManager.runProcess(arrayOf("cmd", "notification", "set_dnd", "on"))`；然后轮询 `settings get global zen_mode` 非 0（复用现有 READBACK 3 次×150ms 节奏）为 true 则返回 true。
       2. 若 Shizuku 未就绪或上一步未确认：`SystemSettingsBridge.write(appContext, "global", "zen_mode", "1")`（走 DIRECT `WRITE_SECURE_SETTINGS` 或 helper），返回 `res.ok`；若当前已是非 0（用户本来就开着免打扰），直接返回 true。
       3. 再补一次非侵入式尝试：`NotificationManager` 若 `isNotificationPolicyAccessGranted` 为 true，调 `notificationManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)`（或 `ALL` 之外的优先级档）并返回 true。
       4. 全部失败仅 `AppLogger.warning` 与 `AssistantFastPath.trace`，返回 false，**绝不调用 `openSettings`**。
     - `onLog` 同时写 `AppLogger.info("GoodNight", msg)` 与 `AssistantFastPath.trace(appContext, "good-night: $msg")`。
2. `LocalCapabilityExecutor.kt`：
   - `when (decision.capability)` 增加 `"good_night" -> goodNight()`。
   - `private fun goodNight(): NativeOffloadResult { GoodNightCoordinator.get(context).arm(); return NativeOffloadResult(0, GoodNightRoutine.GREETING) }`。
   - `LocalResultFormatter.answer` 对非 JSON 字符串原样返回：先确认 `LocalResultFormatter` 对纯中文文本的处理（可读一下该类），确保 `answer == GoodNightRoutine.GREETING`；若它改写纯文本，则在 `goodNight()` 返回的字符串保证纯文本即可（晨报同样纯文本已验证可整段播报）。
3. `LocalActionVoiceConfirmer.kt`：
   - `fun announceSummary(text: String, onFinished: () -> Unit = {})`：若 `text.isBlank()` 时直接 `runCatching { onFinished() }` 返回；否则 `announce(text, onFinished)`。
   - `private fun announce(text: String, onFinished: () -> Unit = {})`：在 `scope.launch` 的 `try { ... }` 末尾（`finally` 之后的位置，或单独外层 `try/finally` 之后）加回调调用。注意：`announceJob?.cancel()` 会取消上一个协程，被取消协程若走 `finally` 也会跑到 `onFinished`——这对「被新播报打断也要执行晚安」是期望的，但**若取消来源于新的一次 `goodNight()`，旧 token 已被 `GoodNightRoutine` 作废，回调旧 token 不会重复执行**（天然由 Task 4 的 token 去重保护）。因此直接让 `announceJob` 在结束时（`try` 正常结束或 `catch (ce: CancellationException)` 分支重抛前/后）调用一次 `runCatching { onFinished() }` 最稳妥；注意不要在 `finally` 里调用会触发协程挂起的操作，`onFinished` 是非挂起的 `() -> Unit` 很安全。
4. `ChatViewModel.kt:11988`：
   把 `localActionVoice.announceSummary(execution.spokenSummary)` 改为：
   ```kotlin
   if (local.capability == "good_night") {
       val token = com.openminis.app.assistant.execution.GoodNightCoordinator.get(context).armedTokenForCurrentTurn()
           ?: com.openminis.app.assistant.execution.GoodNightCoordinator.get(context).arm()
       localActionVoice.announceSummary(execution.spokenSummary) {
           com.openminis.app.assistant.execution.GoodNightCoordinator.get(context).onGreetingFinished(token)
       }
   } else {
       localActionVoice.announceSummary(execution.spokenSummary)
   }
   ```
   简化：`GoodNightCoordinator.arm()` 返回 token 并存在 `GoodNightCoordinator.lastArmedToken`；`LocalCapabilityExecutor.goodNight()` 里 `arm()` 保存 token；`ChatViewModel` 直接读 `GoodNightCoordinator.get(context).lastArmedToken` 并传 `onFinished = { GoodNightCoordinator.get(context).onGreetingFinished(token) }`。若 `lastArmedToken` 为空（异常兜底）则不传回调，由 `fallbackDelayMs` 兜底执行。

- [ ] **Step 4: Run tests to verify they pass**

Run: `cd /d/minis-src/src/android && GRADLE_USER_HOME=D:/Moved/.gradle ./gradlew.bat :app:testGithubPerfUnitTest --tests "com.openminis.app.assistant.execution.GoodNight*" --tests "com.openminis.app.assistant.execution.MorningBrief*" --tests "com.openminis.app.assistant.execution.LocalSpokenSummaryTest" --tests "com.openminis.app.assistant.routing.GoodNightRouteTest" --tests "com.openminis.app.assistant.routing.MorningBriefRouteTest" --tests "com.openminis.app.media.music.SleepTimerTest"`
Expected: BUILD SUCCESSFUL，全部定向测试 PASS（`MorningBriefLoaderTest` 等在 `--tests` 通配下也一起跑绿）。

- [ ] **Step 5: Commit**

```bash
git add src/android/app/src/main/java/com/openminis/app/assistant/execution/ src/android/app/src/main/java/com/openminis/app/assistant/routing/LocalCapabilityRegistry.kt src/android/app/src/main/java/com/openminis/app/ui/chat/voice/LocalActionVoiceConfirmer.kt src/android/app/src/main/java/com/openminis/app/ui/chat/ChatViewModel.kt src/android/app/src/test/java/com/openminis/app/assistant/execution/
git commit -m "feat(fastpath): 晚安问候播完后调50%音量、放助眠音乐15分钟并开免打扰"
```

---

### Task 6: 隐藏构建 APK、装机与真机验证、推送

**Files:**
- Create（仅临时目录 `.tmp-build/`，不入库）: 隐藏构建 VBS 与日志
- Evidence: `reports/2026-12-26-morning-goodnight-verification.md`（命令、输出摘要、trace 摘录，归档入库或按仓库 reports 惯例处理）

**Interfaces:**
- Consumes: Task 1–5 的全部代码与提交。
- Produces: 装机可验证的 `com.openminis.app.dev` APK；真机 trace 证据；`minipilot/main` 远端同步。

- [ ] **Step 1: 复核测试与代码状态**

- 跑全部本次相关定向测试（Task 5 Step 4 命令），全部 PASS。
- `git status` 干净（仅剩预期文件）。

- [ ] **Step 2: 隐藏构建 `assembleGithubPerf`**

在 `D:\minis-src\.tmp-build\` 写 `build-morning-goodnight.vbs`：
- `sh.Run("cmd /c cd /d D:\minis-src\src\android && set ""GRADLE_USER_HOME=D:\Moved\.gradle"" && call .\gradlew.bat assembleGithubPerf > ""D:\minis-src\.tmp-build\build-morning-goodnight.log"" 2>&1", 0, True)`（VBS 字符串内双引号要写成 `""`，注意嵌套转义；更简单做法：在 cmd 行里直接设 `GRADLE_USER_HOME` 或写一个 `.bat` 由 VBS `sh.Run("cmd /c ""...bat""", 0, True)` 调用 `.bat`）。
- 结束后把退出码写入 `build-morning-goodnight.done`。
- 直接运行 `wscript.exe //nologo D:\minis-src\.tmp-build\build-morning-goodnight.vbs`（前台同步等待或后台轮询 `.done`），不新建计划任务、不弹窗。若编译 OOM，参考记忆用 `-Dorg.gradle.jvmargs=-Xmx6144m`。
- 检查 `BUILD SUCCESSFUL` 与 APK 产出路径（`src/android/app/build/outputs/apk/githubPerf/` 下 `app-github-perf.apk` 或带版本名 APK）。

- [ ] **Step 3: 选择正确的测试设备并安装 `com.openminis.app.dev`**

- 执行 `adb devices -l`，对每台设备查 `adb -s <serial> shell getprop ro.product.model` 与 `pm path com.openminis.app.dev`：
  - 优先选**已装有 `com.openminis.app.dev` 且当前没有其他会话在用**的设备（历史常用 ELS-AN00 / `192.168.2.15:5555`）。
  - 若无法判断哪台空闲，**不要贸然覆盖安装打断用户正在用的设备**——向用户说明在线设备列表并询问装哪台，或先做编译/单测交付并说明真机待验。
- 安装：`adb -s <serial> install -r <apk>`（若遇 vivo 安装 -200，参考记忆临时关 `package_verifier_enable` 后恢复）。覆盖安装后若设备无障碍失绑且本次测试依赖无障碍，按需恢复；本次晨报/晚安不依赖无障碍服务。
- 注意：确认设备 Shizuku 状态；DND 两条路径（Shizuku 或 `SystemSettingsBridge` DIRECT）至少一条可用，并在验证时记录实际走的哪条。

- [ ] **Step 4: 真机验证晨报**

- 先确认当前音乐停止（若需要测「未在播放」分支）。
- 通过 `adb -s <serial> shell am start ...` 或 debug RPC / UI 输入触发「早上好」（中文含空格用 UTF-8 文件体走 debug RPC，避免 Git Bash curl 中文乱码；文本「早上好」无空格可直接 `am start` 或 UI 输入）。
- 验证点：
  1. 播报期间/播报后 `adb -s <serial> shell media volume --stream 3 --get` 或 dumpsys audio 读到媒体音量约为最大档的 86%（15 档设备为 13/15）。
  2. 音乐播放器状态为播放中，歌单/上下文为「轻音乐」歌单（`MusicPlayerController` trace / logcat `MusicPlayer` 或 UI 音乐条截图）。
  3. 晨报播报文本完整（天气/新闻/行情/提醒），`trace` 含 `volume=86` 与 `music=genre:轻音乐`。

- [ ] **Step 5: 真机验证晚安顺序与 15 分钟定时**

- 先确保免打扰初始关闭（或记录初始状态）：`settings get global zen_mode`。
- 触发「晚安」。
- 验证点：
  1. 触发后前 1~2 秒音量**尚未**变到 50%（证明严格等问候播报，没有提前调音量/放歌）；logcat / trace 顺序为 greeting announce → `good-night: volume` → `music` → `timer` → `dnd`。
  2. 问候播完后媒体音量落到 50% 对应档位（15 档设备为 8/15），正在播放「助眠」歌单歌曲（而非热歌榜）。
  3. `settings get global zen_mode` 变为非 0（免打扰已开启），且**没有**自动弹出勿扰设置页（`dumpsys activity activities` 顶部仍是 MiniPilot）。
  4. 15 分钟定时：真机等满 15 分钟成本高且易撞其他会话用机，采用「单元测试已用虚拟时钟证明 900_000ms 到点停止」+「真机触发后立即手动点一首别的歌，确认 `sleepTimer` 被取消逻辑生效（日志/代码路径）」；若想真机验证定时器到点停歌本身，可临时用 debug 测试钩子或等待——优先用日志确认定时器已按 900000ms 挂上，并在报告中如实写明哪一项是真机等满、哪一项是单测覆盖。

- [ ] **Step 6: 验证后清理设备状态（关闭免打扰、停止测试播放，按用户设备原状恢复）并推送**

- 清理：把测试开起来的免打扰关掉（恢复用户原状态）、音量调回合理值（或恢复原音量），停掉或保留轻音乐按现场情况处理，避免深夜/白天打扰用户。
- 写验证报告 `reports/2026-12-26-morning-goodnight-verification.md`（命令 + 关键输出 + 结论；未等满 15 分钟的项目明确写覆盖方式）。
- `git push minipilot main`（**绝不推 `origin`**）。

---

## Self-Review 记录

- **Spec 覆盖**：晨报 86% + 轻音乐（Task 1）；晚安路由 + SEED_VERSION 迁移（Task 2，比设计稿多覆盖了 `routes.json` 持久化迁移这一真机必经路径）；15 分钟定时与手动点歌取消（Task 3）；顺序/单次/兜底/候选回退（Task 4）；Android 接线、播完回调、静默 DND 不弹页（Task 5）；隐藏构建、装机、真机验证、只推 `minipilot`（Task 6）。
- **类型一致性**：`MusicAttempt(kind, query, foundPlaylist, startedTrack)`、`GoodNightHooks`、`GoodNightRoutine(scope, hooks, fallbackDelayMs)` 的 `onGreetingReady(): Long` / `onGreetingFinished(token: Long)` 在 Task 4 与 Task 5 中保持一致；`SleepTimer.start/cancel/isActive` 与 `MusicPlayerController.scheduleSleepTimer/cancelSleepTimer` 一致。
- **Review Focus 五项**：全部落到了具体 Task 的测试步骤里。
