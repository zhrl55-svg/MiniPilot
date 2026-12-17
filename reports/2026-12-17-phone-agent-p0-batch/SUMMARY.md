# 手机 Agent P0 执行层强化 — 验收报告（2026-12-17）

## 结论

4 个并行任务全部完成、已复核并合入主检出。合并后定向测试全部通过：

- pocket-agent `pocketagent.engines.a11y.*`：**201 tests / 0 failures / 0 errors**
- minis-src 相关 5 个测试类：**58 tests / 0 failures / 0 errors**

未做真机装机验证（见文末「未验证」）。

## 提交

| 仓库 | 提交 | 内容 |
|---|---|---|
| pocket-agent `master` | `80800da` | 选品区分候选可达性并按方向滚动（Task 1） |
| pocket-agent `master` | `1ef9261` | 购物车非空但合计不可读时失败关闭（Task 2） |
| minis-src `main` | `9921431` | 宿主前台包名跳过系统窗口并按屏幕尺寸计算滚动几何（Task 3） |
| minis-src `main` | `d6cc6d3` | 跨入口共享进程级设备屏幕锁（Task 4） |
| minis-src `main` | `624c80f` | 真机验证发现并修正滚动手势方向（DOWN=手指上滑）；已重编译装机复验 |

推送：`pocket-agent origin/master` 从 b02badf 到 1ef9261；`minis-src minipilot/main` 从 f07164a 到 624c80f。

真机验证（HUAWEI ELS-AN00 / Android 12 / dev build 59）：已构建并安装 APK 两次（首次 `8e3a2ce6…`，修正后 `34723106…`），
验证了前台包名、滚动方向、共享屏幕锁与真实流程运行；详见 [DEVICE.md](DEVICE.md)。

## 各任务复核要点

### Task 1 — 选品可达性与滚动方向（pocket-agent）
- 新增 `CandidateReachability { ON_SCREEN, BELOW, ABOVE, HORIZONTAL_OFFSCREEN }`；`PageModelReader` 按视口几何计算（含负坐标边界解析）。
- `ProductSelector` 跳过横向屏外候选且不计入「价格不可读」；全部横向屏外时返回 `E_FLOW_SELECTION_NO_MATCH`。
- `A11yFlowRunner` 对 `ABOVE` 候选向上滚动，其余向下。
- 测试：`PageModelReaderTest` 12、`ProductSelectorTest` 15、`A11yOrderFlowRunnerTest` 51，全包 201/0/0。
- 已知限制：`OrderPageParser.amountNodes` 仍只解析非负边界，若候选标题与价格都滚到视口上方，价格读不到会被跳过；ABOVE 滚动目前主要覆盖「标题越界、价格仍可解析」的场景。后续可单独放开 `OrderPageParser.parseBounds`。

### Task 2 — 购物车基线读取与空车回退幂等（pocket-agent）
- 基线阶段 `total == null` 且存在「去结算」→ 返回 `E_FLOW_CART_UNREADABLE`，零点击。
- 空车只有「起送」提示、无「去结算」→ 仍按基线 0 走回退路径，保持可用。
- 真机快照 `reports/keep/2026-12-10-m-20261210-003/snap-store-a3.json` / `snap-store-a500.json` 的空车底栏为「¥18 起送」，不含「去结算」，复核确认该判据不会误伤空车。
- 测试：`CartAdderTest` 12、`OrderPageParserTest` 14、`A11yOrderFlowRunnerTest` 49，均通过。

### Task 3 — 宿主前台包名与滚动几何（minis-src）
- `MinisA11yDriverPolicy.isSystemPackage` 覆盖空白 / `android` / `com.android.systemui` / launcher。
- `foregroundPackage` 优先真实应用包；只有系统窗口时退回第一个非空包（保持 `out_of_scope` 行为）。
- `foregroundRoots` 按 active root → rootInActiveWindow → 其余窗口的顺序取包名，并剔除宿主自身包名后再回退。
- `scrollGesture(width, height, direction)` 按屏高 22.7% 计算位移，`scroll()` 改用 `displayMetrics`。
- 测试：`MinisA11yDriverTest` 13、`A11yFlowTreeMapperTest` 6，均通过。

### Task 4 — 跨入口共享设备屏幕锁（minis-src）
- 新增 `DeviceExecutionLock`（`AtomicBoolean` CAS，非重入、fail-fast）与 `NoOpScreenLock`。
- `A11yFlowOffloadHandler.handle` 入口 `tryAcquire`，失败返回 `E_DEVICE_BUSY`（exit 75）且零动作；`finally` 释放。
- `PocketAgentRuntime.runGoverned` 改用同一把锁，内层 handler 传 `NoOpScreenLock` 防自锁。
- 测试：`A11yFlowOffloadHandlerTest` 28、`PocketAgentRuntimeGovernanceTest` 4、`PocketCapabilityConfirmationTest` 7，均通过。
- 注意点：`DeviceExecutionLock.release()` 不校验持有者，当前所有调用点均严格 `try/finally` 配对；`handle` 去掉 `@Synchronized` 后依赖共享锁保证互斥。

## 复跑命令

pocket-agent（合并后）：

```
cd /d/pocket-agent
export JAVA_HOME=/d/Android/jdk-17 ANDROID_HOME=/d/Android/Sdk ANDROID_SDK_ROOT=/d/Android/Sdk
./gradlew :cleanTest :test --tests "pocketagent.engines.a11y.*" --console=plain
```

minis-src（合并后，主检出）：

```
cd /d/minis-src/src/android
export GRADLE_USER_HOME='D:\Moved\.gradle' JAVA_HOME='D:\Android\jdk-17' ANDROID_HOME='D:\Android\Sdk' ANDROID_SDK_ROOT='D:\Android\Sdk'
./gradlew :app:testGithubPerfUnitTest --rerun \
  --tests "com.openminis.app.a11yflow.MinisA11yDriverTest" \
  --tests "com.openminis.app.a11yflow.A11yFlowTreeMapperTest" \
  --tests "com.openminis.app.a11yflow.A11yFlowOffloadHandlerTest" \
  --tests "com.openminis.app.pocketagent.PocketAgentRuntimeGovernanceTest" \
  --tests "com.openminis.app.pocketagent.PocketCapabilityConfirmationTest" --console=plain
```

## 证据

- 合并后 pocket-agent XML：`pocket-agent/`（19 个 a11y 测试类）
- 合并后 minis-src XML：`minis-src/`（5 个测试类）
- 实施计划：`docs/superpowers/plans/2026-12-17-phone-agent-p0-batch.md`

## 未验证 / 后续

- **已推送并完成真机验证**：两个仓库均已 push；APK 已构建安装到 `192.168.2.15:5555`（HUAWEI ELS-AN00），过程与证据见 [DEVICE.md](DEVICE.md)。
- 真机验证额外发现并修复：`DOWN` 滚动手势方向写反（手指应上滑），提交 `624c80f` 后重编译装机复验通过。
- 未在真机直接复现：Task 2「非空购物车 + 合计不可读」脏状态；Task 1 横向屏外候选筛选（结果页有 4 个 offscreen 候选但序列化只暴露 `on_screen`）。
- 已知偶发（非本批次引入）：搜索后 RPK 页面可能停在 16 节点加载壳，`select_product` 在 30 秒后报 `E_FLOW_SELECTION_NO_MATCH`。
- 后续候选：放开 `OrderPageParser.parseBounds` 对负坐标价格节点的支持；为 `DeviceExecutionLock` 增加持有者校验/重入保护；把「预估券后」金额语义纳入 `OrderPageParser`；应对 RPK 加载壳的通用等待/恢复。
