# 触摸打断确认弹窗设计

日期：2026-12-19
范围：minis-src Android 无障碍流程/原语（JR-05 交互调整）

## 目标

流程或原语执行期间检测到用户触摸时，不立即终止，而是暂停在安全检查点并显示叠加弹窗，询问“是否停止当前任务？”，用户明确选择后再决定停止或继续。30 秒无人选择自动按停止处理。

## 非目标

- 不改变显式取消（`DeviceExecutionLock.requestCancel`）立即终止的语义。
- 不改变 180s 会话 TTL（超时仍返回 `E_FLOW_SESSION_TIMEOUT`）。
- 不改变流程/原语的失败码和契约协议。

## 交互

```
[ 检测到触摸 ]
是否停止当前任务？
[ 停止任务 ]    [ 继续任务 ]
```

- 触摸后流程停在 `sessionGuard` 检查点，不再下发任何动作。
- 「停止任务」：隐藏弹窗，返回 `USER_INTERRUPTED`，流程/原语映射为现有 `E_FLOW_USER_INTERRUPTED`。
- 「继续任务」：吸收当前触摸代数，隐藏弹窗，从当前步骤继续。
- 30 秒无人选择或弹窗无法显示：按停止处理，保持 fail-closed。

## 实现方案

1. 复用现有 `BackgroundApprovalOverlay`/`ApprovalOverlayController` 的窗口宿主，在 `BackgroundApprovalOverlay` 增加高优先级 `interrupt` 卡片槽：无论应用是否在前台都显示，优先于 ask/本地审批/配置卡片；清除后恢复原有卡片。新增 `onInterruptPrompt` 与 `onInterruptPromptCleared`，`resetForTest` 同步清理。
2. 新增 `a11yflow/A11yInterruptPrompt.kt`：在主线程 post 显示卡片，用 `CountDownLatch` 阻塞等待按钮或 30s 超时，返回 `true` 表示停止；`sink` 不可用时直接返回停止。隐藏也在主线程执行。
3. 新增纯逻辑 `A11ySessionGuard`（或等价类）：持有可变触摸基线；触摸代数变化时调用一次 `askUser(timeout)`，停止返回 `USER_INTERRUPTED`，继续则把基线更新为最新触摸代数并继续检查取消/TTL。显式取消优先于弹窗。
4. `A11yFlowOffloadHandler.defaultSessionGuard()` 改为构造上述守卫，传入 `A11yInterruptPrompt.ask`；`handle` 的 finally 同时调用 `A11yInterruptPrompt.cancelIfAny()`（或清理接口）兜底移除弹窗。
5. `A11yFlowOffloadHandlerTest` 增加：触摸后弹窗选择停止、选择继续并吸收触摸、超时默认停止、显式取消不弹窗；`BackgroundApprovalOverlayTest` 增加 interrupt 卡片优先级与清除恢复；`MinisA11yDriverTest` 无需改动。

## 验证

- 单测：minis-src 定向 `A11yFlowOffloadHandlerTest`、`BackgroundApprovalOverlayTest`。
- 真机 ELS-AN00：启动正常/不成交流程，用户触摸后应看到叠加卡片；点「停止任务」返回 `E_FLOW_USER_INTERRUPTED`；点「继续任务」流程继续；不点等待 30s 自动停止。
