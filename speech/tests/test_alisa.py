import io
import json
import unittest
import wave
from unittest.mock import patch, MagicMock

from voice.alisa import render


class AlisaTest(unittest.TestCase):
    def synth(self, payload):
        sock = MagicMock()
        sock.__enter__.return_value = sock
        sock.makefile.return_value.__enter__.return_value = io.BytesIO(payload)
        with patch("voice.alisa.socket.create_connection", return_value=sock):
            return render("test")

    def test_wyoming_audio(self):
        meta = json.dumps(dict(rate=22050, channels=1, width=2)).encode()
        header = json.dumps(dict(type="audio-chunk", data_length=len(meta), payload_length=4)).encode()
        chunk = header + b"\n" + meta + bytes(4)
        with wave.open(io.BytesIO(self.synth(chunk * 2 + b'{"type":"audio-stop"}\n'))) as wav:
            self.assertEqual((wav.getframerate(), wav.getnframes()), (22050, 4))
        with self.assertRaises(ValueError):
            self.synth(chunk[:-1])
