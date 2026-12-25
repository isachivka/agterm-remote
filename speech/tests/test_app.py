import array
import base64
import io
import json
import shlex
import subprocess
import sys
import unittest
from unittest.mock import Mock, patch

from voice.audio import segments
from voice.dialog import Dialog
from voice.display import Panel
from voice.transport import Terminal
from voice.ports import Router


class Conversation(unittest.TestCase):
    def setUp(self):
        self.send = Mock(return_value="Done")
        self.cfg = dict(wake="Jarvis", sessions={"code": ["mailbox", "a"], "plan": ["agterm", "b:c"]})
        self.d = Dialog(self.cfg, "code", self.send)

    def test_room_noise(self):
        for text in ("Let us go outside", "Send", "hello Jarvis", "Jarvison"):
            self.assertIsNone(self.d.hear(text))
        self.send.assert_not_called()

    def test_conversation(self):
        dialog = Dialog(dict(self.cfg, conversation=True, confirm=False), "code", self.send)
        dialog.hear("Can you hear me?")
        self.send.assert_called_once_with(["mailbox", "a"], "Can you hear me?")
        dialog.hear("Pause!")
        dialog.hear("Do not send this")
        self.assertEqual(self.send.call_count, 1)
        dialog.hear("Resume.")
        dialog.hear("Another message")
        self.assertEqual(self.send.call_count, 2)

    def test_confirmation_survives_unrelated_speech(self):
        self.d.hear("Jarvis, check tests")
        self.assertIsNone(self.d.hear("background speech"))
        self.d.hear("Jarvis, send")
        self.send.assert_called_once_with(["mailbox", "a"], "check tests")

    def test_one_shot(self):
        self.d.hear("Jarvis, session plan.")
        self.d.hear("Jarvis, Where is the PR?")
        self.assertEqual(self.d.hear("Send!"), "Done")
        self.d.hear("send")
        self.send.assert_called_once_with(["agterm", "b:c"], "Where is the PR?")

    def test_cancel_and_invalid_switch(self):
        self.d.hear("Jarvis, question")
        self.d.hear("cancel")
        self.d.hear("Send")
        self.d.hear("Jarvis, session unknown")
        self.assertEqual(self.d.target, "code")
        self.send.assert_not_called()

    def test_parakeet_alias(self):
        d = Dialog(dict(self.cfg, wake_aliases=["Jar vis"]), "code", self.send)
        d.hear("Jar vis, check settings.")
        d.hear("Send.")
        self.send.assert_called_once_with(["mailbox", "a"], "check settings.")

    def test_local_commands_and_prompts(self):
        cfg = dict(self.cfg, commands={"select": "switch to", "send": ["go ahead"]},
                   prompts={"selected": "Now using {target}."})
        dialog = Dialog(cfg, "code", self.send)
        self.assertEqual(dialog.hear("Jarvis, switch to plan"), "Now using plan.")
        dialog.hear("Jarvis, check settings.")
        dialog.hear("Go ahead.")
        self.send.assert_called_once_with(["agterm", "b:c"], "check settings.")

    def test_timeout(self):
        with patch("voice.dialog.time.monotonic", side_effect=[0, 31]):
            self.d.hear("Jarvis hello")
            self.d.hear("send")
        self.send.assert_not_called()

    def test_change_drops_pending(self):
        self.d.hear("Jarvis question")
        self.d.hear("Jarvis session plan")
        self.d.hear("send")
        self.send.assert_not_called()


class Adapters(unittest.TestCase):
    def test_pcm(self):
        wave = array.array("h", [850]*320).tobytes()
        frames = [wave]*8 + [bytes(640)]*10
        self.assertEqual(len(list(segments(frames, 500, 160))), 1)
        self.assertFalse(list(segments(frames, 500, 160, limit=5)))

    def test_terminal_callback(self):
        run = subprocess.run
        def agent(argv, **opts):
            prompt = opts["input"]
            self.assertIn('"; exit 1"', prompt)
            self.assertEqual(argv, ["writer", "test"])
            callback = shlex.split(prompt.split("heredoc: ")[1].split(" . Transcript")[0])
            run(callback, input="Got a reply", text=True, check=True)
        bridge = Terminal({"argv": ["writer", "{target}"]}, None)
        with patch("voice.transport.sp.run", side_effect=agent):
            self.assertEqual(bridge.ask(["test"], "; exit 1", 2), "Got a reply")

    def test_plugin_from_config(self):
        cfg = {"sessions": {"a": ["custom", "cat"]},
               "transports": {"custom": {"factory": "voice.transport:Command"}}}
        r = Router(cfg, None)
        self.assertEqual(r.ask(["custom", "cat"], "Hello!", 1), "Hello!")
        r.close()

    def test_no_reply(self):
        with patch("voice.transport.sp.run"), self.assertRaises(TimeoutError):
            Terminal({"argv":["writer"]}, None).ask(["demo"], "test", .01)

    def test_headless(self):
        out = io.StringIO()
        panel = Panel("audio", out)
        panel.menu(["secret"], "secret")
        panel.emit("state", value="waiting")
        self.assertEqual(json.loads(out.getvalue())["value"], "waiting")
        with self.assertRaises(ValueError):
            panel.image("absent")

    @unittest.skipUnless(sys.platform == "darwin", "sips is macOS-only")
    def test_image(self):
        out = io.StringIO()
        panel = Panel("round175", out)
        panel.image("/System/Library/CoreServices/CoreTypes.bundle/Contents/Resources/GenericFolderIcon.icns")
        header, *chunks, end = map(json.loads, out.getvalue().splitlines())
        jpeg = b"".join(base64.b64decode(c["data"]) for c in chunks)
        self.assertEqual(len(jpeg), header["size"])
        self.assertTrue(jpeg.startswith(b"\xff\xd8"))
        self.assertEqual(end["type"], "end")
