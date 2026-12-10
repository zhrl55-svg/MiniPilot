"""Execution-side gate: who may run what on this computer (contract C4.1, C3.0).

The decision key is the *remote device id*, not a local session: a remote call
belongs to no local conversation, so reusing session-scoped permissions would
grant the wrong thing to the wrong caller.
"""

from __future__ import annotations

import json
import os
import re
import tempfile
import time
from dataclasses import dataclass
from typing import Any

BYPASS = "bypass"
ASK = "ask"
DENY = "deny"

#: Approval modes, in the spirit of Claude Code's permission modes. The
#: running mode is how much a person has decided to trust the caller *now*;
#: `by_sender` trust and per-action policy stay above it.
#:
#: - ask   : every call outside explicit policy bypass asks, read-only included.
#: - smart : read-only shell runs free; one approval covers the same action for
#:           approval_grant_s; destructive commands still ask.
#: - auto  : everything except destructive commands runs free.
#:
#: "Destructive" is the red line in every mode: shell commands that delete,
#: format or shut down. The one exception is a single rm/Remove-Item aimed at a
#: known temp/build scope (`build/`, `.tmp-build/`, `/tmp/minis-*`, …): auto
#: mode frees it, and a person may add a `cleanup:<scope>` rule from the card.
#: Money-like intents (payment / transfer / checkout words in a shell command)
#: also ask; an approval grant or an "always allow" rule never covers money.
#: `file.put` keeps its existing action policy in auto mode (ask by default) so
#: a remote write still needs a person.
#:
#: There is deliberately no runtime "trust everything" mode: full trust is a
#: config decision (by_sender) a person edits on the PC, not something the
#: remote caller can switch itself into.
MODE_ASK = "ask"
MODE_SMART = "smart"
MODE_AUTO = "auto"
RUNTIME_MODES = (MODE_ASK, MODE_SMART, MODE_AUTO)

MODE_ZH = {
    MODE_ASK: "每一步都询问（只读命令也询问）",
    MODE_SMART: "只读命令直放，其余询问；允许一次管同类 10 分钟",
    MODE_AUTO: "除危险删除/关机（安全清理目录除外）、资金操作、文件写入外全部直放",
}

#: Actions that are safe to answer without a person (or are protocol replies).
#: All other actions — including rules.* lookups from an untrusted device — ask.
SAFE_AUTO_ACTIONS = {"info", "files", "file.get", "notify", "approve", "stop"}

#: Actions whose risk a checker can actually judge from their text.
RISK = {
    "info": "low",
    "files": "low",
    "file.get": "medium",
    "file.put": "high",
    "shell": "high",
    "screen": "medium",
    "notify": "low",
    "approve": "low",
    "stop": "low",
}

#: First tokens of a command that only reads. Anything not here is a write.
#: Deliberately narrow: `awk`, `sed`, `find`, `git`, `python`, `node` all have a
#: documented path to writing or executing, so they are not "read-only".
SAFE_COMMANDS = {
    "ls", "ll", "dir", "cat", "head", "tail", "less", "more", "wc", "file",
    "pwd", "whoami", "id", "hostname", "uname", "date", "df", "du", "free",
    "ps", "tasklist", "env", "printenv", "which", "whereis", "type",
    "echo", "stat", "grep", "rg", "sort", "uniq", "cut", "tree", "uptime",
    "nvidia-smi", "systeminfo", "ver",
}

#: Sub-commands that write even though the binary is in SAFE_COMMANDS.
WRITE_SUBCOMMANDS: dict[str, set[str]] = {}

#: A shell metacharacter that can turn a read into a write or reach outside.
UNSAFE_TOKENS = (">", "<", "`", "$(", "${", "&&", "||", ";", "&", "\n")

#: Commands that destroy data even when they "look simple". An approval grant
#: never covers these: they ask every time. Narrow on purpose — a false
#: positive is one extra card, a false negative is unapproved data loss.
_DESTRUCTIVE = re.compile(
    r"\b(rm|rmdir|rd|del|erase|format|mkfs|dd|shutdown|reboot|poweroff|"
    r"diskpart|takeown|bcdedit|reg\s+delete)\b",
    re.IGNORECASE,
)


def shell_is_destructive(command: str) -> bool:
    return bool(_DESTRUCTIVE.search(command or ""))


_SAFE_CLEANUP_ROOTS = ("build", "dist", ".tmp-build", ".tmp", "tmp", "node_modules", "reports/tmp")


def _safe_cleanup_path(raw: str) -> str | None:
    """Normalize one cleanup target, or None when it is not a known temp/build path."""
    path = (raw or "").strip()
    if not path:
        return None
    if any(ch in path for ch in ('"', "'", "`", "$", "~")):
        return None
    path = path.replace("\\", "/").rstrip("/")
    while path.startswith("./"):
        path = path[2:]
    if not path or path == ".":
        return None
    parts = path.split("/")
    if any(part == ".." for part in parts):
        return None
    if any(part == "" for part in parts[1:]):
        return None
    star = path.find("*")
    if star >= 0 and (star != len(path) - 1 or path.count("*") != 1):
        return None
    for root in _SAFE_CLEANUP_ROOTS:
        if path == root or path.startswith(root + "/"):
            return root
    for prefix in ("/tmp/minis-", "/data/local/tmp/minis-"):
        if path.startswith(prefix) and len(path) > len(prefix):
            return path
    return None


def _safe_rm_scope(args: list[str]) -> str | None:
    i = 0
    while i < len(args):
        arg = args[i]
        if arg == "--":
            i += 1
            break
        if not arg.startswith("-"):
            break
        if not re.fullmatch(r"(?:-[rRf]+|--recursive|--force)", arg):
            return None
        i += 1
    if i >= len(args) or len(args) - i != 1:
        return None
    return _safe_cleanup_path(args[i])


def _safe_remove_item_scope(args: list[str]) -> str | None:
    path: str | None = None
    i = 0
    while i < len(args):
        arg = args[i]
        low = arg.lower()
        if low in ("-recurse", "-force"):
            i += 1
        elif low in ("-path", "-literalpath"):
            if i + 1 >= len(args) or path is not None:
                return None
            path = args[i + 1]
            i += 2
        elif arg.startswith("-"):
            return None
        else:
            if path is not None:
                return None
            path = arg
            i += 1
    return _safe_cleanup_path(path) if path else None


def safe_cleanup_scope(command: str) -> str | None:
    """Scope of a single rm/Remove-Item aimed at a known temp/build dir.

    This is the one exception to the destructive red line, and it stays narrow:
    a single command, a single path, no shell metacharacters, no `..`, no
    external absolute paths except `/tmp/minis-*`.
    """
    text = (command or "").strip()
    if not text or any(token in text for token in UNSAFE_TOKENS):
        return None
    tokens = text.split()
    while tokens and re.match(r"^[A-Za-z_]\w*=.*$", tokens[0]):
        tokens = tokens[1:]
    if not tokens:
        return None
    head = tokens[0].replace("\\", "/").rsplit("/", 1)[-1].lower()
    rest = tokens[1:]
    if head == "rm":
        return _safe_rm_scope(rest)
    if head in ("remove-item", "remove-item.exe"):
        return _safe_remove_item_scope(rest)
    return None


def shell_is_safe_cleanup(command: str) -> bool:
    return safe_cleanup_scope(command) is not None


#: A money action cannot be judged from a shell command's text alone, but the
#: words are a strong enough signal that letting one through auto mode would be
#: irresponsible. False positives cost one extra card.
_MONEY = re.compile(
    r"支付|付款|转账|下单|收款|余额|\bpay\b|\btransfer\b|\bcheckout\b|[¥￥]",
    re.IGNORECASE,
)

#: Multiplexers whose subcommand changes what the family means. Mirrors
#: ApprovalPolicy.commandFamily() on the phone.
_MULTIPLEXERS = {
    "pm", "am", "cmd", "svc", "settings", "git", "docker", "kubectl",
    "npm", "pnpm", "yarn", "pip", "pip3", "gradle", "cargo", "go",
    "systemctl", "service", "ssh",
}


def command_family(command: str) -> str | None:
    """The family an "always allow" rule covers: first word (+ subcommand).

    `adb -s SERIAL shell dumpsys x` and `adb shell dumpsys y` are the same
    family; `git push` and `git status` are not. Flags and option values are
    skipped, so a rule is stable under parameter changes. Lowercased and
    capped so it is safe to persist and show on a card.
    """
    words = (command or "").split()
    while words and re.match(r"^[A-Za-z_]\w*=.*$", words[0]):
        words = words[1:]
    if not words:
        return None
    head = words[0].replace("\\", "/").rsplit("/", 1)[-1]
    rest = words[1:]
    if head.lower() == "adb":
        try:
            shell_at = rest.index("shell")
        except ValueError:
            i = 0
            while i < len(rest) and rest[i].startswith("-"):
                i += 1 if rest[i].lower() in {"-d", "-e", "-a", "-t"} else 2
            parts = ["adb"] + rest[i:i + 1]
        else:
            parts = ["adb", "shell"] + rest[shell_at + 1:shell_at + 2]
    elif head.lower() in _MULTIPLEXERS:
        parts = [head] + rest[:1]
    else:
        parts = [head]
    parts = [p for p in parts if p and not p.startswith("-")]
    return " ".join(parts).lower()[:80] or None


#: Actions with one fixed identity: the whole action is the family, because
#: it either takes no arguments or all of its arguments are the same kind of
#: decision. Every action that can raise a card must appear here or in
#: rule_key()'s per-argument cases — a card with no rule key would have to
#: hide its "always allow" option, which is exactly the bug this table fixes.
_FIXED_RULES: dict[str, tuple[str, str]] = {
    "info": ("tool:info", "查看设备信息"),
    "files": ("tool:files", "浏览目录"),
    "notify": ("tool:notify", "发送通知"),
    "screen": ("screen:capture", "screen capture"),
    # A person may still decide to stop being asked about switching the
    # approval mode; the card offers it, the stored rule is per sender.
    "mode.set": ("mode:set", "切换审批模式"),
    "rules.list": ("rules:list", "查看免审批规则"),
    "rules.remove": ("rules:remove", "删除免审批规则"),
    "rules.clear": ("rules:clear", "清空免审批规则"),
}


def rule_key(action: str, args: dict[str, Any]) -> tuple[str, str] | None:
    """(key, display) of the rule an "always allow" approval would write."""
    if action == "shell":
        command = str(args.get("command", ""))
        cleanup = safe_cleanup_scope(command)
        if cleanup:
            return (f"cleanup:{cleanup}", f"清理 {cleanup}")
        family = command_family(command)
        return (f"shell:{family}", f"{family} *") if family else None
    if action in ("file.put", "file.get"):
        path = str(args.get("path", "")).strip().replace("\\", "/").rstrip("/")
        if not path:
            return None
        folder = path.rsplit("/", 1)[0] if "/" in path else path
        return (f"file:{folder}", f"{folder}/*")
    return _FIXED_RULES.get(action)


@dataclass
class Decision:
    mode: str
    risk: str
    reason: str
    #: Rule key when the card should offer "always allow this kind".
    rule_key: str | None = None
    rule_display: str | None = None

    @property
    def allowed(self) -> bool:
        return self.mode == BYPASS


def shell_is_read_only(command: str) -> tuple[bool, str]:
    """Best-effort: is this command purely observational?

    Conservative on purpose — a false `True` here means an unapproved write,
    a false `False` only means an extra approval card.
    """
    text = (command or "").strip()
    if not text:
        return False, "empty command"
    for token in UNSAFE_TOKENS:
        if token in text:
            return False, f"contains {token!r}"
    for segment in text.split("|"):
        words = segment.strip().split()
        if not words:
            return False, "empty pipeline segment"
        head = words[0]
        if head not in SAFE_COMMANDS:
            return False, f"{head!r} is not a read-only command"
        blocked = WRITE_SUBCOMMANDS.get(head)
        if blocked and len(words) > 1:
            for word in words[1:]:
                if word in blocked:
                    return False, f"{head} {word} writes"
    return True, "read-only"


class Gate:
    def __init__(self, cfg):
        self.cfg = cfg
        policy = cfg.policy or {}
        self.default_mode = str(policy.get("default", ASK)).lower()
        self.by_sender: dict[str, str] = {
            str(k): str(v).lower() for k, v in (policy.get("by_sender") or {}).items()
        }
        self.per_action: dict[str, Any] = {
            str(k): v for k, v in (policy.get("actions") or {}).items()
        }
        self.read_only_bypass = bool(policy.get("allow_read_only_shell", True))
        #: How long one approval covers the same action from the same device.
        #: Without it every step of a multi-step task raised its own card,
        #: which trains people to tap "allow" without reading. 0 disables.
        try:
            self.grant_s = float(policy.get("approval_grant_s", 600))
        except (TypeError, ValueError):
            self.grant_s = 600.0
        self._grants: dict[tuple[str, str], float] = {}

        #: Persistent "always allow this family" rules. Kept next to the mode
        #: file so deleting `policy.allow_file` removes every rule the person
        #: added through a card. Never covers the red lines below.
        allow_file = str(policy.get("allow_file") or "allow.json")
        if not os.path.isabs(allow_file):
            base = os.path.dirname(cfg.journal) if cfg.journal else os.getcwd()
            allow_file = os.path.join(base, allow_file)
        self.allow_file = allow_file

        #: Approval mode. Kept in a tiny file next to the journal so the human
        #: can flip it from the PC (hub_mode.py) or through an approved
        #: mode.set call, and the executor picks it up without a restart.
        mode = str(policy.get("mode", MODE_SMART)).lower()
        self.mode_default = mode if mode in RUNTIME_MODES else MODE_SMART
        mode_file = str(policy.get("mode_file") or "mode.txt")
        if not os.path.isabs(mode_file):
            base = os.path.dirname(cfg.journal) if cfg.journal else os.getcwd()
            mode_file = os.path.join(base, mode_file)
        self.mode_file = mode_file
        self._mode_state: tuple[str, float, int] | None = None

    # ------------------------------------------------------------------ mode
    def current_mode(self) -> str:
        """The mode in effect now: mode file if it names a known mode."""
        try:
            st = os.stat(self.mode_file)
        except OSError:
            self._mode_state = None
            return self.mode_default
        if self._mode_state and self._mode_state[1:] == (st.st_mtime, st.st_size):
            return self._mode_state[0]
        try:
            with open(self.mode_file, "r", encoding="utf-8") as fh:
                value = (fh.readline() or "").strip().lower()
        except OSError:
            value = ""
        mode = value if value in RUNTIME_MODES else self.mode_default
        self._mode_state = (mode, st.st_mtime, st.st_size)
        return mode

    def set_mode(self, mode: str) -> str:
        """Persist [mode]; refused unless it is one of RUNTIME_MODES."""
        mode = (mode or "").strip().lower()
        if mode not in RUNTIME_MODES:
            raise ValueError(f"mode must be one of {', '.join(RUNTIME_MODES)}")
        directory = os.path.dirname(self.mode_file) or "."
        os.makedirs(directory, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=directory, prefix=".mode-", suffix=".tmp")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fh.write(mode + "\n")
            os.replace(tmp, self.mode_file)
        finally:
            if os.path.exists(tmp):
                os.remove(tmp)
        self._mode_state = None
        return mode

    def note_approval(
        self,
        sender_id: str,
        action: str,
        scope: str = "once",
        rule_key: str | None = None,
        rule_display: str | None = None,
    ) -> str:
        """A person answered a card: remember whatever scope they chose.

        `once` still keeps the legacy short grant (one card per action in a
        multi-step task) so adding these options does not make approvals more
        frequent. `session` covers only the named rule for grant_s; `always`
        writes a persistent rule next to the mode file. Both are per sender,
        so a different device never inherits the trust.
        """
        scope = scope if scope in ("once", "session", "always") else "once"
        if scope == "always" and rule_key:
            self.add_rule(rule_key, rule_display or rule_key)
        # A "once" approval keeps the legacy action-level grant: one card per
        # action in a multi-step task. "session"/"always" are rule-scoped, so
        # choosing a narrower-looking option never widens an unrelated call.
        key = f"action:{action}" if scope == "once" else (rule_key or f"action:{action}")
        if self.grant_s > 0:
            self._grants[(sender_id, key)] = time.monotonic() + self.grant_s
        return scope

    def _grant_left(self, sender_id: str, key: str) -> float:
        left = self._grants.get((sender_id, key), 0.0) - time.monotonic()
        return max(0.0, left)

    # ------------------------------------------------------------------ rules
    def rules(self) -> dict[str, str]:
        """The persistent always-allow rules as {key: display}."""
        try:
            with open(self.allow_file, "r", encoding="utf-8") as fh:
                data = json.load(fh)
        except (OSError, ValueError):
            return {}
        if not isinstance(data, dict):
            return {}
        return {str(k): str(v) for k, v in data.items() if str(k)}

    def add_rule(self, key: str, display: str) -> None:
        rules = self.rules()
        rules[key] = display
        directory = os.path.dirname(self.allow_file) or "."
        os.makedirs(directory, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=directory, prefix=".allow-", suffix=".tmp")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(rules, fh, ensure_ascii=False, indent=2, sort_keys=True)
                fh.write("\n")
            os.replace(tmp, self.allow_file)
        finally:
            if os.path.exists(tmp):
                os.remove(tmp)

    def remove_rule(self, key: str) -> None:
        rules = self.rules()
        if key not in rules:
            return
        del rules[key]
        directory = os.path.dirname(self.allow_file) or "."
        os.makedirs(directory, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=directory, prefix=".allow-", suffix=".tmp")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(rules, fh, ensure_ascii=False, indent=2, sort_keys=True)
                fh.write("\n")
            os.replace(tmp, self.allow_file)
        finally:
            if os.path.exists(tmp):
                os.remove(tmp)

    def clear_rules(self) -> None:
        try:
            os.remove(self.allow_file)
        except OSError:
            pass

    def _action_mode(self, action: str) -> tuple[str, str]:
        entry = self.per_action.get(action)
        if isinstance(entry, str):
            return entry.lower(), f"policy.actions[{action}]"
        if isinstance(entry, dict) and "mode" in entry:
            return str(entry["mode"]).lower(), f"policy.actions[{action}].mode"
        return self.default_mode, "policy.default"

    def decide(self, sender_id: str, action: str, args: dict[str, Any]) -> Decision:
        if action not in self.cfg.actions:
            return Decision(DENY, "n/a", f"{action!r} is not in this device's actions")

        risk = RISK.get(action, "high")
        key = rule_key(action, args)
        rule_id = key[0] if key else None
        rule_display = key[1] if key else None

        # A mode change is meta: a grant never carries it — otherwise the
        # caller could widen its own permissions with one "allow once". Only a
        # person's explicit persistent rule (the card's "always allow this
        # kind") or by_sender decides without a card.
        if action == "mode.set":
            explicit = self.by_sender.get(sender_id)
            if explicit == DENY:
                return Decision(DENY, "high", f"trusted device {sender_id} denies mode changes")
            if explicit == BYPASS:
                return Decision(BYPASS, "high", f"trusted device {sender_id}", rule_id, rule_display)
            if rule_id and rule_id in self.rules():
                return Decision(BYPASS, "high", f"always allowed {rule_display}", rule_id, rule_display)
            return Decision(ASK, "high", "approval mode is changed by a person, never by a grant", rule_id, rule_display)

        # An explicitly trusted device skips everything below, including the
        # destructive check — that is what "trusted" means.
        if sender_id in self.by_sender:
            return Decision(self.by_sender[sender_id], risk, f"trusted device {sender_id}", rule_id, rule_display)

        mode = self.current_mode()
        configured, source = self._action_mode(action)
        # An explicit deny is a decision about the action itself; no mode
        # loosens it. (Modes only upgrade ask -> bypass, never deny -> allow.)
        if configured == DENY:
            return Decision(DENY, risk, f"{source} for {action!r}")

        red_line = None
        safe_cleanup = False
        command = str(args.get("command", ""))
        if action == "shell":
            safe_cleanup = shell_is_safe_cleanup(command)
            # A money action is never a cleanup, even if the path is safe.
            if _MONEY.search(command):
                red_line = "money action in shell command"
            elif safe_cleanup:
                # A cleanup rule is the person's explicit consent for this
                # scope; auto mode can also free it without a rule.
                if rule_id and rule_id in self.rules():
                    return Decision(BYPASS, risk, f"always allowed {rule_display}", rule_id, rule_display)
                if mode != MODE_AUTO:
                    red_line = "destructive shell command needs a cleanup rule"
            elif shell_is_destructive(command):
                red_line = "destructive shell command"
        if red_line:
            return Decision(ASK, "high", red_line)

        # A rule the person added covers only its own family and its own sender;
        # "always" needs no short-lived grant — the stored rule is the trust.
        if rule_id and rule_id in self.rules():
            return Decision(BYPASS, risk, f"always allowed {rule_display}", rule_id, rule_display)

        if mode == MODE_AUTO:
            # Auto frees everything except the red lines above. A safe cleanup
            # is the one destructive call auto mode may free by scope; all
            # other destructive / money shell calls still ask. Action-level
            # policies remain a hard limit — "auto" is not a config override.
            if safe_cleanup:
                return Decision(BYPASS, risk, "auto mode: safe cleanup", rule_id, rule_display)
            return Decision(configured, risk, f"auto mode: {source} for {action!r}", rule_id, rule_display)
        if mode == MODE_SMART:
            if configured == BYPASS:
                return Decision(BYPASS, risk, f"{source} for {action!r}")
            if action == "rules.list" and self._grant_left(sender_id, f"action:{action}") <= 0:
                return Decision(ASK, "medium", f"{source} for {action!r} (mode=smart)")
            if action == "shell" and self.read_only_bypass:
                read_only, why = shell_is_read_only(command)
                if read_only:
                    return Decision(BYPASS, "low", f"shell is read-only ({why})")
            left = self._grant_left(sender_id, f"action:{action}")
            if left <= 0 and rule_id:
                left = self._grant_left(sender_id, rule_id)
            if left > 0:
                return Decision(BYPASS, risk, f"{action!r} was allowed {int(self.grant_s - left)}s ago")

        return Decision(configured, risk, f"{source} for {action!r} (mode={mode})", rule_id, rule_display)


def path_is_inside(root: str, candidate: str) -> bool:
    import os

    real_root = os.path.realpath(root)
    real = os.path.realpath(candidate)
    return real == real_root or real.startswith(real_root + os.sep)


_SAFE_APP = re.compile(r"^[A-Za-z0-9 ._-]{1,64}$")


def app_label(value: str) -> str:
    return value if _SAFE_APP.match(value or "") else "hub"
