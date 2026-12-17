# 手机 Agent P0 执行层强化实施计划（2026-12-17）

> **For agentic workers:** 每个任务由独立 agent 在独立 worktree / 独立文件集合中实现；复核人统一验收、集成与提交。步骤用 `- [ ]` 跟踪。

**Goal:** 修复真机实测暴露的四个执行层可靠性缺口：横向屏外候选不可达、购物车基线误判、系统窗口抢占前台、跨入口屏幕并发竞争。

**Architecture:** `pocket-agent`（纯 JVM，可单测）负责选品/加购决策；`minis-src` 宿主适配层负责无障碍树、包名判定、驱动手势与进程级互斥。

**Tech Stack:** Kotlin 2.1、JUnit4、Gradle（pocket-agent 根工程 `:test`；minis-src `:app:testGithubPerfUnitTest`）。

**Spec:** 本文件。需求来源：`reports/2026-12-09-add-to-cart-verify/` 真机运行摘要、`D:/pocket-agent/docs/42-write-authorization-and-reversibility.md` §九「已知缺陷」、以及 2026-12-09 真机问题记录。

## Global Constraints

- 不改 `contracts/*.json`：改契约会让复核/签名失效。
- 不改授权、审计、失败关闭语义；读不到/不确定时宁失败不猜。
- 证据与日志不得包含页面正文；诊断字段只进 `details`。
- agent 不执行 `git push`；主检出由复核人统一提交，worktree 内可提交。
- Windows 工作树是 CRLF，测试断言不要写死换行。
- 同一问题连续两次失败就停下，在汇报里写清卡点。

## Review Focus

- 横向屏外候选（x >= 屏宽或 x2 <= 0）不得被选中；全部候选都横向屏外时失败关闭 `E_FLOW_SELECTION_NO_MATCH`，不能退而选一个点不到的目标。
- 部分可见候选：中心点仍在视口内应视为 `ON_SCREEN`，不触发多余滚动。
- 非空购物车但底栏合计读不到：不得按 0 基线点击加号（旧商品会被算成本次增量）。
- 空购物车无合计但有「起送/还差」提示：仍允许基线 0 回退加购。
- 前台同时存在 `android` 系统窗口与真实应用：优先真实应用包；只有系统窗口时才报 `out_of_scope`。
- 锁忙时返回 `E_DEVICE_BUSY` 且零页面动作；handler 抛异常也必须释放锁。

---

### Task 1：选品可达性与滚动方向（pocket-agent，worktree `pocket-select-reach`）

**Files:**
- Modify: `src/engines/a11y/main/kotlin/pocketagent/engines/a11y/PageModel.kt`
- Modify: `src/engines/a11y/main/kotlin/pocketagent/engines/a11y/PageModelReader.kt`
- Modify: `src/engines/a11y/main/kotlin/pocketagent/engines/a11y/ProductSelector.kt`
- Modify: `src/engines/a11y/main/kotlin/pocketagent/engines/a11y/A11yFlowRunner.kt`
- Test: `src/engines/a11y/test/kotlin/pocketagent/engines/a11y/PageModelReaderTest.kt`
- Test: `src/engines/a11y/test/kotlin/pocketagent/engines/a11y/ProductSelectorTest.kt`
- Test: `src/engines/a11y/test/kotlin/pocketagent/engines/a11y/A11yOrderFlowRunnerTest.kt`

**Interfaces:**
- 新增 `enum class CandidateReachability { ON_SCREEN, BELOW, ABOVE, HORIZONTAL_OFFSCREEN }`（放 `PageModel.kt`）。
- `CandidateFact` 与 `ProductCandidate`：把 `val onScreen: Boolean` 改为 `val reachability: CandidateReachability = CandidateReachability.ON_SCREEN`，类体内保留计算属性 `val onScreen: Boolean get() = reachability == CandidateReachability.ON_SCREEN`（减少调用点改动，但构造参数名变为 `reachability`）。
- `PageModelReader` 计算可达性（视口宽高沿用现有推导）：
  - `bounds == null` → `ON_SCREEN`（无价候选本来就会被 selector 跳过）。
  - `l >= width || r <= 0` → `HORIZONTAL_OFFSCREEN`。
  - 中心点 `cx = (l+r)/2` 不在 `0..width` → `HORIZONTAL_OFFSCREEN`。
  - `t >= height` 或中心点 `cy >= height` → `BELOW`。
  - `b <= 0` 或中心点 `cy <= 0` → `ABOVE`。
  - 其余（含部分可见且中心在视口内）→ `ON_SCREEN`。
- `ProductSelector.select`：在资格过滤最前面跳过 `HORIZONTAL_OFFSCREEN`（不算 `priceUnreadableSeen`）；全部跳过时自然返回 `REJECT_NO_MATCH`。
- `A11yFlowRunner.selectProduct`：选中候选 `!onScreen` 时按 `reachability` 选方向：`ABOVE → A11yDirection.UP`，其余 `A11yDirection.DOWN`；`candidatesFor` 透传 `reachability`。

**Steps:**
- [ ] 先写失败测试：
  - `PageModelReaderTest`：`1300,1346,1600,1399` 的候选（视口 1200×2640）为 `HORIZONTAL_OFFSCREEN` 且 `onScreen == false`；`y` 超出底部为 `BELOW`；顶部之外为 `ABOVE`；部分被底边裁切但中心在视口内为 `ON_SCREEN`。
  - `ProductSelectorTest`：横向屏外候选匹配分更高也不得击败屏内候选；只有横向屏外候选时返回 `Rejected(REJECT_NO_MATCH)`。
  - `A11yOrderFlowRunnerTest`：把现有 `select product scrolls off screen candidate into view before tap` 改为「纵向在下方屏外 → 滚动 down」；新增「纵向在上方屏外 → 滚动 up」；新增「候选横向屏外、随后回到屏内 → 不产生滚动」。
- [ ] 运行上述测试确认新用例失败（编译失败或断言失败均可）。
- [ ] 实现接口与逻辑，跑通：
  `./gradlew :test --tests "pocketagent.engines.a11y.PageModelReaderTest" --tests "pocketagent.engines.a11y.ProductSelectorTest" --tests "pocketagent.engines.a11y.A11yOrderFlowRunnerTest" --console=plain`
- [ ] 再跑整个 `pocketagent.engines.a11y` 包相关测试（至少 `A11yFlowRunnerTest`、`CartAdderTest`、`PrimitiveRunnerTest`、`PrimitiveRunnerObserveTest`）确认无回归。
- [ ] 在 worktree 提交（commit message 用中文说明）。

**Constraints:** 只动上面列出的文件；不要改 `OrderPageParser.kt`、`CartAdder.kt`（另一 agent 负责）。

---

### Task 2：购物车基线读取与空车回退幂等（pocket-agent，worktree `pocket-cart-baseline`）

**Files:**
- Modify: `src/engines/a11y/main/kotlin/pocketagent/engines/a11y/CartAdder.kt`
- Test: `src/engines/a11y/test/kotlin/pocketagent/engines/a11y/CartAdderTest.kt`
- 必要时才改：`OrderPageParser.kt` / `OrderPageParserTest.kt`（避免与 Task 1 冲突；Task 1 不改这两个文件）。

**背景（docs/42 §九 已知缺陷）：** 购物车非空但底栏合计读不到时，旧代码把基线按 0 计，点完加号后把旧商品金额算成本次增量，报 `E_FLOW_CART_DELTA_MISMATCH`。

**Interfaces / 行为：**
- 基线阶段 `before == null` 且 `total == null` 时：
  - 若存在数量控件 `control != null` → 维持现状返回 `E_FLOW_CART_UNREADABLE`。
  - 若快照里存在「去结算」（说明购物车非空但合计不可读）→ 返回 `E_FLOW_CART_UNREADABLE`，**不得点击**。
  - 否则按空购物车基线 0 继续走回退路径（空车店铺页常见形态：只有「起送/还差 X 起送」没有合计）。
- 回退路径（无数量控件时按目标次数点「+」）：保持 `fallbackTaps < target && tapsDone < tapBudget` 封顶；每次点击前都用最新快照重新判断是否已出现数量控件，已出现就转入控件路径。补充滞后快照回归测试，证明不会超出目标数量。
- 不放松现有断言：控件数量到达目标后，`delta > expectedDelta` 仍失败关闭；优惠导致 `delta <= expectedDelta` 仍通过。

**Steps:**
- [ ] 先写失败测试：
  - `non empty cart with unreadable total refuses to tap`：快照有商品标题/价格、「去结算」、无合计金额；断言 `act` 调用 0 次，结果 `Failed("E_FLOW_CART_UNREADABLE")`。
  - `empty cart fallback with lagging snapshots never exceeds target`：目标 3，前两张快照滞后（不显示数量控件），之后显示真实数量；断言最终数量恰好 3、点击数不超过 3。
  - 空车但只有「起送 ¥9.9」、无合计时仍能通过回退路径成功（防过度收紧）。
- [ ] 运行 `./gradlew :test --tests "pocketagent.engines.a11y.CartAdderTest" --console=plain` 确认失败。
- [ ] 实现并跑通 `CartAdderTest`，再跑 `A11yOrderFlowRunnerTest`、`OrderPageParserTest` 确认无回归。
- [ ] 在 worktree 提交。

**Constraints:** 只动 `CartAdder.kt`、`CartAdderTest.kt`（以及确有必要时的 `OrderPageParser.kt`/`OrderPageParserTest.kt`）；不要动 `PageModel*.kt`、`ProductSelector.kt`、`A11yFlowRunner.kt`。

---

### Task 3：宿主前台包名与滚动几何（minis-src，主检出）

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/a11yflow/MinisA11yDriver.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/a11yflow/MinisA11yDriverTest.kt`

**Interfaces / 行为：**
- `MinisA11yDriverPolicy` 新增纯函数：
  - `fun isSystemPackage(packageName: String?): Boolean`：空白、`android`、`com.android.systemui`、包含 `launcher`（忽略大小写）返回 true。
  - `fun foregroundPackage(candidates: List<String?>): String?`：优先返回第一个非空且非系统包；没有真实应用包时退回第一个非空包（保持只有系统窗口时仍报 `out_of_scope` 的行为）。
- `foregroundRoots`：把各窗口包名（优先 active root / rootInActiveWindow 的包名顺序，再并入其余窗口）交给 `foregroundPackage` 决定前台包，再用它筛根；`unusable()` 改用 `isSystemPackage(p) || p == context.packageName`。效果：`android` 瞬态窗口与真实应用共存时，不再把前台判成 `android` 而丢掉应用树。
- 滚动几何：`scroll(intent)` 不再硬编码 `(600, 1320)`，改为按 `service.resources.displayMetrics` 计算；新增纯函数
  `data class ScrollGesture(val x: Float, val startY: Float, val endY: Float)` 与
  `fun scrollGesture(width: Int, height: Int, direction: A11yDirection?): ScrollGesture?`
  （`LEFT/RIGHT/null` 返回 null；`x = width/2f`，`startY = height/2f`，纵向位移取 `height * 0.227f` 并保留原有 DOWN 为正、UP 为负的方向语义）。保留现有 `scrollDelta` 或让其委托，别破坏既有测试语义。

**Steps:**
- [ ] 先写失败测试（`MinisA11yDriverTest`）：
  - `foregroundPackage(listOf("android", "com.huawei.fastapp")) == "com.huawei.fastapp"`；`foregroundPackage(listOf("com.android.systemui")) == "com.android.systemui"`；`foregroundPackage(listOf(null, "", "android")) == "android"`。
  - `isSystemPackage` 对 `android` / `com.android.systemui` / `com.huawei.android.launcher` 为 true，对 `com.huawei.fastapp` 为 false。
  - `scrollGesture(1200, 2640, DOWN)` 的 `startY == 1320f` 且 `endY > startY`；`UP` 的 `endY < startY`；`LEFT/RIGHT/null` 为 null。
- [ ] 跑测试确认失败：
  `cd src/android && GRADLE_USER_HOME='D:\\Moved\\.gradle' JAVA_HOME='D:\\Android\\jdk-17' ANDROID_HOME='D:\\Android\\Sdk' ANDROID_SDK_ROOT='D:\\Android\\Sdk' ./gradlew :app:testGithubPerfUnitTest --tests "com.openminis.app.a11yflow.MinisA11yDriverTest" --console=plain`
- [ ] 实现并跑通 `MinisA11yDriverTest`，再跑 `A11yFlowTreeMapperTest`、`A11yFlowOffloadHandlerTest` 确认无回归。
- [ ] 不提交主检出（复核人统一提交）。

**Constraints:** 只动 `MinisA11yDriver.kt` 与其测试；不要动 `A11yFlowOffloadHandler.kt`、`PocketAgentRuntime.kt`（Task 4 负责）。

---

### Task 4：跨入口共享设备屏幕锁（minis-src，worktree `device-screen-lock`）

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/a11yflow/DeviceExecutionLock.kt`
- Modify: `src/android/app/src/main/java/com/openminis/app/a11yflow/A11yFlowOffloadHandler.kt`
- Modify: `src/android/app/src/main/java/com/openminis/app/pocketagent/PocketAgentRuntime.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/a11yflow/A11yFlowOffloadHandlerTest.kt`（或新增独立测试类）
- Test: `src/android/app/src/test/java/com/openminis/app/pocketagent/PocketAgentRuntimeGovernanceTest.kt`（保持现有 E_DEVICE_BUSY 用例通过）

**Interfaces / 行为：**
- 新增进程级单实例锁（非重入、fail-fast）：
  ```kotlin
  object DeviceExecutionLock {
      fun tryAcquire(): Boolean
      fun release()
      fun isHeld(): Boolean   // 仅测试/诊断用
  }
  ```
  实现用 `Semaphore(1)` 或 `AtomicBoolean`，`release()` 必须在 finally 中调用。
- `A11yFlowOffloadHandler` 增加构造参数 `private val deviceLock: ScreenLock? = DeviceExecutionLock`（或等价接口，便于测试注入）；`handle()` 进入时 `tryAcquire()`，失败返回 `failure("E_DEVICE_BUSY", "another screen task is running", exit = 75)` 且不调用 driver；成功则 `try/finally release()`。`handle` 内部不再二次加锁。
- `PocketAgentRuntime.runGoverned` 的设备互斥改为使用同一把 `DeviceExecutionLock`（替换原来的私有 `Mutex`，保持 `E_DEVICE_BUSY` 文案与语义不变）；它内部创建的 `A11yFlowOffloadHandler` 传入 no-op 锁（因为外层已持锁），避免自锁。外部 CLI（`NativeOffloadServer` 单例）与调试 RPC 的 handler 使用默认共享锁。
- 不改变正常单任务路径的任何返回内容。

**Steps:**
- [ ] 先写失败测试：
  - 锁对象：`tryAcquire()` 第一次 true、第二次 false；`release()` 后可再次获取。
  - handler：先 `DeviceExecutionLock.tryAcquire()` 占住锁，再调用 handler 的 `handle(...)`，断言返回失败且包含 `E_DEVICE_BUSY`、driver `acts == 0`；`finally` 释放后再次调用可正常进入（可用现有最小请求）。
  - 保持 `PocketAgentRuntimeGovernanceTest` 的 `a second concurrent call fails fast with E_DEVICE_BUSY` 通过；必要时补一条「外部持有 DeviceExecutionLock 时 PocketAgentRuntime 返回 E_DEVICE_BUSY」。
- [ ] 跑测试确认失败（worktree 里先按 Task 3 的说明补拷 ignored 二进制与 `src/android/local.properties`，构建时加 `-PpocketAgentDir=D:/pocket-agent`）：
  `cd <worktree>/src/android && GRADLE_USER_HOME='D:\\Moved\\.gradle' JAVA_HOME='D:\\Android\\jdk-17' ANDROID_HOME='D:\\Android\\Sdk' ANDROID_SDK_ROOT='D:\\Android\\Sdk' ./gradlew :app:testGithubPerfUnitTest -PpocketAgentDir=D:/pocket-agent --tests "com.openminis.app.a11yflow.A11yFlowOffloadHandlerTest" --tests "com.openminis.app.pocketagent.PocketAgentRuntimeGovernanceTest" --console=plain`
- [ ] 实现并跑通上述测试；再跑 `MinisA11yDriverTest`、`PocketCapabilityConfirmationTest` 确认无回归。
- [ ] 在 worktree 提交。

**Constraints:** 只动上述文件；不要改 `MinisA11yDriver.kt`（Task 3 负责）。

---

## 复核与集成（复核人执行）

- 逐项读 diff，对照 Review Focus 每条检查。
- 复跑每个任务的定向测试并归档 XML 摘要到 `reports/2026-12-17-phone-agent-p0-batch/`。
- 把两个 pocket-agent worktree 分支合并回 `D:/pocket-agent`（或 cherry-pick），把 minis-src worktree 分支合并回 `D:/minis-src`，再跑合并后定向测试。
- 真机可用时（`192.168.2.15:5555`）再决定是否装机验证；装机前先确认华为安装确认弹窗有人点。
- 最后统一提交，不推 `origin/main`，只按约定推 `minipilot` / pocket-agent `origin`（是否推送由用户决定）。
