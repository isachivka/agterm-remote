"""Explicit microphone gate. A controller emits down/up, toggle, or cancel lines."""
import queue
import subprocess
import threading
import time

from .audio import Microphone


class Gate:
    def __init__(self, seconds):
        self.limit = seconds
        self.started = None
        self.audio = bytearray()

    def clear(self):
        self.audio.clear()
        self.started = None

    def feed(self, event, now):
        if event == "cancel" or (self.started is not None and now - self.started >= self.limit):
            self.clear()
            return None
        if event == "toggle":
            event = "down" if self.started is None else "up"
        if event == "down" and self.started is None:
            self.started = now
        elif self.started is not None:
            if isinstance(event, bytes):
                self.audio.extend(event)
            elif event == "up":
                result = bytes(self.audio)
                self.clear()
                if len(result) >= 6400:
                    return result
        return None


class ButtonInput(Microphone):
    def __init__(self, cfg):
        super().__init__(cfg)
        self.gate = Gate(cfg.get("hold_limit", 60))
        try:
            self.controller = subprocess.Popen(cfg["button_command"], stdout=subprocess.PIPE, text=True)
        except BaseException:
            super().close()
            raise
        threading.Thread(target=self.buttons, daemon=True).start()

    def buttons(self):
        for line in self.controller.stdout:
            event = line.strip()
            sink = self.sink
            if sink is not None and event in {"down", "up", "cancel", "toggle"}:
                sink.put(event)

    def __call__(self, cfg, interrupted):
        self.sink = queue.SimpleQueue()
        try:
            while self.gate.started is not None or not interrupted():
                if self.controller.poll() is not None or not self.reader.is_alive():
                    raise RuntimeError("Button controller or microphone disconnected")
                try:
                    event = self.sink.get(timeout=.1)
                except queue.Empty:
                    event = None
                before = self.gate.started
                pcm = self.gate.feed(event, time.monotonic())
                if before != self.gate.started:
                    print("[recording]" if self.gate.started is not None else "[stopped]", flush=True)
                if pcm:
                    return pcm
        finally:
            self.sink = None
            self.gate.clear()

    def close(self):
        self.controller.terminate()
        try:
            self.controller.wait(timeout=2)
        except subprocess.TimeoutExpired:
            self.controller.kill()
            self.controller.wait()
        self.controller.stdout.close()
        super().close()
