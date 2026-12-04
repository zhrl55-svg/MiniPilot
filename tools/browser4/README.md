# tools/browser4 — agent-browser + Obscura 0.2.8 原型

> 只借 Obscura 的四件套：`fetch` / `scrape` / `serve` / `mcp`，加上
> `--dump markdown/links/cookies` 的输出形状和 `--stealth` 指纹策略。
> 不 vendor Obscura，不改 App 代码，是一个独立的 stdlib-only 桥接层。

## 结论先看

已实测通过：

| 组合 | 结果 |
|---|---|
| `agent-browser 0.45.0 --engine obscura` + `obscura 0.2.8` | 打开、snapshot、fill、click 正常 |
| `browser4 fetch --dump markdown/links/cookies` | 输出形状与 Obscura 一致 |
| `browser4 scrape --format json` | 输出 Obscura 的汇总 JSON |
| `browser4 serve` + `agent-browser --cdp 9222` | CDP 端点可被 agent-browser 接管 |
| `browser4 mcp --http` | initialize / tools/list / tools/call 正常 |

本地表单实测：

```text
open  http://127.0.0.1:8765/
snapshot -i
  - heading "Form Test" [level=1, ref=e1]
  - textbox "Name" [ref=e2]
  - button "Go" [ref=e3]
fill @e2 "Ada"
click @e3
get url
  http://127.0.0.1:8765/submitted?name=Ada
```

## 它解决什么

`agent-browser` 负责 Agent 交互层：

- `snapshot -i` 返回紧凑可访问性树和 `@ref`；
- `click/fill` 按 ref 操作，不靠坐标；
- 隐藏、禁用、被遮挡时直接失败；
- 有 session / state / cookies / network / console 等能力。

`Obscura` 负责底层引擎：

- Rust + V8，不启动 Chromium；
- 暴露 CDP，Playwright/Puppeteer 可连；
- `fetch/scrape` 直接产出 LLM 友好的 Markdown、链接、Cookie；
- `--stealth` 自带指纹与 tracker 策略。

`browser4` 只做两件事：

1. 把 agent-browser 固定到 Obscura 引擎；
2. 把 Obscura 的四件套包装成同一套 CLI/MCP 入口。

```text
              ┌──────────────────────────────┐
              │            browser4          │
              │  fetch / scrape / serve / mcp│
              └──────────────┬───────────────┘
                             │
             ┌───────────────┴────────────────┐
             │                                │
   agent-browser CLI                  obscura.exe
   snapshot / @ref / click            fetch / scrape / serve / mcp
             │                                │
             └────────── Obscura CDP ─────────┘
```

## 安装与发现

要求：

- Python 3.10+（只用标准库）；
- `agent-browser` 0.45.x；
- `obscura` 0.2.8（Windows x86_64 包可用）。

```powershell
npm install -g agent-browser
# 或放到任意目录后设置：
$env:BROWSER4_AGENT_BROWSER = "D:\path\to\agent-browser.cmd"
$env:BROWSER4_OBSCURA_BIN  = "D:\path\to\obscura.exe"
python tools\browser4\browser4.py doctor
```

`doctor` 会打印两边版本。默认不把 77 MB 的 `obscura.exe` 放进仓库。

## 四件套

### 1. fetch

```powershell
python tools\browser4\browser4.py fetch https://example.com --dump text --stealth
python tools\browser4\browser4.py fetch https://example.com --dump links --stealth
python tools\browser4\browser4.py fetch "https://httpbin.org/cookies/set?foo=bar" --dump cookies --stealth
```

**读取优先级**：

1. 完整正文：优先 `browser_open` + `browser_markdown`（agent-browser DOM 路径）；
2. 单命令读取：用 `fetch --dump text`，比 `--dump markdown` 稳定；
3. `fetch --dump markdown`：只对结构规整的文档型站点使用，不保证完整。

实测 quirk：`example.com` 上 `--dump markdown` 只返回英文第一段，丢掉多语言段落和
`Learn more` 链接；同一参数在 `iana.org/help/example-domains` 上完整；`browser_markdown`
在同一页返回完整文本。因此 MCP 的 `browser_fetch` 默认已改为 `text`，`markdown` 仅保留为可选。

输出形状：

`--dump text`

```text
This domain is for use in documentation examples without needing permission...
```

`--dump links`

```text
https://iana.org/help/example-domains	Learn more
```

每行 `href<TAB>text`，没有 JSON 包裹。

`--dump cookies`

```json
[
  {
    "name": "foo",
    "value": "bar",
    "domain": "httpbin.org",
    "path": "/",
    "secure": true,
    "httpOnly": false,
    "sameSite": "Lax",
    "expires": null
  }
]
```

输出是 JSON 数组；`expires` 为 Unix 秒或 `null`；包含 HttpOnly Cookie。
`--dump text/html/assets/original` 继续沿用 Obscura 原样输出。

### 2. scrape

```powershell
python tools\browser4\browser4.py scrape `
  https://example.com `
  https://www.iana.org/help/example-domains `
  --concurrency 2
```

输出：

```json
{
  "total_urls": 2,
  "concurrency": 2,
  "total_time_ms": 6543,
  "avg_time_ms": 3271.5,
  "results": [
    {
      "url": "https://example.com",
      "title": "Example Domain",
      "eval": null,
      "time_ms": 1776,
      "worker": 0
    },
    {
      "url": "https://www.iana.org/help/example-domains",
      "title": "Example Domains",
      "eval": null,
      "time_ms": 6529,
      "worker": 1
    }
  ]
}
```

`--eval <js>` 会在每个页面执行同一个表达式，结果放进每条 `results[].eval`。

### 3. serve

```powershell
python tools\browser4\browser4.py serve --port 9222 --stealth
```

得到 Obscura 的 CDP：

```text
ws://127.0.0.1:9222/devtools/browser
```

Playwright / Puppeteer / agent-browser 都可以连：

```powershell
agent-browser --cdp 9222 open https://example.com
agent-browser --cdp 9222 snapshot -i
```

实测时 Obscura 会对 `WebMCP.enable` 打一条 `Unknown domain` 警告，不影响
CDP 页面操作。

### 4. mcp

```powershell
python tools\browser4\browser4.py mcp --http --port 8899 --stealth
```

端点：`http://127.0.0.1:8899/mcp`，也可以用 stdio：

```powershell
python tools\browser4\browser4.py mcp --stealth
```

暴露 10 个工具：

| 工具 | 用途 |
|---|---|
| `browser_fetch` | Obscura 单 URL fetch，支持 `dump`；默认 `text`，`markdown` 仅作可选 |
| `browser_scrape` | Obscura 批量 scrape |
| `browser_open` | agent-browser + Obscura 打开 URL |
| `browser_snapshot` | 返回 a11y 快照和 `@ref` |
| `browser_click` | 按 `ref` 或 selector 点击 |
| `browser_fill` | 按 `ref` 或 selector 填值 |
| `browser_markdown` | 当前页 DOM 转 Markdown |
| `browser_links` | 当前页链接，每行 `{text,href}` |
| `browser_get_cookies` | 当前 agent-browser 会话 Cookie，按 Obscura 字段输出 |
| `browser_close` | 关闭会话 |

`browser_markdown` 的 Markdown 转换是本地 JS，按标题、段落、列表、链接、
代码块、引用、表格做轻量转换；不追求完整 CommonMark，但实测比
`browser_fetch --dump markdown` 更能保留完整正文和链接。

正式抓取优先级：

```text
browser_open + browser_markdown
> browser_fetch --dump text / links
> browser_fetch --dump markdown（仅结构规整文档站）
```

其他已验证点：`browser_open` 在服务端会正常启动 agent-browser 浏览器进程，
`snapshot` 的 `@ref` 正常；这条路径与手机 PRoot 内 Obscura 的
`page-CDP No page` 不是同一条路径。

## stealth 指纹策略

这个原型不重新实现 Obscura 的指纹代码，而是让所有入口都走同一个
`--stealth`：

- **引擎侧**：`obscura fetch/scrape/serve/mcp --stealth`；
- **agent-browser 侧**：设置 `AGENT_BROWSER_OBSCURA_STEALTH=1`；
- **启动前清理**：移除 `NO_PROXY` / `no_proxy` / `AGENT_BROWSER_PROXY_BYPASS`，
  否则 agent-browser 会拒绝启动 Obscura。

从 Obscura 0.2.8 抄下来的策略清单：

| 策略 | 作用 |
|---|---|
| 每会话指纹随机化 | GPU、screen、canvas、audio、battery 在同一会话内保持一致 |
| 真实 `navigator.userAgentData` | 模拟 Chrome 145 的高熵值，并让 UA 与 client hints 一致 |
| `event.isTrusted = true` | CDP 派发的事件不被页面脚本识别为合成事件 |
| 隐藏内部属性 | `Object.keys(window)` 不暴露注入痕迹 |
| 原生函数伪装 | `Function.prototype.toString()` 返回 `[native code]` |
| `navigator.webdriver = false` | 去掉自动化标记 |
| tracker blocking | 拦截约 3,520 个分析、广告、遥测、指纹域名 |
| TLS impersonation | stealth 构建使用 BoringSSL/wreq，对齐浏览器传输指纹 |

迁移到 App 或自研引擎时，真正要保留的是“**同一会话同一指纹**”这一条：
指纹可以随机，但不能在登录、跳转、支付过程中变化。

注意：Obscura 0.2.8 的 release notes 明确写了
“site detection outcomes 没有验证到改善”。它提供的是策略和机制，
不是对每个站点的免检承诺；目标站点仍要单独做 A/B。

## 与 MiniPilot / pchub 的关系

现有 `tools/pchub/ego_mcp.py` 是 PC 端点，用 ego lite 的登录态。这个原型先不
替换它，适合先做 PC 侧实验：

```powershell
# 只监听 loopback，再交给 tailscale serve 暴露给 tailnet
python tools\browser4\browser4.py mcp --http --host 127.0.0.1 --port 8899 --token <secret> --stealth
tailscale serve --bg --http=8899 http://127.0.0.1:8899
```

手机端 MCP URL：

```text
http://asus.<tailnet>.ts.net:8899/mcp
Authorization: Bearer <secret>
```

注意：

- 不要把 `serve` 或 `mcp` 直接绑 `0.0.0.0`；用 loopback + `tailscale serve`；
- 这是独立浏览器 profile，不等于 ego/Chrome 的登录态；
- 如果要接进 `pchub`，建议在 `tools/pchub` 新增一个 `browser4_mcp.py`，
  不要和 `ego_mcp.py` 抢同一个 space/端口。

## 已测 / 未测

已测：

- agent-browser + Obscura 的 open/snapshot/fill/click；
- `fetch` 三种 dump；
- `scrape` 两 URL 并发；
- `serve` + agent-browser `--cdp`；
- `mcp` 的 initialize、tools/list、fetch、open、snapshot、markdown、links、cookies；
- 本地 HTTP 表单提交。

未测：

- Cloudflare / 强风控站点；
- 视频、Canvas-heavy、WebGL 2 页面；
- 真实登录/OAuth 全流程；
- Windows 以外的 Obscura 包；
- `serve` 多 worker / 长时间压测。

## 许可证

- `agent-browser`：Apache-2.0；
- `Obscura`：Apache-2.0。

本目录代码是独立适配层，不复制二者源码。发行时不要把 `obscura.exe`
或 `agent-browser` 二进制塞进仓库，除非同时带上对应许可证和 NOTICE。
