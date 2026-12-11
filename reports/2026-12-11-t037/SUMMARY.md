# T-037 真机证据（2026-12-11，192.168.2.33）

设备：HUAWEI ALP-AL00，Android 10，serial `192.168.2.33:5555`
APK：`D:\minis-src\.claude\worktrees\t037-douban-want-l2\src\android\app\build\outputs\apk\github\perf\app-github-perf.apk`
包：`com.openminis.app.dev`，versionName 1.21-dev，versionCode 59

## 发现

`movie.douban.com` 在移动 UA 下 302 到 `m.douban.com`，桌面选择器
`#interest_sect_level a.a_show_login` 全部失效。移动版未登录标记是
`a.nav-user[href*=passport/login]`，想看按钮是 `a[name^=pbtn-]`。
契约已改为移动版直连并兼容两套 DOM。

## 未登录 fail-closed

命令：`debug.browser.netStart` 执行 `run_contract.build_script()` 生成的脚本
（`netstart-needs-login-mobile2.json`）。

结果（`netstart-needs-login-final.response.json`）：

- `ok=false`, `status=failed`
- `err.code=E_NEEDS_LOGIN`, `err.line=4`
- 导航：`https://m.douban.com/movie/subject/1292052/`，status ok
- 错误发生在 `e.click()` 之前，页面零写

## 布局漂移 fail-closed

把 `wish_button.must_exist` 改成必然不存在的选择器后重跑：

- `ok=false`, `status=failed`
- `err.code=E_LAYOUT_DRIFT`, `err.line=4`
- 同样在 click 之前停止

## 未做到的

- 登录态真机写入：设备未登录豆瓣，且本任务禁止代登录。
- 确认卡拒绝/同意真机路径：契约仍为 draft、未登记执行面，`pocket_capability`
  在治理层会先拒绝；宿主确认卡逻辑由 JVM 测试
  `PocketAgentRuntimeWriteTest` 覆盖（拒绝零执行、同意执行、undo 独立执行）。
- 因此没有真实写、没有 replay 证据，`cn.douban.want` 保持 draft，未标 deliverable。

## 附带诊断

- `diagnose-mobile-dom.response.json`：移动版按钮 DOM。
- `diagnose-mobile-login.response.json`：移动版登录链接。
- `runprobe-needs-login.response.json`：`runProbe` 需要已有 tab，首次尝试返回
  “No tabs open”；随后改用 `debug.browser.netStart` 的独立 WebView 对。
