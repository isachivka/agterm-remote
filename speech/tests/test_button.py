import unittest
from voice.button import Gate


class ButtonTests(unittest.TestCase):
    def test_hold(self):
        gate = Gate(60)
        gate.feed(b"x"*8000, 0)
        gate.feed("down", 1)
        gate.feed(b"y"*8000, 2)
        gate.feed("down", 3)
        self.assertEqual(gate.feed("up", 4), b"y"*8000)
        self.assertIsNone(gate.feed("up", 5))

    def test_toggle_and_timeout(self):
        gate = Gate(5)
        gate.feed("toggle", 0)
        gate.feed(b"x"*8000, 1)
        self.assertEqual(gate.feed("toggle", 2), b"x"*8000)
        gate.feed("down", 3)
        gate.feed(b"y"*8000, 4)
        self.assertIsNone(gate.feed("up", 10))
        self.assertIsNone(gate.started)

    def test_no_audio_outside_gate_or_after_cancel(self):
        gate = Gate(60)
        gate.feed(b"a"*8000, 0)
        gate.feed("toggle", 1)
        gate.feed(b"b"*8000, 2)
        gate.feed("cancel", 3)
        gate.feed(b"c"*8000, 4)
        self.assertIsNone(gate.feed("up", 5))
        self.assertFalse(gate.audio)
        gate.feed("down", 6)
        self.assertIsNone(gate.feed("up", 7))

    def test_airpods_gate(self):
        from voice.airpods import event
        prefix = "2026-01-01 12:00:00 press@12:00:00.001 -> AirPods Pro muted "
        gate = Gate(60)
        self.assertIsNone(event(prefix + "0->1 status=1"))
        self.assertIsNone(event(prefix.replace("AirPods", "Other") + "1->0 status=0"))
        self.assertIsNone(event("watcher start AirPods muted 1->0 status=0"))
        gate.feed(event(prefix + "1->0 status=0"), 0)
        gate.feed(b"z"*8000, 1)
        self.assertEqual(gate.feed(event(prefix + "0->1 status=0"), 2), b"z"*8000)
