import tempfile
import unittest
from pathlib import Path

from talk import SessionSpeaker


class SpeakerTest(unittest.TestCase):
    def test_plan_status_final_switch_and_return(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "airpods.agterm.json"
            speaker = SessionSpeaker(path)
            heard = []
            for sender, text in [("Alpha", "Plan"), ("Alpha", "Testing"), ("mailbox", "Notice"),
                                 ("Alpha", "Done"), ("Alpha", "Next request")]:
                speaker.announce(sender, text, heard.append)
            speaker = SessionSpeaker(path)
            for sender in ["Alpha", "Beta", "Beta", "Alpha"]:
                speaker.announce(sender, "Hi", heard.append)
            self.assertEqual(heard, ["Alpha. Plan", "Testing", "Notice", "Done", "Next request",
                                     "Hi", "Beta. Hi", "Hi", "Alpha. Hi"])

    def test_failed_speech_is_not_remembered(self):
        speaker = SessionSpeaker()
        with self.assertRaises(RuntimeError):
            speaker.announce("Alpha", "Plan", lambda text: self.fail_speech())
        self.assertIsNone(speaker.last)

    def fail_speech(self):
        raise RuntimeError("No audio")
