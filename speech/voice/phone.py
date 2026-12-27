"""Private JSON-lines worker owned by the paired Go bridge. No network listener."""
import base64
from contextlib import redirect_stdout
import json
import os
from pathlib import Path
import queue
import secrets
import subprocess
import sys
import tempfile
import threading
import tomllib

from .agterm import catalog
from .audio import Parakeet, recognize
from .mailbox import Mailbox


def synthesize(command, text):
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / "reply.wav"
        subprocess.run([*command, "--out", path], input=text, text=True, check=True,
                       stdout=subprocess.DEVNULL, timeout=120)
        data = path.read_bytes()
        if not data.startswith(b"RIFF") or len(data) > 12 << 20:
            raise ValueError("Expected a short WAV")
        return data


class Phone:
    def __init__(self, config, profile):
        self.profile = profile
        self.stt = Parakeet(config["stt"])
        self.tts = config["tts"]
        self.pending = queue.Queue(32)
        self.audio = queue.Queue(5)
        self.clip = None
        options = config.get("transports", {}).get("mailbox", {})
        self.peer = Mailbox(dict(name="voice-phone", narrator=options.get("narrator")), self.notify)
        threading.Thread(target=self.render, daemon=True).start()

    def sessions(self):
        profile = json.loads(self.profile.read_text()) if self.profile.exists() else {}
        return [s for s in catalog(profile) if s["peer"]]

    def handle(self, req):
        if self.peer.failed:
            raise RuntimeError("Mailbox disconnected")
        if req["verb"] == "voice-list":
            return dict(ok=True, targets=self.sessions())
        if req["verb"] == "voice-poll":
            if self.clip and self.clip["clip"] == req.get("clip"):
                self.clip = None
            while not self.clip:
                try:
                    candidate = self.audio.get_nowait()
                    note = candidate.pop("_interim", None)
                    if not getattr(note, "cancelled", False):
                        self.clip = candidate
                except queue.Empty:
                    return dict(ok=True)
            return self.clip
        if req["verb"] != "voice-send":
            return dict(ok=False, error="Unsupported voice action")
        pcm = base64.b64decode(req["content"], validate=True)
        if not 8000 <= len(pcm) <= 32000*120 or len(pcm) % 2:
            return dict(ok=False, error="Record between 0.25 and 120 seconds")
        text = recognize(self.stt, pcm)
        if not text:
            return dict(ok=False, error="Speech not recognized")
        # Resolve again after inference. Never deliver to a replacement pane.
        row = next((s for s in self.sessions() if s["id"] == req["session"]
                    and s["peer"] == req["peer"]), None)
        if not row:
            return dict(ok=False, error="Session changed. Refresh and choose again")
        self.peer.ask([row["peer"]], text, 5)
        return dict(ok=True)

    def notify(self, sender, text):
        if hasattr(text, "cancelled"):
            try:
                self.pending.put_nowait((sender, text))
            except queue.Full:
                text.cancelled = True
        else:
            self.pending.put((sender, text))

    def render(self):
        last = None
        while True:
            sender, text = self.pending.get()
            if getattr(text, "cancelled", False):
                continue
            out = dict(ok=True, clip=secrets.token_hex(12))
            if hasattr(text, "cancelled"):
                out["_interim"] = text
            try:
                label = sender != "mailbox" and sender != last
                data = synthesize(self.tts, f"{sender}. {text}" if label else text)
                out["audio"] = base64.b64encode(data).decode()
                if label:
                    last = sender
            except (OSError, ValueError, subprocess.SubprocessError):
                out["audioError"] = True
            if not getattr(text, "cancelled", False):
                self.audio.put(out)


def main():
    os.umask(0o077)
    root = Path.home()/".config/agterm-voice"
    menu = json.loads((root/"menu.json").read_text())
    path = root/menu.get("config", "config.toml")
    output = sys.stdout
    with redirect_stdout(sys.stderr):
        phone = Phone(tomllib.loads(path.read_text()), path.with_suffix(".agterm.json"))
        try:
            for line in sys.stdin:
                try:
                    reply = phone.handle(json.loads(line))
                except Exception:
                    reply = dict(ok=False, error="Check the Mac voice setup")
                print(json.dumps(reply), file=output, flush=True)
                if phone.peer.failed:
                    break
        finally:
            phone.peer.close()
            phone.stt.close()


if __name__ == "__main__":
    main()
