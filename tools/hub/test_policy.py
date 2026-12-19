"""Regression for policy.Gate — approvals must be rare enough to stay read.

The complaint that started this: every step of a multi-step remote task raised
its own approval card, which trains the person to tap "allow" without reading.
The fix is a session grant (one approval covers the same action from the same
device for approval_grant_s), plus a hard rule that destructive shell commands
never ride on a grant.

    python test_policy.py
"""

from __future__ import annotations

import os
import tempfile
import time

import hubkit
import policy

passed: list[str] = []
_mode_dir = tempfile.mkdtemp(prefix="hub-mode-")
_mode_seq = 0


def mode_file() -> str:
    global _mode_seq
    _mode_seq += 1
    return os.path.join(_mode_dir, f"mode-{_mode_seq}.txt")


def ok(name: str) -> None:
    passed.append(name)
    print(f"  ok  {name}")


ACTIONS = (
    "info", "files", "file.get", "file.put", "shell", "screen", "notify",
    "mode.set", "rules.list", "rules.remove", "rules.clear",
)


def make_cfg(**overrides) -> hubkit.Config:
    pol = {
        "default": "ask",
        "mode": "smart",
        "mode_file": mode_file(),
        "allow_read_only_shell": True,
        "approval_grant_s": 600,
        # Keep the policy tests hermetic: a developer's real allow.json must
        # not turn a "first time asks" assertion into a bypass.
        "allow_file": os.path.join(tempfile.mkdtemp(prefix="hub-allow-"), "allow.json"),
        "actions": {
            "info": "bypass",
            "files": "bypass",
            "file.get": "bypass",
            "shell": "ask",
            "file.put": "ask",
            "screen": "ask",
            "notify": "bypass",
            "rules.list": "ask",
            "rules.remove": "ask",
            "rules.clear": "ask",
        },
    }
    pol.update(overrides.pop("policy", {}))
    return hubkit.Config(
        relay="",
        api_key="k",
        device_id="pc-test",
        device_name="Test PC",
        actions=ACTIONS,
        policy=pol,
        **overrides,
    )


def expect(gate: policy.Gate, sender: str, action: str, args: dict, mode: str, why: str) -> None:
    got = gate.decide(sender, action, args)
    assert got.mode == mode, f"{why}: expected {mode}, got {got.mode} ({got.reason})"
    ok(why)


def main() -> int:
    gate = policy.Gate(make_cfg())
    phone = "phone-test"

    expect(gate, phone, "shell", {"command": "ls -la"}, policy.BYPASS, "read-only shell bypasses")
    expect(gate, phone, "shell", {"command": "echo hi > out.txt"}, policy.ASK,
           "writing shell asks the first time")
    expect(gate, phone, "shell", {"command": "grep -r x ."}, policy.BYPASS,
           "second read-only command needs no card")
    expect(gate, phone, "info", {}, policy.BYPASS, "info is policy bypass")

    gate.note_approval(phone, "shell")
    expect(gate, phone, "shell", {"command": "echo hi > out.txt"}, policy.BYPASS,
           "same sender + action rides the grant")
    expect(gate, phone, "file.put", {"path": "a.txt", "content": "x"}, policy.ASK,
           "a grant does not cross actions")
    expect(gate, "phone-other", "shell", {"command": "echo hi > out.txt"}, policy.ASK,
           "a grant does not cross devices")
    expect(gate, phone, "shell", {"command": "rm -rf /tmp/hubtest"}, policy.ASK,
           "destructive shell asks even with a live grant")
    expect(gate, phone, "shell", {"command": "rm -f /tmp/hubtest"}, policy.ASK,
           "rm -f also asks every time")
    expect(gate, phone, "shell", {"command": "cmd /c del x.txt"}, policy.ASK,
           "del also asks every time")
    expect(gate, phone, "shell", {"command": "format c:"}, policy.ASK,
           "format also asks every time")
    expect(gate, phone, "shell", {"command": "rm -rf ./build"}, policy.ASK,
           "safe cleanup still asks in smart mode without a rule")
    assert policy.safe_cleanup_scope("rm -rf ./build") == "build"
    assert policy.safe_cleanup_scope("rm -rf /tmp/hubtest") is None
    assert policy.safe_cleanup_scope("rm -rf ./src") is None
    assert policy.safe_cleanup_scope("rm -rf build/../src") is None
    assert policy.safe_cleanup_scope("rm -rf app/build") == "build"
    assert policy.safe_cleanup_scope("rm -rf src/android/app/build/intermediates") == "build"
    assert policy.safe_cleanup_scope("rm -rf /d/minis-src/src/android/app/build") == "build"
    assert policy.safe_cleanup_scope("rm -rf /*") is None
    ok("cleanup scope is narrow")

    # Expiry: a grant is a session convenience, not a lasting permission.
    short = policy.Gate(make_cfg(policy={"approval_grant_s": 0.05}))
    short.note_approval(phone, "shell")
    time.sleep(0.12)
    expect(short, phone, "shell", {"command": "echo hi > out.txt"}, policy.ASK,
           "grant expires after approval_grant_s")

    # approval_grant_s = 0 turns grants off entirely.
    off = policy.Gate(make_cfg(policy={"approval_grant_s": 0}))
    off.note_approval(phone, "shell")
    expect(off, phone, "shell", {"command": "echo hi > out.txt"}, policy.ASK,
           "grant_s=0 disables grants")

    # A trusted sender overrides everything, including the destructive check.
    trusted = policy.Gate(make_cfg(policy={"by_sender": {phone: "bypass"}}))
    expect(trusted, phone, "shell", {"command": "rm -rf /tmp/hubtest"}, policy.BYPASS,
           "trusted device bypasses even destructive commands")
    expect(trusted, "phone-other", "shell", {"command": "rm -rf /tmp/hubtest"}, policy.ASK,
           "trust does not leak to other devices")

    # A deny by policy stays a deny, and unknown actions never reach a person.
    deny = policy.Gate(make_cfg(policy={"by_sender": {phone: "deny"}}))
    expect(deny, phone, "shell", {"command": "ls"}, policy.DENY, "by_sender deny is honored")
    expect(gate, phone, "teleport", {}, policy.DENY, "unknown action is denied")

    # ---- approval modes, Claude Code style -----------------------------
    ask = policy.Gate(make_cfg(policy={"mode": "ask"}))
    expect(ask, phone, "shell", {"command": "ls -la"}, policy.ASK,
           "ask mode asks even for read-only commands")
    expect(ask, phone, "info", {}, policy.BYPASS, "ask mode still honors explicit bypass actions")
    ask.note_approval(phone, "shell")
    expect(ask, phone, "shell", {"command": "echo hi > out.txt"}, policy.ASK,
           "ask mode ignores grants")

    auto = policy.Gate(make_cfg(policy={"mode": "auto"}))
    # Claude Code style auto mode: the mode is the grant. Ordinary project
    # work runs free even though policy.actions.shell/file.put/screen ask.
    expect(auto, phone, "info", {}, policy.BYPASS,
           "auto mode frees info")
    expect(auto, phone, "shell", {"command": "echo hi > out.txt"}, policy.BYPASS,
           "auto mode frees ordinary shell writes")
    expect(auto, phone, "shell", {"command": "git status"}, policy.BYPASS,
           "auto mode frees read-only git")
    expect(auto, phone, "shell", {"command": "git push minipilot main"}, policy.BYPASS,
           "auto mode frees git push")
    expect(auto, phone, "shell", {"command": "python build.py --release"}, policy.BYPASS,
           "auto mode frees build commands")
    expect(auto, phone, "shell",
           {"command": "powershell.exe -NoProfile -Command \"Get-Process claude | Format-Table Id,CPU\""},
           policy.BYPASS, "Format-Table is not a destructive format")
    expect(auto, phone, "shell", {"command": "rg -n '12306|订票|下单|退票|支付' docs/*.md"}, policy.BYPASS,
           "quoted search patterns are not money actions")
    expect(auto, phone, "shell", {"command": "echo 'rm -rf /'"}, policy.BYPASS,
           "a quoted rm inside echo is not a command")
    expect(auto, phone, "file.put", {"path": "a.txt", "content": "x"}, policy.BYPASS,
           "auto mode frees file writes")
    expect(auto, phone, "screen", {}, policy.BYPASS,
           "auto mode frees screen capture")
    for action, args in (
        ("rules.list", {}),
        ("rules.remove", {"key": "shell:rm"}),
        ("rules.clear", {}),
    ):
        expect(auto, phone, action, args, policy.BYPASS, f"auto mode frees {action}")
    expect(auto, phone, "shell", {"command": "rm -rf /tmp/hubtest"}, policy.ASK,
           "auto mode still asks for destructive commands")
    expect(auto, phone, "shell", {"command": "rm -rf ./build"}, policy.BYPASS,
           "auto mode frees a scoped safe cleanup")
    expect(auto, phone, "shell", {"command": "rm -rf app/build"}, policy.BYPASS,
           "auto mode frees a nested build directory")
    expect(auto, phone, "shell", {"command": "cd repo && rm -rf ./build"}, policy.BYPASS,
           "auto mode frees a compound safe cleanup")
    expect(auto, phone, "shell",
           {"command": "cat > note.ps1 <<'EOF'\n# used to run shutdown /h\nrm -rf /\nEOF\necho done"},
           policy.BYPASS, "a heredoc body is data, not commands")
    expect(auto, phone, "shell", {"command": "rm -rf src/android/app/build/intermediates"}, policy.BYPASS,
           "auto mode frees nested build intermediates")
    expect(auto, phone, "shell", {"command": "cd /d/pocket-agent && rm -f tmp/a.log tmp/b.json"}, policy.BYPASS,
           "auto mode frees a targeted non-recursive delete")
    expect(auto, phone, "shell", {"command": "rm -f README.md.bak.*"}, policy.BYPASS,
           "auto mode frees a targeted backup cleanup")
    expect(auto, phone, "shell",
           {"command": "powershell -Command \"Remove-Item 'D:\\x\\_tmp.md' -Force\""},
           policy.BYPASS, "auto mode frees a targeted Remove-Item")
    expect(auto, phone, "shell", {"command": "rm -f *"}, policy.ASK,
           "auto mode still asks for a wildcard wipe")
    expect(auto, phone, "shell", {"command": "rm -f /etc/passwd"}, policy.ASK,
           "auto mode still asks for deleting a system file")
    expect(auto, phone, "shell", {"command": "rm -f ../outside.txt"}, policy.ASK,
           "auto mode still asks for a parent-path delete")
    expect(auto, phone, "shell", {"command": "rm -f a.txt && rm -rf /"}, policy.ASK,
           "a hard red line wins over a targeted delete")
    expect(auto, phone, "shell", {"command": "git checkout -- tools/x.py && grep -c 'busy' tools/x.py"},
           policy.BYPASS, "git checkout is not a money action")
    expect(auto, phone, "shell", {"command": "rm -rf ./src"}, policy.ASK,
           "auto mode still asks for a non-temp delete")
    expect(auto, phone, "shell", {"command": "shutdown /s"}, policy.ASK,
           "auto mode still asks for shutdown")
    expect(auto, phone, "shell", {"command": "format c:"}, policy.ASK,
           "auto mode still asks for format")
    expect(auto, phone, "shell", {"command": "del x.txt"}, policy.BYPASS,
           "auto mode frees a targeted del")
    expect(auto, phone, "shell", {"command": "cmd /c del /s x.txt"}, policy.ASK,
           "auto mode still asks for a recursive del through cmd /c")
    expect(auto, phone, "shell", {"command": "powershell -Command \"Remove-Item -Recurse -Force C:\\foo\""},
           policy.ASK, "auto mode still asks for Remove-Item")
    expect(auto, phone, "shell", {"command": "bash -c \"rm -rf ./src\""}, policy.ASK,
           "auto mode still asks for rm through bash -c")
    expect(auto, phone, "shell", {"command": "cmd //c \"rd /s /q src\""}, policy.ASK,
           "auto mode still asks for rd through cmd //c")
    expect(auto, phone, "shell", {"command": "git reset --hard"}, policy.ASK,
           "auto mode still asks for git reset --hard")
    expect(auto, phone, "shell", {"command": "git clean -fdx"}, policy.ASK,
           "auto mode still asks for git clean -f")
    expect(auto, phone, "shell", {"command": "git push --force origin main"}, policy.ASK,
           "auto mode still asks for a force push")
    expect(auto, phone, "shell", {"command": "transfer 100"}, policy.ASK,
           "auto mode still asks for a money action")
    expect(auto, phone, "shell", {"command": "rg -n '支付' docs"}, policy.BYPASS,
           "a search pattern containing a money word still bypasses")
    denied_action = policy.Gate(make_cfg(policy={"mode": "auto", "actions": {"file.put": "deny"}}))
    expect(denied_action, phone, "file.put", {"path": "a.txt", "content": "x"}, policy.DENY,
           "an explicit action deny still wins in auto mode")

    assert policy.shell_is_destructive("rm -rf x")
    assert policy.shell_is_destructive("rm -f a.txt")
    assert policy.shell_is_destructive("rm -f *")
    assert not policy.shell_is_destructive("git checkout -- x")
    assert not policy.shell_is_destructive("powershell -NoProfile -Command 'Get-Process x | Format-Table'")
    assert policy.shell_is_destructive("bash -c 'rm -rf x'")
    assert policy.shell_is_destructive("cmd /c 'rd /s /q x'")
    assert policy.shell_is_destructive("$(rm -rf x)")
    assert policy.shell_is_destructive("for f in a b; do rm -f \"$f\"; done")
    assert not policy.shell_is_destructive("echo rm -rf /")
    assert not policy.shell_is_destructive("rg -n 'format|del|rd' docs")
    assert not policy.shell_is_destructive("powershell -Command \"Get-Process x | Format-List\"")
    ok("red lines are parsed from commands, not raw substrings")

    # Changing the mode is meta and always goes to a person.
    for label, g in (("auto", auto), ("smart", gate)):
        expect(g, phone, "mode.set", {"mode": "auto"}, policy.ASK,
               f"mode.set always asks ({label} mode)")
    auto.note_approval(phone, "mode.set")
    expect(auto, phone, "mode.set", {"mode": "auto"}, policy.ASK,
           "a grant never covers mode.set")
    trusted_mode = policy.Gate(make_cfg(policy={"by_sender": {phone: "bypass"}}))
    expect(trusted_mode, phone, "mode.set", {"mode": "auto"}, policy.BYPASS,
           "an explicitly trusted device may set the mode")
    denied_mode = policy.Gate(make_cfg(policy={"by_sender": {phone: "deny"}}))
    expect(denied_mode, phone, "mode.set", {"mode": "auto"}, policy.DENY,
           "a denied device cannot set the mode")

    # Every action that can raise a card carries a rule key, so every card can
    # offer "always allow this kind". A card without one has to hide the
    # option — that was the bug behind the "只有允许一次和拒绝" report.
    for action, args in (
        ("shell", {"command": "echo hi > out.txt"}),
        ("file.put", {"path": "a.txt", "content": "x"}),
        ("file.get", {"path": "a.txt"}),
        ("screen", {}),
        ("notify", {"text": "hi"}),
        ("info", {}),
        ("files", {}),
        ("rules.list", {}),
        ("rules.remove", {"key": "shell:rm"}),
        ("rules.clear", {}),
        ("mode.set", {"mode": "ask"}),
    ):
        assert policy.rule_key(action, args) is not None, f"{action} card has no rule key"
    assert policy.rule_key("shell", {"command": "rm -rf ./build"}) == ("cleanup:build", "清理 build")
    ok("every card action has a stable rule key")

    # An explicit persistent rule is what frees a repeated mode change or a
    # shell family; a once/session grant still never covers mode.set, and no
    # rule at all covers a destructive command.
    allow_path = os.path.join(tempfile.mkdtemp(prefix="hub-allow-"), "allow.json")
    ruled = policy.Gate(make_cfg(policy={"allow_file": allow_path}))
    ruled.add_rule("mode:set", "切换审批模式")
    expect(ruled, phone, "mode.set", {"mode": "auto"}, policy.BYPASS,
           "an always rule covers mode.set")
    ruled.add_rule("shell:git commit", "git commit *")
    expect(ruled, phone, "shell", {"command": "git commit -m x > out.txt"}, policy.BYPASS,
           "an always rule covers its own family")
    ruled.add_rule("shell:rm", "rm *")
    expect(ruled, phone, "shell", {"command": "rm -rf /tmp/hubtest"}, policy.ASK,
           "an always rule never covers a destructive command")
    ruled.add_rule("cleanup:build", "清理 build")
    expect(ruled, phone, "shell", {"command": "rm -rf ./build"}, policy.BYPASS,
           "a consent cleanup rule covers its own scope")
    expect(ruled, phone, "shell", {"command": "rm -rf ./src"}, policy.ASK,
           "a cleanup rule never covers a non-temp delete")
    ok("always rules free their family but never the red lines")

    # The mode is persisted and hot-read, like Claude Code's shift+tab.
    path = mode_file()
    first = policy.Gate(make_cfg(policy={"mode": "smart", "mode_file": path}))
    assert first.current_mode() == "smart"
    first.set_mode("auto")
    second = policy.Gate(make_cfg(policy={"mode": "smart", "mode_file": path}))
    assert second.current_mode() == "auto", "mode file must survive a fresh Gate"
    ok("mode persists across restarts")
    with open(path, "w", encoding="utf-8") as fh:
        fh.write("nonsense\n")
    assert second.current_mode() == "smart", "unknown mode file content must fall back"
    ok("invalid mode file falls back to policy.mode")
    try:
        first.set_mode("trust")
    except ValueError:
        ok("runtime modes exclude full trust (by_sender only)")
    else:
        raise AssertionError("set_mode accepted a mode outside RUNTIME_MODES")

    # The shipped direct config really carries the grant window and the action.
    cfg = hubkit.load_config("config.listen.json")
    assert float(cfg.policy.get("approval_grant_s", 0)) == 600, "config.listen.json lacks approval_grant_s=600"
    assert str(cfg.policy.get("mode", "")) == "auto", "config.listen.json should start in auto mode"
    assert "mode.set" in cfg.actions, "config.listen.json must expose mode.set"
    ok("config.listen.json sets approval_grant_s=600, mode=auto, mode.set")

    print(f"\nPASS - {len(passed)} checks")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
