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
