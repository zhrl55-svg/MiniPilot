#!/usr/bin/env python3
"""WorkBuddy <-> MiniPilot shared message board, PC side.

The board is a single append-only JSONL file inside the phone's sandbox:

    /var/minis/shared/workbuddy-bridge/messages.jsonl

Both sides append complete JSON lines and keep their own line-count cursor.
This script reaches the phone through the in-app debug server
(`debug.shellExecute`, loopback via `adb forward`), so it needs the perf/debug
build and a working adb connection. No relay or app change is involved.

Usage:
    python board.py status
    python board.py send "在吗？帮我看下手机电量"
    python board.py inbox            # print + mark read
    python board.py inbox --peek     # print without marking
    python board.py tail -n 10
    python board.py watch --interval 5

Environment:
    MINIPILOT_DEVICE   adb serial to use (otherwise auto-detect)
    ADB                path to adb.exe
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import random
import shutil
import string
import subprocess
import sys
import time
import urllib.request
from datetime import datetime

BOARD = "/var/minis/shared/workbuddy-bridge/messages.jsonl"
CURSOR = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".pc-cursor")
LOCAL_PORT = 5322
PKG = "com.openminis.app.dev"
MAX_TEXT = 4000


def adb_path() -> str:
    return os.environ.get("ADB") or shutil.which("adb") or r"C:\Users\zhrl5\platform-tools\adb.exe"


def run(args: list[str], timeout: int = 30) -> subprocess.CompletedProcess:
    return subprocess.run(
        [adb_path(), *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )


def detect_device() -> str:
    explicit = os.environ.get("MINIPILOT_DEVICE")
    if explicit:
        return explicit
    out = run(["devices"]).stdout
    serials = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    for serial in serials:
        pkgs = run(["-s", serial, "shell", "pm", "list", "packages", PKG]).stdout
        if f"package:{PKG}" in pkgs:
            return serial
    raise SystemExit(
        "找不到装有 %s 的在线设备。先 adb connect，或用 MINIPILOT_DEVICE=<serial> 指定。" % PKG
    )


def remote_port(device: str) -> int:
    out = run(
        ["-s", device, "shell", "cat",
         f"/sdcard/Android/data/{PKG}/files/debug_server_port.txt"]
    ).stdout.strip()
    try:
        return int(out or "5321")
    except ValueError:
        return 5321


def ensure_forward(device: str) -> None:
    port = remote_port(device)
    r = run(["-s", device, "forward", f"tcp:{LOCAL_PORT}", f"tcp:{port}"])
    if r.returncode != 0:
        raise SystemExit(f"adb forward 失败：{r.stderr.strip() or r.stdout.strip()}")


def rpc(device: str, method: str, params: dict | None = None, timeout: int = 20) -> dict:
    ensure_forward(device)
    body = json.dumps(
        {"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}},
        ensure_ascii=False,
    ).encode("utf-8")
    req = urllib.request.Request(
        f"http://127.0.0.1:{LOCAL_PORT}",
        data=body,
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    if "error" in payload:
        raise SystemExit(f"手机调试接口报错：{payload['error']}")
    return payload.get("result") or {}


def shell(device: str, command: str, timeout: int = 30) -> str:
    result = rpc(device, "debug.shellExecute", {"command": command, "timeout": timeout})
    code = result.get("exit_code")
    if code not in (0, None):
        raise SystemExit(f"手机命令失败（exit {code}）：{command}")
    return result.get("output") or ""


def complete_lines(text: str) -> list[str]:
    """Split the board into candidate lines.

    `debug.shellExecute` strips the trailing newline from `cat`, so the last
    line here is often the newest complete message. Callers still validate
    each line with json.loads before consuming it — a mid-append tail is
    ignored rather than accepted.
    """
    return [line for line in text.split("\n") if line.strip()]


def read_board(device: str) -> list[str]:
    return complete_lines(shell(device, f"cat {BOARD} 2>/dev/null || true"))


def read_cursor() -> int:
    try:
        with open(CURSOR, encoding="utf-8") as f:
            return int(f.read().strip() or 0)
    except (OSError, ValueError):
        return 0


def write_cursor(n: int) -> None:
    try:
        with open(CURSOR, "w", encoding="utf-8") as f:
            f.write(str(n))
    except OSError:
        pass


def new_id() -> str:
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    suffix = "".join(random.choice(string.ascii_lowercase + string.digits) for _ in range(4))
    return f"w-{stamp}-{suffix}"


def make_message(text: str, reply_to: str | None = None) -> dict:
    text = text.strip()
    if not text:
        raise SystemExit("消息不能为空")
    if len(text) > MAX_TEXT:
        text = text[:MAX_TEXT] + "…"
    msg = {
        "id": new_id(),
        "ts": datetime.now().astimezone().isoformat(timespec="seconds"),
        "from": "workbuddy",
        "text": text,
    }
    if reply_to:
        msg["reply_to"] = reply_to
    return msg


def append_message(device: str, msg: dict) -> None:
    line = json.dumps(msg, ensure_ascii=False, separators=(",", ":")) + "\n"
    b64 = base64.b64encode(line.encode("utf-8")).decode("ascii")
    shell(device, f"mkdir -p /var/minis/shared/workbuddy-bridge && printf '%s' '{b64}' | base64 -d >> {BOARD}")


def format_msg(msg: dict) -> str:
    who = "我(WorkBuddy)" if msg.get("from") == "workbuddy" else "MiniPilot"
    reply = f"  (re {msg['reply_to']})" if msg.get("reply_to") else ""
    return f"[{msg.get('id','?')}] {who} {msg.get('ts','')}{reply}\n  {msg.get('text','')}"


def cmd_status(device: str, args) -> int:
    lines = read_board(device)
    print(json.dumps({
        "device": device,
        "board": BOARD,
        "lines": len(lines),
        "cursor": read_cursor(),
        "last": json.loads(lines[-1]) if lines else None,
    }, ensure_ascii=False, indent=2))
    return 0


def cmd_send(device: str, args) -> int:
    msg = make_message(args.text, args.reply_to)
    append_message(device, msg)
    print(f"sent {msg['id']}")
    return 0


def cmd_inbox(device: str, args) -> int:
    lines = read_board(device)
    start = read_cursor()
    if start > len(lines):
        start = 0
    incoming = []
    consumed = start
    for raw in lines[start:]:
        try:
            msg = json.loads(raw)
        except ValueError:
            # Mid-append tail: do not consume past it.
            break
        consumed += 1
        if msg.get("from") != "workbuddy":
            incoming.append(msg)
    if not args.peek:
        write_cursor(consumed)
    if args.json:
        print(json.dumps(incoming, ensure_ascii=False, indent=2))
    else:
        if not incoming:
            print("(no new messages)")
        for msg in incoming:
            print(format_msg(msg))
    return 0


def cmd_tail(device: str, args) -> int:
    lines = read_board(device)
    for raw in lines[-args.n:]:
        try:
            print(format_msg(json.loads(raw)))
        except ValueError:
            print(raw)
    return 0


def cmd_watch(device: str, args) -> int:
    print(f"watching {BOARD} every {args.interval}s (Ctrl-C to stop)", file=sys.stderr)
    while True:
        lines = read_board(device)
        start = read_cursor()
        if start > len(lines):
            start = 0
        for raw in lines[start:]:
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            if msg.get("from") != "workbuddy":
                print(format_msg(msg), flush=True)
        write_cursor(len(lines))
        time.sleep(args.interval)


def main() -> int:
    parser = argparse.ArgumentParser(description="WorkBuddy <-> MiniPilot shared board (PC side)")
    parser.add_argument("--device", help="adb serial (default: auto-detect)")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("status"); p.set_defaults(func=cmd_status)
    p = sub.add_parser("send"); p.add_argument("text"); p.add_argument("--reply-to")
    p.set_defaults(func=cmd_send)
    p = sub.add_parser("inbox"); p.add_argument("--peek", action="store_true")
    p.add_argument("--json", action="store_true"); p.set_defaults(func=cmd_inbox)
    p = sub.add_parser("tail"); p.add_argument("-n", type=int, default=10)
    p.set_defaults(func=cmd_tail)
    p = sub.add_parser("watch"); p.add_argument("--interval", type=int, default=5)
    p.set_defaults(func=cmd_watch)

    args = parser.parse_args()
    device = args.device or detect_device()
    try:
        return args.func(device, args)
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
