"""Resolve an agterm session's current left surface to a live Mailbox peer."""
import json
import os
from pathlib import Path
import subprocess
import sys

from .mailbox import Mailbox


def read_json(argv):
    return json.loads(subprocess.check_output(argv, timeout=4, stderr=subprocess.DEVNULL))


def ctl(*args):
    return read_json(["agtermctl", *args, "--json"])["result"]


def peers():
    home = Path(os.getenv("MAILBOX_HOME", Path.home() / ".local/state/mailbox"))
    return read_json(["/usr/bin/curl", "-q", "--noproxy", "*", "-fsS", "--unix-socket",
                      str(home / "daemon.sock"), "http://localhost/sessions"])["sessions"]


def process_index():
    rows = subprocess.check_output(["ps", "-axo", "pid=,ppid="], text=True, timeout=3)
    parents = {int(p): int(pp) for p, pp in (r.split() for r in rows.splitlines())}
    # Some harnesses expose a local PID-to-session index even for fresh sessions.
    agents = {}
    for path in (Path.home() / ".claude/sessions").glob("*.json"):
        try:
            data = json.loads(path.read_text())
            pid = data["pid"]
            if pid in parents and path.stem == str(pid):
                agents[pid] = data["sessionId"]
        except (OSError, ValueError, KeyError):
            continue
    return parents, agents


def resolve(tab, left, live, leader, parents, agents, bindings):
    pane = left["paneID"]
    candidates = {p["id"] for p in live.values()
                  if p.get("pane_id") == pane or p.get("tags", {}).get("agterm_pane") == pane}
    if leader:
        for pid, sid in agents.items():
            seen = set()
            while pid and pid not in seen:
                if pid == leader:
                    candidates.add(sid)
                    break
                if pid in agents and agents[pid] != sid:
                    break
                seen.add(pid)
                pid = parents.get(pid)
        binding = bindings.get(pane, {})
        if binding.get("pid") and parents.get(binding["pid"]) == leader:
            candidates.add(binding["id"])
    # Only the primary foreground belongs to left. Never use splitForeground or focus.
    argv = tab.get("foreground") or []
    if not candidates and "--fork-session" not in argv:
        for i, arg in enumerate(argv):
            if arg in ("resume", "--resume", "-r", "--session-id") and i+1 < len(argv):
                candidates.add(argv[i+1])
            elif arg.startswith(("--resume=", "--session-id=")):
                candidates.add(arg.split("=", 1)[1])
    if len(candidates) != 1:
        return None
    peer = live.get(next(iter(candidates)))
    if not peer or peer.get("pane_id") not in (None, pane):
        return None
    if peer.get("tags", {}).get("agterm_pane", pane) != pane:
        return None
    return peer


def catalog(profile):
    live = {p["id"]: p for p in peers() if p.get("live") and p["harness"] != "codex-hooked"
            and p.get("tags", {}).get("role") not in ("voice", "agterm-audio")}
    parents, agents = process_index()
    try:
        entries = ctl("zmx", "list")["zmx"]["entries"]
    except (KeyError, subprocess.SubprocessError):
        entries = []
    leaders = {e["sessionID"]: e.get("leaderPID") for e in entries
               if e.get("pane") == "left" and e.get("state") == "claimed" and e.get("sessionID")}
    rows = []
    windows = [w for w in ctl("window", "list")["windows"] if w.get("open", True)]
    for window in windows:
        tree = ctl("tree", "--window", window["id"])["tree"]
        for workspace in tree["workspaces"]:
            group = workspace.get("name") or "Other"
            if len(windows) > 1:
                group = window["name"] + " / " + group
            for tab in workspace["sessions"]:
                left = next((s for s in tab.get("surfaces", []) if s.get("kind") == "left"
                             and s.get("paneID")), None)
                peer = resolve(tab, left, live, leaders.get(tab["id"]), parents, agents,
                               profile.get("bindings", {})) if left else None
                rows.append(dict(group=group, title=tab.get("name") or tab["id"],
                                 id=tab["id"], peer=peer["id"] if peer else None,
                                 name=peer["name"] if peer else None))
    return rows


def destination(path):
    profile = json.loads(path.read_text())
    selected = next((row for row in catalog(profile) if row["id"] == profile.get("session")), None)
    if not selected or not selected["peer"]:
        raise ValueError("No reachable Mailbox peer in the selected left pane")
    return selected


class AgtermMailbox(Mailbox):
    """Keep one return address while the menu changes the outgoing destination."""
    def __init__(self, options, notify):
        self.profile = Path(options["profile"])
        super().__init__(dict(options, addresses=[]), notify)
        try:
            selected = destination(self.profile)
            self.selected[selected["peer"]] = selected["name"]
        except (OSError, ValueError, subprocess.SubprocessError):
            pass

    def ask(self, address, text, timeout):
        selected = destination(self.profile)
        return super().ask([selected["peer"]], text, timeout)


if __name__ == "__main__":
    path = Path(sys.argv[1])
    print(json.dumps(catalog(json.loads(path.read_text()) if path.exists() else {})))
