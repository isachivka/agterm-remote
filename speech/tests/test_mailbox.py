"""Opt-in test against the installed daemon. Only synthetic endpoints exchange messages."""
import os
from queue import Queue
import unittest
from uuid import uuid4
from voice.mailbox import Mailbox


@unittest.skipUnless(os.getenv("VOICE_TEST_MAILBOX") == "1", "requires a running Mailbox daemon")
class Integration(unittest.TestCase):
    def test_round_trip_and_notification(self):
        suffix = uuid4().hex[:9]
        left, right = "mic-" + suffix, "agent-" + suffix
        seen = Queue()
        def respond(sender, text):
            if sender == left and "ping" in text:
                peer.call("send", to=left, kind="reply", text="pong")
        peer = Mailbox({"name": right, "addresses": [[left]]}, respond)
        self.addCleanup(peer.close)
        # The synthetic agent uses the microphone client for its stream only.
        peer.call("tag", tags={"role": "agent"})
        mic = Mailbox({"name": left, "addresses": [[right]]}, lambda *a: seen.put(a))
        self.addCleanup(mic.close)
        self.assertIsNone(mic.ask([right], "ping", 5))
        self.assertEqual(seen.get(timeout=5), (right, "pong"))
        peer.call("send", to=left, text="background")
        self.assertEqual(seen.get(timeout=5), (right, "background"))


class Identity(unittest.TestCase):
    def test_voice_prompt_follows_destination_on_each_send(self):
        from unittest.mock import Mock, patch
        from voice.narrator import Narrator
        mic = Mailbox.__new__(Mailbox)
        mic.failed, mic.selected, mic.allowed = False, {}, set()
        mic.call = Mock()
        mic.narrator = Narrator(Mock())
        peers = [dict(id=h, name=h, harness=h) for h in ("claude-code", "codex", "other")]
        with patch("voice.agterm.peers", return_value=peers):
            for target, skill in (("claude-code", "/voice-coordinator"),
                                  ("codex", "$voice-coordinator"),
                                  ("other", "the voice-coordinator skill")):
                mic.ask([target], "Check both batches.", 5)
                sent = mic.call.call_args.kwargs
                self.assertEqual(sent["to"], target)
                header, body = sent["text"].split("\n", 1)
                self.assertTrue(header.startswith("[Agterm voice "))
                self.assertIn(skill, header)
                self.assertEqual(header.count("voice-coordinator"), 1)
                self.assertEqual(body, "Check both batches.")

    def test_selected_session_renamed_and_old_name_reused(self):
        from unittest.mock import Mock, patch
        mic = Mailbox.__new__(Mailbox)
        mic.selected = {"chosen": "original"}
        mic.allowed = set()
        mic.call, mic.notify, mic.narrator = Mock(), Mock(), Mock()
        peers = [dict(id="chosen", name="updated"), dict(id="other", name="original")]
        with patch("voice.agterm.peers", return_value=peers):
            for name in ("original", "updated"):
                mic.accept({"from": {"name": name}, "id": name, "text": name, "kind": "reply"})
        self.assertEqual(mic.call.call_args_list[0].kwargs["fate"], "refused")
        mic.notify.assert_called_once_with("original", "updated")
        mic.narrator.finish.assert_called_once_with("original")
