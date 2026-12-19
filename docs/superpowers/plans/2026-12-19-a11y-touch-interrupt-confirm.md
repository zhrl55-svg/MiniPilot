# 触摸打断确认弹窗 Implementation Plan

> 供执行者按步骤实现；设计见 `docs/superpowers/specs/2026-12-19-a11y-touch-interrupt-confirm-design.md`。

**Goal:** 触摸打断时暂停流程并显示“是否停止当前任务？”叠加弹窗，停止/继续/30s 超时停止。

**Architecture:** 复用 `BackgroundApprovalOverlay` 的 overlay 卡片宿主增加高优先级 interrupt 槽；新增阻塞询问 `A11yInterruptPrompt`；新增可单测的 `A11ySessionGuard` 处理触摸基线与决策；`A11yFlowOffloadHandler.defaultSessionGuard` 接入。

**Tech Stack:** Kotlin, Android WindowManager overlay (existing `ApprovalOverlayController`), JUnit4 + Robolectric-free pure tests.

---

### Task 1: BackgroundApprovalOverlay interrupt 卡片槽

**Files:**
- Modify: `src/android/app/src/main/java/com/openminis/app/service/BackgroundApprovalOverlay.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/service/BackgroundApprovalOverlayTest.kt`

**Interfaces:**
- `fun onInterruptPrompt(id: String, title: String, body: String, onStop: () -> Unit, onContinue: () -> Unit)`
- `fun onInterruptPromptCleared(id: String)`

- [ ] Add `private var interrupt: Card? = null`; `publish()` chooses `interrupt` first regardless of `appForeground`; `resetForTest` clears it.
- [ ] Card id = `"interrupt:$id"`; actions: `Action("停止任务", onStop, destructive = true)` and `Action("继续任务", onContinue, primary = true)`.
- [ ] Test: interrupt card shows while `appForeground=true`; clear hides it; priority over local card and local card resumes after clear.
- [ ] Run `BackgroundApprovalOverlayTest` (targeted) and commit.

### Task 2: A11yInterruptPrompt 阻塞询问

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/a11yflow/A11yInterruptPrompt.kt`
- Test: pure gate covered in Task 3 (overlay itself device-tested).

**Interfaces:**
- `object A11yInterruptPrompt { const val TIMEOUT_MS = 30_000L; fun ask(timeoutMs: Long = TIMEOUT_MS): Boolean; fun hideIfShowing() }`
- `ask` returns `true` = stop, `false` = continue.

- [ ] If `BackgroundApprovalOverlay.sink == null` return `true`.
- [ ] Use main `Handler(Looper.getMainLooper())` to call `onInterruptPrompt(id, "检测到触摸", "是否停止当前任务？", onStop, onContinue)`.
- [ ] `CountDownLatch(1)` wait up to `timeoutMs`; timeout/interrupt/unexpected exception => `true` (stop).
- [ ] Post `onInterruptPromptCleared(id)` on main and track active id for `hideIfShowing()`.
- [ ] No blocking if called on main thread? Flow invokes from IO/worker; keep safe by posting show and waiting on worker.

### Task 3: A11ySessionGuard + handler 接入

**Files:**
- Create: `src/android/app/src/main/java/com/openminis/app/a11yflow/A11ySessionGuard.kt`
- Modify: `src/android/app/src/main/java/com/openminis/app/a11yflow/A11yFlowOffloadHandler.kt`
- Test: `src/android/app/src/test/java/com/openminis/app/a11yflow/A11yFlowOffloadHandlerTest.kt` (or new `A11ySessionGuardTest.kt`)

**Interfaces:**
- `internal class A11ySessionGuard(private val touchEpoch: () -> Long, private val cancelRequested: () -> Boolean, private val clock: () -> Long, private val deadlineMs: Long, private val askUser: (Long) -> Boolean, private val promptTimeoutMs: Long = A11yInterruptPrompt.TIMEOUT_MS) { fun evaluate(): A11yFailureReason? }`

- [ ] `evaluate()`:
  - `epoch = touchEpoch()`
  - if `epoch != baseline`: if `cancelRequested()` -> `USER_INTERRUPTED`; else `if (askUser(promptTimeoutMs)) return USER_INTERRUPTED`; `baseline = touchEpoch()`.
  - if `cancelRequested()` -> `USER_INTERRUPTED`.
  - if `clock() >= deadlineMs` -> `SESSION_TIMEOUT`.
  - else null.
- [ ] `defaultSessionGuard()` uses `A11ySessionGuard(touchEpoch = { instance?.touchEpoch() ?: 0L }, ... askUser = { timeout -> A11yInterruptPrompt.ask(timeout) })`.
- [ ] `handle()` finally calls `A11yInterruptPrompt.hideIfShowing()` (and keep AgentPointerOverlay.hide()).
- [ ] Keep `evaluateSessionGuard` pure helper intact for existing tests; new tests cover stop/continue/absorb-second-touch/timeout/cancel-no-prompt/ttl-after-continue.
- [ ] Run targeted tests `--tests "com.openminis.app.a11yflow.*"` and commit.

### Task 4: 真机验证

- [ ] Build perf APK (hidden build script), install ELS-AN00, enable accessibility service.
- [ ] Launch flow, user touches screen; confirm overlay appears, test 停止任务 -> `E_FLOW_USER_INTERRUPTED`; test 继续任务 -> flow continues; test no action 30s -> stop.
- [ ] Record evidence in `reports/2026-12-19-joyride-analysis/DEVICE.md` and `progress.md`.
