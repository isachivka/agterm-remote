"""Mailbox v1 endpoint. All agent traffic stays on the local daemon."""
import http.client
import json
import os
from pathlib import Path
import subprocess as sp
import threading
import uuid

from .narrator import Narrator, CodexLuna


class Mailbox:
    def __init__(self, options, notify):
        self.notify = notify
        self.home = Path(os.environ.get("MAILBOX_HOME", Path.home() / ".local/state/mailbox"))
        model = CodexLuna() if options.get("narrator") == "codex-luna" else None
        self.narrator = Narrator(notify, model)
        self.identity = dict(session_id=str(uuid.uuid4()), load_id=str(uuid.uuid4()))
        self.disconnected = options.get("disconnected", "Connection lost. Restart the voice client.")
        self.name = options.get("name", "voice")
        self.selected = {}
        self.allowed = {a[0] for a in options.get("addresses", [])}
        self.stop = threading.Event()
        self.lock = threading.Lock()
        self.stream = None
        self.failed = False
        assigned = self.call("register", cwd=os.getcwd(), title=self.name, protocol=1)
        try:
            self.name = assigned["name"]
            print("Mailbox:", self.name, flush=True)
            self.call("tag", tags={"role": "agterm-audio"})
            self.stream = sp.Popen(["mailbox", "stream", self.identity["session_id"],
                                    "--load", self.identity["load_id"]], stdout=sp.PIPE)
            if json.loads(self.stream.stdout.readline())["type"] != "ping":
                raise RuntimeError("Mailbox stream did not start")
            for loop in (self.read, self.heartbeat, self.narrator.run):
                threading.Thread(target=loop, daemon=True).start()
        except BaseException:
            self.close()
            raise

    def call(self, verb, **params):
        info = json.loads((self.home / "daemon.json").read_text())
        conn = http.client.HTTPConnection("127.0.0.1", int(info["port"]), timeout=5)
        token = (self.home / "token").read_text().strip()
        try:
            conn.request("POST", "/m/" + verb, json.dumps(self.identity | params),
                         {"Authorization": "Bearer " + token, "Content-Type": "application/json"})
            response = conn.getresponse()
            data = json.loads(response.read())
            if response.status != 200:
                raise RuntimeError(data.get("error", "Mailbox rejected request"))
            return data
        finally:
            conn.close()

    def heartbeat(self):
        while not self.stop.wait(5):
            try:
                self.call("heartbeat")
            except Exception:
                self.disconnect()
                return

    def disconnect(self):
        with self.lock:
            if self.failed or self.stop.is_set():
                return
            self.failed = True
        self.narrator.close()
        self.notify("mailbox", self.disconnected)

    def read(self):
        try:
            for line in self.stream.stdout:
                event = json.loads(line)
                if event["type"] == "message":
                    self.accept(event)
        finally:
            self.disconnect()

    def accept(self, event):
        sender = event["from"]["name"]
        # Mailbox v1 streams names. Resolve the current name against the
        # selected session ID, retaining one spoken label across renames.
        if sender != "mailbox" and sender not in self.allowed:
            from .agterm import peers
            try:
                ids = [p["id"] for p in peers() if p["name"] == sender]
            except (OSError, ValueError, sp.SubprocessError):
                ids = []
            if len(ids) == 1 and ids[0] in self.selected:
                sender = self.selected[ids[0]]
            else:
                sender = None
        if sender is None:
            self.call("delivery", message_id=event["id"], fate="refused",
                      reason="not selected for speech")
            return
        self.call("delivery", message_id=event["id"], fate="taken")
        if event["kind"] == "reply":
            self.narrator.finish(sender)
        self.notify(sender, event["text"])

    def ask(self, address, text, timeout):
        target, = address
        if self.failed:
            raise RuntimeError("Mailbox disconnected")
        from .agterm import peers
        try:
            peer = next((p for p in peers() if target in (p["id"], p["name"])), None)
        except (OSError, ValueError, sp.SubprocessError):
            peer = None
        peer = peer or dict(id="", name=target)
        if peer["id"]:
            peer = dict(peer, name=self.selected.setdefault(peer["id"], peer["name"]))
        else:
            self.allowed.add(peer["name"])
        prompt = self.narrator.begin(peer, text)
        try:
            self.call("send", to=peer["id"] or target, text=prompt)
        except Exception:
            self.narrator.finish()
            raise
        # Replies and proactive messages arrive on the same stream, even after a target switch.
        return None

    def close(self):
        self.narrator.close()
        self.stop.set()
        if self.stream:
            self.stream.terminate()
            self.stream.wait(timeout=5)
            self.stream.stdout.close()
        self.call("end")
