#!/usr/bin/env python3
"""WorkBuddy <-> MiniPilot real-time chat over the hub (PC side).

The executor (C:\\Users\\zhrl5\\hub\\hub_executor.py) owns the only hub socket
for pc-asus. It exposes a loopback control API:

    GET  http://127.0.0.1:8791/status
    POST http://127.0.0.1:8791/send   X-Hub-Token: <token>
         {"to":"phone-…","text":"…","reply":true}

Inbound `event{stage:"message"}` frames are appended to
``C:\\Users\\zhrl5\\hub\\pc_inbox.jsonl`` and popped as a Windows toast.

Usage:
    python hub_chat.py status
    python hub_chat.py send "在吗"
    python hub_chat.py send --no-reply "收到，不用回"
    python hub_chat.py inbox
    python hub_chat.py watch --interval 2
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.request
from pathlib import Path

HUB_DIR = Path(os.environ.get("MINIPILOT_HUB_DIR", r"D:\minis-src\tools\hub"))
TOKEN_PATH = HUB_DIR / "hub_control_token.txt"
CONTROL = os.environ.get("MINIPILOT_HUB_CONTROL", "http://127.0.0.1:8791")
CURSOR = Path(__file__).resolve().parent / ".hub-chat-cursor"


def token() -> str:
    try:
        value = TOKEN_PATH.read_text(encoding="utf-8").strip()
    except OSError:
        raise SystemExit(f"找不到控制 token：{TOKEN_PATH}（执行器还没启动？）")
    if not value:
        raise SystemExit(f"控制 token 为空：{TOKEN_PATH}")
    return value


def request(method: str, path: str, payload: dict | None = None, timeout: int = 10) -> dict:
    data = None
    headers = {"X-Hub-Token": token()}
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(CONTROL + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", "replace")
        raise SystemExit(f"控制接口 {exc.code}: {body}")
    except OSError as exc:
        raise SystemExit(f"控制接口不可达：{exc}")


def status() -> dict:
    return request("GET", "/status")


def first_phone(st: dict) -> str:
    for device in st.get("devices") or []:
        if device.get("kind") == "phone" and device.get("online"):
            return str(device.get("id") or "")
    for device in st.get("devices") or []:
        if device.get("kind") == "phone":
            return str(device.get("id") or "")
    # Direct mode: the endpoint has one attached peer and no device table.
    return str(st.get("last_peer") or "")


def cmd_status(args) -> int:
    print(json.dumps(status(), ensure_ascii=False, indent=2))
    return 0


def cmd_send(args) -> int:
    st = status()
    target = args.to or first_phone(st)
    if not target:
        raise SystemExit("没有在线的手机设备；先确认 MiniPilot 的 hub 已连接")
    result = request("POST", "/send", {
        "to": target,
        "text": args.text,
        "reply": not args.no_reply,
    })
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result.get("queued") else 1


def read_cursor() -> int:
    try:
        return int(CURSOR.read_text(encoding="utf-8").strip() or 0)
    except (OSError, ValueError):
        return 0


def write_cursor(n: int) -> None:
    try:
        CURSOR.write_text(str(n), encoding="utf-8")
    except OSError:
        pass


def read_inbox(st: dict) -> list[dict]:
    path = Path(st.get("inbox") or "")
    if not path.is_file():
        return []
    out = []
    with open(path, encoding="utf-8", errors="replace") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                out.append(json.loads(line))
            except ValueError:
                continue
    return out


def format_msg(msg: dict) -> str:
    who = (msg.get("from") or {}).get("name") or (msg.get("from") or {}).get("id") or "?"
    reply = f"  (re {msg['reply_to']})" if msg.get("reply_to") else ""
    err = f"  [error: {msg['error']}]" if msg.get("error") else ""
    return f"[{msg.get('id') or '?'}] {who} {msg.get('ts','')}{reply}{err}\n  {msg.get('text','')}"


def cmd_inbox(args) -> int:
    st = status()
    msgs = [m for m in read_inbox(st) if m.get("stage") == "message"]
    start = read_cursor()
    if start > len(msgs):
        start = 0
    incoming = [m for m in msgs[start:] if (m.get("from") or {}).get("kind") != "computer"]
    if not args.peek:
        write_cursor(len(msgs))
    if args.json:
        print(json.dumps(incoming, ensure_ascii=False, indent=2))
    else:
        if not incoming:
            print("(no new messages)")
        for msg in incoming:
            print(format_msg(msg))
    return 0


def cmd_watch(args) -> int:
    while True:
        st = status()
        msgs = [m for m in read_inbox(st) if m.get("stage") == "message"]
        start = read_cursor()
        if start > len(msgs):
            start = 0
        for msg in msgs[start:]:
            if (msg.get("from") or {}).get("kind") != "computer":
                print(format_msg(msg), flush=True)
        write_cursor(len(msgs))
        time.sleep(args.interval)


def main() -> int:
    parser = argparse.ArgumentParser(description="WorkBuddy <-> MiniPilot hub chat (PC side)")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("status"); p.set_defaults(func=cmd_status)
    p = sub.add_parser("send")
    p.add_argument("text")
    p.add_argument("--to", help="device id (default: first online phone)")
    p.add_argument("--no-reply", action="store_true")
    p.set_defaults(func=cmd_send)
    p = sub.add_parser("inbox")
    p.add_argument("--peek", action="store_true")
    p.add_argument("--json", action="store_true")
    p.set_defaults(func=cmd_inbox)
    p = sub.add_parser("watch"); p.add_argument("--interval", type=float, default=2.0)
    p.set_defaults(func=cmd_watch)

    args = parser.parse_args()
    try:
        return args.func(args)
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
