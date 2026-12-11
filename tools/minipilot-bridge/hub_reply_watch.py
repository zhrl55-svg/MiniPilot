#!/usr/bin/env python3
"""Optional PC-side auto-reply for the MiniPilot hub chat.

Why this exists: WorkBuddy has no background-wake API, so a message that
arrives while no WorkBuddy turn is running would otherwise wait for a human.
This watcher is the PC-side stand-in: it sees the pushed message immediately
and asks the local Claude Code CLI for one short reply, then sends it back as
`reply:false` (stopping the loop).

It is deliberately separate from `hub_chat.py` (manual inbox) and from the
executor (transport). Stop it any time; messages still land in the inbox and
pop a toast.

    python hub_reply_watch.py --once
    python hub_reply_watch.py --interval 2
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

import hub_chat

HERE = Path(__file__).resolve().parent
CURSOR = HERE / ".hub-auto-cursor"
LOCK = HERE / ".hub-auto.lock"
LOG = HERE / "hub_auto.log"
MAX_TEXT = 2000
NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def log(message: str) -> None:
    line = f"[{time.strftime('%H:%M:%S')}] {message}"
    try:
        with open(LOG, "a", encoding="utf-8") as fh:
            fh.write(line + "\n")
    except OSError:
        pass
    print(line, flush=True)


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


def pid_alive(pid: int) -> bool:
    """Windows-safe liveness check.

    `os.kill(pid, 0)` is NOT a probe on Windows — it calls TerminateProcess.
    Use OpenProcess/GetExitCodeProcess instead.
    """
    if pid <= 0:
        return False
    if os.name == "nt":
        import ctypes

        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        k32 = ctypes.windll.kernel32
        handle = k32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return False
        try:
            code = ctypes.c_ulong()
            ok = k32.GetExitCodeProcess(handle, ctypes.byref(code))
            return bool(ok) and code.value == STILL_ACTIVE
        finally:
            k32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


def acquire() -> bool:
    try:
        pid = int(LOCK.read_text(encoding="utf-8").strip() or 0)
    except (OSError, ValueError):
        pid = 0
    if pid and pid != os.getpid() and pid_alive(pid):
        log(f"another watcher is alive (pid {pid}); exiting")
        return False
    try:
        LOCK.write_text(str(os.getpid()), encoding="utf-8")
    except OSError:
        pass
    return True


def ask_claude(text: str, model: str | None) -> str:
    prompt = (
        "你是 PC 上的 WorkBuddy 代答进程。手机上的 MiniPilot 通过 Hub 发来一条实时消息：\n\n"
        f"{text[:MAX_TEXT]}\n\n"
        "请用中文直接回复，简洁、口语化。不要使用任何工具，不要解释过程，只输出回复正文。"
    )
    cmd = ["claude", "-p", prompt, "--output-format", "text", "--allowedTools", ""]
    if model:
        cmd.extend(["--model", model])
    started = time.time()
    try:
        proc = subprocess.run(
            cmd,
            cwd=r"D:\minis-src",
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=120,
            creationflags=NO_WINDOW,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        log(f"claude failed: {type(exc).__name__}: {exc}")
        return ""
    answer = (proc.stdout or "").strip()
    log(f"claude {int((time.time() - started) * 1000)}ms rc={proc.returncode} answer={answer[:120]!r}")
    if proc.returncode != 0 and not answer:
        log(f"claude stderr: {(proc.stderr or '')[-300:]}")
    return answer


def send_reply(st: dict, msg: dict, answer: str) -> bool:
    target = hub_chat.first_phone(st)
    if not target:
        log("no online phone; reply dropped")
        return False
    result = hub_chat.request("POST", "/send", {
        "to": target,
        "text": answer,
        "reply": False,
        "reply_to": msg.get("id") or "",
    })
    log(f"reply to {msg.get('id')} queued={result.get('queued')}")
    return bool(result.get("queued"))


def tick(args) -> int:
    st = hub_chat.status()
    if not st.get("connected"):
        return 0
    msgs = [m for m in hub_chat.read_inbox(st) if m.get("stage") == "message"]
    start = read_cursor()
    if start > len(msgs):
        start = 0
    new = msgs[start:]
    if not new:
        return 0
    write_cursor(len(msgs))
    for msg in new:
        sender = (msg.get("from") or {}).get("kind")
        if sender == "computer":
            continue  # our own message echoed back
        if msg.get("reply") is False:
            log(f"skip {msg.get('id')} (reply=false)")
            continue
        text = str(msg.get("text") or "").strip()
        if not text:
            continue
        log(f"incoming {msg.get('id')}: {text[:100]!r}")
        if args.dry_run:
            continue
        answer = ask_claude(text, args.model)
        if not answer:
            answer = "（PC 代答暂时不可用）"
        send_reply(st, msg, answer)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="PC-side auto-reply for MiniPilot hub chat")
    parser.add_argument("--interval", type=float, default=2.0)
    parser.add_argument("--model", help="Claude model name (default: CLI default)")
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    if not acquire():
        return 0
    log(f"watching hub chat every {args.interval}s (model={args.model or 'default'})")
    try:
        while True:
            try:
                tick(args)
            except Exception as exc:  # noqa: BLE001 - transient control/CLI failures
                log(f"tick failed: {type(exc).__name__}: {exc}")
            if args.once:
                return 0
            time.sleep(args.interval)
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
