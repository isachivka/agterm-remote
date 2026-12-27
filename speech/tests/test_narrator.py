import json
from pathlib import Path
import queue
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

from voice.events import Tail, Claude, Codex
from voice.narrator import Narrator, Interim, clean
from voice.phone import Phone


class NarrationTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "session.jsonl"
        self.path.write_text("prior history\n")
        self.tail = Tail(self.path, Codex(), "[marker]")
        self.now = 0
        self.spoken = queue.Queue()
        self.model = Mock(return_value="Build started.")
        self.n = Narrator(lambda _, note: self.spoken.put(note), self.model, lambda: self.now)
        with patch("voice.narrator.subscribe", return_value=self.tail):
            self.n.begin(dict(name="peer"), "Check build")
        self.addCleanup(self.n.close)

    def add(self, *rows):
        with self.path.open("a") as f:
            for row in rows:
                print(json.dumps(row), file=f)

    def message(self, text, role="assistant", phase="commentary"):
        self.add(dict(type="response_item", payload=dict(
            type="message", role=role, phase=phase,
            content=[dict(type="input_text" if role == "user" else "output_text", text=text)])))

    def brief(self):
        self.message("Unrelated.")
        self.message("Message from mic via mailbox:\n\n[marker] task", "user")
        self.message("<skill>\nInstructions", "user")
        self.add(dict(type="response_item", payload=dict(type="function_call_output", output="private")))
        self.message("Checking build.")
        self.n.tick()
        note = self.spoken.get_nowait()
        self.assertEqual(note, "Checking build.")
        return note

    def test_batch_and_silence(self):
        brief = self.brief()
        self.message("Checking build!")
        self.message("Host available.")
        self.message("Build started.")
        self.now = 29
        self.n.tick()
        self.model.assert_not_called()
        self.now = 30
        self.n.tick()
        note = self.spoken.get(timeout=2)
        self.model.assert_called_once_with("Check build", ["Checking build."],
                                           ["Host available.", "Build started."])
        self.now = 120
        self.n.tick()
        self.model.assert_called_once()
        self.n.finish("peer")
        self.assertTrue(note.cancelled and brief.cancelled)

    def test_new_user_ends_capture(self):
        self.brief()
        self.message("New task", "user")
        self.message("Do not read.")
        self.now = 60
        self.n.tick()
        self.assertIsNone(self.n.turn)
        self.model.assert_not_called()

    def test_final_during_inference(self):
        self.brief()
        started, resume = threading.Event(), threading.Event()

        def respond(*_):
            started.set()
            resume.wait(2)
            return "Late."

        self.model.side_effect = respond
        self.message("Host available.")
        self.now = 31
        self.n.tick()
        self.assertTrue(started.wait(2))
        self.n.finish("peer")
        resume.set()
        with self.assertRaises(queue.Empty):
            self.spoken.get(timeout=.1)

    def test_claude(self):
        self.tail.parser = Claude()
        self.add(dict(type="user", message=dict(content="The plugin sent a message:\nMessage from mic via mailbox:\n\n[marker]")),
                 dict(type="user", isMeta=True, message=dict(content=[dict(type="text", text="Skill")])),
                 dict(type="assistant", isSidechain=True, message=dict(content=[dict(type="text", text="Other")])),
                 dict(type="assistant", message=dict(content=[dict(type="text", text="Plan.")])),
                 dict(type="assistant", message=dict(content=[dict(type="tool_use")])),
                 dict(type="user", message=dict(content=[dict(type="tool_result", content="secret")])),
                 dict(type="assistant", message=dict(content=[dict(type="text", text="Final.")])))
        self.assertEqual(list(self.tail.updates()), ["Plan."])

    def test_audio_and_filter(self):
        self.assertFalse(clean("password 123"))
        self.assertEqual(clean("See [results](https://example.org)."), "See results.")
        phone = Phone.__new__(Phone)
        phone.peer = Mock(failed=False)
        phone.clip = None
        phone.audio = queue.Queue()
        note = Interim("Late.")
        phone.audio.put(dict(clip="old", _interim=note))
        note.cancelled = True
        phone.audio.put(dict(clip="final"))
        self.assertEqual(phone.handle(dict(verb="voice-poll")), dict(clip="final"))
