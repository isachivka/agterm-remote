"""Tail only new public assistant messages in one explicitly addressed session."""
import json
from pathlib import Path
import re


class Codex:
    def read(self, record):
        item = record.get("payload", {})
        if record.get("type") == "event_msg" and item.get("type") in ("task_complete", "turn_aborted"):
            return "end", ""
        if record.get("type") != "response_item" or item.get("type") != "message":
            return None
        role = item.get("role")
        if role == "assistant" and item.get("phase") != "commentary":
            return "end", ""
        if role not in ("assistant", "user"):
            return None
        text = " ".join(x["text"] for x in item.get("content", [])
                              if x.get("type") in ("input_text", "output_text") and "text" in x)
        if role == "user" and text.startswith(("<skill>", "<environment_context>")):
            return None
        return role, text


class Claude:
    # A text block may be the final. Release it only when a tool follows it.
    pending = ""

    def read(self, record):
        if record.get("isSidechain") or record.get("isMeta"):
            return None
        role = record.get("type")
        content = record.get("message", {}).get("content", [])
        if role == "user":
            if isinstance(content, str):
                return "user", content
            if any(x.get("type") == "tool_result" for x in content):
                return None
            return "user", " ".join(x["text"] for x in content if x.get("type") == "text")
        if role != "assistant" or not isinstance(content, list):
            return None
        for block in content:
            if block.get("type") == "text":
                self.pending = block["text"]
            if block.get("type") == "tool_use" and self.pending:
                text, self.pending = self.pending, ""
                return "assistant", text
        return None


class Tail:
    def __init__(self, path, parser, marker):
        self.path, self.parser, self.marker = path, parser, marker
        info = path.stat()
        self.start, self.inode = info.st_size, info.st_ino
        self.active = self.done = False
        self.skipping = False

    def updates(self):
        if self.done:
            return
        info = self.path.stat()
        if info.st_ino != self.inode or info.st_size < self.start:
            self.done = True
            return
        with self.path.open("rb") as f:
            f.seek(self.start)
            for _ in range(64):
                row = f.readline(512 * 1024)
                if not row.endswith(b"\n"):
                    if len(row) == 512 * 1024:
                        self.skipping = True
                        self.start = f.tell()
                    break
                self.start = f.tell()
                if self.skipping:
                    self.skipping = False
                    continue
                try:
                    event = self.parser.read(json.loads(row))
                except (ValueError, KeyError, TypeError, AttributeError):
                    continue
                if not event:
                    continue
                kind, text = event
                if kind == "user" and not self.active:
                    if any(line.startswith(self.marker) for line in text.splitlines()[:4]):
                        self.active = True
                        if isinstance(self.parser, Claude):
                            self.parser.pending = ""
                elif self.active:
                    if kind != "assistant":
                        self.done = True
                        break
                    yield text


def subscribe(peer, marker):
    sid = peer["id"]
    if not re.fullmatch(r"[a-fA-F0-9-]{32,36}", sid):
        return None
    home = Path.home()
    if peer["harness"] == "codex":
        paths = (home / ".codex/sessions").glob(f"*/*/*/rollout-*-{sid}.jsonl")
        parser = Codex()
    elif peer["harness"] == "claude-code":
        paths = (home / ".claude/projects").glob(f"*/{sid}.jsonl")
        parser = Claude()
    else:
        return None
    path = next(paths, None)
    return Tail(path, parser, marker) if path else None
