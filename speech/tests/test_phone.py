import base64
import queue
import unittest
from unittest.mock import Mock, patch

from voice.phone import Phone


class PhoneTests(unittest.TestCase):
    def setUp(self):
        self.phone = Phone.__new__(Phone)
        self.phone.peer = Mock(failed=False, allowed=set())
        self.phone.sessions = Mock(return_value=[dict(id="tab", peer="current", name="Agent")])
        self.phone.stt = Mock()
        self.request = dict(verb="voice-send", session="tab", peer="current",
                            content=base64.b64encode(bytes(16000)).decode())

    @patch("voice.phone.recognize", return_value="Hello")
    def test_target_is_revalidated_before_delivery(self, recognize):
        self.assertFalse(self.phone.handle(dict(self.request, peer="old"))["ok"])
        self.phone.peer.ask.assert_not_called()
        self.assertTrue(self.phone.handle(self.request)["ok"])
        self.phone.peer.ask.assert_called_once_with(["current"], "Hello", 5)
        self.assertEqual(self.phone.peer.allowed, {"Agent"})

    @patch("voice.phone.recognize", return_value="")
    def test_silence_and_short_presses_are_never_sent(self, recognize):
        self.assertFalse(self.phone.handle(dict(self.request, content="AAAA"))["ok"])
        recognize.assert_not_called()
        self.assertFalse(self.phone.handle(self.request)["ok"])
        self.phone.peer.ask.assert_not_called()

    def test_lost_response_and_ack(self):
        self.phone.clip = None
        self.phone.audio = queue.Queue()
        self.phone.audio.put(dict(ok=True, clip="first", audio="test"))
        self.phone.audio.put(dict(ok=True, clip="second", audio="test"))
        poll = dict(verb="voice-poll")
        self.assertEqual(self.phone.handle(poll)["clip"], "first")
        self.assertEqual(self.phone.handle(dict(poll, clip="old"))["clip"], "first")
        self.assertEqual(self.phone.handle(dict(poll, clip="first"))["clip"], "second")
        self.assertEqual(self.phone.handle(dict(poll, clip="second")), {"ok": True})
