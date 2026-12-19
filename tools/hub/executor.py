"""Minis hub executor — the computer side of contract ② (phone drives PC).

Speaks nanoMuse Hub 0.31 (docs/specs/hub-contract.md). Declares its actions in
`hello`, answers `call` frames, gates them through policy.Gate, and asks a human
before anything dangerous by relaying an `approval` event back down the call.

    python executor.py --config config.dev.json
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import io
import json
import mimetypes
import os
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
from collections import OrderedDict
from typing import Any

from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

import hubkit
import link
import policy
import receipt as receipt_mod
from hubkit import ActionError, Config, brief, fail, hello_frame, load_config, ok, setup_logging

TAG = "executor"

#: Close codes that mean "do not hammer the relay" (contract C1.5).
REFUSING_CODES = {4001: "bad key", 4002: "bad device"}

#: [T-hub-message-push] Chat messages ride the same socket as calls. The
#: control endpoint lets WorkBuddy send one without opening a second hub
#: connection (two sockets with one key would fight over the device id).
_HERE = os.path.dirname(os.path.abspath(__file__))
CONTROL_TOKEN_PATH = os.path.join(_HERE, "hub_control_token.txt")
INBOX_PATH = os.path.join(_HERE, "pc_inbox.jsonl")
NOTIFY_SCRIPT = os.path.join(_HERE, "notify.py")
CONTROL_PORT = int(os.environ.get("HUB_CONTROL_PORT", "8791"))


def control_token() -> str:
    try:
        with open(CONTROL_TOKEN_PATH, "r", encoding="utf-8") as fh:
            token = fh.read().strip()
        if token:
            return token
    except OSError:
        pass
    token = secrets.token_urlsafe(24)
    try:
        with open(CONTROL_TOKEN_PATH, "w", encoding="utf-8") as fh:
            fh.write(token)
    except OSError:
        pass
    return token


def append_inbox(frame: dict[str, Any]) -> dict[str, Any]:
    sender = frame.get("from") or {}
    body = frame.get("body") or {}
    rec = {
        "ts": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "from": {
            "id": sender.get("id", ""),
            "name": sender.get("name", ""),
            "kind": sender.get("kind", ""),
        },
        "stage": body.get("stage", ""),
        "id": body.get("id", ""),
        "text": body.get("text", ""),
        "reply_to": body.get("reply_to"),
        "reply": body.get("reply"),
        "error": body.get("error"),
    }
    try:
        with open(INBOX_PATH, "a", encoding="utf-8") as fh:
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
    except OSError as exc:
        print(f"inbox write failed: {exc}", file=sys.stderr)
    return rec


def popup(title: str, body: str) -> None:
    if not os.path.exists(NOTIFY_SCRIPT):
        return
    try:
        subprocess.Popen(
            [sys.executable, NOTIFY_SCRIPT, title, body[:240]],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except Exception as exc:  # noqa: BLE001
        print(f"toast failed: {type(exc).__name__}: {exc}", file=sys.stderr)


class Journal:
    """Append-only record of every call (contract C7.4, C9)."""

    def __init__(self, path: str):
        self.path = path
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, exist_ok=True)

    def write(self, **record: Any) -> None:
        record.setdefault("ts", hubkit.now_ms())
        try:
            with open(self.path, "a", encoding="utf-8") as fh:
                fh.write(json.dumps(record, ensure_ascii=False) + "\n")
        except OSError as exc:
            print(f"journal write failed: {exc}", file=sys.stderr)


_MSYS_DRIVE = re.compile(r"^/([A-Za-z])(?:/(.*))?$")


def _normalize_input_path(value: str) -> str:
    """Translate a Git Bash / MSYS drive path (`/d/minis-src/x`) on Windows."""
    v = value.strip()
    if os.name == "nt":
        m = _MSYS_DRIVE.match(v)
        if m:
            drive = m.group(1).upper()
            rest = (m.group(2) or "").replace("/", "\\")
            return f"{drive}:\\{rest}" if rest else f"{drive}:\\"
    return v


def _require_str(args: dict[str, Any], key: str, action: str) -> str:
    """Read a required string argument and name the broken field on error."""
    if key not in args or args.get(key) is None:
        raise ActionError("bad_frame", f"{action} needs args.{key} (expected string, got missing)")
    raw = args.get(key)
    if not isinstance(raw, str):
        raise ActionError(
            "bad_frame",
            f"{action} args.{key} must be a string, got {type(raw).__name__}: {raw!r}"[:240],
        )
    if not raw.strip():
        raise ActionError("bad_frame", f"{action} args.{key} is empty (expected a non-empty string)")
    return raw


def _suspicious_chars(text: str) -> int:
    """Count control/replacement/Latin-extended chars that betray mojibake."""
    return sum(
        1 for ch in text
        if ch == "\ufffd" or ("\u0080" <= ch <= "\u02ff")
    )


def _cjk_chars(text: str) -> int:
    return sum(1 for ch in text if "\u4e00" <= ch <= "\u9fff")


def _decode_line(chunk: bytes) -> str:
    """Decode one line, preferring UTF-8 unless it looks like GBK read as UTF-8."""
    u: str | None = None
    try:
        u = chunk.decode("utf-8")
    except UnicodeDecodeError:
        pass
    if u is not None and (_suspicious_chars(u) == 0 or _cjk_chars(u) > 0):
        return u
    g: str | None = None
    try:
        g = chunk.decode("gb18030")
    except (UnicodeDecodeError, LookupError):
        pass
    if g is not None and _suspicious_chars(g) == 0:
        return g
    if u is not None:
        return u
    if g is not None:
        return g
    return chunk.decode("utf-8", errors="replace")


def _decode(raw: bytes) -> str:
    """Decode process output, tolerating mixed UTF-8 and GBK streams.

    [self-improve 2026-12-19 D] A Git Bash pipeline can emit UTF-8 (bash
    builtins) and GBK (Windows tools) in the same byte stream. The old code
    tried utf-8 for the whole buffer, then gbk for the whole buffer, then
    latin-1 — so one GBK line turned every UTF-8 Chinese line into mojibake.
    Some GBK Chinese byte pairs are also valid UTF-8 (`模式` = C4 A3 CA BD →
    `ģʽ`), so a line that decodes as UTF-8 with suspicious Latin-extended
    chars and no CJK is re-tried as GB18030.
    """
    if not raw:
        return ""
    try:
        whole = raw.decode("utf-8")
        if _suspicious_chars(whole) == 0:
            return whole
    except UnicodeDecodeError:
        pass
    return "".join(_decode_line(chunk) for chunk in raw.splitlines(keepends=True))


def _where(program: str) -> list[str]:
    """Windows `where <program>` as a list of paths (empty when not found)."""
    try:
        out = subprocess.run(
            ["where", program], capture_output=True, timeout=5,
        )
    except (OSError, subprocess.SubprocessError):
        return []
    if out.returncode != 0:
        return []
    return [line.strip() for line in _decode(out.stdout or b"").splitlines() if line.strip()]


#: Git Bash candidates on Windows, in probe order.
#:
#: `where bash` is deliberately not trusted on its own: on this machine it
#: finds `C:\Users\...\AppData\Local\Microsoft\WindowsApps\bash` first — the
#: WSL alias, whose path and quoting rules differ from the shell we mean.
#: Only a path that clearly belongs to a Git/MSYS install is accepted.
_WINDOWS_BASH_CANDIDATES = (
    r"%ProgramFiles%\Git\bin\bash.exe",
    r"%ProgramFiles%\Git\usr\bin\bash.exe",
    r"%ProgramFiles(x86)%\Git\bin\bash.exe",
    r"%LOCALAPPDATA%\Programs\Git\bin\bash.exe",
    r"%LOCALAPPDATA%\Programs\Git\usr\bin\bash.exe",
    r"%LOCALAPPDATA%\hermes\git\bin\bash.exe",
    r"%LOCALAPPDATA%\hermes\git\usr\bin\bash.exe",
    r"%USERPROFILE%\hermes\git\bin\bash.exe",
    r"%USERPROFILE%\hermes\git\usr\bin\bash.exe",
    r"%USERPROFILE%\scoop\apps\git\current\bin\bash.exe",
)


def _windows_bash() -> str:
    """The Git Bash this machine actually has, or "" when it has none."""
    for raw in _WINDOWS_BASH_CANDIDATES:
        candidate = os.path.expandvars(raw)
        if os.path.exists(candidate):
            return candidate
    for candidate in _where("bash"):
        lowered = candidate.lower()
        if "\\git\\" in lowered or "\\msys" in lowered:
            if os.path.exists(candidate):
                return candidate
    return ""


def _shell_program(cfg: Config) -> str:
    """The shell commands actually run under — reported by `info`."""
    program = (cfg.shell or {}).get("program")
    if program:
        return str(program)
    if os.name == "nt":
        return _windows_bash() or "cmd.exe"
    return "/bin/sh"


def _shell_argv(cfg: Config, command: str) -> list[str]:
    program = (cfg.shell or {}).get("program")
    args = (cfg.shell or {}).get("args")
    if program:
        return [program, *(args or ["-lc"]), command]
    if os.name == "nt":
        bash = _windows_bash()
        if bash:
            return [bash, "-lc", command]
        return ["cmd.exe", "/c", command]
    return ["/bin/sh", "-lc", command]


def _capture_screen(cfg: Config) -> dict[str, Any]:
    try:
        from PIL import ImageGrab
    except ImportError as exc:  # pragma: no cover - dependency is optional
        raise ActionError("not_allowed", f"screen capture unavailable: {exc}") from exc
    try:
        image = ImageGrab.grab()
    except Exception as exc:  # noqa: BLE001 - headless or locked session
        raise ActionError("not_allowed", f"screen capture failed: {exc}") from exc

    width, height = image.size
    long_edge = int((cfg.limits or {}).get("screen_long_edge", 1600))
    if max(width, height) > long_edge:
        scale = long_edge / float(max(width, height))
        image = image.resize((max(1, int(width * scale)), max(1, int(height * scale))))

    buffer = io.BytesIO()
    quality = int((cfg.limits or {}).get("screen_jpeg_quality", 80))
    image.convert("RGB").save(buffer, format="JPEG", quality=quality, optimize=True)
    payload = base64.b64encode(buffer.getvalue()).decode("ascii")
    return {"mime": "image/jpeg", "data": payload, "width": image.size[0], "height": image.size[1]}


class Executor:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.gate = policy.Gate(cfg)
        self.journal = Journal(cfg.journal)
        self.log = setup_logging(TAG, debug=False)
        self.ws = None
        self.link: link.DirectLink | None = None
        self.frame_limit = 16 * 1024 * 1024
        self.devices: list[dict[str, Any]] = []
        self._approvals: dict[str, asyncio.Future] = {}
        self._done: OrderedDict[str, dict[str, Any]] = OrderedDict()
        self._inflight = 0
        self._detached: list[subprocess.Popen] = []
        self._stop = asyncio.Event()
        self.last_peer_id: str = ""
        self._control_server: asyncio.AbstractServer | None = None

    # ------------------------------------------------------------------ link
    async def run(self) -> int:
        await self._start_control()
        backoff = 1.0
        while not self._stop.is_set():
            try:
                await self._session()
                backoff = 1.0
            except _Refused as exc:
                self.log.error("relay refused this device: %s", exc)
                return 2
            except ConnectionClosed as exc:
                code = exc.rcvd.code if exc.rcvd else None
                reason = (exc.rcvd.reason if exc.rcvd else "") or ""
                if code in REFUSING_CODES:
                    self.log.error("relay refused: %s (%s) — check api_key / device id", code, reason)
                    return 2
                self.log.warning("disconnected: %s %s", code, reason)
            except OSError as exc:
                self.log.warning("link error: %s", exc)
            except asyncio.CancelledError:
                raise
            finally:
                self._fail_pending("the link went away")
            if self._stop.is_set():
                break
            self.log.info("reconnecting in %.0fs", backoff)
            try:
                await asyncio.wait_for(self._stop.wait(), timeout=backoff)
            except asyncio.TimeoutError:
                pass
            backoff = min(backoff * 2, 60.0)
        return 0

    async def run_listen(self, host: str, port: int) -> int:
        """Act as the endpoint itself — no relay, the phone dials this process.

        All connection rules come from link.DirectLink (the same class the dev
        relay routes through): auth, hello window, frame ceiling, ping/pong,
        duplicate call ids. This method only wires the local handler and keeps
        `self.ws` pointed at the one attached phone, so `_send` works unchanged.
        """
        direct = link.DirectLink(
            key=self.cfg.api_key,
            device=hello_frame(self.cfg)["device"],
            handler=self._handle_call,
            on_attach=self._attach_phone,
            on_detach=self._detach_phone,
            on_event=self._on_direct_event,
            tag=TAG,
            version=f"minis-pchub/{hubkit.PROTO_VERSION}",
        )
        self.link = direct
        await self._start_control()
        async with serve(direct.handler, host, port, max_size=link.SERVER_MAX_FRAME):
            self.log.info(
                "listening on ws://%s:%d/v1/hub — device %s, actions %s",
                host, port, self.cfg.device_id, list(self.cfg.actions) if self.cfg.remote_control else [],
            )
            await asyncio.get_running_loop().create_future()
        return 0

    def _attach_phone(self, peer: link.Peer, socket: Any) -> None:
        self.ws = socket
        self.last_peer_id = peer.device_id
        self.log.info("phone attached: %s (%s)", peer.name, peer.device_id)

    async def _on_direct_event(self, peer: link.Peer, frame: dict[str, Any], raw: str | bytes) -> None:
        """[T-hub-message-push] DirectLink hands events here, not to a relay."""
        self._handle_event(frame)

    def _detach_phone(self, peer: link.Peer, socket: Any) -> None:
        if self.ws is socket:
            self.ws = None
            # Contract C4: an approval nobody can answer is aborted at once,
            # never left as a card on a link that is already gone.
            self._fail_pending("the phone disconnected")
            self.log.info("phone detached: %s", peer.device_id or peer.name)

    async def _session(self) -> None:
        self.log.info("connecting to %s as %s", self.cfg.relay, self.cfg.device_id)
        async with connect(
            self.cfg.relay,
            additional_headers={"Authorization": f"Bearer {self.cfg.api_key}"},
            ping_interval=20,
            ping_timeout=20,
            open_timeout=20,
            max_size=64 * 1024 * 1024,
            # Never route the hub link through an OS proxy: websockets >=15
            # honours HTTPS_PROXY by default, and a local Clash/fake-ip proxy
            # resets TLS to tailnet names (`SSLV3_ALERT_HANDSHAKE_FAILURE`).
            proxy=None,
        ) as ws:
            self.ws = ws
            await ws.send(json.dumps(hello_frame(self.cfg), ensure_ascii=False))
            welcome = json.loads(await asyncio.wait_for(ws.recv(), timeout=15))
            if welcome.get("type") != "welcome":
                raise _Refused(f"expected welcome, got {welcome.get('type')!r}")
            server = welcome.get("server") or {}
            self.frame_limit = int(server.get("frame_limit") or self.frame_limit)
            self.devices = welcome.get("devices") or []
            self.log.info(
                "welcome: id=%s server=%s frame_limit=%s features=%s devices=%s",
                welcome.get("device_id"),
                server.get("version"),
                self.frame_limit,
                server.get("features"),
                [d.get("name") for d in self.devices],
            )
            pinger = asyncio.create_task(self._pinger(), name="app-ping")
            try:
                async for raw in ws:
                    self._on_frame(raw)
            finally:
                pinger.cancel()
                self.ws = None

    async def _pinger(self) -> None:
        """Application-level keepalive (contract C1.4, 25 s)."""
        while True:
            await asyncio.sleep(25)
            await self._send({"type": "ping"})

    async def _send(self, frame: dict[str, Any]) -> None:
        ws = self.ws
        if ws is None:
            return
        try:
            await ws.send(json.dumps(frame, ensure_ascii=False))
        except ConnectionClosed:
            pass

    def _fail_pending(self, why: str) -> None:
        for approval_id, fut in list(self._approvals.items()):
            if not fut.done():
                fut.set_result((False, None, "aborted", {"scope": "once"}))
            self._approvals.pop(approval_id, None)
        self.log.debug("pending approvals aborted: %s", why)

    # ------------------------------------------------------------- chat push
    async def _start_control(self) -> None:
        """Loopback HTTP API for WorkBuddy (127.0.0.1 only).

        GET  /status -> connected, device table, last peer, inbox path
        POST /send   -> {"to":..., "text":..., "reply":true|false}
        """
        if self._control_server is not None:
            return
        control_token()  # materialise the token file even before the first send
        try:
            self._control_server = await asyncio.start_server(
                self._control_client, "127.0.0.1", CONTROL_PORT,
            )
            self.log.info("control API on http://127.0.0.1:%d", CONTROL_PORT)
        except OSError as exc:
            self.log.warning("control API not started: %s", exc)

    async def _control_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        async def reply(code: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            reason = {200: "OK", 202: "Accepted", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found", 503: "Service Unavailable"}.get(code, "OK")
            writer.write(
                f"HTTP/1.1 {code} {reason}\r\n"
                "Content-Type: application/json; charset=utf-8\r\n"
                f"Content-Length: {len(raw)}\r\nConnection: close\r\n\r\n".encode("ascii") + raw
            )
            await writer.drain()

        try:
            line = await asyncio.wait_for(reader.readline(), timeout=5)
            parts = line.decode("latin-1").split()
            if len(parts) < 2:
                await reply(400, {"error": "bad_request"})
                return
            method, path = parts[0], parts[1]
            headers: dict[str, str] = {}
            while True:
                h = await asyncio.wait_for(reader.readline(), timeout=5)
                if h in (b"\r\n", b"\n", b""):
                    break
                k, _, v = h.decode("latin-1").partition(":")
                headers[k.strip().lower()] = v.strip()

            if method == "GET" and path == "/status":
                await reply(200, {
                    "device_id": self.cfg.device_id,
                    "connected": self.ws is not None,
                    "devices": self.devices,
                    "last_peer": self.last_peer_id,
                    "inbox": INBOX_PATH,
                })
                return
            if method != "POST" or path != "/send":
                await reply(404, {"error": "not_found"})
                return
            if headers.get("x-hub-token") != control_token():
                await reply(401, {"error": "bad_token"})
                return
            try:
                length = int(headers.get("content-length") or 0)
            except ValueError:
                length = 0
            if length <= 0 or length > 64 * 1024:
                await reply(400, {"error": "bad_length"})
                return
            data = json.loads((await reader.readexactly(length)).decode("utf-8"))
            to = str(data.get("to") or self.last_peer_id or "").strip()
            text = str(data.get("text") or "").strip()
            if not to or not text:
                await reply(400, {"error": "to_and_text_required"})
                return
            msg_id = str(data.get("id") or f"pc-{int(time.time() * 1000)}")
            body: dict[str, Any] = {
                "stage": "message",
                "id": msg_id,
                "text": text[:8000],
                "reply": bool(data.get("reply", True)),
            }
            if data.get("reply_to"):
                body["reply_to"] = str(data["reply_to"])
            sent = await self._send_event(to, body)
            await reply(202 if sent else 503, {"queued": sent, "id": msg_id})
        except (asyncio.TimeoutError, ValueError, UnicodeDecodeError) as exc:
            try:
                await reply(400, {"error": f"bad_request: {exc}"})
            except Exception:  # noqa: BLE001
                pass
        except Exception as exc:  # noqa: BLE001
            self.log.warning("control request failed: %s", exc)
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:  # noqa: BLE001
                pass

    async def _send_event(self, to: str, body: dict[str, Any]) -> bool:
        if self.ws is None:
            return False
        await self._send({
            "type": "event",
            "to": to,
            # DirectLink has no relay to stamp the sender; the receiver needs
            # it to address the reply. The relay overwrites/keeps the same
            # shape when this runs through a relay instead.
            "from": {
                "id": self.cfg.device_id,
                "name": self.cfg.device_name,
                "kind": "computer",
            },
            "body": body,
        })
        self.log.info("chat message %s -> %s", body.get("id"), to)
        return True

    def _handle_event(self, frame: dict[str, Any]) -> None:
        body = frame.get("body") or {}
        stage = body.get("stage") or ""
        rec = append_inbox(frame)
        if stage == "message":
            text = str(rec.get("text") or "")
            self.log.info("chat message from %s: %r", (rec.get("from") or {}).get("name"), text[:100])
            popup("MiniPilot", text or "(空消息)")
        else:
            self.log.info("event stage=%s from=%s", stage, (frame.get("from") or {}).get("name"))

    # ----------------------------------------------------------------- frames
    def _on_frame(self, raw: str | bytes) -> None:
        if len(raw) > self.frame_limit:
            self.log.warning("dropping oversized inbound frame: %d bytes", len(raw))
            return
        try:
            frame = json.loads(raw)
        except ValueError:
            self.log.warning("bad json from relay")
            return
        if not isinstance(frame, dict):
            return
        kind = frame.get("type")
        if kind == "call":
            asyncio.create_task(self._handle_call(frame))
        elif kind == "devices":
            self.devices = frame.get("devices") or []
            self.log.debug("devices: %s", [d.get("name") for d in self.devices])
        elif kind == "pong":
            pass
        elif kind == "error":
            self.log.warning("relay error: %s %s (id=%s)", frame.get("code"), frame.get("message"), frame.get("id"))
        elif kind == "event":
            self._handle_event(frame)

    # ------------------------------------------------------------------ calls
    async def _handle_call(self, frame: dict[str, Any]) -> None:
        call_id = str(frame.get("id") or "")
        sender = frame.get("from") or {}
        sender_id = str(sender.get("id") or "")
        sender_name = str(sender.get("name") or sender_id or "a device")
        action = str(frame.get("action") or "")
        args = frame.get("args") or {}
        if not isinstance(args, dict):
            args = {}

        if action == "approve":
            await self._on_approve(call_id, sender_id, args)
            return
        if action == "stop":
            await self._on_stop(call_id, sender_id, args)
            return

        if not self.cfg.remote_control:
            await self._send(fail(call_id, "not_allowed", "remote control is off on this device"))
            return

        if call_id in self._done:
            self.log.info("replayed call %s — returning the recorded result", call_id)
            await self._send(self._done[call_id])
            return

        if self._inflight >= self.cfg.max_concurrent_calls:
            await self._send(fail(call_id, "not_allowed", "executor is busy; try again shortly"))
            return

        started = time.time()
        # [H-004] The exact command the executor received, byte for byte. A
        # phone that over-escaped its quotes shows up here as '\\"a b\\"';
        # the repr is what makes the two ends of the wire comparable.
        extra: dict[str, Any] | None = None
        if action == "shell" and args.get("command") is not None:
            extra = {"cmd_repr": repr(str(args.get("command")))}
        decision = self.gate.decide(sender_id, action, args)
        self.log.info(
            "call %s from %s: %s -> %s (%s)",
            call_id, sender_name, action, decision.mode, decision.reason,
        )

        if decision.mode == policy.DENY:
            await self._send(fail(call_id, "not_allowed", f"denied: {decision.reason}"))
            self._record(call_id, sender_id, action, started, "denied", None, decision.reason, extra)
            return

        # [H-002] A waiting approval holds a channel slot too. The approval
        # timeout is 600s now (a banner needs a human to see it), and a batch
        # of unanswered approvals would otherwise pile up without limit:
        # they waited outside the limit and every one of them still counted
        # as "in flight" once it was approved.
        self._inflight += 1
        try:
            if decision.mode == policy.ASK:
                allowed, approver, status, approval = await self._ask(call_id, sender_name, action, args, decision)
                if not allowed:
                    message = "denied by a person" if status == "denied" else f"approval {status}"
                    await self._send(fail(call_id, "not_allowed", message))
                    self._record(call_id, sender_id, action, started, status, None, decision.reason, extra)
                    return
                # One card per action/family, not per call: the same device may
                # repeat it without asking again for grant_s. "always" writes a
                # persistent rule; "session"/"once" only live in memory.
                self.gate.note_approval(
                    sender_id,
                    action,
                    scope=str(approval.get("scope") or "once"),
                    rule_key=approval.get("rule_key"),
                    rule_display=approval.get("rule_display"),
                )

            if action == "shell":
                # [T-hub-working] The phone waits for this result with a
                # 15-minute ceiling (C6) and has nothing to show meanwhile.
                # Tell it the call is running, so the transcript can say
                # "已受理" instead of going quiet. The result that follows
                # is untouched: a working frame is a heartbeat, not an
                # answer.
                await self._send(hubkit.working(call_id))

            body = await self._dispatch(action, args)
            frame_out = ok(call_id, body)
            self._remember(call_id, frame_out)
            await self._send(frame_out)
            self._record(call_id, sender_id, action, started, "ok", body.get("exit_code"), decision.reason, extra)
            self.log.info("call %s done in %.0fms", call_id, (time.time() - started) * 1000)
        except ActionError as exc:
            self._remember(call_id, fail(call_id, exc.code, exc.message))
            await self._send(fail(call_id, exc.code, exc.message))
            self._record(call_id, sender_id, action, started, f"error:{exc.code}", None, exc.message, extra)
            self.log.warning("call %s failed: %s %s", call_id, exc.code, exc.message)
        except Exception as exc:  # noqa: BLE001 - never leave a caller hanging
            self.log.exception("call %s crashed", call_id)
            await self._send(fail(call_id, "not_allowed", f"executor error: {exc}"))
            self._record(call_id, sender_id, action, started, "crash", None, str(exc), extra)
        finally:
            self._inflight -= 1

    # -------------------------------------------------------------- approvals
    async def _ask(
        self,
        call_id: str,
        sender_name: str,
        action: str,
        args: dict[str, Any],
        decision: policy.Decision,
    ) -> tuple[bool, dict[str, Any] | None, str, dict[str, Any]]:
        approval_id = f"ap-{uuid.uuid4().hex[:12]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future = loop.create_future()
        self._approvals[approval_id] = fut

        preview = f"{action} {brief(args)}"
        if action == "mode.set":
            target = str(args.get("mode", "")).strip().lower()
            preview = f"approval mode -> {target}"
            preview_zh = f"切换审批模式 → {target}：{policy.MODE_ZH.get(target, '未知模式')}"
        else:
            grant_hint = ""
            if self.gate.grant_s > 0:
                minutes = max(1, int(self.gate.grant_s // 60))
                grant_hint = f"（允许后 {minutes} 分钟内同类操作不再询问）"
            preview_zh = f"{action}：{brief(args, 160)}{grant_hint}"
        body = {
            "stage": "approval",
            "approval_id": approval_id,
            "preview": preview,
            "preview_zh": preview_zh,
            "risk": decision.risk,
            "reason": decision.reason,
            "app": "hub-executor",
            "task": {"id": call_id, "title": f"remote {action}"},
            "chat": sender_name,
            # C4.4 scopes. Every card offers "always allow this kind" — the
            # phone shows it whenever a rule key is present. mode.set has no
            # `session` scope: "allow once" must stay once for a permission
            # change; only an explicit persistent rule (or by_sender) frees it.
            "scopes": ["once", "always"] if action == "mode.set" else ["once", "session", "always"],
            "rule_key": decision.rule_key or "",
            "rule_display": decision.rule_display or "",
            "timeout": int(self.cfg.approval_timeout_s),
            "device": self.cfg.device_name,
            "any_device": True,
        }
        self.log.info("asking %s for approval: %s", sender_name, preview)
        await self._send({"type": "event", "id": call_id, "body": body})

        approval: dict[str, Any] = {"scope": "once", "rule_key": decision.rule_key, "rule_display": decision.rule_display}
        try:
            allowed, approver, status, answered = await asyncio.wait_for(fut, timeout=self.cfg.approval_timeout_s)
            approval.update(answered)
        except asyncio.TimeoutError:
            allowed, approver, status = False, None, "timeout"
        finally:
            self._approvals.pop(approval_id, None)

        result_body: dict[str, Any] = {
            "stage": "approval_result",
            "approval_id": approval_id,
            "status": status,
            "scope": approval.get("scope", "once"),
        }
        if approver:
            result_body["by"] = approver
        await self._send({"type": "event", "id": call_id, "body": result_body})
        self.log.info(
            "approval %s -> %s%s scope=%s", approval_id, status,
            f" by {approver}" if approver else "", approval.get("scope", "once"),
        )
        return allowed, approver, status, approval

    async def _on_approve(self, call_id: str, sender_id: str, args: dict[str, Any]) -> None:
        approval_id = str(args.get("approval_id") or "")
        allow = bool(args.get("allow"))
        fut = self._approvals.get(approval_id)
        if fut is None or fut.done():
            await self._send(fail(call_id, "unknown_call", "no such pending approval"))
            return
        fut.set_result((
            allow,
            {"id": sender_id},
            "allowed" if allow else "denied",
            {
                "scope": str(args.get("scope") or "once"),
                "rule_key": str(args.get("rule_key") or ""),
                "rule_display": str(args.get("rule_display") or ""),
            },
        ))
        await self._send(ok(call_id, {"approval_id": approval_id, "resolved": True}))

    async def _on_stop(self, call_id: str, sender_id: str, args: dict[str, Any]) -> None:
        # Contract C6.1: a stop never kills a command that already started —
        # killing a half-done `rm` is worse than letting it finish.
        await self._send(ok(call_id, {"stopped": False}))

    # --------------------------------------------------------------- dispatch
    async def _dispatch(self, action: str, args: dict[str, Any]) -> dict[str, Any]:
        handler = getattr(self, f"_do_{action.replace('.', '_')}", None)
        if handler is None:
            raise ActionError("not_allowed", f"{action!r} is not implemented by this executor")
        return await handler(args)

    def _path(self, value: str | None, default: str = ".") -> str:
        # [self-improve 2026-12-09-7b3e2e64-4 / 2026-12-03-42c5e399-04]
        # Git Bash paths like `/d/minis-src/...` were joined onto the root as
        # `D:\\d\\minis-src\\...` (an extra `d`) and refused. Translate an
        # MSYS drive path to its Windows form first.
        raw = _normalize_input_path(value or default)
        if os.path.isabs(raw) or (os.name == "nt" and len(raw) >= 2 and raw[1] == ":"):
            candidate = os.path.abspath(raw)
        else:
            candidate = os.path.abspath(os.path.join(self.cfg.root, raw))
        # `device.roots` is an allow-list of EXTRA places files may live;
        # `device.root` always stays allowed. The check is "inside any of
        # them", never "inside all of them".
        roots = (self.cfg.root,) + tuple(self.cfg.roots)
        if not any(policy.path_is_inside(root, candidate) for root in roots):
            raise ActionError(
                "not_allowed",
                f"path is outside this executor's root: {candidate} "
                f"(allowed roots: {', '.join(roots)})",
            )
        return candidate

    async def _do_info(self, args: dict[str, Any]) -> dict[str, Any]:
        return {
            "os": f"{sys.platform} {os.uname().release if hasattr(os, 'uname') else ''}".strip(),
            "host": os.environ.get("COMPUTERNAME") or os.environ.get("HOSTNAME") or "unknown",
            "home": os.path.expanduser("~"),
            "root": self.cfg.root,
            "roots": list(self.cfg.roots) or [self.cfg.root],
            "shell_program": _shell_program(self.cfg),
            "cwd": self.cfg.root,
            "python": sys.version.split()[0],
            "device": self.cfg.device_id,
            "actions": list(self.cfg.actions),
            "mode": self.gate.current_mode(),
            "modes": list(policy.RUNTIME_MODES),
            "allow_rules": self.gate.rules(),
        }

    async def _do_mode_set(self, args: dict[str, Any]) -> dict[str, Any]:
        target = _require_str(args, "mode", "mode.set").strip().lower()
        if target not in policy.RUNTIME_MODES:
            raise ActionError("bad_frame", f"mode must be one of {', '.join(policy.RUNTIME_MODES)}")
        previous = self.gate.current_mode()
        self.gate.set_mode(target)
        self.log.info("approval mode %s -> %s", previous, target)
        return {"mode": target, "previous": previous, "file": self.gate.mode_file}

    async def _do_rules_list(self, args: dict[str, Any]) -> dict[str, Any]:
        return {"rules": self.gate.rules(), "file": self.gate.allow_file}

    async def _do_rules_remove(self, args: dict[str, Any]) -> dict[str, Any]:
        key = _require_str(args, "key", "rules.remove").strip()
        self.gate.remove_rule(key)
        return {"key": key, "removed": True}

    async def _do_rules_clear(self, args: dict[str, Any]) -> dict[str, Any]:
        self.gate.clear_rules()
        return {"cleared": True}

    async def _do_shell(self, args: dict[str, Any]) -> dict[str, Any]:
        command = _require_str(args, "command", "shell")
        cwd = self._path(str(args.get("cwd") or "."))
        if not os.path.isdir(cwd):
            raise ActionError("bad_frame", f"cwd does not exist: {cwd}")
        if bool(args.get("detach")):
            return self._detach_shell(command, cwd)
        timeout_s = min(float(args.get("timeout_ms") or self.cfg.shell_timeout_s * 1000) / 1000.0, 300.0)
        argv = _shell_argv(self.cfg, command)
        self.log.info("shell command: %r", command)

        flags = 0
        if os.name == "nt":
            flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        started = time.time()
        proc = await asyncio.create_subprocess_exec(
            *argv,
            cwd=cwd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            creationflags=flags,
        )
        try:
            out, err = await asyncio.wait_for(proc.communicate(), timeout=timeout_s)
            timed_out = False
        except asyncio.TimeoutError:
            timed_out = True
            if (self.cfg.shell or {}).get("kill_on_timeout", True):
                with_suppress = getattr(proc, "kill", None)
                try:
                    if with_suppress:
                        with_suppress()
                except ProcessLookupError:
                    pass
            try:
                out, err = await asyncio.wait_for(proc.communicate(), timeout=5)
            except asyncio.TimeoutError:
                out, err = b"", b""
                self.log.warning("shell process survived kill; abandoning pipes")
            if os.name == "nt":
                try:
                    proc.terminate()
                except ProcessLookupError:
                    pass

        stdout = _decode(out)
        stderr = _decode(err)
        truncated = False
        if len(stdout) > self.cfg.out_max:
            stdout = stdout[: self.cfg.out_max]
            truncated = True
        if len(stderr) > self.cfg.out_max:
            stderr = stderr[: self.cfg.out_max]
            truncated = True
        body: dict[str, Any] = {
            "exit_code": proc.returncode,
            "stdout": stdout,
            "stderr": stderr,
            "duration_ms": int((time.time() - started) * 1000),
        }
        if truncated:
            body["truncated"] = True
        if timed_out:
            body["timed_out"] = True
        return body

    def _detach_shell(self, command: str, cwd: str) -> dict[str, Any]:
        """Start a long-lived process and return immediately.

        A background service inherits the pipes of the shell that started it,
        so `communicate()` waits for an EOF that never arrives while the
        service is alive: the call times out even though the service is up
        and healthy. A detached call gives the child its own console and no
        pipes at all, so the executor never waits on it — it hands back the
        pid and moves on.
        """
        argv = _shell_argv(self.cfg, command)
        flags = 0
        if os.name == "nt":
            flags = (
                getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
                | getattr(subprocess, "DETACHED_PROCESS", 0)
            )
        started = time.time()
        proc = subprocess.Popen(
            argv,
            cwd=cwd,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=flags,
            start_new_session=(os.name != "nt"),
        )
        self._detached.append(proc)
        self._reap_detached()
        self.log.info("detached pid=%s: %r", proc.pid, command)
        return {
            "pid": proc.pid,
            "detached": True,
            "command": command,
            "cwd": cwd,
            "duration_ms": int((time.time() - started) * 1000),
        }

    def _reap_detached(self) -> None:
        """Drop finished detached children so they do not pile up as zombies."""
        alive = []
        for proc in self._detached:
            if proc.poll() is None:
                alive.append(proc)
        self._detached = alive

    async def _do_files(self, args: dict[str, Any]) -> dict[str, Any]:
        target = self._path(str(args.get("path") or "."))
        if os.path.isfile(target):
            raise ActionError("bad_frame", f"not a directory: {target}")
        if not os.path.isdir(target):
            raise ActionError("bad_frame", f"no such directory: {target}")
        limit = int(args.get("limit") or 200)
        entries: list[dict[str, Any]] = []
        total = 0
        with os.scandir(target) as it:
            for entry in it:
                total += 1
                if len(entries) >= limit:
                    continue
                try:
                    stat = entry.stat(follow_symlinks=False)
                    size = stat.st_size
                    mtime = int(stat.st_mtime)
                except OSError:
                    size, mtime = 0, 0
                kind = "dir" if entry.is_dir(follow_symlinks=False) else "link" if entry.is_symlink() else "file"
                entries.append({"name": entry.name, "kind": kind, "size": size, "mtime": mtime})
        entries.sort(key=lambda e: (e["kind"] != "dir", e["name"].lower()))
        body: dict[str, Any] = {"path": target, "entries": entries}
        if total > len(entries):
            body["truncated"] = True
            body["total"] = total
        return body

    async def _do_file_get(self, args: dict[str, Any]) -> dict[str, Any]:
        target = self._path(_require_str(args, "path", "file.get"))
        if not os.path.isfile(target):
            raise ActionError("bad_frame", f"no such file: {target}")
        size = os.path.getsize(target)
        if size > self.cfg.file_max:
            raise ActionError("too_large", f"{size} bytes exceeds the {self.cfg.file_max} byte limit; fetch in chunks")
        offset = max(0, int(args.get("offset") or 0))
        length = int(args.get("length") or 0) or (size - offset)
        with open(target, "rb") as fh:
            fh.seek(offset)
            chunk = fh.read(length)
        eof = offset + len(chunk) >= size
        mime = mimetypes.guess_type(target)[0] or "application/octet-stream"
        return {
            "path": target,
            "mime": mime,
            "size": size,
            "offset": offset,
            "data": base64.b64encode(chunk).decode("ascii"),
            "eof": eof,
        }

    async def _do_file_put(self, args: dict[str, Any]) -> dict[str, Any]:
        target = self._path(_require_str(args, "path", "file.put"))
        raw = args.get("data")
        if not isinstance(raw, str):
            raise ActionError(
                "bad_frame",
                f"file.put args.data must be a base64 string, got {type(raw).__name__}",
            )
        try:
            blob = base64.b64decode(raw, validate=True)
        except Exception as exc:  # noqa: BLE001
            raise ActionError("bad_frame", f"data is not valid base64: {exc}") from exc
        if len(blob) > self.cfg.file_max:
            raise ActionError("too_large", f"{len(blob)} bytes exceeds the {self.cfg.file_max} byte limit")
        digest = hashlib.sha256(blob).hexdigest()
        if os.path.exists(target) and os.path.getsize(target) == len(blob):
            with open(target, "rb") as fh:
                if hashlib.sha256(fh.read()).hexdigest() == digest:
                    return {"path": target, "size": len(blob), "sha256": digest, "unchanged": True}
        os.makedirs(os.path.dirname(target) or ".", exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=os.path.dirname(target) or ".", prefix=".hub-put-")
        try:
            with os.fdopen(fd, "wb") as fh:
                fh.write(blob)
            os.replace(tmp, target)
        except Exception:
            if os.path.exists(tmp):
                os.unlink(tmp)
            raise
        return {"path": target, "size": len(blob), "sha256": digest}

    async def _do_screen(self, args: dict[str, Any]) -> dict[str, Any]:
        return await asyncio.get_running_loop().run_in_executor(None, _capture_screen, self.cfg)

    async def _do_notify(self, args: dict[str, Any]) -> dict[str, Any]:
        title = str(args.get("title") or "minis")
        text = str(args.get("body") or "")
        # [T-hub-receipt] A notify may carry a machine-readable handover.
        # The text still pops on the desktop exactly as before; the object is
        # stored where a program can read it, and an invalid one is refused
        # instead of being stored half-valid.
        stored: dict[str, Any] | None = None
        if args.get("receipt") is not None:
            problems = receipt_mod.validate(args.get("receipt"))
            if problems:
                raise ActionError(
                    "bad_frame",
                    "notify receipt is invalid: " + "; ".join(problems),
                )
            stored = args["receipt"]
        self.log.info("notify: %s — %s", title, text)
        body: dict[str, Any] = {}
        if stored is not None:
            receipt_mod.append_line(self.cfg.receipts, stored)
            self.log.info("receipt stored: %s", self.cfg.receipts)
            body["receipt"] = stored
        hook = (self.cfg.shell or {}).get("notify_command")
        if hook:
            await self._do_shell({"command": f"{hook} {shlex.quote(title)} {shlex.quote(text)}"})
            body["delivered"] = True
            return body
        body["delivered"] = False
        body["reason"] = "no notify_command configured"
        return body

    # ---------------------------------------------------------------- helpers
    def _remember(self, call_id: str, frame: dict[str, Any]) -> None:
        self._done[call_id] = frame
        while len(self._done) > 500:
            self._done.popitem(last=False)

    def _record(
        self,
        call_id: str,
        sender: str,
        action: str,
        started: float,
        status: str,
        exit_code,
        note: str,
        extra: dict[str, Any] | None = None,
    ) -> None:
        self.journal.write(
            call=call_id,
            sender=sender,
            action=action,
            status=status,
            exit_code=exit_code,
            duration_ms=int((time.time() - started) * 1000),
            note=note,
            **(extra or {}),
        )


class _Refused(Exception):
    pass


async def main() -> int:
    parser = argparse.ArgumentParser(description="Minis hub executor (computer side)")
    parser.add_argument("--config", default="config.json")
    parser.add_argument(
        "--listen",
        metavar="HOST:PORT",
        default="",
        help="serve this device directly instead of connecting to a relay (e.g. 127.0.0.1:8790)",
    )
    parser.add_argument("--debug", action="store_true")
    args = parser.parse_args()

    cfg = load_config(args.config)
    if args.debug:
        import logging

        logging.getLogger(TAG).setLevel(logging.DEBUG)
    os.makedirs(cfg.root, exist_ok=True)
    executor = Executor(cfg)
    try:
        if args.listen:
            host, _, port_text = args.listen.rpartition(":")
            try:
                port = int(port_text)
            except ValueError:
                raise SystemExit(f"--listen needs HOST:PORT, got {args.listen!r}")
            if not cfg.api_key:
                raise SystemExit("config: `api_key` is empty — listening needs a key to authenticate the phone")
            return await executor.run_listen(host or "127.0.0.1", port)
        if not cfg.relay:
            raise SystemExit("config: `relay` is empty — add one, or run with --listen HOST:PORT")
        return await executor.run()
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
