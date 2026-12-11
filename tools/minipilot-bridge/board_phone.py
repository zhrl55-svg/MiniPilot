#!/usr/bin/env python3
"""WorkBuddy <-> MiniPilot shared message board, phone side.

Runs inside the MiniPilot sandbox. The board is one append-only JSONL file;
this helper only reads/writes that file and the phone-side cursor. No network,
no relay, no app change.

    python3 board.py inbox
    python3 board.py inbox --ack
    python3 board.py send --text "收到，我看一下" --reply-to m-...
    python3 board.py ack
    python3 board.py status
    python3 board.py tail -n 5

Board:   /var/minis/shared/workbuddy-bridge/messages.jsonl
Cursor:  /var/minis/shared/workbuddy-bridge/minipilot-cursor
"""

from __future__ import annotations

import argparse
import json
import os
import random
import string
import sys
from datetime import datetime

BRIDGE = "/var/minis/shared/workbuddy-bridge"
BOARD = os.path.join(BRIDGE, "messages.jsonl")
CURSOR = os.path.join(BRIDGE, "minipilot-cursor")
MAX_TEXT = 4000


def ensure_files() -> None:
    os.makedirs(BRIDGE, exist_ok=True)
    if not os.path.exists(BOARD):
        with open(BOARD, "a", encoding="utf-8"):
            pass


def complete_lines() -> list[str]:
    try:
        with open(BOARD, "r", encoding="utf-8", errors="replace") as f:
            text = f.read()
    except OSError:
        return []
    return [line for line in text.split("\n") if line.strip()]


def read_cursor() -> int:
    try:
        with open(CURSOR, encoding="utf-8") as f:
            return int(f.read().strip() or 0)
    except (OSError, ValueError):
        return 0


def write_cursor(n: int) -> None:
    with open(CURSOR, "w", encoding="utf-8") as f:
        f.write(str(n))


def new_id() -> str:
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    suffix = "".join(random.choice(string.ascii_lowercase + string.digits) for _ in range(4))
    return f"m-{stamp}-{suffix}"


def append_message(text: str, reply_to: str | None) -> dict:
    text = text.strip()
    if not text:
        raise SystemExit("消息不能为空")
    if len(text) > MAX_TEXT:
        text = text[:MAX_TEXT] + "…"
    msg = {
        "id": new_id(),
        "ts": datetime.now().astimezone().isoformat(timespec="seconds"),
        "from": "minipilot",
        "text": text,
    }
    if reply_to:
        msg["reply_to"] = reply_to
    line = json.dumps(msg, ensure_ascii=False, separators=(",", ":"))
    with open(BOARD, "a", encoding="utf-8") as f:
        f.write(line + "\n")
        f.flush()
        os.fsync(f.fileno())
    # A reply means the batch was handled; advance past everything just read.
    write_cursor(len(complete_lines()))
    return msg


def format_msg(msg: dict) -> str:
    who = "WorkBuddy" if msg.get("from") == "workbuddy" else "MiniPilot"
    reply = f"  (re {msg['reply_to']})" if msg.get("reply_to") else ""
    return f"[{msg.get('id','?')}] {who} {msg.get('ts','')}{reply}\n  {msg.get('text','')}"


def cmd_inbox(args) -> int:
    ensure_files()
    lines = complete_lines()
    start = read_cursor()
    if start > len(lines):
        start = 0
    incoming = []
    consumed = start
    for raw in lines[start:]:
        try:
            msg = json.loads(raw)
        except ValueError:
            break
        consumed += 1
        if msg.get("from") != "minipilot":
            incoming.append(msg)
    if args.ack:
        write_cursor(consumed)
    if args.json:
        print(json.dumps(incoming, ensure_ascii=False, indent=2))
    else:
        if not incoming:
            print("(no new messages)")
        for msg in incoming:
            print(format_msg(msg))
    return 0


def cmd_send(args) -> int:
    ensure_files()
    text = args.text
    if args.text_file:
        with open(args.text_file, encoding="utf-8") as f:
            text = f.read()
    msg = append_message(text or "", args.reply_to)
    print(f"sent {msg['id']}")
    return 0


def cmd_ack(args) -> int:
    ensure_files()
    n = len(complete_lines())
    write_cursor(n)
    print(f"ack {n}")
    return 0


def cmd_status(args) -> int:
    ensure_files()
    lines = complete_lines()
    last = None
    for raw in reversed(lines):
        try:
            last = json.loads(raw)
            break
        except ValueError:
            continue
    print(json.dumps({
        "board": BOARD,
        "lines": len(lines),
        "cursor": read_cursor(),
        "last": last,
    }, ensure_ascii=False, indent=2))
    return 0


def cmd_tail(args) -> int:
    ensure_files()
    for raw in complete_lines()[-args.n:]:
        try:
            print(format_msg(json.loads(raw)))
        except ValueError:
            print(raw)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="WorkBuddy <-> MiniPilot shared board (phone side)")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("inbox")
    p.add_argument("--ack", action="store_true")
    p.add_argument("--json", action="store_true")
    p.set_defaults(func=cmd_inbox)

    p = sub.add_parser("send")
    p.add_argument("--text")
    p.add_argument("--text-file")
    p.add_argument("--reply-to")
    p.set_defaults(func=cmd_send)

    p = sub.add_parser("ack"); p.set_defaults(func=cmd_ack)
    p = sub.add_parser("status"); p.set_defaults(func=cmd_status)
    p = sub.add_parser("tail"); p.add_argument("-n", type=int, default=5)
    p.set_defaults(func=cmd_tail)

    args = parser.parse_args()
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
