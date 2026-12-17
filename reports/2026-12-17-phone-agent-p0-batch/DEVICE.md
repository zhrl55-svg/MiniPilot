# 真机验证记录（2026-12-17）

设备：HUAWEI ELS-AN00（Android 12 / API 31），包 `com.openminis.app.dev`，调试 RPC `127.0.0.1:5321`（adb forward）。

## 推送

- `pocket-agent` → `origin/master`：`b02badf..1ef9261`
- `minis-src` → `minipilot/main`：`f07164a..2d3825b`，随后补推滚动方向修正 `2d3825b..624c80f`

## 构建与安装

- 首次构建 APK：`sha256=8e3a2ce6f0edd6e8731cbe57651c9f1b424731668f34e6d8e2d496d72cd430db`，签名 `d3c5d4c293492430f0ab6c7dfe8b44f09e183b5d28e3645320c4d729b1ce20d0`，versionCode 59 / 1.21-dev，装入时间 `2026-12-17 12:38:06`。
- 发现滚动方向真机问题（见下）后修复提交 `624c80f`，重新构建安装：
  - APK `sha256=347231064d9d5bf33f1b771e6acc6618d420265d49a6a2ad20dda8d22f3ca4c0`，74,831,279 字节
  - 签名仍为 `d3c5d4c293492430f0ab6c7dfe8b44f09e183b5d28e3645320c4d729b1ce20d0`
  - 设备 `lastUpdateTime=2026-12-17 13:05:41`，RPC 元数据 `version=1.21-dev, build=59`
- 重装后进程存活、无障碍服务绑定正常（`enabled_accessibility_services` 仍为 `MinisAccessibilityService`）。

## 逐项验证

### Task 3 前台包名（真实应用 + 系统窗口共存）

`debug.a11yflow.snapshot`（只统计结构）：

| 前台 | 快照 package | 节点数 | 窗口数 |
|---|---|---|---|
| 系统设置 | `com.android.settings` | 34 | 5 |
| 华为桌面 | `com.huawei.android.launcher` | 348 | 5 |
| 快应用 RPK | `com.huawei.fastapp` | 16（加载壳） | 5 |

快照选中真实应用包，同时携带多个 system 窗口，未被系统窗口顶掉。

### Task 3 滚动几何与方向（真机发现并修复一个既有缺陷）

首次构建实测：在结果页顶部执行 `primitive scroll --direction down` 后快照摘要不变（`714583fba340` → `714583fba340`）；改用 `adb shell input swipe 600 1900 600 1000 300`（手指上滑）摘要才变化（→ `75cef5c5298eebdd`）。说明旧实现 `DOWN -> endY > startY` 把方向写反了：手指下滑是把内容往回拉，不是向下翻。

修复 `624c80f` 后（DOWN 手指上滑）：

- 到顶摘要 `714583fba340`
- `primitive scroll --direction down` → `578a71e66536`（**changed=True**，exit 0 / ok True）
- `primitive scroll --direction up` → `714583fba340`（**back_to_top_like=True**）

### Task 4 共享设备屏幕锁

并发两个 `debug.a11yflow.exec`：

1. 第一个：`run --contract cn.meituan.waimai.quickapp --capability add_to_cart --param keyword=测试 --param product_query=不存在的商品xyz --json`
2. 5 秒后第二个：`primitive --contract cn.meituan.waimai.quickapp --op observe --json`

结果：

- 第二个 **0 秒返回** `exitCode 75`、`error.code=E_DEVICE_BUSY`、`message="another screen task is running"`，无任何页面步骤。
- 第一个正常走完 `ensure_home`（34s）→ `input_text` → `tap_text` → `select_product`（`E_FLOW_SELECTION_NO_MATCH`，advisory handoff，exit 0 / ok True）。
- 之后独立调用 `primitive scroll` 正常成功 → 锁已释放。

### Task 1 / 流程端到端（最终 APK）

- `keyword=雪碧`、`product_query=雪碧 500ml`、`quantity=1`、`max_unit_price_cents=1000`：
  - 步骤：`ensure_home`(ok, 10.3s) → `input_text`(ok) → `tap_text`(ok) → `select_product`(failed `E_FLOW_MULTI_SPEC_UNSUPPORTED`, 10.8s)
  - 进入店铺页，`screen=store`、`package=com.huawei.fastapp`；因命中商品需要「选规格」而按预期交还 agent（advisory handoff）。证据：`device/add_sprite_resp.json`。
- `keyword=农夫山泉`、`product_query=农夫山泉 550ml`、`quantity=1`、`max_unit_price_cents=1000`：
  - `ensure_home`(ok) → `input_text`(ok) → `tap_text`(ok) → `select_product`(failed `E_FLOW_SELECTION_NO_MATCH`, 30s, `details.screen=unknown, matched=0, priced=0`)
  - 结束后快照仅 16 节点（RPK 加载壳，已知偶发问题，非本批次引入）。证据：`device/add_resp.json`。
- 只读 `observe`（结果页）：`screen=results`，候选 16 个，其中 `on_screen=true` 12 个 / `false` 4 个，`cart=null`。

### 未在真机直接复现的项

- Task 2（非空购物车 + 合计不可读 → 失败关闭）：需要构造「有去结算但合计读不到」的脏状态，本轮未强行制造；由单测（`CartAdderTest` 12 条）与 `docs/42` 已知缺陷根因覆盖。
- Task 1 横向屏外候选的筛选：真机结果页存在 4 个 offscreen 候选，但序列化字段只暴露 `on_screen`；筛选逻辑由单测覆盖。

## 证据文件

- `device/flow_second_resp.json`：E_DEVICE_BUSY 响应
- `device/flow_slow_resp.json`：并发期间第一个流程的 handoff 响应
- `device/add_sprite_resp.json`：最终 APK 上 select_product → 店铺页多规格 handoff
- `device/add_resp.json`：农夫山泉流程落到 16 节点加载壳的 no-match handoff
- `device/scroll_resp.json`、`device/scroll_up.json`：滚动原语响应
- 滚动摘要对比脚本与输出见会话记录（`verify_scroll.py`，摘要值见上表）
