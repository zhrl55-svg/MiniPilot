# 晨报音量与轻音乐 + 晚安快路径 设计稿

日期：2026-12-26
状态：待用户确认

## 1. 意图与目标

在现有本地快路径（不经过云端模型）上：

1. **晨报快路径完善**：播报前把媒体音量调到 86%，未在播放音乐时指定播放「轻音乐」，其余逻辑（缓存/现场抓取、天气/新闻/行情/提醒稿、800 字上限、Duck 压低音乐）全部不变。
2. **新增晚安快路径**：用户说「晚安」等整句触发词时，先用语音播报晚安问候；问候播完后把媒体音量调到 50%，播放睡眠音乐，15 分钟后自动停止播放，并进入免打扰（DND）模式。免打扰在 15 分钟后保持开启，不自动关闭。

非目标：不改晨报抓取/文案/预抓逻辑；不加定时晚安任务；不做屏幕渐暗或亮度调整；不做闹钟设定。

## 2. 现状事实（已核实 file:line）

- 晨报路由：`DefaultAssistantRoutes.kt:455` `life.morning-brief` → `morning_brief/play`，仅整句正则命中，`keywords = emptyList()`，`ConfirmMode.NEVER`。
- 晨报执行：`LocalCapabilityExecutor.kt:881` `morningBrief()` 返回纯文本 `text`；`LocalSpokenSummary.kt:76` 把 `morning_brief` 的 `answer` 作为 `spokenSummary`，由 `ChatViewModel.kt:11988` 调 `localActionVoice.announceSummary(...)` 走 `ReadAloudPlayer` 播报。当前音乐在 `LocalCapabilityExecutor.kt:907` 用 `playRequest("none", "", "", "")` 放热歌榜。
- 音量：`VolumeController.set(percent)` 走进程内 `AudioManager.setStreamVolume(STREAM_MUSIC)`；15 档设备上 86% 落到第 13 档（86.67%），50% 落到第 8 档（53%）。
- 音乐：`MusicPlayerController.playRequest("genre", "轻音乐", ...)` / `("scene", "助眠", ...)` 走网易云 `type=1000` 歌单；歌单找不到时内部回退热歌榜（`MusicPlayerController.kt:236`），返回的 `MusicPlayback.kind` 仍为请求 kind，但 `contextLabel` 不是「歌单《…》」。`stop()`（`MusicPlayerController.kt:458`）释放播放器并清空队列。手动点歌入口：`playRequest`、`playTracks`、`playAt`、`playRecent/Daily/Liked/Chart`（UI 按钮切歌走 `next()/previous()/playAt()`）。
- TTS 播报：`LocalActionVoiceConfirmer.announce()`（`LocalActionVoiceConfirmer.kt:240`）内部等待 `reader.isSpeaking.first { !it }`（上限 60s），**目前没有播完回调**。播报前有 `ANNOUNCE_DELAY_MS = 1200ms` 延迟。
- DND：`LocalCapabilityExecutor.settings`（`target="dnd", value="on"`）走 Shizuku `cmd notification set_dnd on` + `zen_mode` 读回校验；Shizuku 未就绪时返回失败并打开系统勿扰设置页（在后台协程里不应弹设置页，见 §4 处理）。

## 3. 方案选择与取舍

- **晚安后续动作放在哪里触发**：
  - 方案 A（选用）：`LocalActionVoiceConfirmer.announceSummary` 增加可选 `onFinished: () -> Unit`（在 `announceJob` 正常播完或被取消/超时结束、`finally` 之后回调一次，只由最新一代 announcement 触发）。晚安执行器返回 `spokenSummary` 问候语，并在 `LocalCapabilityExecutor` 侧登记一个「待执行晚安」回调，由 `ChatViewModel` 在调 `announceSummary` 时挂上 `onFinished`。**保证严格在问候播完之后**才调音量、放歌、开免打扰。
  - 方案 B（不选）：执行器内固定 `delay(10s)` 猜测播报时长。慢语速/重试会抢话，且用户手动停掉播报后还要干等。
  - 文本输入「晚安」同样走 `spokenSummary` 播报并触发后续（与文字「早上好」行为一致）；若播报被取消或超时，仍在回调里继续后续动作（用户已明确表达晚安意图）。

## 4. 详细设计

### 4.1 晨报调整
- `MorningBriefComposer` 增加常量与纯逻辑（便于单测）：
  - `VOLUME_PERCENT = 86`
  - `MUSIC_KIND = "genre"`、`MUSIC_QUERY = "轻音乐"`
  - 抽出 `planMusic(isPlaying: Boolean): MusicPlan?`（`isPlaying == true` 返回 null，否则返回 `("genre", "轻音乐")`），替代原 `shouldStartMusic` 的唯一用途（`shouldStartMusic` 保留兼容或一并收敛）。
- `morningBrief()` 在拼完 `text` 后、返回给朗读器之前：
  1. 调 `VolumeController.get(context).set(86)`，失败只记 warning，不影响晨报正文返回。
  2. 音乐未在播放时，`withContext(Dispatchers.Main) { music.playRequest("genre", "轻音乐", "", "") }`。

### 4.2 晚安路由与能力注册
- `LocalCapabilityRegistry`：
  - 新增 `LocalCapability("good_night", "Good night", mapOf("play" to action("play", false, CapabilityRisk.LOW)))`，并加入 `inProcessCapabilities`。
  - 复用 `morning_brief` 也可，但独立 `good_night` 语义清晰、不污染晨报路径，`LocalSpokenSummary` 里 `"good_night" -> answer`（默认 220 字上限足够）。
- `DefaultAssistantRoutes`：新增 `life.good-night`（priority 230，`confirm = ConfirmMode.NEVER`，`keywords = emptyList()`）：
  - patterns（锚定整句，允许常见语气词与尾标点）：
    - `^(?:晚安|晚安啦|晚安咯|晚安好梦|祝我晚安|night|good night|goodnight)[!.,~～\s啦咯吧呀啊呢]*$`（大小写不敏感由匹配器处理，若匹配器不忽略大小写则英文并列小写/首字母大写）
    - 中英文混排与全角标点兼容。
  - exclude：`讨论`、`文案`、`功能`、`实现`、`方案`、`定时`、`每天`、`故事`（「晚安故事」是长内容请求，不进晚安快路径）、`模式`（避免抢「晚安模式」设置讨论，保持精确）。
  - 单测覆盖：「晚安」「晚安！」「晚安啦」「good night」命中；「给我讲个晚安故事」「晚安文案怎么写」「晚安模式是什么」不命中。

### 4.3 晚安执行顺序
`LocalCapabilityExecutor` 新增 `"good_night" -> goodNight()`：

1. **立即返回问候正文**：`晚安，辛苦了一天，祝你今晚好梦，睡个好觉。`（`output = 正文`，`LocalResultFormatter` 对非 JSON 原样输出为 `answer`，`LocalSpokenSummary` 返回同一文本）。**执行器内不执行音量/DND/睡眠动作**，保证不会抢在问候前出声。
2. **登记后续任务**：`GoodNightRoutine`（新单例对象，纯逻辑可单测，依赖注入）挂起一个待执行闭包，由 `ChatViewModel` 在 `local.capability == "good_night"` 且 `spokenSummary` 非空时，通过 `localActionVoice.announceSummary(text, onFinished = { GoodNightRoutine.runPending() })` 触发。
   - 兜底：若 `spokenSummary` 因任何原因未走 announce（例如非语音分支跳过），`GoodNightRoutine` 内部记录注册时间，15 秒内未被消费也可由下一次触发或一个延迟兜底协程执行一次（保证不丢、不重复执行）。
   - 连续说两次「晚安」：只保留最新一次待执行任务，旧任务取消。
3. **`GoodNightRoutine` 后续步骤**（在应用级 `SupervisorJob` 协程上顺序执行，独立于当前 ViewModel 生命周期，切后台也不中断）：
   - **音量 50%**：`VolumeController.get(context).set(50)`。
   - **播放睡眠音乐 + 15 分钟定时**：依次尝试候选列表 `[(kind="scene", query="助眠"), (kind="scene", query="睡眠"), (kind="genre", query="轻音乐")]`：
     - 先尝试 `music.playRequest(kind, query, "", "")`，并检查 `result != null && result.contextLabel.startsWith("歌单")`（避免 `playPlaylist` 回退热歌榜时误判成功）。
     - 三个都未命中歌单（网络异常/无歌单）时，接受最后一次非 null 结果或回退 `playRequest("genre", "轻音乐", ...)`，仍尽力放音乐；若 `playRequest` 返回 null（完全无网络），记录日志并进入 15 分钟停止兜底（若原本有歌在放则到点停）。
     - 睡眠音乐一旦开始播放，调用 `music.scheduleSleepTimer(15 * 60 * 1000L)`。
   - **开启免打扰**：直接调 `settings("set", JSONObject().put("target", "dnd").put("value", "on"))` 的静默变体 `applyDndSilently()`：
     - 优先复用现有 Shizuku `cmd notification set_dnd on` + `zen_mode` 读回校验；
     - 若 Shizuku 未就绪，尝试 `SystemSettingsBridge` / `NotificationManager`（若持有 `ACCESS_NOTIFICATION_POLICY`）或安全设置写 `zen_mode`，失败只记日志与 trace，**不弹系统设置页、不打断入睡**。
   - 每一步结果写 `AssistantFastPath.trace` 与 `AppLogger.info`（音量、命中歌单、定时器启动、DND 状态），方便真机取证。

### 4.4 `MusicPlayerController` 睡眠定时器
- 新增字段 `private var sleepTimerJob: Job? = null`（在 `scope` 上）。
- `fun scheduleSleepTimer(durationMs: Long)`：取消旧定时器，启动新协程 `delay(durationMs)` 后调用 `stop()`（与 `media/stop` 一致：释放播放器、清空队列、复位 UI）。到点前再次调用会重置计时。
- `fun cancelSleepTimer()`：取消并清空 `sleepTimerJob`。
- **用户显式点歌/切歌时自动取消定时器**：在 `playRequest`（非晚安内部调用加内部参数或统一在公开入口取消，晚安在 `playRequest` 之后再挂定时器，顺序天然安全）、`playTracks`、`playRecent`、`playDaily`、`playLiked`、`playChart`、`next`、`previous`、`playAt` 开头调用 `cancelSleepTimer()`。这样 15 分钟内用户手动放别的歌不会被误停。自动连播（`advance(automatic = true)`）不取消定时器，播完 15 分钟照样停。

## 5. 测试与验证

- 单元测试（`testGithubPerfUnitTest` 定向运行）：
  - `MorningBriefRouteTest` 不回归；新增 `GoodNightRouteTest`（整句命中、不确认、误触排除）。
  - `MorningBriefComposerTest` 补：音量常量 86、`planMusic(false)` = `genre/轻音乐`、`planMusic(true)` = null。
  - `LocalSpokenSummaryTest`：`good_night` 返回问候正文。
  - 新增 `GoodNightRoutineTest`（虚拟时钟/假依赖）：验证严格顺序（问候播完回调 → 音量 50 → 助眠歌单回退链 → 15 分钟定时 → DND on），单次消费不重复，新一次覆盖旧任务，TTS 取消/超时兜底仍只执行一次。
  - `MusicPlayerController` 定时器取消语义若需纯 JVM 测试，可将计时/取消判定抽为纯 Kotlin 小类（`SleepTimerPolicy`）用 `runTest` 测到点触发、重设、取消。
- 真机验证（设备 `192.168.2.15:5555` 或 USB，先 `adb devices` 确认，注意避开他人占用）：
  - 晨报：触发「早上好」，确认音量≈86%、播轻音乐歌单、晨报正常播报。
  - 晚安：触发「晚安」，确认先念问候，念完后音量≈50%、放助眠歌单、进入免打扰；日志确认 15 分钟定时已挂。15 分钟到点停止用缩短时长（debug 入口或直接调用内部 API）验证后恢复 15 分钟，或保留测试证据说明。
- 提交后推 `minipilot main`（永不推 `origin`）。
