#!/usr/bin/env python3
"""browser4 — a small bridge between agent-browser and Obscura 0.2.8.

This is a clean-room adapter, not a fork or a vendored copy. It keeps the
four Obscura surfaces that are useful to an agent-facing browser:

    fetch    one URL -> markdown / links / cookies / text / html / assets
    scrape   many URLs -> one JSON summary
    serve    Obscura's CDP endpoint for Playwright/Puppeteer
    mcp      an MCP server with fetch/scrape plus agent-browser ref actions

The agent actions (open/snapshot/click/fill) go through agent-browser and
force its experimental Obscura engine. Obscura's --stealth flag (and the
matching AGENT_BROWSER_OBSCURA_STEALTH env var) is passed through unchanged.

Run:
    python browser4.py doctor
    python browser4.py fetch https://example.com --dump markdown --stealth
    python browser4.py scrape https://example.com https://iana.org --concurrency 2
    python browser4.py serve --port 9222 --stealth
    python browser4.py mcp --http --port 8789 --stealth

Binaries are discovered on PATH, or set:
    BROWSER4_OBSCURA_BIN   /path/to/obscura(.exe)
    BROWSER4_AGENT_BROWSER /path/to/agent-browser(.cmd)
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
VERSION = "0.1.0"
MCP_PROTOCOL = "2024-11-05"
_LOCK = threading.Lock()


# ─────────────────────────────────────────────────────────────────────────────
# binaries / process helpers
# ─────────────────────────────────────────────────────────────────────────────

def _find_binary(env_names: tuple[str, ...], name: str) -> str:
    for key in env_names:
        value = os.environ.get(key, "").strip()
        if value and Path(value).exists():
            return value
    found = shutil.which(name)
    if found:
        return found
    if os.name == "nt":
        for suffix in (".exe", ".cmd", ".bat"):
            found = shutil.which(name + suffix)
            if found:
                return found
    raise SystemExit(
        "missing binary: %s (set %s)" % (name, " or ".join(env_names))
    )


def obscura_bin() -> str:
    return _find_binary(("BROWSER4_OBSCURA_BIN", "OBSCURA_BIN"), "obscura")


def agent_bin() -> str:
    return _find_binary(("BROWSER4_AGENT_BROWSER", "AGENT_BROWSER"), "agent-browser")


def _argv(binary: str, args: list[str]) -> list[str]:
    # npm installs agent-browser as agent-browser.cmd on Windows.
    if os.name == "nt" and binary.lower().endswith((".cmd", ".bat")):
        return ["cmd", "/c", binary, *args]
    return [binary, *args]


def _env(stealth: bool, allow_private: bool = False) -> dict[str, str]:
    env = os.environ.copy()
    # agent-browser rejects Obscura when a proxy bypass is configured.
    for key in ("NO_PROXY", "no_proxy", "AGENT_BROWSER_PROXY_BYPASS"):
        env.pop(key, None)
    if stealth:
        env["AGENT_BROWSER_OBSCURA_STEALTH"] = "1"
    if allow_private:
        env["OBSCURA_ALLOW_PRIVATE_NETWORK"] = "1"
    return env


def _run(
    binary: str,
    args: list[str],
    *,
    stealth: bool = False,
    allow_private: bool = False,
    timeout: int | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        _argv(binary, args),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=_env(stealth, allow_private),
        timeout=timeout,
    )


def _text(proc: subprocess.CompletedProcess[str]) -> str:
    out = (proc.stdout or "").strip()
    err = (proc.stderr or "").strip()
    if out and err:
        return out + "\n" + err
    return out or err


def _obscura(args: list[str], *, stealth: bool, allow_private: bool = False,
             timeout: int | None = None) -> subprocess.CompletedProcess[str]:
    return _run(obscura_bin(), args, stealth=stealth,
                allow_private=allow_private, timeout=timeout)


def _agent(args: list[str], *, stealth: bool, allow_private: bool = False,
           timeout: int | None = 180) -> subprocess.CompletedProcess[str]:
    # Global agent-browser flags must precede the command.
    base = [
        agent_bin(),
        "--engine", "obscura",
        "--executable-path", obscura_bin(),
    ]
    return _run_with(base, args, stealth=stealth, allow_private=allow_private,
                     timeout=timeout)


def _run_with(base: list[str], args: list[str], *, stealth: bool,
              allow_private: bool, timeout: int | None) -> subprocess.CompletedProcess[str]:
    # base[0] is the binary; _run() rebuilds the argv, so route through a
    # small wrapper to keep .cmd handling in one place.
    binary = base[0]
    return _run(binary, base[1:] + args, stealth=stealth,
                allow_private=allow_private, timeout=timeout)


# ─────────────────────────────────────────────────────────────────────────────
# CLI commands
# ─────────────────────────────────────────────────────────────────────────────

def cmd_fetch(ns: argparse.Namespace) -> int:
    args = ["fetch", ns.url, "--dump", ns.dump]
    if ns.timeout is not None:
        args += ["--timeout", str(ns.timeout)]
    if ns.wait is not None:
        args += ["--wait", str(ns.wait)]
    if ns.user_agent:
        args += ["--user-agent", ns.user_agent]
    if ns.selector:
        args += ["--selector", ns.selector]
    if ns.output:
        args += ["--output", ns.output]
    if ns.stealth:
        args.append("--stealth")
    if ns.allow_private_network:
        args.append("--allow-private-network")
    proc = _obscura(args, stealth=ns.stealth,
                    allow_private=ns.allow_private_network,
                    timeout=ns.timeout or 120)
    if proc.stdout:
        sys.stdout.write(proc.stdout)
        if not proc.stdout.endswith("\n"):
            sys.stdout.write("\n")
    if proc.returncode != 0 and proc.stderr:
        sys.stderr.write(proc.stderr)
    return proc.returncode


def cmd_scrape(ns: argparse.Namespace) -> int:
    args = ["scrape", *ns.urls,
            "--concurrency", str(ns.concurrency),
            "--format", ns.format,
            "--timeout", str(ns.timeout)]
    if ns.eval:
        args += ["--eval", ns.eval]
    if ns.user_agent:
        args += ["--user-agent", ns.user_agent]
    if ns.stealth:
        args.append("--stealth")
    proc = _obscura(args, stealth=ns.stealth, timeout=ns.timeout + 60)
    if proc.stdout:
        sys.stdout.write(proc.stdout)
        if not proc.stdout.endswith("\n"):
            sys.stdout.write("\n")
    if proc.returncode != 0 and proc.stderr:
        sys.stderr.write(proc.stderr)
    return proc.returncode


def cmd_serve(ns: argparse.Namespace) -> int:
    args = ["serve", "--port", str(ns.port)]
    if ns.workers:
        args += ["--workers", str(ns.workers)]
    if ns.storage_dir:
        args += ["--storage-dir", ns.storage_dir]
    if ns.stealth:
        args.append("--stealth")
    if ns.allow_private_network:
        args.append("--allow-private-network")
    # CDP server is intentionally long-lived; inherit the console.
    return subprocess.call(
        _argv(obscura_bin(), args),
        env=_env(ns.stealth, ns.allow_private_network),
    )


def cmd_agent(ns: argparse.Namespace) -> int:
    if not ns.agent_args:
        print("usage: browser4.py agent <open|snapshot|click|fill|...>", file=sys.stderr)
        return 2
    proc = _agent(ns.agent_args, stealth=not ns.no_stealth,
                  allow_private=ns.allow_private_network,
                  timeout=ns.timeout)
    out = _text(proc)
    if out:
        sys.stdout.write(out + "\n")
    return proc.returncode


def cmd_doctor(ns: argparse.Namespace) -> int:
    print("browser4", VERSION)
    for label, resolver in (("obscura", obscura_bin), ("agent-browser", agent_bin)):
        try:
            path = resolver()
            proc = _run(path, ["--version"], timeout=20)
            version = _text(proc).splitlines()[0] if _text(proc) else "?"
            print("%-14s %s  (%s)" % (label, version, path))
        except Exception as exc:  # noqa: BLE001 - doctor reports, does not raise
            print("%-14s ERROR %s" % (label, exc))
    print("stealth env    AGENT_BROWSER_OBSCURA_STEALTH=%s" %
          os.environ.get("AGENT_BROWSER_OBSCURA_STEALTH", "(unset)"))
    return 0


# ─────────────────────────────────────────────────────────────────────────────
# MCP server
# ─────────────────────────────────────────────────────────────────────────────

def _tool(name: str, description: str, properties: dict, required: list[str] | None = None) -> dict:
    return {
        "name": name,
        "description": description,
        "inputSchema": {
            "type": "object",
            "properties": properties,
            **({"required": required} if required else {}),
        },
    }


TOOLS = [
    _tool(
        "browser_fetch",
        "Fetch one URL with Obscura. PREFERRED: dump=text for complete visible "
        "text, or use browser_open + browser_markdown for complete DOM text. "
        "dump=markdown is best-effort and only reliable on well-structured "
        "document pages (it drops content on some pages such as example.com). "
        "links returns one 'href<TAB>text' line per link; cookies returns a "
        "JSON array with name/value/domain/path/secure/httpOnly/sameSite/expires.",
        {
            "url": {"type": "string"},
            "dump": {"type": "string", "enum": ["text", "markdown", "links", "cookies", "html", "assets", "original"], "default": "text"},
            "stealth": {"type": "boolean"},
            "timeout": {"type": "number"},
        },
        ["url"],
    ),
    _tool(
        "browser_scrape",
        "Fetch many URLs with Obscura and return one JSON summary "
        "(total_urls, concurrency, total_time_ms, avg_time_ms, results[]).",
        {
            "urls": {"type": "array", "items": {"type": "string"}},
            "concurrency": {"type": "number", "default": 10},
            "eval": {"type": "string"},
            "stealth": {"type": "boolean"},
        },
        ["urls"],
    ),
    _tool(
        "browser_open",
        "Open a URL in agent-browser using the Obscura engine. Follow with "
        "browser_snapshot and act on @refs.",
        {"url": {"type": "string"}},
        ["url"],
    ),
    _tool(
        "browser_snapshot",
        "Return agent-browser's accessibility snapshot with @refs. "
        "interactive=true limits it to interactive elements.",
        {"interactive": {"type": "boolean", "default": True}},
    ),
    _tool(
        "browser_click",
        "Click an agent-browser @ref (preferred) or CSS selector.",
        {"ref": {"type": "string"}, "selector": {"type": "string"}},
    ),
    _tool(
        "browser_fill",
        "Fill an agent-browser @ref (preferred) or CSS selector with a value.",
        {"ref": {"type": "string"}, "selector": {"type": "string"}, "value": {"type": "string"}},
        ["value"],
    ),
    _tool(
        "browser_markdown",
        "Return the current agent-browser page as Markdown (DOM conversion).",
        {"max_chars": {"type": "number", "default": 4000}},
    ),
    _tool(
        "browser_links",
        "Return current-page links as one JSON object per line: {text, href}.",
        {"limit": {"type": "number", "default": 100}},
    ),
    _tool(
        "browser_get_cookies",
        "Return the agent-browser cookie jar as one JSON object per line.",
        {"domain": {"type": "string"}},
    ),
    _tool(
        "browser_close",
        "Close the agent-browser session.",
        {},
    ),
]

_MARKDOWN_JS = r"""
(() => {
  const MAX = __MAX__;
  const clean = (s) => String(s || '').replace(/\s+/g, ' ').trim();
  const out = [];
  const inline = (node) => {
    if (node.nodeType === 3) return clean(node.nodeValue);
    if (node.nodeType !== 1) return '';
    const tag = node.tagName.toLowerCase();
    if (['script', 'style', 'noscript', 'svg', 'canvas'].includes(tag)) return '';
    if (tag === 'br') return '\n';
    let text = Array.from(node.childNodes).map(inline).join('');
    if (tag === 'a') {
      const href = node.getAttribute('href');
      if (!href) return text;
      try { return `[${text}](${new URL(href, location.href).href})`; }
      catch (_) { return text; }
    }
    if (tag === 'strong' || tag === 'b') return text ? `**${text}**` : text;
    if (tag === 'em' || tag === 'i') return text ? `*${text}*` : text;
    if (tag === 'code') return text ? `\`${text}\`` : text;
    return text;
  };
  const walk = (node) => {
    if (node.nodeType === 3) {
      const text = clean(node.nodeValue);
      if (text) out.push(text);
      return;
    }
    if (node.nodeType !== 1) return;
    const tag = node.tagName.toLowerCase();
    if (['script', 'style', 'noscript', 'svg', 'canvas'].includes(tag)) return;
    if (/^h[1-6]$/.test(tag)) {
      const text = clean(node.innerText);
      if (text) out.push('#'.repeat(Number(tag[1])) + ' ' + text);
      return;
    }
    if (['p', 'section', 'article', 'header', 'footer', 'main'].includes(tag)) {
      const text = inline(node);
      if (text) out.push(text);
      return;
    }
    if (tag === 'ul' || tag === 'ol') {
      Array.from(node.children).forEach((li, index) => {
        if (li.tagName.toLowerCase() !== 'li') return;
        const text = inline(li);
        if (text) out.push((tag === 'ol' ? `${index + 1}. ` : '- ') + text);
      });
      return;
    }
    if (tag === 'pre') {
      const text = node.innerText.trim();
      if (text) out.push('```\n' + text + '\n```');
      return;
    }
    if (tag === 'blockquote') {
      const text = inline(node);
      if (text) out.push('> ' + text);
      return;
    }
    if (tag === 'table') {
      const rows = Array.from(node.querySelectorAll('tr')).slice(0, 40).map((tr) =>
        Array.from(tr.querySelectorAll('th,td')).map((cell) => clean(cell.innerText)).join(' | ')
      );
      if (rows.length) out.push(rows.join('\n'));
      return;
    }
    Array.from(node.childNodes).forEach(walk);
  };
  walk(document.body || document.documentElement);
  return out.join('\n\n').slice(0, MAX);
})()
"""

_LINKS_JS = r"""
(() => {
  const LIMIT = __LIMIT__;
  const seen = new Set();
  return Array.from(document.querySelectorAll('a[href]'))
    .map((a) => ({ text: (a.innerText || a.textContent || '').trim(), href: a.href }))
    .filter((x) => x.href && !seen.has(x.href) && seen.add(x.href))
    .slice(0, LIMIT);
})()
"""


def _agent_eval(js: str, *, stealth: bool) -> str:
    # --stdin avoids the Windows cmd.exe layer mangling quotes, => and braces.
    binary = agent_bin()
    base = [binary, "--engine", "obscura", "--executable-path", obscura_bin()]
    proc = subprocess.run(
        _argv(binary, base[1:] + ["eval", "--stdin"]),
        input=js,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=_env(stealth),
        timeout=180,
    )
    if proc.returncode != 0:
        raise RuntimeError(_text(proc) or "agent-browser eval failed")
    value = _text(proc)
    # eval --stdin prints a JSON string, e.g. "\"hello\"".
    try:
        parsed = json.loads(value)
        if isinstance(parsed, str):
            return parsed
    except Exception:
        pass
    return value


def _cookie_shape(cookie: dict) -> dict:
    """Keep the Obscura --dump cookies field set, not agent-browser's wrapper."""
    expires = cookie.get("expires")
    if cookie.get("session") or expires in (None, -1, -1.0):
        expires = None
    return {
        "name": cookie.get("name", ""),
        "value": cookie.get("value", ""),
        "domain": cookie.get("domain", ""),
        "path": cookie.get("path", "/"),
        "secure": bool(cookie.get("secure", False)),
        "httpOnly": bool(cookie.get("httpOnly", cookie.get("http_only", False))),
        "sameSite": cookie.get("sameSite", cookie.get("same_site")),
        "expires": expires,
    }


def _normalize_cookie_line(line: str) -> str:
    try:
        item = json.loads(line)
    except Exception:
        return line
    return json.dumps(item, ensure_ascii=False, separators=(",", ":"))


def _call_tool(name: str, args: dict, *, stealth: bool) -> str:
    if name == "browser_fetch":
        dump = args.get("dump") or "text"
        flags = ["fetch", args["url"], "--dump", dump]
        if args.get("timeout"):
            flags += ["--timeout", str(int(args["timeout"]))]
        if args.get("stealth", stealth):
            flags.append("--stealth")
        proc = _obscura(flags, stealth=bool(args.get("stealth", stealth)),
                        timeout=int(args.get("timeout") or 120))
        if proc.returncode != 0:
            raise RuntimeError(_text(proc) or "obscura fetch failed")
        return (proc.stdout or "").rstrip()

    if name == "browser_scrape":
        urls = args.get("urls") or []
        if isinstance(urls, str):
            urls = [urls]
        if not urls:
            raise ValueError("urls is required")
        flags = ["scrape", *urls, "--concurrency", str(int(args.get("concurrency", 10))),
                 "--format", "json"]
        if args.get("eval"):
            flags += ["--eval", args["eval"]]
        if args.get("stealth", stealth):
            flags.append("--stealth")
        proc = _obscura(flags, stealth=bool(args.get("stealth", stealth)), timeout=300)
        if proc.returncode != 0:
            raise RuntimeError(_text(proc) or "obscura scrape failed")
        return (proc.stdout or "").rstrip()

    if name == "browser_open":
        proc = _agent(["open", args["url"]], stealth=stealth)
        if proc.returncode != 0:
            raise RuntimeError(_text(proc) or "agent-browser open failed")
        return _text(proc)

    if name == "browser_snapshot":
        flags = ["snapshot", "-i"] if args.get("interactive", True) else ["snapshot"]
        proc = _agent(flags, stealth=stealth)
        if proc.returncode != 0:
            raise RuntimeError(_text(proc) or "agent-browser snapshot failed")
        return _text(proc)

    if name in ("browser_click", "browser_fill"):
        target = args.get("ref") or args.get("selector")
        if not target:
            raise ValueError("ref or selector is required")
        if name == "browser_click":
            flags = ["click", target]
        else:
            if "value" not in args:
                raise ValueError("value is required")
            flags = ["fill", target, str(args["value"])]
        proc = _agent(flags, stealth=stealth)
        if proc.returncode != 0:
            raise RuntimeError(_text(proc) or "agent-browser action failed")
        return _text(proc)

    if name == "browser_markdown":
        max_chars = int(args.get("max_chars", 4000))
        js = _MARKDOWN_JS.replace("__MAX__", str(max_chars))
        value = _agent_eval(js, stealth=stealth)
        # agent-browser eval may print a JSON-quoted string; unwrap when possible.
        try:
            parsed = json.loads(value)
            if isinstance(parsed, str):
                return parsed
        except Exception:
            pass
        return value

    if name == "browser_links":
        limit = int(args.get("limit", 100))
        js = _LINKS_JS.replace("__LIMIT__", str(limit))
        value = _agent_eval(js, stealth=stealth)
        try:
            rows = json.loads(value)
        except Exception:
            return value
        if not rows:
            return "No links found."
        return "\n".join(
            json.dumps({"text": row.get("text", ""), "href": row.get("href", "")},
                       ensure_ascii=False)
            for row in rows
        )

    if name == "browser_get_cookies":
        proc = _agent(["cookies", "--json"], stealth=stealth)
        if proc.returncode != 0:
            raise RuntimeError(_text(proc) or "agent-browser cookies failed")
        raw = _text(proc)
        try:
            payload = json.loads(raw)
        except Exception:
            return raw
        if isinstance(payload, dict):
            cookies = (payload.get("data") or {}).get("cookies", [])
        else:
            cookies = payload
        domain = args.get("domain")
        if domain:
            cookies = [c for c in cookies if str(c.get("domain", "")).find(domain) >= 0]
        if not cookies:
            return "No cookies."
        return "\n".join(_normalize_cookie_line(json.dumps(_cookie_shape(c), ensure_ascii=False))
                         for c in cookies)

    if name == "browser_close":
        proc = _agent(["close"], stealth=stealth)
        return _text(proc)

    raise ValueError("unknown tool: %s" % name)


def _dispatch(req: dict, *, stealth: bool) -> dict | None:
    method = req.get("method")
    req_id = req.get("id")
    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": MCP_PROTOCOL,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "browser4", "version": VERSION},
            },
        }
    if method in ("notifications/initialized", "notifications/cancelled"):
        return None
    if method == "ping":
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}}
    if method != "tools/call":
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {"code": -32601, "message": "Method not found: %s" % method},
        }

    params = req.get("params") or {}
    name = params.get("name")
    args = params.get("arguments") or {}
    try:
        with _LOCK:
            text = _call_tool(name, args, stealth=stealth)
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"content": [{"type": "text", "text": text}]},
        }
    except Exception as exc:  # noqa: BLE001 - MCP reports tool errors as content
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"content": [{"type": "text", "text": "Error: %s" % exc}], "isError": True},
        }


class _McpHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    token: str | None = None
    stealth = False

    def _allowed(self) -> bool:
        if not self.token:
            return True
        return self.headers.get("Authorization", "") == "Bearer " + self.token

    def _send(self, status: int, payload: dict | None) -> None:
        body = b"" if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        if payload is not None:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def do_GET(self) -> None:  # noqa: N802 - BaseHTTPRequestHandler API
        if self.path == "/health":
            self._send(200, {"ok": True, "server": "browser4", "version": VERSION})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self) -> None:  # noqa: N802 - BaseHTTPRequestHandler API
        if self.path != "/mcp":
            self._send(404, {"error": "not found"})
            return
        if not self._allowed():
            self._send(401, {"error": "unauthorized"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            req = json.loads(raw.decode("utf-8"))
        except Exception as exc:  # noqa: BLE001
            self._send(200, {"jsonrpc": "2.0", "id": None,
                             "error": {"code": -32700, "message": "Parse error: %s" % exc}})
            return
        resp = _dispatch(req, stealth=self.stealth)
        if resp is None:
            self._send(202, None)
        else:
            self._send(200, resp)

    def log_message(self, fmt: str, *args) -> None:  # noqa: D401
        return


def cmd_mcp(ns: argparse.Namespace) -> int:
    if ns.http:
        _McpHandler.token = ns.token
        _McpHandler.stealth = ns.stealth
        server = ThreadingHTTPServer((ns.host, ns.port), _McpHandler)
        print("browser4 MCP on http://%s:%d/mcp" % (ns.host, ns.port), file=sys.stderr)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
        return 0
    for line in sys.stdin:
        line = line.lstrip("﻿").strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception as exc:  # noqa: BLE001
            print(json.dumps({"jsonrpc": "2.0", "id": None,
                              "error": {"code": -32700, "message": str(exc)}}), flush=True)
            continue
        resp = _dispatch(req, stealth=ns.stealth)
        if resp is not None:
            print(json.dumps(resp, ensure_ascii=False), flush=True)
    return 0


# ─────────────────────────────────────────────────────────────────────────────
# argparse
# ─────────────────────────────────────────────────────────────────────────────

def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="browser4",
        description="agent-browser + Obscura 0.2.8 four-piece bridge",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("fetch", help="fetch one URL (Obscura --dump shape)")
    p.add_argument("url")
    p.add_argument("--dump", default="markdown",
                   choices=["markdown", "links", "cookies", "text", "html", "assets", "original"])
    p.add_argument("--stealth", action="store_true")
    p.add_argument("--allow-private-network", action="store_true")
    p.add_argument("--timeout", type=int, default=30)
    p.add_argument("--wait", type=float)
    p.add_argument("--user-agent")
    p.add_argument("--selector")
    p.add_argument("--output", "-o")
    p.set_defaults(func=cmd_fetch)

    p = sub.add_parser("scrape", help="fetch many URLs (Obscura JSON summary)")
    p.add_argument("urls", nargs="+")
    p.add_argument("--concurrency", type=int, default=10)
    p.add_argument("--format", default="json", choices=["json"])
    p.add_argument("--eval")
    p.add_argument("--timeout", type=int, default=60)
    p.add_argument("--user-agent")
    p.add_argument("--stealth", action="store_true")
    p.set_defaults(func=cmd_scrape)

    p = sub.add_parser("serve", help="start Obscura CDP server")
    p.add_argument("--port", type=int, default=9222)
    p.add_argument("--workers", type=int)
    p.add_argument("--storage-dir")
    p.add_argument("--stealth", action="store_true")
    p.add_argument("--allow-private-network", action="store_true")
    p.set_defaults(func=cmd_serve)

    p = sub.add_parser("agent", help="pass a command to agent-browser (Obscura engine)")
    p.add_argument("--timeout", type=int, default=180)
    p.add_argument("--allow-private-network", action="store_true")
    p.add_argument("--no-stealth", action="store_true")
    p.add_argument("agent_args", nargs=argparse.REMAINDER)
    p.set_defaults(func=cmd_agent)

    p = sub.add_parser("mcp", help="MCP server (stdio, or --http)")
    p.add_argument("--http", action="store_true")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=8789)
    p.add_argument("--token", default=os.environ.get("BROWSER4_TOKEN", ""))
    p.add_argument("--stealth", action="store_true")
    p.set_defaults(func=cmd_mcp)

    p = sub.add_parser("doctor", help="print binary versions and stealth env")
    p.set_defaults(func=cmd_doctor)
    return parser


def main(argv: list[str] | None = None) -> int:
    ns = build_parser().parse_args(argv)
    try:
        return int(ns.func(ns) or 0)
    except subprocess.TimeoutExpired as exc:
        print("timeout: %s" % exc, file=sys.stderr)
        return 124
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
