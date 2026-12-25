"""Outbound device protocol. No permissions or agent addresses on the wire."""
import base64
import json
from pathlib import Path
import subprocess
import tempfile

PROFILES = {"amoled18": 336, "round175": 304, "audio": 0}


class Panel:
    def __init__(self, profile, stream):
        self.stream = stream
        self.side = PROFILES[profile]

    def emit(self, kind, **data):
        print(json.dumps(dict(v=1, type=kind, **data), ensure_ascii=False), file=self.stream, flush=True)

    def menu(self, aliases, selected):
        if self.side:
            self.emit("menu", items=list(aliases), selected=selected)

    def image(self, source):
        if not self.side:
            raise ValueError("Audio board has no display")
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "preview.jpg"
            subprocess.run(["sips", "-Z", str(self.side), "-s", "format", "jpeg",
                            str(Path(source).resolve()), "--out", str(dest)],
                           stdout=subprocess.DEVNULL, check=True)
            data = dest.read_bytes()
            self.emit("image", size=len(data), format="jpeg")
            for offset in range(0, len(data), 768):
                self.emit("chunk", offset=offset, data=base64.b64encode(data[offset:offset+768]).decode())
            self.emit("end")
