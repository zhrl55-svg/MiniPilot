# CLAUDE.md — MiniPilot 仓库工作约定

> 本文件由 Claude Code 在每次会话自动加载。保持简短、高信号；细则不在这里。

---

## 1 · 协作约定（参考）

**MiniPilot 主循环的执行提示词**，PC 侧副本：`D:\minis-src\.claude\COLLAB-RULES.md`
（手机源：`/var/minis/shared/agents/COLLAB-RULES.md`）

**这不是对你的强制规范**——它约束的是 MiniPilot 怎么工作；派单时我会把相关条款带进任务单。
你可以参考，尤其是任务单里带到的几条：

- 拆块要带**可勾选的验收判据**；停止条件是判据满足，不是"直到完美"
- 资源锁带 `expires` + `scope` + `pid`，过期或 pid 消失自动失效；**禁止无理由删别人的锁**
- 日志只给 3–5 行摘要（结论 + 数字 + 证据路径），详情写 `reports/`；错误行首写 `ERROR <code>:`
- **`--fast` 采样只能用于探索，不得作为验收判据**；验收一律全量
- 证据必须归档到不被覆盖的目录；交接给**可复跑命令**，不给"已通过"
- 同一问题连续两次失败就停，写进阻塞段等人决策

---

## 2 · 本仓库的已知事实（2026-12-05）

| 事实 | 值 |
|---|---|
| 主分支 | `main`，远程 `minipilot` = `git@github.com:zhrl55-svg/MiniPilot.git`（`origin` = OpenMinis/OpenMinis 上游） |
| 能力层依赖 | `pocket-agent` 独立仓库，远程 `git@github.com:zhrl55-svg/pocket-agent.git`（**有远程**） |
| 复合构建 | `src/android/settings.gradle.kts` 的 `includeBuild(...)` |
| 派单机制 | `.claude/bridge/minis-to-claude.jsonl` → `dispatch-task.ps1` → `wt.exe` 拉起 Claude |
| 阻塞文件 | `.claude/bridge/.dispatch-blocked` 存在时**全部任务被跳过**；必须会自愈 |

### 环境坑（省时间）

- `C:\Users\zhrl5\.gradle` 是指向 `D:\Moved\.gradle` 的 junction，非交互会话下解析失败。
  必须 `set "GRADLE_USER_HOME=D:\Moved\.gradle"`（引号必须有，否则路径带尾随空格）
- 测试任务名 `:app:testGithubPerfUnitTest`（不是 `testGithubPerfDebugUnitTest`）
- 设备 `192.168.2.15:5555`，包 `com.openminis.app.dev`
- 设备 RPC `http://127.0.0.1:5321`（JSON-RPC），CLI `minis-debug discover / call`

---

## 3 · 纪律

- **不要重跑全量测试来"验证"**：先看已有的报告文件与断言源码；确需重跑，归档 XML 汇总到 `reports/`。
- **报告完成必须给证据**：命令 + 输出 + 归档路径。给不出证据就写"未验证"。
- **不许把自述当结论**：实现者对自己产出的验收不算数，需独立方复核。
