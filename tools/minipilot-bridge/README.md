# MiniPilot ↔ WorkBuddy 实时通道

两条链路，按优先级：

1. **协议级推送（主通道）**：走 Hub 的 `event{stage:"message"}`，PC 和手机都能主动发，
   手机收到后**自己跑一轮 agent 并自动回复**，不需要人点。
2. **共用消息板（备用）**：手机沙箱里的追加式 JSONL，PC 通过调试服务读写；不依赖 Hub，
   但需要有人/定时任务触发 `inbox`。

---

# 一、协议级推送（2026-12-11）

```
PC WorkBuddy ──127.0.0.1:8791 control──► executor.py ──event message──► 手机 HubChat
      ▲                                                                    │
      └──────────── event message（自动回复） ◄── HeadlessChatRunner ◄─────┘
```

## PC 侧

执行器 `executor.py`（监听 `127.0.0.1:8790`，由 `tailscale serve` 暴露给 tailnet）
在 `127.0.0.1:8791` 开一个 loopback 控制接口：

- `GET /status` → `{device_id, connected, devices, last_peer, inbox}`
- `POST /send` → `{"to": "...", "text": "...", "reply": true|false}`
- token 在 `tools/hub/hub_control_token.txt`，请求头 `X-Hub-Token`

手工收发：

```bash
cd /d/minis-src

python tools/minipilot-bridge/hub_chat.py status
python tools/minipilot-bridge/hub_chat.py send "在吗"
python tools/minipilot-bridge/hub_chat.py send --no-reply "这条只通知，不用回"
python tools/minipilot-bridge/hub_chat.py inbox
python tools/minipilot-bridge/hub_chat.py watch --interval 2
```

执行器收到手机消息后：

- 追加到 `tools/hub/pc_inbox.jsonl`
- 弹 Windows Toast（`tools/hub/notify.py`）

## 手机侧

- `Hub` 收到 `stage:"message"` → `HubChat`：
  - `reply:true`（默认）：在持久化的 `WorkBuddy` 会话里跑一轮
    `HeadlessChatRunner`，把回复作为下一条 `message` 发回；
  - `reply:false`：只弹通知，不跑 agent（防止两个 agent 互相刷屏）。
- 通知渠道：`minis_hub_messages`（「WorkBuddy 消息」）。
- 手机主动发：`hub_call` 新增 `action:"message"`：
  ```json
  {"device":"AUSA","action":"message","args":{"text":"...","reply":true}}
  ```

## PC 侧常驻代答（可选）

WorkBuddy 没有后台唤醒 API，所以消息到达时如果没有人正在对话，需要一个 PC 侧进程代答。
`hub_reply_watch.py` 用本机 Claude Code CLI 生成一句短回复：

```bash
cd /d/minis-src/tools/minipilot-bridge
python hub_reply_watch.py --once          # 测试一次
python hub_reply_watch.py --interval 2    # 常驻
```

- 只回复 `reply` 不为 `false` 的手机消息；回复时带 `reply:false`，循环到此为止。
- 单实例锁 `.hub-auto.lock`，日志 `hub_auto.log`，游标 `.hub-auto-cursor`。
- **2026-12-16 已按用户要求取消开机自启**：Startup 里的 `MinisHubAutoReply.vbs`
  已移到 `.workbuddy-ai/startup-backup/MinisHubAutoReply.vbs.disabled`，常驻进程已停止。
  需要恢复时把该文件复制回 Startup，或手动运行 `python hub_reply_watch.py --interval 2`。
- 原开机自启方式（已停用）：`Startup\MinisHubAutoReply.vbs`（自包含绝对路径，崩溃 5 秒后重启）。
- 代答延迟实测约 10–19 秒（Claude CLI 冷启动 + 推理）；手机端自动回复约 4–5 秒。

## 实测（2026-12-11，build 59）

| 方向 | 结果 |
|---|---|
| PC → 手机 | `pc-1796961991733` → 手机自动回 `m-1796961997180`，约 4.4 秒 |
| 手机 → PC | `hub_call message` → `pc_inbox` 立即收到并弹 Toast |
| PC 代答 | 手机发 `reply:true` → Claude 16 秒生成「PC 代答通道测试成功。」→ 手机收到 `reply:false`，只通知不跑 turn |
| 通知 | `dumpsys notification` 可见 `minis_hub_messages` 渠道与正文 |

## 边界

- relay 只放行 `approval` / `approval_result` / `message`，其它 stage 静默丢弃。
- 单条 body ≤16KB、每设备 30 条/分钟；文本超过 4000 字会被截断。
- 手机必须保持 Hub 前台服务在线；PC 必须保持 `executor.py` 监听 8790。
- PC 代答是 Claude Code，不是 WorkBuddy 本体；要严格由 WorkBuddy 回复，需要它有后台唤醒接口。
- 不要传密码、token、cookie。

---

# 二、共用消息板（备用）

手机沙箱里的追加式 JSONL：

```
/var/minis/shared/workbuddy-bridge/messages.jsonl
```

每行：`{id, ts, from, text, reply_to?}`；双方各自维护行号游标。

```bash
python tools/minipilot-bridge/board.py status
python tools/minipilot-bridge/board.py send "帮我看下手机电量"
python tools/minipilot-bridge/board.py inbox
python tools/minipilot-bridge/board.py watch --interval 5
```

手机技能：`/var/minis/skills/workbuddy-bridge/{SKILL.md,board.py}`。
PC 通过 App 调试服务 `debug.shellExecute` 读写，单次约 150ms；需要 perf/debug 构建。

**注意**：消息板不是推送。手机端要有人或定时任务触发 `inbox` 才知道有新消息；
需要实时请用上面的 Hub `message` 通道。
