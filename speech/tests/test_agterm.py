import json
import os
from pathlib import Path
from queue import Queue
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

from voice.agterm import AgtermMailbox, catalog, destination, resolve
from voice.mailbox import Mailbox


class Routing(unittest.TestCase):
    def setUp(self):
        self.left = {"kind": "left", "paneID": "L", "active": False}
        self.right = {"kind": "right", "paneID": "R", "active": True}
        self.tab = dict(id="tab", name="Work", surfaces=[self.right, self.left],
                        splitForeground=["other", "resume", "b"], splitFocused=True)
        self.live = {k: {"id": k, "name": k, "harness": "any", "live": True} for k in "ab"}

    def lookup(self, agents=None, bindings=None):
        return resolve(self.tab, self.left, self.live, 11, {21: 11, 22: 12}, agents or {}, bindings or {})

    def test_left_even_with_right_focused(self):
        self.assertEqual(self.lookup({21: "a", 22: "b"})["id"], "a")
        self.assertIsNone(self.lookup({22: "b"}))
        self.assertEqual(self.lookup(bindings={"L": dict(pid=21, id="a")})["id"], "a")
        self.assertIsNone(self.lookup(bindings={"L": dict(pid=22, id="b")}))

    def test_harness_independent(self):
        self.tab["foreground"] = ["other", "--resume=a"]
        self.assertEqual(self.lookup()["id"], "a")
        self.tab["foreground"].append("--fork-session")
        self.assertIsNone(self.lookup())
        self.live["a"]["tags"] = {"agterm_pane": "L"}
        self.assertEqual(self.lookup()["id"], "a")
        self.assertIsNone(self.lookup({21: "b"}))

    def test_split_swap_and_closed_session(self):
        self.live["a"]["pane_id"] = "L"
        self.live["b"]["pane_id"] = "R"
        tree = {"tree": {"workspaces": [{"name": "Project", "sessions": [self.tab]}]}}
        def ctl(*args):
            if args[0] == "window":
                return dict(windows=[dict(id="W")])
            if args[0] == "zmx":
                return dict(zmx=dict(entries=[]))
            return tree
        with patch("voice.agterm.ctl", ctl), patch("voice.agterm.process_index", return_value=({}, {})), \
                patch("voice.agterm.peers", return_value=list(self.live.values())):
            self.assertEqual(catalog({})[0]["peer"], "a")
            self.left["kind"], self.right["kind"] = "right", "left"
            self.assertEqual(catalog({})[0]["peer"], "b")
            self.tab["surfaces"] = [self.left]
            self.assertIsNone(catalog({})[0]["peer"])
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "profile.json"
                path.write_text('{"session":"closed"}')
                with self.assertRaises(ValueError):
                    destination(path)


@unittest.skipUnless(os.getenv("VOICE_TEST_MAILBOX") == "1", "requires a running Mailbox daemon")
class Delivery(unittest.TestCase):
    def test_switch_without_restarting(self):
        mic_name = "voice-" + uuid4().hex[:8]
        heard = Queue()
        def add_peer():
            name = "peer-" + uuid4().hex[:8]
            peer = Mailbox(dict(name=name, addresses=[[mic_name]]), lambda *_: heard.put(name))
            self.addCleanup(peer.close)
            return dict(id=name, name=name, peer=peer.identity["session_id"])
        rows = [add_peer(), add_peer()]
        with tempfile.TemporaryDirectory() as tmp, patch("voice.agterm.catalog", return_value=rows):
            path = Path(tmp) / "profile.json"
            path.write_text("{}")
            mic = AgtermMailbox(dict(profile=str(path), name=mic_name), lambda *_: None)
            self.addCleanup(mic.close)
            for row in rows:
                path.write_text(json.dumps({"session": row["id"]}))
                mic.ask(["left"], "test", 5)
                self.assertEqual(heard.get(timeout=5), row["name"])
