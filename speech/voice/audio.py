"""Local audio endpoints. One microphone segment, one Parakeet request."""
import array
import collections
import json
import math
from pathlib import Path
import subprocess as sp
import tempfile
import wave
import threading
import queue


def segments(frames, threshold, silence_ms, limit=1500):
    """20 ms frames, 480 ms pre-roll. Discard overlong commands in full."""
    recent = collections.deque(maxlen=24)
    active, quiet, count = [], 0, 0
    onset = collections.deque(maxlen=6)
    for frame in frames:
        samples = array.array("h", frame)
        high = math.sqrt(sum(x*x for x in samples) / len(samples)) >= threshold
        if not count:
            recent.append(frame)
            onset.append(high)
            if sum(onset) < 3:
                continue
            active = list(recent)
            count = len(active)
        else:
            count += 1
            if count <= limit:
                active.append(frame)
        quiet = 0 if high else quiet + 1
        if quiet * 20 >= silence_ms:
            if count <= limit:
                yield b"".join(active)
            recent.clear()
            onset.clear()
            active, quiet, count = [], 0, 0


class Microphone:
    """Keep the input device open. Discard frames while the speaker is active."""

    def __init__(self, cfg):
        args = ["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "avfoundation",
                "-i", ":" + str(cfg["mic"]), "-ac", "1", "-ar", "16000",
                "-flush_packets", "1", "-f", "s16le", "-"]
        self.proc = sp.Popen(args, stdout=sp.PIPE)
        self.sink = None
        self.reader = threading.Thread(target=self.pump, daemon=True)
        self.reader.start()

    def pump(self):
        while frame := self.proc.stdout.read(640):
            sink = self.sink
            if sink is not None:
                try:
                    sink.put_nowait(frame)
                except queue.Full:
                    pass

    def __call__(self, cfg, interrupted):
        sink = self.sink = queue.Queue(maxsize=100)

        def frames():
            while not interrupted():
                try:
                    yield sink.get(timeout=.1)
                except queue.Empty:
                    if not self.reader.is_alive():
                        raise RuntimeError("Microphone stopped. Check input and access.")

        try:
            return next(segments(frames(), cfg["threshold"], cfg["silence_ms"]), None)
        finally:
            self.sink = None

    def close(self):
        self.proc.terminate()
        try:
            self.proc.wait(timeout=2)
        except sp.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        self.reader.join(timeout=2)
        self.proc.stdout.close()


class Parakeet:
    def __init__(self, argv):
        self.argv = argv
        self.proc = None

    def file(self, path):
        if not self.proc:
            self.proc = sp.Popen(self.argv, stdin=sp.PIPE, stdout=sp.PIPE, text=True)
        self.proc.stdin.write(str(Path(path).resolve()) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            raise RuntimeError("STT exited without a transcript")
        reply = json.loads(line)
        if reply.get("error"):
            raise RuntimeError(reply["error"])
        return reply["text"].strip()

    def close(self):
        if self.proc:
            self.proc.stdin.close()
            self.proc.wait(timeout=10)
            self.proc.stdout.close()


def capture(cfg, interrupted):
    mic = Microphone(cfg)
    try:
        return mic(cfg, interrupted)
    finally:
        mic.close()


def recognize(stt, pcm):
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder) / "turn.wav"
        with wave.open(str(path), "wb") as f:
            f.setparams((1, 2, 16000, 0, "NONE", ""))
            f.writeframes(pcm)
        return stt.file(path)


class CommandSpeaker:
    def __init__(self, argv):
        self.argv = argv

    def speak(self, text):
        sp.run(self.argv, input=text, text=True, check=True, timeout=120)

    def close(self):
        pass
